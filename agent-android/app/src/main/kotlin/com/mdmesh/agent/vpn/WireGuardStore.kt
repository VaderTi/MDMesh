package com.mdmesh.agent.vpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal class SavedTunnel(
    val id: String,
    val name: String,
    val config: String,
    val locked: Boolean,
) {
    fun withLock(locked: Boolean) = SavedTunnel(id, name, config, locked)
}

@Serializable
internal data class WireGuardState(
    val tunnels: Map<String, SavedTunnel> = emptyMap(),
    val active: String? = null,
    val ownsAlwaysOn: Boolean = false,
    val ownsRestriction: Boolean = false,
    val enrollment: String? = null,
) {
    val activeTunnel: SavedTunnel? get() = tunnels[active]

    fun withPolicyFrom(journal: WireGuardState): WireGuardState =
        copy(ownsAlwaysOn = journal.ownsAlwaysOn, ownsRestriction = journal.ownsRestriction)

    fun checkActivation(id: String) {
        if (!canActivate(id)) throw VpnFailure("tunnel_conflict")
    }

    fun canActivate(id: String): Boolean =
        (active == null || active == id) && tunnels.values.none { it.id != id && it.locked }

    fun checkStop(id: String) {
        if (tunnels[id]?.locked == true) throw VpnFailure("tunnel_locked")
    }

    fun localProfiles(isRunning: (String) -> Boolean): List<LocalWireGuardProfile> = tunnels.values.map { tunnel ->
        val state = when {
            active != tunnel.id -> LocalWireGuardState.OFF
            isRunning(tunnel.id) -> LocalWireGuardState.ON
            else -> LocalWireGuardState.RESTORING
        }
        val action = when {
            tunnel.locked -> null
            state != LocalWireGuardState.OFF -> LocalWireGuardAction.DISCONNECT
            canActivate(tunnel.id) -> LocalWireGuardAction.CONNECT
            else -> null
        }
        LocalWireGuardProfile(tunnel.id, tunnel.name, state, tunnel.locked, action)
    }
}

internal enum class LocalWireGuardState { OFF, ON, RESTORING }

internal enum class LocalWireGuardAction { CONNECT, DISCONNECT }

internal data class LocalWireGuardProfile(
    val id: String,
    val name: String,
    val state: LocalWireGuardState,
    val locked: Boolean,
    val action: LocalWireGuardAction?,
)

internal data class LocalVpnDetails(
    val profile: LocalWireGuardProfile,
    val addresses: List<String> = emptyList(),
    val endpoints: List<String> = emptyList(),
    val dns: List<String> = emptyList(),
    val traffic: WireGuardTraffic? = null,
    val recovery: RecoveryStats? = null,
)

internal data class WireGuardTraffic(val lastHandshakeSec: Long?, val rxBytes: Long, val txBytes: Long)

internal class VpnFailure(val code: String) : Exception(code)

@Singleton
internal class WireGuardStore @Inject constructor(@ApplicationContext context: Context) {
    private val base = File(context.noBackupFilesDir, "wireguard.state")
    private val file = AtomicFile(base)

    fun load(): WireGuardState {
        val contents = try {
            file.readFully()
        } catch (e: java.io.FileNotFoundException) {
            if (base.exists() || File(base.path + ".bak").exists()) throw e
            return WireGuardState()
        }
        check(contents.size >= HEADER_SIZE + TAG_BITS / Byte.SIZE_BITS && contents[0].toInt() == VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, contents, 1, IV_SIZE))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(contents, HEADER_SIZE, contents.size - HEADER_SIZE)
        return Json.decodeFromString(plain.decodeToString())
    }

    fun save(state: WireGuardState) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        check(cipher.iv.size == IV_SIZE)
        cipher.updateAAD(AAD)
        val encrypted = cipher.doFinal(Json.encodeToString(state).encodeToByteArray())
        val packet = byteArrayOf(VERSION.toByte()) + cipher.iv + encrypted
        val stream = file.startWrite()
        try {
            stream.write(packet)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (e: java.io.IOException) {
            file.failWrite(stream)
            throw e
        }
        check(file.readFully().contentEquals(packet))
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (store.getKey(KEY, null) as? SecretKey)?.let { return it }
        check(create && !base.exists())
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(KEY_BITS)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY = "mdmesh-wireguard-state-v1"
        const val VERSION = 1
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val KEY_BITS = 256
        const val HEADER_SIZE = 1 + IV_SIZE
        val AAD = "mdmesh:wireguard:state:v1".encodeToByteArray()
    }
}
