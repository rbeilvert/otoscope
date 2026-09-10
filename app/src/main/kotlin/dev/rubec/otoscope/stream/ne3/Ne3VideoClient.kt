package dev.rubec.otoscope.stream.ne3

import android.graphics.Bitmap
import android.net.Network
import dev.rubec.otoscope.debug.FileLog as Log
import dev.rubec.otoscope.stream.JpegDecoder
import dev.rubec.otoscope.stream.SessionStats
import dev.rubec.otoscope.stream.bindOrTerminal
import dev.rubec.otoscope.stream.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * NE3 video-stream client (Bouffalo Lab BL602 VII protocol on UDP/8800).
 *
 * Follows the ne3-scope reference `client.py`, plus the loss recovery of the
 * vendor library (`libbl_vii_jni.so`). Message layouts are in
 * [Ne3ControlMessages].
 *  - Open the UDP socket, bind to the camera's network.
 *  - Send one null packet to `camera:1234` and a HELLO to `camera:8800`, and
 *    repeat the HELLO every [HELLO_RETRY_MS] until the first chunk arrives.
 *  - Receive packets with a short (25 ms) timeout.
 *    * On a complete frame: send ACK(img) + REQ(img+1) right away, then hand
 *      the scan to the decoder coroutine. The camera sends nothing new until
 *      that REQ arrives, so the receive loop never waits on a decode.
 *    * On a chunk of the frame we just completed (the camera hasn't seen our
 *      ACK yet): re-send the ACK + REQ, at most once per 25 ms.
 *    * On a chunk of a still-incomplete frame: send an empty status packet at
 *      most every 25 ms, as the reference does while chunks stream in.
 *  - Once no chunk has arrived for [PARTIAL_ACK_IDLE_MS], every 25 ms: with a
 *    frame in flight, send a partial ACK listing the chunks we have, so the
 *    camera re-sends the lost ones (without it, one lost chunk silences the
 *    camera for about a second); otherwise re-send the last ACK + REQ in case
 *    it was lost.
 *  - After [RESET_SILENCE_MS] without a packet: drop all frame state and go
 *    back to sending HELLO. A camera that stays silent is torn down by the
 *    ViewModel's stall watchdog.
 *  - Send a null packet every 5 s regardless (keepalive).
 *
 * The decoder coroutine prepends the SOI+DQT+SOF0+DHT+SOS prelude the camera
 * strips before transmission ([Ne3JpegHeader.build]), appends `FF D9` EOI (the
 * firmware doesn't emit one) and feeds the result to [JpegDecoder]. Its queue
 * is conflated: if decoding falls behind, only the newest frame is kept.
 */
internal class Ne3VideoClient(
    private val cameraIp: String,
    private val network: Network?,
    private val parser: Ne3SensorParser,
    private val videoPort: Int = 8800,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: DatagramSocket? = null
    private var runJob: Job? = null

    private val _frames = MutableSharedFlow<Bitmap>(replay = 0, extraBufferCapacity = 2)
    val frames: SharedFlow<Bitmap> = _frames.asSharedFlow()

    private val _stats = MutableStateFlow(SessionStats())
    val stats: StateFlow<SessionStats> = _stats.asStateFlow()

    private val _terminalError = MutableStateFlow<String?>(null)
    val terminalError: StateFlow<String?> = _terminalError.asStateFlow()

    /** Completed frames waiting to be decoded; newest wins. */
    private val decodeQueue = Channel<Ne3FrameAssembler.Outcome.Frame>(Channel.CONFLATED)
    private val counters = VideoCounters()

    fun start() {
        if (runJob != null) return
        scope.launch(Dispatchers.Default) { runDecoder() }
        runJob = scope.launch {
            try {
                runStream()
            } catch (e: Exception) {
                Log.e(TAG, "stream loop crashed", e)
                _stats.update { it.copy(lastError = "${e.javaClass.simpleName}: ${e.message}") }
            } finally {
                decodeQueue.close()
            }
        }
    }

    private suspend fun runDecoder() {
        var failures = 0L
        for (frame in decodeQueue) {
            val jpeg = Ne3JpegHeader.build(frame.qualityLevel, frame.width, frame.height) +
                frame.scan + EOI_MARKER
            val bmp = JpegDecoder.decode(jpeg)
            if (bmp != null) {
                val x = frame.accelX
                val y = frame.accelY
                if (x != null && y != null) {
                    parser.setRotationFromInlineAccel(x, y)
                }
                counters.decoded.incrementAndGet()
                _frames.tryEmit(bmp)
                _stats.update { it.copy(framesReceived = it.framesReceived + 1) }
            } else {
                counters.decodeFailed.incrementAndGet()
                _stats.update { it.copy(
                    framesDropped = it.framesDropped + 1,
                    lastError = "decode failed (scan=${frame.scan.size}B)",
                ) }
                if (++failures <= FAILED_DECODE_HEX_LIMIT) {
                    Log.w(TAG, "decode failed on scan[${frame.scan.size}B], head=${frame.scan.toHex(0, minOf(frame.scan.size, 24))}")
                }
            }
        }
    }

    private fun runStream() {
        val sock = DatagramSocket().also { socket = it }
        bindOrTerminal(sock, network, TAG)?.let {
            _terminalError.value = it
            return
        }
        sock.soTimeout = SOCKET_TIMEOUT_MS
        // Comfortably larger than any single camera datagram (~1.1 KB);
        // undersizing silently truncates JPEG chunks.
        sock.receiveBufferSize = 4 * 1024 * 1024

        val cameraAddr = InetAddress.getByName(cameraIp)
        val videoAddr = InetSocketAddress(cameraAddr, videoPort)
        val nullAddr = InetSocketAddress(cameraAddr, NULL_PKT_PORT)
        Log.i(
            TAG,
            "runStream: cameraIp=$cameraIp videoPort=$videoPort " +
                "network=${network != null} localPort=${sock.localPort}",
        )

        val assembler = Ne3FrameAssembler()
        val recvBuf = ByteArray(2048)
        val packet = DatagramPacket(recvBuf, recvBuf.size)
        var firstPacketLogged = false
        var firstFrameLogged = false
        var firstCtlMsgLogged = false
        val loggedOtherTypes = mutableSetOf<Int>()
        // Logs one line per Q change: a stable camera prints once.
        var lastReportedQ: Int? = null

        val startMs = System.currentTimeMillis()
        var lastRecvMs = startMs
        var lastChunkMs = 0L
        var lastNudgeMs = 0L
        var lastAckMs = 0L
        var lastStatusMs = 0L
        var lastNullMs = startMs
        var lastHelloMs = startMs
        var lastHelloLogMs = startMs
        var hellos = 0
        // False until the first chunk arrives, and again after a silence
        // reset; the HELLO is repeated while it's false.
        var streaming = false
        var stallLogged = false
        // The frame we're sending partial ACKs for.
        var repairImg = -1L
        var repairAcks = 0
        var repairStartMs = 0L
        var partialAcksLogged = 0
        var repairsLogged = 0
        var seenRestarts = 0L

        fun sendHello() {
            send(sock, videoAddr, Ne3ControlMessages.HELLO, "hello")
            hellos++
        }

        fun sendAckAndReq(imgNumber: Long, chunkCount: Int, now: Long) {
            val msgs = listOf(
                Ne3ControlMessages.ackComplete(imgNumber, chunkCount),
                Ne3ControlMessages.req(imgNumber + 1),
            )
            send(sock, videoAddr, Ne3ControlMessages.statusPacket(msgs), "ACK+REQ")
            lastAckMs = now
        }

        fun nudgeIfDue(now: Long) {
            if (now - lastNudgeMs > NUDGE_INTERVAL_MS) {
                send(sock, videoAddr, KEEPALIVE, "keepalive")
                lastNudgeMs = now
            }
        }

        // What the vendor's timer thread sends while the camera is quiet.
        fun sendStatusIfDue(now: Long) {
            if (now - lastStatusMs < STATUS_INTERVAL_MS) return
            val status = assembler.inFlightStatus()
            if (status != null) {
                // Chunks may still be in the air right after the last one.
                if (now - lastChunkMs < PARTIAL_ACK_IDLE_MS) return
                val dg = Ne3ControlMessages.statusPacket(
                    listOf(Ne3ControlMessages.ackPartial(status.imgNumber, status.bitmap)),
                )
                send(sock, videoAddr, dg, "partial ACK")
                counters.partialAcks++
                if (repairImg != status.imgNumber) {
                    repairImg = status.imgNumber
                    repairAcks = 0
                    repairStartMs = now
                }
                repairAcks++
                if (partialAcksLogged < PARTIAL_ACK_LOG_LIMIT) {
                    partialAcksLogged++
                    Log.i(
                        TAG,
                        "partial ACK img#${status.imgNumber} ${status.received}/${status.expected}, " +
                            "missing ${brief(status.missing)}: ${dg.toHex(0, dg.size)}",
                    )
                }
            } else if (assembler.lastCompleted >= 0) {
                // Stuck on the last completed frame: our ACK or REQ may be lost.
                sendAckAndReq(assembler.lastCompleted, assembler.lastCompletedChunks, now)
            } else {
                return
            }
            lastStatusMs = now
        }

        fun logStall(silentMs: Long) {
            val status = assembler.inFlightStatus()
            val state = if (status != null) {
                val acks = if (repairImg == status.imgNumber) repairAcks else 0
                "img#${status.imgNumber} has ${status.received}/${status.expected} chunks, " +
                    "missing ${brief(status.missing)}, $acks partial ACK(s) sent"
            } else {
                "nothing in flight, re-sending ACK+REQ"
            }
            Log.i(
                TAG,
                "stall: silent ${silentMs}ms; $state; lastCompleted=#${assembler.lastCompleted} " +
                    "floor=${assembler.cameraFloor}",
            )
        }

        sendNullPkt(sock, nullAddr)
        sendHello()

        while (scope.isActive) {
            packet.length = recvBuf.size
            try {
                sock.receive(packet)
            } catch (_: SocketTimeoutException) {
                val now = System.currentTimeMillis()
                val silentMs = now - lastRecvMs
                if (streaming && silentMs >= RESET_SILENCE_MS) {
                    Log.i(TAG, "silent for ${silentMs}ms: dropping frame state, re-sending hello every ${HELLO_RETRY_MS}ms")
                    assembler.reset()
                    streaming = false
                    repairImg = -1L
                    lastHelloMs = 0L
                    lastHelloLogMs = now
                }
                if (streaming) {
                    if (!stallLogged && silentMs >= STALL_LOG_MS) {
                        stallLogged = true
                        counters.stalls++
                        logStall(silentMs)
                    }
                    sendStatusIfDue(now)
                } else if (now - lastHelloMs >= HELLO_RETRY_MS) {
                    sendHello()
                    lastHelloMs = now
                    if (now - lastHelloLogMs >= HELLO_LOG_INTERVAL_MS) {
                        Log.i(TAG, "no video for ${silentMs}ms, still sending hello")
                        lastHelloLogMs = now
                    }
                }
                counters.reportIfDue()
                continue
            } catch (e: Exception) {
                _stats.update { it.copy(lastError = e.message) }
                Log.w(TAG, "recv: ${e.message}")
                continue
            }

            val len = packet.length
            val now = System.currentTimeMillis()
            if (stallLogged) {
                stallLogged = false
                Log.i(TAG, "resumed after ${now - lastRecvMs}ms: ${Ne3FrameAssembler.describe(recvBuf, len)}")
            }
            lastRecvMs = now
            counters.packets++
            _stats.update {
                it.copy(
                    packetsReceived = it.packetsReceived + 1,
                    bytesReceived = it.bytesReceived + len,
                )
            }

            if (!firstPacketLogged) {
                firstPacketLogged = true
                Log.i(TAG, "first packet after $hellos hello(s), $len bytes: ${recvBuf.toHex(0, minOf(len, 48))}")
            }

            val outcome = assembler.feed(recvBuf, len)
            if (assembler.restarts != seenRestarts) {
                seenRestarts = assembler.restarts
                counters.restarts++
                repairImg = -1L
                Log.i(TAG, "camera restarted its frame counter: ${Ne3FrameAssembler.describe(recvBuf, len)}")
            }

            when (outcome) {
                is Ne3FrameAssembler.Outcome.Frame -> {
                    streaming = true
                    lastChunkMs = now
                    // ACK first: the camera idles until it gets the REQ.
                    sendAckAndReq(outcome.imgNumber, outcome.chunkCount, now)
                    counters.frames++
                    if (outcome.imgNumber == repairImg) {
                        counters.resent++
                        counters.repaired++
                        if (repairsLogged < REPAIR_LOG_LIMIT) {
                            repairsLogged++
                            Log.i(TAG, "img#${outcome.imgNumber} repaired after $repairAcks partial ACK(s), ${now - repairStartMs}ms")
                        }
                        repairImg = -1L
                    }
                    decodeQueue.trySend(outcome)
                    if (!firstFrameLogged) {
                        firstFrameLogged = true
                        lastReportedQ = outcome.qualityLevel
                        Log.i(
                            TAG,
                            "first complete frame: cameraQ=${outcome.qualityLevel} " +
                                "${outcome.width}x${outcome.height} scan=${outcome.scan.size}B " +
                                "chunks=${outcome.chunkCount} img#${outcome.imgNumber} " +
                                "accel=(${outcome.accelX},${outcome.accelY})",
                        )
                    } else if (outcome.qualityLevel != lastReportedQ) {
                        Log.i(TAG, "cameraQ transition: $lastReportedQ -> ${outcome.qualityLevel} (${outcome.width}x${outcome.height})")
                        lastReportedQ = outcome.qualityLevel
                    }
                }
                is Ne3FrameAssembler.Outcome.Duplicate -> {
                    counters.duplicates++
                    if (now - lastAckMs > NUDGE_INTERVAL_MS) {
                        sendAckAndReq(outcome.imgNumber, assembler.lastCompletedChunks, now)
                    }
                }
                Ne3FrameAssembler.Outcome.Building -> {
                    streaming = true
                    lastChunkMs = now
                    // Anything arriving after a partial ACK is a re-send.
                    if (assembler.inFlightImg == repairImg) counters.resent++
                    nudgeIfDue(now)
                }
                Ne3FrameAssembler.Outcome.Dropped -> {
                    streaming = true
                    lastChunkMs = now
                    counters.drops++
                    _stats.update { it.copy(framesDropped = it.framesDropped + 1) }
                    nudgeIfDue(now)
                }
                is Ne3FrameAssembler.Outcome.CtlMsg -> {
                    counters.other++
                    if (!firstCtlMsgLogged) {
                        firstCtlMsgLogged = true
                        // Camera firmware we've tested doesn't volunteer
                        // ctlmsg packets; the first-arrival hex dump is kept
                        // so a future firmware revision that does can be
                        // decoded from captured logs.
                        Log.i(TAG, "first ctlmsg seq=${outcome.seq} payload[${outcome.payload.size}B]=${outcome.payload.toHex(0, minOf(outcome.payload.size, 48))}")
                    }
                    sendStatusIfDue(now)
                }
                is Ne3FrameAssembler.Outcome.Other -> {
                    counters.other++
                    // msg_type 2 = ack, 8 = queryinfo-resp. Log once per type
                    // so unknown payloads surface for later decoding without
                    // a chatty ACK stream flooding the log.
                    if (loggedOtherTypes.add(outcome.msgType)) {
                        Log.i(TAG, "msg_type=${outcome.msgType} payload[${outcome.payload.size}B]=${outcome.payload.toHex(0, minOf(outcome.payload.size, 32))}")
                    }
                    sendStatusIfDue(now)
                }
                Ne3FrameAssembler.Outcome.Invalid -> {
                    counters.invalid++
                    sendStatusIfDue(now)
                }
            }

            if (now - lastNullMs > NULL_PKT_INTERVAL_MS) {
                sendNullPkt(sock, nullAddr)
                lastNullMs = now
            }

            counters.reportIfDue()
        }
    }

    private fun send(sock: DatagramSocket, dest: InetSocketAddress, dg: ByteArray, what: String) {
        runCatching {
            sock.send(DatagramPacket(dg, dg.size, dest))
        }.onFailure { Log.w(TAG, "$what send failed: ${it.message}") }
    }

    /** Fire-and-forget zero-length UDP packet to [dest]. The reference
     *  client sends one at startup and every 5 s; purpose is unclear but
     *  consistently preserved across cameras we've tested against. */
    private fun sendNullPkt(sock: DatagramSocket, dest: InetSocketAddress) {
        send(sock, dest, ByteArray(0), "null-pkt")
    }

    /** Rolling tally of one [REPORT_INTERVAL_MS] window. [reportIfDue]
     *  flushes a summary log line and resets the fields in one step. The
     *  plain fields belong to the receive loop; the atomics are bumped by the
     *  decoder coroutine. `frames` counts assembled frames, `decoded` the
     *  ones that reached the screen. `resent` counts chunks that arrived for
     *  a frame after we sent it a partial ACK, `repaired` the frames those
     *  chunks completed. */
    private class VideoCounters {
        var packets = 0L
        var frames = 0L
        var drops = 0L
        var duplicates = 0L
        var stalls = 0L
        var partialAcks = 0L
        var resent = 0L
        var repaired = 0L
        var restarts = 0L
        var invalid = 0L
        var other = 0L
        val decoded = AtomicLong()
        val decodeFailed = AtomicLong()
        private var windowStartMs = System.currentTimeMillis()

        fun reportIfDue() {
            val now = System.currentTimeMillis()
            val elapsed = now - windowStartMs
            if (elapsed < REPORT_INTERVAL_MS) return
            val shown = decoded.getAndSet(0)
            Log.i(
                TAG,
                ("video: ${packets}pkt (%.1f pkt/s), ${frames}frame (%.1f fps), ${shown}decoded (%.1f fps), " +
                    "decodeFailed=${decodeFailed.getAndSet(0)}, drops=$drops, dup=$duplicates, " +
                    "stalls=$stalls, partialAcks=$partialAcks, resent=$resent, repaired=$repaired, " +
                    "restarts=$restarts, invalid=$invalid, other=$other").format(
                    packets * 1000.0 / elapsed, frames * 1000.0 / elapsed, shown * 1000.0 / elapsed,
                ),
            )
            packets = 0; frames = 0; drops = 0; duplicates = 0; stalls = 0
            partialAcks = 0; resent = 0; repaired = 0; restarts = 0; invalid = 0; other = 0
            windowStartMs = now
        }
    }

    fun close() {
        runJob?.cancel()
        runJob = null
        runCatching { socket?.close() }
        socket = null
        scope.cancel()
    }

    companion object {
        private const val TAG = "Ne3VideoClient"

        /** Secondary port the null keepalive packet is sent to. */
        private const val NULL_PKT_PORT: Int = 1234

        /** Short recv timeout — the main loop uses the timeout path to drive
         *  status packets, retransmits and keepalives. */
        private const val SOCKET_TIMEOUT_MS: Int = 25

        /** Minimum interval between keepalives while chunks stream in, and
         *  between ACK re-sends for chunks of an already completed frame. */
        private const val NUDGE_INTERVAL_MS: Long = 25

        /** Cadence of status packets (partial ACK, or ACK + REQ re-send)
         *  while the camera is quiet. The vendor library uses 25 ms. */
        private const val STATUS_INTERVAL_MS: Long = 25

        /** Quiet time after the last chunk before the in-flight frame is
         *  reported as partial, so chunks still on their way aren't asked
         *  for again. The vendor library uses 20 ms. */
        private const val PARTIAL_ACK_IDLE_MS: Long = 20

        /** HELLO cadence until the first chunk arrives, at start and after a
         *  silence reset. The vendor library uses ~100 ms. */
        private const val HELLO_RETRY_MS: Long = 100

        /** Cadence of the "still sending hello" log line. */
        private const val HELLO_LOG_INTERVAL_MS: Long = 1_000

        /** Silence after which all frame state is dropped and HELLO resumes.
         *  The vendor library uses 2 s. */
        private const val RESET_SILENCE_MS: Long = 2_000

        /** Silence that gets one "stall" line in the debug log. Normal
         *  frame gaps are under 100 ms. */
        private const val STALL_LOG_MS: Long = 250

        /** Null keepalive-packet cadence. */
        private const val NULL_PKT_INTERVAL_MS: Long = 5_000

        /** Summary-log cadence for [VideoCounters]. */
        private const val REPORT_INTERVAL_MS: Long = 5_000L

        /** Cap on per-session "failed decode" hex dumps. */
        private const val FAILED_DECODE_HEX_LIMIT: Long = 3L

        /** Cap on per-session partial-ACK hex dumps, so the wire bytes can be
         *  checked from a field log. */
        private const val PARTIAL_ACK_LOG_LIMIT: Int = 3

        /** Cap on per-session "repaired" log lines. */
        private const val REPAIR_LOG_LIMIT: Int = 3

        /** Empty status packet sent while chunks stream in. */
        private val KEEPALIVE: ByteArray = Ne3ControlMessages.statusPacket(emptyList())

        /** JPEG end-of-image marker. The camera doesn't emit one; appending
         *  it ourselves lets the decoder finalise cleanly. */
        private val EOI_MARKER: ByteArray = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

        /** Missing-chunk list for the log, cut after the first few. */
        private fun brief(chunks: List<Int>): String =
            if (chunks.size <= 8) chunks.toString()
            else chunks.take(8).joinToString(", ", "[", ", … ${chunks.size} total]")
    }
}
