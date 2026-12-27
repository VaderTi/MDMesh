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

    @Test
    @Config(sdk = [28, 35])
    fun diagnosticsUseTheDeviceLanguageAndFormatArguments() {
        val english = resources("en")
        for (language in listOf("ru", "uk")) {
            val res = resources(language)
            val value = res.getString(R.string.diagnostics_target_user, 37)
            assertTrue(value.contains("37"))
            assertTrue(value != english.getString(R.string.diagnostics_target_user, 37))
            val configuration = res.getString(R.string.diagnostics_id_time, "123", "rev-2", "07:15")
            assertTrue(listOf("123", "rev-2", "07:15").all { it in configuration })
        }
        assertTrue(resources("uk").getString(R.string.diagnostics_title).contains("Діагностика"))
        assertTrue(resources("ru").getString(R.string.diagnostics_title).contains("Диагностика"))
    }

    @Test
    @Config(sdk = [28, 35])
    fun diagnosticsUseTheCorrectTimeUnit() {
        val endings = mapOf(
            "en" to listOf("second", "seconds", "seconds"),
            "ru" to listOf("секунда", "секунды", "секунд"),
            "uk" to listOf("секунду", "секунди", "секунд"),
        )
        for ((language, units) in endings) {
            val res = resources(language)
            for ((count, unit) in listOf(1, 2, 5).zip(units)) {
                val message = res.getQuantityString(R.plurals.diagnostics_waiting, count, count)
                assertTrue(message, message.endsWith("$count $unit."))
            }
        }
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
