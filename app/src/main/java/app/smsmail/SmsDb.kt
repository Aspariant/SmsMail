package app.smsmail

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The SIM phone's text messages, read from Android's SMS database and sent
 * through its SIM. Uses the raw "content://sms" URIs, which exist on every
 * Android version (the Telephony.Sms constants need Android 4.4).
 * MMS (picture messages) are not covered.
 */
object SmsDb {
    private val SMS = Uri.parse("content://sms")
    private const val TYPE_INBOX = 1
    private const val TYPE_SENT = 2

    fun canRead(ctx: Context) = Compat.hasPermission(ctx, Manifest.permission.READ_SMS)
    fun canSend(ctx: Context) = Compat.hasPermission(ctx, Manifest.permission.SEND_SMS)

    /** Newest message of each conversation, newest conversation first. */
    fun threads(ctx: Context, limit: Int = 300): JSONArray {
        val out = JSONArray()
        if (!canRead(ctx)) return out
        val seen = HashSet<Long>()
        val names = HashMap<String, String?>()
        ctx.contentResolver.query(
            SMS, arrayOf("thread_id", "address", "body", "date", "type"),
            null, null, "date DESC"
        )?.use { c ->
            var scanned = 0
            while (c.moveToNext() && seen.size < limit && scanned < 20000) {
                scanned++
                val thread = c.getLong(0)
                if (!seen.add(thread)) continue
                val address = c.getString(1) ?: ""
                out.put(JSONObject()
                    .put("thread", thread)
                    .put("address", address)
                    .put("name", names.getOrPut(address) { Contacts.nameFor(ctx, address) } ?: "")
                    .put("snippet", (c.getString(2) ?: "").take(160))
                    .put("date", c.getLong(3))
                    .put("out", c.getInt(4) != TYPE_INBOX))
            }
        }
        return out
    }

    /** Messages of one conversation, oldest first (the newest [limit]). */
    fun messages(ctx: Context, thread: Long, limit: Int = 300): JSONArray {
        val out = JSONArray()
        if (!canRead(ctx)) return out
        val rows = ArrayList<JSONObject>()
        ctx.contentResolver.query(
            SMS, arrayOf("_id", "body", "date", "type"),
            "thread_id = ?", arrayOf(thread.toString()), "date DESC"
        )?.use { c ->
            while (c.moveToNext() && rows.size < limit) {
                val type = c.getInt(3)
                rows += JSONObject()
                    .put("id", c.getLong(0))
                    .put("body", c.getString(1) ?: "")
                    .put("date", c.getLong(2))
                    .put("out", type != TYPE_INBOX)
                    // 4 = outbox (sending), 5 = failed, 6 = queued
                    .put("state", when (type) { 4, 6 -> "sending"; 5 -> "failed"; else -> "" })
            }
        }
        rows.asReversed().forEach { out.put(it) }
        return out
    }

    /** Conversation id for a number, or -1 if there is none yet. */
    fun threadFor(ctx: Context, address: String): Long {
        if (!canRead(ctx)) return -1
        // Exact match first, then the last 7 digits (formats differ: +966…, 05…).
        val digits = address.filter { it.isDigit() }
        ctx.contentResolver.query(SMS, arrayOf("thread_id", "address"), null, null, "date DESC")?.use { c ->
            var scanned = 0
            while (c.moveToNext() && scanned++ < 20000) {
                val a = c.getString(1) ?: continue
                val ad = a.filter { it.isDigit() }
                if (a == address || (digits.length >= 7 && ad.length >= 7 && ad.takeLast(7) == digits.takeLast(7))) {
                    return c.getLong(0)
                }
            }
        }
        return -1
    }

    /**
     * Sends a text through the SIM and waits (up to a minute) for the network's
     * answer. Returns null on success or a short error.
     */
    fun send(ctx: Context, to: String, body: String): String? {
        if (!canSend(ctx)) return "The SIM phone has no permission to send SMS"
        if (to.isBlank() || body.isEmpty()) return "Empty number or message"
        val app = ctx.applicationContext
        @Suppress("DEPRECATION")
        val sms = SmsManager.getDefault()
        val parts = sms.divideMessage(body)
        val action = "app.smsmail.SMS_SENT." + System.nanoTime()
        val latch = CountDownLatch(parts.size)
        val failures = AtomicInteger(0)
        var lastCode = Activity.RESULT_OK
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (resultCode != Activity.RESULT_OK) { failures.incrementAndGet(); lastCode = resultCode }
                latch.countDown()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, IntentFilter(action))
        }
        try {
            val sent = ArrayList<PendingIntent>()
            parts.indices.forEach { idx ->
                sent += PendingIntent.getBroadcast(
                    app, idx, Intent(action).setPackage(app.packageName),
                    Compat.immutableFlag() or PendingIntent.FLAG_ONE_SHOT
                )
            }
            if (parts.size == 1) sms.sendTextMessage(to, null, body, sent[0], null)
            else sms.sendMultipartTextMessage(to, null, parts, sent, null)

            // Android 4.4+ files texts sent by other apps in the Sent folder by itself.
            if (Build.VERSION.SDK_INT < 19) writeSent(ctx, to, body)

            if (!latch.await(60, TimeUnit.SECONDS)) return null // usually still goes out
            return if (failures.get() == 0) null else when (lastCode) {
                SmsManager.RESULT_ERROR_NO_SERVICE -> "No mobile service on the SIM phone"
                SmsManager.RESULT_ERROR_RADIO_OFF -> "The SIM phone is in airplane mode"
                else -> "The network refused the message (code $lastCode)"
            }
        } catch (e: Exception) {
            return "Could not send: ${e.javaClass.simpleName}"
        } finally {
            try { app.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
    }

    private fun writeSent(ctx: Context, to: String, body: String) {
        try {
            ctx.contentResolver.insert(Uri.parse("content://sms/sent"), ContentValues().apply {
                put("address", to)
                put("body", body)
                put("date", System.currentTimeMillis())
                put("read", 1)
                put("type", TYPE_SENT)
            })
        } catch (_: Exception) { }
    }
}
