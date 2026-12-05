package kz.shield.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {
    private var connBox: LinearLayout? = null

    // 2.5.11: вопрос про автопроверку на громкой связи показываем один раз, после системных диалогов первого запуска
    private var permPending = false
    private var roleOpen = false
    private var askShown = false

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        roleOpen = false
        render()
        maybeAskAutoSpeaker()
    }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        PostCallPrompt.register(this)
        requestRoleIfNeeded()
        permPending = false
    }
    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) {
            Prefs.setAutoSpeaker(this, false)
            Toast.makeText(this, S.t("perm_mic"), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.firstRunDone(this)) {
            Prefs.setFirstRunDone(this)
            // READ_CONTACTS нужен, чтобы звонки от сохранённых людей вообще не трогать. Без него приложение тоже работает.
            val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            permPending = true
            permLauncher.launch(perms.toTypedArray())
        }
    }

    override fun onResume() {
        super.onResume()
        PostCallPrompt.register(this)
        render()
        maybeAskAutoSpeaker()
        // Сверяем адрес с каналом; если появился новый — перерисовываем (пропадает плашка «адрес не настроен»).
        val before = Prefs.serverUrl(this)
        AutoServer.recheckAsync(this) { runOnUiThread { try { if (!isFinishing && Prefs.serverUrl(this) != before) render() } catch (_: Throwable) { } } }
    }

    private fun screeningEnabled(): Boolean? {
        if (Build.VERSION.SDK_INT < 29) return null
        return getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    }

    fun requestRoleIfNeeded() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && !rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
                roleOpen = true
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            }
        }
    }

    /** Один раз после установки/обновления: крупный вопрос «Включить автопроверку на громкой связи?». До ответа настройка выключена. */
    private fun maybeAskAutoSpeaker() {
        if (askShown || permPending || roleOpen || isFinishing || isDestroyed) return
        if (Prefs.autoSpeakerAsked(this)) return
        askShown = true
        val body = android.widget.TextView(this).apply {
            text = S.t("auto_spk_consent"); textSize = 20f
            setPadding(Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 8))
        }
        AlertDialog.Builder(this)
            .setTitle(S.t("auto_spk_setting"))
            .setView(body)
            .setCancelable(false)
            .setPositiveButton(S.t("auto_spk_on")) { _, _ ->
                Prefs.setAutoSpeakerAsked(this)
                Prefs.setAutoSpeaker(this, true)
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            .setNegativeButton(S.t("auto_spk_later")) { _, _ -> Prefs.setAutoSpeakerAsked(this) }
            .show()
    }

    /** Android 14+: без этого разрешения вместо красного экрана придёт обычное уведомление. */
    private fun fullScreenOff(): Boolean =
        Build.VERSION.SDK_INT >= 34 && getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == false

    private fun openFullScreenSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
        }
    }

    private fun open(cls: Class<*>) = View.OnClickListener { startActivity(Intent(this, cls)) }

    private fun render() {
        val col: LinearLayout = Ui.page(this, S.t("app"))

        col.addView(Ui.topBar(this, S.t("app")) { code -> Prefs.setLang(this, code); render() })

        val crash = CrashLog.load(this)
        if (!crash.isNullOrBlank()) {
            col.addView(Ui.callout(this, "red", R.drawable.ic_warning, S.t("crash_banner"), true))
            col.addView(Ui.button(this, S.t("crash_copy"), Ui.GREY, R.drawable.ic_check) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("crash", crash))
                Toast.makeText(applicationContext, S.t("crash_copied"), Toast.LENGTH_SHORT).show()
                CrashLog.clear(this)
                render()
            })
        }

        val on = screeningEnabled()
        val statusText = when (on) { true -> S.t("protect_on"); false -> S.t("protect_off"); null -> S.t("protect_old") }
        col.addView(Ui.statusCard(this, on, statusText, S.t("home_sub"), if (on == false) S.t("enable") else null) { requestRoleIfNeeded() })

        // 2.5.2: индикатор сервера «Подключение к серверу…» → подключён / запасной / недоступен
        connBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(connBox)
        connBox?.let { box -> ConnStatus.refresh(this, box) { render() } }

        if (on == false && PhoneSetupActivity.vendor() != "other")
            col.addView(Ui.callout(this, "info", R.drawable.ic_settings, S.t("m_setup"), true) {
                startActivity(Intent(this, PhoneSetupActivity::class.java))
            })
        if (Prefs.serverIsPlaceholder(this))
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("server_not_set"), true) {
                startActivity(Intent(this, SettingsActivity::class.java))
            })
        if (fullScreenOff())
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("fsi_off"), true) { openFullScreenSettings() })

        col.addView(Ui.cta(this, S.t("m_calls"), S.t("call_cta_sub"), R.drawable.ic_mic) {
            startActivity(Intent(this, AlertActivity::class.java).putExtra("number", Prefs.lastNumber(this)).putExtra("level", "green").putExtra("manual", true))
        })

        col.addView(Ui.label(this, S.t("sec_check")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_receipt, S.t("m_receipt")) { startActivity(Intent(this, ReceiptCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_link, S.t("m_link")) { startActivity(Intent(this, LinkCheckActivity::class.java)) },
            // 2.5.1: новые проверки — в списке «Проверить», а не крупными карточками (просьба пользователя)
            Ui.item(R.drawable.ic_mic, S.t("m_voice")) { startActivity(Intent(this, VoiceNoteActivity::class.java)) },
            Ui.item(R.drawable.ic_mic, S.t("m_vg")) { startActivity(Intent(this, VoiceGuardActivity::class.java)) },
            Ui.item(R.drawable.ic_camera, S.t("m_media")) { startActivity(Intent(this, MediaCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_sms, S.t("m_text")) { startActivity(Intent(this, TextCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_history, S.t("hist_title")) { startActivity(Intent(this, CallHistoryActivity::class.java)) },
        )))

        col.addView(Ui.label(this, S.t("sec_protect")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_group, S.t("m_family")) { startActivity(Intent(this, FamilyActivity::class.java)) },
            Ui.item(R.drawable.ic_school, S.t("m_drops")) { startActivity(Intent(this, DropsActivity::class.java)) },
            Ui.item(R.drawable.ic_book, S.t("m_advice")) { startActivity(Intent(this, AdviceActivity::class.java)) },
        )))

        col.addView(Ui.label(this, S.t("sec_more")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_scam, S.t("bl_title")) { startActivity(Intent(this, BlacklistActivity::class.java)) },
            Ui.item(R.drawable.ic_play, S.t("m_demo")) { demoCall() },
            Ui.item(R.drawable.ic_verified, S.t("m_setup")) { startActivity(Intent(this, PhoneSetupActivity::class.java)) },
            Ui.item(R.drawable.ic_settings, S.t("m_settings")) { startActivity(Intent(this, SettingsActivity::class.java)) },
        )))
    }

    /** Для жюри: имитация входящего звонка с демо-номера из базы спама (без настоящего звонка). */
    private fun demoCall() {
        val number = "+70000000001"
        // 2.5.2: «Проверка запущена… → Проверка номера…» на главном экране, пока идёт запрос
        val box = connBox ?: LinearLayout(this)
        Run.withStatus(box, ProgressLogic.NUMBER, work = {
            // Те же правила, что у настоящего звонка: сначала метки (мошенник/проверенный), потом сервер.
            NumberCheck.evaluate(this, number) {
                try {
                    val j = Api.checkNumber(this, number, 5000)
                    DisposableNumbers.remember(this, number, j)
                    val msg = j.optString(if (S.lang == "kk") "message_kk" else "message_ru")
                    NumberCheck.Verdict(j.optString("level", "unknown").ifEmpty { "unknown" }, arrayListOf(msg), false, false, "server", "ok")
                } catch (e: Exception) {
                    // 2.5.7: без сервера — снимок базы жалоб из приложения
                    val off = OfflineSpam.lookup(this, number)
                    if (off != null) NumberCheck.Verdict(off.level(), arrayListOf(off.message()), false, false, "ai", "offline_db")
                    else NumberCheck.Verdict("unknown", arrayListOf(S.f("net_error", "offline")), false, false, "server", Api.statusCode(e))
                }
            }
        }) { r ->
            if (isFinishing || isDestroyed) return@withStatus
            box.removeAllViews()
            val v = r.getOrNull()
            // Для демонстрации без сервера показываем красный экран (как раньше), но в истории пишем правду: «не удалось проверить».
            val level = if (v == null || (v.level == "unknown" && v.source == "server")) "red" else v.level
            if (v != null) CallHistory.record(this, number, "demo", v)
            Prefs.saveLastCall(this, number, level)
            Notifier.vibrate(this, level == "red")
            startActivity(Notifier.alertIntent(this, number, level, v?.reasons ?: arrayListOf(S.f("net_error", "offline"))))
        }
    }

    companion object {
        fun qrOptions() = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(S.t("scan_prompt")).setBeepEnabled(false).setOrientationLocked(false)
    }
}
