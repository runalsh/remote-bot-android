package com.remotebot.core.common.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnerPairingManagerTest {
    @Test
    fun generateAndConsumeCodeSingleUse() {
        var now = 1_000L
        val manager = OwnerPairingManager(ttlMs = 60_000L, clock = { now })

        val state = manager.generateCode()
        assertEquals(6, state.code.length)
        assertTrue(state.code.all { it.isDigit() })

        assertFalse(manager.consumeCode("000000".takeIf { it != state.code } ?: "111111"))
        assertTrue(manager.consumeCode(state.code))
        assertNull(manager.pairingState.value)
        // Second use must fail
        assertFalse(manager.consumeCode(state.code))
    }

    @Test
    fun expiredCodeIsRejectedAndCleared() {
        var now = 1_000L
        val manager = OwnerPairingManager(ttlMs = 10_000L, clock = { now })

        val state = manager.generateCode()
        now = 12_000L

        assertFalse(manager.consumeCode(state.code))
        assertNull(manager.pairingState.value)
    }
}
