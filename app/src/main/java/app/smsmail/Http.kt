package app.smsmail

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.security.MessageDigest

/** One HTTP/1.1 request line plus headers. Bodies are not used by SmsMail's servers. */
class HttpRequest(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>) {
    /** The access key, from ?key=… or an X-Key header. */
    val key: String? get() = query["key"] ?: headers["x-key"]
}

/** The bits of HTTP both local servers (Shortcut and phone page) share. */
object Http {
    private const val MAX_LINE = 4096
    private const val MAX_HEADERS = 50

    fun read(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        repeat(MAX_HEADERS) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) {
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = if ('?' in target) parseQuery(target.substringAfter('?')) else emptyMap()
                return HttpRequest(parts[0], path, query, headers)
            }
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return null
    }

    fun reply(out: OutputStream, code: Int, type: String, body: ByteArray, extraHeaders: Map<String, String> = emptyMap()) {
        val status = when (code) {
            200 -> "OK"; 302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
            else -> "Error"
        }
        val head = StringBuilder("HTTP/1.1 $code $status\r\n")
            .append("Content-Type: $type\r\n")
            .append("Content-Length: ${body.size}\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Connection: close\r\n")
        extraHeaders.forEach { (k, v) -> head.append("$k: $v\r\n") }
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    fun reply(out: OutputStream, code: Int, type: String, body: String, extraHeaders: Map<String, String> = emptyMap()) =
        reply(out, code, "$type; charset=utf-8", body.toByteArray(Charsets.UTF_8), extraHeaders)

    /** Constant-time comparison, so the key can't be guessed from response times. */
    fun keyMatches(given: String?, expected: String): Boolean =
        given != null && MessageDigest.isEqual(given.trim().toByteArray(), expected.toByteArray())

    /** Builds "http://host:port" from a Host header, if it looks sane. */
    fun hostBase(scheme: String, host: String?): String? =
        host?.takeIf { it.matches(Regex("^[A-Za-z0-9.\\-]+(:[0-9]{1,5})?$")) }?.let { "$scheme://$it" }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.isNotEmpty() }.associate {
            dec(it.substringBefore('=')) to dec(it.substringAfter('=', ""))
        }

    private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) throw IOException("line too long")
            sb.append(b.toChar())
        }
    }
}
