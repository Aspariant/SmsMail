package app.smsmail

/** The text side of the Linphone link: addresses, which chat a number belongs to, and commands typed in a chat. */
object LinphoneText {
    const val DOMAIN = "sip.linphone.org"

    /** "name", "name@server" or "sip:name@server;…" as name and server; null if it isn't an address. */
    fun address(input: String): Pair<String, String>? {
        val s = input.trim().removePrefix("sips:").removePrefix("sip:").substringBefore(';').substringBefore('?')
        val user = s.substringBefore('@').trim()
        val domain = if ('@' in s) s.substringAfter('@').trim().trimEnd('.') else DOMAIN
        val ok = Regex("[A-Za-z0-9+._~!$&'()*=%-]{1,100}").matches(user) &&
            Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,250}[A-Za-z0-9])?(:\\d{1,5})?").matches(domain)
        return if (ok) user to domain.lowercase() else null
    }

    /**
     * One chat per correspondent: the same phone number written differently
     * (+966 5…, 05…) must end up in the same chat. Names ("MyBank") are kept as they are.
     */
    fun chatKey(number: String): String {
        val digits = number.filter { it.isDigit() }
        val isNumber = digits.length >= 3 && number.none { it.isLetter() }
        return when {
            !isNumber -> "@" + number.trim().lowercase()
            digits.length >= 9 -> digits.takeLast(9)
            else -> digits
        }
    }

    /** What the user typed as a phone number, cleaned up; null if it isn't one. */
    fun phoneNumber(s: String): String? {
        val t = s.trim()
        if (t.isEmpty() || t.any { !it.isDigit() && it !in "+*#-(). \u200e\u200f\u202a\u202c\u00a0" }) return null
        val n = t.filter { it.isDigit() || it in "+*#" }
        return n.takeIf { it.count { c -> c.isDigit() } >= 3 && it.lastIndexOf('+') <= 0 }
    }

    /** "call", however it is capitalised. "call." (or anything longer) is sent as a text. */
    fun isCallCommand(text: String) = text.trim().equals("call", ignoreCase = true)

    sealed class Command {
        class Call(val who: String) : Command()
        class Open(val who: String) : Command()
        object Help : Command()
    }

    /** A message in the "SmsMail" chat: "call 055…", "call Sara", "055…" or "Sara". */
    fun command(text: String): Command {
        val t = text.trim()
        val call = Regex("^call\\s+(\\S.*)$", RegexOption.IGNORE_CASE).find(t)
        return when {
            call != null -> Command.Call(call.groupValues[1].trim())
            t.isEmpty() || t.length > 60 || '\n' in t || t.lowercase() in setOf("help", "?", "call", "hi", "hello") -> Command.Help
            else -> Command.Open(t)
        }
    }

    /** Header text for the caller's name: quoted, one line, nothing that could end the quotes. */
    fun quoted(name: String): String =
        "\"" + name.replace(Regex("[\\p{Cntrl}\"\\\\<>]"), " ").trim().take(80) + "\""

    const val HELP = "This chat controls SmsMail.\n\n" +
        "• Send a number or a contact's name to open a chat with them.\n" +
        "• Send \"call\" and a number or name to call them, for example: call 0123456789\n\n" +
        "In a contact's chat, what you write goes out as a text from your SIM. Send just \"call\" there to call them."
}
