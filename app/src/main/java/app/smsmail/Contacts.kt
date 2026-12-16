package app.smsmail

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract

object Contacts {
    /**
     * Name of the saved contact with this phone number, or null when there is
     * none, the number is hidden, or the Contacts permission is not granted.
     * PhoneLookup matches numbers loosely, so "+9665…" also finds "05…".
     */
    fun nameFor(ctx: Context, number: String?): String? {
        if (number.isNullOrBlank() || number == "Unknown") return null
        if (!Compat.hasPermission(ctx, Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.let { c ->
                try {
                    if (c.moveToFirst()) c.getString(0) else null
                } finally {
                    c.close()
                }
            }
                // One line only: the name goes into a notification title and an email subject.
                ?.replace(Regex("\\p{Cntrl}"), " ")?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Name and number of a phone number the user picked in the system contact
     * picker (Intent.ACTION_PICK on Phone.CONTENT_URI). The picker grants
     * access to that one entry, so no Contacts permission is needed.
     */
    fun fromPick(ctx: Context, uri: Uri?): Pair<String, String>? {
        if (uri == null) return null
        return try {
            ctx.contentResolver.query(
                uri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) (c.getString(0) ?: "") to (c.getString(1) ?: "") else null
            }?.takeIf { it.second.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** Intent that opens the system contact picker for a phone number. */
    fun pickIntent() = android.content.Intent(
        android.content.Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI
    )
}
