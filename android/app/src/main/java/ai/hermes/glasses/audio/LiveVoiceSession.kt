package ai.hermes.glasses.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * One live voice conversation through the notebook's Gemini Live relay: the glasses mic (Bluetooth
 * headset link) streams up, Gemini's voice plays back on the glasses. Half-duplex on purpose: while
 * the answer plays, silence goes up instead of the mic, so the glasses speaker cannot echo into the
 * mic and interrupt the answer. Ends after [IDLE_END_MS] without anyone speaking, or when cancelled.
 */
class LiveVoiceSession(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    sealed class Result {
        object Ended : Result()
        class Failed(val reason: String) : Result()
    }

    private fun scoDevice(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } else {
            null
        }

    @SuppressLint("MissingPermission")
    suspend fun run(url: String, token: String, onEvent: (type: String, text: String) -> Unit): Result =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@withContext Result.Failed("Android 12+ only")
            val device = scoDevice() ?: return@withContext Result.Failed("glasses headset not found")

            val ready = CompletableDeferred<Boolean>()
            val closed = CompletableDeferred<String>()
            val speech = Channel<ByteArray>(Channel.UNLIMITED)
            val state = SharedState()
            val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS).build()
            val socket = client.newWebSocket(
                Request.Builder().url(url).header("Authorization", "Bearer $token").build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (!state.dropping) speech.trySend(bytes.toByteArray())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                        val type = json.optString("type")
                        val body = json.optString("text")
                        state.lastEventAt = System.currentTimeMillis()
                        when (type) {
                            "ready" -> ready.complete(true)
                            "interrupted" -> state.flush = true
                            "tool_start" -> state.toolPending = true
                            "tool_end" -> state.toolPending = false
                            "turn_complete" -> state.dropping = false
                            "error" -> closed.complete(body)
                        }
                        onEvent(type, body)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        ready.complete(false); closed.complete("closed $code $reason")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        ready.complete(false); closed.complete(t.message ?: "connection failed")
                    }
                },
            )

            val previousMode = audio.mode
            var record: AudioRecord? = null
            var track: AudioTrack? = null
            try {
                if (withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await() } != true) {
                    return@withContext Result.Failed(if (closed.isCompleted) closed.getCompleted() else "relay did not answer")
                }
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                if (!audio.setCommunicationDevice(device)) return@withContext Result.Failed("could not route to the glasses")
                val linkStart = System.currentTimeMillis()
                while (audio.communicationDevice?.id != device.id && System.currentTimeMillis() - linkStart < LINK_TIMEOUT_MS) delay(50)
                Log.i(TAG, "live: headset link up in ${System.currentTimeMillis() - linkStart} ms")

                val minIn = AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, IN_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, FRAME * 2 * 8),
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) return@withContext Result.Failed("microphone busy")
                record.setPreferredDevice(device)
                val minOut = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder().setSampleRate(OUT_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minOut, OUT_RATE / 5 * 2))
                    .build()
                runCatching { track.playbackParams = android.media.PlaybackParams().setSpeed(SPEED).setPitch(1.0f) }
                    .onFailure { Log.w(TAG, "live: playback speed not applied: ${it.message}") }
                track.play()
                record.startRecording()

                coroutineScope {
                    val player = launch { play(track, speech, state) }
                    val mic = launch { stream(record, socket, state) }
                    val ended = launch {
                        while (isActive && !closed.isCompleted) {
                            delay(500)
                            val now = System.currentTimeMillis()
                            val lastActivity = maxOf(state.lastUserSpeech, state.playUntil, state.lastEventAt, state.startedAt)
                            if (!state.toolPending && now - lastActivity > IDLE_END_MS) break
                            if (now - state.startedAt > MAX_SESSION_MS) break
                        }
                    }
                    ended.join()
                    mic.cancel(); player.cancel()
                }
                Log.i(TAG, "live: session ended (${if (closed.isCompleted) closed.getCompleted() else "idle"})")
                if (closed.isCompleted && closed.getCompleted().let { !it.startsWith("closed") }) {
                    Result.Failed(closed.getCompleted())
                } else {
                    Result.Ended
                }
            } finally {
                runCatching { socket.send("""{"type":"stop"}""") }
                socket.close(1000, "done")
                runCatching { record?.stop() }
                record?.release()
                runCatching { track?.stop() }
                track?.release()
                speech.close()
                audio.clearCommunicationDevice()
                audio.mode = previousMode
                client.dispatcher.executorService.shutdown()
            }
        }

    private suspend fun stream(record: AudioRecord, socket: WebSocket, state: SharedState) {
        val frame = ShortArray(FRAME)
        val out = ByteArray(FRAME * 2)
        val silence = ByteArray(FRAME * 2)
        var noise = 0.0
        var frames = 0
        var loudRun = 0
        while (coroutineContext.isActive) {
            val read = record.read(frame, 0, FRAME)
            if (read <= 0) continue
            frames++
            var sum = 0.0
            for (i in 0 until read) {
                val s = frame[i].toInt()
                sum += s.toDouble() * s
                out[i * 2] = (s and 0xff).toByte()
                out[i * 2 + 1] = (s shr 8 and 0xff).toByte()
            }
            val rms = sqrt(sum / read)
            if (frames <= CALIBRATION_FRAMES) noise = maxOf(noise, rms)
            val now = System.currentTimeMillis()
            val speaking = now < state.playUntil + ECHO_TAIL_MS
            if (speaking) {
                socket.send(silence.toByteString(0, read * 2))
                continue
            }
            loudRun = if (rms > maxOf(noise * 2.5, MIN_SPEECH_RMS)) loudRun + 1 else 0
            if (loudRun >= 3) state.lastUserSpeech = now
            socket.send(out.toByteString(0, read * 2))
        }
    }

    private suspend fun play(track: AudioTrack, speech: Channel<ByteArray>, state: SharedState) {
        for (chunk in speech) {
            if (state.flush) {
                state.flush = false
                while (speech.tryReceive().isSuccess) Unit
                track.pause(); track.flush(); track.play()
                state.playUntil = System.currentTimeMillis()
                continue
            }
            val now = System.currentTimeMillis()
            state.playUntil = maxOf(now, state.playUntil) + (chunk.size * 1000L / (OUT_RATE * 2) / SPEED).toLong()
            track.write(chunk, 0, chunk.size)
        }
    }

    private class SharedState {
        val startedAt = System.currentTimeMillis()
        @Volatile var playUntil = 0L
        @Volatile var lastUserSpeech = 0L
        @Volatile var lastEventAt = 0L
        @Volatile var toolPending = false
        @Volatile var flush = false
        @Volatile var dropping = false
    }

    companion object {
        private const val TAG = "HermesWake"
        private const val IN_RATE = 16_000
        private const val OUT_RATE = 24_000
        /** Playback speed of Gemini's voice (1.3x), pitch kept. */
        private const val SPEED = 1.3f
        private const val FRAME = 320 // 20 ms
        private const val CALIBRATION_FRAMES = 10
        private const val MIN_SPEECH_RMS = 400.0
        private const val ECHO_TAIL_MS = 400L
        private const val READY_TIMEOUT_MS = 8_000L
        private const val LINK_TIMEOUT_MS = 2_500L
        private const val IDLE_END_MS = 20_000L
        private const val MAX_SESSION_MS = 10 * 60_000L

        /** ws:// on the bridge host, port 8791 (the relay lives next to the bridge). */
        fun relayUrl(bridgeUrl: String): String {
            val uri = java.net.URI(bridgeUrl)
            val scheme = if (uri.scheme == "https") "wss" else "ws"
            return "$scheme://${uri.host}:8791/live"
        }
    }
}
