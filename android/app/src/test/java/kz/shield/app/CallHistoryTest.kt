package kz.shield.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class CallHistoryTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        CallHistory.clear(c); CrashLog.clear(c); Blacklist.clear(c); Whitelist.clear(c)
        Servers.spaceUrl = Servers.defaultSpaceUrl()
        Prefs.setServerUrl(c, "")
        Servers.clearActive(c)
        IncomingCallGuard.resetForTests()
        // ночью классификатор номера поднимает оценку; для стабильности истории — дневной час, как в IncomingCallGuardTest
        IncomingCallGuard.hourFn = { 14 }
    }

    @Test fun newestFirstAndLimit500() {
        CallHistory.add(c, "+70000000001", time = 1000)
        CallHistory.add(c, "+70000000002", time = 2000)
        assertEquals("+70000000002", CallHistory.all(c).first().number)
        for (i in 0 until 520) CallHistory.add(c, "+7000000%04d".format(i))
        assertEquals(CallHistory.LIMIT, CallHistory.count(c))
        assertEquals("+70000000519", CallHistory.all(c).first().number) // самые старые отброшены
    }

    @Test fun beginAndFinishRecordDecision() {
        val id = CallHistory.begin(c, "+70000000001", "call")
        assertTrue(CallHistory.get(c, id)!!.processing)
        CallHistory.finish(c, id, "red", "blacklist", "skipped", auto = true)
        val e = CallHistory.get(c, id)!!
        assertFalse(e.processing); assertEquals("red", e.level); assertEquals("blacklist", e.source); assertTrue(e.auto)
        assertEquals(1, CallHistory.count(c))
    }

    @Test fun systemSignalAndScreeningMergeIntoOneRow() {
        CallHistory.onRinging(c, "+70000000001")
        CallHistory.onRinging(c, "+70000000001") // дубль
        assertEquals(1, CallHistory.count(c))
        assertEquals("receiver", CallHistory.all(c).first().source)
        val id = CallHistory.begin(c, "+70000000001", "call")
        assertEquals(1, CallHistory.count(c)); assertEquals(id, CallHistory.all(c).first().id)
    }

    @Test fun receiverOnlyEntryShowsCheckWasNotRun() {
        CallHistory.onRinging(c, "")
        val e = CallHistory.all(c).first()
        assertEquals("unknown", e.level); assertEquals("unknown_num", e.kind)
        assertEquals(S.t("h_nonum"), CallHistory.numberText(e)); assertEquals(S.t("src_receiver"), CallHistory.sourceText(e))
    }

    @Test fun corruptFileNeverThrows() {
        File(c.filesDir, "call_history.json").writeText("{не json")
        assertTrue(CallHistory.all(c).isEmpty())
        assertNotNull(CallHistory.add(c, "+70000000001"))
        assertEquals(1, CallHistory.count(c))
    }

    @Test fun crashDuringCallIsLinkedToCrashLog() {
        val id = CallHistory.begin(c, "+70000000001", "call")
        CrashLog.record(c, RuntimeException("boom"))
        val e = CallHistory.get(c, id)!!
        assertEquals("fatal", e.crash); assertFalse(e.processing); assertTrue(e.note.contains("boom"))
        assertTrue(CrashLog.load(c)!!.contains("boom"))
    }

    @Test fun staleProcessingEntryBecomesInterrupted() {
        CallHistory.add(c, "+70000000001", processing = true, time = System.currentTimeMillis() - 120_000)
        CallHistory.recoverStale(c)
        assertEquals("interrupted", CallHistory.all(c).first().crash)
    }

    @Test fun upsertSessionKeepsHighestRisk() {
        CallHistory.upsertSession(c, "s1", "+70000000001", "red", "ok")
        CallHistory.upsertSession(c, "s1", "+70000000001", "green", "ok")
        assertEquals(1, CallHistory.count(c)); assertEquals("red", CallHistory.all(c).first().level); assertEquals("ai", CallHistory.all(c).first().source)
    }

    @Test fun screeningBlacklistedNumberIsRecordedAndBlocked() {
        Labels.set(c, "+70000000001", Label.SCAM)
        val svc = Robolectric.buildService(ShieldScreeningService::class.java).create().get()
        var responded = 0
        val id = CallHistory.begin(c, "+70000000001", "call")
        svc.process("+70000000001", id) { responded++ }
        assertEquals(1, responded)
        val e = CallHistory.get(c, id)!!
        assertEquals("red", e.level); assertEquals("blacklist", e.source); assertTrue(e.auto); assertEquals("skipped", e.server)
    }

    @Test fun screeningTrustedNumberIsGreenAndNotBlocked() {
        Labels.set(c, "+70000000001", Label.TRUSTED)
        Prefs.setAutoBlock(c, true)
        val svc = Robolectric.buildService(ShieldScreeningService::class.java).create().get()
        val id = CallHistory.begin(c, "+70000000001", "call")
        svc.process("+70000000001", id) { }
        val e = CallHistory.get(c, id)!!
        assertEquals("green", e.level); assertEquals("whitelist", e.source); assertFalse(e.auto)
    }

    @Test fun screeningWithoutServerSaysCouldNotCheckInsteadOfSafe() {
        val svc = Robolectric.buildService(ShieldScreeningService::class.java).create().get()
        val id = CallHistory.begin(c, "+70000000009", "call")
        svc.process("+70000000009", id) { }
        val e = CallHistory.get(c, id)!!
        // Сервер не задан — не объявляем «безопасно». Уровень берётся из локальной оценки номера.
        assertTrue(e.level != "green")
        assertEquals("not_set", e.server)
        assertEquals("ai", e.source)
        assertEquals(S.t("srv_not_set"), CallHistory.serverText(e.server))
    }

    @Test fun screeningServerHttp530IsRecordedWithCode() {
        TestServer(530, "<html>error code: 1033</html>").use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val svc = Robolectric.buildService(ShieldScreeningService::class.java).create().get()
            val id = CallHistory.begin(c, "+70000000009", "call")
            svc.process("+70000000009", id) { }
            val e = CallHistory.get(c, id)!!
            assertTrue(e.level != "green")
            assertEquals("http:530", e.server)
            assertEquals("ошибка HTTP 530", CallHistory.serverText(e.server))
        }
    }

    @Test fun screeningServerAnswerIsRecorded() {
        TestServer(200, """{"level":"yellow","message_ru":"Осторожно","message_kk":"Абай"}""").use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val svc = Robolectric.buildService(ShieldScreeningService::class.java).create().get()
            val id = CallHistory.begin(c, "+70000000009", "call")
            svc.process("+70000000009", id) { }
            val e = CallHistory.get(c, id)!!
            assertEquals("clear", e.level); assertEquals("server", e.source); assertEquals("ok", e.server)
        }
    }

    @Test fun historyScreenListsEntriesAndEmptyState() {
        fun recycler() = Robolectric.buildActivity(CallHistoryActivity::class.java).setup().get().window.decorView
        assertTrue(recycler().allViews().filterIsInstance<RecyclerView>().first().visibility != android.view.View.VISIBLE)
        CallHistory.add(c, "+70000000001", source = "server", level = "red", server = "ok")
        CallHistory.add(c, "", kind = "hidden", source = "hidden", level = "yellow")
        val r = recycler().allViews().filterIsInstance<RecyclerView>().first()
        assertEquals(2, r.adapter!!.itemCount)
    }

    @Test fun clearAsksConfirmationThenEmptiesHistory() {
        CallHistory.add(c, "+70000000001")
        val act = Robolectric.buildActivity(CallHistoryActivity::class.java).setup().get()
        act.window.decorView.button("Очистить")!!.performClick()
        assertEquals(1, CallHistory.count(c)) // пока не подтвердили — записи на месте
        val dlg = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, CallHistory.count(c))
    }

    @Test fun detailsCopyAndLabelApplyToAllEntriesOfNumber() {
        val e1 = CallHistory.add(c, "+70000000001", source = "server", level = "red", server = "http:530")!!
        CallHistory.add(c, "+70000000001", source = "server", level = "yellow", server = "ok")
        val act = Robolectric.buildActivity(CallDetailActivity::class.java, Intent(c, CallDetailActivity::class.java).putExtra("id", e1.id)).setup().get()
        val v = act.window.decorView
        v.button("Скопировать")!!.performClick()
        val clip = (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(clip.contains("+70000000001") && clip.contains("HTTP 530"))
        v.button("Проверенный")!!.performClick()
        CallHistory.all(c).forEach { assertEquals(Label.TRUSTED, Labels.get(c, it.number)) }
    }

    @Test fun kazakhStringsExistForHistory() {
        S.lang = "kk"
        listOf("hist_title", "hist_empty", "hist_clear", "lbl_scam", "lbl_trusted", "labels_title", "tab_scam", "tab_trusted", "copy", "srv_ok", "auto_server")
            .forEach { assertFalse("kk: $it", S.t(it) == it); assertFalse("kk==ru: $it", S.t(it) == run { S.lang = "ru"; S.t(it).also { S.lang = "kk" } }) }
        assertEquals("Тарих", S.t("hist_title")); assertEquals("Алаяқ", S.t("lbl_scam")); assertEquals("Тексерілген", S.t("lbl_trusted"))
    }

    @Test fun oldJsonWithoutGeoIsReadableAndNewFieldsPersist() {
        val f = File(c.filesDir, "call_history.json")
        f.writeText("""[{"id":42,"t":1000,"n":"+77015551234","k":"call","s":"server","l":"green","sv":"ok","a":false,"c":"","p":false,"note":"old","ses":""}]""")
        val e = CallHistory.get(c, 42)!!
        assertEquals("+77015551234", e.number)
        assertEquals("green", e.level)
        assertEquals("old", e.note)
        assertEquals("", e.geo)
        assertEquals("", e.direction)
        assertEquals(1, CallHistory.count(c))
        val id = CallHistory.begin(c, "+77271234567", "call")
        CallHistory.finish(c, id, "clear", "server", "ok", direction = "in")
        val n = CallHistory.get(c, id)!!
        assertTrue(n.geo.contains("Алматы"))
        assertEquals("in", n.direction)
        assertEquals(2, CallHistory.count(c))
        assertEquals("old", CallHistory.get(c, 42)!!.note) // старая запись на месте
    }
}
