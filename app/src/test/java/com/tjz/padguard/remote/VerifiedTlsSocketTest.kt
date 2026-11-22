package com.tjz.padguard.remote

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class VerifiedTlsSocketTest {

    companion object {
        private const val VALID_HOST = "broker.valid.test"
        private const val WRONG_HOST = "wrong.host.test"
        private const val KS_PASS = "testpass123"

        private var tempDir: File? = null
        private lateinit var serverSslContext: SSLContext
        private lateinit var clientSslContext: SSLContext

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            val dir = Files.createTempDirectory("sprout-tls-test").toFile()
            tempDir = dir
            val ksFile = File(dir, "test-broker.p12")

            val javaHome = System.getProperty("java.home")
            val keytoolBin = File(javaHome, "bin/keytool").let {
                if (it.isFile) it.absolutePath else "keytool"
            }
            val proc = ProcessBuilder(
                keytoolBin,
                "-genkeypair",
                "-alias", "broker",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-sigalg", "SHA256withRSA",
                "-dname", "CN=$VALID_HOST, O=SproutGuardTest",
                "-ext", "SAN=dns:$VALID_HOST",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", ksFile.absolutePath,
                "-storepass", KS_PASS,
                "-keypass", KS_PASS
            ).redirectErrorStream(true).start()

            val out = String(proc.inputStream.readBytes(), StandardCharsets.UTF_8)
            val code = proc.waitFor()
            if (code != 0 || !ksFile.isFile) {
                throw IllegalStateException("keytool failed ($code): $out")
            }

            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(ksFile).use { ks.load(it, KS_PASS.toCharArray()) }

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, KS_PASS.toCharArray())
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(ks)
            }

            serverSslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
            clientSslContext = SSLContext.getInstance("TLS").apply {
                init(null, tmf.trustManagers, SecureRandom())
            }
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            tempDir?.deleteRecursively()
        }
    }

    @Test
    fun rejectsCertificateHostnameMismatchBeforeSendingAnyPayloadAndAcceptsMatchingSan() {
        val bytesReceivedOnMismatch = AtomicInteger(0)

        // 1. 负向测试：证书合法且受客户端根信任，但 SAN 为 broker.valid.test，客户端请求 wrong.host.test -> 必须抛 SSLHandshakeException
        val mismatchServer = (serverSslContext.serverSocketFactory.createServerSocket(
            0,
            10,
            InetAddress.getLoopbackAddress()
        ) as SSLServerSocket)

        val mismatchThread = Thread {
            runCatching {
                mismatchServer.use { srv ->
                    (srv.accept() as SSLSocket).use { client ->
                        client.soTimeout = 3_000
                        client.startHandshake()
                        val b = client.inputStream.read()
                        if (b >= 0) bytesReceivedOnMismatch.incrementAndGet()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            VerifiedTlsSocketFactory.connectTls(
                host = WRONG_HOST,
                port = mismatchServer.localPort,
                connectTimeoutMs = 3_000,
                readTimeoutMs = 3_000,
                sslSocketFactory = clientSslContext.socketFactory,
                connectAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), mismatchServer.localPort)
            ).use { sock ->
                sock.outputStream.write(byteArrayOf(0x10, 0x00))
                fail("Expected SSLHandshakeException when connecting to $WRONG_HOST against cert SAN=$VALID_HOST")
            }
        } catch (_: SSLHandshakeException) {
            // Expected: blocked during TLS handshake before any MQTT bytes could be transmitted
        }
        mismatchThread.join(3_000)
        assertEquals(0, bytesReceivedOnMismatch.get())

        // 2. 正向对照测试：传入匹配的 expectedHost = broker.valid.test -> 握手成功并正常收发字节
        val validServer = (serverSslContext.serverSocketFactory.createServerSocket(
            0,
            10,
            InetAddress.getLoopbackAddress()
        ) as SSLServerSocket)

        var serverReadText = ""
        val validThread = Thread {
            validServer.use { srv ->
                (srv.accept() as SSLSocket).use { client ->
                    client.soTimeout = 5_000
                    client.startHandshake()
                    val buf = ByteArray(4)
                    val n = client.inputStream.read(buf)
                    if (n == 4) {
                        serverReadText = String(buf, StandardCharsets.UTF_8)
                    }
                    client.outputStream.write("PONG".toByteArray(StandardCharsets.UTF_8))
                    client.outputStream.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        VerifiedTlsSocketFactory.connectTls(
            host = VALID_HOST,
            port = validServer.localPort,
            connectTimeoutMs = 3_000,
            readTimeoutMs = 3_000,
            sslSocketFactory = clientSslContext.socketFactory,
            connectAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), validServer.localPort)
        ).use { sock ->
            assertTrue(sock.session.isValid)
            sock.outputStream.write("MQTT".toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()
            val reply = ByteArray(4)
            val n = sock.inputStream.read(reply)
            assertEquals(4, n)
            assertEquals("PONG", String(reply, StandardCharsets.UTF_8))
        }
        validThread.join(3_000)
        assertEquals("MQTT", serverReadText)
    }
}
