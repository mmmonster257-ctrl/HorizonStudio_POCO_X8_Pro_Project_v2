package com.example.horizonstudio

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Range
import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot

data class VideoMode(val w: Int, val h: Int, val fps: Int) {
    val label: String get() = (if (w >= 3840) "4K" else "1080p") + " $fps"
}

enum class Lens(val label: String) { ULTRAWIDE("0.6"), MAIN("1×") }

/** Способ получить кадры с нужного объектива. */
sealed class Route {
    abstract val openId: String
    abstract val description: String

    /** Объектив доступен как отдельный camera id (или это основная логическая камера). */
    data class Direct(val id: String, val zoom: Float?) : Route() {
        override val openId get() = id
        override val description get() = "camera id $id напрямую"
    }

    /** Физический объектив внутри логической камеры, отдельный поток (setPhysicalCameraId). */
    data class Physical(val logicalId: String, val physicalId: String) : Route() {
        override val openId get() = logicalId
        override val description get() = "физический объектив id $physicalId через логическую камеру $logicalId"
    }

    /** Логическая камера, переключение объектива через CONTROL_ZOOM_RATIO (решает драйвер). */
    data class LogicalZoom(val logicalId: String, val zoom: Float) : Route() {
        override val openId get() = logicalId
        override val description get() = "логическая камера $logicalId, zoom ratio $zoom (объектив выбирает драйвер)"
    }
}

data class LensCaps(
    val id: String,
    val logicalId: String?,          // не null, если это физическая камера внутри логической
    val topLevel: Boolean,           // можно открыть через openCamera
    val physicalIds: Set<String>,
    val focalMm: Float,
    val equiv35: Float,
    val sensorW: Float,
    val sensorH: Float,
    val sensorOrientation: Int,
    val oisModes: List<Int>,
    val hwVideoStabModes: List<Int>,
    val zoomMin: Float?,
    val zoomMax: Float?,
    val realtimeTimestamps: Boolean,
    val aeRanges: List<Range<Int>>,
    val supported: Set<VideoMode>,
    val report: String
) {
    val hasOis get() = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
}

/** Опрашивает Camera2 и честно выясняет, что умеет железо. */
class CameraProbe(ctx: Context) {
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val lenses = ArrayList<LensCaps>()
    private val reportSb = StringBuilder()
    val report: String get() = reportSb.toString()

    companion object {
        val CANDIDATES = listOf(VideoMode(3840, 2160, 60), VideoMode(3840, 2160, 30), VideoMode(1920, 1080, 60), VideoMode(1920, 1080, 30))
    }

    fun run() {
        lenses.clear(); reportSb.clear()
        val topIds = mgr.cameraIdList.toList()
        reportSb.appendLine("Camera IDs: $topIds")
        val physicalToLogical = LinkedHashMap<String, String>()
        for (id in topIds) {
            try {
                val c = mgr.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    reportSb.appendLine("id $id: не задняя, пропущена"); continue
                }
                val phys = c.physicalCameraIds
                lenses += build(id, null, true, c, phys)
                for (p in phys) if (p !in topIds) physicalToLogical[p] = id
            } catch (e: Exception) {
                reportSb.appendLine("id $id: ошибка ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        for ((p, logical) in physicalToLogical) {
            try {
                lenses += build(p, logical, false, mgr.getCameraCharacteristics(p), emptySet())
            } catch (e: Exception) {
                reportSb.appendLine("физ. id $p (в $logical): характеристики недоступны: ${e.javaClass.simpleName}")
            }
        }
        val main = pickMain()
        reportSb.appendLine()
        reportSb.appendLine("Основная (1×): ${main?.id ?: "не найдена"}")
        for (l in Lens.values()) {
            reportSb.appendLine("Маршруты ${l.label}: " + routesFor(l).joinToString(" | ") { it.description }.ifEmpty { "нет" })
        }
    }

    private fun build(id: String, logicalId: String?, top: Boolean, c: CameraCharacteristics, phys: Set<String>): LensCaps {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sw = size?.width ?: 0f
        val sh = size?.height ?: 0f
        val equiv = if (sw > 0 && sh > 0) focal * 43.27f / hypot(sw, sh) else 0f
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() ?: emptyList()
        val eis = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList() ?: emptyList()
        val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val rt = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()

        val sb = StringBuilder()
        sb.appendLine("── id $id " + (if (logicalId != null) "(физическая в $logicalId)" else if (phys.isNotEmpty()) "(логическая, физ. $phys)" else "(одиночная)"))
        sb.appendLine("  фокус ${"%.2f".format(focal)} мм, экв. ≈ ${"%.1f".format(equiv)} мм, сенсор ${sw}×${sh} мм, ориентация ${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}°")
        sb.appendLine("  OIS режимы: $ois (1 = доступен)   EIS режимы HAL: $eis")
        sb.appendLine("  zoom ratio: ${zr?.lower}..${zr?.upper}   timestamp realtime: $rt   caps: $caps")
        sb.appendLine("  AE fps диапазоны: $ranges")
        val supported = LinkedHashSet<VideoMode>()
        for (m in CANDIDATES) {
            val hasSize = sizes.any { it.width == m.w && it.height == m.h }
            val minDur = if (hasSize) map?.getOutputMinFrameDuration(SurfaceTexture::class.java, Size(m.w, m.h)) ?: 0L else 0L
            val durOk = minDur <= 0L || minDur <= (1e9 / m.fps * 1.03).toLong()
            val rangeOk = ranges.any { it.upper == m.fps }
            val codec = codecOk(m)
            val ok = hasSize && durOk && rangeOk && codec
            if (ok) supported += m
            sb.appendLine("  ${m.label}: размер=${hasSize.mark()} minFrame=${if (minDur > 0) "%.1f мс".format(minDur / 1e6) else "?"}${durOk.mark()} AE-диапазон=${rangeOk.mark()} аппаратный кодек=${codec.mark()} → ${if (ok) "ДА" else "нет"}")
        }
        val report = sb.toString()
        reportSb.append(report)
        return LensCaps(
            id, logicalId, top, phys, focal, equiv, sw, sh,
            c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            ois, eis, zr?.lower, zr?.upper, rt, ranges, supported, report
        )
    }

    private fun Boolean.mark() = if (this) "✓" else "✗"

    private fun codecOk(m: VideoMode): Boolean {
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
            try {
                val ok = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                    info.isEncoder && !info.isSoftwareOnly && mime in info.supportedTypes &&
                        info.getCapabilitiesForType(mime).videoCapabilities.areSizeAndRateSupported(m.w, m.h, m.fps.toDouble())
                }
                if (ok) return true
            } catch (_: Exception) { }
        }
        return false
    }

    fun find(id: String) = lenses.firstOrNull { it.id == id }

    private fun pickMain(): LensCaps? {
        val c = lenses.filter { it.equiv35 in 20f..34f }
        return c.filter { it.topLevel }.minByOrNull { abs(it.equiv35 - 25f) }
            ?: c.minByOrNull { abs(it.equiv35 - 25f) }
            ?: lenses.firstOrNull { it.topLevel }
    }

    fun routesFor(lens: Lens): List<Route> {
        val main = pickMain() ?: return emptyList()
        val out = ArrayList<Route>()
        when (lens) {
            Lens.MAIN -> {
                if (main.topLevel) out += Route.Direct(main.id, if (main.zoomMin != null) 1f else null)
                else main.logicalId?.let { out += Route.Physical(it, main.id) }
            }
            Lens.ULTRAWIDE -> {
                val ultra = lenses.filter { it.equiv35 >= 8f && it.equiv35 < main.equiv35 * 0.75f }.minByOrNull { it.equiv35 }
                if (ultra != null) {
                    if (ultra.topLevel) out += Route.Direct(ultra.id, if (ultra.zoomMin != null) 1f else null)
                    ultra.logicalId?.let { out += Route.Physical(it, ultra.id) }
                }
                val zoomCam = lenses.firstOrNull { it.topLevel && (it.zoomMin ?: 1f) <= 0.61f }
                if (zoomCam != null) out += Route.LogicalZoom(zoomCam.id, 0.6f)
            }
        }
        return out.distinct()
    }

    /** Характеристики самого объектива (фокус, форматы). */
    fun lensCaps(r: Route): LensCaps? = when (r) {
        is Route.Direct -> find(r.id)
        is Route.Physical -> find(r.physicalId)
        is Route.LogicalZoom -> find(r.logicalId)
    }

    /** Характеристики открываемой камеры (для ключей запроса: OIS, AE диапазон, zoom). */
    fun openCaps(r: Route): LensCaps? = find(r.openId)
}
