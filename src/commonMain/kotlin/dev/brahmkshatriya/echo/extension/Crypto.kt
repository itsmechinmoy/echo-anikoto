package dev.brahmkshatriya.echo.extension

/**
 * Pure-Kotlin RC4, AES-128/256-CBC (PKCS#7 unpadding), SHA-256, and HMAC-SHA256
 * for Kotlin/Wasm where `javax.crypto` is unavailable.
 */
internal object Crypto {

    fun rc4(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(input.size)
        var i = 0
        j = 0
        for (k in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            val t = (s[i] + s[j]) and 0xFF
            out[k] = (input[k].toInt() xor s[t]).toByte()
        }
        return out
    }

    fun aesCbcDecrypt(ciphertext: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val nk = when (key.size) {
            16 -> 4
            24 -> 6
            32 -> 8
            else -> error("Unsupported AES key length: ${key.size}")
        }
        val nr = nk + 6
        require(iv.size == 16) { "IV must be 16 bytes" }
        require(ciphertext.isNotEmpty() && ciphertext.size % 16 == 0) { "Invalid ciphertext length" }

        val roundKeys = expandKey(key, nk, nr)
        val out = ByteArray(ciphertext.size)
        val block = ByteArray(16)
        var prev = iv

        var offset = 0
        while (offset < ciphertext.size) {
            ciphertext.copyInto(block, 0, offset, offset + 16)
            decryptBlock(block, roundKeys, nr)
            for (i in 0 until 16) {
                out[offset + i] = (block[i].toInt() xor prev[i].toInt()).toByte()
            }
            prev = ciphertext.copyOfRange(offset, offset + 16)
            offset += 16
        }

        return unpadPkcs7(out)
    }

    private fun unpadPkcs7(data: ByteArray): ByteArray {
        val pad = data.last().toInt() and 0xFF
        if (pad !in 1..16 || pad > data.size) error("Invalid PKCS#7 padding: $pad")
        for (i in data.size - pad until data.size) {
            if ((data[i].toInt() and 0xFF) != pad) error("Corrupt PKCS#7 padding")
        }
        return data.copyOf(data.size - pad)
    }

    private fun expandKey(key: ByteArray, nk: Int, nr: Int): ByteArray {
        val totalBytes = 16 * (nr + 1)
        val w = ByteArray(totalBytes)
        key.copyInto(w)
        val temp = ByteArray(4)
        var i = nk
        val totalWords = 4 * (nr + 1)
        while (i < totalWords) {
            val prevOff = (i - 1) * 4
            for (k in 0 until 4) temp[k] = w[prevOff + k]
            if (i % nk == 0) {
                val t = temp[0]
                temp[0] = (SBOX[temp[1].toInt() and 0xFF] xor RCON[i / nk]).toByte()
                temp[1] = SBOX[temp[2].toInt() and 0xFF].toByte()
                temp[2] = SBOX[temp[3].toInt() and 0xFF].toByte()
                temp[3] = SBOX[t.toInt() and 0xFF].toByte()
            } else if (nk > 6 && i % nk == 4) {
                for (k in 0 until 4) temp[k] = SBOX[temp[k].toInt() and 0xFF].toByte()
            }
            val off = i * 4
            val nkOff = (i - nk) * 4
            for (k in 0 until 4) {
                w[off + k] = (w[nkOff + k].toInt() xor temp[k].toInt()).toByte()
            }
            i++
        }
        return w
    }

    private fun decryptBlock(state: ByteArray, roundKeys: ByteArray, nr: Int) {
        addRoundKey(state, roundKeys, nr * 16)
        for (round in nr - 1 downTo 1) {
            invShiftRows(state)
            invSubBytes(state)
            addRoundKey(state, roundKeys, round * 16)
            invMixColumns(state)
        }
        invShiftRows(state)
        invSubBytes(state)
        addRoundKey(state, roundKeys, 0)
    }

    private fun addRoundKey(state: ByteArray, roundKeys: ByteArray, offset: Int) {
        for (i in 0 until 16) {
            state[i] = (state[i].toInt() xor roundKeys[offset + i].toInt()).toByte()
        }
    }

    private fun invSubBytes(state: ByteArray) {
        for (i in 0 until 16) state[i] = INV_SBOX[state[i].toInt() and 0xFF].toByte()
    }

    private fun invShiftRows(s: ByteArray) {
        var t = s[13]; s[13] = s[9]; s[9] = s[5]; s[5] = s[1]; s[1] = t
        t = s[2]; s[2] = s[10]; s[10] = t
        t = s[6]; s[6] = s[14]; s[14] = t
        t = s[3]; s[3] = s[7]; s[7] = s[11]; s[11] = s[15]; s[15] = t
    }

    private fun xtime(a: Int): Int = ((a shl 1) xor (if ((a and 0x80) != 0) 0x1B else 0)) and 0xFF

    private fun mul(a: Int, b: Int): Int {
        var x = a and 0xFF
        var y = b and 0xFF
        var res = 0
        repeat(8) {
            if ((y and 1) != 0) res = res xor x
            x = xtime(x)
            y = y ushr 1
        }
        return res
    }

    private fun invMixColumns(s: ByteArray) {
        for (c in 0 until 4) {
            val i = c * 4
            val a0 = s[i].toInt() and 0xFF
            val a1 = s[i + 1].toInt() and 0xFF
            val a2 = s[i + 2].toInt() and 0xFF
            val a3 = s[i + 3].toInt() and 0xFF
            s[i] = (mul(a0, 14) xor mul(a1, 11) xor mul(a2, 13) xor mul(a3, 9)).toByte()
            s[i + 1] = (mul(a0, 9) xor mul(a1, 14) xor mul(a2, 11) xor mul(a3, 13)).toByte()
            s[i + 2] = (mul(a0, 13) xor mul(a1, 9) xor mul(a2, 14) xor mul(a3, 11)).toByte()
            s[i + 3] = (mul(a0, 11) xor mul(a1, 13) xor mul(a2, 9) xor mul(a3, 14)).toByte()
        }
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val blockSize = 64
        val k = if (key.size > blockSize) sha256(key) else key
        val kPad = ByteArray(blockSize)
        k.copyInto(kPad)
        val oPad = ByteArray(blockSize) { (kPad[it].toInt() xor 0x5C).toByte() }
        val iPad = ByteArray(blockSize) { (kPad[it].toInt() xor 0x36).toByte() }
        return sha256(oPad + sha256(iPad + message))
    }

    fun sha256(input: ByteArray): ByteArray {
        val h = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        val bitLen = input.size.toLong() * 8L
        val paddedLen = ((input.size + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedLen)
        input.copyInto(padded)
        padded[input.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }

        val w = IntArray(64)
        var offset = 0
        while (offset < paddedLen) {
            for (i in 0 until 16) {
                val p = offset + i * 4
                w[i] = ((padded[p].toInt() and 0xFF) shl 24) or
                    ((padded[p + 1].toInt() and 0xFF) shl 16) or
                    ((padded[p + 2].toInt() and 0xFF) shl 8) or
                    (padded[p + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }

            var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
            var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]

            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = hh + s1 + ch + SHA256_K[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj

                hh = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }

            h[0] += a; h[1] += b; h[2] += c; h[3] += d
            h[4] += e; h[5] += f; h[6] += g; h[7] += hh
            offset += 64
        }

        val out = ByteArray(32)
        for (i in 0 until 8) {
            out[i * 4] = (h[i] ushr 24).toByte()
            out[i * 4 + 1] = (h[i] ushr 16).toByte()
            out[i * 4 + 2] = (h[i] ushr 8).toByte()
            out[i * 4 + 3] = h[i].toByte()
        }
        return out
    }

    private val RCON = intArrayOf(0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)

    private val SBOX = intArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
    )

    private val INV_SBOX = IntArray(256).also { inv ->
        SBOX.forEachIndexed { index, value -> inv[value] = index }
    }

    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(), 0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(), 0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(), 0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(), 0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )
}
