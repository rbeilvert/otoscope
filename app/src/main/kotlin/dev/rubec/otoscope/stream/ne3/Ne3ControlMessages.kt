package dev.rubec.otoscope.stream.ne3

/**
 * Builds the datagrams the NE3 client sends to the camera on UDP/8800. The
 * layout follows the vendor's `build_send_ack` in `libbl_vii_jni.so` and the
 * ne3-scope reference `client.py`.
 *
 * A status packet carries zero or more messages:
 *
 * ```
 * outer:   [ EF 02 ][ u16 LE total_len ][ payload ]
 * payload: 02 02 00 01
 *          [ u64 LE msg_count ]
 *          00 00 00 00 00 00 00 00
 *          0a 4b 14 2d 00 00 00 00
 *          [ msg_count × message ]
 *          00 00 00 00 00 00 00 00
 * ```
 *
 * `0a 4b 14 2d` are the vendor library's built-in quality parameters
 * (10, 75, 20, 45); the HND app never changes them. 10 and 75 are probably
 * the lowest and highest quality the camera may pick.
 *
 * Every message starts with `[ u64 LE img_number ][ u32 LE type ][ u32 LE
 * length ]`, where length counts the whole message:
 *  - ACK (type 0 = frame still incomplete, 1 = frame complete), followed by
 *    the received-chunk bitmap: one u32 LE word per 32 chunks; bit `i % 32`
 *    of word `i / 32` is set once chunk `i` has arrived, and the bits past
 *    the chunk count are always set. A partial ACK is what lets the camera
 *    re-send just the chunks that were lost.
 *  - REQ (type 3), no body: asks the camera for that frame.
 */
internal object Ne3ControlMessages {

    /** Tells the camera a client is listening; the stream starts after it. */
    val HELLO: ByteArray = byteArrayOf(0xEF.toByte(), 0x00, 0x04, 0x00)

    const val TYPE_ACK_PARTIAL: Int = 0
    const val TYPE_ACK_COMPLETE: Int = 1
    const val TYPE_REQ: Int = 3

    /** Bytes before the bitmap in an ACK, and the whole of a REQ. */
    private const val MSG_HEADER_SIZE: Int = 16

    private val PAYLOAD_PREFIX: ByteArray = byteArrayOf(0x02, 0x02, 0x00, 0x01)
    private val QUALITY_PARAMS: ByteArray = byteArrayOf(0x0A, 0x4B, 0x14, 0x2D, 0x00, 0x00, 0x00, 0x00)

    /** Wraps [msgs] in a status packet. An empty list makes a bare
     *  keep-alive the camera gets while a frame is still streaming in. */
    fun statusPacket(msgs: List<ByteArray>): ByteArray {
        val total = 4 + PAYLOAD_PREFIX.size + 8 + 8 + QUALITY_PARAMS.size + msgs.sumOf { it.size } + 8
        val dg = ByteArray(total)
        dg[0] = 0xEF.toByte()
        dg[1] = 0x02
        dg[2] = (total and 0xff).toByte()
        dg[3] = ((total ushr 8) and 0xff).toByte()
        System.arraycopy(PAYLOAD_PREFIX, 0, dg, 4, PAYLOAD_PREFIX.size)
        writeU64LE(dg, 8, msgs.size.toLong())
        // 16..23 stay zero.
        System.arraycopy(QUALITY_PARAMS, 0, dg, 24, QUALITY_PARAMS.size)
        var at = 32
        for (m in msgs) {
            System.arraycopy(m, 0, dg, at, m.size)
            at += m.size
        }
        // The trailing 8 bytes stay zero.
        return dg
    }

    /** ACK for a fully received frame of [chunkCount] chunks. For up to 32
     *  chunks this is the reference client's `01 00 00 00 14 00 00 00 ff ff
     *  ff ff` after the img_number. */
    fun ackComplete(imgNumber: Long, chunkCount: Int): ByteArray =
        ack(imgNumber, TYPE_ACK_COMPLETE, receivedBitmap(chunkCount, 0 until chunkCount))

    /** ACK for a frame still missing chunks; [bitmap] comes from
     *  [receivedBitmap]. */
    fun ackPartial(imgNumber: Long, bitmap: IntArray): ByteArray =
        ack(imgNumber, TYPE_ACK_PARTIAL, bitmap)

    fun req(imgNumber: Long): ByteArray = ByteArray(MSG_HEADER_SIZE).apply {
        writeU64LE(this, 0, imgNumber)
        writeU32LE(this, 8, TYPE_REQ)
        writeU32LE(this, 12, MSG_HEADER_SIZE)
    }

    /** Received-chunk bitmap for a frame of [chunkCount] chunks, of which
     *  [received] have arrived. Bits past [chunkCount] are set, as the
     *  vendor library does. */
    fun receivedBitmap(chunkCount: Int, received: Iterable<Int>): IntArray {
        val words = IntArray((chunkCount + 31) / 32) { -1 }
        for (i in 0 until chunkCount) words[i / 32] = words[i / 32] and (1 shl (i % 32)).inv()
        for (i in received) {
            if (i in 0 until chunkCount) words[i / 32] = words[i / 32] or (1 shl (i % 32))
        }
        return words
    }

    private fun ack(imgNumber: Long, type: Int, bitmap: IntArray): ByteArray {
        val size = MSG_HEADER_SIZE + 4 * bitmap.size
        return ByteArray(size).apply {
            writeU64LE(this, 0, imgNumber)
            writeU32LE(this, 8, type)
            writeU32LE(this, 12, size)
            for ((w, word) in bitmap.withIndex()) writeU32LE(this, MSG_HEADER_SIZE + 4 * w, word)
        }
    }

    private fun writeU32LE(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 4) b[off + i] = ((v ushr (i * 8)) and 0xff).toByte()
    }

    private fun writeU64LE(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = ((v ushr (i * 8)) and 0xff).toByte()
    }
}
