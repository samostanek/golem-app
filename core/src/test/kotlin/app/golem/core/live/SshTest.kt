package app.golem.core.live

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The client against an in-process SSH server: auth, host-key trust, exec, streaming, jump host. */
class SshTest {
    private val servers = mutableListOf<SshServer>()
    private val received = CopyOnWriteArrayList<String>()

    private fun server(): SshServer = SshServer.setUpDefaultServer().apply {
        port = 0
        keyPairProvider = SimpleGeneratorHostKeyProvider()
        setPasswordAuthenticator { user, password, _ -> user == "golem" && password == "secret" }
        forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        setCommandFactory { _, command -> FakeCommand(command) }
        start()
        servers += this
    }

    private inner class FakeCommand(private val command: String) : Command {
        private lateinit var out: OutputStream
        private lateinit var exit: ExitCallback
        override fun setInputStream(`in`: InputStream?) {}
        override fun setOutputStream(out: OutputStream) { this.out = out }
        override fun setErrorStream(err: OutputStream?) {}
        override fun setExitCallback(callback: ExitCallback) { exit = callback }
        override fun destroy(channel: ChannelSession?) {}
        override fun start(channel: ChannelSession?, env: Environment?) {
            received += command
            thread {
                if (command.startsWith("tail -n 300 -F")) {
                    for (i in 1..3) {
                        out.write("""{"sequence": $i, "kind": "e$i"}""".toByteArray() + '\n'.code.toByte())
                        out.flush()
                        Thread.sleep(20)
                    }
                    Thread.sleep(2_000) // like tail -F: keeps running until the client closes
                    exit.onExit(0)
                } else {
                    out.write("@@shift\n{\"number\": 7, \"status\": \"open\"}\n@@end\n".toByteArray())
                    out.flush()
                    exit.onExit(0)
                }
            }
        }
    }

    private fun fingerprintOf(s: SshServer): String {
        val key = s.keyPairProvider.loadKeys(null).first().public
        val blob = org.apache.sshd.common.util.buffer.ByteArrayBuffer().apply { putRawPublicKey(key) }.compactData
        return SshConnection.fingerprint(blob)
    }

    @After fun stop() = servers.forEach { it.stop(true) }

    @Test fun execAndStreamWithTrustedKey() = runBlocking {
        val s = server()
        val target = SshEndpoint("127.0.0.1", s.port, "golem", "secret")
        val fp = fingerprintOf(s)
        SshConnection(SshConfig(target)) { host -> fp.takeIf { host == target.hostPort } }.use { c ->
            withTimeout(20_000) { c.connect() }
            val status = LiveParsers.status(c.exec(ReadOnlyCommands.STATUS))
            assertEquals(7, status.shift!!.number)
            val lines = withTimeout(10_000) { c.stream(ReadOnlyCommands.EVENTS).take(3).toList() }
            assertEquals(listOf("e1", "e2", "e3"), lines.map { LiveParsers.event(it)!!.kind })
        }
        assertEquals(listOf(ReadOnlyCommands.STATUS.command, ReadOnlyCommands.EVENTS.command), received.toList())
    }

    @Test fun unknownHostKeyIsReportedWithItsFingerprint() = runBlocking {
        val s = server()
        val target = SshEndpoint("127.0.0.1", s.port, "golem", "secret")
        try {
            SshConnection(SshConfig(target)) { null }.use { withTimeout(20_000) { it.connect() } }
            fail("connected without a trusted key")
        } catch (e: UntrustedHostKeyException) {
            assertEquals(target.hostPort, e.hostPort)
            assertEquals(fingerprintOf(s), e.fingerprint)
            assertEquals(null, e.previous)
        }
        assertTrue(received.isEmpty())
    }

    @Test fun changedHostKeyIsRejected() = runBlocking {
        val s = server()
        val target = SshEndpoint("127.0.0.1", s.port, "golem", "secret")
        try {
            SshConnection(SshConfig(target)) { "SHA256:somethingElse" }.use { withTimeout(20_000) { it.connect() } }
            fail("connected with a changed key")
        } catch (e: UntrustedHostKeyException) {
            assertEquals("SHA256:somethingElse", e.previous)
        }
    }

    @Test fun wrongPassword() = runBlocking {
        val s = server()
        val target = SshEndpoint("127.0.0.1", s.port, "golem", "wrong")
        val fp = fingerprintOf(s)
        try {
            SshConnection(SshConfig(target)) { fp }.use { withTimeout(20_000) { it.connect() } }
            fail("logged in with a wrong password")
        } catch (e: SshAuthException) {
            // expected
        }
    }

    @Test fun throughJumpHost() = runBlocking {
        val jumpServer = server()
        val targetServer = server()
        val jump = SshEndpoint("127.0.0.1", jumpServer.port, "golem", "secret")
        // The target is addressed as the jump host sees it; its key is checked under that name.
        val target = SshEndpoint("localhost", targetServer.port, "golem", "secret")
        val trusted = mapOf(jump.hostPort to fingerprintOf(jumpServer), target.hostPort to fingerprintOf(targetServer))
        SshConnection(SshConfig(target, jump)) { trusted[it] }.use { c ->
            withTimeout(20_000) { c.connect() }
            assertEquals(7, LiveParsers.status(c.exec(ReadOnlyCommands.STATUS)).shift!!.number)
        }
    }

    @Suppress("unused")
    private val keep = KeyPairProvider::class
}
