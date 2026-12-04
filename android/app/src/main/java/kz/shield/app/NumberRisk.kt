package kz.shield.app

/**
 * Локальная оценка риска номера (без сети, целевое время < 50 мс).
 *
 * Это эвристический классификатор, а не подтверждённый вердикт.
 * Веса совпадают с server/app/number_risk.py — менять оба файла вместе.
 *
 * План нумерации РК (для комментариев и префиксов):
 *  — ITU-T, сообщение Минцифры РК от 1.VI.2022: национальный номер — 11 цифр,
 *    код страны +7, формат мобильного +7 NDC XXXXXXX.
 *    Мобильные NDC: 700, 701, 702, 705, 706, 707, 708, 747, 771, 775, 776, 777, 778
 *    (700/707/708/747 — Mobile Telecom Service / Tele2-Altel;
 *     701/702/775/778 — Kcell; 705/706/771/776/777 — KaR-Tel / Beeline).
 *    703 и 704 в этом перечне нет (диапазон «700–708» в задании шире фактического плана).
 *    750 — dial-up доступ в интернет; 751 — VoIP-доступ (международный доступ недоступен).
 *  — Соглашение РК/РФ о зоне «7» (ITU, сообщение 4.V.2026, вступило в силу 3.XII.2025):
 *    за РК закреплены +7 0, +7 6, +7 7; мобильные +7 9XX — диапазон РФ.
 *
 * Спутниковые / международные сети / премиум (ITU-T E.164):
 *  +870 Inmarsat SNAC; +881 GMSS; +882/+883 международные сети; +979 IPR;
 *  +808 shared cost; +878 UPT.
 */
object NumberRisk {
    const val BASE = 40
    const val HIDDEN = 35
    const val WRONG_LENGTH = 30
    const val SHORT_SPOOF = 35
    const val NON_KZ_CC = 20
    const val RU_MOBILE_9XX = 30
    const val RF_NON_MOBILE = 15
    const val SATELLITE_PREMIUM = 45
    const val KZ_VOIP_751 = 25
    const val KZ_DIALUP_750 = 15
    const val UNASSIGNED_MOBILE_LIKE = 25
    const val KZ_MOBILE_OK = -20
    const val KZ_GEO_LIKE = -5
    const val REPEATED = 15
    const val SEQUENTIAL = 12
    const val NOT_IN_CONTACTS = 8
    const val IN_CONTACTS = -25
    const val NIGHT = 12
    const val REPORTS_SPAM = 50
    const val REPORTS_SOME = 20
    const val REPORTS_NONE = -10
    const val GETCONTACT_HIGH = 30

    /** Официальные мобильные NDC РК (сообщение 1.VI.2022). */
    val KZ_MOBILE_NDC = setOf("700", "701", "702", "705", "706", "707", "708", "747", "771", "775", "776", "777", "778")

    /** ITU E.164: спутник, международные сети, premium-rate, shared-cost, UPT. */
    val INTL_SPECIAL_PREFIXES = listOf("870", "871", "872", "873", "874", "881", "882", "883", "979", "808", "878")

    data class Input(
        val raw: String,
        val inContacts: Boolean = false,
        val hour: Int? = null,
        val reports: Int? = null,
        val reportThreshold: Int = 3,
        val getcontactHighRisk: Boolean? = null,
    )

    data class Result(
        val score: Int,
        val reasons: List<String>,
        val reasonsKk: List<String>,
        val estimate: Boolean = true,
    ) {
        val band: String get() = when {
            score >= 70 -> "high"
            score <= 20 -> "low"
            else -> "mid"
        }
        val confident: Boolean get() = score >= 70 || score <= 20
        val uncertain: Boolean get() = !confident
        fun reasonsFor(lang: String): List<String> = if (lang == "kk") reasonsKk else reasons
    }

    fun assess(input: Input): Result {
        val reasonsRu = ArrayList<String>()
        val reasonsKk = ArrayList<String>()
        fun add(delta: Int, ru: String, kk: String) {
            if (delta == 0) return
            reasonsRu += ru
            reasonsKk += kk
        }

        var score = BASE
        val raw = input.raw.trim()
        if (raw.isEmpty()) {
            score += HIDDEN
            add(HIDDEN, "Номер скрыт или недоступен", "Нөмір жасырын немесе қолжетімсіз")
        } else {
            val d = raw.filter { it.isDigit() }
            val e164 = normalize(raw)
            val intl = e164?.removePrefix("+") ?: d

            when {
                d.length < 10 -> {
                    score += SHORT_SPOOF
                    add(SHORT_SPOOF, "Слишком короткий номер — похоже на подмену", "Нөмір тым қысқа — ауыстыруға ұқсайды")
                }
                e164 != null && intl.startsWith("7") && intl.length != 11 -> {
                    score += WRONG_LENGTH
                    add(WRONG_LENGTH, "Нестандартная длина для номера зоны +7 (ожидается 11 цифр)", "+7 аймағы үшін ұзындығы стандартты емес (11 цифр күтіледі)")
                }
                d.length > 15 || (e164 == null && d.length !in 10..15) -> {
                    score += WRONG_LENGTH
                    add(WRONG_LENGTH, "Нестандартная длина номера", "Нөмірдің ұзындығы стандартты емес")
                }
            }

            if (intl.isNotEmpty()) {
                val special = INTL_SPECIAL_PREFIXES.firstOrNull { intl.startsWith(it) }
                if (special != null) {
                    score += SATELLITE_PREMIUM
                    add(SATELLITE_PREMIUM, "Спутниковый, международный сетевой или премиум-диапазон (+$special)", "Спутниктік, халықаралық желілік немесе премиум диапазон (+$special)")
                } else if (!intl.startsWith("7")) {
                    score += NON_KZ_CC
                    add(NON_KZ_CC, "Международный номер (код страны не +7)", "Халықаралық нөмір (ел коды +7 емес)")
                } else if (intl.length >= 4) {
                    val ndc = intl.substring(1, 4)
                    when {
                        ndc.startsWith("9") -> {
                            score += RU_MOBILE_9XX
                            add(RU_MOBILE_9XX, "Код +7 9XX — российский мобильный диапазон", "+7 9XX коды — Ресейдің мобильді диапазоны")
                        }
                        intl[1] in listOf('2', '3', '4', '5', '8') -> {
                            score += RF_NON_MOBILE
                            add(RF_NON_MOBILE, "Код +7 ${intl[1]}XX — диапазон РФ, не Казахстан", "+7 ${intl[1]}XX коды — РФ диапазоны, Қазақстан емес")
                        }
                        ndc == "751" -> {
                            score += KZ_VOIP_751
                            add(KZ_VOIP_751, "Код 751 — VoIP-доступ по плану нумерации РК", "751 коды — ҚР нөмірлеу жоспарындағы VoIP-қолжетімділік")
                        }
                        ndc == "750" -> {
                            score += KZ_DIALUP_750
                            add(KZ_DIALUP_750, "Код 750 — интернет-доступ (dial-up) по плану нумерации РК", "750 коды — ҚР нөмірлеу жоспарындағы интернет-қолжетімділік (dial-up)")
                        }
                        ndc in KZ_MOBILE_NDC && intl.length == 11 -> {
                            score += KZ_MOBILE_OK
                            add(KZ_MOBILE_OK, "Формат совпадает с планом нумерации РК (мобильный $ndc)", "Формат ҚР нөмірлеу жоспарына сәйкес (мобильді $ndc)")
                        }
                        intl[1] == '7' && ndc !in KZ_MOBILE_NDC && intl.length == 11 -> {
                            // 71x–74x (кроме мобильного 747) — городские коды РК (727 Алматы, 7172 Астана).
                            // 703/704/709/770/772… в плане 1.VI.2022 не выделены как мобильные NDC.
                            val looksGeographic = ndc != "747" && ndc.length >= 2 && ndc[1] in "1234"
                            if (looksGeographic) {
                                score += KZ_GEO_LIKE
                                add(KZ_GEO_LIKE, "Похож на городской номер РК (код $ndc)", "ҚР қалалық нөміріне ұқсайды ($ndc коды)")
                            } else {
                                score += UNASSIGNED_MOBILE_LIKE
                                add(UNASSIGNED_MOBILE_LIKE, "Префикс $ndc не входит в выделенные мобильные коды РК", "$ndc префиксі ҚР бөлінген мобильді кодтарына кірмейді")
                            }
                        }
                    }
                }
            }

            if (hasRepeated(d)) {
                score += REPEATED
                add(REPEATED, "Повторяющиеся цифры", "Қайталанатын цифрлар")
            }
            if (hasSequential(d)) {
                score += SEQUENTIAL
                add(SEQUENTIAL, "Последовательные цифры", "Ретті цифрлар")
            }
        }

        if (input.inContacts) {
            score += IN_CONTACTS
            add(IN_CONTACTS, "Номер есть в контактах", "Нөмір контакттерде бар")
        } else if (raw.isNotEmpty()) {
            score += NOT_IN_CONTACTS
            add(NOT_IN_CONTACTS, "Номер отсутствует в контактах", "Нөмір контакттерде жоқ")
        }

        val hour = input.hour
        if (hour != null && (hour <= 5 || hour >= 23)) {
            score += NIGHT
            add(NIGHT, "Звонок в ночное время", "Түнгі уақыттағы қоңырау")
        }

        val reports = input.reports
        if (reports != null) {
            when {
                reports >= input.reportThreshold -> {
                    score += REPORTS_SPAM
                    add(REPORTS_SPAM, "В базе жалоб: $reports (порог ${input.reportThreshold})", "Шағым базасында: $reports (шегі ${input.reportThreshold})")
                }
                reports > 0 -> {
                    score += REPORTS_SOME
                    add(REPORTS_SOME, "В базе жалоб: $reports", "Шағым базасында: $reports")
                }
                else -> {
                    score += REPORTS_NONE
                    add(REPORTS_NONE, "Жалоб в базе нет", "Базада шағым жоқ")
                }
            }
        }

        if (input.getcontactHighRisk == true) {
            score += GETCONTACT_HIGH
            add(GETCONTACT_HIGH, "Getcontact: высокорисковые метки", "Getcontact: жоғары тәуекелді белгілер")
        }

        score = score.coerceIn(0, 100)
        return Result(score, reasonsRu, reasonsKk)
    }

    fun normalize(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.length == 11 && (d[0] == '8' || d[0] == '7')) d = "7" + d.substring(1)
        else if (d.length == 10) d = "7$d"
        else if (d.length !in 7..15) return null
        return "+$d"
    }

    internal fun hasRepeated(digits: String): Boolean {
        if (digits.length < 4) return false
        var run = 1
        for (i in 1 until digits.length) {
            if (digits[i] == digits[i - 1]) {
                run++
                if (run >= 4) return true
            } else run = 1
        }
        return false
    }

    internal fun hasSequential(digits: String): Boolean {
        if (digits.length < 4) return false
        var up = 1
        var down = 1
        for (i in 1 until digits.length) {
            val a = digits[i - 1] - '0'
            val b = digits[i] - '0'
            when (b - a) {
                1 -> { up++; down = 1 }
                -1 -> { down++; up = 1 }
                else -> { up = 1; down = 1 }
            }
            if (up >= 4 || down >= 4) return true
        }
        return false
    }
}
