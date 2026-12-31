package app.smsmail

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Pending messages live as one encrypted file each in filesDir/queue.
 * WorkManager only ever sees the file NAME, because its own database is plain
 * SQLite and anything placed in a Work's input data would sit there unencrypted.
 *
 * The same queue feeds every delivery method:
 *  - Email: one WorkManager job per file (SendWorker).
 *  - LAN: the Linphone app on the iPhone (LinphoneHub) when it is set up, Bark
 *    push notifications (BarkPush) when an iPhone has registered, and the
 *    iPhone Shortcut, which pulls files from LanServer, oldest first.
 * A file is deleted only once its message has been delivered.
 */
object Queue {
    const val KEY_FILE = "file"
    private const val EMAIL_WORK_TAG = "email"

    /** One queued SMS or call alert. For a call, [text] is the caller's contact name, or empty. */
    data class Item(val kind: String, val number: String, val time: Long, val text: String) {
        val isCall get() = kind == "CALL"

        /** Saved contact name of the caller, if there is one. */
        val callerName: String? get() = if (isCall) text.trim().ifEmpty { null } else null

        /**
         * Short notification title, e.g. "SMS from +966…", "Incoming call: +966…"
         * or, for a saved contact, "Incoming call from Ahmed (+966…)".
         */
        fun title(): String = when {
            !isCall -> "SMS from $number"
            callerName != null -> "Incoming call from $callerName ($number)"
            else -> "Incoming call: ${number.ifBlank { "Unknown" }}"
        }

        /** Notification body: the SMS text, or the time the call came in. */
        fun body(): String =
            if (isCall) "Called at " + SimpleDateFormat("HH:mm, dd/MM/yyyy", Locale.getDefault()).format(Date(time))
            else text
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, "queue").apply { mkdirs() }

    fun file(ctx: Context, name: String) = File(dir(ctx), name)

    /** Oldest first: new names start with a zero-padded timestamp. */
    fun names(ctx: Context): List<String> =
        dir(ctx).list()?.filter { it.endsWith(".enc") }?.sorted() ?: emptyList()

    /** Encrypts first, then writes. Plaintext never reaches disk. [viaLinphone] false: only the other ways. */
    fun add(ctx: Context, kind: String, number: String, timeMillis: Long, text: String, viaLinphone: Boolean = true) {
        val payload = "$kind\n$number\n$timeMillis\n$text".toByteArray(Charsets.UTF_8)
        val name = "%013d-%s.enc".format(System.currentTimeMillis(), UUID.randomUUID())
        val tmp = File(dir(ctx), "$name.tmp")
        tmp.writeBytes(Crypto.encrypt(KeyStoreKey.get(ctx), payload))
        // Linphone, or else Bark, gets the first try: reserve the message before the Shortcut can see it.
        val linphone = viaLinphone && LinphoneHub.isActive(ctx) && LinphoneHub.isConnected && LanHub.claimForPush(name)
        val bark = !linphone && BarkPush.reserve(ctx, name)
        // Rename so a half-written file is never picked up as a message.
        if (!tmp.renameTo(File(dir(ctx), name))) {
            if (bark || linphone) LanHub.pushFinished(name)
            error("rename failed")
        }
        dispatch(ctx, name, bark, linphone)
    }

    /**
     * Decrypts one queued file. Returns null if it is missing or unreadable.
     * Understands both the current "kind\nnumber\ntime\ntext" layout and the
     * older "number\ntime\ntext" one.
     */
    fun read(ctx: Context, name: String): Item? {
        val f = file(ctx, name)
        if (!f.exists()) return null
        val parts = try {
            String(Crypto.decrypt(KeyStoreKey.get(ctx), f.readBytes()), Charsets.UTF_8).split("\n")
        } catch (e: Exception) {
            return null
        }
        if (parts.size < 3) return null
        val hasKind = parts.size >= 4 && (parts[0] == "SMS" || parts[0] == "CALL")
        return if (hasKind) {
            Item(parts[0], parts[1], parts[2].toLongOrNull() ?: System.currentTimeMillis(),
                parts.subList(3, parts.size).joinToString("\n"))
        } else {
            Item("SMS", parts[0], parts[1].toLongOrNull() ?: System.currentTimeMillis(),
                parts.subList(2, parts.size).joinToString("\n"))
        }
    }

    fun delete(ctx: Context, name: String) {
        file(ctx, name).delete()
    }

    /** Hands a new message to whichever delivery method is selected. [bark], [linphone]: who has reserved it. */
    private fun dispatch(ctx: Context, name: String, bark: Boolean, linphone: Boolean) {
        val store = Store(ctx)
        when {
            store.isReceiver() -> Unit // no SIM: nothing to forward
            store.isPairSender() -> {
                PairService.start(ctx)
                SenderHub.pushQueue(ctx)
            }
            store.isLan() -> {
                LanService.start(ctx)
                when {
                    linphone -> LinphoneHub.push(ctx, name)
                    bark -> BarkPush.send(ctx, name)
                    else -> LanHub.signal()
                }
            }
            else -> enqueueEmail(ctx, name)
        }
    }

    /**
     * Re-applies the selected delivery method to everything still on disk
     * (after saving settings, on boot, or from "Retry queued messages").
     */
    fun resume(ctx: Context) {
        val store = Store(ctx)
        val usesPairService = store.isReceiver() || store.isPairSender()
        if (!store.isLan()) LanService.stop(ctx)
        if (!usesPairService) PairService.stop(ctx)
        when {
            usesPairService -> {
                // Email jobs that are still scheduled would just exit; drop them.
                WorkManager.getInstance(ctx.applicationContext).cancelAllWorkByTag(EMAIL_WORK_TAG)
                PairService.start(ctx)
                if (!store.isReceiver()) SenderHub.pushQueue(ctx)
            }
            store.isLan() -> {
                WorkManager.getInstance(ctx.applicationContext).cancelAllWorkByTag(EMAIL_WORK_TAG)
                LanService.start(ctx)
                LinphoneHub.reconnect(ctx)
                LanHub.signal()
                // With Linphone connected, what is waiting goes there; Bark is the backup.
                if (!LinphoneHub.isActive(ctx) || !LinphoneHub.isConnected) BarkPush.flush(ctx)
            }
            else -> names(ctx).forEach { enqueueEmail(ctx, it) }
        }
    }

    private fun enqueueEmail(ctx: Context, name: String) {
        val req = OneTimeWorkRequestBuilder<SendWorker>()
            .setInputData(workDataOf(KEY_FILE to name))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(EMAIL_WORK_TAG)
            .build()
        // KEEP: if this message already has live work, don't duplicate it.
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, req)
    }
}
