package app.smsmail

import android.util.Log
import org.linphone.core.AudioDevice
import org.linphone.core.Core

/**
 * The sound card Linphone uses for relayed calls (src/main/cpp/callcard.c). It has
 * no microphone or speaker: Linphone records what [put] gives it, and what it
 * plays comes out of [take]. 16 kHz mono 16-bit PCM.
 */
object LinphoneCard {
    private const val DRIVER = "SmsMail"

    /** Before anything else of Linphone is used: some phones hang without it (fopen in callcard.c). */
    fun load() = System.loadLibrary("smsmailcard")

    /** Adds the card to [core] and makes it the only one used; false if that didn't work. */
    fun attach(core: Core): Boolean {
        try {
            load()
            val factory = core.mediastreamerFactory
            val native = factory.javaClass.getDeclaredField("mNativePtr").apply { isAccessible = true }.getLong(factory)
            if (native == 0L || !register(native)) return false
        } catch (e: Throwable) {
            Log.w(CallBridge.TAG, "Linphone sound card: $e")
            return false
        }
        core.reloadSoundDevices()
        val card = find(core) ?: return false
        core.defaultInputAudioDevice = card
        core.defaultOutputAudioDevice = card
        core.inputAudioDevice = card
        core.outputAudioDevice = card
        return true
    }

    fun find(core: Core): AudioDevice? = core.extendedAudioDevices.firstOrNull { it.driverName == DRIVER }

    @JvmStatic private external fun register(factory: Long): Boolean

    /** The caller's voice, for the iPhone. */
    @JvmStatic external fun put(pcm: ByteArray)

    /** Fills [pcm] with the iPhone's voice, waiting up to [waitMs]; false if there wasn't enough. */
    @JvmStatic external fun take(pcm: ByteArray, waitMs: Int): Boolean

    /** Drops what is left of an earlier call. */
    @JvmStatic external fun clear()
}
