package com.dobby.control

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * ZeroTech Dobby RTP/H.264 receiver, Android 16 low-latency MediaCodec decoder,
 * live Photo Snapshot (PixelCopy), and MP4 Video Recording (MediaMuxer).
 */
class VideoView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    var wifi: Network? = null
    @Volatile var packetCount = 0
    @Volatile var decodedFrames = 0
    @Volatile var isRecording = false
        private set
    @Volatile private var running = false
    @Volatile private var surfaceReady = false

    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private var codec: MediaCodec? = null
    private var configured = false
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var videoWidth = 1280
    private var videoHeight = 720
    private var inFu = false
    private var errLogged = 0

    // MP4 Recorder state
    private var muxer: MediaMuxer? = null
    private var muxTrack = -1
    private var recFile: File? = null
    private var waitingForKeyFrame = true
    private var recStartUs = 0L
    private var lastRecPtsUs = -1L
    private var recordedFrames = 0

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
        stopRecording()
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
        stopRecording()
        releaseCodec()
    }

    /** Captures the current live video frame into a Bitmap (Android 7–16). */
    fun capturePhoto(onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 24 || !surfaceReady || width <= 0 || height <= 0) {
            onResult(null)
            return
        }
        val surface = holder.surface
        if (surface == null || !surface.isValid) {
            onResult(null)
            return
        }
        try {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(
                this,
                bmp,
                PixelCopy.OnPixelCopyFinishedListener { res ->
                    if (res == PixelCopy.SUCCESS) {
                        onResult(bmp)
                    } else {
                        bmp.recycle()
                        onResult(null)
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (_: Exception) {
            onResult(null)
        }
    }

    /** Starts recording the raw H.264 stream to a local MP4 file. */
    fun startRecording(file: File): Boolean {
        synchronized(codecLock) {
            if (isRecording) return false
            val s = sps ?: return false
            val p = pps ?: return false
            return try {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight)
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(START + s))
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(START + p))
                val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val track = m.addTrack(fmt)
                m.start()
                muxer = m
                muxTrack = track
                recFile = file
                waitingForKeyFrame = true
                recStartUs = 0L
                lastRecPtsUs = -1L
                recordedFrames = 0
                isRecording = true
                Logger.log("REC started (${videoWidth}x${videoHeight})")
                true
            } catch (e: Exception) {
                Logger.log("REC start ERROR: ${e.message}")
                false
            }
        }
    }

    /** Stops recording and returns the completed MP4 file (or null if no frames). */
    fun stopRecording(): File? {
        synchronized(codecLock) {
            if (!isRecording) return null
            isRecording = false
            val f = recFile
            val frames = recordedFrames
            try {
                if (frames > 0) muxer?.stop()
            } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxTrack = -1
            recFile = null
            Logger.log("REC stopped ($frames frames)")
            return if (frames > 0) f else {
                try { f?.delete() } catch (_: Exception) {}
                null
            }
        }
    }

    private fun writeMuxerLocked(nal: ByteArray, isKey: Boolean) {
        val m = muxer ?: return
        if (muxTrack < 0) return
        if (waitingForKeyFrame) {
            if (!isKey) return
            waitingForKeyFrame = false
            recStartUs = System.nanoTime() / 1000L
        }
        try {
            val data = START + nal
            val nowUs = System.nanoTime() / 1000L
            var ptsUs = nowUs - recStartUs
            if (ptsUs <= lastRecPtsUs) ptsUs = lastRecPtsUs + 33_333L
            lastRecPtsUs = ptsUs

            val info = MediaCodec.BufferInfo()
            info.offset = 0
            info.size = data.size
            info.presentationTimeUs = ptsUs
            info.flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            m.writeSampleData(muxTrack, ByteBuffer.wrap(data), info)
            recordedFrames++
        } catch (e: Exception) {
            Logger.log("REC write ERROR: ${e.message}")
        }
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
        stopRecording()
        releaseCodec()
    }

    private fun handleRtp(data: ByteArray, rawLen: Int) {
        if (rawLen < 13) return

        var len = rawLen
        if (data[0].toInt() and 0x20 != 0) {
            val pad = data[rawLen - 1].toInt() and 0xFF
            if (pad in 1 until (rawLen - 12)) len -= pad
        }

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
            nalType == 28 -> {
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
            nalType == 24 -> {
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
            if (isRecording && (type == 5 || type == 1)) {
                writeMuxerLocked(nal, type == 5)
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
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight)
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
            Logger.log("MediaCodec configured OK")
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
                        if (decodedFrames == 0) Logger.log("Video DECODING OK")
                        decodedFrames++
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = c.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) {
                            videoWidth = outFmt.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                            videoHeight = outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        Logger.log("Video format: ${videoWidth}x${videoHeight}")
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

object VideoState {
    @Volatile var lastPktMs = 0L
}
