package kz.shield.app

/**
 * 2.5.0: единственное место, где состояние проверки голоса превращается в текст для живого звонка.
 * Правило: пока нет НАСТОЯЩЕЙ оценки — только нейтральное «Защита звонка активна». Никаких «недоступно», «тихо», «ошибка сервера»,
 * никаких предложений загрузить голосовое или записать 10 секунд: тихая повторная попытка идёт без слов.
 */
object VoiceGuardUi {
    fun statusText(s: VoiceGuardBus.State): String =
        if (s.phase == VoiceGuardBus.Phase.LISTENING && s.level != VoiceGuardLogic.Level.COLLECTING) levelText(s.level)
        else S.t("vg_n_active")

    /** true, если есть настоящая оценка, которую можно показать. */
    fun hasRealScore(s: VoiceGuardBus.State) =
        s.phase == VoiceGuardBus.Phase.LISTENING && s.level != VoiceGuardLogic.Level.COLLECTING
}
