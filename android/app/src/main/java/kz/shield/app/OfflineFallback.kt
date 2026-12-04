package kz.shield.app

import android.content.Context
import org.json.JSONObject

/**
 * 2.5.7: «сервер, а если его нет — телефон». Пока сервер отвечает (основной или адрес из канала обновления),
 * всё работает как раньше. Если сервера нет или на запасном сервере нет моделей (only_main_server) — проверяем
 * ИИ-моделью внутри приложения и честно подписываем: «Проверено на телефоне (без интернета)».
 */
object OfflineFallback {
    /** Проверка на телефоне не удалась (мало памяти, нет модели, файл не читается) — [msg] уже на языке пользователя. */
    class LocalFailure(val msg: String, cause: Throwable? = null) : Exception(msg, cause)

    private fun serverUsable(j: JSONObject?): Boolean =
        j != null && !j.optBoolean("only_main_server") && j.optBoolean("available", true)

    private fun <T> guard(block: () -> T): T = try { block() } catch (e: OutOfMemoryError) {
        throw LocalFailure(S.t("local_oom"), e)
    } catch (e: Throwable) {
        throw LocalFailure(OnDeviceAi.message(e), e)
    }

    /** Голосовое: сервер -> при неудаче телефон. */
    fun voice(c: Context, data: ByteArray, server: () -> JSONObject, stage: (String) -> Unit = {}): JSONObject =
        run(server, OnDeviceAi.hasAsset(c, OnDeviceAi.VOICE_ASSET)) { guard { OnDeviceVoice.analyze(c, data, stage) } }

    /** Фото/видео: сервер -> при неудаче телефон. */
    fun media(c: Context, kind: String, data: ByteArray, server: () -> JSONObject, stage: (String) -> Unit = {}): JSONObject =
        run(server, OnDeviceAi.hasAsset(c, OnDeviceAi.IMAGE_ASSET)) {
            guard { if (kind == "video") OnDeviceImage.analyzeVideo(c, data, stage) else OnDeviceImage.analyzeImage(c, data, stage) }
        }

    internal fun run(server: () -> JSONObject, hasModel: Boolean, local: () -> JSONObject): JSONObject {
        var err: Throwable? = null
        val j = try { server() } catch (e: Exception) { err = e; null }
        if (serverUsable(j)) return j!!
        if (!hasModel) { if (j != null) return j; throw err!! }
        return try { local() } catch (e: LocalFailure) {
            // файл не читается на телефоне — это не новость для пользователя: показываем исходную ошибку сервера, как в 2.5.6
            val bad = when (val cz = e.cause) { null, is OutOfMemoryError -> false; is OnDeviceAi.Unavailable -> cz.kind != "low_ram" && cz.kind != "oom"; else -> true }   // мало памяти — честно говорим про память
            if (bad && err != null) throw err
            if (j != null) return j   // запасной сервер ответил «только на основном» — покажем его честное сообщение
            throw e
        }
    }
}
