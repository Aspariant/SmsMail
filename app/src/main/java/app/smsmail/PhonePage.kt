package app.smsmail

import android.content.Context

/** The phone page and its audio worklet, read once from res/raw. */
object PhonePage {
    @Volatile private var page: ByteArray? = null
    @Volatile private var workletJs: ByteArray? = null

    fun html(ctx: Context): ByteArray =
        page ?: load(ctx, R.raw.phone_page).also { page = it }

    fun worklet(ctx: Context): ByteArray =
        workletJs ?: load(ctx, R.raw.phone_worklet).also { workletJs = it }

    private fun load(ctx: Context, id: Int): ByteArray =
        ctx.resources.openRawResource(id).use { it.readBytes() }
}
