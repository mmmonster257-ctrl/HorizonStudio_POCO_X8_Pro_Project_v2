package com.example.horizonstudio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()

    private lateinit var gyro: GyroTracker
    private lateinit var gl: GlPipeline
    private var probe: CameraProbe? = null
    private var cam: CameraController? = null
    private lateinit var recorder: VideoRecorder

    private lateinit var surfaceView: SurfaceView
    private lateinit var statusPill: TextView
    private lateinit var timerText: TextView
    private lateinit var recordButton: RecordButton
    private lateinit var warning: TextView
    private lateinit var veil: View
    private val lensViews = HashMap<Lens, TextView>()
    private val modeViews = HashMap<StabMode, TextView>()
    private val formatViews = HashMap<VideoMode, TextView>()

    private var surfaceReady = false
    private var permsOk = false
    private var cameraReady = false
    private var lens = Lens.MAIN
    private var stab = StabMode.HORIZON
    private var vm: VideoMode? = null
    private var useOis = true
    private var measuredFps = 0f
    private var liveText = ""
    private var routeText = ""
    private var recStart = 0L

    private val yellow = Color.rgb(255, 214, 10)
    private val panel = Color.argb(150, 28, 28, 30)

    private val prefs by lazy { getSharedPreferences("hs", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gyro = GyroTracker(this)
        gl = GlPipeline(gyro)
        try { gl.init() } catch (e: Exception) { Toast.makeText(this, "OpenGL: ${e.message}", Toast.LENGTH_LONG).show(); finish(); return }
        recorder = VideoRecorder(this, gl)
        gl.invertHorizon = prefs.getBoolean("invert", false)
        useOis = prefs.getBoolean("ois", true)
        gl.onFps = { f -> measuredFps = f; ui.post { refreshStatus() } }
        buildUi()
        permsOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!permsOk) requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
        else initProbe()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        permsOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (permsOk) { initProbe(); startIfReady() } else toast("Без доступа к камере приложение работать не может")
    }

    private fun initProbe() {
        if (probe != null) return
        val p = CameraProbe(this)
        try { p.run() } catch (e: Exception) { toast("Опрос камер: ${e.message}") }
        probe = p
        cam = CameraController(this, p, gl)
        // формат по умолчанию — лучший из доступных у основной камеры
        refreshFormats()
        if (!gyro.available) showWarning("Нет датчика ориентации: Horizon Lock и Steady Shot работать не будут")
    }

    // ---------------------------------------------------------------- жизненный цикл

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        gyro.start()
        startIfReady()
    }

    override fun onPause() {
        if (recorder.active) stopRecording()
        cam?.closeBlocking()
        cameraReady = false
        gyro.stop()
        super.onPause()
    }

    override fun onDestroy() {
        cam?.release()
        gl.release()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
    }

    private fun startIfReady() {
        if (!surfaceReady || !permsOk || probe == null) return
        applyCamera()
    }

    // ---------------------------------------------------------------- камера

    private fun routes() = probe?.routesFor(lens) ?: emptyList()

    private fun supportedFor(l: Lens): Set<VideoMode> {
        val p = probe ?: return emptySet()
        val r = p.routesFor(l).firstOrNull() ?: return emptySet()
        return p.lensCaps(r)?.supported ?: emptySet()
    }

    private fun refreshFormats() {
        val sup = supportedFor(lens)
        if (vm == null || vm !in sup) vm = CameraProbe.CANDIDATES.firstOrNull { it in sup }
        for ((m, v) in formatViews) {
            val ok = m in sup
            v.alpha = if (ok) 1f else 0.3f
            styleChip(v, m == vm && ok)
        }
        for ((l, v) in lensViews) {
            val has = probe?.routesFor(l)?.isNotEmpty() == true
            v.alpha = if (has) 1f else 0.3f
            styleLens(v, l == lens)
        }
    }

    private fun applyCamera() {
        val c = cam ?: return
        val mode = vm
        val r = routes()
        if (mode == null || r.isEmpty()) {
            showWarning("Для ${lens.label} не найден работающий режим съёмки. См. диагностику (i)."); return
        }
        hideWarning()
        cameraReady = false
        veil.animate().alpha(0.7f).setDuration(180).start()
        gl.mode = stab
        routeText = "${lens.label} · ${r.first().description}"
        c.open(r, mode, useOis, object : CameraController.Callback {
            override fun onOpened(route: Route, lens: LensCaps, mode: VideoMode) {
                ui.post {
                    cameraReady = true
                    veil.animate().alpha(0f).setDuration(450).start()
                    routeText = "${this@MainActivity.lens.label} · ${route.description}"
                    if (route != r.first()) showWarning("Основной маршрут не сработал, используется: ${route.description}")
                    refreshStatus()
                }
            }
            override fun onFailed(message: String) { ui.post { veil.animate().alpha(0f).setDuration(200).start(); showWarning(message) } }
            override fun onLive(text: String) { liveText = text }
        })
        refreshStatus()
    }

    // ---------------------------------------------------------------- запись

    private fun toggleRecord() {
        recordButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (recorder.active) { stopRecording(); return }
        val mode = vm
        if (!cameraReady || mode == null) { toast("Камера ещё запускается"); return }
        if (!gyro.available) { toast("Нет датчика ориентации — стабилизация невозможна") }
        val hint = gl.hintForRecording()
        val err = recorder.start(mode, hint, true)
        if (err != null) { toast("Запись не началась: $err"); return }
        recStart = SystemClock.elapsedRealtime()
        recordButton.setRecording(true)
        setControlsEnabled(false)
        tickTimer()
    }

    private fun stopRecording() {
        recordButton.setRecording(false)
        timerText.visibility = View.INVISIBLE
        recorder.stop { uri, err ->
            ui.post {
                setControlsEnabled(true)
                if (err == null && uri != null) toast("Сохранено в Галерее: Movies/HorizonStudio")
                else toast("Ошибка сохранения: $err")
            }
        }
    }

    private fun tickTimer() {
        if (!recorder.active) return
        val s = (SystemClock.elapsedRealtime() - recStart) / 1000
        timerText.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
        timerText.visibility = View.VISIBLE
        ui.postDelayed({ tickTimer() }, 500)
    }

    private fun setControlsEnabled(on: Boolean) {
        val a = if (on) 1f else 0.35f
        lensViews.values.forEach { it.isEnabled = on; it.alpha = a }
        modeViews.values.forEach { it.isEnabled = on; it.alpha = a }
        formatViews.values.forEach { it.isEnabled = on }
        if (on) refreshFormats() else formatViews.values.forEach { it.alpha = 0.35f }
    }

    // ---------------------------------------------------------------- UI

    private fun refreshStatus() {
        val m = vm
        val fpsText = if (measuredFps > 0) String.format(Locale.US, "%.1f", measuredFps) else "—"
        val rec = if (recorder.active) " · ● REC" else ""
        statusPill.text = (m?.label ?: "—") + " · измерено $fpsText fps" +
            (if (stab == StabMode.HORIZON) " · Horizon Lock" else " · Steady Shot") + rec
    }

    private fun showWarning(t: String) { warning.text = t; warning.visibility = View.VISIBLE }
    private fun hideWarning() { warning.visibility = View.GONE }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.create("sans-serif", Typeface.NORMAL)
        gravity = Gravity.CENTER; includeFontPadding = false
    }

    private fun styleChip(v: TextView, selected: Boolean) {
        v.background = rounded(if (selected) yellow else panel, dp(18))
        v.setTextColor(if (selected) Color.BLACK else Color.WHITE)
    }

    private fun styleLens(v: TextView, selected: Boolean) {
        v.background = rounded(if (selected) Color.argb(220, 20, 20, 22) else Color.TRANSPARENT, dp(22))
        v.setTextColor(if (selected) yellow else Color.WHITE)
    }

    private fun styleSeg(v: TextView, selected: Boolean) {
        v.background = rounded(if (selected) Color.WHITE else Color.TRANSPARENT, dp(18))
        v.setTextColor(if (selected) Color.BLACK else Color.argb(210, 255, 255, 255))
    }

    private fun pop(v: View) { v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70).withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { gl.setPreview(h.surface); surfaceReady = true; startIfReady() }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { gl.setPreview(h.surface) }
            override fun surfaceDestroyed(h: SurfaceHolder) { surfaceReady = false; gl.setPreview(null) }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        veil = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f; isClickable = false }
        root.addView(veil, FrameLayout.LayoutParams(-1, -1))

        // верхняя панель
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(36), dp(16), 0) }
        val topRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = label("HORIZON STUDIO", 12f, Color.WHITE, true).apply { letterSpacing = 0.18f; gravity = Gravity.START }
        topRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val info = label("i", 16f, Color.WHITE, true).apply {
            background = rounded(panel, dp(18)); setOnClickListener { pop(it); showDiagnostics() }
        }
        topRow.addView(info, LinearLayout.LayoutParams(dp(36), dp(36)))
        top.addView(topRow)
        statusPill = label("", 11f, Color.WHITE).apply { background = rounded(panel, dp(14)); setPadding(dp(12), dp(7), dp(12), dp(7)) }
        top.addView(statusPill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10); gravity = Gravity.CENTER_HORIZONTAL })
        warning = label("", 11f, Color.rgb(255, 214, 10)).apply {
            background = rounded(Color.argb(200, 40, 30, 0), dp(12)); setPadding(dp(12), dp(8), dp(12), dp(8)); visibility = View.GONE
        }
        top.addView(warning, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8); gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // нижняя панель
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(24), dp(16), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(230, 0, 0, 0)))
        }
        timerText = label("", 14f, Color.rgb(255, 69, 58), true).apply { visibility = View.INVISIBLE }
        bottom.addView(timerText, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })

        // форматы
        val formats = LinearLayout(this).apply { gravity = Gravity.CENTER }
        for (m in CameraProbe.CANDIDATES) {
            val v = label(m.label.replace(" ", "·"), 12f, Color.WHITE, true).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    if (m !in supportedFor(lens)) { toast("${m.label}: объектив ${lens.label} этого не поддерживает (см. диагностику)"); return@setOnClickListener }
                    pop(it); vm = m; refreshFormats(); applyCamera()
                }
            }
            formatViews[m] = v
            formats.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
        bottom.addView(formats)

        // объективы
        val lensRow = LinearLayout(this).apply { gravity = Gravity.CENTER; background = rounded(panel, dp(26)); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        for (l in Lens.values()) {
            val v = label(l.label, 14f, Color.WHITE, true).apply {
                setOnClickListener {
                    if (!isEnabled || l == lens) return@setOnClickListener
                    if (probe?.routesFor(l)?.isEmpty() != false) { toast("Объектив ${l.label} недоступен через Camera2 на этом устройстве"); return@setOnClickListener }
                    pop(it); performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    lens = l; refreshFormats(); applyCamera()
                }
            }
            lensViews[l] = v
            lensRow.addView(v, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(2); marginEnd = dp(2) })
        }
        bottom.addView(lensRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })

        // режимы
        val seg = LinearLayout(this).apply { gravity = Gravity.CENTER; background = rounded(panel, dp(22)); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        for ((m, name) in listOf(StabMode.STEADY to "Steady Shot", StabMode.HORIZON to "Horizon Lock")) {
            val v = label(name, 13f, Color.WHITE, true).apply {
                setPadding(dp(18), dp(9), dp(18), dp(9))
                setOnClickListener {
                    if (!isEnabled || m == stab) return@setOnClickListener
                    pop(it); stab = m; gl.mode = m
                    modeViews.forEach { (k, tv) -> styleSeg(tv, k == stab) }
                    refreshStatus()
                }
            }
            modeViews[m] = v
            styleSeg(v, m == stab)
            seg.addView(v, LinearLayout.LayoutParams(-2, -2))
        }
        bottom.addView(seg, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })

        recordButton = RecordButton(this).apply { setOnClickListener { toggleRecord() } }
        bottom.addView(recordButton, LinearLayout.LayoutParams(dp(78), dp(78)).apply { topMargin = dp(16) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)
        for ((l, v) in lensViews) styleLens(v, l == lens)
        for ((m, v) in formatViews) styleChip(v, false)
        refreshStatus()
    }

    // ---------------------------------------------------------------- диагностика

    private fun showDiagnostics() {
        val p = probe
        val sb = StringBuilder()
        sb.appendLine("HORIZON STUDIO — диагностика")
        sb.appendLine("Устройство: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
        sb.appendLine("Датчик ориентации: ${gyro.description}, фактически ≈ ${"%.0f".format(gyro.effectiveRateHz)} Гц")
        sb.appendLine("Сейчас: $routeText")
        sb.appendLine("Формат: ${vm?.label ?: "—"}, измеренная частота кадров: ${"%.1f".format(measuredFps)}")
        sb.appendLine("Live: $liveText")
        if (recorder.info.isNotEmpty()) sb.appendLine("Кодек: ${recorder.info}")
        sb.appendLine("Угол крена (градусы): ${"%.1f".format(gl.liveRollDeg)}, масштаб кропа: ${"%.2f".format(gl.currentZoom)}")
        sb.appendLine()
        sb.append(p?.report ?: "Камеры ещё не опрошены (нет разрешения).")

        val tv = TextView(this).apply {
            text = sb.toString(); textSize = 10.5f; typeface = Typeface.MONOSPACE; setTextColor(Color.WHITE); setTextIsSelectable(true)
        }
        val ois = CheckBox(this).apply { text = "Включать аппаратный OIS (если есть)"; isChecked = useOis; setTextColor(Color.WHITE) }
        val inv = CheckBox(this).apply { text = "Инвертировать коррекцию горизонта (если уходит не в ту сторону)"; isChecked = gl.invertHorizon; setTextColor(Color.WHITE) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(8))
            addView(ois); addView(inv)
            addView(ScrollView(this@MainActivity).apply { addView(tv) }, LinearLayout.LayoutParams(-1, dp(420)))
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(box)
            .setPositiveButton("Копировать") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("HorizonStudio", sb.toString()))
                toast("Отчёт скопирован")
            }
            .setNegativeButton("Закрыть") { _, _ ->
                val oisChanged = ois.isChecked != useOis
                useOis = ois.isChecked; gl.invertHorizon = inv.isChecked
                prefs.edit().putBoolean("ois", useOis).putBoolean("invert", gl.invertHorizon).apply()
                if (oisChanged && !recorder.active) applyCamera()
            }
            .show()
    }
}
