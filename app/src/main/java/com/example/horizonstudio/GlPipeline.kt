package com.example.horizonstudio

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class StabMode { STEADY, HORIZON }

/**
 * GPU-конвейер: кадр камеры (внешняя текстура) -> шейдер с коррекцией по гироскопу ->
 *  (а) предпросмотр, (б) входная Surface MediaCodec. Поэтому коррекция попадает в записанный файл.
 *
 * Системы координат: "буфер" — изображение сенсора как приходит в SurfaceTexture
 * (bx вправо, by вверх, bz к наблюдателю). Камера смотрит вдоль -bz.
 */
class GlPipeline(private val gyro: GyroTracker) {
    companion object {
        private const val TAG = "HS-GL"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VS = """
attribute vec2 aPos;
uniform mat2 uRot;
uniform vec2 uFit;
uniform float uAspect;
varying vec2 vNdc;
void main() {
    vec2 p = uRot * vec2(aPos.x * uAspect, aPos.y);
    gl_Position = vec4(p * uFit, 0.0, 1.0);
    vNdc = aPos;
}
"""
        private const val FS = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vNdc;
uniform samplerExternalOES uTex;
uniform mat4 uStM;
uniform mat3 uR;
uniform vec2 uTan;
uniform float uZoom;
void main() {
    vec3 d = uR * vec3(vNdc * uTan / uZoom, -1.0);
    vec2 p = (d.xy / (-d.z)) / uTan;
    vec2 t = p * 0.5 + 0.5;
    vec2 tc = (uStM * vec4(t, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uTex, tc);
}
"""
    }

    // ---- параметры, задаваемые из UI/камеры ----
    @Volatile var mode: StabMode = StabMode.HORIZON
    @Volatile var invertHorizon = false
    @Volatile var onFps: ((Float) -> Unit)? = null
    @Volatile var frameCount = 0L; private set
    @Volatile var encStartNs = -1L; private set
    @Volatile var liveRollDeg = 0f; private set
    @Volatile var currentZoom = 1f; private set

    private val thread = HandlerThread("HS-GL").also { it.start() }
    private val h = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encEgl: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var aPos = 0
    private var uRot = 0; private var uFit = 0; private var uAspect = 0
    private var uStM = 0; private var uR = 0; private var uTan = 0; private var uZoom = 0; private var uTex = 0
    private var texId = 0
    private var st: SurfaceTexture? = null
    private val stM = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    // параметры текущего потока камеры
    private var camW = 1920; private var camH = 1080
    private var sensorOrientation = 90
    private var focalPx = 1500f
    private var realtimeTs = true

    // состояние стабилизации
    private val qAct = DoubleArray(4)
    private var qVirt = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private var virtInit = false
    private var lastTs = 0L
    private var lastAlpha = 0.0
    private var liveHint = 90
    @Volatile private var lockedHint = -1
    private val warp = DoubleArray(9)
    private val warpF = FloatArray(9)

    // fps
    private var fpsT0 = 0L; private var fpsN = 0

    private fun <T> sync(block: () -> T): T {
        var result: Any? = null
        var err: Throwable? = null
        val latch = CountDownLatch(1)
        h.post {
            try { result = block() } catch (t: Throwable) { err = t }
            latch.countDown()
        }
        if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("GL thread timeout")
        err?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    fun init() = sync {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(display, v, 0, v, 1)
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0)
        config = cfgs[0] ?: throw IllegalStateException("EGL config not found")
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        program = buildProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uRot = GLES20.glGetUniformLocation(program, "uRot")
        uFit = GLES20.glGetUniformLocation(program, "uFit")
        uAspect = GLES20.glGetUniformLocation(program, "uAspect")
        uStM = GLES20.glGetUniformLocation(program, "uStM")
        uR = GLES20.glGetUniformLocation(program, "uR")
        uTan = GLES20.glGetUniformLocation(program, "uTan")
        uZoom = GLES20.glGetUniformLocation(program, "uZoom")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        Unit
    }

    private fun buildProgram(): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, VS))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, FS))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    /** Создаёт поток камеры нужного размера. Возвращает Surface для Camera2. */
    fun prepareCamera(w: Int, h2: Int, sensorOrient: Int, focalPxValue: Float, realtime: Boolean): Surface = sync {
        releaseCameraInternal()
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        camW = w; camH = h2; sensorOrientation = sensorOrient; focalPx = focalPxValue; realtimeTs = realtime
        virtInit = false; frameCount = 0; fpsT0 = 0; fpsN = 0
        val s = SurfaceTexture(texId)
        s.setDefaultBufferSize(w, h2)
        s.setOnFrameAvailableListener({ onFrame() }, h)
        st = s
        Surface(s)
    }

    fun releaseCamera() { try { sync { releaseCameraInternal() } } catch (_: Exception) { } }

    private fun releaseCameraInternal() {
        st?.setOnFrameAvailableListener(null)
        st?.release(); st = null
        if (texId != 0) { GLES20.glDeleteTextures(1, intArrayOf(texId), 0); texId = 0 }
    }

    fun setPreview(surface: Surface?) = sync {
        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, previewEgl); previewEgl = EGL14.EGL_NO_SURFACE
        }
        if (surface != null && surface.isValid) {
            previewEgl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        }
        Unit
    }

    /** Подключить входную Surface энкодера. hint — поворот по часовой (0/90/180/270) для Steady Shot. */
    fun startEncoding(surface: Surface, hint: Int) = sync {
        encStartNs = -1L
        lockedHint = hint
        encEgl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        Unit
    }

    fun stopEncoding(done: () -> Unit) {
        h.post {
            if (encEgl != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                EGL14.eglDestroySurface(display, encEgl)
                encEgl = EGL14.EGL_NO_SURFACE
            }
            lockedHint = -1
            try { done() } catch (e: Exception) { Log.w(TAG, "stop done failed", e) }
        }
    }

    /** Поворот, который будет записан в метаданные файла (только Steady Shot; Horizon Lock всегда 0). */
    fun hintForRecording(): Int = if (mode == StabMode.HORIZON) 0 else liveHint

    // ---------------------------------------------------------------- кадр

    private fun onFrame() {
        val s = st ?: return
        try { s.updateTexImage() } catch (e: Exception) { return }
        s.getTransformMatrix(stM)
        val arrival = SystemClock.elapsedRealtimeNanos()
        val ts = if (realtimeTs) s.timestamp else arrival
        frameCount++

        computeWarp(ts)

        val m = mode
        val rot = if (m == StabMode.HORIZON) 0 else (if (lockedHint >= 0) lockedHint else liveHint)

        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            try {
                draw(previewEgl, rot)
                EGL14.eglSwapInterval(display, 0)
                EGL14.eglSwapBuffers(display, previewEgl)
            } catch (e: Exception) { Log.w(TAG, "preview draw", e) }
        }
        if (encEgl != EGL14.EGL_NO_SURFACE) {
            try {
                if (encStartNs < 0) encStartNs = ts
                draw(encEgl, 0) // в файл пишется кадр в ориентации буфера; поворот Steady Shot идёт метаданными (hint)
                EGLExt.eglPresentationTimeANDROID(display, encEgl, ts - encStartNs)
                EGL14.eglSwapBuffers(display, encEgl)
            } catch (e: Exception) { Log.w(TAG, "encoder draw", e) }
        }

        fpsN++
        if (fpsT0 == 0L) fpsT0 = arrival
        if (arrival - fpsT0 >= 1_000_000_000L) {
            onFps?.invoke(fpsN * 1e9f / (arrival - fpsT0)); fpsT0 = arrival; fpsN = 0
        }
    }

    private fun draw(surf: EGLSurface, rotDeg: Int) {
        EGL14.eglMakeCurrent(display, surf, surf, context)
        val wh = IntArray(1); val hh = IntArray(1)
        EGL14.eglQuerySurface(display, surf, EGL14.EGL_WIDTH, wh, 0)
        EGL14.eglQuerySurface(display, surf, EGL14.EGL_HEIGHT, hh, 0)
        val sw = max(1, wh[0]); val sh = max(1, hh[0])
        GLES20.glViewport(0, 0, sw, sh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val r = camW.toFloat() / camH
        val quarter = (rotDeg / 90) % 2 == 1
        val ex = if (quarter) 1f else r
        val ey = if (quarter) r else 1f
        val b = sw.toFloat() / sh
        val k = min(b / ex, 1f / ey)
        val rad = Math.toRadians(rotDeg.toDouble())
        val c = cos(rad).toFloat(); val s = sin(rad).toFloat()

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniformMatrix4fv(uStM, 1, false, stM, 0)
        GLES20.glUniformMatrix3fv(uR, 1, false, warpF, 0)
        GLES20.glUniform2f(uTan, camW / (2f * focalPx), camH / (2f * focalPx))
        GLES20.glUniform1f(uZoom, currentZoom)
        GLES20.glUniform1f(uAspect, r)
        GLES20.glUniformMatrix2fv(uRot, 1, false, floatArrayOf(c, -s, s, c), 0)
        GLES20.glUniform2f(uFit, k / b, k)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    // ---------------------------------------------------------------- математика коррекции

    /**
     * Угол (град, по часовой) от "верха буфера" до направления "вверх по гравитации" в изображении сенсора.
     * null — камера смотрит почти вертикально, угол не определён.
     */
    private fun gravityAngle(q: DoubleArray): Double? {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        // третья строка матрицы device->world: "мировое вверх" в координатах устройства
        val gx = 2 * (x * z - y * w)
        val gy = 2 * (y * z + x * w)
        if (hypot(gx, gy) < 0.15) return null
        val so = Math.toRadians(sensorOrientation.toDouble())
        val cs = cos(so); val sn = sin(so)
        val bx = gx * cs - gy * sn
        val by = gx * sn + gy * cs
        return atan2(bx, by)
    }

    private fun computeWarp(ts: Long) {
        val ok = gyro.orientationAt(ts, qAct)
        if (!ok) { setIdentity(); return }
        val ang = gravityAngle(qAct)
        if (ang != null) {
            lastAlpha = ang
            val deg = Math.toDegrees(ang)
            liveRollDeg = deg.toFloat()
            val k = Math.round(deg / 90.0).toInt()
            liveHint = (((-k * 90) % 360) + 360) % 360
        }
        when (mode) {
            StabMode.HORIZON -> horizonWarp()
            StabMode.STEADY -> steadyWarp(ts)
        }
        for (r in 0..2) for (c in 0..2) warpF[c * 3 + r] = warp[r * 3 + c].toFloat() // row-major -> column-major
    }

    private fun setIdentity() {
        for (i in 0..8) warp[i] = if (i % 4 == 0) 1.0 else 0.0
        currentZoom = 1f
        for (r in 0..2) for (c in 0..2) warpF[c * 3 + r] = warp[r * 3 + c].toFloat()
    }

    /** Horizon Lock: поворот изображения вокруг оптической оси на угол крена + масштаб, чтобы рамка не выходила за кадр. */
    private fun horizonWarp() {
        val a = if (invertHorizon) -lastAlpha else lastAlpha
        val c = cos(a); val s = sin(a)
        warp[0] = c; warp[1] = s; warp[2] = 0.0
        warp[3] = -s; warp[4] = c; warp[5] = 0.0
        warp[6] = 0.0; warp[7] = 0.0; warp[8] = 1.0
        val r = camW.toDouble() / camH
        currentZoom = ((abs(c) + r * abs(s)) * 1.005).toFloat()
    }

    /** Steady Shot: виртуальная камера плавно следует за реальной, разницу компенсирует гомография (3 оси). */
    private fun steadyWarp(ts: Long) {
        val tanX = camW / (2.0 * focalPx)
        val tanY = camH / (2.0 * focalPx)
        val zoom = 1.12
        val m = 1 - 1 / zoom
        val limX = atan(m * tanY) * 0.8          // тангаж
        val limY = atan(m * tanX) * 0.8          // рыскание
        val limZ = ((zoom - 1) / (camW.toDouble() / camH)) * 0.8 // крен

        if (!virtInit) { qVirt = qAct.copyOf(); virtInit = true; lastTs = ts }
        val dt = ((ts - lastTs) / 1e9).coerceIn(0.0, 0.1)
        lastTs = ts
        val tau = 0.30
        qVirt = Quat.nlerp(qVirt, qAct, 1 - exp(-dt / tau))

        // ошибка: поворот реальной камеры -> виртуальной, в координатах устройства
        val e = Quat.mul(Quat.conj(qAct), qVirt)
        val rv = Quat.toRotVec(e)
        // в координаты буфера (поворот вокруг z на угол ориентации сенсора)
        val so = Math.toRadians(sensorOrientation.toDouble())
        val cs = cos(so); val sn = sin(so)
        val bx = (cs * rv[0] - sn * rv[1]).coerceIn(-limX, limX)
        val by = (sn * rv[0] + cs * rv[1]).coerceIn(-limY, limY)
        val bz = rv[2].coerceIn(-limZ, limZ)
        val rvb = doubleArrayOf(bx, by, bz)
        Quat.rotVecToMatrix(rvb, warp)
        currentZoom = zoom.toFloat()
        // обновить состояние виртуальной камеры с учётом ограничения
        val back = doubleArrayOf(cs * bx + sn * by, -sn * bx + cs * by, bz)
        qVirt = Quat.normalize(Quat.mul(qAct, Quat.fromRotVec(back)))
    }

    fun release() {
        try {
            sync {
                releaseCameraInternal()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (previewEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewEgl)
                if (encEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encEgl)
                EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                Unit
            }
        } catch (_: Exception) { }
        thread.quitSafely()
    }
}
