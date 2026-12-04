package kz.shield.app

import android.app.Activity
import android.content.Context
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * 2.5.2: индикатор связи с сервером: «Подключение к серверу…» → «Сервер подключён» /
 * «Подключён запасной сервер…» / «Сервер недоступен». Используется на главном экране и в Настройках.
 */
object ConnStatus {
    /** ok / fallback / fail — по ответу /health (на запасном сервере voice_note выключен). */
    fun state(r: Result<JSONObject>): String = r.fold(
        onSuccess = { j ->
            val f = j.optJSONObject("features")
            if (f != null && !f.optBoolean("voice_note", true)) "fallback" else "ok"
        },
        onFailure = { "fail" }
    )

    fun text(r: Result<JSONObject>): String = when (state(r)) {
        "ok" -> S.t("st_conn_ok")
        "fallback" -> S.t("st_conn_fallback")
        else -> S.f("st_conn_fail", r.exceptionOrNull()?.let { Api.describe(it) } ?: "—")
    }

    fun callout(c: Context, r: Result<JSONObject>): LinearLayout = when (state(r)) {
        "ok" -> Ui.callout(c, "green", R.drawable.ic_check_circle, text(r), false)
        "fallback" -> Ui.callout(c, "info", R.drawable.ic_help, text(r), false)
        else -> Ui.callout(c, "yellow", R.drawable.ic_warning, text(r), false)
    }

    /** Главный экран: обновить канал ntfy, найти рабочий адрес, проверить /health — со статусом. */
    fun refresh(a: Activity, box: LinearLayout, onRetry: () -> Unit) {
        if (Prefs.serverIsPlaceholder(a) && !AutoServer.enabled(a)) return
        val app = a.applicationContext
        Run.withStatus(box, ProgressLogic.SERVER, work = {
            try { Servers.revalidate(app) } catch (_: Throwable) { }
            Api.health(app)
        }) { r ->
            if (a.isFinishing || a.isDestroyed) return@withStatus
            box.removeAllViews()
            val v = callout(a, r)
            val st = state(r)
            box.addView(v)
            if (st == "fail") {
                box.addView(Ui.button(a, S.t("retry_check"), Ui.GREY, R.drawable.ic_verified) { onRetry() })
            } else if (st == "fallback") {
                // 2.5.5: запасной сервер — не навсегда: кнопка «вернуться на основной» и автоповтор каждые 30 с, пока плашка на экране.
                box.addView(Ui.button(a, S.t("retry_main"), Ui.GREY, R.drawable.ic_verified) { onRetry() })
                box.postDelayed({
                    if (box.isAttachedToWindow && !a.isFinishing && !a.isDestroyed) refresh(a, box, onRetry)
                }, 30_000)
            }
        }
    }
}
