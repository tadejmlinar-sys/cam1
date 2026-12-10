package com.example.dahuaalarmmonitor

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.burgstaller.okhttp.AuthenticationCacheInterceptor
import com.burgstaller.okhttp.CachingAuthenticatorDecorator
import com.burgstaller.okhttp.digest.CachingAuthenticator
import com.burgstaller.okhttp.digest.Credentials
import com.burgstaller.okhttp.digest.DigestAuthenticator
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class CameraConfig(
    val ip: String,
    val user: String,
    val pass: String,
    val isTapo: Boolean = false,
    val channel: Int = 1
)

class MainActivity : AppCompatActivity() {

    private val totalCameras = 6
    private val vlcInstances = mutableListOf<LibVLC>()
    private val mediaPlayers = arrayOfNulls<MediaPlayer>(6)
    private lateinit var videoLayouts: List<VLCVideoLayout>
    private lateinit var cameraBoxes: List<FrameLayout>
    private lateinit var cameraLabels: List<TextView>
    private lateinit var rootLayout: ConstraintLayout

    private lateinit var gestureDetector: GestureDetector
    private var touchedQuadrant = 0

    private var appScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var resetViewJob: Job? = null
    private var rotationJob: Job? = null

    private var isFullScreenSingle = false
    private var currentSingleCameraIndex = 0
    private var alarmDisplayDurationMs = 30_000L
    private var rotationIntervalMs = 3_000L
    private var currentConfigs: List<CameraConfig> = emptyList()

    // Kvadranti:
    // 0 = zgoraj levo (VEDNO KAM 1 -> indeks 0)
    // 1 = zgoraj desno (izmenjujejo se KAM 3, 4, 5, 6)
    // 2 = spodaj levo (VEDNO KAM 2 -> indeks 1)
    // 3 = spodaj desno (izmenjujejo se KAM 3, 4, 5, 6)
    private val gridSlots = intArrayOf(0, 2, 1, 3)
    private val rightWaitingQueue = ArrayDeque<Int>(listOf(4, 5))
    private var replaceTopRightNext = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)
        hideSystemUI()

        // Zaženi storitev v ozadju za samodejni zagon ob prebujanju iz spanja / Family Linka
        startAutoWakeService()
        checkOverlayPermission()

        rootLayout = findViewById(R.id.rootLayout)

        cameraBoxes = listOf(
            findViewById(R.id.box1),
            findViewById(R.id.box2),
            findViewById(R.id.box3),
            findViewById(R.id.box4),
            findViewById(R.id.box5),
            findViewById(R.id.box6)
        )

        videoLayouts = listOf(
            findViewById(R.id.cam1),
            findViewById(R.id.cam2),
            findViewById(R.id.cam3),
            findViewById(R.id.cam4),
            findViewById(R.id.cam5),
            findViewById(R.id.cam6)
        )

        cameraLabels = listOf(
            findViewById(R.id.label1),
            findViewById(R.id.label2),
            findViewById(R.id.label3),
            findViewById(R.id.label4),
            findViewById(R.id.label5),
            findViewById(R.id.label6)
        )

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            showSettingsDialog()
        }

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            private val SWIPE_THRESHOLD = 80
            private val SWIPE_VELOCITY_THRESHOLD = 80

            override fun onDown(e: MotionEvent): Boolean {
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isFullScreenSingle) {
                    resetToGridView()
                } else {
                    val camIndex = gridSlots[touchedQuadrant]
                    showSingleCamera(camIndex, autoReset = false)
                }
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val diffX = e2.x - e1.x
                val diffY = e2.y - e1.y

                if (abs(diffX) > abs(diffY) &&
                    abs(diffX) > SWIPE_THRESHOLD &&
                    abs(velocityX) > SWIPE_VELOCITY_THRESHOLD
                ) {
                    if (diffX < 0) {
                        val nextIndex = if (isFullScreenSingle) {
                            (currentSingleCameraIndex + 1) % totalCameras
                        } else {
                            (gridSlots[touchedQuadrant] + 1) % totalCameras
                        }
                        showSingleCamera(nextIndex, autoReset = false)
                    } else {
                        val prevIndex = if (isFullScreenSingle) {
                            (currentSingleCameraIndex + totalCameras - 1) % totalCameras
                        } else {
                            (gridSlots[touchedQuadrant] + totalCameras - 1) % totalCameras
                        }
                        showSingleCamera(prevIndex, autoReset = false)
                    }
                    return true
                }
                return false
            }
        })

        val cameras = loadCameraConfigs()
        if (cameras.all { it.ip.isBlank() }) {
            showSettingsDialog()
        } else {
            startAllCameras(cameras)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        hideSystemUI()
        // Če se je aplikacija ponovno odprla po spanju/zaklepu Family Linka, osveži povezave
        if (currentConfigs.isNotEmpty() && mediaPlayers.all { it == null }) {
            startAllCameras(currentConfigs)
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
    }

    private fun startAutoWakeService() {
        val serviceIntent = Intent(this, AutoWakeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun checkOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Dovoljenje za samodejni zagon")
                .setMessage("Da se bo aplikacija zjutraj ob odklepu (Family Link) ali zbujanju tablice sama odprla na zaslon, ji v naslednjem koraku vklopite dovoljenje 'Prikaz nad drugimi aplikacijami'.")
                .setPositiveButton("Odpri nastavitve") { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } catch (_: Exception) {}
                }
                .setNegativeButton("Kasneje", null)
                .show()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val btnSettings = findViewById<ImageButton>(R.id.btnSettings)
        val btnLocation = IntArray(2)
        btnSettings.getLocationOnScreen(btnLocation)
        val x = ev.rawX.toInt()
        val y = ev.rawY.toInt()
        if (x in btnLocation[0]..(btnLocation[0] + btnSettings.width) &&
            y in btnLocation[1]..(btnLocation[1] + btnSettings.height)
        ) {
            return super.dispatchTouchEvent(ev)
        }

        if (ev.action == MotionEvent.ACTION_DOWN && !isFullScreenSingle) {
            val isRight = ev.x > rootLayout.width / 2f
            val isBottom = ev.y > rootLayout.height / 2f
            touchedQuadrant = when {
                !isBottom && !isRight -> 0 // Zgoraj levo (KAM 1)
                !isBottom && isRight -> 1  // Zgoraj desno
                isBottom && !isRight -> 2  // Spodaj levo (KAM 2)
                else -> 3                  // Spodaj desno
            }
        }

        gestureDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun resetRotationState() {
        gridSlots[0] = 0 // Zgoraj levo = KAM 1
        gridSlots[2] = 1 // Spodaj levo = KAM 2

        gridSlots[1] = 2 // Zgoraj desno = KAM 3
        gridSlots[3] = 3 // Spodaj desno = KAM 4
        rightWaitingQueue.clear()
        rightWaitingQueue.addLast(4) // KAM 5
        rightWaitingQueue.addLast(5) // KAM 6
        replaceTopRightNext = true
    }

    private fun startAllCameras(cameras: List<CameraConfig>) {
        stopAllCameras()
        currentConfigs = cameras
        appScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        resetRotationState()
        resetToGridView()

        cameras.forEachIndexed { index, config ->
            if (config.ip.isNotBlank()) {
                val tag = if (config.isTapo) "Tapo - " else ""
                cameraLabels[index].text = "KAM ${index + 1} ($tag${config.ip})"
                setupVideoPlayer(index, config)
                if (config.isTapo) {
                    startTapoOnvifMotionListener(index, config)
                } else {
                    startDahuaMotionListener(index, config)
                }
            } else {
                cameraLabels[index].text = "KAM ${index + 1} (Ni nastavljena)"
            }
        }

        startRotationLoop()
    }

    private fun startRotationLoop() {
        rotationJob?.cancel()
        rotationJob = appScope.launch {
            while (isActive) {
                delay(rotationIntervalMs)
                if (!isFullScreenSingle) {
                    val targetSlot = if (replaceTopRightNext) 1 else 3
                    val incomingCam = rightWaitingQueue.removeFirst()
                    val outgoingCam = gridSlots[targetSlot]
                    gridSlots[targetSlot] = incomingCam
                    rightWaitingQueue.addLast(outgoingCam)

                    replaceTopRightNext = !replaceTopRightNext
                    applyGridLayout()
                }
            }
        }
    }

    private fun stopAllCameras() {
        rotationJob?.cancel()
        resetViewJob?.cancel()
        appScope.cancel()
        for (i in 0 until totalCameras) {
            mediaPlayers[i]?.let {
                try {
                    it.stop()
                    it.detachViews()
                    it.release()
                } catch (_: Exception) {}
            }
            mediaPlayers[i] = null
        }

        vlcInstances.forEach {
            try {
                it.release()
            } catch (_: Exception) {}
        }
        vlcInstances.clear()
    }

    private fun setupVideoPlayer(index: Int, config: CameraConfig) {
        val vlcOptions = if (config.isTapo) {
            arrayListOf(
                "--network-caching=300",
                "--rtsp-tcp",
                "--no-audio"
            )
        } else {
            arrayListOf(
                "--network-caching=400",
                "--rtsp-tcp",
                "--no-audio",
                "--avcodec-hw=none"
            )
        }
        val vlc = LibVLC(this, vlcOptions)
        vlcInstances.add(vlc)

        val player = MediaPlayer(vlc)
        player.attachViews(videoLayouts[index], null, false, false)

        val rtspUrl = if (config.isTapo) {
            "rtsp://${config.user}:${config.pass}@${config.ip}:554/stream2"
        } else {
            "rtsp://${config.user}:${config.pass}@${config.ip}:554/cam/realmonitor?channel=${config.channel}&subtype=1"
        }

        val media = Media(vlc, Uri.parse(rtspUrl)).apply {
            if (config.isTapo) {
                setHWDecoderEnabled(true, false)
            } else {
                setHWDecoderEnabled(false, false)
            }
        }
        player.media = media
        mediaPlayers[index] = player

        player.setEventListener { event ->
            if (event.type == MediaPlayer.Event.EncounteredError || event.type == MediaPlayer.Event.EndReached) {
                appScope.launch {
                    delay(3000)
                    if (isActive && mediaPlayers[index] == player) {
                        try {
                            player.stop()
                            player.play()
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        player.play()
    }

    private fun startDahuaMotionListener(cameraIndex: Int, config: CameraConfig) {
        val authenticator = DigestAuthenticator(Credentials(config.user, config.pass))
        val authCache = ConcurrentHashMap<String, CachingAuthenticator>()

        val client = OkHttpClient.Builder()
            .authenticator(CachingAuthenticatorDecorator(authenticator, authCache))
            .addInterceptor(AuthenticationCacheInterceptor(authCache))
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()

        val eventUrl = "http://${config.ip}/cgi-bin/eventManager.cgi?action=attach&codes=[VideoMotion]"
        val request = Request.Builder().url(eventUrl).build()

        appScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            delay(5000)
                            return@use
                        }
                        val source = response.body?.source() ?: return@use
                        while (!source.exhausted() && isActive) {
                            val line = source.readUtf8Line() ?: continue
                            if (line.contains("Code=VideoMotion") && line.contains("action=Start")) {
                                withContext(Dispatchers.Main) {
                                    onMotionDetected(cameraIndex)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    delay(5000)
                }
            }
        }
    }

    private fun startTapoOnvifMotionListener(cameraIndex: Int, config: CameraConfig) {
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val onvifServiceUrl = "http://${config.ip}:2020/onvif/service"
        val soapMediaType = "application/soap+xml; charset=utf-8".toMediaType()
        var wasMotionActive = false

        appScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val createSubXml = buildOnvifSoapEnvelope(
                        config.user,
                        config.pass,
                        "<tev:CreatePullPointSubscription xmlns:tev=\"http://www.onvif.org/ver10/events/wsdl\"><tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime></tev:CreatePullPointSubscription>"
                    )
                    val subReq = Request.Builder()
                        .url(onvifServiceUrl)
                        .post(createSubXml.toRequestBody(soapMediaType))
                        .build()

                    var pullUrl = onvifServiceUrl
                    client.newCall(subReq).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        val addrRegex = Regex("<[^:>]*:?Address[^>]*>(http[^<]+)</[^:>]*:?Address>")
                        val match = addrRegex.find(body)
                        if (match != null) {
                            pullUrl = match.groupValues[1].trim()
                        }
                    }

                    repeat(15) {
                        if (!isActive) return@repeat
                        val pullXml = buildOnvifSoapEnvelope(
                            config.user,
                            config.pass,
                            "<tev:PullMessages xmlns:tev=\"http://www.onvif.org/ver10/events/wsdl\"><tev:Timeout>PT2S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>"
                        )
                        val pullReq = Request.Builder()
                            .url(pullUrl)
                            .post(pullXml.toRequestBody(soapMediaType))
                            .build()

                        client.newCall(pullReq).execute().use { resp ->
                            if (!resp.isSuccessful) throw Exception("ONVIF pull error")
                            val body = resp.body?.string() ?: ""
                            val isMotionNow = body.contains("IsMotion\" Value=\"true\"", ignoreCase = true) ||
                                    body.contains("State\" Value=\"true\"", ignoreCase = true)

                            if (isMotionNow && !wasMotionActive) {
                                withContext(Dispatchers.Main) {
                                    onMotionDetected(cameraIndex)
                                }
                            }
                            if (body.contains("IsMotion", ignoreCase = true) || body.contains("RuleEngine", ignoreCase = true)) {
                                wasMotionActive = isMotionNow
                            }
                        }
                        delay(1000)
                    }
                } catch (_: Exception) {
                    wasMotionActive = false
                    delay(5000)
                }
            }
        }
    }

    private fun buildOnvifSoapEnvelope(user: String, pass: String, bodyContent: String): String {
        val nonceBytes = ByteArray(16)
        SecureRandom().nextBytes(nonceBytes)
        val nonceBase64 = Base64.encodeToString(nonceBytes, Base64.NO_WRAP)

        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        val created = sdf.format(Date())

        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(nonceBytes)
        sha1.update(created.toByteArray(Charsets.UTF_8))
        sha1.update(pass.toByteArray(Charsets.UTF_8))
        val digestBase64 = Base64.encodeToString(sha1.digest(), Base64.NO_WRAP)

        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">\n" +
            "  <s:Header>\n" +
            "    <Security s:mustUnderstand=\"1\" xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\">\n" +
            "      <UsernameToken>\n" +
            "        <Username>$user</Username>\n" +
            "        <Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">$digestBase64</Password>\n" +
            "        <Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">$nonceBase64</Nonce>\n" +
            "        <Created xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">$created</Created>\n" +
            "      </UsernameToken>\n" +
            "    </Security>\n" +
            "  </s:Header>\n" +
            "  <s:Body>$bodyContent</s:Body>\n" +
            "</s:Envelope>"
    }

    private fun showSettingsDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val prefs = getSharedPreferences("DahuaPrefs6", Context.MODE_PRIVATE)

        val etDuration = dialogView.findViewById<EditText>(R.id.etAlarmDuration)
        etDuration.setText((prefs.getLong("duration_ms", 30_000L) / 1000).toString())

        val etRotation = dialogView.findViewById<EditText>(R.id.etRotationInterval)
        etRotation.setText((prefs.getLong("rotation_ms", 3_000L) / 1000).toString())

        val ipFields = listOf(
            dialogView.findViewById<EditText>(R.id.etIp1),
            dialogView.findViewById<EditText>(R.id.etIp2),
            dialogView.findViewById<EditText>(R.id.etIp3),
            dialogView.findViewById<EditText>(R.id.etIp4),
            dialogView.findViewById<EditText>(R.id.etIp5),
            dialogView.findViewById<EditText>(R.id.etIp6)
        )
        val userFields = listOf(
            dialogView.findViewById<EditText>(R.id.etUser1),
            dialogView.findViewById<EditText>(R.id.etUser2),
            dialogView.findViewById<EditText>(R.id.etUser3),
            dialogView.findViewById<EditText>(R.id.etUser4),
            dialogView.findViewById<EditText>(R.id.etUser5),
            dialogView.findViewById<EditText>(R.id.etUser6)
        )
        val passFields = listOf(
            dialogView.findViewById<EditText>(R.id.etPass1),
            dialogView.findViewById<EditText>(R.id.etPass2),
            dialogView.findViewById<EditText>(R.id.etPass3),
            dialogView.findViewById<EditText>(R.id.etPass4),
            dialogView.findViewById<EditText>(R.id.etPass5),
            dialogView.findViewById<EditText>(R.id.etPass6)
        )

        for (i in 0 until totalCameras) {
            ipFields[i].setText(prefs.getString("ip_$i", ""))
            userFields[i].setText(prefs.getString("user_$i", if (i == 5) "" else "admin"))
            passFields[i].setText(prefs.getString("pass_$i", ""))
        }

        AlertDialog.Builder(this)
            .setTitle("Nastavitve 6 kamer (1-2 fiksni levo, 3-6 desno)")
            .setView(dialogView)
            .setPositiveButton("Shrani in poveži") { _, _ ->
                val editor = prefs.edit()
                val sec = etDuration.text.toString().toLongOrNull() ?: 30L
                alarmDisplayDurationMs = sec * 1000L
                editor.putLong("duration_ms", alarmDisplayDurationMs)

                val rotSec = (etRotation.text.toString().toLongOrNull() ?: 3L).coerceAtLeast(1L)
                rotationIntervalMs = rotSec * 1000L
                editor.putLong("rotation_ms", rotationIntervalMs)

                for (i in 0 until totalCameras) {
                    editor.putString("ip_$i", ipFields[i].text.toString().trim())
                    editor.putString("user_$i", userFields[i].text.toString().trim())
                    editor.putString("pass_$i", passFields[i].text.toString().trim())
                }
                editor.apply()

                Toast.makeText(this, "Nastavitve shranjene", Toast.LENGTH_SHORT).show()
                startAllCameras(loadCameraConfigs())
                hideSystemUI()
            }
            .setNegativeButton("Prekliči") { _, _ ->
                hideSystemUI()
            }
            .show()
    }

    private fun loadCameraConfigs(): List<CameraConfig> {
        val prefs = getSharedPreferences("DahuaPrefs6", Context.MODE_PRIVATE)
        alarmDisplayDurationMs = prefs.getLong("duration_ms", 30_000L)
        rotationIntervalMs = prefs.getLong("rotation_ms", 3_000L)
        return (0 until totalCameras).map { i ->
            CameraConfig(
                ip = prefs.getString("ip_$i", "") ?: "",
                user = prefs.getString("user_$i", "admin") ?: "admin",
                pass = prefs.getString("pass_$i", "") ?: "",
                isTapo = (i == 5)
            )
        }
    }

    private fun onMotionDetected(cameraIndex: Int) {
        wakeUpScreen()
        showSingleCamera(cameraIndex, autoReset = true)
    }

    private fun showSingleCamera(cameraIndex: Int, autoReset: Boolean) {
        isFullScreenSingle = true
        currentSingleCameraIndex = cameraIndex

        val set = ConstraintSet()
        set.clone(rootLayout)

        cameraBoxes.forEachIndexed { index, box ->
            val id = box.id
            set.clear(id)
            if (index == cameraIndex) {
                set.connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, 0)
                set.connect(id, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, 0)
                set.connect(id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, 0)
                set.connect(id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, 0)
                box.elevation = 5f
                box.alpha = 1f
                setSurfaceZOrder(box, isTop = true)
            } else {
                set.constrainWidth(id, 0)
                set.constrainHeight(id, 0)
                set.connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                set.connect(id, ConstraintSet.BOTTOM, R.id.guidelineH, ConstraintSet.TOP)
                set.connect(id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                set.connect(id, ConstraintSet.END, R.id.guidelineV, ConstraintSet.START)
                box.elevation = 0f
                box.alpha = 0f
                setSurfaceZOrder(box, isTop = false)
            }
        }
        set.applyTo(rootLayout)

        cameraBoxes[cameraIndex].bringToFront()
        findViewById<ImageButton>(R.id.btnSettings).bringToFront()

        resetViewJob?.cancel()
        if (autoReset) {
            resetViewJob = appScope.launch {
                delay(alarmDisplayDurationMs)
                resetToGridView()
            }
        }
    }

    private fun resetToGridView() {
        isFullScreenSingle = false
        applyGridLayout()
    }

    private fun applyGridLayout() {
        val set = ConstraintSet()
        set.clone(rootLayout)

        cameraBoxes.forEachIndexed { index, box ->
            val id = box.id
            set.clear(id)
            set.constrainWidth(id, 0)
            set.constrainHeight(id, 0)
            set.setMargin(id, ConstraintSet.START, 2)
            set.setMargin(id, ConstraintSet.END, 2)
            set.setMargin(id, ConstraintSet.TOP, 2)
            set.setMargin(id, ConstraintSet.BOTTOM, 2)

            val quadrant = gridSlots.indexOf(index)
            if (quadrant != -1) {
                box.elevation = 3f
                box.alpha = 1f
                setSurfaceZOrder(box, isTop = true)
                when (quadrant) {
                    0 -> { // Zgoraj levo (KAM 1)
                        set.connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                        set.connect(id, ConstraintSet.BOTTOM, R.id.guidelineH, ConstraintSet.TOP)
                        set.connect(id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                        set.connect(id, ConstraintSet.END, R.id.guidelineV, ConstraintSet.START)
                    }
                    1 -> { // Zgoraj desno
                        set.connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                        set.connect(id, ConstraintSet.BOTTOM, R.id.guidelineH, ConstraintSet.TOP)
                        set.connect(id, ConstraintSet.START, R.id.guidelineV, ConstraintSet.END)
                        set.connect(id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                    }
                    2 -> { // Spodaj levo (KAM 2)
                        set.connect(id, ConstraintSet.TOP, R.id.guidelineH, ConstraintSet.BOTTOM)
                        set.connect(id, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                        set.connect(id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                        set.connect(id, ConstraintSet.END, R.id.guidelineV, ConstraintSet.START)
                    }
                    3 -> { // Spodaj desno
                        set.connect(id, ConstraintSet.TOP, R.id.guidelineH, ConstraintSet.BOTTOM)
                        set.connect(id, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                        set.connect(id, ConstraintSet.START, R.id.guidelineV, ConstraintSet.END)
                        set.connect(id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                    }
                }
            } else {
                box.elevation = 0f
                box.alpha = 0f
                setSurfaceZOrder(box, isTop = false)
                set.connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                set.connect(id, ConstraintSet.BOTTOM, R.id.guidelineH, ConstraintSet.TOP)
                set.connect(id, ConstraintSet.START, R.id.guidelineV, ConstraintSet.END)
                set.connect(id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            }
        }
        set.applyTo(rootLayout)

        gridSlots.forEach { idx ->
            cameraBoxes[idx].bringToFront()
        }
        findViewById<ImageButton>(R.id.btnSettings).bringToFront()
    }

    private fun setSurfaceZOrder(view: View, isTop: Boolean) {
        if (view is SurfaceView) {
            view.setZOrderMediaOverlay(isTop)
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setSurfaceZOrder(view.getChildAt(i), isTop)
            }
        }
    }

    private fun wakeUpScreen() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!powerManager.isInteractive) {
            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "DahuaAlarm::ScreenWakeLock"
            )
            wakeLock.acquire(alarmDisplayDurationMs)
        }
    }

    private fun hideSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAllCameras()
    }
}
