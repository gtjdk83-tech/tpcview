package kr.classmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

class CaptureService : Service() {

    companion object {
        @Volatile var running = false
        @Volatile var status = "대기 중"
        const val CHANNEL_ID = "capture"
        // 보통 화질(모든 학생)
        const val LONG_SIDE = 320
        const val QUALITY = 40
        const val MAX_JPEG_BYTES = 22_000
        // 고화질(선생님이 고른 학생 1명만)
        const val HD_LONG_SIDE = 1024
        const val HD_QUALITY = 70
        const val HD_MAX_JPEG_BYTES = 120_000
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var curW = 0
    private var curH = 0

    private lateinit var fb: FbRest
    private var code = ""
    private var name = ""

    private var lastJpeg: ByteArray? = null
    private var lastSentJpeg: ByteArray? = null
    private var failCount = 0

    // 선생님이 정하는 값 (rooms/{코드}/ctrl)
    private var intervalMs = 10_000L
    private var hd = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }

        code = intent.getStringExtra("code") ?: ""
        name = intent.getStringExtra("name") ?: ""
        fb = FbRest(intent.getStringExtra("apiKey") ?: "", intent.getStringExtra("dbUrl") ?: "")

        startAsForeground()

        val resultCode = intent.getIntExtra("resultCode", 0)
        val data = readData(intent)
        if (data == null) { status = "화면 공유 권한이 없습니다"; stopSelf(); return START_NOT_STICKY }

        thread = HandlerThread("capture").also { it.start() }
        handler = Handler(thread.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(resultCode, data)
        projection = p
        // Android 14+: createVirtualDisplay 전에 콜백 등록 필수
        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                status = "화면 공유가 중지되었습니다"
                stopSelf()
            }
        }
        p.registerCallback(projectionCallback!!, handler)

        running = true
        status = "시작하는 중…"
        handler.post {
            try {
                val (w, h) = targetSize()
                setupDisplay(w, h)
                handler.postDelayed(tick, 2000)
            } catch (e: Exception) {
                status = "시작 오류: ${e.message}"
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun readData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
        else intent.getParcelableExtra<Intent>("data")

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "화면 공유", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("화면 공유 중")
            .setContentText("수업 코드 $code · 선생님 화면으로 전송 중")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    /* ---------- 화면 크기 / 가상 디스플레이 ---------- */

    private fun realMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun targetSize(): Pair<Int, Int> {
        val dm = realMetrics()
        val longSide = if (hd) HD_LONG_SIDE else LONG_SIDE
        val scale = longSide.toFloat() / max(dm.widthPixels, dm.heightPixels)
        val w = max(2, (dm.widthPixels * scale / 2).roundToInt() * 2)
        val h = max(2, (dm.heightPixels * scale / 2).roundToInt() * 2)
        return Pair(w, h)
    }

    private fun setupDisplay(w: Int, h: Int) {
        val dpi = realMetrics().densityDpi
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val old = reader
        reader = newReader
        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection!!.createVirtualDisplay(
                "student-screen", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, handler
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = newReader.surface
        }
        old?.close()
        curW = w
        curH = h
    }

    /* ---------- 10초마다 캡처·전송 ---------- */

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            var delay = intervalMs
            try {
                if (!captureAndSend()) delay = 1500
                else delay = intervalMs
                failCount = 0
            } catch (e: Exception) {
                failCount++
                status = "전송 오류(재시도 중): ${e.message}"
                if (failCount >= 3 && roomGone()) {
                    status = "수업이 종료되었습니다"
                    stopSelf()
                    return
                }
            }
            handler.postDelayed(this, delay)
        }
    }

    private fun roomGone(): Boolean = try {
        fb.ensureToken()
        !fb.roomExists(code)
    } catch (e: Exception) {
        false
    }

    /* 선생님 설정 읽기: 새로고침 간격(5~10초), 고화질 대상 학생 */
    private fun readCtrl() {
        try {
            val t = fb.get("rooms/$code/ctrl").trim()
            if (t == "null" || t.isEmpty()) { intervalMs = 10_000L; hd = false; return }
            val j = JSONObject(t)
            intervalMs = j.optInt("interval", 10).coerceIn(5, 10) * 1000L
            hd = j.optString("focus", "") == fb.uid
        } catch (_: Exception) { /* 못 읽으면 이전 값 유지 */ }
    }

    private fun captureAndSend(): Boolean {
        fb.ensureToken()
        readCtrl()

        // 화면 회전 / 화질 변경 대응
        val (w, h) = targetSize()
        if (w != curW || h != curH) {
            setupDisplay(w, h)
            lastJpeg = null
        }

        // 화면이 정지해 있으면 새 프레임이 없을 수 있으므로, 마지막 프레임을 재사용
        val img = reader?.acquireLatestImage()
        if (img != null) {
            try { lastJpeg = toJpeg(img) } finally { img.close() }
        }
        val jpeg = lastJpeg
        if (jpeg == null) { status = "화면 준비 중…"; return false }

        val prev = lastSentJpeg
        val changed = prev == null || !jpeg.contentEquals(prev)
        val path = "rooms/$code/students/${fb.uid}"
        if (changed) {
            val body = JSONObject()
                .put("name", name)
                .put("img", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                .put("ts", JSONObject().put(".sv", "timestamp"))
            fb.put(path, body.toString())
            lastSentJpeg = jpeg
        } else {
            // 변화 없음: 아주 작은 생존 신호(시각)만 전송
            fb.put("$path/ts", "{\".sv\":\"timestamp\"}")
        }
        val t = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
        status = "전송 중 · 마지막 $t" + (if (hd) " · 고화질" else "") + if (changed) "" else " (변화 없음)"
        return true
    }

    private fun toJpeg(image: Image): ByteArray {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val buffer = plane.buffer
        val full = Bitmap.createBitmap(rowStride / pixelStride, image.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(buffer)
        val bmp = if (full.width != image.width) Bitmap.createBitmap(full, 0, 0, image.width, image.height) else full

        val out = ByteArrayOutputStream()
        val maxBytes = if (hd) HD_MAX_JPEG_BYTES else MAX_JPEG_BYTES
        var quality = if (hd) HD_QUALITY else QUALITY
        do {
            out.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            quality -= 10
        } while (out.size() > maxBytes && quality >= 10)

        if (bmp !== full) bmp.recycle()
        full.recycle()
        return out.toByteArray()
    }

    override fun onDestroy() {
        running = false
        try { handler.removeCallbacksAndMessages(null) } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try {
            projectionCallback?.let { projection?.unregisterCallback(it) }
            projection?.stop()
        } catch (_: Exception) {}
        try { thread.quitSafely() } catch (_: Exception) {}
        if (status.startsWith("전송") || status.startsWith("화면 준비") || status.startsWith("시작")) status = "중지됨"
        super.onDestroy()
    }
}

/* ======================================================================
 * Firebase REST 클라이언트 (익명 로그인 + Realtime Database)
 * google-services.json 없이 API 키와 DB 주소만으로 동작합니다.
 * ====================================================================== */
class HttpEx(val code: Int, msg: String) : Exception("HTTP $code $msg")

class FbRest(private val apiKey: String, dbUrl: String) {
    private val base = dbUrl.trim().trimEnd('/')
    private var idToken = ""
    private var refreshToken = ""
    private var expiresAt = 0L
    var uid = ""
        private set

    fun signInAnonymously() {
        val res = call(
            "POST", "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$apiKey",
            "{\"returnSecureToken\":true}", "application/json"
        )
        val j = JSONObject(res)
        idToken = j.getString("idToken")
        refreshToken = j.getString("refreshToken")
        uid = j.getString("localId")
        expiresAt = System.currentTimeMillis() + j.getString("expiresIn").toLong() * 1000
    }

    private fun refresh() {
        val res = call(
            "POST", "https://securetoken.googleapis.com/v1/token?key=$apiKey",
            "grant_type=refresh_token&refresh_token=$refreshToken", "application/x-www-form-urlencoded"
        )
        val j = JSONObject(res)
        idToken = j.getString("id_token")
        refreshToken = j.getString("refresh_token")
        expiresAt = System.currentTimeMillis() + j.getString("expires_in").toLong() * 1000
    }

    fun ensureToken() {
        if (idToken.isEmpty()) signInAnonymously()
        else if (System.currentTimeMillis() > expiresAt - 5 * 60_000) refresh()
    }

    fun roomExists(code: String): Boolean {
        val r = call("GET", "$base/rooms/$code/meta.json?auth=$idToken", null, null)
        return r.trim() != "null"
    }

    fun get(path: String): String =
        call("GET", "$base/$path.json?auth=$idToken", null, null)

    fun put(path: String, json: String) {
        call("PUT", "$base/$path.json?auth=$idToken", json, "application/json")
    }

    private fun call(method: String, url: String, body: String?, contentType: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", contentType ?: "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpEx(code, text.take(120))
            return text
        } finally {
            c.disconnect()
        }
    }
}
