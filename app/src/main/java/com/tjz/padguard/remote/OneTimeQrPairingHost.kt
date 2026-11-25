package com.tjz.padguard.remote

import android.content.Context
import android.os.Build
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一次性扫码免口令配对宿主（平板出码 → 手机扫码即控，5 分钟过期 / 扫一次自动作废）：
 * - 二维码仅携带临时一次性握手会话（pid + 临时 pk），绝不包含主 e2eeKeyHex 或长期 grantKey；
 * - 手机扫码后通过加密通道发起 claim，平板立即签发一条独立可撤销的 PairedRemoteGrant 并销毁本次会话；
 * - 平板随时可在「已授权遥控设备」列表查看总台数并单独吊销任意一台。
 */
class OneTimeQrPairingHost(
    private val appContext: Context,
    private val cfg: MqttRemoteConfig,
    private val pinSalt: String,
    private val pinMode: String,
    private val appVersion: String,
    private val versionCode: Int,
    private val lanUrl: String,
    private val onStatus: (String) -> Unit,
    private val onPaired: (PairedRemoteGrant) -> Unit
) {
    val pid: String = LanRemoteCrypto.randomHex(8)
    val pkHex: String = LanRemoteCrypto.randomHex(32)
    private val claimTopic: String = "st/pair/q1/$pid/claim"
    private val grantTopic: String = "st/pair/q1/$pid/grant"

    private val running = AtomicBoolean(false)
    private val consumed = AtomicBoolean(false)
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    private var worker: Thread? = null

    fun buildPairQrUrl(): String {
        val deviceLabel = "${Build.BRAND} ${Build.MODEL}".trim().ifBlank { "青芽守护设备" }
        val payload = JSONObject().apply {
            put("pid", pid)
            put("pk", pkHex)
            put("wss", cfg.wssUrl)
            put("user", cfg.username)
            put("pass", cfg.password)
            put("dev", deviceLabel)
        }.toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        return "${cfg.effectiveConsoleBaseUrl()}#pair=$encoded"
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread { runSessionLoop() }.apply {
            name = "SproutGuard-OneTimePair-$pid"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { activeSocket?.close() }
        activeSocket = null
        worker?.interrupt()
        worker = null
    }

    private fun runSessionLoop() {
        val deadlineMs = System.currentTimeMillis() + SESSION_TTL_MS
        val pkBytes = LanRemoteCrypto.hexToBytes(pkHex) ?: return
        try {
            onStatus("正在准备一次性加密配对通道...")
            val sock = if (cfg.useTls) {
                VerifiedTlsSocketFactory.connectTls(
                    host = cfg.host,
                    port = cfg.tcpPort,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 15_000
                )
            } else {
                Socket().apply {
                    connect(InetSocketAddress(cfg.host, cfg.tcpPort), 10_000)
                    soTimeout = 15_000
                }
            }
            activeSocket = sock
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val clientId = "st_pair_${pid}_${LanRemoteCrypto.randomHex(2)}"
            out.write(MqttPacketCodec.encodeConnect(clientId, 45, cfg.username, cfg.password))
            out.flush()

            val connAck = MqttPacketCodec.readPacket(input)
            if (connAck == null || connAck.type != MqttPacketCodec.TYPE_CONNACK ||
                connAck.body.size < 2 || connAck.body[1].toInt() != 0
            ) {
                onStatus("配对通道连接失败，请检查网络后重试")
                return
            }

            out.write(MqttPacketCodec.encodeSubscribe(1, claimTopic))
            out.flush()
            onStatus("通道已就绪：手机扫一扫即刻连接（5 分钟内一次性有效）")

            var lastPingMs = System.currentTimeMillis()
            while (running.get() && !consumed.get() && System.currentTimeMillis() < deadlineMs && !sock.isClosed) {
                val now = System.currentTimeMillis()
                if (now - lastPingMs >= 25_000L) {
                    out.write(MqttPacketCodec.encodePingReq())
                    out.flush()
                    lastPingMs = now
                }
                val pkt = try {
                    MqttPacketCodec.readPacket(input)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } ?: break

                if (pkt.type != MqttPacketCodec.TYPE_PUBLISH) continue
                val msg = MqttPacketCodec.decodePublish(pkt) ?: continue
                if (msg.topic != claimTopic) continue

                val reqObj = runCatching { JSONObject(msg.payloadUtf8) }.getOrNull() ?: continue
                val env = LanRemoteCrypto.EnvelopeV2.fromJson(reqObj) ?: continue
                val plain = LanRemoteCrypto.decryptV2(
                    rootKey = pkBytes,
                    expectedDirection = LanRemoteCrypto.DIR_C2S,
                    expectedContextId = claimTopic,
                    envelope = env,
                    expectedReqId = pid
                ) ?: continue

                val claimJson = runCatching { JSONObject(plain) }.getOrNull() ?: continue
                if (claimJson.optString("action") != "claim_pair") continue
                if (!consumed.compareAndSet(false, true)) break

                val clientLabel = claimJson.optString("label", "家长手机").trim().ifBlank { "家长手机" }
                val store = PolicyStore.get(appContext)
                val grant = store.issuePairedRemoteGrant(
                    deviceLabel = clientLabel,
                    ttlSec = PairedRemoteGrant.DEFAULT_TTL_SEC
                )
                val cfgJson = MqttRemoteWebExporter.buildOnlineConfigJson(
                    cfg = store.getMqttRemoteConfig(),
                    pinSalt = pinSalt,
                    pinMode = pinMode,
                    appVersion = appVersion,
                    versionCode = versionCode,
                    lanUrl = lanUrl,
                    grant = grant
                )
                val respEnv = LanRemoteCrypto.encryptV2(
                    rootKey = pkBytes,
                    direction = LanRemoteCrypto.DIR_S2C,
                    contextId = grantTopic,
                    reqId = pid,
                    seq = System.currentTimeMillis(),
                    plaintextUtf8 = cfgJson
                )
                out.write(MqttPacketCodec.encodePublish(grantTopic, respEnv.toJson().toString()))
                out.flush()

                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "一次性扫码授权「${grant.deviceLabel}」",
                    "grantId=${grant.grantId} · 有效期 30 天（支持单点吊销）"
                )
                onPaired(grant)
                Thread.sleep(300L)
                break
            }

            if (!consumed.get() && running.get()) {
                onStatus("一次性配对码已超时作废，请关闭后重新打开")
            }
        } catch (e: Throwable) {
            if (running.get() && !consumed.get()) {
                onStatus("配对通道波动：${e.message ?: "请检查网络后重试"}")
            }
        } finally {
            running.set(false)
            runCatching { activeSocket?.close() }
            activeSocket = null
        }
    }

    companion object {
        const val SESSION_TTL_MS = 5 * 60 * 1000L
    }
}
