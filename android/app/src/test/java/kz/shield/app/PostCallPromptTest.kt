package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PostCallPromptTest {
    private lateinit var c: Context

    @Before
    fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        Blacklist.clear(c)
        Prefs.setLastPrompted(c)
        // сбрасываем «уже спрашивали»: сохраняем звонок заново
    }

    private fun call(number: String, level: String) {
        Prefs.saveLastCall(c, number, level)
    }

    @Test fun asksWhenRed() {
        call("+77000000001", "red")
        assertTrue(PostCallPrompt.shouldAsk(c))
    }

    @Test fun asksWhenYellow() {
        call("+77000000001", "yellow")
        assertTrue(PostCallPrompt.shouldAsk(c))
    }

    @Test fun skipsGreen() {
        call("+77000000001", "green")
        assertFalse(PostCallPrompt.shouldAsk(c))
    }

    @Test fun skipsIfAlreadyBlacklisted() {
        Blacklist.add(c, "+77000000001")
        call("8 700 000 00 01", "red")
        assertFalse(PostCallPrompt.shouldAsk(c))
    }

    @Test fun skipsIfAlreadyPrompted() {
        call("+77000000001", "red")
        Prefs.setLastPrompted(c)
        assertFalse(PostCallPrompt.shouldAsk(c))
    }
}
