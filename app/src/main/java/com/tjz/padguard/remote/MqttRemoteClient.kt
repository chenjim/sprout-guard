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

/**
 * 后台轻量级 MQTT 3.1.1 可插拔公网远程客户端（VULN-09 / VULN-10 / VULN-11 加固版）：
 * - TLS(8883) 强制通过 VerifiedTlsSocketFactory 执行 HTTPS 端点域名校验与显式 SNI；
 * - 采用 Protocol v2 方向子密钥隔离（c2s / s2c）与完整上下文绑定（cmdTopic + reqId + seq）；
 * - 结合 PolicyStore 持久化滑动窗口防跨重启重放与幂等重复执行；
 * - 采用非阻塞令牌桶限流抗 DoS（垃圾报文仅限流丢弃并节流告警，绝不断开合法 MQTT 连接；不再基于未认证 gid 冻结合法授权，防止伪造 gid 导致拒绝服务）。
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

    private val rateGuard = MqttBruteForceGuard()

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
            val needForWeChat = WeChatOfficialPushClient.canChildRequestBonus(appContext) ||
                store.getPendingBonusRequests(System.currentTimeMillis() / 1000L).isNotEmpty()
            if ((!cfg.enabled && !needForWeChat) || cfg.host.isBlank()) {
                isConnected = false
                activeConfigSignature = ""
                lastStatusText = "未启用"
                break
            }
            activeConfigSignature = "${cfg.host}:${cfg.tcpPort}:${cfg.cmdTopic()}:${cfg.e2eeKeyHex}"

            try {
                lastStatusText = "正在连接 ${cfg.host}:${cfg.tcpPort}..."
                val sock: Socket = if (cfg.useTls) {
                    VerifiedTlsSocketFactory.connectTls(
                        host = cfg.host,
                        port = cfg.tcpPort,
                        connectTimeoutMs = 10_000,
                        readTimeoutMs = 25_000
                    )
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
                        continue
                    } ?: break

                    if (pkt.type == MqttPacketCodec.TYPE_PUBLISH) {
                        val msg = MqttPacketCodec.decodePublish(pkt)
                        if (msg != null && msg.topic == cfg.cmdTopic()) {
                            handleEncryptedCommand(msg.payloadUtf8, out)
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

    private fun handleEncryptedCommand(rawPayload: String, out: OutputStream) {
        if (rawPayload.length > 32 * 1024) return
        val nowMs = System.currentTimeMillis()
        // 非阻塞令牌桶限流：超出每秒 5 次直接丢弃，绝不断开合法 MQTT 连接
        if (!rateGuard.tryAcquireVerifyPermit(nowMs)) {
            maybeEmitAnomalyAlert(nowMs)
            return
        }

        val store = PolicyStore.get(appContext)
        val latestCfg = store.getMqttRemoteConfig()
        val reqObj = runCatching { JSONObject(rawPayload) }.getOrNull() ?: return
        val env = LanRemoteCrypto.EnvelopeV2.fromJson(reqObj) ?: run {
            maybeEmitAnomalyAlert(nowMs)
            return
        }

        // 先做无副作用滑动窗口与去重预检（防未认证报文污染去重表）
        if (!store.canAcceptMqttRequest(env.reqId, env.seq, nowMs)) {
            return
        }

        val rid = reqObj.optString("rid", "").trim().lowercase()
        val gid = reqObj.optString("gid", "").trim().lowercase()
        val pendingWxReq: PendingBonusRequest? = if (rid.isNotEmpty()) {
            PendingBonusRequestLedger.findActiveById(
                store.getPendingBonusRequests(nowMs / 1000L),
                rid,
                nowMs / 1000L
            )
        } else {
            null
        }

        var matchedGrant: PairedRemoteGrant? = null
        val rootKey: ByteArray = if (rid.isNotEmpty()) {
            val matchedReq = pendingWxReq ?: run {
                maybeEmitAnomalyAlert(nowMs)
                return
            }
            if (matchedReq.approvalKeyHex.length != 64) return
            LanRemoteCrypto.hexToBytes(matchedReq.approvalKeyHex) ?: return
        } else {
            // 完整远程控制台通道必须显式开启远程开关后才允许接入
            if (!latestCfg.enabled) return
            if (gid.isNotEmpty()) {
                val grant = store.findValidPairedRemoteGrant(gid, nowMs / 1000L) ?: run {
                    maybeEmitAnomalyAlert(nowMs)
                    return
                }
                matchedGrant = grant
                LanRemoteCrypto.hexToBytes(grant.grantKeyHex) ?: return
            } else {
                if (!latestCfg.hasHardenedPassphrase()) return
                LanRemoteCrypto.hexToBytes(latestCfg.e2eeKeyHex) ?: return
            }
        }

        val cmdTopic = latestCfg.cmdTopic()
        val (plaintext, shouldAlert) = decryptVerifiedCommand(
            rateGuard = rateGuard,
            cmdTopic = cmdTopic,
            rootKey = rootKey,
            envelope = env,
            nowMs = nowMs
        )
        if (plaintext == null) {
            if (shouldAlert) {
                emitAnomalyAlert()
            }
            return
        }

        // 验签通过后原子写入持久化去重窗口（跨进程重启同样防重放）
        if (!store.recordAcceptedMqttRequest(env.reqId, env.seq, nowMs)) {
            return
        }

        val resultJson = if (pendingWxReq != null) {
            val parsedCmd = runCatching { JSONObject(plaintext) }.getOrNull()
            val action = parsedCmd?.optString("action", "")?.trim().orEmpty()
            if (parsedCmd == null || !RemoteAccessPolicy.isAllowedWxTicketAction(action)) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", "安全限制：该微信一次性审批链接仅限处理本次解锁申请")
                }.toString()
            } else {
                parsedCmd.put("requestId", pendingWxReq.requestId)
                RemoteRpcEngine.execute(appContext, parsedCmd.toString())
            }
        } else if (matchedGrant != null && matchedGrant.allowedActions.isNotEmpty()) {
            val rpcAction = runCatching { JSONObject(plaintext).optString("action", "").trim() }.getOrDefault("")
            if (rpcAction.isEmpty() || !matchedGrant.isActionAllowed(rpcAction)) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", "该授权无权执行操作($rpcAction)，已拒绝")
                }.toString()
            } else {
                RemoteRpcEngine.execute(appContext, plaintext)
            }
        } else {
            RemoteRpcEngine.execute(appContext, plaintext)
        }
        val respEnv = LanRemoteCrypto.encryptV2(
            rootKey = rootKey,
            direction = LanRemoteCrypto.DIR_S2C,
            contextId = cmdTopic,
            reqId = env.reqId,
            seq = env.seq,
            plaintextUtf8 = resultJson
        )
        runCatching {
            writeSync(out, MqttPacketCodec.encodePublish(latestCfg.respTopic(), respEnv.toJson().toString()))
        }
    }

    private fun maybeEmitAnomalyAlert(nowMs: Long) {
        if (rateGuard.recordAnomalyAndShouldAlert(nowMs)) {
            emitAnomalyAlert()
        }
    }

    private fun emitAnomalyAlert() {
        AuditLogStore.get(appContext).logEvent(
            AuditEventType.PIN_FAIL,
            "公网远程通道检测到高频异常报文",
            "1 分钟内已自动限流丢弃超过 30 条非法报文，MQTT 长连接保持正常可用"
        )
        WeChatOfficialPushClient.sendSecurityAlertAsync(
            appContext,
            alertKey = "mqtt_rate_limit_alert",
            title = "公网远程通道拦截到异常流量",
            detail = "1 分钟内已自动限流丢弃超过 30 条非法密文报文，设备远程通道保持正常在线"
        )
    }

    @Synchronized
    private fun writeSync(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }

    companion object {
        /**
         * 纯 JVM 可单测的密文校验逻辑：
         * 绝不基于未认证报文中的 gid 冻结对应授权，仅在验签失败时统计异常计数。
         */
        internal fun decryptVerifiedCommand(
            rateGuard: MqttBruteForceGuard,
            cmdTopic: String,
            rootKey: ByteArray,
            envelope: LanRemoteCrypto.EnvelopeV2,
            nowMs: Long
        ): Pair<String?, Boolean> {
            val plaintext = LanRemoteCrypto.decryptV2(
                rootKey = rootKey,
                expectedDirection = LanRemoteCrypto.DIR_C2S,
                expectedContextId = cmdTopic,
                envelope = envelope
            )
            if (plaintext == null) {
                val shouldAlert = rateGuard.recordAnomalyAndShouldAlert(nowMs)
                return null to shouldAlert
            }
            return plaintext to false
        }
    }
}
