package com.mistral.tacho.crypto

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object AesCmac {

    private const val BLOCK = 16

    fun mac(key: ByteArray, message: ByteArray): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) {
            "AES key must be 128, 192 or 256 bits"
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val l = cipher.doFinal(ByteArray(BLOCK))
        val k1 = shiftAndXor(l)
        val k2 = shiftAndXor(k1)

        val (blocks, lastPadded) = splitBlocks(message)
        val n = blocks.size
        if (n == 0) {
            val padded = pad(ByteArray(0))
            val xored = xor(padded, k2)
            return cipher.doFinal(xored)
        }
        var x = ByteArray(BLOCK)
        for (i in 0 until n - 1) {
            val m = xor(blocks[i], x)
            x = cipher.doFinal(m)
        }
        val last = if (lastPadded) xor(pad(blocks[n - 1]), k2) else xor(blocks[n - 1], k1)
        return cipher.doFinal(xor(last, x))
    }

    private fun splitBlocks(message: ByteArray): Pair<List<ByteArray>, Boolean> {
        if (message.isEmpty()) return emptyList<ByteArray>() to true
        val full = message.size / BLOCK
        val remainder = message.size % BLOCK
        val blocks = ArrayList<ByteArray>(full + 1)
        for (i in 0 until full) {
            blocks.add(message.copyOfRange(i * BLOCK, (i + 1) * BLOCK))
        }
        return if (remainder == 0) {
            blocks to false
        } else {
            blocks.add(message.copyOfRange(full * BLOCK, message.size))
            blocks to true
        }
    }

    private fun pad(block: ByteArray): ByteArray {
        val padded = ByteArray(BLOCK)
        System.arraycopy(block, 0, padded, 0, block.size)
        padded[block.size] = 0x80.toByte()
        return padded
    }

    private fun shiftAndXor(block: ByteArray): ByteArray {
        val out = ByteArray(BLOCK)
        var carry = 0
        for (i in BLOCK - 1 downTo 0) {
            val b = block[i].toInt() and 0xFF
            out[i] = ((b shl 1) or carry).toByte()
            carry = (b ushr 7) and 1
        }
        if (carry == 1) {
            out[BLOCK - 1] = (out[BLOCK - 1].toInt() xor 0x87).toByte()
        }
        return out
    }

    private fun xor(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(BLOCK)
        for (i in out.indices) {
            out[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        }
        return out
    }

    fun macOf(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val buf = ByteArray(total)
        var offset = 0
        for (p in parts) {
            System.arraycopy(p, 0, buf, offset, p.size)
            offset += p.size
        }
        return mac(key, buf)
    }
}
