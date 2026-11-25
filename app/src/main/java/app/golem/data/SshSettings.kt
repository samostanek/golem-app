package app.golem.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.golem.core.live.SshConfig
import app.golem.core.live.SshEndpoint
import app.golem.core.live.TrustedHostKeys
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What the SSH settings screen edits. Passwords are plain here and encrypted at rest. */
data class SshForm(
    val host: String = DEFAULT_HOST,
    val port: Int = 22,
    val user: String = DEFAULT_USER,
    val password: String = "",
    val useJump: Boolean = false,
    val jumpHost: String = "",
    val jumpPort: Int = 22,
    val jumpUser: String = "",
    val jumpPassword: String = "",
) {
    /** A connectable configuration, or null if something required is missing. */
    fun toConfig(): SshConfig? {
        val target = SshEndpoint(host.trim(), port, user.trim(), password).takeIf { it.isComplete && password.isNotEmpty() } ?: return null
        val jump = if (useJump) SshEndpoint(jumpHost.trim(), jumpPort, jumpUser.trim(), jumpPassword).takeIf { it.isComplete && jumpPassword.isNotEmpty() } ?: return null else null
        return SshConfig(target, jump)
    }

    companion object {
        /** tG, as named in docs/CONDUCTOR-STATUS-READONLY.md. Only reachable on the GOLEM network or through a jump host. */
        const val DEFAULT_HOST = "192.168.2.231"
        const val DEFAULT_USER = "golem"
    }
}

/**
 * SSH settings in DataStore. Passwords are encrypted with an AES-GCM key that never leaves the
 * Android Keystore; trusted host keys are stored as "host fingerprint" pairs.
 */
class SshSettings(context: Context) {
    private val store = context.applicationContext.golemStore

    private object K {
        val host = stringPreferencesKey("ssh_host")
        val port = intPreferencesKey("ssh_port")
        val user = stringPreferencesKey("ssh_user")
        val password = stringPreferencesKey("ssh_password_enc")
        val useJump = booleanPreferencesKey("ssh_use_jump")
        val jumpHost = stringPreferencesKey("ssh_jump_host")
        val jumpPort = intPreferencesKey("ssh_jump_port")
        val jumpUser = stringPreferencesKey("ssh_jump_user")
        val jumpPassword = stringPreferencesKey("ssh_jump_password_enc")
        val hostKeys = stringSetPreferencesKey("ssh_trusted_host_keys")
    }

    val form: Flow<SshForm> = store.data.map { it.toForm() }

    /** Trusted keys: host → fingerprint. */
    val hostKeys: Flow<Map<String, String>> = store.data.map { p -> parseKeys(p[K.hostKeys].orEmpty()) }

    suspend fun current(): SshForm = form.first()

    suspend fun trustedSnapshot(): TrustedHostKeys {
        val map = hostKeys.first()
        return TrustedHostKeys { map[it] }
    }

    suspend fun save(f: SshForm) {
        store.edit { p ->
            p[K.host] = f.host.trim(); p[K.port] = f.port; p[K.user] = f.user.trim()
            p[K.useJump] = f.useJump; p[K.jumpHost] = f.jumpHost.trim(); p[K.jumpPort] = f.jumpPort; p[K.jumpUser] = f.jumpUser.trim()
            if (f.password.isEmpty()) p.remove(K.password) else p[K.password] = Secrets.encrypt(f.password)
            if (f.jumpPassword.isEmpty()) p.remove(K.jumpPassword) else p[K.jumpPassword] = Secrets.encrypt(f.jumpPassword)
        }
    }

    suspend fun trust(hostPort: String, fingerprint: String) {
        store.edit { p ->
            val keys = parseKeys(p[K.hostKeys].orEmpty()) + (hostPort to fingerprint)
            p[K.hostKeys] = keys.map { (h, f) -> "$h $f" }.toSet()
        }
    }

    suspend fun forget(hostPort: String) {
        store.edit { p -> p[K.hostKeys] = parseKeys(p[K.hostKeys].orEmpty()).minus(hostPort).map { (h, f) -> "$h $f" }.toSet() }
    }

    private fun Preferences.toForm() = SshForm(
        host = this[K.host] ?: SshForm.DEFAULT_HOST,
        port = this[K.port] ?: 22,
        user = this[K.user] ?: SshForm.DEFAULT_USER,
        password = this[K.password]?.let(Secrets::decrypt).orEmpty(),
        useJump = this[K.useJump] ?: false,
        jumpHost = this[K.jumpHost].orEmpty(),
        jumpPort = this[K.jumpPort] ?: 22,
        jumpUser = this[K.jumpUser].orEmpty(),
        jumpPassword = this[K.jumpPassword]?.let(Secrets::decrypt).orEmpty(),
    )

    private fun parseKeys(set: Set<String>): Map<String, String> =
        set.mapNotNull { e -> e.split(' ', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
}

/** AES-GCM with a key held in the Android Keystore. */
private object Secrets {
    private const val ALIAS = "golem-ssh-passwords"
    private const val IV_BYTES = 12

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    /** Null if the value can't be decrypted (e.g. restored from a backup without the key). */
    fun decrypt(stored: String): String? = try {
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        String(c.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
    } catch (e: Exception) {
        null
    }
}
