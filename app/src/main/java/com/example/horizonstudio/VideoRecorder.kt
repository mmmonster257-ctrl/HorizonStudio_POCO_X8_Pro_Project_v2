package com.example.horizonstudio

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

/** MediaCodec (HEVC, при отсутствии — AVC) + AAC + MediaMuxer, файл сразу в MediaStore (галерея). */
class VideoRecorder(private val ctx: Context, private val gl: GlPipeline) {
    companion object { private const val TAG = "HS-Rec" }

    @Volatile var active = false; private set
    var info = ""; private set

    private var vCodec: MediaCodec? = null
    private var aCodec: MediaCodec? = null
    private var aRec: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var inSurface: Surface? = null
    private var vThread: Thread? = null
    private var aThread: Thread? = null
    @Volatile private var audioStop = false
    @Volatile private var failure: String? = null

    private val lock = ReentrantLock()
    private val started = lock.newCondition()
    private var tracksNeeded = 1
    private var tracksAdded = 0
    @Volatile private var muxStarted = false

    private val sampleRate = 48000
    private var aFrames = 0L

    fun bitrate(vm: VideoMode, hevc: Boolean): Int {
        val mbps = when {
            vm.w >= 3840 && vm.fps >= 60 -> 80
            vm.w >= 3840 -> 50
            vm.fps >= 60 -> 28
            else -> 18
        }
        return (mbps * 1_000_000L * (if (hevc) 1.0 else 1.5)).toInt()
    }

    /** Возвращает текст ошибки или null, если запись началась. */
    fun start(vm: VideoMode, hintDeg: Int, wantAudio: Boolean): String? {
        if (active) return "запись уже идёт"
        failure = null; muxStarted = false; tracksAdded = 0; aFrames = 0; audioStop = false; aTrack = -1

        // ---- видеоэнкодер ----
        var codec: MediaCodec? = null
        var mime = ""
        loop@ for (m in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
            for (extras in listOf(true, false)) {
                try { codec = createVideoEncoder(m, vm, extras); mime = m; break@loop }
                catch (e: Exception) { Log.w(TAG, "encoder $m extras=$extras: ${e.message}") }
            }
        }
        val vc = codec ?: return "не удалось создать видеоэнкодер ни для HEVC, ни для AVC"
        vCodec = vc
        info = "${if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "AVC"} · ${vc.name} · ${bitrate(vm, mime == MediaFormat.MIMETYPE_VIDEO_HEVC) / 1_000_000} Мбит/с"
        val surface = vc.createInputSurface()
        inSurface = surface
        vc.start()

        // ---- файл в галерее ----
        val name = "HorizonStudio_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/HorizonStudio")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        try {
            val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return cleanup("MediaStore не создал файл")
            uri = u
            pfd = ctx.contentResolver.openFileDescriptor(u, "rw") ?: return cleanup("не открыт дескриптор файла")
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { it.setOrientationHint(hintDeg) }
        } catch (e: Exception) { return cleanup("файл: ${e.message}") }

        // ---- аудио (необязательно) ----
        var audio = false
        if (wantAudio && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            audio = try { setupAudio() } catch (e: Exception) { Log.w(TAG, "audio: ${e.message}"); releaseAudio(); false }
        }
        tracksNeeded = if (audio) 2 else 1
        info += if (audio) " · AAC" else " · без звука"

        vThread = Thread({ videoLoop() }, "HS-VDrain").also { it.start() }
        if (audio) aThread = Thread({ audioLoop() }, "HS-Audio").also { it.start() }
        try { gl.startEncoding(surface, hintDeg) } catch (e: Exception) { return cleanup("GL: ${e.message}") }
        active = true
        return null
    }

    private fun createVideoEncoder(mime: String, vm: VideoMode, extras: Boolean): MediaCodec {
        val f = MediaFormat.createVideoFormat(mime, vm.w, vm.h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate(vm, mime == MediaFormat.MIMETYPE_VIDEO_HEVC))
        f.setInteger(MediaFormat.KEY_FRAME_RATE, vm.fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        if (extras) {
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, vm.fps)
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(f)
            ?: throw IllegalStateException("нет энкодера для $mime")
        val c = MediaCodec.createByCodecName(name)
        try { c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } catch (e: Exception) { c.release(); throw e }
        return c
    }

    private fun setupAudio(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        aRec = rec
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfiles.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        aCodec = c
        return true
    }

    private fun releaseAudio() {
        try { aRec?.release() } catch (_: Exception) { }
        try { aCodec?.release() } catch (_: Exception) { }
        aRec = null; aCodec = null
    }

    private fun cleanup(msg: String): String {
        try { vCodec?.stop() } catch (_: Exception) { }
        try { vCodec?.release() } catch (_: Exception) { }
        vCodec = null
        try { inSurface?.release() } catch (_: Exception) { }
        releaseAudio()
        try { muxer?.release() } catch (_: Exception) { }
        muxer = null
        try { pfd?.close() } catch (_: Exception) { }
        pfd = null
        uri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) { } }
        uri = null
        return msg
    }

    // ---------------------------------------------------------------- muxer

    private fun addTrack(f: MediaFormat): Int = lock.withLock {
        val i = muxer!!.addTrack(f)
        tracksAdded++
        if (tracksAdded == tracksNeeded) { muxer!!.start(); muxStarted = true; started.signalAll() }
        i
    }

    private fun write(track: Int, buf: ByteBuffer, bi: MediaCodec.BufferInfo) {
        lock.withLock {
            var waited = 0
            while (!muxStarted && waited < 40) { started.await(100, TimeUnit.MILLISECONDS); waited++ }
            if (muxStarted) muxer!!.writeSampleData(track, buf, bi)
        }
    }

    // ---------------------------------------------------------------- потоки

    private fun videoLoop() {
        val c = vCodec ?: return
        val bi = MediaCodec.BufferInfo()
        var track = -1
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(bi, 10_000)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> track = addTrack(c.outputFormat)
                    idx >= 0 -> {
                        val buf = c.getOutputBuffer(idx)
                        if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                        if (bi.size > 0 && track >= 0 && buf != null) {
                            buf.position(bi.offset); buf.limit(bi.offset + bi.size)
                            write(track, buf, bi)
                        }
                        c.releaseOutputBuffer(idx, false)
                        if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (e: Exception) { failure = "видео: ${e.message}"; Log.e(TAG, "video loop", e) }
    }

    private fun audioLoop() {
        val rec = aRec ?: return
        val ac = aCodec ?: return
        val pcm = ByteArray(4096)
        try {
            while (!audioStop && gl.encStartNs < 0) Thread.sleep(5)   // ждём первый видеокадр — общий нуль времени
            rec.startRecording()
            var basePts = -1L
            while (!audioStop) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                if (basePts < 0) {
                    val durNs = (n / 2) * 1_000_000_000L / sampleRate
                    basePts = max(0L, (SystemClock.elapsedRealtimeNanos() - durNs - gl.encStartNs) / 1000)
                }
                feedAudio(ac, pcm, n, basePts)
                drainAudio(ac)
            }
            // конец потока
            var sent = false
            while (!sent) {
                val idx = ac.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    ac.queueInputBuffer(idx, 0, 0, max(0L, aFrames * 1_000_000L / sampleRate), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sent = true
                } else drainAudio(ac)
            }
            var tries = 0
            while (!drainAudio(ac) && tries++ < 200) Thread.sleep(10)
        } catch (e: Exception) { Log.e(TAG, "audio loop", e) }
        finally { try { rec.stop() } catch (_: Exception) { } }
    }

    private fun feedAudio(ac: MediaCodec, pcm: ByteArray, n: Int, basePts: Long) {
        var off = 0
        while (off < n) {
            val idx = ac.dequeueInputBuffer(10_000)
            if (idx < 0) { drainAudio(ac); continue }
            val ib = ac.getInputBuffer(idx) ?: continue
            ib.clear()
            val len = min(ib.remaining(), n - off)
            ib.put(pcm, off, len)
            ac.queueInputBuffer(idx, 0, len, basePts + aFrames * 1_000_000L / sampleRate, 0)
            aFrames += len / 2
            off += len
        }
    }

    private var aTrack = -1

    /** true, если получен EOS. */
    private fun drainAudio(ac: MediaCodec): Boolean {
        val bi = MediaCodec.BufferInfo()
        while (true) {
            val idx = ac.dequeueOutputBuffer(bi, 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> aTrack = addTrack(ac.outputFormat)
                idx >= 0 -> {
                    val buf = ac.getOutputBuffer(idx)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                    if (bi.size > 0 && aTrack >= 0 && buf != null) {
                        buf.position(bi.offset); buf.limit(bi.offset + bi.size)
                        write(aTrack, buf, bi)
                    }
                    ac.releaseOutputBuffer(idx, false)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    // ---------------------------------------------------------------- остановка

    fun stop(done: (Uri?, String?) -> Unit) {
        if (!active) return
        active = false
        audioStop = true
        gl.stopEncoding { try { vCodec?.signalEndOfInputStream() } catch (e: Exception) { failure = "EOS: ${e.message}" } }
        Thread({
            try { vThread?.join(6000); aThread?.join(4000) } catch (_: Exception) { }
            var err = failure
            try {
                lock.withLock {
                    if (muxStarted) {
                        muxer?.stop()
                    } else {
                        err = err ?: "не записано ни одного кадра"
                    }
                }
            } catch (e: Exception) { err = err ?: "muxer.stop: ${e.message}" }
            try { muxer?.release() } catch (_: Exception) { }
            try { vCodec?.stop() } catch (_: Exception) { }
            try { vCodec?.release() } catch (_: Exception) { }
            try { aCodec?.stop() } catch (_: Exception) { }
            releaseAudio()
            try { inSurface?.release() } catch (_: Exception) { }
            try { pfd?.close() } catch (_: Exception) { }
            val u = uri
            if (u != null) {
                try {
                    if (err == null) {
                        val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        ctx.contentResolver.update(u, cv, null, null)
                    } else ctx.contentResolver.delete(u, null, null)
                } catch (_: Exception) { }
            }
            muxer = null; vCodec = null; pfd = null; inSurface = null; vThread = null; aThread = null; aTrack = -1; uri = null
            done(if (err == null) u else null, err)
        }, "HS-Stop").start()
    }
}
