package kz.shield.app

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

fun View.allViews(): List<View> = if (this is ViewGroup) listOf(this) + (0 until childCount).flatMap { getChildAt(it).allViews() } else listOf(this)
fun View.button(text: String): MaterialButton? = allViews().filterIsInstance<MaterialButton>().firstOrNull { it.text.toString() == text }

/** Метки «Мошенник»/«Проверенный»: единое хранилище, переключение, миграция, белый список без запроса к серверу. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class LabelsTest {
    private lateinit var c: Context
    private val n = "+77015551234"

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        Blacklist.clear(c); Whitelist.clear(c)
    }

    @Test fun switchingMovesNumberBetweenListsWithoutDuplicates() {
        assertEquals(Label.NONE, Labels.get(c, n))
        Labels.set(c, n, Label.SCAM)
        assertEquals(Label.SCAM, Labels.get(c, n)); assertTrue(Blacklist.contains(c, n)); assertFalse(Whitelist.contains(c, n))
        Labels.set(c, "8 701 555 12 34", Label.TRUSTED) // другой формат того же номера
        assertEquals(Label.TRUSTED, Labels.get(c, n)); assertFalse(Blacklist.contains(c, n)); assertTrue(Whitelist.contains(c, n))
        Labels.set(c, n, Label.SCAM)
        assertEquals(listOf(n), Blacklist.all(c)); assertEquals(emptyList<String>(), Whitelist.all(c))
        Labels.set(c, n, Label.NONE)
        assertEquals(Label.NONE, Labels.get(c, n)); assertTrue(Blacklist.all(c).isEmpty() && Whitelist.all(c).isEmpty())
    }

    @Test fun toggleSameLabelClearsIt() {
        assertEquals(Label.SCAM, Labels.toggle(c, n, Label.SCAM))
        assertEquals(Label.NONE, Labels.toggle(c, n, Label.SCAM))
        assertEquals(Label.TRUSTED, Labels.toggle(c, n, Label.TRUSTED))
        assertEquals(Label.SCAM, Labels.toggle(c, n, Label.SCAM)) // переключение с «Проверенный» на «Мошенник»
        assertFalse(Whitelist.contains(c, n))
    }

    @Test fun invalidNumberGetsNoLabel() {
        assertNull(Labels.set(c, "12", Label.SCAM)); assertEquals(Label.NONE, Labels.get(c, "")); assertEquals(Label.NONE, Labels.get(c, "abc"))
    }

    @Test fun scamIsTheSameStorageAsOldBlacklist() {
        Blacklist.add(c, n) // как в версии 2.1
        assertEquals(Label.SCAM, Labels.get(c, n)); assertEquals(listOf(n), Labels.all(c, Label.SCAM))
        Labels.set(c, n, Label.NONE)
        assertFalse(Blacklist.contains(c, n))
    }

    @Test fun migrationNormalizesLegacyBlacklistOnce() {
        val bl = c.getSharedPreferences("blacklist", Context.MODE_PRIVATE)
        bl.edit().putStringSet("numbers", setOf("8 701 555 12 34", "+7 701 555 12 34", "87015551234", "+7 777 000 00 02", "мусор")).commit()
        c.getSharedPreferences("whitelist", Context.MODE_PRIVATE).edit().putStringSet("numbers", setOf(n, "+77770000003")).commit()
        c.getSharedPreferences("labels_meta", Context.MODE_PRIVATE).edit().clear().commit()
        Labels.migrate(c)
        assertEquals(setOf(n, "+77770000002"), bl.getStringSet("numbers", null))
        assertEquals(Label.SCAM, Labels.get(c, "8 701 555 12 34"))
        assertEquals(listOf("+77770000003"), Whitelist.all(c)) // конфликт: «мошенник» побеждает
        Labels.migrate(c) // идемпотентно
        assertEquals(setOf(n, "+77770000002"), bl.getStringSet("numbers", null))
    }

    @Test fun oldBlacklistIsMigratedLazilyOnFirstRead() {
        c.getSharedPreferences("blacklist", Context.MODE_PRIVATE).edit().putStringSet("numbers", setOf("8 701 555 12 34")).commit()
        c.getSharedPreferences("labels_meta", Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(Blacklist.contains(c, n)); assertEquals(listOf(n), Blacklist.all(c))
    }

    @Test fun trustedNumberIsGreenWithoutAskingServer() {
        Labels.set(c, n, Label.TRUSTED)
        var asked = false
        val v = NumberCheck.evaluate(c, n) { asked = true; NumberCheck.Verdict("red", arrayListOf("спам"), false) }
        assertFalse("сервер не должен вызываться", asked)
        assertEquals("green", v.level); assertTrue(v.trusted); assertEquals("whitelist", v.source); assertEquals("skipped", v.serverStatus)
    }

    @Test fun scamNumberIsRedWithoutAskingServer() {
        Labels.set(c, n, Label.SCAM)
        var asked = false
        val v = NumberCheck.evaluate(c, n) { asked = true; NumberCheck.Verdict("green", arrayListOf("ok"), false) }
        assertFalse(asked); assertEquals("red", v.level); assertTrue(v.blacklisted); assertEquals("blacklist", v.source)
    }

    @Test fun unlabeledNumberStillGoesToServer() {
        var asked = false
        val v = NumberCheck.evaluate(c, n) { asked = true; NumberCheck.Verdict("yellow", arrayListOf("?"), false) }
        assertTrue(asked); assertEquals("yellow", v.level)
    }

    @Test fun trustedIsNeverAutoBlockedEvenIfRed() {
        val red = NumberCheck.Verdict("red", arrayListOf("x"), false)
        // 2.5.8: без метки пользователя звонок не сбрасывается даже при autoBlock
        assertFalse(ShieldScreeningService.shouldBlock(red, true))
        assertFalse(ShieldScreeningService.shouldBlock(red, false))
        assertTrue(ShieldScreeningService.shouldBlock(NumberCheck.Verdict("red", arrayListOf("x"), true), false))
        assertFalse(ShieldScreeningService.shouldBlock(NumberCheck.Verdict("red", arrayListOf("x"), false, trusted = true), true))
    }

    @Test fun trustedNumberIsNotAskedAfterCall() {
        Prefs.saveLastCall(c, n, "red")
        assertTrue(PostCallPrompt.shouldAsk(c))
        Labels.set(c, n, Label.TRUSTED)
        assertFalse(PostCallPrompt.shouldAsk(c))
    }

    @Test fun notificationActionSetsLabel() {
        LabelActionReceiver().onReceive(c, Intent().putExtra("number", n).putExtra("label", "TRUSTED"))
        assertEquals(Label.TRUSTED, Labels.get(c, n))
        LabelActionReceiver().onReceive(c, Intent().putExtra("number", n).putExtra("label", "SCAM"))
        assertEquals(Label.SCAM, Labels.get(c, n)); assertFalse(Whitelist.contains(c, n))
    }

    @Test fun alertScreenButtonsSwitchLabel() {
        val i = Intent(c, AlertActivity::class.java).putExtra("number", n).putExtra("level", "yellow")
        val act = Robolectric.buildActivity(AlertActivity::class.java, i).setup().get()
        val v = act.window.decorView
        v.button("Проверенный")!!.performClick()
        assertEquals(Label.TRUSTED, Labels.get(c, n))
        v.button("Мошенник")!!.performClick()
        assertEquals(Label.SCAM, Labels.get(c, n)); assertFalse(Whitelist.contains(c, n))
        v.button("Мошенник")!!.performClick() // повторное нажатие снимает метку
        assertEquals(Label.NONE, Labels.get(c, n))
        assertTrue(v.button("Закрыть") != null)
    }

    @Test fun labelsScreenHasTwoTabsAndSeparateLists() {
        Labels.set(c, "+70000000001", Label.SCAM); Labels.set(c, "+70000000002", Label.SCAM); Labels.set(c, n, Label.TRUSTED)
        fun count(tab: String?): Int {
            val i = Intent(c, BlacklistActivity::class.java).apply { if (tab != null) putExtra("tab", tab) }
            val act = Robolectric.buildActivity(BlacklistActivity::class.java, i).setup().get()
            return act.window.decorView.allViews().filterIsInstance<RecyclerView>().first().adapter!!.itemCount
        }
        assertEquals(2, count(null)); assertEquals(1, count("trusted"))
    }
}
