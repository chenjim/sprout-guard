package com.tjz.padguard.remote

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * 极轻纯 Kotlin MQTT 3.1.1 协议编解码器（零第三方重型 SDK，APK 零增重，纯 JVM 可单测）：
 * 仅覆盖 CONNECT / CONNACK / SUBSCRIBE / SUBACK / PUBLISH / PINGREQ / PINGRESP / DISCONNECT。
 */
object MqttPacketCodec {

    const val TYPE_CONNECT = 1
    const val TYPE_CONNACK = 2
    const val TYPE_PUBLISH = 3
    const val TYPE_SUBSCRIBE = 8
    const val TYPE_SUBACK = 9
    const val TYPE_PINGREQ = 12
    const val TYPE_PINGRESP = 13
    const val TYPE_DISCONNECT = 14

    data class InboundPacket(
        val type: Int,
        val flags: Int,
        val body: ByteArray
    )

    data class PublishMessage(
        val topic: String,
        val payloadUtf8: String
    )

    fun encodeConnect(
        clientId: String,
        keepAliveSec: Int = 45,
        username: String = "",
        password: String = ""
    ): ByteArray {
        val varHeader = ByteArrayOutputStream()
        writeUtf8(varHeader, "MQTT")
        varHeader.write(4) // MQTT 3.1.1 protocol level
        var flags = 0x02 // Clean Session
        if (username.isNotEmpty()) flags = flags or 0x80
        if (password.isNotEmpty()) flags = flags or 0x40
        varHeader.write(flags)
        varHeader.write((keepAliveSec ushr 8) and 0xFF)
        varHeader.write(keepAliveSec and 0xFF)

        val payload = ByteArrayOutputStream()
        writeUtf8(payload, clientId)
        if (username.isNotEmpty()) writeUtf8(payload, username)
        if (password.isNotEmpty()) writeUtf8(payload, password)

        val body = ByteArrayOutputStream()
        body.write(varHeader.toByteArray())
        body.write(payload.toByteArray())
        return wrapPacket(TYPE_CONNECT shl 4, body.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topic: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        writeUtf8(body, topic)
        body.write(0) // QoS 0
        return wrapPacket((TYPE_SUBSCRIBE shl 4) or 0x02, body.toByteArray())
    }

    fun encodePublish(topic: String, payloadUtf8: String): ByteArray {
        val body = ByteArrayOutputStream()
        writeUtf8(body, topic)
        body.write(payloadUtf8.toByteArray(StandardCharsets.UTF_8))
        return wrapPacket(TYPE_PUBLISH shl 4, body.toByteArray())
    }

    fun encodePingReq(): ByteArray = byteArrayOf((TYPE_PINGREQ shl 4).toByte(), 0)

    fun encodeDisconnect(): ByteArray = byteArrayOf((TYPE_DISCONNECT shl 4).toByte(), 0)

    fun decodePublish(packet: InboundPacket): PublishMessage? {
        if (packet.type != TYPE_PUBLISH) return null
        val body = packet.body
        if (body.size < 2) return null
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        var pos = 2 + topicLen
        if (pos > body.size) return null
        val topic = String(body, 2, topicLen, StandardCharsets.UTF_8)
        val qos = (packet.flags ushr 1) and 0x03
        if (qos > 0) {
            if (pos + 2 > body.size) return null
            pos += 2 // skip Packet Identifier for QoS 1/2
        }
        val payload = String(body, pos, body.size - pos, StandardCharsets.UTF_8)
        return PublishMessage(topic, payload)
    }

    fun readPacket(input: InputStream): InboundPacket? {
        val first = input.read()
        if (first < 0) return null
        val type = (first ushr 4) and 0x0F
        val flags = first and 0x0F

        var multiplier = 1
        var remainingLen = 0
        var count = 0
        while (true) {
            val digit = input.read()
            if (digit < 0) return null
            remainingLen += (digit and 0x7F) * multiplier
            multiplier *= 128
            count++
            if ((digit and 0x80) == 0) break
            if (count >= 4) return null
        }

        if (remainingLen > 512 * 1024) return null
        val body = ByteArray(remainingLen)
        var read = 0
        while (read < remainingLen) {
            val n = input.read(body, read, remainingLen - read)
            if (n < 0) return null
            read += n
        }
        return InboundPacket(type, flags, body)
    }

    fun encodeRemainingLength(length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var x = length
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
        return out.toByteArray()
    }

    private fun wrapPacket(fixedHeaderByte: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(fixedHeaderByte)
        out.write(encodeRemainingLength(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun writeUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }
}
