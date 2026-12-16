package app.smsmail

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Notifications on the receiver: new texts, missed calls, the ringing call. */
object ReceiverNotify {
    private const val CH_SMS = "rx_sms"
    private const val CH_MISSED = "rx_missed"
    private const val CH_RING = "rx_ring"
    private const val CH_ON_PHONE = "rx_on_phone"
    const val ID_RING = 10
    private const val ID_ON_PHONE = 11

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun sms(ctx: Context, msg: JSONObject) {
        val number = msg.optString("number")
        val name = msg.optString("name").ifEmpty { Contacts.nameFor(ctx, number) ?: number }
        val thread = msg.optLong("thread", -1)
        val open = PendingIntent.getActivity(
            ctx, (thread.toInt() and 0xFFFF) + 1000,
            ThreadActivity.intent(ctx, thread, number, name),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Compat.notificationBuilder(ctx, CH_SMS, "Text messages", "Texts arriving on your SIM phone", important = true)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(name)
            .setContentText(msg.optString("text"))
            .setStyle(Notification.BigTextStyle().bigText(msg.optString("text")))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(msg.optLong("time", System.currentTimeMillis()))
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_MESSAGE)
        nm(ctx).notify("sms", number.hashCode(), b.build())
    }

    fun cancelSms(ctx: Context, number: String) = nm(ctx).cancel("sms", number.hashCode())

    fun missedCall(ctx: Context, number: String, name: String, time: Long) {
        val who = name.ifEmpty { Contacts.nameFor(ctx, number) ?: number }
        val open = PendingIntent.getActivity(
            ctx, 2, DialerActivity.intent(ctx, number),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Compat.notificationBuilder(ctx, CH_MISSED, "Missed calls", "Calls to your SIM phone you didn't pick up", important = true)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle("Missed call: $who")
            .setContentText(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(time)) +
                if (who != number) "  $number" else "")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(time)
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(if (Build.VERSION.SDK_INT >= 31) "missed_call" else Notification.CATEGORY_CALL)
        nm(ctx).notify("missed", (number + time).hashCode(), b.build())
    }

    /** Heads-up / full-screen incoming call with Answer and Decline. */
    @Suppress("DEPRECATION")
    fun ringing(ctx: Context, who: String, number: String): Notification {
        val full = PendingIntent.getActivity(ctx, 3, CallActivity.intent(ctx, null),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT)
        val answer = PendingIntent.getActivity(ctx, 4, CallActivity.intent(ctx, CallActivity.ACTION_ANSWER),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT)
        val decline = PendingIntent.getBroadcast(ctx, 5,
            Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.DECLINE),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Compat.notificationBuilder(ctx, CH_RING, "Incoming calls", "Calls ringing on your SIM phone",
            important = true, silent = true)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(who)
            .setContentText(if (who != number) "Incoming call  $number" else "Incoming call")
            .setContentIntent(full)
            .setFullScreenIntent(full, true)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", decline)
            .addAction(android.R.drawable.sym_action_call, "Answer", answer)
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_CALL)
        return b.build()
    }

    fun showRinging(ctx: Context, who: String, number: String) = nm(ctx).notify(ID_RING, ringing(ctx, who, number))

    /** A call is going on the SIM phone itself; the call bridge can bring it here. */
    fun showOnPhone(ctx: Context, who: String) {
        val take = PendingIntent.getActivity(ctx, 6, CallActivity.intent(ctx, CallActivity.ACTION_TAKE_OVER),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Compat.notificationBuilder(ctx, CH_ON_PHONE, "Calls on the SIM phone",
            "A call you can move to this phone through the call bridge")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_on_hold)
            .setContentTitle("Call on your SIM phone")
            .setContentText(if (who.isNotEmpty()) "$who. Tap to take it over here." else "Tap to take it over here.")
            .setContentIntent(take)
            .setOngoing(true)
            .addAction(android.R.drawable.sym_action_call, "Take over", take)
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_CALL)
        nm(ctx).notify(ID_ON_PHONE, b.build())
    }

    fun cancelOnPhone(ctx: Context) = nm(ctx).cancel(ID_ON_PHONE)
    fun cancelRinging(ctx: Context) = nm(ctx).cancel(ID_RING)
}
