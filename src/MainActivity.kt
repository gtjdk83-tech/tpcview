package kr.classmonitor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        // ★ APK를 만들기 전에 본인 Firebase 값으로 바꾸세요 (앱 안에서도 수정 가능)
        const val DEFAULT_API_KEY = "AIzaSyCg3bFnIbV1fxYs3WjaeIx3ABPiuHeVYpw"
        const val DEFAULT_DB_URL = "https://tpc-view-default-rtdb.asia-southeast1.firebasedatabase.app"

        const val REQ_CAPTURE = 1001
        const val REQ_NOTI = 1002
    }

    private lateinit var etCode: EditText
    private lateinit var etName: EditText
    private lateinit var etApi: EditText
    private lateinit var etDb: EditText
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView
    private lateinit var settingsBox: LinearLayout

    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (CaptureService.running) {
                tvStatus.text = CaptureService.status
            }
            btnStart.visibility = if (CaptureService.running) View.GONE else View.VISIBLE
            btnStop.visibility = if (CaptureService.running) View.VISIBLE else View.GONE
            ui.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun input(hint: String, number: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint
        textSize = 20f
        setSingleLine()
        if (number) inputType = InputType.TYPE_CLASS_NUMBER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "화면 공유 (학생)"
            textSize = 26f
        })
        root.addView(TextView(this).apply {
            text = "선생님이 알려준 수업 코드와 내 번호를 입력하세요.\n5~10초마다 작은 화면 사진이 선생님께 전송됩니다."
            textSize = 15f
            setPadding(0, dp(6), 0, dp(10))
        })

        etCode = input("수업 코드 (숫자 6자리)", number = true)
        etName = input("번호 또는 이름(초성)").also {
            it.filters = arrayOf(android.text.InputFilter.LengthFilter(12))
            it.setText(prefs.getString("name", ""))
        }
        root.addView(etCode)
        root.addView(etName)

        btnStart = Button(this).apply { text = "공유 시작"; textSize = 20f }
        btnStop = Button(this).apply { text = "공유 중지"; textSize = 20f; visibility = View.GONE }
        root.addView(btnStart)
        root.addView(btnStop)

        tvStatus = TextView(this).apply { textSize = 16f; setPadding(0, dp(12), 0, dp(12)) }
        root.addView(tvStatus)

        // 서버 설정(평소에는 접어 둠)
        val btnSettings = Button(this).apply { text = "서버 설정 보기/숨기기"; textSize = 13f }
        settingsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        etApi = input("Firebase API 키").also { it.setText(prefs.getString("apiKey", DEFAULT_API_KEY)) }
        etDb = input("Realtime Database 주소").also { it.setText(prefs.getString("dbUrl", DEFAULT_DB_URL)) }
        settingsBox.addView(etApi)
        settingsBox.addView(etDb)
        btnSettings.setOnClickListener {
            settingsBox.visibility = if (settingsBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        root.addView(btnSettings)
        root.addView(settingsBox)

        setContentView(ScrollView(this).apply { addView(root) })

        btnStart.setOnClickListener { onStartClicked(prefs) }
        btnStop.setOnClickListener {
            stopService(Intent(this, CaptureService::class.java))
            tvStatus.text = "중지됨"
        }
    }

    private fun onStartClicked(prefs: android.content.SharedPreferences) {
        val code = etCode.text.toString().trim()
        val name = etName.text.toString().trim()
        val api = etApi.text.toString().trim()
        val db = etDb.text.toString().trim()
        if (code.length != 6) { toast("수업 코드는 숫자 6자리입니다"); return }
        if (name.isEmpty()) { toast("번호 또는 이름을 입력하세요"); return }
        if (api.isEmpty() || api.startsWith("여기에") || !db.startsWith("https://") || db.contains("프로젝트ID")) {
            toast("서버 설정(API 키, DB 주소)을 확인하세요")
            settingsBox.visibility = View.VISIBLE
            return
        }
        prefs.edit().putString("name", name).putString("apiKey", api).putString("dbUrl", db).apply()

        btnStart.isEnabled = false
        tvStatus.text = "수업 코드 확인 중…"
        Thread {
            try {
                val fb = FbRest(api, db)
                fb.signInAnonymously()
                val ok = fb.roomExists(code)
                runOnUiThread {
                    btnStart.isEnabled = true
                    if (ok) askCapture() else tvStatus.text = "수업 코드를 찾을 수 없습니다. 다시 확인하세요."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btnStart.isEnabled = true
                    tvStatus.text = "연결 실패: ${e.message}"
                }
            }
        }.start()
    }

    private fun askCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTI)
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            tvStatus.text = "화면 공유를 허용해야 시작할 수 있습니다."
            return
        }
        val svc = Intent(this, CaptureService::class.java)
            .putExtra("resultCode", resultCode)
            .putExtra("data", data)
            .putExtra("code", etCode.text.toString().trim())
            .putExtra("name", etName.text.toString().trim())
            .putExtra("apiKey", etApi.text.toString().trim())
            .putExtra("dbUrl", etDb.text.toString().trim())
        startForegroundService(svc)
        tvStatus.text = "시작하는 중…"
        // 학생이 바로 수업 화면으로 돌아가도록 앱을 뒤로 보냄
        ui.postDelayed({ moveTaskToBack(true) }, 800)
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
