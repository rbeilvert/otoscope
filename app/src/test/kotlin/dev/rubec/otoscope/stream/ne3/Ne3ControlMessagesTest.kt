package dev.rubec.otoscope.stream.ne3

import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * Wire-format tests for [Ne3ControlMessages]. The packets that already
 * worked against the camera (empty status, ACK + REQ for up to 32 chunks)
 * must stay byte-identical to the ne3-scope reference client.
 */
class Ne3ControlMessagesTest {

    @Test fun `empty status packet matches the reference client`() {
        val expected = hex(
            "ef022800" + "02020001" + "0000000000000000" + "0000000000000000" +
                "0a4b142d00000000" + "0000000000000000",
        )
        assertContentEquals(expected, Ne3ControlMessages.statusPacket(emptyList()))
    }

    @Test fun `ACK + REQ for a frame of up to 32 chunks matches the reference client`() {
        val packet = Ne3ControlMessages.statusPacket(
            listOf(Ne3ControlMessages.ackComplete(7, 16), Ne3ControlMessages.req(8)),
        )
        val expected = hex(
            "ef024c00" + "02020001" + "0200000000000000" + "0000000000000000" + "0a4b142d00000000" +
                "0700000000000000" + "0100000014000000" + "ffffffff" +
                "0800000000000000" + "0300000010000000" +
                "0000000000000000",
        )
        assertContentEquals(expected, packet)
    }

    @Test fun `complete ACK carries one bitmap word per 32 chunks`() {
        assertContentEquals(
            hex("0900000000000000" + "01000000" + "18000000" + "ffffffff" + "ffffffff"),
            Ne3ControlMessages.ackComplete(9, 40),
        )
    }

    @Test fun `partial ACK is type 0 with the missing chunks' bits cleared`() {
        val bitmap = Ne3ControlMessages.receivedBitmap(16, (0 until 16).filter { it != 3 && it != 9 })
        assertContentEquals(
            hex("0c00000000000000" + "00000000" + "14000000" + "f7fdffff"),
            Ne3ControlMessages.ackPartial(12, bitmap),
        )
    }

    @Test fun `bitmap bits past the chunk count are always set`() {
        assertContentEquals(
            intArrayOf(0xFFFFFF05.toInt()),
            Ne3ControlMessages.receivedBitmap(8, listOf(0, 2)),
        )
        assertContentEquals(
            intArrayOf(-1, 0xFFFFFFFD.toInt()),
            Ne3ControlMessages.receivedBitmap(40, (0 until 40).filter { it != 33 }),
        )
    }

    @Test fun `REQ is the img_number, type 3 and length 16`() {
        assertContentEquals(
            hex("2a00000000000000" + "03000000" + "10000000"),
            Ne3ControlMessages.req(42),
        )
    }

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
