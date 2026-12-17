package com.mdmesh.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootstrapWifiQrTest {
    private val prefix = "android.app.extra.PROVISIONING_WIFI_"
    private fun qr(ssid: String = "Office", type: String = "WPA", password: String = "password123") = JSONObject()
        .put(prefix + "SSID", ssid).put(prefix + "SECURITY_TYPE", type).put(prefix + "PASSWORD", password)

    @Test fun absentWifiIsOptional() {
        assertTrue(BootstrapWifiQr.parse(JSONObject()) is BootstrapWifiQr.Result.Absent)
    }

    @Test fun validWpaAndHexPskAreAcceptedWithoutExposingPassword() {
        val input = qr(password = "password123").put(prefix + "HIDDEN", true)
        val result = BootstrapWifiQr.parse(input) as BootstrapWifiQr.Result.Valid
        assertEquals("Office", result.wifi.ssid)
        assertTrue(result.wifi.hidden)
        assertFalse(result.wifi.toString().contains("password123"))
        assertTrue(BootstrapWifiQr.parse(qr(password = "a".repeat(64))) is BootstrapWifiQr.Result.Valid)
        assertEquals("\"a\\\"b\\\\c\"", BootstrapWifiConnector.quote("a\"b\\c"))
        assertTrue(BootstrapWifiConnector.matchesSsid("\"Office\"", "Office"))
        assertTrue(BootstrapWifiConnector.matchesSsid("4f6666696365", "Office"))
        assertFalse(BootstrapWifiConnector.matchesSsid("\"Other\"", "Office"))
    }

    @Test fun rejectsUnsupportedOrIncompleteAndMalformedNetworks() {
        val invalid = listOf(
            qr(type = "NONE"), qr(type = "EAP"), qr(password = "short"),
            qr(password = "x".repeat(64)),
            qr(ssid = "a".repeat(33)), qr(ssid = "a\nb"), JSONObject().put(prefix + "SSID", "Office"),
            qr().put(prefix + "HIDDEN", "true"), qr().put(prefix + "PROXY_HOST", "proxy.example"),
            qr().put(prefix + "PAC_URL", "https://proxy.example/proxy.pac"),
        )
        invalid.forEachIndexed { index, value ->
            val result = BootstrapWifiQr.parse(value)
            assertTrue("Invalid Wi-Fi case $index was accepted", result is BootstrapWifiQr.Result.Invalid)
        }
    }
}
