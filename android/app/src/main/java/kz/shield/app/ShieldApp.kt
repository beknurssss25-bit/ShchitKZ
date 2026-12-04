package kz.shield.app

import android.app.Application

class ShieldApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        // Каждый шаг запуска защищён отдельно: сбой одного не мешает остальным и не убивает процесс,
        // в котором в этот момент может идти обработка входящего звонка.
        guard("server") { Prefs.migrateServer(this) }
        guard("lang") { S.lang = Prefs.lang(this) }
        guard("ui") { Ui.init(this) }
        guard("labels") { Labels.migrate(this) }
        guard("history") { CallHistory.recoverStale(this) }
        guard("channels") { Notifier.createChannels(this) }
        guard("postcall") { PostCallPrompt.register(this) }
        guard("autoserver") { AutoServer.startPeriodic(this) }
    }

    private fun guard(where: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) { try { CallHistory.handled(this, "ShieldApp.$where", t) } catch (_: Throwable) { } }
    }
}
