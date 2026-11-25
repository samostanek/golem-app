package app.golemwidget

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * Hits the real GOLEM server, trusting the same bundled HARICA root as the app.
 * Run with: GOLEM_LIVE=1 ./gradlew testDebugUnitTest --tests '*LiveServerTest*' -i
 */
class LiveServerTest {
    @Test fun fetchLatestShot() = runBlocking {
        assumeTrue(System.getenv("GOLEM_LIVE") != null)
        val pem = File("src/main/res/raw/harica_tls_rsa_root_2021.pem")
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("harica", pem.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) })
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        HttpsURLConnection.setDefaultSSLSocketFactory(SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }.socketFactory)
        val api = GolemApi()
        val shot = api.latestShot()
        println("LIVE: $shot")
        for (signal in listOf("Ip", "U_loop")) {
            val trace = api.trace(shot.number, signal, shot.tStartMs, shot.tEndMs)
            println("LIVE $signal: ${trace?.size} samples, t ${trace?.first()?.t}..${trace?.last()?.t} ms, " +
                "min ${trace?.minOf { it.v }}, max ${trace?.maxOf { it.v }}")
        }
        // #54785: 50.9 ms plasma (3.008–53.921 ms), record ends at 53.6 ms while Ip is still 3.2 kA.
        val long = api.trace(54785, "Ip", 3.008, 53.921)
        println("LIVE #54785 Ip: ${long?.size} samples, t ${long?.first()?.t}..${long?.last()?.t} ms, " +
            "max step ${long?.zipWithNext()?.maxOf { (a, b) -> b.t - a.t }} ms")
    }
}
