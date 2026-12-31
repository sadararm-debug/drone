package com.dobby.control

import android.app.Activity
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var videoView: VideoView
    private lateinit var stickLeft: JoystickView
    private lateinit var stickRight: JoystickView
    private lateinit var txtStatus: TextView
    private lateinit var txtLog: TextView
    private lateinit var btnTakeoff: Button
    private lateinit var btnLand: Button
    private lateinit var btnCam: Button
    private lateinit var btnSpeed: Button
    private lateinit var swArm: Switch

    private var link: DroneLink? = null
    private var wifi: Network? = null
    private var camOn = true
    private var fastMode = false   // Default SLOW (indoor-safe) like DoFun

    private val NEUTRAL = Protocol.NEUTRAL
    private val DEADZONE = 0.06f

    private fun currentRange(): Int = if (fastMode) 480 else 280

    private fun applyDeadzone(v: Float): Float {
        return if (kotlin.math.abs(v) < DEADZONE) 0f else v
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val dir = try {
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
        } catch (_: Exception) { null } ?: getExternalFilesDir(null)
        Logger.init(dir)
        Logger.log("App started. Log: ${Logger.filePath}")

        videoView = findViewById(R.id.videoView)
        stickLeft = findViewById(R.id.stickLeft)
        stickRight = findViewById(R.id.stickRight)
        txtStatus = findViewById(R.id.txtStatus)
        txtLog = findViewById(R.id.txtLog)
        btnTakeoff = findViewById(R.id.btnTakeoff)
        btnLand = findViewById(R.id.btnLand)
        btnCam = findViewById(R.id.btnCam)
        btnSpeed = findViewById(R.id.btnSpeed)
        swArm = findViewById(R.id.swArm)
        val btnStop = findViewById<Button>(R.id.btnStop)
        val btnLog = findViewById<Button>(R.id.btnLog)

        // Left Joystick: Yaw (X) + Throttle (Y)
        stickLeft.onMove = { x, y ->
            val r = currentRange()
            val dx = applyDeadzone(x)
            val dy = applyDeadzone(y)
            link?.yaw = (NEUTRAL + dx * r).toInt()
            link?.throttle = (NEUTRAL - dy * r).toInt()
        }

        // Right Joystick: Roll (X) + Pitch (Y)
        stickRight.onMove = { x, y ->
            val r = currentRange()
            val dx = applyDeadzone(x)
            val dy = applyDeadzone(y)
            link?.roll = (NEUTRAL + dx * r).toInt()
            link?.pitch = (NEUTRAL - dy * r).toInt()
        }

        swArm.setOnCheckedChangeListener { _, checked -> setArmed(checked) }

        // One-tap Takeoff (automatically arms like DoFun)
        btnTakeoff.setOnClickListener {
            val l = link
            if (l == null || System.currentTimeMillis() - l.lastRxMs > 3000) {
                toast("Connect to Dobby Wi-Fi first")
                return@setOnClickListener
            }
            android.app.AlertDialog.Builder(this)
                .setTitle("Take Off")
                .setMessage("Area clear? Drone will auto-arm and take off.")
                .setPositiveButton("TAKE OFF") { _, _ ->
                    swArm.isChecked = true
                    setArmed(true)
                    l.takeoff()
                    toast("Takeoff sent!")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        btnLand.setOnClickListener {
            link?.land()
            toast("Landing sent")
        }

        // Safe Emergency Stop: center sticks + send Land + disarm
        btnStop.setOnClickListener {
            link?.land()
            swArm.isChecked = false
            setArmed(false)
            toast("STOP: Landing & Disarmed")
        }

        btnCam.text = "CAM ●"
        btnCam.setOnClickListener {
            camOn = !camOn
            if (camOn) {
                link?.restartVideo()
                btnCam.text = "CAM ●"
                toast("Camera ON")
            } else {
                link?.video = false
                btnCam.text = "CAM"
                toast("Camera OFF")
            }
        }

        btnSpeed.text = "SLOW"
        btnSpeed.setOnClickListener {
            fastMode = !fastMode
            btnSpeed.text = if (fastMode) "FAST" else "SLOW"
            toast(if (fastMode) "Speed: FAST (Outdoor)" else "Speed: SLOW (Indoor)")
        }

        btnLog.setOnClickListener {
            txtLog.visibility = if (txtLog.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnLog.setOnLongClickListener {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND)
            send.type = "text/plain"
            send.putExtra(android.content.Intent.EXTRA_SUBJECT, "Dobby log")
            send.putExtra(android.content.Intent.EXTRA_TEXT, Logger.fullText())
            startActivity(android.content.Intent.createChooser(send, "Share log"))
            true
        }

        if (Build.VERSION.SDK_INT >= 23) requestWifi() else startLink()
        ui.post(statusTick)
    }

    private val ui = Handler(Looper.getMainLooper())
    private val statusTick = object : Runnable {
        override fun run() {
            updateStatus()
            ui.postDelayed(this, 400)
        }
    }

    private fun updateStatus() {
        val l = link
        val connected = l != null && System.currentTimeMillis() - l.lastRxMs < 2500
        val vidOk = (System.currentTimeMillis() - VideoState.lastPktMs) < 2000
        val connTxt = if (connected) "● DOBBY ONLINE" else "○ NO DRONE"
        val armTxt = if (l?.armed == true) "ARMED" else "DISARMED"
        val vidTxt = if (vidOk) "LIVE" else "NO VID"
        val battTxt = if (l != null && l.batteryText.isNotEmpty()) "\n${l.batteryText}" else ""
        val stateTxt = if (l != null && l.stateText.isNotEmpty()) {
            "\n" + l.stateText
                .replace("Batterie faible (atterrissage)", "LOW BATTERY")
                .replace("au sol", "On ground")
                .replace("en vol", "Flying")
        } else ""

        txtStatus.text = "$connTxt  |  $armTxt  |  $vidTxt$battTxt$stateTxt"
        if (txtLog.visibility == View.VISIBLE) {
            txtLog.text = Logger.dump()
        }
    }

    // FIXED for Android 16: remove NET_CAPABILITY_INTERNET so Dobby Wi-Fi binds even with 4G/5G ON
    private fun requestWifi() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm?.requestNetwork(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                wifi = network
                try { cm.bindProcessToNetwork(network) } catch (_: Exception) {}
                runOnUiThread { startLink() }
            }
        })
    }

    private fun startLink() {
        if (link != null) return
        videoView.wifi = wifi
        link = DroneLink(wifi).also {
            it.video = camOn
            it.start()
        }
        videoView.start()
        toast("Connected to Dobby link")
    }

    private fun setArmed(on: Boolean) {
        val l = link ?: return
        if (l.armed == on) return
        l.armed = on
        if (!on) l.setNeutral()
        Logger.log(if (on) "ARMED" else "DISARMED")
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        swArm.isChecked = false
        setArmed(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacks(statusTick)
        link?.stop()
        videoView.stop()
    }
}
