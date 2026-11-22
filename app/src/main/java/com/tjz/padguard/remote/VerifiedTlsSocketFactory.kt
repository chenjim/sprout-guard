package com.tjz.padguard.remote

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.security.auth.x500.X500Principal

/**
 * 统一强校验 TLS 套接字工厂（修复裸 SSLSocket 缺少 HTTPS 主机名校验与 SNI 导致的中间人劫持风险）：
 * - 先建立带连接超时与读取超时的底层 TCP Socket；
 * - 包装为 SSLSocket 并强制开启 endpointIdentificationAlgorithm = "HTTPS" 与显式 SNIHostName；
 * - 立即执行 startHandshake() 并通过纯 X.509 RFC 6125 主机名校验器二次兜底校验，
 *   确保在 Android Conscrypt 与标准 OpenJDK 17 单测环境下行为完全一致，任何主机名不匹配均在发送业务字节前抛 SSLHandshakeException。
 */
object VerifiedTlsSocketFactory {

    private val defaultVerifier = HostnameVerifier { hostname, session ->
        verifyPeerCertificateHostname(hostname, session)
    }

    fun connectTls(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 25_000,
        sslSocketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
        connectAddress: InetSocketAddress = InetSocketAddress(host.trim(), port),
        hostnameVerifier: HostnameVerifier = defaultVerifier
    ): SSLSocket {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            throw SSLHandshakeException("TLS 目标主机名不能为空")
        }
        val rawSocket = Socket()
        try {
            rawSocket.connect(connectAddress, connectTimeoutMs)
            rawSocket.soTimeout = readTimeoutMs
            val sslSocket = (sslSocketFactory.createSocket(rawSocket, cleanHost, port, true) as SSLSocket).apply {
                sslParameters = sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (isDnsHostName(cleanHost)) {
                        runCatching { serverNames = listOf(SNIHostName(cleanHost)) }
                    }
                }
                startHandshake()
            }
            if (!hostnameVerifier.verify(cleanHost, sslSocket.session)) {
                runCatching { sslSocket.close() }
                throw SSLHandshakeException("TLS 证书主机名校验失败: $cleanHost")
            }
            return sslSocket
        } catch (t: Throwable) {
            runCatching { rawSocket.close() }
            if (t is SSLHandshakeException) throw t
            if (t is SSLException) {
                throw SSLHandshakeException(t.message ?: "TLS 握手校验失败: $cleanHost").apply {
                    initCause(t)
                }
            }
            throw t
        }
    }

    internal fun verifyPeerCertificateHostname(host: String, session: SSLSession): Boolean {
        val target = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (target.isEmpty()) return false
        val cert = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
            ?: return false

        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull().orEmpty()
        if (!isDnsHostName(target)) {
            val targetAddr = runCatching { InetAddress.getByName(target).address }.getOrNull() ?: return false
            for (entry in sans) {
                val type = entry?.getOrNull(0) as? Int ?: continue
                if (type == 7) {
                    val ipStr = (entry.getOrNull(1) as? String)?.trim() ?: continue
                    val sanAddr = runCatching { InetAddress.getByName(ipStr).address }.getOrNull() ?: continue
                    if (targetAddr.contentEquals(sanAddr)) return true
                }
            }
            return false
        }

        val dnsSans = ArrayList<String>()
        for (entry in sans) {
            val type = entry?.getOrNull(0) as? Int ?: continue
            if (type == 2) {
                val dns = (entry.getOrNull(1) as? String)?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.')
                if (!dns.isNullOrEmpty()) dnsSans.add(dns)
            }
        }
        if (dnsSans.isNotEmpty()) {
            return dnsSans.any { pattern -> matchesDnsPattern(target, pattern) }
        }

        val cn = extractCommonName(cert.subjectX500Principal)?.lowercase(Locale.ROOT)?.trimEnd('.')
            ?: return false
        return matchesDnsPattern(target, cn)
    }

    internal fun matchesDnsPattern(hostname: String, pattern: String): Boolean {
        if (hostname.isEmpty() || pattern.isEmpty()) return false
        if (!pattern.contains('*')) {
            return hostname == pattern
        }
        if (!pattern.startsWith("*.") || pattern.indexOf('*', 1) != -1) {
            return false
        }
        val suffix = pattern.substring(1) // ".example.com"
        if (suffix.count { it == '.' } < 2) return false
        if (!hostname.endsWith(suffix) || hostname.length <= suffix.length) return false
        val wildcardPart = hostname.substring(0, hostname.length - suffix.length)
        return wildcardPart.isNotEmpty() && !wildcardPart.contains('.')
    }

    private fun extractCommonName(principal: X500Principal): String? {
        val rfc2253 = principal.getName(X500Principal.RFC2253)
        for (part in rfc2253.split(',')) {
            val trimmed = part.trim()
            if (trimmed.startsWith("CN=", ignoreCase = true)) {
                return trimmed.substring(3).trim()
            }
        }
        return null
    }

    internal fun isDnsHostName(host: String): Boolean {
        if (host.contains(':')) return false // IPv6 literal
        val ipv4Regex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        if (ipv4Regex.matches(host)) return false
        return host.any { it.isLetter() }
    }
}
