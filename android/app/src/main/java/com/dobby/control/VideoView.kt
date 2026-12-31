package com.dobby.control

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Network
import android.os.Build
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * ZeroTech Dobby RTP/H.264 receiver & Android 16 low-latency MediaCodec decoder.
 */
class VideoView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    var wifi: Network? = null
    @Volatile var packetCount = 0
    @Volatile var decodedFrames = 0
    @Volatile private var running = false
    @Volatile private var surfaceReady = false

    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private var codec: MediaCodec? = null
    private var configured = false
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var inFu = false
    private var errLogged = 0

    private val codecLock = Any()
    private val START = byteArrayOf(0, 0, 0, 1)
    private val fu = ByteArrayOutputStream()

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        surfaceReady = true
        Logger.log("Video surface ready")
        synchronized(codecLock) {
            if (!configured && sps != null && pps != null) {
                tryConfigureLocked()
            }
        }
    }

    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
        surfaceReady = true
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        surfaceReady = false
        releaseCodec()
    }

    fun start() {
        if (running) return
        running = true
        synchronized(codecLock) {
            configured = false
            sps = null
            pps = null
            decodedFrames = 0
            errLogged = 0
        }
        thread = Thread { runLoop() }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        releaseCodec()
    }

    private fun releaseCodec() {
        synchronized(codecLock) {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            codec = null
            configured = false
        }
    }

    private fun runLoop() {
        val sock: DatagramSocket
        try {
            sock = DatagramSocket(null)
            sock.reuseAddress = true
            sock.receiveBufferSize = 262144
            wifi?.bindSocket(sock)
            sock.bind(InetSocketAddress(DroneLink.RTP_PORT))
            sock.soTimeout = 1000
            socket = sock
        } catch (e: Exception) {
            Logger.log("Video socket ERROR (${DroneLink.RTP_PORT}): ${e.message}")
            return
        }
        Logger.log("Video socket listening on ${sock.localPort}")

        val buf = ByteArray(65535)
        val pkt = DatagramPacket(buf, buf.size)
        while (running && !Thread.interrupted()) {
            try {
                pkt.length = buf.size
                sock.receive(pkt)
                packetCount++
                VideoState.lastPktMs = System.currentTimeMillis()
                if (packetCount <= 3) {
                    Logger.log("RX video ${pkt.length}B  ${Logger.hex(buf, minOf(pkt.length, 14))}")
                }
                handleRtp(buf, pkt.length)
            } catch (_: java.net.SocketTimeoutException) {
            } catch (_: Exception) {
                if (running) Logger.log("Video RX loop ended")
                break
            }
        }
        try { sock.close() } catch (_: Exception) {}
        releaseCodec()
    }

    private fun handleRtp(data: ByteArray, rawLen: Int) {
        if (rawLen < 13) return

        // Handle optional RTP padding bit (0x20)
        var len = rawLen
        if (data[0].toInt() and 0x20 != 0) {
            val pad = data[rawLen - 1].toInt() and 0xFF
            if (pad in 1 until (rawLen - 12)) len -= pad
        }

        // Skip RTP fixed header (12B) + CSRC + optional Header Extension (0x10)
        var p = 12 + (data[0].toInt() and 0x0F) * 4
        if (data[0].toInt() and 0x10 != 0) {
            if (p + 4 > len) return
            val words = ((data[p + 2].toInt() and 0xFF) shl 8) or (data[p + 3].toInt() and 0xFF)
            p += 4 + words * 4
        }
        if (p >= len) return

        val nalType = data[p].toInt() and 0x1F
        when {
            nalType in 1..23 -> {
                inFu = false
                emit(data.copyOfRange(p, len))
            }
            nalType == 28 -> { // FU-A fragmentation
                if (p + 2 > len) return
                val fuHeader = data[p + 1].toInt()
                val startBit = (fuHeader and 0x80) != 0
                val endBit = (fuHeader and 0x40) != 0
                val origType = fuHeader and 0x1F

                if (startBit) {
                    fu.reset()
                    val nalHeader = (data[p].toInt() and 0xE0) or origType
                    fu.write(nalHeader)
                    inFu = true
                }
                if (!inFu) return

                val payloadLen = len - (p + 2)
                if (payloadLen > 0 && fu.size() + payloadLen < 512_000) {
                    fu.write(data, p + 2, payloadLen)
                } else if (fu.size() + payloadLen >= 512_000) {
                    fu.reset()
                    inFu = false
                    return
                }
                if (endBit) {
                    val complete = fu.toByteArray()
                    fu.reset()
                    inFu = false
                    emit(complete)
                }
            }
            nalType == 24 -> { // STAP-A aggregation
                inFu = false
                var i = p + 1
                while (i + 2 <= len) {
                    val size = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                    i += 2
                    if (i + size > len) break
                    emit(data.copyOfRange(i, i + size))
                    i += size
                }
            }
        }
    }

    /** nal = raw NAL unit (without start code). Also splits embedded Annex-B start codes. */
    private fun emit(nal: ByteArray) {
        if (nal.isEmpty()) return
        val z = 0.toByte()
        for (i in 1 until nal.size - 2) {
            if (nal[i] == z && nal[i + 1] == z && nal[i + 2] == 1.toByte()) {
                val end = if (nal[i - 1] == z) i - 1 else i
                emit(nal.copyOfRange(0, end))
                emit(nal.copyOfRange(i + 3, nal.size))
                return
            }
        }

        val type = nal[0].toInt() and 0x1F
        synchronized(codecLock) {
            when (type) {
                7 -> {
                    val changed = sps == null || !sps!!.contentEquals(nal)
                    sps = nal
                    if (changed) Logger.log("SPS received (${nal.size}B)")
                    if (!configured) tryConfigureLocked()
                }
                8 -> {
                    val changed = pps == null || !pps!!.contentEquals(nal)
                    pps = nal
                    if (changed) Logger.log("PPS received (${nal.size}B)")
                    if (!configured) tryConfigureLocked()
                }
            }
            if (!configured) return
            val flags = if (type == 7 || type == 8) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
            feedLocked(START + nal, flags)
        }
    }

    private fun tryConfigureLocked() {
        if (configured || !surfaceReady) return
        val surface = holder.surface
        if (surface == null || !surface.isValid) return
        val s = sps ?: return
        val p = pps ?: return

        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(START + s))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(START + p))
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144)
            if (Build.VERSION.SDK_INT >= 30) {
                fmt.setInteger("low-latency", 1)
            }
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(fmt, surface, null, 0)
            c.start()
            codec = c
            configured = true
            Logger.log("MediaCodec configured OK (1280x720)")
        } catch (e: Exception) {
            if (errLogged < 3) {
                errLogged++
                Logger.log("MediaCodec configure ERROR: ${e.message}")
            }
        }
    }

    private fun feedLocked(au: ByteArray, flags: Int) {
        val c = codec ?: return
        try {
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val ib: ByteBuffer? = if (Build.VERSION.SDK_INT >= 21) {
                    c.getInputBuffer(inIdx)
                } else {
                    @Suppress("DEPRECATION")
                    c.inputBuffers[inIdx]
                }
                if (ib != null && au.size <= ib.capacity()) {
                    ib.clear()
                    ib.put(au)
                    c.queueInputBuffer(inIdx, 0, au.size, System.nanoTime() / 1000, flags)
                } else {
                    c.queueInputBuffer(inIdx, 0, 0, 0, 0)
                }
            }

            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = c.dequeueOutputBuffer(info, 0)
                when {
                    outIdx >= 0 -> {
                        c.releaseOutputBuffer(outIdx, true)
                        if (decodedFrames == 0) Logger.log("Video DECODING OK (first frame rendered!)")
                        decodedFrames++
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Logger.log("Video output format: ${c.outputFormat}")
                    }
                    else -> break
                }
            }
        } catch (e: Exception) {
            if (errLogged < 5) {
                errLogged++
                Logger.log("Video decode ERROR: ${e.message}")
            }
        }
    }
}

/** Shared state: last video packet timestamp */
object VideoState {
    @Volatile var lastPktMs = 0L
}
