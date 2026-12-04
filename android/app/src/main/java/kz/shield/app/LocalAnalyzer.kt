package kz.shield.app

import org.json.JSONArray
import org.json.JSONObject

/** Упрощённая проверка без интернета (если сервер недоступен). Основной анализ — на сервере. */
object LocalAnalyzer {
    private data class TextRule(
        val re: Regex,
        val weight: Int,
        val reason: Pair<String, String>,
        val skipIf: Regex? = null,
    )

    // Офлайн-правила параллельны server/app/text_analyzer.py (основы слов, RU+KK).
    private val textRules = listOf(
        TextRule(
            Regex(
                "код\\S*\\s+(\\S+\\s+){0,2}(из|с)\\s+(смс|sms)|" +
                    "(назовите|скажите|сказать|продиктуйте|введите|сообщите)\\s+(\\S+\\s+){0,3}(код|цифр)|" +
                    "можете сказать код|" +
                    "(назовите|скажите)\\s+пин|(^|\\s)пин(\\s*код)?(\\s|$)|" +
                    "cvv|cvc|сивиси|сививи|си[\\s-]*ви[\\s-]*си|си[\\s-]*ви[\\s-]*ви|" +
                    "кодты айт|" +
                    "последн\\S*\\s+((четыре|три|две|\\d+)\\s+)?цифр|" +
                    "(цифр\\S*|\\bкод)\\s+(\\S+\\s+){0,3}для подтвержден|" +
                    "\\bкод\\S*\\s+подтвержден|" +
                    "(три|3)\\s+цифр\\S*\\s+(\\S+\\s+){0,3}(на оборот|с обратн|на задн)|" +
                    "соңғы\\s+(\\S+\\s+){0,3}(цифр|сан)|" +
                    "(цифр\\S*|сан(дар)?(ын|ы|ды|ді|і|н)?)\\s+(\\S+\\s+){0,4}(раст|айт|жібер|ата)|" +
                    "растау\\s+(\\S+\\s+){0,2}код|" +
                    "код\\S*\\s+(\\S+\\s+){0,2}растау|" +
                    "(артқы|жағынд)"
            ),
            60, "Просят код из СМС" to "СМС кодты сұрайды",
            skipIf = Regex("домофон|промокод"),
        ),
        TextRule(
            Regex(
                "служб\\S* безопасност|полици|кнб|ұқк|қауіпсіздік қызмет|" +
                    "комитет\\S* национальн\\S* безопасност|" +
                    "ұлттық қауіпсіздік комитет|тергеуші|следовател"
            ),
            25, "Представляются банком/полицией" to "Банк/полиция атынан",
        ),
        TextRule(
            Regex(
                "заблокир|бұғатта|" +
                    "(перекр|отмен|закры)\\S*\\s+(\\S+\\s+){0,2}кредит|кредит\\S*\\s+(\\S+\\s+){0,2}(перекр|отмен|закры)|" +
                    "несие\\S*\\s+(\\S+\\s+){0,2}(жаб|жой|тоқтат)|несиені жабу|" +
                    "номер\\S*\\s+(\\S+\\s+){0,3}(будет\\s+)?(отключ|заблок|блокир)|" +
                    "продл\\S*\\s+(\\S+\\s+){0,2}договор|" +
                    "нөмір\\S*\\s+(\\S+\\s+){0,3}өшір|" +
                    "(эцп|эцқ|egov|егов)\\S*\\s+(\\S+\\s+){0,4}(скомпромет|компромет|ут[её]ч|взлом|бұзыл|жойыл)|" +
                    "(скомпромет|компромет|ут[её]ч|взлом|бұзыл)\\S*\\s+(\\S+\\s+){0,4}(эцп|эцқ|egov|егов|цон|хқко)"
            ),
            25, "Пугают блокировкой" to "Бұғаттаумен қорқытады",
        ),
        TextRule(
            Regex(
                "безопасн\\S* сч|резервн\\S* сч|переведи|перевед|аударыңыз|қауіпсіз шот|друг\\S* сч[её]т|басқа шот|" +
                    "оплат\\S*\\s+(\\S+\\s+){0,4}(по )?ссылк|сілтеме\\s+(\\S+\\s+){0,3}(бойынша\\s+)?төле|төле\\S*\\s+(\\S+\\s+){0,3}сілтеме"
            ),
            40, "Просят перевести деньги" to "Ақша аударуды сұрайды",
        ),
        TextRule(Regex("срочно|немедленно|шұғыл|тез арада"), 15, "Торопят" to "Асықтырады"),
        TextRule(
            Regex(
                "никому\\s+(\\S+\\s+)?не (говор|сообщ|рассказ)|ешкімге айтпа|" +
                    "тайн\\S+ следстви|тергеу құпия|не кладите трубку"
            ),
            30, "Давят и требуют секретности" to "Құпия сақтауды талап етеді",
        ),
        TextRule(
            Regex(
                "anydesk|rustdesk|teamviewer|\\.apk|" +
                    "открой\\S*\\s+(\\S+\\s+){0,4}(приложени\\S*\\s+(\\S+\\s+){0,2}банк|банк\\S*\\s+(\\S+\\s+){0,2}приложени)|" +
                    "қосымшасын аш|банк қосымша|" +
                    "установ\\S*\\s+(\\S+\\s+){0,3}(приложени|программ)"
            ),
            50, "Удалённый доступ / файл apk" to "Қашықтан қол жеткізу / apk",
        ),
        TextRule(Regex("аренд\\S* карт|сдай карт|карта\\S* жалға"), 60, "Схема дропов" to "Дроп схемасы"),
        TextRule(
            Regex(
                "номер\\S* (вашей )?карт|срок действия|данные карт|карта нөмір|" +
                    "цифр\\S*\\s+(\\S+\\s+){0,3}карт|последн\\S*\\s+((четыре|три|две|\\d+)\\s+)?цифр|" +
                    "соңғы\\s+(\\S+\\s+){0,3}(цифр|сан)|жарамдылық мерзім"
            ),
            60, "Спрашивают данные карты" to "Карта деректерін сұрайды",
        ),
        TextRule(
            Regex("подтверд\\S*\\s+(\\S+\\s+){0,3}операци|операцияны раста"),
            35, "Просят подтвердить операцию" to "Операцияны растауды сұрайды",
        ),
        TextRule(
            Regex(
                "без протокол|протоколсыз|жол апат|көлік апат|апатына түс|(^|\\s)жко(\\s|$)|" +
                    "(родственник|туыс)\\S*\\s+(\\S+\\s+){0,5}(дтп|авари|апат|жко)|" +
                    "штраф\\S*\\s+(\\S+\\s+){0,4}(оплат|ссылк|перевед)|оплат\\S*\\s+(\\S+\\s+){0,4}штраф|" +
                    "айыппұл|" +
                    "(машин|авто|көлік)\\S*\\s+(\\S+\\s+){0,4}(эвакуатор|штрафстоянк|айыптұрақ)|" +
                    "на (эвакуатор|штрафстоянк)|эвакуаторда|айыптұрақ|" +
                    "(осаго|огпо)\\S*\\s+(\\S+\\s+){0,4}(аннулир|отмен|жойыл|жарамсыз)|" +
                    "полис\\S*\\s+(\\S+\\s+){0,3}(аннулир|отмен|жойыл|жарамсыз)|" +
                    "сақтандыру\\S*\\s+(\\S+\\s+){0,2}(жойыл|жарамсыз)|сақтандыру полис|" +
                    "(данн\\S*|дерек)\\S*\\s+(\\S+\\s+){0,3}техпаспорт|техпаспорт\\S*\\s+(\\S+\\s+){0,3}(данн|дерек)|" +
                    "задат[ок]\\S*\\s+(\\S+\\s+){0,4}(авто|машин)|оплат\\S*\\s+(\\S+\\s+){0,4}доставк\\S*\\s+(\\S+\\s+){0,2}(авто|машин)|" +
                    "кепіл\\S*\\s*ақы|кепілдік\\s+ақ|" +
                    "виновник\\S*\\s+(\\S+\\s+){0,3}(авари|дтп|жко)|" +
                    "(апат|жол)\\S*\\s+(\\S+\\s+){0,3}кінәлі|кінәлі\\S*\\s+(\\S+\\s+){0,3}(апат|жол|дтп|жко)"
            ),
            40, "Схема ДТП / штраф / эвакуатор" to "ЖКО / айыппұл / эвакуатор схемасы",
        ),
        TextRule(
            Regex(
                "посылк\\S*\\s+(\\S+\\s+){0,3}(задерж|удерж|таможн)|задерж\\S*\\s+(\\S+\\s+){0,3}посылк|" +
                    "сәлемдеме\\S*\\s+(\\S+\\s+){0,3}(ұстал|кешік|тежел|кеден)"
            ),
            35, "Посылка задержана" to "Сәлемдеме ұсталды",
        ),
        TextRule(
            Regex("компенсаци|выплат\\S*\\s+(\\S+\\s+){0,3}государств|өтемақы|мемлекет\\S*\\s+(\\S+\\s+){0,2}(өтемақы|төлем)"),
            20, "Обещают компенсацию" to "Өтемақы уәде етеді",
        ),
    )
    private val official = listOf("kaspi.kz", "halykbank.kz", "homebank.kz", "egov.kz", "gov.kz", "jusan.kz", "bcc.kz", "forte.kz", "berekebank.kz", "olx.kz")
    private val brands = listOf("kaspi", "halyk", "homebank", "egov", "jusan", "forte", "bereke")

    fun level(score: Int) = if (score >= 60) "red" else if (score >= 30) "yellow" else "green"

    fun text(t: String): JSONObject {
        val s = t.lowercase().replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}\\s%+]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        var score = 0; val reasons = JSONArray()
        for ((re, w, r, skip) in textRules) {
            if (skip?.containsMatchIn(s) == true) continue
            if (re.containsMatchIn(s)) { score += w; reasons.put(if (S.lang == "kk") r.second else r.first) }
        }
        score = score.coerceAtMost(100)
        return JSONObject().put("risk", score).put("level", level(score)).put("reasons", reasons).put("offline", true)
            .put("relative_claim", Regex("мама|папа|сын|доч|я попал").containsMatchIn(s))
    }

    fun url(u: String): JSONObject {
        val host = Regex("^(?:[a-zA-Z]+://)?([^/:?#@]+)").find(u.trim())?.groupValues?.get(1)?.lowercase() ?: ""
        var score = 0; val reasons = JSONArray()
        val isOfficial = official.any { host == it || host.endsWith(".$it") }
        if (!isOfficial) {
            if (u.trim().startsWith("http://")) { score += 15; reasons.put("http") }
            if (host.startsWith("xn--") || host.contains(".xn--")) { score += 45; reasons.put("punycode") }
            if (Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(host)) { score += 35; reasons.put("IP") }
            brands.firstOrNull { host.replace("-", "").contains(it) }?.let { score += 45; reasons.put(if (S.lang == "kk") "«$it» бөгде доменде" else "«$it» в чужом домене") }
        } else reasons.put(host)
        score = score.coerceAtMost(100)
        return JSONObject().put("risk", score).put("level", level(score)).put("reasons", reasons).put("offline", true)
    }


    /** Офлайн-проверка чека: только домен QR (без OCR). Не подтверждение банка. */
    fun receipt(qr: String?): JSONObject {
        val reasons = JSONArray()
        var level = "yellow"
        var official: String? = null
        val raw = qr?.trim().orEmpty()
        if (raw.isEmpty()) {
            reasons.put(if (S.lang == "kk") "Суретте QR-код жоқ" else "В изображении нет QR-кода")
        } else {
            val url = LinkCheckActivity.URL_RE.find(raw)?.value ?: raw
            val host = Regex("^(?:[a-zA-Z]+://)?([^/:?#]+)").find(url)?.groupValues?.get(1)?.lowercase()?.trim('.') ?: ""
            val kaspi = host == "kaspi.kz" || host.endsWith(".kaspi.kz")
            when {
                kaspi -> {
                    reasons.put(if (S.lang == "kk") "QR ресми kaspi.kz доменіне сілтейді" else "QR ведёт на официальный домен kaspi.kz")
                    official = if (url.contains("://")) url else "https://$url"
                    level = "yellow" // без OCR нельзя подтвердить поля — не зелёный
                }
                host.contains("kaspi") -> {
                    reasons.put(if (S.lang == "kk") "QR Kaspi-ге ұқсас жалған мекенжайға сілтейді" else "QR ведёт на поддельный адрес, похожий на Kaspi")
                    level = "red"
                }
                host.isNotEmpty() -> {
                    reasons.put(if (S.lang == "kk") "QR бөгде сайтқа сілтейді, kaspi.kz емес" else "QR ведёт на чужой сайт, а не на kaspi.kz")
                    level = "red"
                }
                else -> {
                    reasons.put(if (S.lang == "kk") "QR kaspi.kz сілтемесі емес" else "QR не является ссылкой на kaspi.kz")
                }
            }
        }
        reasons.put(if (S.lang == "kk")
            "Сервер қолжетімсіз: тек QR тексерілді, чек мәтіні танылмады. Бұл банктің растауы емес."
        else
            "Сервер недоступен: проверен только QR, текст чека не распознан. Это не подтверждение банка.")
        return JSONObject().put("risk", if (level == "red") 80 else 45).put("level", level)
            .put("reasons", reasons).put("offline", true).put("heuristic", true)
            .put("official_url", official ?: JSONObject.NULL)
    }

    fun isOfficialKaspi(url: String): Boolean {
        val host = Regex("^(?:[a-zA-Z]+://)?([^/:?#]+)").find(url.trim())?.groupValues?.get(1)?.lowercase()?.trim('.') ?: return false
        return host == "kaspi.kz" || host.endsWith(".kaspi.kz")
    }
}
