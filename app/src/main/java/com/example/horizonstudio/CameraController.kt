package com.example.horizonstudio

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class CameraController(ctx: Context, private val probe: CameraProbe, private val gl: GlPipeline) {
    interface Callback {
        fun onOpened(route: Route, lens: LensCaps, mode: VideoMode)
        fun onFailed(message: String)
        fun onLive(text: String)
    }

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("HS-Cam").also { it.start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var generation = 0
    private var lastLive = 0L

    fun open(routes: List<Route>, vm: VideoMode, useOis: Boolean, cb: Callback) {
        handler.post {
            closeInternal()
            attempt(routes, 0, vm, useOis, cb, ++generation, StringBuilder())
        }
    }

    fun close() { handler.post { closeInternal() } }

    /** Синхронное закрытие (onPause). */
    fun closeBlocking() {
        val l = CountDownLatch(1)
        handler.post { closeInternal(); l.countDown() }
        l.await(3, TimeUnit.SECONDS)
    }

    private fun closeInternal() {
        generation++
        try { session?.close() } catch (_: Exception) { }
        try { device?.close() } catch (_: Exception) { }
        session = null; device = null
        gl.releaseCamera()
        surface = null
    }

    private fun attempt(routes: List<Route>, i: Int, vm: VideoMode, ois: Boolean, cb: Callback, gen: Int, log: StringBuilder) {
        if (gen != generation) return
        if (i >= routes.size) {
            cb.onFailed("Камера не запустилась.\n$log"); return
        }
        val route = routes[i]
        val lens = probe.lensCaps(route)
        val openCaps = probe.openCaps(route)
        if (lens == null || openCaps == null) { attempt(routes, i + 1, vm, ois, cb, gen, log); return }
        val zoom = when (route) { is Route.LogicalZoom -> route.zoom; is Route.Direct -> route.zoom; else -> null }
        val focalPx = lens.focalMm * (zoom ?: 1f).coerceAtMost(1f) * vm.w / lens.sensorW.coerceAtLeast(0.1f)
        val surf = try {
            gl.prepareCamera(vm.w, vm.h, openCaps.sensorOrientation, focalPx, lens.realtimeTimestamps)
        } catch (e: Exception) { cb.onFailed("GL: ${e.message}"); return }
        surface = surf

        fun fail(why: String) {
            if (gen != generation) return
            log.appendLine("• ${route.description}: $why")
            Log.w("HS-Cam", "route failed: ${route.description}: $why")
            try { session?.close() } catch (_: Exception) { }
            try { device?.close() } catch (_: Exception) { }
            session = null; device = null
            attempt(routes, i + 1, vm, ois, cb, gen, log)
        }

        try {
            mgr.openCamera(route.openId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != generation) { d.close(); return }
                    device = d
                    createSession(d, route, lens, openCaps, vm, ois, surf, cb, gen, ::fail)
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (device === d) fail("отключена") }
                override fun onError(d: CameraDevice, error: Int) { d.close(); if (device === d || device == null) fail("ошибка openCamera $error") }
            })
        } catch (e: Exception) { fail("openCamera: ${e.javaClass.simpleName} ${e.message}") }
    }

    private fun createSession(
        d: CameraDevice, route: Route, lens: LensCaps, openCaps: LensCaps, vm: VideoMode, ois: Boolean,
        surf: Surface, cb: Callback, gen: Int, fail: (String) -> Unit
    ) {
        val oc = OutputConfiguration(surf)
        if (route is Route.Physical) oc.setPhysicalCameraId(route.physicalId)
        val sc = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(oc), executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != generation) { s.close(); return }
                    session = s
                    try {
                        val req = buildRequest(d, route, openCaps, vm, ois, surf)
                        s.setRepeatingRequest(req, captureCb(cb, gen), handler)
                    } catch (e: Exception) { fail("setRepeatingRequest: ${e.javaClass.simpleName} ${e.message}"); return }
                    waitFrames(gen, 0, route, lens, vm, cb, fail)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { fail("сессия не сконфигурирована (комбинация потока/объектива не поддерживается)") }
            })
        try { d.createCaptureSession(sc) } catch (e: Exception) { fail("createCaptureSession: ${e.javaClass.simpleName} ${e.message}") }
    }

    private fun buildRequest(d: CameraDevice, route: Route, openCaps: LensCaps, vm: VideoMode, ois: Boolean, surf: Surface): CaptureRequest {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(surf)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        val range: Range<Int>? = openCaps.aeRanges.filter { it.upper == vm.fps }.maxByOrNull { it.lower }
        if (range != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        // Аппаратную электронную стабилизацию HAL выключаем: иначе она сдвигает кадр, о чём гироскоп не знает.
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (openCaps.hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (ois) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
        val zoom = when (route) { is Route.LogicalZoom -> route.zoom; is Route.Direct -> route.zoom; else -> null }
        if (zoom != null && openCaps.zoomMin != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        return b.build()
    }

    private fun captureCb(cb: Callback, gen: Int) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val now = SystemClock.elapsedRealtime()
            if (gen != generation || now - lastLive < 700) return
            lastLive = now
            val ois = res.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
            val eis = res.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
            val phys = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            val focal = res.get(CaptureResult.LENS_FOCAL_LENGTH)
            val exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val zr = res.get(CaptureResult.CONTROL_ZOOM_RATIO)
            cb.onLive(
                "OIS в кадре: " + (when (ois) { 1 -> "ВКЛ"; 0 -> "выкл"; else -> "нет данных" }) +
                    " · HAL-EIS: " + (when (eis) { 0 -> "выкл"; 1 -> "вкл"; else -> "нет данных" }) +
                    " · активный физ. id: ${phys ?: "—"} · фокус ${focal ?: "?"} мм · zoom ${zr ?: "—"}" +
                    " · выдержка ${exp?.let { "%.1f мс".format(it / 1e6) } ?: "?"}"
            )
        }
    }

    /** Проверяем, что кадры реально идут; иначе считаем маршрут нерабочим и пробуем следующий. */
    private fun waitFrames(gen: Int, n: Int, route: Route, lens: LensCaps, vm: VideoMode, cb: Callback, fail: (String) -> Unit) {
        if (gen != generation) return
        if (gl.frameCount > 3) { cb.onOpened(route, lens, vm); return }
        if (n > 20) { fail("кадры не приходят"); return }
        handler.postDelayed({ waitFrames(gen, n + 1, route, lens, vm, cb, fail) }, 150)
    }

    fun release() { closeBlocking(); thread.quitSafely() }
}
