package com.aether.ai.automation

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class AdbPacket(val command: String, val a: Int, val b: Int, val data: ByteArray)

/** Sequential ADB shell streams over one already authenticated transport. */
internal class AdbWire(input: InputStream, private val output: OutputStream) {
    private val input = DataInputStream(input)
    private var nextLocalId = 1

    fun send(command: String, a: Int, b: Int, data: ByteArray = byteArrayOf()) {
        val code = ByteBuffer.wrap(command.toByteArray(Charsets.US_ASCII)).order(ByteOrder.LITTLE_ENDIAN).int
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(code).putInt(a).putInt(b).putInt(data.size)
            .putInt(data.sumOf { it.toInt() and 255 }).putInt(code.inv()).array()
        output.write(header)
        output.write(data)
        output.flush()
    }

    fun receive(): AdbPacket {
        val header = ByteArray(24).also(input::readFully)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val code = buffer.int
        val a = buffer.int
        val b = buffer.int
        val length = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        require(magic == code.inv() && length in 0..1_048_576) { "Invalid ADB packet." }
        val data = ByteArray(length).also(input::readFully)
        require(checksum == data.sumOf { it.toInt() and 255 } || checksum == 0) { "Invalid ADB packet checksum." }
        return AdbPacket(String(header, 0, 4, Charsets.US_ASCII), a, b, data)
    }

    fun shell(command: String): String {
        val localId = nextLocalId++
        send("OPEN", localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))
        val result = ByteArrayOutputStream()
        var remoteId = 0
        repeat(512) {
            val packet = receive()
            if (packet.b in 1 until localId && packet.command in setOf("CLSE", "OKAY", "WRTE")) {
                // Older adbd builds can deliver a duplicate CLOSE or an in-flight
                // message from a stream already closed by the preceding command.
                // They belong to that old stream, not to the new OPEN.
                return@repeat
            }
            require(packet.b == localId) { "Unexpected ADB stream ID ${packet.b} (expected $localId, ${packet.command})." }
            when (packet.command) {
                "OKAY" -> {
                    require(packet.a != 0 && (remoteId == 0 || packet.a == remoteId)) { "Invalid ADB remote stream ID." }
                    remoteId = packet.a
                }
                "WRTE" -> {
                    require(remoteId != 0 && packet.a == remoteId) { "Unexpected ADB write stream." }
                    check(result.size() + packet.data.size <= 512_000) { "TV output exceeded limit." }
                    result.write(packet.data)
                    send("OKAY", localId, remoteId)
                }
                "CLSE" -> {
                    check(remoteId != 0) { "The TV rejected the ADB shell request." }
                    require(packet.a == remoteId || packet.a == 0) { "Unexpected ADB close stream." }
                    // CLOSE is final; never acknowledge it with another CLOSE.
                    return result.toString("UTF-8")
                }
                else -> error("Unexpected ADB response: ${packet.command}.")
            }
        }
        error("TV response exceeded packet limit.")
    }
}
