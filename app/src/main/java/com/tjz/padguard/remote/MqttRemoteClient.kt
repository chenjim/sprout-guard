package com.tjz.padguard.remote

import android.content.Context
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 后台轻量级 MQTT 3.1.1 可插拔公网远程客户端：
 * - 支持 TLS(8883) / TCP(1883)，自动保活心跳（45s）与指数退避断线重连；
 * - 收到加密指令后用家长 PIN 哈希 + channelKey 派生密钥验签解密，复用 RemoteRpcEngine 执行并加密回传结果。
 */
class MqttRemoteClient(private val appContext: Context) {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    var isConnected: Boolean = false
        private set
    @Volatile
    var lastStatusText: String = "未连接"
        private set
    @Volatile
    var activeConfigSignature: String = ""
        private set

    private var lastProcessedTsMs: Long = 0L
    private val bruteForceGuard = MqttBruteForceGuard()

    fun isRunning(): Boolean = running.get()

    fun restart() {
        stop()
        start()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread {
            runLoop()
        }.apply {
            name = "SproutGuard-MqttRemote"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        isConnected = false
        lastStatusText = "已停止"
        runCatching { activeSocket?.close() }
        activeSocket = null
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop() {
        var backoffMs = 3000L
        while (running.get()) {
            val store = PolicyStore.get(appContext)
            val cfg = store.getMqttRemoteConfig()
            if (!cfg.enabled || cfg.host.isBlank()) {
                isConnected = false
                activeConfigSignature = ""
                lastStatusText = "未启用"
                break
            }
            activeConfigSignature = cfg.connectionSignature()
            val nowMs = System.currentTimeMillis()
            if (bruteForceGuard.isLockedOut(nowMs)) {
                isConnected = false
                val remainSec = bruteForceGuard.remainingLockoutSec(nowMs)
                lastStatusText = "防爆破静默锁定中（剩余 ${remainSec}s）"
                try {
                    Thread.sleep(minOf(remainSec * 1000L, 15_000L))
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            try {
                lastStatusText = "正在连接 ${cfg.host}:${cfg.tcpPort}..."
                val sock: Socket = openSocket(
                    host = cfg.host,
                    port = cfg.tcpPort,
                    useTls = cfg.useTls,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 25_000
                )
                activeSocket = sock
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                val clientId = "st_dev_${cfg.topicHash().take(10)}_${LanRemoteCrypto.randomHex(3)}"
                writeSync(out, MqttPacketCodec.encodeConnect(clientId, 45, cfg.username, cfg.password))

                val connAck = MqttPacketCodec.readPacket(input)
                if (connAck == null || connAck.type != MqttPacketCodec.TYPE_CONNACK || connAck.body.size < 2) {
                    throw IllegalStateException("MQTT 未返回有效 CONNACK")
                }
                val returnCode = connAck.body[1].toInt() and 0xFF
                if (returnCode != 0) {
                    val reason = when (returnCode) {
                        4 -> "用户名或密码错误"
                        5 -> "未授权，请检查客户端认证"
                        3 -> "服务端暂不可用"
                        else -> "拒绝连接(code=$returnCode)"
                    }
                    throw IllegalStateException("MQTT $reason")
                }

                writeSync(out, MqttPacketCodec.encodeSubscribe(1, cfg.cmdTopic()))
                isConnected = true
                lastStatusText = "已连接（${cfg.presetName}）"
                backoffMs = 3000L

                var lastPingMs = System.currentTimeMillis()
                while (running.get() && !sock.isClosed) {
                    val now = System.currentTimeMillis()
                    if (now - lastPingMs >= 30_000L) {
                        writeSync(out, MqttPacketCodec.encodePingReq())
                        lastPingMs = now
                    }
                    val pkt = try {
                        MqttPacketCodec.readPacket(input)
                    } catch (_: java.net.SocketTimeoutException) {
                        // 超时用于定期发 PINGREQ，不是断线
                        continue
                    } ?: break

                    if (pkt.type == MqttPacketCodec.TYPE_PUBLISH) {
                        val msg = MqttPacketCodec.decodePublish(pkt)
                        if (msg != null && msg.topic == cfg.cmdTopic()) {
                            val tripped = handleEncryptedCommand(cfg, msg.payloadUtf8, out)
                            if (tripped) {
                                // 触发 5 次非法密文熔断：立刻断开 MQTT 连接进入 10 分钟静默锁定
                                break
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                isConnected = false
                lastStatusText = "重连中（${e.message?.take(28) ?: "网络波动"}）"
            } finally {
                isConnected = false
                runCatching { activeSocket?.close() }
                activeSocket = null
            }

            if (!running.get()) break
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }
    }

    /** 处理加密指令；返回 true 表示触发了 5 次非法密文熔断需要立即断连 */
    private fun handleEncryptedCommand(cfg: MqttRemoteConfig, rawPayload: String, out: OutputStream): Boolean {
        val nowMs = System.currentTimeMillis()
        if (bruteForceGuard.isLockedOut(nowMs)) return true

        val latestCfg = PolicyStore.get(appContext).getMqttRemoteConfig()
        if (!latestCfg.hasHardenedPassphrase()) return false
        val e2eeKey: ByteArray = LanRemoteCrypto.hexToBytes(latestCfg.e2eeKeyHex) ?: return false

        val reqObj = runCatching { JSONObject(rawPayload) }.getOrNull() ?: return false
        val reqId = reqObj.optString("reqId", "")
        val env = LanRemoteCrypto.EncryptedEnvelope(
            ivHex = reqObj.optString("iv", ""),
            seq = reqObj.optLong("seq", 0L),
            ctHex = reqObj.optString("ct", ""),
            macHex = reqObj.optString("mac", "")
        )
        // 严格防重放：要求 seq（毫秒时间戳）严格递增且在当前时间 ±180 秒内（容忍电脑与平板轻微时钟偏差）
        if (env.seq <= lastProcessedTsMs || kotlin.math.abs(nowMs - env.seq) > 180_000L) {
            return false
        }
        val plaintext = LanRemoteCrypto.decrypt(e2eeKey, env)
        if (plaintext == null) {
            val tripped = bruteForceGuard.recordFailure(nowMs)
            if (tripped) {
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.PIN_FAIL,
                    "公网远程通道触发防爆破熔断",
                    "连续收到 5 次非法密文，已自动断开 MQTT 并静默锁定 10 分钟"
                )
                return true
            }
            return false
        }
        bruteForceGuard.recordSuccess()
        lastProcessedTsMs = env.seq

        val resultJson = RemoteRpcEngine.execute(appContext, plaintext)
        val respEnv = LanRemoteCrypto.encrypt(e2eeKey, resultJson, env.seq)
        val wrapper = JSONObject().apply {
            put("reqId", reqId)
            put("iv", respEnv.ivHex)
            put("seq", respEnv.seq)
            put("ct", respEnv.ctHex)
            put("mac", respEnv.macHex)
        }.toString()
        runCatching {
            writeSync(out, MqttPacketCodec.encodePublish(latestCfg.respTopic(), wrapper))
        }
        return false
    }

    @Synchronized
    private fun writeSync(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }

    companion object {
        private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        internal fun isIpLiteral(host: String): Boolean {
            val trimmed = host.trim()
            if (trimmed.isEmpty()) return true
            if (trimmed.contains(':')) return true
            return IPV4_REGEX.matches(trimmed)
        }

        /**
         * 建立 TCP 或带显式 TLS SNI（Server Name Indication）的 SSLSocket：
         * 多租户云 Broker（如 EMQX Cloud Serverless）强制校验 TLS SNI 才能将流量路由到专属实例。
         */
        internal fun openSocket(
            host: String,
            port: Int,
            useTls: Boolean,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 25_000
        ): Socket {
            val cleanHost = host.trim()
            val raw = Socket()
            try {
                raw.connect(InetSocketAddress(cleanHost, port), connectTimeoutMs)
                raw.soTimeout = readTimeoutMs
                if (!useTls) return raw
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val sslSocket = factory.createSocket(raw, cleanHost, port, true) as SSLSocket
                sslSocket.soTimeout = readTimeoutMs
                if (!isIpLiteral(cleanHost)) {
                    runCatching {
                        val params = sslSocket.sslParameters
                        params.serverNames = listOf(SNIHostName(cleanHost))
                        params.endpointIdentificationAlgorithm = "HTTPS"
                        sslSocket.sslParameters = params
                    }
                }
                sslSocket.startHandshake()
                return sslSocket
            } catch (e: Throwable) {
                runCatching { raw.close() }
                throw e
            }
        }
    }
}
