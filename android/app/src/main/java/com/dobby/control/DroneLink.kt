package com.dobby.control

import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * ZeroTech Dobby UDP Link (DoFun-style, Android 16 compatible).
 */
class DroneLink(private val wifi: Network?) {

    companion object {
        const val DRONE_IP = "192.168.1.1"
        const val PORT_CONTROL = 7088
        const val LOCAL_PORT = 8000
        const val RTP_PORT = 7078
    }

    @Volatile var roll = Protocol.NEUTRAL
    @Volatile var pitch = Protocol.NEUTRAL
    @Volatile var throttle = Protocol.NEUTRAL
    @Volatile var yaw = Protocol.NEUTRAL
    @Volatile var armed = false
    @Volatile var video = true   // Auto-start video like DoFun

    // Telemetry & Status
    @Volatile var lastRxMs = 0L
    @Volatile var rxCount = 0
    @Volatile var maxRx = 0
    @Volatile var rtpAcks = 0
    @Volatile var cameraReplies = 0
    @Volatile var batteryPct = -1
    @Volatile var batteryVolts = 0.0
    @Volatile var altitudeM = 0.0
    @Volatile var motorsOn = false
    @Volatile var stateText = ""
    @Volatile var batteryText = ""

    private var lastBatt = -1
    private var groupedLogged = 0
    private var unknownLogged = 0
    private var e1Logged = 0
    private var lastFly = -1
    private var lastMotor = -1
    private var lastWarn = -1L

    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    private var rxThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var lastRtpAckMs = 0L
    @Volatile private var takeoffBurst = 0
    @Volatile private var landBurst = 0

    private var seq = 0
    private var counter = 0
    private var rtpReqLogged = 0
    private var lastStickLogMs = 0L
    private val pending = ArrayList<ByteArray>()
    private val seen = HashMap<Int, Int>()
    private lateinit var addr: InetAddress

    @Synchronized private fun nextSeq(): Int {
        seq = (seq + 1) and 0xFFFF
        return seq
    }

    @Synchronized private fun enqueue(p: ByteArray) {
        pending.add(p)
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread { loop() }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        socket?.close()
    }

    fun setNeutral() {
        roll = Protocol.NEUTRAL
        pitch = Protocol.NEUTRAL
        throttle = Protocol.NEUTRAL
        yaw = Protocol.NEUTRAL
    }

    fun takeoff() {
        armed = true
        landBurst = 0
        takeoffBurst = 5
        Logger.log("TX TAKEOFF (x5)  ${Logger.hex(Protocol.takeoffPacket())}")
    }

    fun land() {
        takeoffBurst = 0
        setNeutral()
        landBurst = 3
        Logger.log("TX LAND (x3)")
    }

    fun restartVideo() {
        lastRtpAckMs = 0L
        rtpReqLogged = 0
        video = true
        Logger.log("Video restart requested")
    }

    fun testFlight(cmdId: Int) {
        val p = Protocol.moduleCmd(0x7D, cmdId, nextSeq())
        enqueue(p)
        Logger.log("TX test 7D/${String.format("%02x", cmdId)}  ${Logger.hex(p)}")
    }

    private fun loop() {
        try {
            addr = InetAddress.getByName(DRONE_IP)
            val s = DatagramSocket(null)
            s.reuseAddress = true
            wifi?.bindSocket(s)
            s.bind(InetSocketAddress(LOCAL_PORT))
            socket = s
        } catch (e: Exception) {
            try {
                val s = DatagramSocket()
                wifi?.bindSocket(s)
                socket = s
            } catch (_: Exception) {
                Logger.log("Socket init failed")
                return
            }
        }
        Logger.log("Command socket ready (local port ${socket?.localPort})")

        rxThread = Thread { receiveLoop() }.apply { isDaemon = true; start() }

        var lastHb = 0L
        var lastRtp = 0L

        while (running && !Thread.interrupted()) {
            val now = System.currentTimeMillis()
            counter = (counter + 1) and 0xFFFF

            val pkt = if (armed) {
                Protocol.rc(roll, pitch, throttle, yaw, counter)
            } else {
                Protocol.rc(Protocol.NEUTRAL, Protocol.NEUTRAL, Protocol.NEUTRAL, Protocol.NEUTRAL, counter)
            }
            send(pkt, PORT_CONTROL)

            if (armed && (roll != Protocol.NEUTRAL || pitch != Protocol.NEUTRAL ||
                        throttle != Protocol.NEUTRAL || yaw != Protocol.NEUTRAL) &&
                now - lastStickLogMs >= 1000
            ) {
                lastStickLogMs = now
                Logger.log("RC R=$roll P=$pitch T=$throttle Y=$yaw")
            }

            if (takeoffBurst > 0) {
                takeoffBurst--
                send(Protocol.takeoffPacket(), PORT_CONTROL)
            }
            if (landBurst > 0) {
                landBurst--
                send(Protocol.landPacket(nextSeq()), PORT_CONTROL)
            }

            if (now - lastHb >= 1000) {
                val local = now + java.util.TimeZone.getDefault().getOffset(now)
                send(Protocol.timeSync(nextSeq(), local), PORT_CONTROL)
                send(Protocol.HEARTBEAT, PORT_CONTROL)
                send(Protocol.appTypeVersion(nextSeq()), PORT_CONTROL)
                if (lastHb == 0L) Logger.log("TX appTypeVersion sent")
                lastHb = now
            }

            val videoAlive = (now - VideoState.lastPktMs) < 2000
            val waitingAfterAck = (now - lastRtpAckMs) < 4000
            if (video && rxCount > 0 && !videoAlive && !waitingAfterAck && now - lastRtp >= 1000) {
                val p = Protocol.startRtp(RTP_PORT, nextSeq())
                send(p, PORT_CONTROL)
                lastRtp = now
                if (rtpReqLogged < 5) {
                    rtpReqLogged++
                    Logger.log("TX start-RTP  ${Logger.hex(p)}")
                }
            }

            synchronized(this) {
                while (pending.isNotEmpty()) send(pending.removeAt(0), PORT_CONTROL)
            }

            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                break
            }
        }
        socket?.close()
    }

    private fun receiveLoop() {
        val s = socket ?: return
        val buf = ByteArray(4096)
        val pkt = DatagramPacket(buf, buf.size)
        try { s.soTimeout = 1000 } catch (_: Exception) {}

        while (running && !Thread.interrupted()) {
            try {
                pkt.length = buf.size
                s.receive(pkt)
                val n = pkt.length
                lastRxMs = System.currentTimeMillis()
                rxCount++
                if (n > maxRx) maxRx = n

                var off = 0
                var count = 0
                while (off + 4 <= n) {
                    if ((buf[off].toInt() and 0xFF) != 0x0A) { off++; continue }
                    val len = buf[off + 1].toInt() and 0xFF
                    if (len < 4 || off + len > n) { off++; continue }
                    dispatch(buf.copyOfRange(off, off + len))
                    off += len
                    count++
                }
                if (count > 1 && groupedLogged < 3) {
                    groupedLogged++
                    Logger.log("Grouped datagram: $count packets in ${n}B")
                }
                if (count == 0 && unknownLogged < 3) {
                    unknownLogged++
                    Logger.log("RX ?? ${n}B  ${Logger.hex(buf, minOf(n, 16))}")
                }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun dispatch(p: ByteArray) {
        val n = p.size
        val mod = p[2].toInt() and 0xFF
        val cmd = p[3].toInt() and 0xFF
        when (mod) {
            0x48 -> { onDroneState(p, n); return }
            0x01 -> { onFlightData(p, n); return }
            0xE1 -> {
                cameraReplies++
                if (e1Logged < 10) {
                    e1Logged++
                    Logger.log("RX cam e1/${String.format("%02x", cmd)} ${n}B  ${Logger.hex(p, minOf(n, 16))}")
                }
                if (cmd == 0x01 && n >= 7) onRtpAck(p[6].toInt() and 0xFF)
                return
            }
            0x51 -> cameraReplies++
        }
        val key = (mod shl 8) or cmd
        val c = seen[key] ?: 0
        if (c < 2) {
            seen[key] = c + 1
            Logger.log("RX ${String.format("%02x/%02x", mod, cmd)} ${n}B  ${Logger.hex(p, minOf(n, 20))}")
        }
    }

    private fun onFlightData(p: ByteArray, n: Int) {
        if (n < 77) return
        val batt = p[52].toInt() and 0xFF
        val vRaw = (p[69].toInt() and 0xFF) or ((p[70].toInt() and 0xFF) shl 8)
        val hRaw = (p[47].toInt() and 0xFF) or (p[48].toInt() shl 8)

        val volts = when {
            vRaw > 3000 -> vRaw / 1000.0
            vRaw in 1000..2000 -> vRaw / 200.0
            else -> vRaw / 100.0
        }
        val h = if (hRaw >= 20000) (hRaw - 20000) / 100.0 else hRaw / 10.0

        batteryPct = batt
        batteryVolts = volts
        altitudeM = h
        batteryText = String.format("BAT %d%% (%.2fV)  ALT %.1fm", batt, volts, h)

        if (lastBatt < 0 || kotlin.math.abs(batt - lastBatt) >= 5) {
            Logger.log("Battery: $batt% (${String.format("%.2f", volts)}V, raw=$vRaw)")
            lastBatt = batt
        }
    }

    private fun onDroneState(b: ByteArray, n: Int) {
        if (n < 29) return
        val motor = b[3].toInt() and 0xFF
        val fly = b[4].toInt() and 0xFF
        val loc = b[5].toInt() and 0xFF
        val w = (b[25].toLong() and 0xFF) or
                ((b[26].toLong() and 0xFF) shl 8) or
                ((b[27].toLong() and 0xFF) shl 16) or
                ((b[28].toLong() and 0xFF) shl 24)

        motorsOn = motor != 0
        if (fly != lastFly || motor != lastMotor) {
            Logger.log("STATE: ${Warnings.flyName(fly)}, motors=${if (motorsOn) "ON" else "OFF"}, pos=0x${String.format("%02x", loc)}")
            lastFly = fly
            lastMotor = motor
        }
        val alerts = Warnings.describe(w)
        if (w != lastWarn) {
            Logger.log(if (alerts.isEmpty()) "Alerts: none" else "ALERT: ${alerts.joinToString(" | ")}")
            lastWarn = w
        }
        stateText = Warnings.flyName(fly) + if (alerts.isEmpty()) "" else " ⚠ " + alerts.joinToString(" | ")
    }

    private fun onRtpAck(status: Int) {
        if (status == 1) {
            rtpAcks++
            lastRtpAckMs = System.currentTimeMillis()
            enqueue(Protocol.moduleCmd(0xE1, 0x04, nextSeq()))
            enqueue(Protocol.moduleCmd(0xE1, 0x11, nextSeq()))
            enqueue(Protocol.moduleCmd(0xE1, 0x03, nextSeq()))
            if (rtpAcks <= 3) Logger.log("start-RTP ACCEPTED -> sent E1/04, E1/11, E1/03")
        } else if (rtpAcks < 3) {
            Logger.log("start-RTP REFUSED, code=$status")
        }
    }

    private fun send(data: ByteArray, port: Int) {
        try {
            socket?.send(DatagramPacket(data, data.size, addr, port))
        } catch (_: Exception) {}
    }
}
