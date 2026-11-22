package com.tjz.padguard.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.tjz.padguard.updater.SilentApkUpdater
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredLanPeer(
    val serviceName: String,
    val deviceModel: String,
    val appVersion: String,
    val host: String,
    val port: Int,
    val lastSeenMs: Long
) {
    fun baseUrl(): String = "http://$host:$port"
}

/**
 * 局域网原生 mDNS (Android NsdManager) 广播与互发现管理器：
 * - 服务类型：_sproutguard._tcp.
 * - 开启局域网远程控制时，自动广播本机型号、版本号与端口（不含任何密钥或密码）；
 * - 同时自动发现同一 Wi-Fi 下的其他青芽守护设备，供家长管理台与局域网网页控制台一键直达。
 */
object LanNsdDiscoveryManager {

    const val SERVICE_TYPE = "_sproutguard._tcp."
    const val MAX_PEERS = 16
    const val MAX_FIELD_LEN = 32

    private val active = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, DiscoveredLanPeer>()
    private var nsdManager: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    private var ownServiceName: String = ""

    fun sanitizePeerText(raw: String, maxLen: Int = MAX_FIELD_LEN): String {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            if (ch.code < 0x20 || ch.code == 0x7F) continue
            if (ch == '<' || ch == '>' || ch == '"' || ch == '\'' || ch == '&') continue
            sb.append(ch)
            if (sb.length >= maxLen) break
        }
        return sb.toString().trim()
    }

    fun start(context: Context, port: Int) {
        if (!active.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val mgr = runCatching { appCtx.getSystemService(NsdManager::class.java) }.getOrNull()
        if (mgr == null) {
            active.set(false)
            return
        }
        nsdManager = mgr

        val model = "${Build.BRAND} ${Build.MODEL}".trim().ifBlank { "SproutGuard" }
        val (_, verName) = runCatching { SilentApkUpdater(appCtx).localVersionInfo() }.getOrDefault(0 to "")
        val suffix = (Build.MODEL.hashCode() and 0xFFFF).toString(16)
        val svcName = "SproutGuard-$suffix"

        val regInfo = NsdServiceInfo().apply {
            serviceName = svcName
            serviceType = SERVICE_TYPE
            this.port = port
            runCatching {
                setAttribute("model", model.take(36))
                if (verName.isNotBlank()) setAttribute("ver", "v$verName")
            }
        }

        val rl = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                ownServiceName = info.serviceName
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        regListener = rl
        runCatching { mgr.registerService(regInfo, NsdManager.PROTOCOL_DNS_SD, rl) }

        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { mgr.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("sproutguard", ignoreCase = true)) return
                if (serviceInfo.serviceName == ownServiceName) return
                resolvePeer(mgr, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                peers.remove(serviceInfo.serviceName)
            }
        }
        discListener = dl
        runCatching { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl) }
    }

    @Suppress("DEPRECATION")
    private fun resolvePeer(mgr: NsdManager, info: NsdServiceInfo) {
        runCatching {
            mgr.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    if (resolved.serviceName == ownServiceName) return
                    val host = resolved.host?.hostAddress ?: return
                    val port = resolved.port
                    if (port !in 1024..65535) return
                    val attrs = resolved.attributes
                    val rawModel = attrs["model"]?.toString(StandardCharsets.UTF_8)?.trim()
                        ?.takeIf { it.isNotBlank() } ?: resolved.serviceName
                    val rawVer = attrs["ver"]?.toString(StandardCharsets.UTF_8)?.trim().orEmpty()
                    val safeName = sanitizePeerText(resolved.serviceName, 48).ifBlank { return }
                    val safeModel = sanitizePeerText(rawModel, MAX_FIELD_LEN).ifBlank { "SproutGuard" }
                    val safeVer = sanitizePeerText(rawVer, MAX_FIELD_LEN)
                    val now = System.currentTimeMillis()
                    peers.entries.removeIf { now - it.value.lastSeenMs > 30 * 60 * 1000L }
                    if (!peers.containsKey(safeName) && peers.size >= MAX_PEERS) {
                        val oldestKey = peers.entries.minByOrNull { it.value.lastSeenMs }?.key
                        if (oldestKey != null) peers.remove(oldestKey)
                    }
                    peers[safeName] = DiscoveredLanPeer(
                        serviceName = safeName,
                        deviceModel = safeModel,
                        appVersion = safeVer,
                        host = host,
                        port = port,
                        lastSeenMs = now
                    )
                }
            })
        }
    }

    fun listPeers(): List<DiscoveredLanPeer> {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.lastSeenMs > 30 * 60 * 1000L }
        return peers.values.sortedBy { it.deviceModel }
    }

    fun stop() {
        if (!active.compareAndSet(true, false)) return
        val mgr = nsdManager
        regListener?.let { l -> runCatching { mgr?.unregisterService(l) } }
        discListener?.let { l -> runCatching { mgr?.stopServiceDiscovery(l) } }
        regListener = null
        discListener = null
        nsdManager = null
        peers.clear()
    }
}
