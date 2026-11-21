package com.tjz.padguard.remote

import android.content.Context
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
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

    private var lastProcessedTsMs: Long = 0L

    fun isRunning(): Boolean = running.get()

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
                lastStatusText = "未启用"
                break
            }

            try {
                lastStatusText = "正在连接 ${cfg.host}:${cfg.tcpPort}..."
                val sock: Socket = if (cfg.useTls) {
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    factory.createSocket().apply {
                        connect(InetSocketAddress(cfg.host, cfg.tcpPort), 10_000)
                        soTimeout = 25_000
                    }
                } else {
                    Socket().apply {
                        connect(InetSocketAddress(cfg.host, cfg.tcpPort), 10_000)
                        soTimeout = 25_000
                    }
                }
                activeSocket = sock
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                val clientId = "st_dev_${cfg.topicHash().take(10)}_${LanRemoteCrypto.randomHex(3)}"
                writeSync(out, MqttPacketCodec.encodeConnect(clientId, 45, cfg.username, cfg.password))

                val connAck = MqttPacketCodec.readPacket(input)
                if (connAck == null || connAck.type != MqttPacketCodec.TYPE_CONNACK ||
                    connAck.body.size < 2 || connAck.body[1].toInt() != 0
                ) {
                    throw IllegalStateException("MQTT Broker 拒绝连接")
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
                            handleEncryptedCommand(cfg, msg.payloadUtf8, out)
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

    private fun handleEncryptedCommand(cfg: MqttRemoteConfig, rawPayload: String, out: OutputStream) {
        val store = PolicyStore.get(appContext)
        val (_, pinHash) = store.getPinSaltAndHash() ?: return
        val e2eeKey = MqttRemoteConfig.deriveE2eeKey(pinHash, cfg.effectiveChannelKey())

        val reqObj = runCatching { JSONObject(rawPayload) }.getOrNull() ?: return
        val reqId = reqObj.optString("reqId", "")
        val env = LanRemoteCrypto.EncryptedEnvelope(
            ivHex = reqObj.optString("iv", ""),
            seq = reqObj.optLong("seq", 0L),
            ctHex = reqObj.optString("ct", ""),
            macHex = reqObj.optString("mac", "")
        )
        // 防重放：要求 seq（毫秒时间戳）严格大于上次处理且在当前时间 ±5 分钟内
        val nowMs = System.currentTimeMillis()
        if (env.seq <= lastProcessedTsMs || kotlin.math.abs(nowMs - env.seq) > 5 * 60 * 1000L) {
            return
        }
        val plaintext = LanRemoteCrypto.decrypt(e2eeKey, env) ?: return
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
            writeSync(out, MqttPacketCodec.encodePublish(cfg.respTopic(), wrapper))
        }
    }

    @Synchronized
    private fun writeSync(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }
}
