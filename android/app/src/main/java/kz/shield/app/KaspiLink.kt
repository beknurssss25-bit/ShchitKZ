package kz.shield.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.text.Normalizer

/**
 * Ссылки на чеки без сети: поиск ссылки в тексте СМС/уведомления/буфера и проверка домена.
 * Правила совпадают с сервером (server/app/receipt_url.py): настоящий — только kaspi.kz и его поддомены
 * на стандартном порту; похожие (kaspi-kz.top, kaspl.kz, kaspi.kz.secure-pay.top, punycode, кириллица) — подделка.
 */
object KaspiLink {
    private val URL_RE = Regex("""(?:https?://|www\.)[^\s<>"'«»]+|\b[a-z0-9][a-z0-9.\-]*\.[a-z]{2,}(?:/[^\s<>"'«»]*)?""", RegexOption.IGNORE_CASE)
    private val SCHEME_RE = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
    private val SHORTENERS = setOf("bit.ly", "tinyurl.com", "clck.ru", "goo.gl", "t.co", "cutt.ly", "is.gd", "u.to", "vk.cc", "tiny.cc", "rb.gy", "shorturl.at")
    private val HOMO = mapOf('0' to 'o', '1' to 'i', 'l' to 'i', '3' to 'e', '4' to 'a', '5' to 's', '@' to 'a', '$' to 's')

    /** Все ссылки из текста в порядке появления (без завершающей пунктуации). */
    fun findLinks(text: String?): List<String> =
        URL_RE.findAll(text ?: "").map { it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', '»') }
            .filter { it.contains('.') && !it.matches(Regex("[\\d.]+")) }.toList()

    /** Главная ссылка из текста: похожие на официальный домен впереди, среди них — с путём или схемой. С https://, если схемы нет. */
    fun extract(text: String?): String? {
        val found = findLinks(text)
        if (found.isEmpty()) return null
        val u = found.withIndex().sortedWith(compareBy(
            { if (kaspiish(it.value)) 0 else 1 },
            { if (it.value.contains("://") || it.value.contains('/')) 0 else 1 },
            { it.index },
        )).first().value
        return if (SCHEME_RE.containsMatchIn(u)) u else "https://$u"
    }

    private fun kaspiish(u: String): Boolean { val l = u.lowercase(); return "kasp" in l || "xn--" in l }

    /**
     * Есть ли в тексте ссылка, которую стоит проверить как чек: официальная или похожая на неё.
     * Остальные ссылки из СМС на сервер не отправляются (приватность).
     */
    fun candidate(text: String?): String? {
        val u = extract(text) ?: return null
        val v = classify(u).verdict
        return if (v == "official" || v == "lookalike") u else null
    }

    private val RECEIPT_WORDS = Regex("(?i)чек|квитанц|receipt|чегі|түбіртек|перевел|перевод|аударым")
    private val RECEIPT_PATH = Regex("(?i)receipt|cheque|check|chek|/qr|transfer")

    /**
     * Для «Поделиться»: это похоже на ссылку на чек? Подделка — всегда (красное предупреждение);
     * настоящий kaspi.kz — если в тексте/адресе есть признаки чека (kaspi.kz/shop остаётся проверкой ссылки).
     */
    fun receiptLike(text: String?): String? {
        val u = candidate(text) ?: return null
        if (classify(u).verdict == "lookalike") return u
        return if (RECEIPT_WORDS.containsMatchIn(text ?: "") || RECEIPT_PATH.containsMatchIn(u)) u else null
    }

    fun host(url: String): String = try {
        URI(url.trim().replace(" ", "%20")).host?.lowercase()?.trimEnd('.') ?: rawHost(url)
    } catch (_: Exception) { rawHost(url) }

    private fun rawHost(url: String) =
        Regex("^(?:[a-zA-Z]+://)?(?:[^@/]*@)?([^/:?#]+)").find(url.trim())?.groupValues?.get(1)?.lowercase()?.trimEnd('.') ?: ""

    fun isOfficial(host: String): Boolean { val h = host.lowercase().trimEnd('.'); return h == "kaspi.kz" || h.endsWith(".kaspi.kz") }

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    fun isLookalike(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h.isEmpty() || isOfficial(h)) return false
        if (h.startsWith("xn--") || ".xn--" in h || h.any { it.code > 127 }) return true
        val flat = Normalizer.normalize(h, Normalizer.Form.NFKC).map { HOMO[it] ?: it }.joinToString("")
        if ("kaspi" in flat.replace("-", "").replace(".", "") || "kasp" in flat) return true
        return flat.split('.', '-').any { it.length in 4..7 && lev(it, "kaspi") <= 1 }
    }

    data class Info(val url: String, val host: String, val verdict: String, val short: Boolean)

    /** official / lookalike / other / invalid — как classify() на сервере (без сетевых эвристик). */
    fun classify(url: String): Info {
        val u = url.trim()
        var host = ""; var port = -1; var user: String? = null
        try { val uri = URI(u); host = uri.host?.lowercase()?.trimEnd('.') ?: ""; port = uri.port; user = uri.rawUserInfo } catch (_: Exception) { }
        if (host.isEmpty()) host = rawHost(u)
        // Кириллица в домене: java.net.URI его не разбирает — берём сырой хост.
        if (host.isEmpty()) return Info(u, "", "invalid", false)
        val stdPort = port == -1 || port == 443
        val verdict = when {
            isOfficial(host) && stdPort && user == null -> "official"
            isLookalike(host) || isOfficial(host) || (user?.lowercase()?.contains("kasp") == true) -> "lookalike"
            else -> "other"
        }
        return Info(u, host, verdict, host in SHORTENERS)
    }

    /** Ответ без сервера: только вердикт по домену, поля чека не выдумываются. Формат как у /check-receipt-url. */
    fun offline(text: String): JSONObject {
        val url = extract(text)
        val reasons = JSONArray(); val findings = JSONArray()
        fun add(st: String, t: String) { reasons.put(t); findings.put(JSONObject().put("status", st).put("text", t)) }
        val o = JSONObject().put("offline", true).put("fetch", JSONObject().put("status", "offline"))
            .put("fields", JSONObject()).put("disclaimer", S.t("rc_disclaimer"))
        if (url == null) {
            add("yellow", S.t("rc_no_link")); reasons.put(S.t("rc_disclaimer"))
            return o.put("verdict", "no_link").put("level", "yellow").put("risk", 40).put("reasons", reasons).put("findings", findings)
        }
        val i = classify(url)
        val (level, risk) = when (i.verdict) {
            "official" -> { add("green", S.f("rc_official", i.host)); add("yellow", S.t("rc_offline_check")); "yellow" to 30 }
            "lookalike" -> { add("red", S.f("rc_lookalike", i.host)); "red" to 92 }
            "invalid" -> { add("yellow", S.t("rc_no_link")); "yellow" to 40 }
            else -> { add("yellow", S.f("rc_other", i.host)); if (i.short) add("yellow", S.t("rc_short")); "yellow" to 55 }
        }
        reasons.put(S.t("rc_disclaimer"))
        return o.put("url", url).put("host", i.host).put("verdict", i.verdict).put("level", level).put("risk", risk)
            .put("reasons", reasons).put("findings", findings)
            .put("official_url", if (i.verdict == "official") url else JSONObject.NULL)
    }
}
