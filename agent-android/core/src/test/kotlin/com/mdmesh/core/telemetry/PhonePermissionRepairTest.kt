package com.mdmesh.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Test

class PhonePermissionRepairTest {
    @Test fun `owner repairs missing permissions and checks the result`() {
        val granted = mutableSetOf<String>()
        val attempts = mutableListOf<String>()
        val repair = PhonePermissionRepair(
            isOwner = { true }, isGranted = { it in granted }, isPolicyDenied = { false },
            grant = { attempts.add(it); granted.add(it) },
        )
        assertEquals(emptyList<String>(), repair.ensure(listOf("state", "numbers")))
        assertEquals(listOf("state", "numbers"), attempts)
        repair.ensure(listOf("state", "numbers"))
        assertEquals(2, attempts.size)
    }

    @Test fun `non owner cannot grant permissions`() {
        val attempts = mutableListOf<String>()
        val repair = PhonePermissionRepair(
            isOwner = { false }, isGranted = { false }, isPolicyDenied = { false },
            grant = { attempts.add(it) },
        )
        assertEquals(listOf("state"), repair.ensure(listOf("state")))
        assertEquals(emptyList<String>(), attempts)
    }

    @Test fun `explicit administrator denial is preserved`() {
        val granted = mutableSetOf<String>()
        val repair = PhonePermissionRepair(
            isOwner = { true }, isGranted = { it in granted }, isPolicyDenied = { it == "state" },
            grant = { granted.add(it) },
        )
        assertEquals(listOf("state"), repair.ensure(listOf("state", "numbers")))
        assertEquals(setOf("numbers"), granted)
    }

    @Test fun `policy lookup or grant failure leaves permission missing and continues`() {
        val granted = mutableSetOf<String>()
        val repair = PhonePermissionRepair(
            isOwner = { true }, isGranted = { it in granted },
            isPolicyDenied = { if (it == "unknown") error("unavailable") else false },
            grant = { if (it == "failed") error("refused") else granted.add(it) },
        )
        assertEquals(listOf("unknown", "failed"), repair.ensure(listOf("unknown", "failed", "ok")))
        assertEquals(setOf("ok"), granted)
    }

    @Test fun `unsuccessful grant is reported as missing`() {
        val repair = PhonePermissionRepair(
            isOwner = { true }, isGranted = { false }, isPolicyDenied = { false }, grant = { false },
        )
        assertEquals(listOf("state"), repair.ensure(listOf("state")))
    }
}
