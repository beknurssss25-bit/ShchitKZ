package kz.shield.app

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinkCheckTest {

    @Before
    fun lang() {
        S.lang = "ru"
    }

    @Test
    fun urlRegexExtractsFromShareText() {
        val shared = "Смотри: https://kaspi-bonus.xyz/login?x=1 и ещё текст"
        assertEquals("https://kaspi-bonus.xyz/login?x=1", LinkCheckActivity.URL_RE.find(shared)!!.value)
        val bare = "перейди на kaspi.kz/pay прямо сейчас"
        assertEquals("kaspi.kz/pay", LinkCheckActivity.URL_RE.find(bare)!!.value)
    }

    @Test
    fun localAnalyzerOfficialKaspiIsLowRisk() {
        val j = LocalAnalyzer.url("https://kaspi.kz/pay/abc")
        assertEquals("green", j.getString("level"))
        assertTrue(j.getBoolean("offline"))
        assertEquals(0, j.getInt("risk"))
        assertTrue(LocalAnalyzer.isOfficialKaspi("https://id.kaspi.kz/foo"))
        assertTrue(LocalAnalyzer.isOfficialKaspi("https://kaspi.kz"))
        assertFalse(LocalAnalyzer.isOfficialKaspi("https://kaspi.kz.evil.com"))
        assertFalse(LocalAnalyzer.isOfficialKaspi("https://kaspi-pay.xyz"))
        assertFalse(LocalAnalyzer.isOfficialKaspi("https://kaspi.kz.evil.com/pay"))
    }

    @Test
    fun localAnalyzerLookalikeIsHighRisk() {
        val j = LocalAnalyzer.url("http://kaspi-bonus.xyz/login")
        assertEquals("red", j.getString("level"))
        val puny = LocalAnalyzer.url("https://xn--kspi-7ua.kz")
        assertTrue(puny.getInt("risk") >= 30)
    }

    @Test
    fun shareIntentFillsInputWithExtractedUrl() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Проверь https://kaspi.kz/shop")
        }
        val a = Robolectric.buildActivity(LinkCheckActivity::class.java, intent).setup().get()
        val input = findEdit(a.findViewById(android.R.id.content))
        assertEquals("https://kaspi.kz/shop", input?.text?.toString())
        a.finish()
    }

    @Test
    fun offlineReceiptQrDomain() {
        val ok = LocalAnalyzer.receipt("https://kaspi.kz/pay?amount=1")
        assertEquals("yellow", ok.getString("level")) // без OCR зелёный не ставим
        assertTrue(ok.optString("official_url").contains("kaspi.kz"))
        val fake = LocalAnalyzer.receipt("https://kaspi-bonus.xyz/r")
        assertEquals("red", fake.getString("level"))
        val none = LocalAnalyzer.receipt(null)
        assertEquals("yellow", none.getString("level"))
    }

    private fun findEdit(v: View?): EditText? {
        if (v is EditText) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findEdit(v.getChildAt(i))?.let { return it }
        }
        return null
    }
}
