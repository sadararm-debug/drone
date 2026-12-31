package com.dobby.control

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), SensorEventListener {

    private lateinit var videoView: VideoView
    private lateinit var flashOverlay: View
    private lateinit var tiltPad: TextView
    private lateinit var stickLeft: JoystickView
    private lateinit var stickRight: JoystickView

    // Top Do.Fun HUD bar
    private lateinit var txtAlt: TextView
    private lateinit var txtStatusPill: TextView
    private lateinit var txtRecTimer: TextView
    private lateinit var txtWifi: TextView
    private lateinit var txtBatt: TextView
    private lateinit var btnSettings: Button

    // Left Do.Fun flight controls
    private lateinit var btnTakeoffLand: Button
    private lateinit var btnStop: Button
    private lateinit var btnMode: Button

    // Right Do.Fun camera controls
    private lateinit var btnCam: Button
    private lateinit var btnTimer: Button
    private lateinit var btnPhoto: Button
    private lateinit var btnRecord: Button
    private lateinit var btnGallery: Button

    private lateinit var txtLog: TextView

    private var link: DroneLink? = null
    private var wifi: Network? = null
    private var camOn = true
    private var fastMode = false
    private var tiltMode = false
    private var selfieMode = false
    private var timer3s = false
    private var recStartMs = 0L

    // Motion Tilt sensor state
    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null
    @Volatile private var tiltActive = false
    private var tiltCalibrated = false
    private var baseTiltX = 0f
    private var baseTiltY = 0f

    private val NEUTRAL = Protocol.NEUTRAL
    private val DEADZONE = 0.06f

    private fun currentRange(): Int = if (fastMode) 480 else 280
    private fun applyDeadzone(v: Float): Float = if (kotlin.math.abs(v) < DEADZONE) 0f else v

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val dir = try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } catch (_: Exception) { null } ?: getExternalFilesDir(null)
        Logger.init(dir)
        Logger.log("Do.Fun Revival started")

        bindViews()
        applyDoFunStyles()
        setupControls()
        setupTiltSensor()

        if (Build.VERSION.SDK_INT >= 23) requestWifi() else startLink()
        ui.post(statusTick)
    }

    private fun bindViews() {
        videoView = findViewById(R.id.videoView)
        flashOverlay = findViewById(R.id.flashOverlay)
        tiltPad = findViewById(R.id.tiltPad)
        stickLeft = findViewById(R.id.stickLeft)
        stickRight = findViewById(R.id.stickRight)

        txtAlt = findViewById(R.id.txtAlt)
        txtStatusPill = findViewById(R.id.txtStatusPill)
        txtRecTimer = findViewById(R.id.txtRecTimer)
        txtWifi = findViewById(R.id.txtWifi)
        txtBatt = findViewById(R.id.txtBatt)
        btnSettings = findViewById(R.id.btnSettings)

        btnTakeoffLand = findViewById(R.id.btnTakeoffLand)
        btnStop = findViewById(R.id.btnStop)
        btnMode = findViewById(R.id.btnMode)

        btnCam = findViewById(R.id.btnCam)
        btnTimer = findViewById(R.id.btnTimer)
        btnPhoto = findViewById(R.id.btnPhoto)
        btnRecord = findViewById(R.id.btnRecord)
        btnGallery = findViewById(R.id.btnGallery)

        txtLog = findViewById(R.id.txtLog)
    }

    private fun makeCircle(fillColor: Int, strokeColor: Int = Color.parseColor("#88ffffff"), strokePx: Int = 3): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokePx, strokeColor)
        }
    }

    private fun makePill(fillColor: Int, strokeColor: Int = Color.TRANSPARENT): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 40f
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) setStroke(2, strokeColor)
        }
    }

    private fun applyDoFunStyles() {
        txtStatusPill.background = makePill(Color.parseColor("#cc2c3e50"))
        txtRecTimer.background = makePill(Color.parseColor("#cc991111"))

        btnSettings.background = makePill(Color.parseColor("#44ffffff"))
        btnTakeoffLand.background = makeCircle(Color.parseColor("#cc00a896"), Color.WHITE, 4)
        btnStop.background = makeCircle(Color.parseColor("#ddcc2936"), Color.WHITE, 3)
        btnMode.background = makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)

        btnCam.background = makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)
        btnTimer.background = makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)
        btnPhoto.background = makeCircle(Color.parseColor("#eeffffff"), Color.parseColor("#cc00bcd4"), 6)
        btnRecord.background = makeCircle(Color.parseColor("#dd222222"), Color.WHITE, 4)
        btnGallery.background = makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)

        tiltPad.background = makePill(Color.parseColor("#4400bcd4"), Color.parseColor("#aa00bcd4"))
    }

    private fun setupControls() {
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
            val dir = if (selfieMode) -1f else 1f
            val dx = applyDeadzone(x) * dir
            val dy = applyDeadzone(y) * dir
            link?.roll = (NEUTRAL + dx * r).toInt()
            link?.pitch = (NEUTRAL - dy * r).toInt()
        }

        // Do.Fun Motion Control Pad (Hold right side & tilt phone)
        tiltPad.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    tiltActive = true
                    tiltCalibrated = false
                    tiltPad.text = "TILTING..."
                    tiltPad.background = makePill(Color.parseColor("#7700e5ff"), Color.WHITE)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tiltActive = false
                    link?.roll = NEUTRAL
                    link?.pitch = NEUTRAL
                    tiltPad.text = "HOLD &\nTILT PHONE"
                    tiltPad.background = makePill(Color.parseColor("#4400bcd4"), Color.parseColor("#aa00bcd4"))
                    true
                }
                else -> true
            }
        }

        // Dynamic Takeoff / Land button (Do.Fun style)
        btnTakeoffLand.setOnClickListener {
            val l = link
            if (l == null || System.currentTimeMillis() - l.lastRxMs > 3000) {
                toast("Connect to Dobby Wi-Fi first")
                return@setOnClickListener
            }
            if (l.motorsOn) {
                l.land()
                toast("Landing...")
            } else {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Take Off")
                    .setMessage("Area clear? Dobby will take off and hover at ~1.5m.")
                    .setPositiveButton("TAKE OFF") { _, _ ->
                        setArmed(true)
                        l.takeoff()
                        toast("Takeoff sent!")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        // Safe Emergency Stop
        btnStop.setOnClickListener {
            link?.land()
            setArmed(false)
            toast("STOP: Landing & Disarmed")
        }

        // Quick toggle: Virtual Joysticks <-> Motion Tilt Mode
        btnMode.setOnClickListener {
            setControlMode(!tiltMode)
        }

        // Camera stream restart/toggle
        btnCam.setOnClickListener {
            camOn = !camOn
            if (camOn) {
                link?.restartVideo()
                btnCam.text = "CAM"
                toast("Camera stream ON")
            } else {
                link?.video = false
                btnCam.text = "OFF"
                toast("Camera stream OFF")
            }
        }

        // 3s Selfie Timer toggle
        btnTimer.setOnClickListener {
            timer3s = !timer3s
            btnTimer.text = if (timer3s) "3s" else "1x"
            btnTimer.background = if (timer3s) {
                makeCircle(Color.parseColor("#cc00a896"), Color.WHITE, 3)
            } else {
                makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)
            }
            toast(if (timer3s) "3s Timer ON" else "Single Shot")
        }

        // Photo Shutter
        btnPhoto.setOnClickListener { triggerPhoto() }

        // Video Record
        btnRecord.setOnClickListener { toggleRecording() }

        // Open Phone Gallery
        btnGallery.setOnClickListener { openGallery() }

        // Do.Fun Settings Menu (☰)
        btnSettings.setOnClickListener { showSettingsMenu() }
    }

    private fun setControlMode(useTilt: Boolean) {
        tiltMode = useTilt
        tiltActive = false
        link?.roll = NEUTRAL
        link?.pitch = NEUTRAL
        if (tiltMode) {
            stickRight.visibility = View.GONE
            tiltPad.visibility = View.VISIBLE
            btnMode.text = "TILT"
            btnMode.background = makeCircle(Color.parseColor("#cc0088cc"), Color.WHITE, 3)
            toast("Motion Tilt Mode: Hold right pad & tilt phone")
        } else {
            stickRight.visibility = View.VISIBLE
            tiltPad.visibility = View.GONE
            btnMode.text = "JOY"
            btnMode.background = makeCircle(Color.parseColor("#aa1f2a38"), Color.parseColor("#88ffffff"), 2)
            toast("Virtual Joysticks Mode")
        }
    }

    private fun showSettingsMenu() {
        val armedNow = link?.armed == true
        val logShown = txtLog.visibility == View.VISIBLE
        val items = arrayOf(
            "Control Mode: ${if (tiltMode) "Motion Tilt (Do.Fun)" else "Virtual Joysticks"}",
            "Direction: ${if (selfieMode) "Selfie (Camera faces you)" else "Normal (Tail faces you)"}",
            "Flight Speed: ${if (fastMode) "FAST (Outdoor)" else "SLOW (Indoor)"}",
            "Manual Arm: ${if (armedNow) "ARMED (Tap to Disarm)" else "DISARMED (Tap to Arm)"}",
            "Debug Log: ${if (logShown) "ON" else "OFF"}",
            "Share Log File"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Do.Fun Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> setControlMode(!tiltMode)
                    1 -> {
                        selfieMode = !selfieMode
                        toast(if (selfieMode) "Selfie Direction ON" else "Normal Direction ON")
                    }
                    2 -> {
                        fastMode = !fastMode
                        toast(if (fastMode) "Speed: FAST (Outdoor)" else "Speed: SLOW (Indoor)")
                    }
                    3 -> {
                        setArmed(!armedNow)
                        toast(if (!armedNow) "Armed" else "Disarmed")
                    }
                    4 -> {
                        txtLog.visibility = if (logShown) View.GONE else View.VISIBLE
                    }
                    5 -> shareLog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun shareLog() {
        val send = Intent(Intent.ACTION_SEND)
        send.type = "text/plain"
        send.putExtra(Intent.EXTRA_SUBJECT, "Dobby log")
        send.putExtra(Intent.EXTRA_TEXT, Logger.fullText())
        startActivity(Intent.createChooser(send, "Share log"))
    }

    // Volume buttons also trigger Photo Shutter (Do.Fun feature!)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            triggerPhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun triggerPhoto() {
        if (timer3s) {
            toast("Photo in 3...")
            ui.postDelayed({ toast("2...") }, 1000)
            ui.postDelayed({ toast("1...") }, 2000)
            ui.postDelayed({ captureNow() }, 3000)
        } else {
            captureNow()
        }
    }

    private fun captureNow() {
        // White shutter flash effect
        flashOverlay.visibility = View.VISIBLE
        ui.postDelayed({ flashOverlay.visibility = View.GONE }, 120)

        videoView.capturePhoto { bmp ->
            if (bmp == null) {
                toast("No live video frame to capture")
                return@capturePhoto
            }
            Thread {
                val ok = saveBitmapToGallery(bmp)
                bmp.recycle()
                runOnUiThread {
                    toast(if (ok) "Photo saved to Gallery!" else "Photo save failed")
                }
            }.start()
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap): Boolean {
        val name = "DOBBY_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Dobby")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                } ?: return false
                true
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
                val f = File(dir, name)
                FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 95, out) }
                true
            }
        } catch (e: Exception) {
            Logger.log("Photo save ERROR: ${e.message}")
            false
        }
    }

    private fun toggleRecording() {
        if (videoView.isRecording) {
            val tempFile = videoView.stopRecording()
            txtRecTimer.visibility = View.GONE
            btnRecord.text = "●"
            btnRecord.setTextColor(Color.parseColor("#ff3b30"))
            btnRecord.background = makeCircle(Color.parseColor("#dd222222"), Color.WHITE, 4)

            if (tempFile == null) {
                toast("Recording stopped (no frames)")
                return
            }
            toast("Saving video...")
            Thread {
                val ok = saveVideoToGallery(tempFile)
                try { tempFile.delete() } catch (_: Exception) {}
                runOnUiThread {
                    toast(if (ok) "Video saved to Gallery!" else "Video save failed")
                }
            }.start()
        } else {
            val temp = File(cacheDir, "dobby_rec_${System.currentTimeMillis()}.mp4")
            if (videoView.startRecording(temp)) {
                recStartMs = System.currentTimeMillis()
                txtRecTimer.visibility = View.VISIBLE
                btnRecord.text = "■"
                btnRecord.setTextColor(Color.WHITE)
                btnRecord.background = makeCircle(Color.parseColor("#eecc2222"), Color.WHITE, 4)
                toast("Recording started")
            } else {
                toast("Wait for live video before recording")
            }
        }
    }

    private fun saveVideoToGallery(src: File): Boolean {
        val name = "DOBBY_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Dobby")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out) }
                } ?: return false
                cv.clear()
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, cv, null, null)
                true
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
                val dst = File(dir, name)
                FileInputStream(src).use { input -> FileOutputStream(dst).use { out -> input.copyTo(out) } }
                true
            }
        } catch (e: Exception) {
            Logger.log("Video save ERROR: ${e.message}")
            false
        }
    }

    private fun openGallery() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            startActivity(intent)
        } catch (_: Exception) {
            toast("No gallery app found")
        }
    }

    // Motion Tilt Sensor (Do.Fun Motion Control)
    private fun setupTiltSensor() {
        sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
        accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!tiltMode || !tiltActive || event == null) return
        val ax = event.values[0]
        val ay = event.values[1]

        val rot = if (Build.VERSION.SDK_INT >= 30) {
            display?.rotation ?: Surface.ROTATION_90
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

        val screenX: Float
        val screenY: Float
        when (rot) {
            Surface.ROTATION_270 -> {
                screenX = -ay
                screenY = -ax
            }
            else -> { // ROTATION_90 (standard landscape)
                screenX = ay
                screenY = ax
            }
        }

        if (!tiltCalibrated) {
            baseTiltX = screenX
            baseTiltY = screenY
            tiltCalibrated = true
            return
        }

        val dir = if (selfieMode) -1f else 1f
        val normRoll = applyDeadzone(((screenX - baseTiltX) / 4.5f).coerceIn(-1f, 1f)) * dir
        val normPitch = applyDeadzone(((screenY - baseTiltY) / 4.5f).coerceIn(-1f, 1f)) * dir
        val r = currentRange()
        link?.roll = (NEUTRAL + normRoll * r).toInt()
        link?.pitch = (NEUTRAL - normPitch * r).toInt()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private val ui = Handler(Looper.getMainLooper())
    private val statusTick = object : Runnable {
        override fun run() {
            updateStatus()
            ui.postDelayed(this, 350)
        }
    }

    private fun updateStatus() {
        val l = link
        val connected = l != null && System.currentTimeMillis() - l.lastRxMs < 2500
        val vidOk = (System.currentTimeMillis() - VideoState.lastPktMs) < 2000

        // Altitude
        val alt = l?.altitudeM ?: 0.0
        txtAlt.text = String.format(Locale.US, "H %.1fm  |  %s", alt, if (fastMode) "FAST" else "SLOW")

        // Center Status Pill (Do.Fun style)
        val rawState = l?.stateText ?: ""
        val isLowBatt = rawState.contains("Batterie", ignoreCase = true) || (l != null && l.batteryPct in 0..15)
        when {
            !connected -> {
                txtStatusPill.text = "NO DRONE - Connect Dobby Wi-Fi"
                txtStatusPill.background = makePill(Color.parseColor("#cc444444"))
            }
            isLowBatt -> {
                txtStatusPill.text = "⚠ LOW BATTERY (${l?.batteryPct ?: 0}%)"
                txtStatusPill.background = makePill(Color.parseColor("#ddcc2936"))
            }
            l?.motorsOn == true -> {
                txtStatusPill.text = "● FLYING ${if (selfieMode) "(SELFIE)" else ""}"
                txtStatusPill.background = makePill(Color.parseColor("#cc00a896"))
            }
            else -> {
                txtStatusPill.text = if (vidOk) "● READY TO FLY" else "● CONNECTED (WAIT VID)"
                txtStatusPill.background = makePill(Color.parseColor("#cc0088a3"))
            }
        }

        // Dynamic Takeoff <-> Land button
        if (l?.motorsOn == true) {
            btnTakeoffLand.text = "↓\nLAND"
            btnTakeoffLand.background = makeCircle(Color.parseColor("#ddcc7a00"), Color.WHITE, 4)
        } else {
            btnTakeoffLand.text = "↑\nFLY"
            btnTakeoffLand.background = makeCircle(Color.parseColor("#cc00a896"), Color.WHITE, 4)
        }

        // Wi-Fi & Battery on Top Right
        txtWifi.text = if (connected) "WiFi ●" else "WiFi ○"
        txtWifi.setTextColor(if (connected) Color.parseColor("#4ef0a8") else Color.parseColor("#ff6b6b"))

        if (l != null && l.batteryPct >= 0) {
            txtBatt.text = String.format(Locale.US, "%d%% %.1fV", l.batteryPct, l.batteryVolts)
            txtBatt.setTextColor(
                when {
                    l.batteryPct <= 15 -> Color.parseColor("#ff5252")
                    l.batteryPct <= 35 -> Color.parseColor("#ffd740")
                    else -> Color.parseColor("#69f0ae")
                }
            )
        } else {
            txtBatt.text = "--%"
            txtBatt.setTextColor(Color.WHITE)
        }

        // Recording Timer
        if (videoView.isRecording) {
            val sec = (System.currentTimeMillis() - recStartMs) / 1000
            txtRecTimer.text = String.format(Locale.US, "● REC %02d:%02d", sec / 60, sec % 60)
        }

        if (txtLog.visibility == View.VISIBLE) {
            txtLog.text = Logger.dump()
        }
    }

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
    }

    private fun setArmed(on: Boolean) {
        val l = link ?: return
        if (l.armed == on) return
        l.armed = on
        if (!on) l.setNeutral()
        Logger.log(if (on) "ARMED" else "DISARMED")
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume()
        accelSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
        tiltActive = false
        setArmed(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacks(statusTick)
        link?.stop()
        videoView.stop()
    }
}
