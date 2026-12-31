package app.smsmail

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager

/**
 * Controls the SIM phone's real (cellular) calls on behalf of the receiver.
 *
 *  - Answer: Android 8+ (ANSWER_PHONE_CALLS), or Android 5+ with root (RootSetup, RootPipe).
 *  - Hang up / decline: Android 9+ (ANSWER_PHONE_CALLS); older versions use a
 *    hidden telephony method that works on most phones.
 *  - Place a call: every version (CALL_PHONE).
 * Each returns null on success or a short reason it could not.
 */
object CallControl {

    fun canAnswer(ctx: Context) = canAnswerAsSystem(ctx) || canAnswerAsRoot(ctx) || Build.VERSION.SDK_INT >= 26 &&
        Compat.hasPermission(ctx, Manifest.permission.ANSWER_PHONE_CALLS)

    private fun canAnswerAsRoot(ctx: Context) = Build.VERSION.SDK_INT < 26 && RootPipe.isOn(ctx)

    /** Before Android 8 the same call existed, but only for system apps. */
    private fun canAnswerAsSystem(ctx: Context) = Build.VERSION.SDK_INT in 21..25 &&
        Compat.hasPermission(ctx, "android.permission.MODIFY_PHONE_STATE")

    /** Why this phone can't answer whatever its permissions, for the settings screens; "" if it can. */
    fun answerLimit(ctx: Context): String = when {
        Build.VERSION.SDK_INT >= 26 || canAnswerAsSystem(ctx) || canAnswerAsRoot(ctx) -> ""
        Build.VERSION.SDK_INT >= 21 -> "\nAnswering from the other phone needs Android 8+, or root call audio on this phone."
        else -> "\nAndroid 8+ is needed to answer calls from the other phone."
    }

    fun canDial(ctx: Context) = Compat.hasPermission(ctx, Manifest.permission.CALL_PHONE)

    fun answer(ctx: Context): String? {
        if (!canAnswer(ctx)) {
            return if (Build.VERSION.SDK_INT < 26) "Answering remotely needs Android 8 or newer (or root) on the SIM phone"
            else "The SIM phone has no permission to answer calls"
        }
        if (Build.VERSION.SDK_INT < 26 && !canAnswerAsSystem(ctx)) return RootPipe.answer()
        return try {
            TelecomAnswer.answer(ctx); null
        } catch (e: Exception) {
            "Could not answer: ${e.javaClass.simpleName}"
        }
    }

    // The reflection below only runs on Android 8.1 and older, where it is allowed.
    @SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi")
    fun hangUp(ctx: Context): String? {
        if (Build.VERSION.SDK_INT >= 28) {
            if (!Compat.hasPermission(ctx, Manifest.permission.ANSWER_PHONE_CALLS)) {
                return "The SIM phone has no permission to end calls"
            }
            return try {
                if (Telecom28.end(ctx)) null else "No call to end"
            } catch (e: Exception) {
                "Could not hang up: ${e.javaClass.simpleName}"
            }
        }
        return try {
            // Android 4.1–8.1: ITelephony.endCall(), hidden but present on almost every phone.
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val getIt = tm.javaClass.getDeclaredMethod("getITelephony").apply { isAccessible = true }
            val it = getIt.invoke(tm) ?: return "Phone service unavailable"
            it.javaClass.getMethod("endCall").invoke(it)
            null
        } catch (e: Exception) {
            "This phone doesn't allow ending calls from an app"
        }
    }

    @SuppressLint("MissingPermission")
    fun dial(ctx: Context, number: String): String? {
        if (!canDial(ctx)) return "The SIM phone has no permission to make calls"
        val clean = number.filter { it.isDigit() || it in "+*#," }
        if (clean.isEmpty()) return "Empty number"
        return try {
            if (Build.VERSION.SDK_INT >= 23) {
                // No activity needed, so this also works while the SIM phone is locked in a bag.
                Telecom23.place(ctx, clean)
            } else {
                ctx.startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", clean, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            null
        } catch (e: Exception) {
            "Could not place the call: ${e.javaClass.simpleName}"
        }
    }

    /** Best effort: turn the SIM phone's speaker on/off for the current call. */
    @Suppress("DEPRECATION")
    fun speaker(ctx: Context, on: Boolean) {
        try {
            (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isSpeakerphoneOn = on
        } catch (_: Exception) { }
    }

    @TargetApi(23)
    private object Telecom23 {
        @SuppressLint("MissingPermission")
        fun place(ctx: Context, number: String) {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            tm.placeCall(Uri.fromParts("tel", number, null), Bundle())
        }
    }

    @TargetApi(26) // public since 26, there since 21
    private object TelecomAnswer {
        @SuppressLint("MissingPermission")
        fun answer(ctx: Context) {
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).acceptRingingCall()
        }
    }

    @TargetApi(28)
    private object Telecom28 {
        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        fun end(ctx: Context): Boolean =
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).endCall()
    }
}
