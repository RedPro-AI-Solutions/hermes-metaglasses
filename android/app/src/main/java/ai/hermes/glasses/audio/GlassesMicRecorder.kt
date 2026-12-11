package ai.hermes.glasses.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Records one spoken question from the glasses microphone over the Bluetooth headset (SCO) link,
 * so a better recognizer than the glasses' own can transcribe it. Ends on silence after speech.
 */
class GlassesMicRecorder(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    sealed class Result {
        class Speech(val wav: ByteArray, val millis: Long) : Result()
        object NoSpeech : Result()
        class Unavailable(val reason: String) : Result()
    }

    /** True when the glasses are reachable as a Bluetooth headset microphone. */
    fun headsetAvailable(): Boolean = scoDevice() != null

    private fun scoDevice(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } else {
            null
        }

    @SuppressLint("MissingPermission")
    suspend fun record(): Result = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@withContext Result.Unavailable("Android 12+ only")
        val device = scoDevice() ?: return@withContext Result.Unavailable("glasses headset mic not found")
        val previousMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (!audio.setCommunicationDevice(device)) {
            audio.mode = previousMode
            return@withContext Result.Unavailable("could not route to the glasses mic")
        }
        var record: AudioRecord? = null
        try {
            // The SCO link takes a moment to come up; recording before that captures silence.
            val linkStart = System.currentTimeMillis()
            while (audio.communicationDevice?.id != device.id && System.currentTimeMillis() - linkStart < LINK_TIMEOUT_MS) {
                delay(50)
            }
            Log.i(TAG, "headset link up in ${System.currentTimeMillis() - linkStart} ms")
            val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, FRAME * 2 * 8),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) return@withContext Result.Unavailable("microphone busy")
            record.setPreferredDevice(device)
            record.startRecording()
            capture(record)
        } finally {
            runCatching { record?.stop() }
            record?.release()
            audio.clearCommunicationDevice()
            audio.mode = previousMode
        }
    }

    private suspend fun capture(record: AudioRecord): Result {
        val pcm = ByteArrayOutputStream()
        val frame = ShortArray(FRAME)
        val bytes = ByteBuffer.allocate(FRAME * 2).order(ByteOrder.LITTLE_ENDIAN)
        var noise = 0.0
        var frames = 0
        var loudRun = 0
        var speechAt = -1
        var lastLoud = 0
        while (coroutineContext.isActive) {
            val read = record.read(frame, 0, FRAME)
            if (read <= 0) continue
            frames++
            bytes.clear()
            for (i in 0 until read) bytes.putShort(frame[i])
            pcm.write(bytes.array(), 0, read * 2)
            var sum = 0.0
            for (i in 0 until read) sum += frame[i].toDouble() * frame[i]
            val rms = sqrt(sum / read)
            if (frames <= CALIBRATION_FRAMES) {
                noise = maxOf(noise, rms)
                continue
            }
            val loud = rms > maxOf(noise * 2.5, MIN_SPEECH_RMS)
            loudRun = if (loud) loudRun + 1 else 0
            if (loud) lastLoud = frames
            if (speechAt < 0 && loudRun >= 3) speechAt = frames
            val ms = frames * FRAME_MS
            if (speechAt < 0 && ms > NO_SPEECH_MS) return Result.NoSpeech
            if (speechAt >= 0 && (frames - lastLoud) * FRAME_MS > END_SILENCE_MS) break
            if (ms > MAX_MS) break
        }
        Log.i(TAG, "question recorded: ${frames * FRAME_MS} ms, noise rms ${noise.toInt()}")
        return Result.Speech(wav(pcm.toByteArray()), frames * FRAME_MS)
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(RATE); putInt(RATE * 2)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(pcm.size)
        }
        return header.array() + pcm
    }

    companion object {
        private const val TAG = "HermesWake"
        private const val RATE = 16_000
        private const val FRAME_MS = 30L
        private const val FRAME = (RATE * FRAME_MS / 1000).toInt()
        private const val CALIBRATION_FRAMES = 8
        private const val MIN_SPEECH_RMS = 400.0
        private const val LINK_TIMEOUT_MS = 2_500L
        private const val NO_SPEECH_MS = 8_000L
        private const val END_SILENCE_MS = 1_300L
        private const val MAX_MS = 30_000L
    }
}
