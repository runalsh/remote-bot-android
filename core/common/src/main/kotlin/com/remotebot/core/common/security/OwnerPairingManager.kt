package com.remotebot.core.common.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom

data class PairingCodeState(
    val code: String,
    val expiresAtMs: Long,
)

/**
 * Generates and validates short-lived, single-use pairing codes for binding
 * the first Telegram owner when the whitelist is empty (fail-closed mode).
 */
class OwnerPairingManager(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()
    private val lock = Any()

    private val _pairingState = MutableStateFlow<PairingCodeState?>(null)
    val pairingState: StateFlow<PairingCodeState?> = _pairingState.asStateFlow()

    fun generateCode(): PairingCodeState {
        val codeInt = random.nextInt(1_000_000)
        val state =
            PairingCodeState(
                code = codeInt.toString().padStart(CODE_LENGTH, '0'),
                expiresAtMs = clock() + ttlMs,
            )
        synchronized(lock) {
            _pairingState.value = state
        }
        return state
    }

    fun consumeCode(input: String): Boolean {
        val normalized = input.trim()
        if (normalized.isEmpty()) return false

        synchronized(lock) {
            val current = _pairingState.value ?: return false
            if (clock() > current.expiresAtMs) {
                _pairingState.value = null
                return false
            }
            val expectedBytes = current.code.toByteArray(Charsets.UTF_8)
            val inputBytes = normalized.toByteArray(Charsets.UTF_8)
            val matches = MessageDigest.isEqual(expectedBytes, inputBytes)
            if (matches) {
                _pairingState.value = null
            }
            return matches
        }
    }

    fun clear() {
        synchronized(lock) {
            _pairingState.value = null
        }
    }

    companion object {
        const val CODE_LENGTH = 6
        const val DEFAULT_TTL_MS = 5 * 60 * 1000L
    }
}
