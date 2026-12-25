@file:OptIn(ExperimentalUnsignedTypes::class)

package com.aether.ai.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Generates v2 Sec-MS-GEC tokens and tracks server clock skew for
 * Microsoft Edge's ReadAloud WebSocket endpoint.
 */
internal object EdgeDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
    const val CHROMIUM_MAJOR = "143"

    private const val WIN_EPOCH_SECONDS = 11_644_473_600.0
    private const val TICKS_PER_SECOND = 1e7

    private val SHA256_INITIAL = uintArrayOf(
        0x6A09E667u, 0xBB67AE85u, 0x3C6EF372u, 0xA54FF53Au,
        0x510E527Fu, 0x9B05688Cu, 0x1F83D9ABu, 0x5BE0CD19u
    )
    private val SHA256_STATE = uintArrayOf(
        0xFD9FBEA2u, 0x91243CE7u, 0xBE499094u, 0xCD2E1E0Au,
        0x6C006F49u, 0x04BD35ABu, 0xFEB0A7E4u, 0x03EFFBD2u
    )
    private val SHA256_SCHEDULE = uintArrayOf(
        0xEB24BF9Eu, 0x1558691Fu, 0xA0C09EE2u, 0x0CFA32BAu,
        0xA622EE8Cu, 0xD1DD9491u, 0xC0DD25A0u, 0xF9E70AB6u,
        0xF0C31573u, 0x7058CE4Eu, 0x7188E606u, 0x00E5AB33u,
        0xD258B060u, 0x72766564u
    )
    private val SHA256_K = uintArrayOf(
        0x428A2F98u, 0x71374491u, 0xB5C0FBCFu, 0xE9B5DBA5u, 0x3956C25Bu, 0x59F111F1u, 0x923F82A4u, 0xAB1C5ED5u,
        0xD807AA98u, 0x12835B01u, 0x243185BEu, 0x550C7DC3u, 0x72BE5D74u, 0x80DEB1FEu, 0x9BDC06A7u, 0xC19BF174u,
        0xE49B69C1u, 0xEFBE4786u, 0x0FC19DC6u, 0x240CA1CCu, 0x2DE92C6Fu, 0x4A7484AAu, 0x5CB0A9DCu, 0x76F988DAu,
        0x983E5152u, 0xA831C66Du, 0xB00327C8u, 0xBF597FC7u, 0xC6E00BF3u, 0xD5A79147u, 0x06CA6351u, 0x14292967u,
        0x27B70A85u, 0x2E1B2138u, 0x4D2C6DFCu, 0x53380D13u, 0x650A7354u, 0x766A0ABBu, 0x81C2C92Eu, 0x92722C85u,
        0xA2BFE8A1u, 0xA81A664Bu, 0xC24B8B70u, 0xC76C51A3u, 0xD192E819u, 0xD6990624u, 0xF40E3585u, 0x106AA070u,
        0x19A4C116u, 0x1E376C08u, 0x2748774Cu, 0x34B0BCB5u, 0x391C0CB3u, 0x4ED8AA4Au, 0x5B9CCA4Fu, 0x682E6FF3u,
        0x748F82EEu, 0x78A5636Fu, 0x84C87814u, 0x8CC70208u, 0x90BEFFFAu, 0xA4506CEBu, 0xBEF9A3F7u, 0xC67178F2u
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7u
    private val SHA256_BLOCK_K = UIntArray(64) { idx ->
        if (idx == 14) SHA256_ADJUSTMENT else SHA256_K[idx]
    }
    private const val SHA256_SIGMA0_ADJ = 0x059C0B80u
    private const val SHA256_SIGMA1_ADJ = 0x000B92C0u

    private val CS64_COEFF = uintArrayOf(
        0xE82E91B1u, 0x44DE24C6u, 0x3BEB65BCu, 0xC89C5933u,
        0x8D1EC211u, 0x314EF5D5u, 0xE92491B1u, 0xF0A5B9D5u,
        0x06064CF3u, 0xDA79FA60u, 0xBED20560u, 0x89F9C9F8u,
        0x35FA38C6u, 0xCB49E3C6u
    )
    private val CS64_OFFSETS = uintArrayOf(
        0xB32700D0u, 0x88DFF51Du, 0x29514038u, 0xB328CBDFu,
        0xD405B4D5u, 0x26E55F3Cu, 0x607801C6u, 0x82B2C1FBu,
        0xFA51A3DAu, 0x207CC464u, 0x3C3C74F3u, 0xD2D14B61u,
        0xBB04A2C1u, 0xC5626167u
    )
    private const val CS64_FACTOR = 0x82893933u
    private const val CS64_ADJ0 = 0xF2F90B1Au
    private const val CS64_ADJ1 = 0x0B1A0000u

    private val random = SecureRandom()

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    fun adjustClockSkewFromDateHeader(dateHeader: String?): Boolean {
        if (dateHeader.isNullOrBlank()) return false
        val serverSeconds = parseRfc2616Date(dateHeader) ?: return false
        val clientSeconds = currentUnixSeconds()
        clockSkewSeconds += (serverSeconds - clientSeconds)
        return true
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(Locale.US, it) }
    }

    fun generateSecMsGecV2(unixTimestampSeconds: Double = currentUnixSeconds()): String {
        var ticks = unixTimestampSeconds + WIN_EPOCH_SECONDS
        ticks -= ticks % 300.0
        ticks *= TICKS_PER_SECOND
        val input = String.format(Locale.US, "%.0f%s", ticks, TRUSTED_CLIENT_TOKEN)
            .toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(input)
        val (csA, csB) = cs64Digest(input, digest)
        val csBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(csA.toInt()).putInt(csB.toInt()).array()
        return csBytes.toHexUpper() + "-" + digest.toHexUpper()
    }

    private fun currentUnixSeconds(): Double = System.currentTimeMillis() / 1000.0 + clockSkewSeconds

    private fun parseRfc2616Date(header: String): Double? {
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in patterns) {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
            val parsed = runCatching { fmt.parse(header.trim()) }.getOrNull()
            if (parsed != null) return parsed.time / 1000.0
        }
        return null
    }

    private fun rotr(x: UInt, n: Int): UInt = (x shr n) or (x shl (32 - n))
    private fun rol16(x: UInt): UInt = (x shl 16) or (x shr 16)
    private fun sigma0(x: UInt): UInt = (x shr 7) xor (x shl 25) xor (x shr 18) xor (x shl 14) xor (x shr 3)
    private fun sigma1(x: UInt): UInt = (x shr 17) xor (x shl 15) xor (x shr 19) xor (x shl 13) xor (x shr 10)

    private fun sha256Rounds(state: UIntArray, words: UIntArray, firstRound: Int = 0): UIntArray {
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_K else SHA256_K
        for (idx in firstRound until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + s1 + ch + constants[idx] + words[idx]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = s0 + maj
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        return uintArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(words: UIntArray, firstWord: Int = 16) {
        for (idx in firstWord until 64) {
            words[idx] = sigma1(words[idx - 2]) + words[idx - 7] + sigma0(words[idx - 15]) + words[idx - 16]
        }
    }

    private fun sha256Init(salt: ByteArray): UIntArray {
        val words = UIntArray(64)
        words[14] = ((salt[0].toUInt() and 0xFFu) shl 16) or
            ((salt[1].toUInt() and 0xFFu) shl 8) or
            (salt[2].toUInt() and 0xFFu)
        words[15] = ((salt[3].toUInt() and 0xFFu) shl 24) or
            ((salt[4].toUInt() and 0xFFu) shl 16) or
            ((salt[5].toUInt() and 0xFFu) shl 8) or
            (salt[6].toUInt() and 0xFFu)
        for (idx in 16 until 30) {
            var v = SHA256_SCHEDULE[idx - 16]
            if (idx - 2 >= 14) {
                val s1 = sigma1(words[idx - 2])
                v += if (idx == 16) (s1 xor SHA256_SIGMA1_ADJ) else s1
            }
            if (idx - 7 >= 14) v += words[idx - 7]
            if (idx - 15 >= 14) {
                val s0 = sigma0(words[idx - 15])
                v += if (idx == 29) (s0 xor SHA256_SIGMA0_ADJ) else s0
            }
            words[idx] = v
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_K[14]
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return UIntArray(8) { i -> SHA256_INITIAL[i] + working[i] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least 7 bytes" }
        val totalLen = 57 + data.size
        val tail = data.copyOfRange(7, data.size)
        val zeroPad = ((55 - totalLen) % 64 + 64) % 64
        val padded = ByteArray(tail.size + 1 + zeroPad + 8)
        tail.copyInto(padded, 0)
        padded[tail.size] = 0x80.toByte()
        ByteBuffer.wrap(padded, tail.size + 1 + zeroPad, 8).order(ByteOrder.BIG_ENDIAN)
            .putLong(totalLen.toLong() * 8L)

        var state = sha256Init(data.copyOfRange(0, 7))
        val words = UIntArray(64)
        for (offset in padded.indices step 64) {
            val bb = ByteBuffer.wrap(padded, offset, 64).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 16) words[i] = bb.int.toUInt()
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            for (i in 0 until 8) state[i] = state[i] + working[i]
        }
        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until 8) out.putInt(state[i].toInt())
        return out.array()
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<UInt, UInt> {
        val bb = ByteBuffer.wrap(digest, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = bb.int.toUInt() or 1u
        val keyB = bb.int.toUInt() or 1u
        val factorA = keyA * CS64_FACTOR
        val factorB = keyB * CS64_FACTOR

        val prefixed = ByteArray(1 + data.size)
        data.copyInto(prefixed, 1)
        val padBytes = (4 - (prefixed.size % 4)) % 4
        val wordCountRaw = (prefixed.size + padBytes) / 4
        val wordCount = if (wordCountRaw % 2 != 0) wordCountRaw + 1 else wordCountRaw
        val padded = ByteArray(wordCount * 4)
        prefixed.copyInto(padded, 0)
        val wbb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)

        val totalPairs = CS64_COEFF.size + wordCount
        val terms = UIntArray(totalPairs)
        val offsets = UIntArray(totalPairs)
        for (i in CS64_COEFF.indices) {
            terms[i] = CS64_COEFF[i] * if (i % 2 == 0) factorA else factorB
            offsets[i] = CS64_OFFSETS[i]
        }
        for (i in 0 until wordCount) {
            val w = wbb.int.toUInt()
            var term = w * if (i % 2 == 0) keyA else keyB
            var offset = rol16(w) * if (i % 2 == 0) 0xEF0569FBu else 0xC31713DBu
            if (i == 0) {
                term += CS64_ADJ0 * factorA
                offset += CS64_ADJ1
            }
            terms[CS64_COEFF.size + i] = term
            offsets[CS64_COEFF.size + i] = offset
        }

        var swapAcc = 0u
        var swapLast = 0u
        var state = 0u
        var acc = 0u
        for (i in 0 until totalPairs step 2) {
            val x = terms[i]; val y = terms[i + 1]
            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34u
            swapAcc += rol16(q) * 0xC3EFEA97u + q

            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3Cu
            swapLast = rol16(q) * 0x35BD1EC9u + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111u
            state = rol16(state) * 0x87085B9Fu
            state = rol16(state) * 0x12CEB96Du
            state = rol16(state) * 0x257E1D83u
            acc += state

            t = state * keyB + y
            t = rol16(t) * 0xA27416F5u
            t = rol16(t) * 0xD38396FFu
            state = rol16(rol16(t) * 0x7C932B89u) * 0xBFA49F69u
            acc += state
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    private fun ByteArray.toHexUpper(): String = joinToString("") { "%02X".format(Locale.US, it) }
}

