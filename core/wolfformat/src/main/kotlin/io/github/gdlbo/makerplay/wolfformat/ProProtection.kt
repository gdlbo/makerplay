package io.github.gdlbo.makerplay.wolfformat

/**
 * Pro inner protection for `BasicData` files, plus the older v2.0 file
 * encryption loose deployments may carry. Mirror of the Rust
 * `wolfformat/pro_protection.rs`.
 *
 * Behaviour follows the public MIT descriptions in UberWolf/unwolf; the code
 * here is an independent implementation. A protected file is recognised by
 * `data[1] == 0x50`; the generation byte at offset 5 selects the scheme:
 *
 * - below `0x55` (and `0x56`): Pro 3.1. Three MSVC `rand` XOR passes with
 *   strides 1, 2 and 5, seeded from clear header bytes. The decrypted body
 *   holds a key block before the content. Two storage forms exist (body-only
 *   XOR as the game loads it, whole-file XOR as the editor stores it), so
 *   both are offered as candidates and the parser keeps the one that parses.
 * - `0x55`/`0x56`: Pro 3.3. An MT19937 XOR layer from offset 10, then the
 *   modified AES-CTR over the first bytes of the 143-byte header region.
 *   Content follows the 143-byte header.
 * - from `0x57`: Pro 3.5. A xorshift XOR layer from offset 10, then
 *   AES-CTR keyed by the Wolf SHA-512 of a dynamic plus per-file static
 *   salt. The 143-byte header is replaced by the plain magic.
 *
 * A nonzero indicator byte without the Pro marker is the v2.0 scheme: the
 * 10-byte header stays clear and gives the XOR seeds, the rest is the
 * content in Shift-JIS.
 *
 * Database `.project` sidecars carry no marker; they are XORed with the low
 * byte of each MSVC `rand` draw, seeded from the matching `.dat` key block
 * (Pro 3.1) or with seed 0 (Pro 3.5). [Unprotected.projectSeed] carries that
 * seed to the database loader.
 */
enum class ProFileKind {
    GameDat,
    CommonEvent,
    DataBase,
    TileSetData,
    ;

    internal fun seedIndices(): IntArray = when (this) {
        GameDat -> intArrayOf(0, 8, 6)
        else -> intArrayOf(0, 3, 9)
    }

    internal fun staticSalt(): ByteArray = when (this) {
        GameDat -> "basicD1".toByteArray(Charsets.US_ASCII)
        CommonEvent -> "Commo2".toByteArray(Charsets.US_ASCII)
        DataBase -> "DBase4".toByteArray(Charsets.US_ASCII)
        TileSetData -> "TilesetA".toByteArray(Charsets.US_ASCII)
    }

    /** Plain 10-byte header for this kind. Pro generations are UTF-8; the
     *  v2.0 scheme is Shift-JIS. */
    internal fun magic(v3: Boolean): ByteArray {
        val version = if (v3) 0x55 else 0x00
        return when (this) {
            GameDat -> byteArrayOf(0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, 0x00, 0x46, 0x4D, version.toByte())
            CommonEvent -> byteArrayOf(0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, version.toByte(), 0x46, 0x43, 0x00)
            DataBase, TileSetData ->
                byteArrayOf(0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, version.toByte(), 0x46, 0x4D, 0x00)
        }
    }
}

/** One plain-file candidate produced from a protected input. */
class Unprotected(
    val data: ByteArray,
    /** Seed for the matching `.project` XOR, when the scheme defines one. */
    val projectSeed: Int?,
)

object ProProtection {
    private const val HEADER_SIZE = 143
    private const val AES_OFFSET = 20
    private const val KEY_LEN_OFFSET = 15
    private const val KEY_OFFSET = 19

    /**
     * Returns plain-file candidates for [data]. Plain files yield
     * themselves; protected files yield one candidate per storage form, most
     * likely first. The caller parses candidates in order and keeps the
     * first that succeeds.
     */
    fun candidates(data: ByteArray, kind: ProFileKind): List<Unprotected> {
        val stripped = WolfContainer.stripNoticePrefix(data)
        if (stripped.isEmpty() || isPlain(stripped)) {
            return listOf(Unprotected(stripped, null))
        }
        val generation = proGeneration(stripped)
        return when {
            generation != null && generation >= 0x57 -> listOf(unprotectV35(stripped, kind))
            generation != null && generation in 0x55..0x56 -> listOf(unprotectV33(stripped, kind))
            generation != null -> unprotectV1(stripped, kind)
            stripped[0] != 0.toByte() -> listOf(unprotectV20(stripped, kind))
            else -> listOf(Unprotected(stripped, null))
        }
    }

    /** XORs a `.project` sidecar with the low byte of each MSVC `rand` draw. */
    fun xorProject(data: ByteArray, seed: Int) {
        val rand = MsvcRandom(seed)
        for (i in data.indices) {
            data[i] = (data[i].toInt() xor (rand.next() and 0xFF)).toByte()
        }
    }

    private fun isPlain(data: ByteArray): Boolean =
        data.size >= 2 && data[0] == 0.toByte() && data[1] == 0x57.toByte()

    private fun proGeneration(data: ByteArray): Int? =
        if (data.size > 5 && data[1] == 0x50.toByte()) data[5].toInt() and 0xFF else null

    private fun seedsOf(data: ByteArray, kind: ProFileKind): IntArray =
        kind.seedIndices().map { data[it].toInt() and 0xFF }.toIntArray()

    private fun xorV20(data: ByteArray, seeds: IntArray) {
        val steps = intArrayOf(1, 2, 5)
        for (pass in 0..2) {
            val rand = MsvcRandom(seeds[pass])
            var i = 0
            while (i < data.size) {
                data[i] = (data[i].toInt() xor (rand.next() ushr 12)).toByte()
                i += steps[pass]
            }
        }
    }

    private fun plainWith(
        kind: ProFileKind,
        v3: Boolean,
        content: ByteArray,
        projectSeed: Int?,
    ): Unprotected = Unprotected(kind.magic(v3) + content, projectSeed)

    private fun unprotectV20(data: ByteArray, kind: ProFileKind): Unprotected {
        if (data.size < 10) throw WolfFormatException("Encrypted WOLF data file too short")
        val body = data.copyOfRange(10, data.size)
        xorV20(body, seedsOf(data, kind))
        return plainWith(kind, v3 = false, body, null)
    }

    /**
     * Pro 3.1: the decrypted stream holds five bytes, a key length, the
     * key, then the content starting at the revision byte.
     */
    private fun v1Candidate(
        decrypted: ByteArray,
        kind: ProFileKind,
        oldSize: Int,
    ): Unprotected? {
        if (decrypted.size < KEY_OFFSET) return null
        val keyLen = readU32Le(decrypted, KEY_LEN_OFFSET)
        if (keyLen < 0 || KEY_OFFSET + keyLen >= decrypted.size) return null
        // Sign-extended, matching the editor's cast through a signed byte.
        val projectSeed = decrypted[KEY_OFFSET].toInt()
        val candidate = plainWith(
            kind,
            v3 = true,
            decrypted.copyOfRange(KEY_OFFSET + keyLen, decrypted.size),
            projectSeed,
        )
        if (kind == ProFileKind.GameDat) updateGameDatSize(candidate.data, oldSize)
        return candidate
    }

    private fun unprotectV1(data: ByteArray, kind: ProFileKind): List<Unprotected> {
        if (data.size < KEY_OFFSET) throw WolfFormatException("Pro v1 data file too short")
        val seeds = seedsOf(data, kind)
        val candidates = ArrayList<Unprotected>()

        // Game form: clear 10-byte header, XOR over the body only.
        val body = data.copyOfRange(10, data.size)
        xorV20(body, seeds)
        v1Candidate(data.copyOfRange(0, 10) + body, kind, data.size)?.let(candidates::add)

        // Editor form: XOR over the whole file, seed bytes stored clear.
        val whole = data.copyOf()
        xorV20(whole, seeds)
        v1Candidate(whole, kind, data.size)?.let { candidate ->
            if (candidates.none { it.data.contentEquals(candidate.data) }) {
                candidates.add(candidate)
            }
        }

        // A v2.0 file can carry 0x50 at offset 1 by chance; keep it as a
        // last-resort candidate so the parser can still recognise it.
        runCatching { unprotectV20(data, kind) }.getOrNull()?.let(candidates::add)

        if (candidates.isEmpty()) {
            throw WolfFormatException("Pro v1 data file has an invalid key length")
        }
        return candidates
    }

    private fun unprotectV33(data: ByteArray, kind: ProFileKind): Unprotected {
        if (data.size <= HEADER_SIZE) throw WolfFormatException("Pro v3.3 data file too short")
        val bytes = data.copyOf()
        val mt = Mt19937(genMtSeed(seedsOf(bytes, kind)))
        val rounds = IntArray(128) { mt.next() }
        for (i in 10 until bytes.size) {
            bytes[i] = (bytes[i].toInt() xor (rounds[i % 128] and 0xFF)).toByte()
        }
        val k = intArrayOf(
            bytes[11].toInt() and 0xFF,
            bytes[12].toInt() and 0xFF,
            bytes[13].toInt() and 0xFF,
            bytes[14].toInt() and 0xFF,
        )
        val d7 = bytes[7].toInt() and 0xFF
        val seedBytes = intArrayOf(
            (d7 + k[0] * 3) and 0xFF,
            k[1] xor k[2],
            k[3] xor d7,
            (k[2] + d7 - k[0]) and 0xFF,
        )
        val (key, iv) = aesKeyGen(seedBytes)
        val end = AES_OFFSET + minOf(bytes.size - AES_OFFSET, 326)
        WolfAes(key, iv).apply(bytes, AES_OFFSET, end)
        return plainWith(kind, v3 = true, bytes.copyOfRange(HEADER_SIZE, bytes.size), null)
    }

    private fun genMtSeed(seeds: IntArray): Int {
        val x = (seeds[0] shl 16) or (seeds[1] shl 8) or seeds[2]
        val y = (x shl 13) xor x
        val z = (y ushr 17) xor y
        return z xor (z shl 5)
    }

    private fun unprotectV35(data: ByteArray, kind: ProFileKind): Unprotected {
        if (data.size < HEADER_SIZE) throw WolfFormatException("Pro v3.5 data file too short")
        val oldSize = data.size
        val bytes = data.copyOf()
        xorV35Stream(bytes, kind)

        val rand = MsvcRandom(bytes[12].toInt() and 0xFF)
        var aesSize = bytes.size - AES_OFFSET
        // The original draws twice: once for the test, once for the size.
        if (aesSize >= rand.next() % 126 + 200) {
            aesSize = minOf(aesSize, rand.next() % 126 + 200)
        }

        val (key, iv) = v35Key(bytes, kind)
        WolfAes(key, iv).apply(bytes, AES_OFFSET, AES_OFFSET + aesSize)

        val candidate = plainWith(
            kind,
            v3 = true,
            bytes.copyOfRange(HEADER_SIZE, bytes.size),
            projectSeed = 0,
        )
        if (kind == ProFileKind.GameDat) updateGameDatSize(candidate.data, oldSize)
        return candidate
    }

    private fun xorV35Stream(data: ByteArray, kind: ProFileKind) {
        val indices = kind.seedIndices()
        val seed = (0x0B shl 24) or
            ((data[indices[0]].toInt() and 0xFF) shl 16) or
            ((data[indices[1]].toInt() and 0xFF) shl 8) or
            (data[indices[2]].toInt() and 0xFF)
        // Seeding steps the generator once; the state is then signed.
        var rn = xorshift32(seed)
        for (i in 10 until data.size) {
            val v1 = (((rn shl 15) xor rn) shr 21) xor (rn shl 15) xor rn
            rn = (v1 shl 9) xor v1
            data[i] = (data[i].toInt() xor (rn % 0xF9)).toByte()
        }
    }

    private fun xorshift32(seed: Int): Int {
        var s = seed
        s = s xor (s shl 11)
        s = s xor (s ushr 19)
        s = s xor (s shl 7)
        return s
    }

    private fun v35Key(data: ByteArray, kind: ProFileKind): Pair<ByteArray, ByteArray> {
        val d0 = data[7].toInt() and 0xFF
        val d1 = data[11].toInt() and 0xFF
        val d2 = data[13].toInt() and 0xFF
        val dynamic = intArrayOf(
            (d0 + 2 * d1) % 0xF6,
            d2 xor (data[14].toInt() and 0xFF),
            d0 xor (data[12].toInt() and 0xFF),
            (d0 + d2 - d1) and 0xFF,
        ).map { if (it == 0) 1 else it }
        val password = ByteArray(dynamic.size) { dynamic[it].toByte() } + kind.staticSalt()
        val digest = wolfSha512Hex(password).toByteArray(Charsets.US_ASCII)
        return digest.copyOfRange(12, 28) to digest.copyOfRange(73, 89)
    }

    /**
     * `Game.dat` stores its file size minus one after the header strings;
     * splicing the protected header out changes the size, so rewrite the
     * field when it can be located.
     */
    private fun updateGameDatSize(bytes: ByteArray, oldSize: Int) {
        fun read(off: Int): Int? =
            if (off + 4 <= bytes.size) readU32Le(bytes, off) else null
        var off = 10
        val block = read(off) ?: return
        if (block < 0) return
        off += block + 4
        off += 4
        repeat(4) {
            val len = read(off) ?: return
            if (len < 0) return
            off += len + 4
        }
        val target = oldSize - 1
        while (true) {
            val value = read(off) ?: return
            if (value == target) break
            if (value < 0) return
            off += value + 4
            if (off >= bytes.size) return
        }
        writeU32Le(bytes, off, bytes.size - 1)
    }

    private fun readU32Le(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or
            ((data[off + 1].toInt() and 0xFF) shl 8) or
            ((data[off + 2].toInt() and 0xFF) shl 16) or
            ((data[off + 3].toInt() and 0xFF) shl 24)

    private fun writeU32Le(data: ByteArray, off: Int, value: Int) {
        for (i in 0..3) data[off + i] = (value ushr (8 * i)).toByte()
    }
}

/** MSVC `rand()`: the LCG every WOLF key schedule is built on. */
internal class MsvcRandom(seed: Int) {
    private var state: Int = seed

    fun next(): Int {
        state = state * 214013 + 2531011
        return (state ushr 16) and 0x7FFF
    }
}

/** MT19937, bit-identical to C++ `std::mt19937`. */
internal class Mt19937(seed: Int) {
    private val state = IntArray(624)
    private var index = 624

    init {
        state[0] = seed
        for (i in 1 until 624) {
            state[i] = 1812433253 * (state[i - 1] xor (state[i - 1] ushr 30)) + i
        }
    }

    fun next(): Int {
        if (index >= 624) twist()
        var y = state[index++]
        y = y xor (y ushr 11)
        y = y xor ((y shl 7) and 0x9D2C5680.toInt())
        y = y xor ((y shl 15) and 0xEFC60000.toInt())
        y = y xor (y ushr 18)
        return y
    }

    private fun twist() {
        for (i in 0 until 624) {
            val y = (state[i] and Int.MIN_VALUE) or (state[(i + 1) % 624] and 0x7FFF_FFFF)
            var next = state[(i + 397) % 624] xor (y ushr 1)
            if (y and 1 != 0) next = next xor 0x9908B0DF.toInt()
            state[i] = next
        }
        index = 0
    }
}

/**
 * SHA-512 with the Wolf modifications: custom initial state, the choice
 * term XORed with `e >> 3` each round, and each working variable XORed
 * with a constant before it is added back into the state. Returns the
 * lowercase hex digest.
 */
internal fun wolfSha512Hex(message: ByteArray): String {
    val k = longArrayOf(
        0x428a2f98d728ae22uL.toLong(), 0x7137449123ef65cduL.toLong(),
        0xb5c0fbcfec4d3b2fuL.toLong(), 0xe9b5dba58189dbbcuL.toLong(),
        0x3956c25bf348b538uL.toLong(), 0x59f111f1b605d019uL.toLong(),
        0x923f82a4af194f9buL.toLong(), 0xab1c5ed5da6d8118uL.toLong(),
        0xd807aa98a3030242uL.toLong(), 0x12835b0145706fbeuL.toLong(),
        0x243185be4ee4b28cuL.toLong(), 0x550c7dc3d5ffb4e2uL.toLong(),
        0x72be5d74f27b896fuL.toLong(), 0x80deb1fe3b1696b1uL.toLong(),
        0x9bdc06a725c71235uL.toLong(), 0xc19bf174cf692694uL.toLong(),
        0xe49b69c19ef14ad2uL.toLong(), 0xefbe4786384f25e3uL.toLong(),
        0x0fc19dc68b8cd5b5uL.toLong(), 0x240ca1cc77ac9c65uL.toLong(),
        0x2de92c6f592b0275uL.toLong(), 0x4a7484aa6ea6e483uL.toLong(),
        0x5cb0a9dcbd41fbduL.toLong(), 0x76f988da831153b5uL.toLong(),
        0x983e5152ee66dfabuL.toLong(), 0xa831c66d2db43210uL.toLong(),
        0xb00327c898fb213fuL.toLong(), 0xbf597fc7beef0ee4uL.toLong(),
        0xc6e00bf33da88fc2uL.toLong(), 0xd5a79147930aa725uL.toLong(),
        0x06ca6351e003826fuL.toLong(), 0x142929670a0e6e70uL.toLong(),
        0x27b70a8546d22ffcuL.toLong(), 0x2e1b21385c26c926uL.toLong(),
        0x4d2c6dfc5ac42aeduL.toLong(), 0x53380d139d95b3dfuL.toLong(),
        0x650a73548baf63deuL.toLong(), 0x766a0abb3c77b2a8uL.toLong(),
        0x81c2c92e47edaee6uL.toLong(), 0x92722c851482353buL.toLong(),
        0xa2bfe8a14cf10364uL.toLong(), 0xa81a664bbc423001uL.toLong(),
        0xc24b8b70d0f89791uL.toLong(), 0xc76c51a30654be30uL.toLong(),
        0xd192e819d6ef5218uL.toLong(), 0xd69906245565a910uL.toLong(),
        0xf40e35855771202auL.toLong(), 0x106aa07032bbd1b8uL.toLong(),
        0x19a4c116b8d2d0c8uL.toLong(), 0x1e376c085141ab53uL.toLong(),
        0x2748774cdf8eeb99uL.toLong(), 0x34b0bcb5e19b48a8uL.toLong(),
        0x391c0cb3c5c95a63uL.toLong(), 0x4ed8aa4ae3418acbuL.toLong(),
        0x5b9cca4f7763e373uL.toLong(), 0x682e6ff3d6b2b8a3uL.toLong(),
        0x748f82ee5defb2fcuL.toLong(), 0x78a5636f43172f60uL.toLong(),
        0x84c87814a1f0ab72uL.toLong(), 0x8cc702081a6439ecuL.toLong(),
        0x90befffa23631e28uL.toLong(), 0xa4506cebde82bde9uL.toLong(),
        0xbef9a3f7b2c67915uL.toLong(), 0xc67178f2e372532buL.toLong(),
        0xca273eceea26619cuL.toLong(), 0xd186b8c721c0c207uL.toLong(),
        0xeada7dd6cde0eb1euL.toLong(), 0xf57d4f7fee6ed178uL.toLong(),
        0x06f067aa72176fbauL.toLong(), 0x0a637dc5a2c898a6uL.toLong(),
        0x113f9804bef90daeuL.toLong(), 0x1b710b35131c471buL.toLong(),
        0x28db77f523047d84uL.toLong(), 0x32caab7b40c72493uL.toLong(),
        0x3c9ebe0a15c9bebcuL.toLong(), 0x431d67c49c100d4cuL.toLong(),
        0x4cc5d4becb3e42b6uL.toLong(), 0x597f299cfc657e2auL.toLong(),
        0x5fcb6fab3ad6faecuL.toLong(), 0x6c44198c4a475817uL.toLong(),
    )
    val state = longArrayOf(
        0x123456789ABCDEF0uL.toLong(),
        0xFEDCBA9876543210uL.toLong(),
        0x0F1E2D3C4B5A6978uL.toLong(),
        0x89ABCDEF01234567uL.toLong(),
        0x13579BDF02468ACEuL.toLong(),
        0xF0E1D2C3B4A59687uL.toLong(),
        0x5A6B7C8D9E0F1A2BuL.toLong(),
        0x1A2B3C4D5E6F7890uL.toLong(),
    )

    val bitLen = message.size.toLong() * 8
    val padded = ArrayList<Byte>(message.size + 144)
    message.forEach(padded::add)
    padded.add(0x80.toByte())
    while (padded.size % 128 != 112) padded.add(0)
    repeat(8) { padded.add(0) }
    for (shift in 56 downTo 0 step 8) {
        padded.add((bitLen ushr shift).toByte())
    }

    val w = LongArray(80)
    var blockStart = 0
    while (blockStart < padded.size) {
        for (i in 0 until 16) {
            var word = 0L
            for (j in 0 until 8) {
                word = (word shl 8) or (padded[blockStart + i * 8 + j].toLong() and 0xFF)
            }
            w[i] = word
        }
        for (i in 16 until 80) {
            val s0 = w[i - 15].rotateRight(1) xor w[i - 15].rotateRight(8) xor
                (w[i - 15] ushr 7)
            val s1 = w[i - 2].rotateRight(19) xor w[i - 2].rotateRight(61) xor
                (w[i - 2] ushr 6)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (i in 0 until 80) {
            val s1 = e.rotateRight(14) xor e.rotateRight(18) xor e.rotateRight(41)
            val ch = ((e and f) xor (e.inv() and g)) xor (e ushr 3)
            val temp1 = h + s1 + ch + k[i] + w[i]
            val s0 = a.rotateRight(28) xor a.rotateRight(34) xor a.rotateRight(39)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        val vars = longArrayOf(a, b, c, d, e, f, g, h)
        for (i in 0 until 8) {
            state[i] += vars[i] xor 0x123456789ABCDEF0uL.toLong()
        }
        blockStart += 128
    }

    return state.joinToString("") { "%016x".format(it) }
}

/**
 * Modified AES-128-CTR. The key schedule deliberately deviates from
 * standard AES; do not "fix" it. Counter increments big-endian from the IV.
 */
internal class WolfAes(key: ByteArray, private val iv: ByteArray) {
    private val roundKey = ByteArray(176)

    init {
        key.copyInto(roundKey, 0, 0, 16)
        val rcon = intArrayOf(0x8D, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)
        for (index in 4 until 44) {
            val previous = (index - 1) * 4
            val temp = IntArray(4) { roundKey[previous + it].toInt() and 0xFF }
            if (index % 4 == 0) {
                val rotated = intArrayOf(temp[1], temp[2], temp[3], temp[0])
                temp[0] = sbox(rotated[0]) xor rcon[index / 4]
                temp[1] = sbox(rotated[1]) ushr 4
                temp[2] = sbox(rotated[2]).inv() and 0xFF
                temp[3] = rotateRight8(sbox(rotated[3]), 7)
            }
            val target = index * 4
            for (byte in 0 until 4) {
                roundKey[target + byte] =
                    (roundKey[target + byte - 16].toInt() xor temp[byte]).toByte()
            }
        }
    }

    /** XORs `data[from until until]` with the keystream starting at block 0. */
    fun apply(data: ByteArray, from: Int, until: Int) {
        var blockIndex = 0L
        var done = from
        while (done < until) {
            val counter = iv.copyOf()
            var carry = blockIndex
            var i = 15
            while (i >= 0 && carry != 0L) {
                val sum = (counter[i].toInt() and 0xFF) + (carry and 0xFF).toInt()
                counter[i] = sum.toByte()
                carry = (carry ushr 8) + (sum ushr 8)
                i--
            }
            val stream = block(counter)
            val take = minOf(16, until - done)
            for (j in 0 until take) {
                data[done + j] = (data[done + j].toInt() xor stream[j].toInt()).toByte()
            }
            done += take
            blockIndex++
        }
    }

    private fun block(source: ByteArray): ByteArray {
        val state = source.copyOf()
        fun addRoundKey(round: Int) {
            for (i in 0 until 16) {
                state[i] = (state[i].toInt() xor roundKey[round * 16 + i].toInt()).toByte()
            }
        }
        fun shiftRows() {
            var temp = state[1]
            state[1] = state[5]
            state[5] = state[9]
            state[9] = state[13]
            state[13] = temp
            temp = state[2]
            state[2] = state[10]
            state[10] = temp
            temp = state[6]
            state[6] = state[14]
            state[14] = temp
            temp = state[3]
            state[3] = state[15]
            state[15] = state[11]
            state[11] = state[7]
            state[7] = temp
        }
        fun xtime(value: Int): Int = ((value shl 1) xor (((value ushr 7) and 1) * 0x1B)) and 0xFF
        fun mixColumns() {
            for (column in 0 until 4) {
                val offset = column * 4
                val first = state[offset].toInt() and 0xFF
                val combined = (state[offset + 1].toInt() and 0xFF) xor first xor
                    (state[offset + 2].toInt() and 0xFF) xor (state[offset + 3].toInt() and 0xFF)
                state[offset] = (first xor combined xor
                    xtime((state[offset + 1].toInt() and 0xFF) xor first)).toByte()
                state[offset + 1] = ((state[offset + 1].toInt() and 0xFF) xor combined xor
                    xtime((state[offset + 2].toInt() and 0xFF) xor
                        (state[offset + 1].toInt() and 0xFF))).toByte()
                state[offset + 2] = ((state[offset + 2].toInt() and 0xFF) xor combined xor
                    xtime((state[offset + 3].toInt() and 0xFF) xor
                        (state[offset + 2].toInt() and 0xFF))).toByte()
                state[offset + 3] = ((state[offset + 3].toInt() and 0xFF) xor combined xor
                    xtime(first xor (state[offset + 3].toInt() and 0xFF))).toByte()
            }
        }
        addRoundKey(0)
        for (round in 1 until 10) {
            for (i in 0 until 16) state[i] = sbox(state[i].toInt() and 0xFF).toByte()
            shiftRows()
            mixColumns()
            addRoundKey(round)
        }
        for (i in 0 until 16) state[i] = sbox(state[i].toInt() and 0xFF).toByte()
        shiftRows()
        addRoundKey(10)
        return state
    }

    private fun rotateRight8(value: Int, bits: Int): Int =
        ((value ushr bits) or (value shl (8 - bits))) and 0xFF

    companion object {
        private val SBOX_HEX: String =
        "637c777bf26b6fc53001672bfed7ab76ca82c97dfa5947f0add4a2af9ca472c0" +
        "b7fd9326363ff7cc34a5e5f171d8311504c723c31896059a071280e2eb27b275" +
        "09832c1a1b6e5aa0523bd6b329e32f8453d100ed20fcb15b6acbbe394a4c58cf" +
        "d0efaafb434d338545f9027f503c9fa851a3408f929d38f5bcb6da2110fff3d2" +
        "cd0c13ec5f974417c4a77e3d645d197360814fdc222a908846eeb814de5e0bdb" +
        "e0323a0a4906245cc2d3ac629195e479e7c8376d8dd54ea96c56f4ea657aae08" +
        "ba78252e1ca6b4c6e8dd741f4bbd8b8a703eb5664803f60e613557b986c11d9e" +
        "e1f8981169d98e949b1e87e9ce5528df8ca1890dbfe6426841992d0fb054bb16"

        private val SBOX: IntArray = IntArray(256) {
            SBOX_HEX.substring(it * 2, it * 2 + 2).toInt(16)
        }

        private fun sbox(value: Int): Int = SBOX[value and 0xFF]
    }
}

/**
 * AES key/IV derivation for Pro data files: run the generator chain from
 * the first two seed bytes, mix 48 output bytes, then shuffle them with an
 * MSVC `rand` seeded from the middle seed bytes.
 */
internal fun aesKeyGen(seedBytes: IntArray): Pair<ByteArray, ByteArray> {
    val rng = ProRng()
    rng.runChain(seedBytes[0], seedBytes[1])
    val generated = ByteArray(48)
    for (i in 0 until 48) {
        rng.mixOne(i + seedBytes[3], seedBytes[2] - i, i, generated)
    }
    val indexes = IntArray(48) { it }
    val rand = MsvcRandom(seedBytes[1] xor seedBytes[2])
    for (i in 0 until 48) {
        val j = rand.next() % 48
        val temp = indexes[i]
        indexes[i] = indexes[j]
        indexes[j] = temp
    }
    val shuffled = ByteArray(48) { generated[indexes[it]] }
    return shuffled.copyOfRange(0, 16) to shuffled.copyOfRange(16, 32)
}

/** The custom generator chain behind [aesKeyGen]. */
internal class ProRng {
    private var seed1 = 0
    private var seed2 = 0
    private var counter = 0
    private val data = Array(32) { IntArray(256) }

    private fun rng1(): Int {
        val s1 = seed1
        val shifted = (s1 shl 11) xor s1
        val seedPart = s1 xor (shifted ushr 8)
        val seed = (s1 shl 11) xor seedPart
        var state = seed * 1664525 + 1013904223
        var modifier = if ((13 * seedPart + 95) and 1 != 0) state * 4 else state ushr 3
        state = state xor modifier
        if (state and 0x400 != 0) {
            state = state xor (state shl 21)
            modifier = state ushr 9
        } else {
            state = state xor (state * 4)
            modifier = state ushr 22
        }
        state = state xor modifier
        if (state and 0xFFFFF == 0) state += 256
        seed1 = state
        return state
    }

    private fun rng2(): Int {
        val seed = seed1
        var state = seed * 1664525 + 1013904223
        val modifier = (seed and 7) + 1
        if (state.toUInt() % 3u != 0u) {
            if (state.toUInt() % 3u == 1u) {
                state = state xor (state ushr modifier)
            } else {
                state = state.inv() + (state shl modifier)
            }
        } else {
            state = state xor (state shl modifier)
        }
        if (state != 0) {
            if (state and 0xFFFF == 0) state = state xor 0x55AA55AA
        } else {
            state = 0x00173BEF
        }
        seed1 = state
        return state
    }

    private fun rng3(): Int {
        val seed = seed2
        var state = seed * 1566083941 xor (seed * 292331520)
        state = state xor (state ushr 17) xor (32 * (state xor (state ushr 17)))
        state = 69069 * (state xor ((state xor (state ushr 11)) and 0x3FFFFFFF))
        if (state != 0) {
            if (state and 0xFFFF == 0) state = state xor 0x59A6F141
            if (state and 0xFFFFF == 0) state += 256
        } else {
            state = 1566083941
        }
        seed2 = state
        return state
    }

    private fun chain(row: Int) {
        for (position in 0 until 256) {
            val random = rng2()
            var value = random xor rng3()
            counter++
            if (counter and 1 == 0) value += rng3()
            if (counter % 3 == 0) value = value xor (rng1() + 3)
            if (counter % 7 == 0) value += rng3() + 1
            if (counter and 7 == 0) value *= rng1()
            if ((position + seed1).toUInt() % 5u == 0u) value = value xor rng1()
            if (counter % 9 == 0) value += rng2() + 4
            if (counter % 0x18 == 0) value += rng2() + 7
            if (counter % 0x1F == 0) value += 3 * rng3()
            if (counter % 0x3D == 0) value += rng3() + 1
            if (counter % 0xA1 == 0) value += rng2()
            if (random and 0xFFFF == 256) value += 3 * rng3()
            data[row][position] = value
        }
    }

    fun runChain(seed1: Int, seed2: Int) {
        this.seed1 = seed1
        this.seed2 = seed2
        counter = 0
        for (row in 0 until 32) chain(row)
    }

    fun mixOne(initial2: Int, initial3: Int, outputIndex: Int, out: ByteArray) {
        var value2 = initial2
        var value3 = initial3
        var iterations = 20
        var index = 0
        while (index < iterations) {
            val index1 = (value2 xor rng1()) and 0x1F
            val index2 = (value3 xor rng2()) and 0xFF
            value3 = data[index1][index2]
            when (((value2 + counter).toUInt() % 0x14u).toInt()) {
                1 -> chain((value2 + 5) and 0x1F)
                2 -> value3 = value3 xor rng1()
                5 -> if (value2 and 0xFFFFF == 0) {
                    out[outputIndex] = (out[outputIndex].toInt() xor rng3()).toByte()
                }
                9, 0x0E -> {
                    val target = (rng2().toUInt() % 0x30u).toInt()
                    out[target] = (out[target].toInt() + value3).toByte()
                }
                0x0B -> out[outputIndex] = (out[outputIndex].toInt() xor rng1()).toByte()
                0x11 -> iterations++
                0x13 -> if (value2 and 0xFFFF == 0) {
                    out[outputIndex] = (out[outputIndex].toInt() xor rng2()).toByte()
                }
            }
            value2 += rng3()
            if (iterations > 50) iterations = 50
            index++
        }
        out[outputIndex] = (out[outputIndex].toInt() + value3).toByte()
    }
}
