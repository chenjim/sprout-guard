package com.tjz.padguard.location

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 零 SDK 地图分享链接 / 文本坐标解析器：
 * - 支持高德地图（GCJ-02 自动转 WGS-84）、百度地图（BD-09 自动转 WGS-84）、谷歌地图 / 苹果地图（WGS-84）与纯经纬度文本；
 * - 对短链（如 surl.amap.com、j.map.baidu.com、maps.app.goo.gl）自动跟随最多 5 次 301/302 重定向提取坐标。
 */
object MapShareLinkParser {

    enum class MapSource(val label: String) {
        AMAP("高德地图（已自动 GCJ-02 纠偏）"),
        BAIDU("百度地图（已自动 BD-09 纠偏）"),
        GOOGLE_OR_APPLE("谷歌/苹果地图（WGS-84）"),
        RAW_WGS84("直接坐标（WGS-84）")
    }

    data class ParsedLocation(
        val wgsLat: Double,
        val wgsLng: Double,
        val source: MapSource,
        val extractedName: String? = null
    )

    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")

    /** 在后台线程调用：自动跟随短链重定向并提取归一化后的 WGS-84 坐标 */
    fun parseWithRedirect(rawInput: String): ParsedLocation? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        parseFromTextOrUrl(trimmed)?.let { return it }

        val firstUrl = URL_REGEX.find(trimmed)?.value ?: return null
        val finalUrl = resolveRedirectUrl(firstUrl)
        return parseFromTextOrUrl(finalUrl)
    }

    /** 纯离线解析（适用于已展开的 URL 或纯坐标文本，纯 JVM 可测） */
    fun parseFromTextOrUrl(raw: String): ParsedLocation? {
        val decoded = runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)
        val lower = decoded.lowercase()

        val source = when {
            lower.contains("amap.com") || lower.contains("autonavi") -> MapSource.AMAP
            lower.contains("baidu.com") -> MapSource.BAIDU
            lower.contains("google.com") || lower.contains("goo.gl") || lower.contains("apple.com") -> MapSource.GOOGLE_OR_APPLE
            else -> MapSource.RAW_WGS84
        }

        if (source == MapSource.AMAP) {
            extractLngLat(decoded, Regex("""(?:location|position|marker)=([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
                val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
                return ParsedLocation(wgs.lat, wgs.lng, source, extractNameParam(decoded))
            }
            extractLatLng(decoded, Regex("""[?&]q=([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
                val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
                return ParsedLocation(wgs.lat, wgs.lng, source, extractNameParam(decoded))
            }
            extractLatLng(decoded, Regex("""[?&]p=[^,&]+,([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
                val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
                return ParsedLocation(wgs.lat, wgs.lng, source, extractNameParam(decoded))
            }
        }

        if (source == MapSource.BAIDU) {
            extractLatLng(decoded, Regex("""location=([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
                val wgs = CoordTransform.bd09ToWgs84(lat, lng)
                return ParsedLocation(wgs.lat, wgs.lng, source, extractNameParam(decoded))
            }
            extractSeparateLatLng(decoded)?.let { (lat, lng) ->
                val wgs = CoordTransform.bd09ToWgs84(lat, lng)
                return ParsedLocation(wgs.lat, wgs.lng, source, extractNameParam(decoded))
            }
        }

        extractLatLng(decoded, Regex("""/@([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
            return toNormalized(lat, lng, source, extractNameParam(decoded))
        }
        extractLatLng(decoded, Regex("""!3d([+-]?\d+\.\d+)!4d([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
            return toNormalized(lat, lng, source, extractNameParam(decoded))
        }
        extractLatLng(decoded, Regex("""[?&](?:q|ll|sll)=([+-]?\d+\.\d+),([+-]?\d+\.\d+)"""))?.let { (lat, lng) ->
            return toNormalized(lat, lng, source, extractNameParam(decoded))
        }
        extractSeparateLatLng(decoded)?.let { (lat, lng) ->
            return toNormalized(lat, lng, source, extractNameParam(decoded))
        }

        val pairMatch = Regex("""([+-]?\d{1,3}\.\d{3,})\s*[,，\s]\s*([+-]?\d{1,3}\.\d{3,})""").find(decoded)
        if (pairMatch != null) {
            val a = pairMatch.groupValues[1].toDoubleOrNull()
            val b = pairMatch.groupValues[2].toDoubleOrNull()
            if (a != null && b != null) {
                val (lat, lng) = if (kotlin.math.abs(a) > 90.0 && kotlin.math.abs(b) <= 90.0) b to a else a to b
                if (CoordTransform.isValidLatLng(lat, lng)) {
                    return toNormalized(lat, lng, source, extractNameParam(decoded))
                }
            }
        }
        return null
    }

    private fun toNormalized(lat: Double, lng: Double, source: MapSource, name: String?): ParsedLocation? {
        if (!CoordTransform.isValidLatLng(lat, lng)) return null
        val wgs = when (source) {
            MapSource.AMAP -> CoordTransform.gcj02ToWgs84(lat, lng)
            MapSource.BAIDU -> CoordTransform.bd09ToWgs84(lat, lng)
            MapSource.GOOGLE_OR_APPLE, MapSource.RAW_WGS84 -> CoordTransform.LatLng(lat, lng)
        }
        return ParsedLocation(wgs.lat, wgs.lng, source, name)
    }

    private fun extractLatLng(text: String, regex: Regex): Pair<Double, Double>? {
        val m = regex.find(text) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lng = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (CoordTransform.isValidLatLng(lat, lng)) lat to lng else null
    }

    private fun extractLngLat(text: String, regex: Regex): Pair<Double, Double>? {
        val m = regex.find(text) ?: return null
        val lng = m.groupValues[1].toDoubleOrNull() ?: return null
        val lat = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (CoordTransform.isValidLatLng(lat, lng)) lat to lng else null
    }

    private fun extractSeparateLatLng(text: String): Pair<Double, Double>? {
        val lat = Regex("""[?&]lat=([+-]?\d+\.\d+)""").find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        val lng = Regex("""[?&](?:lng|lon)=([+-]?\d+\.\d+)""").find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        return if (CoordTransform.isValidLatLng(lat, lng)) lat to lng else null
    }

    private fun extractNameParam(text: String): String? {
        val raw = Regex("""[?&](?:name|title|poiname)=([^&]+)""").find(text)?.groupValues?.get(1)
        return raw?.trim()?.takeIf { it.isNotBlank() && it.length <= 40 }
    }

    private fun resolveRedirectUrl(startUrl: String): String {
        var current = startUrl
        repeat(5) {
            val conn = runCatching {
                (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 5000
                    readTimeout = 5000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                }
            }.getOrNull() ?: return current
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() } ?: return current
                    current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                } else {
                    return current
                }
            } catch (_: Throwable) {
                return current
            } finally {
                conn.disconnect()
            }
        }
        return current
    }
}
