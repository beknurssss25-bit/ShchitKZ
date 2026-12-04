package kz.shield.app

import java.net.URI

/**
 * Нормализация адреса сервера.
 * Без схемы: для адресов локальной сети (localhost, 10.*, 192.168.*, 172.16–31.*) — http, иначе — https.
 * http разрешён ТОЛЬКО для адресов локальной сети: чеки и звук не уходят в интернет без шифрования.
 * Пробелы обрезаются, конечный слэш снимается. Пустая строка = «адрес не задан» (это допустимо).
 */
object ServerUrl {
    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * @return нормализованный адрес без конечного /; "" если поле пустое; null если строка не является адресом.
     */
    fun normalize(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        // Часто копируют адрес со слэшем в конце или с пробелом.
        s = s.trimEnd('/')
        if (!s.contains("://")) {
            val host = s.substringBefore('/').substringBefore(':')
            val scheme = if (isLocalHost(host)) "http" else "https"
            s = "$scheme://$s"
        }
        val uri = try { URI(s) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (host.isBlank() || !isValidHost(host)) return null
        if (scheme == "http" && !isPrivateHost(host)) return null
        val port = if (uri.port != -1) ":${uri.port}" else ""
        val path = uri.path?.trimEnd('/') ?: ""
        return "$scheme://$host$port$path"
    }

    private fun isLocalHost(host: String): Boolean = isPrivateHost(host)

    /** localhost, 127.*, 10.*, 192.168.*, 172.16–31.*, 169.254.*, ::1 — адреса телефона/эмулятора/локальной сети. */
    fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase().trim().trim('[', ']')
        if (h == "localhost" || h == "::1" || h == "0.0.0.0") return true
        if (!IPV4.matches(h)) return false
        val o = h.split('.').map { it.toIntOrNull() ?: return false }
        if (o.any { it > 255 }) return false
        return o[0] == 127 || o[0] == 10 || (o[0] == 192 && o[1] == 168) ||
            (o[0] == 172 && o[1] in 16..31) || (o[0] == 169 && o[1] == 254)
    }

    /** Пробелы и строка без точки (кроме localhost/IP локальной сети) — не адрес. Буквы любых алфавитов допустимы в метке (IDN). */
    private fun isValidHost(host: String): Boolean {
        val h = host.trim().trim('[', ']')
        if (h.isEmpty() || h.any { it.isWhitespace() || it == '<' || it == '>' || it == '"' || it == '\'' || it == '/' || it == '\\' }) return false
        if (isLocalHost(h) || IPV4.matches(h)) return true
        if ('.' !in h) return false
        return h.split('.').all { label ->
            label.isNotEmpty() && !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }
}
