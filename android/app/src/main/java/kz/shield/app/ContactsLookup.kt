package kz.shield.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract

/**
 * Быстрый офлайн-поиск номера в телефонной книге (PhoneLookup).
 * Имя контакта на сервер не уходит и пишется только в локальную историю.
 * Без разрешения READ_CONTACTS возвращает null — дальше обычная проверка.
 */
object ContactsLookup {
    data class Hit(val name: String? = null)

    /** Подмена в тестах: null = настоящий PhoneLookup. */
    @Volatile var lookupFn: ((Context, String) -> Hit?)? = null
    @Volatile var permissionFn: ((Context) -> Boolean)? = null

    fun resetForTests() {
        lookupFn = null
        permissionFn = null
    }

    fun hasPermission(c: Context): Boolean {
        val override = permissionFn
        if (override != null) return override(c)
        return try {
            c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }
    }

    /**
     * Варианты одного и того же номера для PhoneLookup: +7…, 8…, 7…, десять цифр.
     * +77011234567, 87011234567 и 7011234567 дают один набор.
     */
    fun candidates(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty()) out += trimmed
        val digits = raw.filter { it.isDigit() }
        if (digits.isNotEmpty()) out += digits
        val e164 = NumberRisk.normalize(raw)
        if (e164 != null) {
            out += e164
            val intl = e164.removePrefix("+")
            if (intl.isNotEmpty()) out += intl
            if (intl.startsWith("7") && intl.length == 11) {
                out += "8" + intl.substring(1)
                out += intl.substring(1)
            }
        } else if (digits.length == 11 && (digits[0] == '8' || digits[0] == '7')) {
            out += "+7" + digits.substring(1)
            out += "7" + digits.substring(1)
            out += "8" + digits.substring(1)
            out += digits.substring(1)
        } else if (digits.length == 10) {
            out += "+7$digits"
            out += "8$digits"
            out += "7$digits"
        }
        return out.filter { it.isNotEmpty() }
    }

    /** PhoneLookup по всем вариантам. try/catch, без падения, обычно << 100 мс. */
    fun lookup(c: Context, number: String): Hit? {
        if (number.isBlank()) return null
        if (!hasPermission(c)) return null
        val override = lookupFn
        if (override != null) return override(c, number)
        return try {
            val cr = c.contentResolver
            for (q in candidates(number)) {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(q))
                cr.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup._ID),
                    null, null, null,
                )?.use { cur ->
                    if (cur.moveToFirst()) {
                        val idx = cur.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                        val name = if (idx >= 0) cur.getString(idx)?.trim()?.ifEmpty { null } else null
                        return Hit(name)
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun title(name: String?): String =
        if (name.isNullOrBlank()) S.t("num_saved") else S.f("num_saved_name", name)
}
