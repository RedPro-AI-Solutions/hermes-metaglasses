package ai.hermes.glasses.camera

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.provider.MediaStore
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.session.DeviceSession
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class VideoRecordException(message: String) : Exception(message)

/** Grava o video dos oculos (H.264/H.265 ja comprimido) em Movies/HermesGlasses. Sem audio nesta versao. */
object GlassesVideoRecorder {
    private val START = byteArrayOf(0, 0, 0, 1)

    private fun nals(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (indice do start code, tamanho do start code)
        var i = 0
        while (i + 3 <= b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts.add(i to 3); i += 3 }
            else if (i + 4 <= b.size && b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 0 && b[i + 3].toInt() == 1) { starts.add(i to 4); i += 4 }
            else i++
        }
        return starts.mapIndexed { n, (pos, len) ->
            val end = if (n + 1 < starts.size) starts[n + 1].first else b.size
            b.copyOfRange(pos + len, end)
        }.filter { it.isNotEmpty() }
    }

    private fun withStart(n: ByteArray) = START + n

    suspend fun record(
        session: DeviceSession,
        resolver: ContentResolver,
        stopSignal: CompletableDeferred<Unit>,
        maxMs: Long = 300_000L,
        onInfo: (String) -> Unit = {},
    ): String = coroutineScope {
        val camera = session.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 24, compressVideo = true)).fold(
            onSuccess = { it },
            onFailure = { error, _ -> throw VideoRecordException("Camera unavailable: ${error.description}") },
        )
        val name = "oculos-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HermesGlasses")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw VideoRecordException("Cannot create video file")
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw VideoRecordException("Cannot open video file")
        var muxer: MediaMuxer? = null
        var track = -1
        var frames = 0
        var firstUs = -1L
        var error: Throwable? = null
        try {
            camera.stream.start().fold(
                onSuccess = { },
                onFailure = { e, _ -> throw VideoRecordException("Video stream failed: ${e.description}") },
            )
            val collector = launch {
                var cfg: List<ByteArray> = emptyList()
                try {
                    camera.stream.videoStream.collect { f ->
                        if (!f.isCompressed) throw VideoRecordException("Video came uncompressed")
                        val bytes = ByteArray(f.buffer.remaining())
                        f.buffer.duplicate().get(bytes)
                        val units = nals(bytes)
                        val sps = units.any { (it[0].toInt() and 0x1f) == 7 }
                        val hevcSps = units.any { ((it[0].toInt() shr 1) and 0x3f) == 33 }
                        if (sps || hevcSps) cfg = units.filter {
                            val t = it[0].toInt() and 0x1f
                            val h = (it[0].toInt() shr 1) and 0x3f
                            if (sps) t == 7 || t == 8 else h in 32..34
                        }
                        if (f.isCodecConfig && !(units.any { (it[0].toInt() and 0x1f) in 1..5 })) return@collect
                        if (track < 0) {
                            if (cfg.isEmpty()) return@collect
                            val isAvc = cfg.any { (it[0].toInt() and 0x1f) == 7 }
                            val fmt = MediaFormat.createVideoFormat(if (isAvc) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC, f.width, f.height)
                            if (isAvc) {
                                cfg.firstOrNull { (it[0].toInt() and 0x1f) == 7 }?.let { fmt.setByteBuffer("csd-0", ByteBuffer.wrap(withStart(it))) }
                                cfg.firstOrNull { (it[0].toInt() and 0x1f) == 8 }?.let { fmt.setByteBuffer("csd-1", ByteBuffer.wrap(withStart(it))) }
                            } else {
                                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.fold(ByteArray(0)) { a, n -> a + withStart(n) }))
                            }
                            val m = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            track = m.addTrack(fmt)
                            m.start()
                            muxer = m
                            onInfo("recording ${f.width}x${f.height} ${if (isAvc) "H.264" else "H.265"}")
                        }
                        // sem config dentro do quadro: grava so o que e imagem
                        val payload = units.filter {
                            val t = it[0].toInt() and 0x1f
                            val h = (it[0].toInt() shr 1) and 0x3f
                            val isAvc = cfg.any { c -> (c[0].toInt() and 0x1f) == 7 }
                            if (isAvc) t != 7 && t != 8 && t != 9 else h !in 32..35
                        }
                        if (payload.isEmpty()) return@collect
                        val data = payload.fold(ByteArray(0)) { a, n -> a + withStart(n) }
                        val key = payload.any { (it[0].toInt() and 0x1f) == 5 || ((it[0].toInt() shr 1) and 0x3f) in 16..21 }
                        if (firstUs < 0) firstUs = f.presentationTimeUs
                        val info = MediaCodec.BufferInfo()
                        info.set(0, data.size, f.presentationTimeUs - firstUs, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer?.writeSampleData(track, ByteBuffer.wrap(data), info)
                        frames++
                    }
                } catch (t: Throwable) {
                    if (t !is kotlinx.coroutines.CancellationException) error = t
                }
            }
            withTimeoutOrNull(maxMs) { stopSignal.await() }
            collector.cancel()
            runCatching { camera.stream.stop() }
            if (frames == 0) throw VideoRecordException(error?.message ?: "No video frames received")
            name
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { pfd.close() }
            val ok = frames > 0
            if (ok) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                runCatching { resolver.update(uri, done, null, null) }
            } else {
                runCatching { resolver.delete(uri, null, null) }
            }
            runCatching { camera.stop() }
            runCatching { session.removeCamera() }
        }
    }
}
