package app.smsmail

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent

/**
 * Carries the voice of a cellular call between the SIM phone and the receiver.
 *
 * Android does not let ordinary apps hear or speak into a phone call, so how
 * much works depends on what the SIM phone allows:
 *
 *  - "system": the SIM phone is rooted and SmsMail is a privileged system app
 *    (RootSetup). It reads the caller straight from the call and, where the
 *    phone's audio driver has a way (RootAudio), plays the receiver's voice
 *    straight into it. Clear audio, no speaker needed. On Broadcom phones root
 *    access alone is enough (RootPipe).
 *  - "speaker": the SmsMail accessibility service is on (Android lets an
 *    accessibility service use the microphone during a call). The SIM phone
 *    switches the call to speakerphone, its microphone picks up the caller
 *    and its speaker plays the receiver's voice into the call. Works on most
 *    phones but sounds like a speakerphone, with some echo, and the SIM phone
 *    must not be muffled in a bag.
 *  - "none": calls can be rung, answered, declined, dialled and hung up from
 *    the receiver, but the conversation happens on the SIM phone.
 *
 * With the ESP32 call bridge (BridgeHub) none of this is used: the bridge
 * carries the call as a Bluetooth headset would.
 */
object CallBridge {
    const val MODE_SYSTEM = "system"
    const val MODE_SPEAKER = "speaker"
    const val MODE_NONE = "none"

    fun mode(ctx: Context): String = when {
        RootPipe.isOn(ctx) || hasMic(ctx) && hasSystemAudio(ctx) -> MODE_SYSTEM
        hasMic(ctx) && BridgeAccessibility.isEnabled(ctx) -> MODE_SPEAKER
        else -> MODE_NONE
    }

    private fun hasMic(ctx: Context) = Compat.hasPermission(ctx, Manifest.permission.RECORD_AUDIO)

    private fun hasSystemAudio(ctx: Context) =
        Compat.hasPermission(ctx, "android.permission.CAPTURE_AUDIO_OUTPUT") ||
            Compat.hasPermission(ctx, "android.permission.CALL_AUDIO_INTERCEPTION")

    /** Starts carrying audio for the active call; null if this phone can't. */
    fun open(ctx: Context, onFrame: (ByteArray) -> Unit): AudioPipe? = when (mode(ctx)) {
        MODE_SYSTEM -> RootAudio.open(ctx, onFrame) ?: openSpeaker(ctx, onFrame)
        MODE_SPEAKER -> openSpeaker(ctx, onFrame)
        else -> null
    }

    /** How the call that is open now is carried (root may have fallen back to the speaker). */
    fun openMode(): String = if (RootAudio.current != null) MODE_SYSTEM else MODE_SPEAKER

    /** The mode in words, for the SIM phone's settings and status screens. */
    fun describe(ctx: Context): String = when (mode(ctx)) {
        MODE_SYSTEM -> RootAudio.expected(ctx).let {
            if (it == RootAudio.Route.LISTEN_ONLY) "root: you hear the caller, but this phone has no known way to play your voice into the call"
            else "root: direct call audio (${it.title})"
        }
        MODE_SPEAKER -> "speakerphone relay (accessibility on)"
        else -> "off: calls ring and can be answered on the other phone, but you talk on this one"
    }

    private fun openSpeaker(ctx: Context, onFrame: (ByteArray) -> Unit): AudioPipe? {
        if (!hasMic(ctx)) return null
        SpeakerCall.begin(ctx)
        // Unprocessed microphone: echo cancelling would remove the caller we want to hear.
        val rec = AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            ?: AudioPipe.newRecord(MediaRecorder.AudioSource.MIC)
        val track = rec?.let { AudioPipe.newVoiceTrack() }
        if (rec == null || track == null) { rec?.release(); SpeakerCall.end(ctx); return null }
        Log.i(TAG, "speaker mode: mic source ${rec.audioSource}")
        return AudioPipe(rec, track, onFrame).also { it.start() }
    }

    /** Undoes what [open] changed on the SIM phone (speaker, volume). */
    fun close(ctx: Context) {
        if (RootAudio.current != null) RootAudio.close(ctx) else SpeakerCall.end(ctx)
    }

    const val TAG = "SmsMailAudio"

    /**
     * Puts the cellular call on speakerphone at full volume for "speaker" mode.
     *
     * AudioManager.setSpeakerphoneOn is ignored during a cellular call on
     * Android 12+ (the phone app owns the call's audio route), so if it does
     * not take, the in-call screen is brought up and the accessibility service
     * presses its Speaker button, the same as the user would.
     */
    private object SpeakerCall {
        @Volatile private var job: Thread? = null
        private var savedVolume = -1

        fun begin(ctx: Context) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try {
                savedVolume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0)
            } catch (_: Exception) { }
            CallControl.speaker(ctx, true)
            job?.interrupt()
            job = Thread({ enforce(ctx.applicationContext, am) }, "smsmail-speaker").apply { start() }
        }

        fun end(ctx: Context) {
            job?.interrupt(); job = null
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            CallControl.speaker(ctx, false)
            if (savedVolume >= 0) {
                try { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, savedVolume, 0) } catch (_: Exception) { }
                savedVolume = -1
            }
        }

        private fun enforce(ctx: Context, am: AudioManager) {
            var wake: android.os.PowerManager.WakeLock? = null
            try {
                val deadline = System.currentTimeMillis() + 10_000
                var lastPress = 0L
                Thread.sleep(400)
                while (System.currentTimeMillis() < deadline) {
                    if (isOn(am)) { Log.i(TAG, "speaker on"); return }
                    val now = System.currentTimeMillis()
                    if (now - lastPress > 1_500) {
                        if (wake == null) wake = wakeScreen(ctx)
                        showInCallScreen(ctx)
                        Thread.sleep(500)
                        if (isOn(am)) { Log.i(TAG, "speaker on"); return }
                        val pressed = BridgeAccessibility.pressSpeaker()
                        Log.i(TAG, "speaker button pressed=$pressed")
                        lastPress = System.currentTimeMillis()
                    }
                    Thread.sleep(300)
                }
                Log.w(TAG, "could not turn the speaker on")
            } catch (_: InterruptedException) {
            } finally {
                try { wake?.release() } catch (_: Exception) { }
            }
        }

        fun isOn(am: AudioManager): Boolean = try {
            if (Build.VERSION.SDK_INT >= 31) am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            else @Suppress("DEPRECATION") am.isSpeakerphoneOn
        } catch (_: Exception) { false }

        @Suppress("DEPRECATION")
        private fun wakeScreen(ctx: Context): android.os.PowerManager.WakeLock? = try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "smsmail:speaker").apply { acquire(12_000) }
        } catch (_: Exception) { null }

        @android.annotation.SuppressLint("MissingPermission")
        private fun showInCallScreen(ctx: Context) {
            if (Build.VERSION.SDK_INT < 23) return
            try {
                (ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager).showInCallScreen(false)
            } catch (_: Exception) { }
        }
    }
}

/**
 * While it is switched on (Settings → Accessibility → SmsMail call audio),
 * Android allows SmsMail to use the microphone during a phone call, which the
 * "speaker" call-audio mode needs. When a call is relayed it also presses the
 * phone app's own Speaker button, because apps can't put a cellular call on
 * speaker any other way on Android 12+. It looks at nothing else.
 */
class BridgeAccessibility : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    /** Finds the call screen's Speaker button and clicks it; true if clicked. */
    private fun clickSpeaker(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= 21) try { windows?.forEach { w -> w.root?.let { roots += it } } } catch (_: Exception) { }
        rootInActiveWindow?.let { roots += it }
        for (root in roots) {
            if (root.packageName?.toString() == packageName) continue
            val node = find(root, 0) ?: continue
            if (node.isChecked || node.isSelected) return true
            var n: AccessibilityNodeInfo? = node
            while (n != null && !n.isClickable) n = n.parent
            if (n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
        }
        return false
    }

    private fun find(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (isSpeaker(node)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            find(c, depth + 1)?.let { return it }
        }
        return null
    }

    private fun isSpeaker(n: AccessibilityNodeInfo): Boolean {
        val id = if (Build.VERSION.SDK_INT >= 18) n.viewIdResourceName?.lowercase() ?: "" else ""
        if ("speaker" in id) return true
        val label = ((n.contentDescription ?: n.text)?.toString() ?: "").trim().lowercase()
        return label.isNotEmpty() && label.length < 30 && SPEAKER_WORDS.any { label.startsWith(it) }
    }

    companion object {
        @Volatile private var instance: BridgeAccessibility? = null

        /** "Speaker" as call screens label it, in common languages. */
        private val SPEAKER_WORDS = listOf(
            "speaker", "hoparlör", "altavoz", "haut-parleur", "lautsprecher", "altoparlante",
            "alto-falante", "viva-voz", "luidspreker", "głośnik", "динамик", "громкая",
            "مكبر", "سماعة خارجية", "बोलने", "スピーカー", "스피커", "扬声器", "免提", "擴音", "pengeras"
        )

        /** Presses the in-call screen's Speaker button (call from a background thread). */
        fun pressSpeaker(): Boolean {
            val svc = instance ?: return false
            val done = java.util.concurrent.CountDownLatch(1)
            var ok = false
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                ok = try { svc.clickSpeaker() } catch (_: Exception) { false }
                done.countDown()
            }
            done.await(2, java.util.concurrent.TimeUnit.SECONDS)
            return ok
        }

        fun isEnabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, BridgeAccessibility::class.java)
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            return list.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
