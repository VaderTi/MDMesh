package com.mdmesh.agent

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AgentLocalizationTest {
    private fun resources(language: String) = ApplicationProvider.getApplicationContext<Application>().let { app ->
        val configuration = Configuration(app.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        app.createConfigurationContext(configuration).resources
    }

    @Test fun statusAndKioskFollowDeviceLanguage() {
        assertEquals("Сервер", resources("ru").getString(R.string.status_label_server))
        assertEquals("Вийти з кіоску", resources("uk").getString(R.string.kiosk_exit_button))
        assertEquals("Exit kiosk", resources("fr").getString(R.string.kiosk_exit_button))
    }

    @Test fun pinErrorsHavePluralForms() {
        for (language in listOf("ru", "uk")) {
            val res = resources(language)
            for (count in listOf(1, 2, 5)) {
                assertTrue(res.getQuantityString(R.plurals.kiosk_exit_wrong_pin, count, count).contains("$count"))
            }
        }
    }
}
