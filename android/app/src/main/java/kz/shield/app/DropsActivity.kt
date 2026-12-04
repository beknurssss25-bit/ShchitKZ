package kz.shield.app

import android.os.Bundle
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity

/** Обучение: схема дропов + мини-тест «Это работа или схема?» */
class DropsActivity : AppCompatActivity() {
    // (вопрос ru, вопрос kk, это схема?, пояснение ru, пояснение kk)
    private val quiz = listOf(
        Q("«Нужны студенты: принимаешь переводы на свою карту и пересылаешь дальше, 10% твои».",
          "«Студенттер керек: картаңа аударым қабылдап, әрі қарай жібересің, 10% сенікі».", true,
          "Это отмывание украденных денег. Ты становишься дропом — уголовная ответственность.",
          "Бұл ұрланған ақшаны жылыстату. Сен дроп боласың — қылмыстық жауапкершілік."),
        Q("Кафе ищет официанта, оформление по трудовому договору, зарплата на твою карту раз в 2 недели.",
          "Кафеге даяшы керек, еңбек шартымен, жалақы 2 аптада бір рет картаңа.", false,
          "Нормальная работа: договор, понятные обязанности, деньги приходят тебе, а не «транзитом».",
          "Қалыпты жұмыс: шарт, түсінікті міндеттер, ақша саған келеді, «транзит» емес."),
        Q("«Сдай в аренду свою банковскую карту на месяц за 30 000 ₸, ничего делать не надо».",
          "«Банк картаңды бір айға 30 000 ₸-ге жалға бер, ештеңе істеудің керегі жоқ».", true,
          "Аренда карты = передача её мошенникам. Все операции по ней — на тебе.",
          "Картаны жалға беру = алаяқтарға беру. Барлық операция — сенің мойныңда."),
        Q("Репетитор по математике: занятия онлайн, оплата от родителей учеников.",
          "Математикадан репетитор: онлайн сабақ, ақыны оқушылардың ата-анасы төлейді.", false,
          "Обычная подработка: ты получаешь деньги за свою услугу.",
          "Қалыпты қосымша жұмыс: өз қызметің үшін ақша аласың."),
        Q("«Открой на себя ИП и пару карт в разных банках, мы заплатим 50 000 ₸ и заберём их».",
          "«Өз атыңа ЖК және бірнеше банкте карта аш, 50 000 ₸ төлеп, оларды аламыз».", true,
          "Карты и ИП «на себя» для чужих — классическая вербовка дропов.",
          "Бөгде адамдар үшін «өз атыңа» карта мен ЖК — дроптарды тартудың классикалық әдісі."),
        Q("«Работа в Telegram: просто сними наличные из банкомата и передай курьеру».",
          "«Telegram-дағы жұмыс: банкоматтан қолма-қол ақша алып, курьерге бер».", true,
          "Обналичивание украденных денег. Курьеры и «снимающие» — первые, кого задерживают.",
          "Ұрланған ақшаны қолма-қол ету. Курьерлер мен «ақша алушылар» бірінші ұсталады."),
    )
    data class Q(val ru: String, val kk: String, val scheme: Boolean, val exRu: String, val exKk: String)

    private var idx = 0
    private var score = 0
    private lateinit var quizBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("drops_title"))
        col.addView(Ui.body(this, S.t("drops_intro")))
        col.addView(Ui.label(this, S.t("tips_hdr")))
        val tips = Ui.card(this, Ui.RED)
        tips.addView(Ui.body(this, S.t("drops_tips")))
        col.addView(tips)
        col.addView(Ui.label(this, S.t("quiz")))
        quizBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(quizBox)
        showQuestion()
    }

    private fun showQuestion() {
        quizBox.removeAllViews()
        if (idx >= quiz.size) {
            quizBox.addView(Ui.h1(this, S.f("quiz_score", score, quiz.size), Ui.GREEN))
            quizBox.addView(Ui.button(this, S.t("quiz_restart")) { idx = 0; score = 0; showQuestion() })
            return
        }
        val q = quiz[idx]
        val card = Ui.card(this, Ui.SURFACE)
        card.addView(Ui.text(this, "${idx + 1}/${quiz.size}. " + if (S.lang == "kk") q.kk else q.ru, 16f))
        quizBox.addView(card)
        fun answer(saidScheme: Boolean) {
            val right = saidScheme == q.scheme
            if (right) score++
            quizBox.removeAllViews()
            quizBox.addView(card)
            val res = Ui.card(this, if (right) Ui.GREEN else Ui.RED)
            res.addView(Ui.text(this, (if (right) S.t("quiz_right") else S.t("quiz_wrong")) + (if (S.lang == "kk") q.exKk else q.exRu), 15f, true, Ui.INK))
            quizBox.addView(res)
            quizBox.addView(Ui.button(this, S.t("quiz_next")) { idx++; showQuestion() })
        }
        quizBox.addView(Ui.button(this, S.t("quiz_job"), Ui.BLUE, R.drawable.ic_check) { answer(false) })
        quizBox.addView(Ui.button(this, S.t("quiz_scheme"), Ui.GREY, R.drawable.ic_warning) { answer(true) })
    }
}
