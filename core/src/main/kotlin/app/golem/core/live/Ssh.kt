package app.golem.core.live

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** One SSH login: host, port, user, password. */
data class SshEndpoint(val host: String, val port: Int = 22, val user: String, val password: String) {
    val hostPort: String get() = if (port == 22) host else "[$host]:$port"
    val isComplete: Boolean get() = host.isNotBlank() && user.isNotBlank() && port in 1..65535
}

/** Where to connect, optionally through a jump host (like `ssh -J jump target`). */
data class SshConfig(val target: SshEndpoint, val jump: SshEndpoint? = null)

/** Trusted host keys by "host" or "[host]:port", as OpenSSH-style "SHA256:…" fingerprints. */
fun interface TrustedHostKeys {
    fun fingerprint(hostPort: String): String?
}

/** The server's host key isn't trusted yet ([previous] null) or differs from the trusted one. */
class UntrustedHostKeyException(val hostPort: String, val fingerprint: String, val previous: String?) :
    IOException(if (previous == null) "Unknown host key for $hostPort ($fingerprint)" else "Host key of $hostPort changed to $fingerprint")

class SshAuthException(message: String) : IOException(message)

/**
 * A connection to tG that can only run [ReadOnlyCommand]s. Host keys must match [trusted]
 * (trust on first use is the caller's job: catch [UntrustedHostKeyException], ask, store).
 */
class SshConnection(private val config: SshConfig, private val trusted: TrustedHostKeys) : Closeable {
    private val jsch = JSch()
    private var jumpSession: Session? = null
    private var session: Session? = null

    val isConnected: Boolean get() = session?.isConnected == true

    suspend fun connect(timeoutMs: Int = 15_000) = withContext(Dispatchers.IO) {
        close()
        val target = config.target
        val jump = config.jump
        session = if (jump == null) {
            open(target, target.host, target.port, target.hostPort, timeoutMs, compress = true)
        } else {
            val j = open(jump, jump.host, jump.port, jump.hostPort, timeoutMs).also { jumpSession = it }
            val localPort = j.setPortForwardingL(0, target.host, target.port)
            open(target, "127.0.0.1", localPort, target.hostPort, timeoutMs, compress = true)
        }
    }

    private fun open(login: SshEndpoint, host: String, port: Int, alias: String, timeoutMs: Int, compress: Boolean = false): Session {
        val repo = CheckingRepository(trusted)
        jsch.hostKeyRepository = repo
        val s = jsch.getSession(login.user, host, port)
        s.setHostKeyAlias(alias)
        s.setPassword(login.password)
        s.userInfo = PasswordUserInfo(login.password)
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        // tG's answers are JSON and log text: zlib shrinks them several times. Falls back to
        // none if the server doesn't offer it. (Only on the target; through a jump host the
        // tunnel already carries compressed data.)
        if (compress) {
            s.setConfig("compression.s2c", "zlib@openssh.com,zlib,none")
            s.setConfig("compression.c2s", "zlib@openssh.com,zlib,none")
        }
        s.setServerAliveInterval(15_000)
        s.setServerAliveCountMax(3)
        try {
            s.connect(timeoutMs)
        } catch (e: JSchException) {
            repo.rejected?.let { throw UntrustedHostKeyException(alias, it, trusted.fingerprint(alias)) }
            if (e.message?.contains("Auth", ignoreCase = true) == true) throw SshAuthException("Login to $alias as ${login.user} failed")
            throw IOException("SSH to $alias failed: ${e.message}", e)
        }
        return s
    }

    /** Runs [cmd] and returns its standard output. */
    suspend fun exec(cmd: ReadOnlyCommand, timeoutMs: Long = 30_000): String = withContext(Dispatchers.IO) {
        require(!cmd.streaming) { "${cmd.id} streams; use stream()" }
        val s = session?.takeIf { it.isConnected } ?: throw IOException("Not connected")
        val ch = jschIo { s.openChannel("exec") as ChannelExec }
        ch.setCommand(cmd.command)
        ch.setErrStream(null)
        val input = ch.inputStream
        jschIo { ch.connect(15_000) }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                if (input.available() > 0) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                } else if (ch.isClosed) {
                    if (input.available() <= 0) break
                } else {
                    if (System.currentTimeMillis() > deadline) throw IOException("${cmd.id} timed out")
                    Thread.sleep(20)
                }
                if (!isActive) break
            }
            out.toString(Charsets.UTF_8)
        } finally {
            ch.disconnect()
        }
    }

    /** Runs a streaming [cmd] (tail -F) and emits its lines until the flow is cancelled. */
    fun stream(cmd: ReadOnlyCommand): Flow<String> = callbackFlow {
        require(cmd.streaming) { "${cmd.id} doesn't stream; use exec()" }
        val s = session?.takeIf { it.isConnected } ?: throw IOException("Not connected")
        val ch = jschIo { s.openChannel("exec") as ChannelExec }
        ch.setCommand(cmd.command)
        ch.setErrStream(null)
        val reader = ch.inputStream.bufferedReader(Charsets.UTF_8)
        jschIo { ch.connect(15_000) }
        val job = launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val line = reader.readLine() ?: break
                    send(line)
                }
                close(if (s.isConnected) null else IOException("Connection lost"))
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose {
            job.cancel()
            ch.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    override fun close() {
        session?.disconnect()
        jumpSession?.disconnect()
        session = null
        jumpSession = null
    }

    companion object {
        /** OpenSSH-style fingerprint of a host key blob: "SHA256:" + unpadded base64. */
        fun fingerprint(keyBlob: ByteArray): String =
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(keyBlob))
    }
}

/** JSch reports channel failures as JSchException; callers only need to handle IOException. */
private inline fun <T> jschIo(block: () -> T): T = try {
    block()
} catch (e: JSchException) {
    throw IOException(e.message, e)
}

/** Accepts a host key only if its fingerprint equals the trusted one; remembers what it rejected. */
private class CheckingRepository(private val trusted: TrustedHostKeys) : HostKeyRepository {
    var rejected: String? = null

    override fun check(host: String, key: ByteArray): Int {
        val fp = SshConnection.fingerprint(key)
        val known = trusted.fingerprint(host)
        return when {
            known == fp -> HostKeyRepository.OK
            known == null -> HostKeyRepository.NOT_INCLUDED.also { rejected = fp }
            else -> HostKeyRepository.CHANGED.also { rejected = fp }
        }
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) {}
    override fun remove(host: String, type: String?) {}
    override fun remove(host: String, type: String?, key: ByteArray?) {}
    override fun getKnownHostsRepositoryID() = "golem-app"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

/** Answers password and keyboard-interactive prompts with the stored password; refuses everything else. */
private class PasswordUserInfo(private val password: String) : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null
    override fun getPassword() = password
    override fun promptPassword(message: String?) = true
    override fun promptPassphrase(message: String?) = false
    override fun promptYesNo(message: String?) = false
    override fun showMessage(message: String?) {}
    override fun promptKeyboardInteractive(
        destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?,
    ): Array<String>? = prompt?.map { password }?.toTypedArray()
}
