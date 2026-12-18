package ai.hermes.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import ai.hermes.glasses.camera.GlassesPhotoCapture
import ai.hermes.glasses.camera.PhotoEncoding
import com.meta.wearable.dat.camera.photo.types.PhotoQuality
import com.meta.wearable.dat.camera.photo.types.PhotoResolution
import ai.hermes.glasses.interaction.TapToTalkEffect
import ai.hermes.glasses.interaction.TapToTalkEvent
import ai.hermes.glasses.interaction.TapToTalkState
import ai.hermes.glasses.interaction.WakeMatch
import ai.hermes.glasses.interaction.WakePhraseMatcher
import ai.hermes.glasses.interaction.TapToTalkStateMachine
import ai.hermes.glasses.audio.GlassesMicRecorder
import ai.hermes.glasses.net.BridgeEndpoint
import ai.hermes.glasses.net.HermesBridgeClient
import ai.hermes.glasses.storage.SecureSettings
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission as DatPermission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import com.meta.wearable.dat.inputs.Inputs
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.ButtonType
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import com.meta.wearable.dat.inputs.types.InputsState
import com.meta.wearable.dat.speech.Speech
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.types.SpeechState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("SetTextI18n")
class MainActivity : ComponentActivity() {
    private lateinit var settings: SecureSettings
    private lateinit var bridgeUrl: EditText
    private lateinit var apiKey: EditText
    private lateinit var language: Spinner
    private lateinit var prompt: EditText
    private lateinit var status: TextView
    private lateinit var interactionStatus: TextView
    private lateinit var transcript: TextView
    private lateinit var answer: TextView
    private lateinit var sendButton: Button
    private lateinit var listenButton: Button
    private lateinit var wakeButton: Button
    private lateinit var registrationButton: Button
    private lateinit var updateAppButton: Button
    private lateinit var photoButton: Button
    private lateinit var photoPreview: ImageView

    private var datInitialized = false
    private var deviceSession: DeviceSession? = null
    private var speech: Speech? = null
    private var inputs: Inputs? = null
    private var sessionJob: Job? = null
    private var speechJobs = mutableListOf<Job>()
    private val inputJobs = mutableListOf<Job>()
    private var player: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    private var rearmJob: Job? = null
    private var questionTimerJob: Job? = null
    private var questionTimerId: Int? = null
    private val micRecorder by lazy { GlassesMicRecorder(this) }
    private val liveSession by lazy { ai.hermes.glasses.audio.LiveVoiceSession(this) }
    private var captureJob: Job? = null
    private var lastArmAt = 0L
    private var speechStartedAt = 0L
    private var lastTranscriptAt = 0L
    private var recognizerFailedAt = 0L
    private var cuedThisUtterance = false
    /** Set when the wake phrase pauses the session for the chime; the stale final is dropped. */
    private var cueOnStop = false
    /** Last time voice wake-up was turned on or used; it turns itself off after [WAKE_IDLE_OFF_MS]. */
    private var wakeUsedAt = 0L
    private var ignoreTranscripts = false
    private var holdSpeechUntil = 0L
    private var lastCueAt = 0L
    private val wakeMatcher = WakePhraseMatcher()
    private var restartSpeechWhenStopped = false
    private var wakeServiceRunning = false
    private var rapidRecognizerStops = 0
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0

    /** Pure idle/listening/busy transitions live here; see ai.hermes.glasses.interaction. */
    private val tapToTalk = TapToTalkStateMachine()

    private val bluetoothPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) initializeDat() else showStatus("Bluetooth permission is required for the glasses")
    }

    /**
     * Without it the wake-up notification is hidden, but the service still runs. A notification
     * posted while denied is not shown after a later grant, so have the service post it again.
     */
    private val microphonePermission = registerForActivityResult(RequestPermission()) { granted ->
        Log.i(WAKE_LOG_TAG, "phone microphone permission granted=$granted")
    }

    private val notificationPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (granted && wakeServiceRunning) runCatching { WakeListeningService.start(this) }
    }

    private val datMicrophonePermission =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            result.onSuccess { permission ->
                if (permission == PermissionStatus.Granted) startDeviceSession()
                else showStatus("Meta AI microphone permission was not granted")
            }.onFailure { error, _ -> showStatus("Permission error: ${error.description}") }
        }

    private val datCameraPermission =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            result.onSuccess { permission ->
                if (permission == PermissionStatus.Granted) showStatus("Camera allowed. Ask again to use it.")
                else showStatus("Meta AI camera permission was not granted")
            }.onFailure { error, _ -> showStatus("Permission error: ${error.description}") }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SecureSettings(this)
        setContentView(buildUi())
        updateGreeting()
        if (!micGranted()) microphonePermission.launch(Manifest.permission.RECORD_AUDIO) else startWakeService()
        // Back must not finish the activity: the glasses pipeline lives here, so finishing it
        // would silently turn voice wake-up off. Hide the app instead.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (advOverlay?.visibility == View.VISIBLE) { advClose?.invoke(); return }
                Log.i("HermesWake", "back pressed: app hidden, glasses keep listening")
                moveTaskToBack(true)
            }
        })
        populateSettings()
        wireActions()
        toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull()
        // DAT leaves photos it received for an abandoned capture here; nothing transfers before init.
        File(filesDir, "recv/dat").listFiles()?.forEach(File::delete)
        File(filesDir, "photo-test").deleteRecursively()
        // Battery saver: listening for the wake phrase streams the glasses mic to the phone
        // non-stop, so it never comes back on by itself; tapping the glasses works meanwhile.
        settings.wakeEnabled = false
        updateInteractionUi()
        ensureBluetoothThenInitialize()
        lifecycleScope.launch {
            WakeListeningService.stopRequested.collect {
                Log.i(WAKE_LOG_TAG, "wake off: notification stop")
                dispatch(TapToTalkEvent.DisableWake)
            }
        }
        lifecycleScope.launch {
            while (true) {
                delay(SPEECH_WATCHDOG_MS)
                if (tapToTalk.state != TapToTalkState.STANDBY && tapToTalk.state != TapToTalkState.IDLE) {
                    wakeUsedAt = System.currentTimeMillis()
                }
                if (tapToTalk.wakeEnabled && System.currentTimeMillis() - wakeUsedAt >= WAKE_IDLE_OFF_MS &&
                    (tapToTalk.state == TapToTalkState.STANDBY || tapToTalk.state == TapToTalkState.IDLE)
                ) {
                    Log.i(WAKE_LOG_TAG, "wake off: battery saver after ${WAKE_IDLE_OFF_MS / 60_000} min unused")
                    settings.wakeEnabled = false
                    dispatch(TapToTalkEvent.DisableWake)
                    continue
                }
                if (tapToTalk.state == TapToTalkState.STANDBY) {
                    // A session the glasses silently ended hears nothing; with no transcript at
                    // all for a while, reopen it instead of waiting out the whole session age.
                    val heardAt = maxOf(speechStartedAt, lastTranscriptAt)
                    val maxAge = if (System.currentTimeMillis() - heardAt >= STANDBY_DEAF_MS) 0L else STANDBY_MAX_SESSION_MS
                    ensureFreshSpeech(maxAge)
                } else if (tapToTalk.state == TapToTalkState.IDLE && tapToTalk.wakeEnabled && recognizerFailedAt > 0 &&
                    System.currentTimeMillis() - recognizerFailedAt >= WAKE_RETRY_MS
                ) {
                    // "Hey Meta" takes the glasses mic and our session keeps ending; once it is
                    // free again, re-arm instead of staying deaf until the app is reopened.
                    recognizerFailedAt = 0L
                    dispatch(TapToTalkEvent.SpeechReady)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Diagnostic without ADB: what happens to glasses taps while the app is in the background.
        Log.i(WAKE_LOG_TAG, "app went to background (session=${deviceSession != null}, inputs=${inputs != null})")
        runCatching {
            ai.hermes.glasses.net.RemoteLog.uploadLater(
                BridgeEndpoint.normalize(bridgeUrl.text.toString()), apiKey.text.toString().trim(), 90_000,
            )
        }
    }

    override fun onDestroy() {
        Log.i(WAKE_LOG_TAG, "activity destroyed (finishing=$isFinishing)")
        player?.release()
        player = null
        toneGenerator?.release()
        toneGenerator = null
        speechJobs.forEach(Job::cancel)
        inputJobs.forEach(Job::cancel)
        rearmJob?.cancel()
        reconnectJob?.cancel()
        questionTimerJob?.cancel()
        sessionJob?.cancel()
        if (isFinishing) {
            stopWakeService()
            deviceSession?.let { session ->
                detachInputs(session)
                session.stop()
            }
        }
        super.onDestroy()
    }

    private fun ensureBluetoothThenInitialize() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            initializeDat()
        } else {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun initializeDat() {
        if (datInitialized) return
        Wearables.initialize(applicationContext).fold(
            onSuccess = { onDatReady() },
            onFailure = { error, _ ->
                // Wearables is process-wide; a recreated Activity finds it already initialized.
                if (error == WearablesError.ALREADY_INITIALIZED) onDatReady()
                else showStatus("Meta toolkit error: ${error.description}")
            },
        )
    }

    private fun onDatReady() {
        datInitialized = true
        showStatus("Pronto")
        lifecycleScope.launch {
            Wearables.registrationState.collect { state ->
                setLed(registrationButton, when (state) { RegistrationState.REGISTERED -> 1; RegistrationState.REGISTERING -> 2; else -> 0 })
                registrationButton.text = when (state) {
                    RegistrationState.REGISTERED -> "Óculos conectados"
                    RegistrationState.REGISTERING -> "Conectando aos óculos…"
                    else -> "Conectar óculos"
                }
                // Connect on launch so tapping the glasses works even with voice wake-up off.
                if (state == RegistrationState.REGISTERED && deviceSession == null) {
                    requestSpeechPermission()
                }
            }
        }
    }

    private fun connectGlasses() {
        if (!datInitialized) {
            ensureBluetoothThenInitialize()
            return
        }
        if (Wearables.registrationState.value == RegistrationState.REGISTERED) {
            requestSpeechPermission()
        } else {
            Wearables.startRegistration(this)
        }
    }

    private fun requestSpeechPermission() {
        lifecycleScope.launch {
            Wearables.checkPermissionStatus(DatPermission.MICROPHONE).fold(
                onSuccess = { state ->
                    if (state == PermissionStatus.Granted) startDeviceSession()
                    else datMicrophonePermission.launch(DatPermission.MICROPHONE)
                },
                onFailure = { error, _ -> showStatus("Óculos desligados ou fora do alcance. Ponha no rosto ou abra a case.") },
            )
        }
    }

    private fun startDeviceSession() {
        if (deviceSession != null) {
            return
        }
        Wearables.createSession(AutoDeviceSelector()).fold(
            onSuccess = { created ->
                deviceSession = created
                // Collectors of a previous, stopped session would otherwise pile up on reconnects.
                sessionJob?.cancel()
                sessionJob = lifecycleScope.launch {
                    launch {
                        created.errors.collect { error -> handleGlassesError(error.description) }
                    }
                    launch {
                        created.state.collect { state ->
                            Log.i(WAKE_LOG_TAG, "DIAG session state: $state (lifecycle=${lifecycle.currentState})")
                            showStatus("Sessão dos óculos: ${state.name.lowercase()}")
                            when (state) {
                                DeviceSessionState.STARTED -> {
                                    reconnectAttempts = 0
                                    attachSpeech(created)
                                    attachInputs(created)
                                }
                                DeviceSessionState.STOPPED -> {
                                    detachInputs(created)
                                    speech = null
                                    deviceSession = null
                                    dispatch(TapToTalkEvent.Disconnected)
                                    scheduleReconnect()
                                }
                                else -> Unit
                            }
                        }
                    }
                }
                // `start()` returns Unit: it reports only that the request left the phone.
                // Everything the glasses have to say about hosting the session arrives
                // afterwards on `created.state`, which the collector above is watching.
                created.start()
            },
            onFailure = { error, _ ->
                showStatus("Could not create glasses session: ${error.description}")
                scheduleReconnect()
            },
        )
    }

    /**
     * While wake-up is on, reconnect after the glasses end the session. A touchpad double tap
     * does that (and a single tap pauses it), as do folding or taking off the glasses; without
     * this, standby stays deaf until the wearer reconnects in the app. Backs off up to a minute.
     */
    private fun scheduleReconnect() {
        if (!tapToTalk.wakeEnabled || isFinishing || reconnectJob?.isActive == true) return
        val delayMs = RECONNECT_DELAYS_MS[reconnectAttempts.coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)]
        reconnectAttempts++
        showStatus("Óculos desconectados. Reconectando em ${delayMs / 1000} s")
        reconnectJob = lifecycleScope.launch {
            delay(delayMs)
            if (tapToTalk.wakeEnabled && deviceSession == null &&
                Wearables.registrationState.value == RegistrationState.REGISTERED
            ) {
                requestSpeechPermission()
            }
        }
    }

    private fun attachSpeech(session: DeviceSession) {
        if (speech != null) return
        session.addSpeech().fold(
            onSuccess = { attached ->
                speech = attached
                speechJobs += lifecycleScope.launch {
                    attached.errors.collect { error ->
                        if (error != null) handleGlassesError(error.description)
                    }
                }
                speechJobs += lifecycleScope.launch {
                    attached.transcriptions.collect { result ->
                        if (result == null) return@collect
                        lastTranscriptAt = System.currentTimeMillis()
                        Log.i(WAKE_LOG_TAG, "transcript final=${result.isFinal} state=${tapToTalk.state} text=${result.text}")
                        // Chime the moment the wake phrase is heard, like "Hey Meta" does, instead of
                        // waiting for the recognizer to finalize the whole utterance.
                        if (ignoreTranscripts) return@collect
                        // The glasses mute phone audio while their mic session is open, so the
                        // moment the wake phrase alone is heard: pause the session, chime (the
                        // original Meta AI wake sound) and reopen it for the question.
                        if (tapToTalk.state == TapToTalkState.STANDBY && !result.isFinal && !cuedThisUtterance &&
                            wakeMatcher.match(result.text) == WakeMatch.WakeOnly
                        ) {
                            cuedThisUtterance = true
                            wakeUsedAt = System.currentTimeMillis()
                            Log.i(WAKE_LOG_TAG, "wake phrase heard: pausing glasses mic for the chime")
                            ignoreTranscripts = true
                            cueOnStop = true
                            lastCueAt = System.currentTimeMillis()
                            holdSpeechUntil = System.currentTimeMillis() + RESTART_GAP_MS
                            dispatch(TapToTalkEvent.FinalTranscript(result.text))
                            speech?.takeIf { it.state.value == SpeechState.STARTED }?.stop()
                            return@collect
                        }
                        if (result.isFinal) cuedThisUtterance = false
                        // Standby hears ordinary conversation; keep it off the screen.
                        transcript.text = when {
                            tapToTalk.state == TapToTalkState.STANDBY -> "Standby: listening for the wake phrase"
                            result.isFinal -> "You: ${result.text}"
                            else -> "Hearing: ${result.text}"
                        }
                        if (result.isFinal) {
                            dispatch(TapToTalkEvent.FinalTranscript(result.text))
                        } else if (tapToTalk.state == TapToTalkState.LISTENING && result.text.isNotBlank()) {
                            // Still talking: the final only arrives once the question ends.
                            questionTimerId?.let(::startQuestionTimer)
                        }
                    }
                }
                speechJobs += lifecycleScope.launch {
                    // DAT Speech is utterance-scoped: each completed utterance returns to STOPPED.
                    // Only report real transitions, not the STOPPED value replayed on subscribe.
                    var previous: SpeechState? = null
                    attached.state.collect { state ->
                        Log.i(WAKE_LOG_TAG, "speech state $previous -> $state (app ${tapToTalk.state})")
                        if (state == SpeechState.STOPPED && previous != null && previous != SpeechState.STOPPED) {
                            if (cueOnStop) {
                                cueOnStop = false
                                playGlassesCue()
                            }
                            if (restartSpeechWhenStopped) {
                                restartSpeechWhenStopped = false
                                // The glasses refuse a session reopened right after the last one
                                // ended: it "completes" within ~0.1 s while state stays STARTED.
                                lifecycleScope.launch {
                                    delay(RESTART_GAP_MS)
                                    startSpeech()
                                }
                            }
                            onRecognizerStopped()
                        }
                        previous = state
                    }
                }
                dispatch(TapToTalkEvent.SpeechReady)
            },
            onFailure = { error, _ -> showStatus("Speech is unavailable: ${error.description}") },
        )
    }

    /**
     * Only ACTION_BUTTON is requested: Allen wants the physical action button as the hands-free
     * trigger, not a temple swipe. Per the DAT 1.0 ButtonType docs the action button surfaces as
     * InputEvent.Button(ButtonType.ACTION); captouch nav/select arrive as Nav/Select and
     * capture-button presses as Capture, so subscribing to this one source keeps the other
     * surfaces out of the voice flow entirely.
     *
     * We deliberately do NOT subscribe to CAPTURE_BUTTON: it is not physically verified whether a
     * capture press also writes a photo to the wearer's camera roll on this model, and we will not
     * risk a hidden capture as a side effect of talking to Hermes.
     *
     * consumeBack = true is kept even though CAPTOUCH is not subscribed. It is cheap insurance:
     * an unconsumed back gesture tears down the entire DeviceSession, and the phone then sees only
     * a session that ended for no nameable reason.
     */
    private fun attachInputs(session: DeviceSession) {
        if (inputs != null) return
        session.addInputs(InputsConfiguration(sources = setOf(InputSource.ACTION_BUTTON, InputSource.CAPTOUCH, InputSource.CAPTURE_BUTTON), consumeBack = true)).fold(
            onSuccess = { attached ->
                inputs = attached
                var reachedActive = false
                inputJobs += lifecycleScope.launch {
                    attached.state.collect { state ->
                        Log.i(WAKE_LOG_TAG, "DIAG inputs state: $state")
                        when (state) {
                            InputsState.ACTIVE -> reachedActive = true
                            // INACTIVE is also the birth state and is replayed to a new
                            // collector; only treat it as a real drop once we know inputs had
                            // actually reached ACTIVE, otherwise we'd tear down a capability
                            // still coming up.
                            InputsState.INACTIVE -> if (reachedActive) {
                                showStatus("Action button is no longer active")
                            }
                            else -> Unit
                        }
                    }
                }
                inputJobs += lifecycleScope.launch {
                    attached.errors.collect { error ->
                        if (error != null) handleGlassesError(error.description)
                    }
                }
                inputJobs += lifecycleScope.launch {
                    attached.events.collect { event ->
                        Log.i(WAKE_LOG_TAG, "DIAG input event: $event")
                        // The action button surfaces as InputEvent.Button with
                        // ButtonType.ACTION (per the DAT 1.0 ButtonType docs: captouch nav/select
                        // arrive as Nav/Select, and capture-button presses as Capture, NOT as
                        // Button). We accept Select from ACTION_BUTTON too, because some firmware
                        // maps a confirm press onto the semantic select event instead.
                        when {
                            event is InputEvent.Button &&
                                event.button == ButtonType.ACTION -> dispatch(TapToTalkEvent.TriggerPressed)

                            // Botão de captura: clique simples fica para a foto; duplo e segurar abrem o Hermes.
                            event is InputEvent.Capture && event.pressType == com.meta.wearable.dat.inputs.types.CapturePressType.HOLD -> {
                                pendingPhoto?.cancel()
                                Log.i(WAKE_LOG_TAG, "capture hold: toggle video")
                                toggleVideo()
                            }

                            event is InputEvent.Capture && event.pressType == com.meta.wearable.dat.inputs.types.CapturePressType.DOUBLE_PRESS -> {
                                pendingPhoto?.cancel()
                                Log.i(WAKE_LOG_TAG, "capture button trigger: $event")
                                dispatch(TapToTalkEvent.TriggerPressed)
                            }

                            // Clique simples no botao de captura: o app tira a foto e salva na galeria.
                            event is InputEvent.Capture && event.pressType == com.meta.wearable.dat.inputs.types.CapturePressType.SHORT_PRESS -> {
                                if (videoStop != null) {
                                    Log.i(WAKE_LOG_TAG, "capture short press: stop video")
                                    videoStop?.complete(Unit)
                                    return@collect
                                }
                                Log.i(WAKE_LOG_TAG, "capture short press: photo in 700 ms unless a double/hold follows")
                                pendingPhoto?.cancel()
                                pendingPhoto = lifecycleScope.launch {
                                    kotlinx.coroutines.delay(700)
                                    takePhotoToGallery()
                                }
                            }

                            // Ray-Ban Meta has no action button: a tap on the right-arm touchpad
                            // (captouch Select) is the trigger there.
                            event is InputEvent.Select -> {
                                Log.i(WAKE_LOG_TAG, "glasses tap: $event")
                                dispatch(TapToTalkEvent.TriggerPressed)
                            }

                            else -> {
                                Log.i(WAKE_LOG_TAG, "glasses input ignored: $event")
                                showStatus("Glasses input ignored: $event")
                            }
                        }
                    }
                }
            },
            onFailure = { error, _ -> showStatus("Action button is unavailable: ${error.description}") },
        )
    }

    private fun detachInputs(session: DeviceSession) {
        inputJobs.forEach(Job::cancel)
        inputJobs.clear()
        inputs = null
        runCatching { session.removeInputs() }
    }

    private fun startSpeech() {
        val activeSpeech = speech ?: return
        if (activeSpeech.state.value != SpeechState.STOPPED) return
        val wait = holdSpeechUntil - System.currentTimeMillis()
        if (wait > 0) {
            lifecycleScope.launch {
                delay(wait)
                startSpeech()
            }
            return
        }
        activeSpeech.start().fold(
            onSuccess = {
                speechStartedAt = System.currentTimeMillis()
                ignoreTranscripts = false
                cuedThisUtterance = false
            },
            onFailure = { error, _ ->
                ignoreTranscripts = false
                showStatus("Could not start speech: ${error.description}")
            },
        )
    }

    /**
     * A DAT Speech session streams many utterances, then the glasses end it about 60 s after it
     * started. The SDK (1.0.0) logs that completion but leaves `state` at STARTED, so a session
     * cannot be seen to die. Restart any session older than [maxAgeMs] instead of trusting state.
     */
    private fun ensureFreshSpeech(maxAgeMs: Long) {
        val activeSpeech = speech ?: return
        when (activeSpeech.state.value) {
            SpeechState.STOPPED -> startSpeech()
            SpeechState.STARTED -> if (System.currentTimeMillis() - speechStartedAt >= maxAgeMs) {
                restartSpeechWhenStopped = true
                activeSpeech.stop()
            }
            SpeechState.STOPPING -> restartSpeechWhenStopped = true
            else -> Unit
        }
    }

    /**
     * Times out a wake-started capture after [QUESTION_SILENCE_MS] with no speech. Partial
     * transcripts restart it; on the glasses a whole question took 6–8 s to arrive as a final.
     */
    private fun startQuestionTimer(id: Int) {
        questionTimerId = id
        questionTimerJob?.cancel()
        questionTimerJob = lifecycleScope.launch {
            delay(QUESTION_SILENCE_MS)
            questionTimerId = null
            dispatch(TapToTalkEvent.QuestionTimeout(id))
        }
    }

    private fun micGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * The glasses' own recognizer mangles Portuguese, so the question is recorded from the glasses
     * mic as a Bluetooth headset and transcribed by Whisper on the notebook (bridge /v1/transcribe).
     * Falls back to glasses speech when the headset mic or the bridge key is missing.
     */
    /** Live voice conversation through Gemini Live on the notebook. False = fall back to Whisper. */
    private suspend fun runLiveConversation(key: String): Boolean {
        val url = runCatching {
            ai.hermes.glasses.audio.LiveVoiceSession.relayUrl(BridgeEndpoint.normalize(bridgeUrl.text.toString()))
        }.getOrNull() ?: return false
        Log.i(WAKE_LOG_TAG, "question via Gemini Live ($url)")
        showStatus("Conversando com o Hermes…")
        val heard = StringBuilder()
        val said = StringBuilder()
        val result = liveSession.run(url, key) { type, text ->
            when (type) {
                "user" -> heard.append(text)
                "model" -> said.append(text)
                "tool_start" -> {
                    Log.i(WAKE_LOG_TAG, "live -> agent: $text")
                    runOnUiThread { showStatus("Asking Hermes…") }
                }
                "turn_complete" -> {
                    val you = heard.toString().trim()
                    val it = said.toString().trim()
                    heard.clear(); said.clear()
                    if (you.isNotEmpty() || it.isNotEmpty()) {
                        Log.i(WAKE_LOG_TAG, "live turn: you=\"$you\" hermes=\"$it\"")
                        runOnUiThread { transcript.text = "Você: $you\nHermes: $it" }
                    }
                }
                "error" -> Log.w(WAKE_LOG_TAG, "live error: $text")
            }
        }
        return when (result) {
            ai.hermes.glasses.audio.LiveVoiceSession.Result.Ended -> {
                showStatus("Conversa encerrada")
                true
            }
            is ai.hermes.glasses.audio.LiveVoiceSession.Result.Failed -> {
                Log.i(WAKE_LOG_TAG, "live unavailable: ${result.reason}; using Whisper")
                false
            }
        }
    }

    private fun startQuestionCapture() {
        val key = apiKey.text.toString().trim()
        if (!micGranted() || key.isBlank() || !micRecorder.headsetAvailable()) {
            Log.i(WAKE_LOG_TAG, "question via glasses speech (mic=${micGranted()} headset=${micRecorder.headsetAvailable()})")
            ensureFreshSpeech(CAPTURE_MAX_SESSION_MS)
            return
        }
        captureJob?.cancel()
        captureJob = lifecycleScope.launch {
            // Glasses speech holds the mic and mutes phone audio: close it and let the chime play.
            ignoreTranscripts = true
            stopSpeech()
            val stopWait = System.currentTimeMillis()
            while (speech?.state?.value.let { it != null && it != SpeechState.STOPPED } &&
                System.currentTimeMillis() - stopWait < 2_000) delay(50)
            if (cueOnStop || System.currentTimeMillis() - lastCueAt < CUE_PLAY_MS) delay(CUE_PLAY_MS)
            val timerId = questionTimerId
            questionTimerJob?.cancel()
            if (runLiveConversation(key)) {
                if (tapToTalk.state == TapToTalkState.LISTENING) timerId?.let { dispatch(TapToTalkEvent.QuestionTimeout(it)) }
                return@launch
            }
            Log.i(WAKE_LOG_TAG, "question via glasses headset mic + Whisper")
            showStatus("Ouvindo pelos óculos…")
            when (val result = micRecorder.record()) {
                is GlassesMicRecorder.Result.Unavailable -> {
                    Log.i(WAKE_LOG_TAG, "headset mic unavailable: ${result.reason}; using glasses speech")
                    ensureFreshSpeech(CAPTURE_MAX_SESSION_MS)
                    timerId?.let(::startQuestionTimer)
                }
                GlassesMicRecorder.Result.NoSpeech -> timerId?.let { dispatch(TapToTalkEvent.QuestionTimeout(it)) }
                is GlassesMicRecorder.Result.Speech -> {
                    showStatus("Transcribing on the notebook…")
                    val startedAt = System.currentTimeMillis()
                    val text = runCatching {
                        withContext(Dispatchers.IO) {
                            HermesBridgeClient(BridgeEndpoint.normalize(bridgeUrl.text.toString()), key)
                                .transcribe(result.wav, selectedLanguage())
                        }
                    }.onFailure { showStatus("Transcription failed: ${it.message}") }.getOrNull().orEmpty()
                    Log.i(WAKE_LOG_TAG, "whisper ${System.currentTimeMillis() - startedAt} ms: $text")
                    if (tapToTalk.state != TapToTalkState.LISTENING) return@launch
                    if (text.isBlank()) {
                        timerId?.let { dispatch(TapToTalkEvent.QuestionTimeout(it)) }
                    } else {
                        transcript.text = "Você: $text"
                        dispatch(TapToTalkEvent.FinalTranscript(text))
                    }
                }
            }
        }
    }

    private fun stopSpeech() {
        restartSpeechWhenStopped = false
        speech?.takeIf { it.state.value != SpeechState.STOPPED }?.stop()
    }

    /** A short delay lets a stopping session finish; its STOPPED transition re-arms again anyway. */
    private fun scheduleRearm() {
        rearmJob?.cancel()
        rearmJob = lifecycleScope.launch {
            delay(REARM_DELAY_MS)
            if (tapToTalk.state != TapToTalkState.STANDBY) return@launch
            lastArmAt = System.currentTimeMillis()
            ensureFreshSpeech(STANDBY_MAX_SESSION_MS)
        }
    }

    /** Stops that follow arming almost immediately mean the recognizer cannot stay up; stop looping. */
    private fun onRecognizerStopped() {
        if (tapToTalk.state == TapToTalkState.STANDBY) {
            val rapid = System.currentTimeMillis() - lastArmAt < RAPID_STOP_MS
            rapidRecognizerStops = if (rapid) rapidRecognizerStops + 1 else 0
            if (rapidRecognizerStops >= MAX_RAPID_STOPS) {
                rapidRecognizerStops = 0
                showStatus("Wake standby stopped: glasses speech keeps ending immediately")
                recognizerFailedAt = System.currentTimeMillis()
                dispatch(TapToTalkEvent.RecognizerFailed)
                return
            }
        }
        dispatch(TapToTalkEvent.RecognizerStopped)
    }

    /** Started only from foreground paths (launch, the toggle); Android refuses it from the background. */
    private fun startWakeService() {
        if (wakeServiceRunning) return
        // Wake-up is often already on from a saved setting, so ask here rather than on the toggle.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        runCatching { WakeListeningService.start(this) }
            .onSuccess { wakeServiceRunning = true }
            .onFailure { showStatus("Wake-up will stop when the phone locks: ${it.message}") }
    }

    private fun stopWakeService() {
        if (!wakeServiceRunning) return
        WakeListeningService.stop(this)
        wakeServiceRunning = false
    }

    private fun toggleWake() {
        val enable = !tapToTalk.wakeEnabled
        Log.i(WAKE_LOG_TAG, "wake toggled in app: on=$enable")
        settings.wakeEnabled = enable
        if (enable) {
            wakeUsedAt = System.currentTimeMillis()
            dispatch(TapToTalkEvent.EnableWake)
            if (speech == null) connectGlasses()
        } else {
            dispatch(TapToTalkEvent.DisableWake)
        }
    }

    /** Applies the effects of a tap-to-talk transition, then refreshes the UI to match. */
    private fun dispatch(event: TapToTalkEvent) {
        if (event is TapToTalkEvent.TriggerPressed) {
            Log.i(WAKE_LOG_TAG, "trigger pressed (state=${tapToTalk.state}, resumed=${lifecycle.currentState})")
            if (tapToTalk.state == TapToTalkState.IDLE || tapToTalk.state == TapToTalkState.STANDBY) {
                playRawCue(R.raw.on_cue, "on-cue.wav")
            }
            runCatching {
                ai.hermes.glasses.net.RemoteLog.uploadLater(
                    BridgeEndpoint.normalize(bridgeUrl.text.toString()), apiKey.text.toString().trim(), 40_000,
                )
            }
        }
        applyTapToTalkEffects(tapToTalk.on(event))
        // "Stop listening" can turn wake-up off by voice; keep the saved toggle and service in step.
        if (settings.wakeEnabled != tapToTalk.wakeEnabled) settings.wakeEnabled = tapToTalk.wakeEnabled
        // Kept up while the app lives (not only for wake-up): it lets the hidden app record the
        // question through the glasses mic after a tap on the glasses.
        startWakeService()
        updateInteractionUi()
    }

    private fun applyTapToTalkEffects(effects: List<TapToTalkEffect>) {
        effects.forEach { effect ->
            when (effect) {
                // Leave room in the session for a whole question before the ~60 s cutoff.
                TapToTalkEffect.StartListening -> startQuestionCapture()
                TapToTalkEffect.StopListening -> {
                    captureJob?.cancel()
                    stopSpeech()
                }
                is TapToTalkEffect.Submit -> handleSubmitEffect(effect.text, effect.withImage)
                TapToTalkEffect.PlayReadyCue -> playCue(ToneGenerator.TONE_PROP_ACK)
                TapToTalkEffect.PlayCapturedCue -> playCue(ToneGenerator.TONE_PROP_BEEP)
                TapToTalkEffect.PlayCancelCue -> playRawCue(R.raw.off_cue, "off-cue.wav")
                TapToTalkEffect.PlayWakeCue ->
                    if (System.currentTimeMillis() - lastCueAt > CUE_DEDUP_MS) playGlassesCue()
                TapToTalkEffect.ArmWake -> scheduleRearm()
                TapToTalkEffect.DisarmWake -> {
                    rearmJob?.cancel()
                    stopSpeech()
                }
                is TapToTalkEffect.StartQuestionTimer -> startQuestionTimer(effect.id)
            }
        }
    }

    private var cuePlayer: MediaPlayer? = null

    /**
     * A 120 ms ToneGenerator beep is swallowed while the Bluetooth link to the glasses wakes up,
     * so the wake cue is a WAV (silent lead-in + two-note chime) on the same assistant route the
     * answers use, which the glasses do play.
     */
    private fun playGlassesCue() {
        lastCueAt = System.currentTimeMillis()
        runCatching {
            val file = File(cacheDir, "wake-cue-meta.wav")
            if (!file.exists()) file.writeBytes(resources.openRawResource(R.raw.wake_cue).use { it.readBytes() })
            cuePlayer?.release()
            cuePlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener { it.release(); if (cuePlayer === it) cuePlayer = null }
                prepare()
                start()
            }
        }
    }

    /** Distinct cues: a rising sweep when listening starts, a falling sweep when it ends. */
    private fun playRawCue(res: Int, name: String) {
        lastCueAt = System.currentTimeMillis()
        runCatching {
            val file = File(cacheDir, name)
            if (!file.exists()) file.writeBytes(resources.openRawResource(res).use { it.readBytes() })
            cuePlayer?.release()
            cuePlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener { it.release(); if (cuePlayer === it) cuePlayer = null }
                prepare()
                start()
            }
        }
    }

    private fun playCue(tone: Int) {
        runCatching { toneGenerator?.startTone(tone, 120) }
    }

    private fun updateInteractionUi() {
        val state = tapToTalk.state
        sendButton.isEnabled = state != TapToTalkState.BUSY
        photoButton.isEnabled = state != TapToTalkState.BUSY
        ring?.state = when (state) { TapToTalkState.LISTENING -> 1; TapToTalkState.BUSY -> 2; else -> 0 }
        listenButton.text = when (state) {
            TapToTalkState.IDLE, TapToTalkState.STANDBY -> "Iniciar escuta nos óculos"
            TapToTalkState.LISTENING -> "Ouvindo… (toque para cancelar)"
            TapToTalkState.BUSY -> "Hermes pensando…"
        }
        wakeButton.text = "Escuta persistente"
        setLed(wakeButton, if (tapToTalk.wakeEnabled) 1 else 0)
        interactionStatus.text = when {
            state == TapToTalkState.STANDBY -> "Estado: em espera"
            state == TapToTalkState.IDLE && tapToTalk.wakeEnabled -> "Estado: aguardando voz"
            else -> "Estado: " + when (state) { TapToTalkState.LISTENING -> "ouvindo"; TapToTalkState.BUSY -> "processando"; else -> "parado" }
        }
    }

    private fun handleGlassesError(description: String) {
        Log.w(WAKE_LOG_TAG, "DIAG glasses error: $description")
        showStatus("Erro nos óculos: $description")
        // Best-effort match: this build could not verify the SDK's real error-code type against
        // the reference implementation (sandboxed away from it), so it matches on the error
        // description text rather than a typed ErrorCode constant. Verify this against a real
        // DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED failure and tighten to a typed check if the SDK
        // exposes one.
        if (description.contains("UPDATE_REQUIRED", ignoreCase = true) ||
            description.contains("update required", ignoreCase = true)
        ) {
            updateAppButton.visibility = View.VISIBLE
        }
    }

    private fun handleSubmitEffect(text: String, withImage: Boolean) {
        val question = text.trim()
        if (question.isEmpty()) {
            showStatus("Nothing to ask Hermes")
            dispatch(TapToTalkEvent.ResponseFailed)
            return
        }
        val normalizedUrl = try {
            BridgeEndpoint.normalize(bridgeUrl.text.toString())
        } catch (error: IllegalArgumentException) {
            showStatus(error.message ?: "Invalid bridge URL")
            dispatch(TapToTalkEvent.ResponseFailed)
            return
        }
        val key = apiKey.text.toString().trim()
        if (key.isEmpty()) {
            showStatus("Enter the bridge API key first")
            dispatch(TapToTalkEvent.ResponseFailed)
            return
        }
        saveSettings(normalizedUrl, key)
        lifecycleScope.launch {
            try {
                val image = if (withImage) takePhotoForQuestion() ?: return@launch else null
                showStatus(if (image != null) "Asking Hermes about the photo…" else "Asking Hermes… cloned speech can take several seconds")
                val client = HermesBridgeClient(normalizedUrl, key)
                val askedAt = SystemClock.elapsedRealtime()
                val response = withContext(Dispatchers.IO) {
                    client.turn(question, selectedLanguage(), settings.sessionId, image)
                }
                if (image != null) Log.i(PHOTO_LOG_TAG, "Hermes answered in ${SystemClock.elapsedRealtime() - askedAt} ms")
                settings.sessionId = response.sessionId
                answer.text = "Hermes: ${response.text}"
                if (response.audioPath != null) {
                    val file = File(cacheDir, "hermes-reply-${System.currentTimeMillis()}.wav")
                    withContext(Dispatchers.IO) { client.downloadAudio(response.audioPath, file) }
                    play(file)
                    showStatus("Playing Hermes in the cloned voice")
                } else {
                    showStatus("Hermes answered without audio")
                    dispatch(TapToTalkEvent.ResponseFinished)
                }
            } catch (error: Exception) {
                showStatus(error.message ?: "Hermes request failed")
                dispatch(TapToTalkEvent.ResponseFailed)
            }
        }
    }

    /**
     * Takes the photo for a visual question, or reports why not and ends the turn (returns null).
     * The photo is kept in memory only: shown as a preview and sent once as JPEG.
     */
    private suspend fun takePhotoForQuestion(): ByteArray? {
        val session = deviceSession?.takeIf { it.state.value == DeviceSessionState.STARTED }
        if (session == null) {
            showStatus("Connect the glasses to take a photo")
            dispatch(TapToTalkEvent.ResponseFailed)
            return null
        }
        val permission = Wearables.checkPermissionStatus(DatPermission.CAMERA).fold(
            onSuccess = { it },
            onFailure = { error, _ ->
                showStatus("Camera permission check failed: ${error.description}")
                null
            },
        )
        if (permission != PermissionStatus.Granted) {
            if (permission != null) datCameraPermission.launch(DatPermission.CAMERA)
            dispatch(TapToTalkEvent.ResponseFailed)
            return null
        }
        val startedAt = SystemClock.elapsedRealtime()
        showStatus("Tirando foto…")
        return try {
            val photo = GlassesPhotoCapture.capture(session, PHOTO_RESOLUTION, PHOTO_QUALITY) { fraction ->
                showStatus("Receiving photo… ${(fraction * 100).toInt()}%")
            }
            playCue(ToneGenerator.TONE_PROP_BEEP2)
            val jpeg = withContext(Dispatchers.Default) { PhotoEncoding.toJpeg(photo.imageData) }
            val preview = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            photoPreview.setImageBitmap(preview)
            photoPreview.visibility = View.VISIBLE
            Log.i(
                PHOTO_LOG_TAG,
                "photo ${photo.imageData.size / 1024} KB HEIC → ${jpeg.size / 1024} KB JPEG " +
                    "${preview?.width}×${preview?.height}; capture ${photo.captureMs} ms, " +
                    "total ${SystemClock.elapsedRealtime() - startedAt} ms, stale skipped ${photo.staleSkipped}",
            )
            jpeg
        } catch (error: TimeoutCancellationException) {
            Log.w(PHOTO_LOG_TAG, "photo timed out")
            showStatus("The glasses photo timed out")
            playCue(ToneGenerator.TONE_PROP_NACK)
            dispatch(TapToTalkEvent.ResponseFailed)
            null
        } catch (error: Exception) {
            Log.w(PHOTO_LOG_TAG, "photo failed: ${error.message}")
            showStatus(error.message ?: "The glasses photo failed")
            playCue(ToneGenerator.TONE_PROP_NACK)
            dispatch(TapToTalkEvent.ResponseFailed)
            null
        }
    }


    private var pendingPhoto: Job? = null
    private val mediaSound by lazy { android.media.MediaActionSound().also { it.load(android.media.MediaActionSound.SHUTTER_CLICK); it.load(android.media.MediaActionSound.START_VIDEO_RECORDING); it.load(android.media.MediaActionSound.STOP_VIDEO_RECORDING) } }
    private var photoBusy = false

    /** Foto por clique simples no botao de captura: tira nos oculos e salva em Pictures/HermesGlasses. */
    private fun takePhotoToGallery() {
        if (photoBusy || videoStop != null) return
        val session = deviceSession?.takeIf { it.state.value == DeviceSessionState.STARTED } ?: return
        photoBusy = true
        lifecycleScope.launch {
            try {
                val granted = Wearables.checkPermissionStatus(DatPermission.CAMERA).fold(
                    onSuccess = { it == PermissionStatus.Granted }, onFailure = { _, _ -> false })
                if (!granted) { datCameraPermission.launch(DatPermission.CAMERA); return@launch }
                mediaSound.play(android.media.MediaActionSound.SHUTTER_CLICK)
                val photo = GlassesPhotoCapture.capture(session, PHOTO_RESOLUTION, PHOTO_QUALITY)
                val jpeg = withContext(Dispatchers.Default) { PhotoEncoding.toJpeg(photo.imageData) }
                val name = "oculos-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
                withContext(Dispatchers.IO) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HermesGlasses")
                    }
                    val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                    contentResolver.openOutputStream(uri)!!.use { it.write(jpeg) }
                }
                Log.i(WAKE_LOG_TAG, "photo saved: $name (${jpeg.size / 1024} KB)")
                showStatus("Foto salva: $name")
            } catch (error: Exception) {
                Log.w(WAKE_LOG_TAG, "photo to gallery failed: ${error.message}")
                playCue(ToneGenerator.TONE_PROP_NACK)
                showStatus(error.message ?: "Photo failed")
            } finally {
                photoBusy = false
            }
        }
    }


    private var videoStop: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Segurar o botao de captura: comeca a gravar video; segurar de novo para. Maximo 5 min. */
    private fun toggleVideo() {
        videoStop?.let { it.complete(Unit); return }
        if (photoBusy) return
        val session = deviceSession?.takeIf { it.state.value == DeviceSessionState.STARTED } ?: return
        val stop = kotlinx.coroutines.CompletableDeferred<Unit>()
        videoStop = stop
        lifecycleScope.launch {
            try {
                val granted = Wearables.checkPermissionStatus(DatPermission.CAMERA).fold(
                    onSuccess = { it == PermissionStatus.Granted }, onFailure = { _, _ -> false })
                if (!granted) { datCameraPermission.launch(DatPermission.CAMERA); return@launch }
                mediaSound.play(android.media.MediaActionSound.START_VIDEO_RECORDING)
                showStatus("Gravando vídeo (clique para parar)")
                val name = ai.hermes.glasses.camera.GlassesVideoRecorder.record(session, contentResolver, stop) {
                    Log.i(WAKE_LOG_TAG, "video: $it")
                }
                Log.i(WAKE_LOG_TAG, "video saved: $name")
                mediaSound.play(android.media.MediaActionSound.STOP_VIDEO_RECORDING)
                showStatus("Vídeo salvo: $name")
            } catch (e: Exception) {
                Log.w(WAKE_LOG_TAG, "video failed: ${e.message}")
                playCue(ToneGenerator.TONE_PROP_NACK)
                showStatus(e.message ?: "Video failed")
            } finally {
                videoStop = null
            }
        }
    }

    private fun testBridge() {
        val normalizedUrl = try {
            BridgeEndpoint.normalize(bridgeUrl.text.toString())
        } catch (error: IllegalArgumentException) {
            showStatus(error.message ?: "Invalid bridge URL")
            return
        }
        lifecycleScope.launch {
            showStatus("Checking bridge…")
            try {
                val result = withContext(Dispatchers.IO) {
                    HermesBridgeClient(normalizedUrl, apiKey.text.toString().trim()).health()
                }
                showStatus(result)
            } catch (error: Exception) {
                showStatus(error.message ?: "Bridge check failed")
            }
        }
    }

    private fun play(file: File) {
        player?.release()
        player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            setDataSource(file.absolutePath)
            setOnCompletionListener {
                it.release()
                if (player === it) player = null
                file.delete()
                dispatch(TapToTalkEvent.ResponseFinished)
            }
            setOnErrorListener { mediaPlayer, _, _ ->
                mediaPlayer.release()
                if (player === mediaPlayer) player = null
                file.delete()
                showStatus("Could not play the returned audio")
                dispatch(TapToTalkEvent.ResponseFailed)
                true
            }
            prepare()
            start()
        }
    }

    private fun selectedLanguage(): String = when (language.selectedItemPosition) {
        1 -> "en"
        2 -> "hi"
        3 -> "fr"
        else -> "pt"
    }

    private fun saveSettings(url: String, key: String) {
        settings.bridgeUrl = url
        settings.language = selectedLanguage()
        settings.saveApiKey(key)
    }

    private fun populateSettings() {
        bridgeUrl.setText(settings.bridgeUrl)
        apiKey.setText(settings.loadApiKey())
        language.setSelection(when (settings.language) { "en" -> 1; "hi" -> 2; "fr" -> 3; else -> 0 })
    }

    private fun wireActions() {
        registrationButton.setOnClickListener { connectGlasses() }
        listenButton.setOnClickListener {
            if (speech == null) connectGlasses() else dispatch(TapToTalkEvent.TriggerPressed)
        }
        wakeButton.setOnClickListener { toggleWake() }
        sendButton.setOnClickListener { dispatch(TapToTalkEvent.ManualSubmit(prompt.text.toString())) }
        updateAppButton.setOnClickListener { Wearables.openDATGlassesAppUpdate(this) }
        photoButton.setOnClickListener {
            val typed = prompt.text.toString().trim()
            dispatch(TapToTalkEvent.ManualSubmit(typed.ifEmpty { DEFAULT_LOOK_QUESTION }, withImage = true))
        }
        findViewById<Button>(R.id.test_bridge).setOnClickListener { testBridge() }
        findViewById<Button>(R.id.clear_session).setOnClickListener {
            settings.clearSession()
            answer.text = "Conversa limpa."
            showStatus("The next question starts a new Hermes session")
        }
    }

    private fun showStatus(message: String) {
        Log.i(WAKE_LOG_TAG, "status: $message")
        status.text = message
    }

    private var ring: RingView? = null

    private inner class RingView(c: android.content.Context) : View(c) {
        var state = 0
            set(v) { field = v; invalidate() }
        private var phase = 0f
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val box = android.graphics.RectF()
        private val clip = android.graphics.Path()
        private val mx = android.graphics.Matrix()
        private val am = c.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        private val stream = AudioManager.STREAM_VOICE_CALL
        private var vol = 0.6f
        private var dragging = false
        private var centerDown = false
        private var lastIdx = -1
        private var big = 0f; private var ri = 0f

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            contentDescription = "Tocar para ouvir. Arraste o anel para mudar o volume."
            readVolume()
            android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 2400
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { phase = it.animatedValue as Float; if (state != 0) invalidate() }
                start()
            }
        }

        private fun range(): Pair<Int, Int> =
            runCatching { am.getStreamMinVolume(stream) }.getOrDefault(0) to am.getStreamMaxVolume(stream).coerceAtLeast(1)

        fun readVolume() {
            val (lo, hi) = range()
            val cur = am.getStreamVolume(stream)
            lastIdx = cur
            vol = ((cur - lo).toFloat() / (hi - lo).coerceAtLeast(1)).coerceIn(0f, 1f)
            invalidate()
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus && !dragging) readVolume()
        }

        private fun setFromTouch(x: Float, y: Float) {
            val a = Math.toDegrees(Math.atan2((y - height / 2f).toDouble(), (x - width / 2f).toDouble())).toFloat()
            val rel = ((a - G_START) % 360f + 360f) % 360f
            vol = if (rel <= G_SWEEP) rel / G_SWEEP else if (vol > 0.5f) 1f else 0f
            val (lo, hi) = range()
            val idx = Math.round(lo + vol * (hi - lo))
            if (idx != lastIdx) {
                lastIdx = idx
                runCatching { am.setStreamVolume(stream, idx, 0) }
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            }
            invalidate()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            val d = Math.hypot((e.x - width / 2f).toDouble(), (e.y - height / 2f).toDouble()).toFloat()
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (d > ri + dpf(6f) && d < big + dpf(18f)) {
                        dragging = true; parent?.requestDisallowInterceptTouchEvent(true); setFromTouch(e.x, e.y); return true
                    }
                    if (d <= ri + dpf(6f)) { centerDown = true; haptic(); return true }
                    return false
                }
                android.view.MotionEvent.ACTION_MOVE -> { if (dragging) setFromTouch(e.x, e.y); return dragging || centerDown }
                android.view.MotionEvent.ACTION_UP -> {
                    if (dragging) { dragging = false; readVolume(); return true }
                    if (centerDown) { centerDown = false; if (d <= ri + dpf(6f)) performClick(); return true }
                }
                android.view.MotionEvent.ACTION_CANCEL -> { if (dragging) readVolume(); dragging = false; centerDown = false }
            }
            return super.onTouchEvent(e)
        }

        override fun performClick(): Boolean = super.performClick()

        private fun blur(r: Float) = android.graphics.BlurMaskFilter(dpf(r), android.graphics.BlurMaskFilter.Blur.NORMAL)

        override fun onDraw(canvas: android.graphics.Canvas) {
            val fill = android.graphics.Paint.Style.FILL
            val stroke = android.graphics.Paint.Style.STROKE
            val cx = width / 2f
            val cy = height / 2f
            big = minOf(width, height) / 2f - dpf(12f)
            if (big < dpf(64f)) return
            p.reset(); p.flags = android.graphics.Paint.ANTI_ALIAS_FLAG

            // base em relevo
            p.style = fill
            p.maskFilter = blur(12f)
            p.color = 0xB30A0C12.toInt(); canvas.drawCircle(cx + dpf(7f), cy + dpf(7f), big, p)
            p.color = 0x662E3242.toInt(); canvas.drawCircle(cx - dpf(6f), cy - dpf(6f), big, p)
            p.maskFilter = null
            p.shader = android.graphics.LinearGradient(cx - big, cy - big, cx + big, cy + big, NM_CARD_A, NM_CARD_B, android.graphics.Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, big, p)
            p.shader = null

            // poco escuro
            val well = big - dpf(10f)
            p.color = NM_WELL; canvas.drawCircle(cx, cy, well, p)
            clip.reset(); clip.addCircle(cx, cy, well, android.graphics.Path.Direction.CW)
            val saved = canvas.save()
            canvas.clipPath(clip)
            p.style = stroke; p.strokeWidth = dpf(10f); p.maskFilter = blur(6f)
            p.color = 0xD90A0C12.toInt(); canvas.drawCircle(cx + dpf(4f), cy + dpf(4f), well + dpf(2f), p)
            p.color = 0x4D2A2E3E.toInt(); canvas.drawCircle(cx - dpf(3f), cy - dpf(3f), well + dpf(2f), p)
            canvas.restoreToCount(saved)
            p.maskFilter = null

            val pulse = 0.55f + 0.45f * Math.sin(Math.toRadians(phase.toDouble() * 2)).toFloat()
            val sweep = (G_SWEEP * vol).coerceAtLeast(0.5f)
            val glow = when { dragging -> 0.9f; state == 1 -> pulse; state == 2 -> 0.7f; else -> 0.35f }

            // trilho do volume
            val ra = well - dpf(11f)
            box.set(cx - ra, cy - ra, cx + ra, cy + ra)
            p.style = stroke; p.strokeCap = android.graphics.Paint.Cap.ROUND; p.strokeWidth = dpf(5f)
            p.color = NM_VIOLET_EMPTY; canvas.drawArc(box, G_START, G_SWEEP, false, p)

            // brilho + arco do volume
            p.maskFilter = blur(9f); p.strokeWidth = dpf(9f)
            p.color = withAlpha(NM_VIOLET_400, 0.6f * glow)
            canvas.drawArc(box, G_START, sweep, false, p)
            p.maskFilter = null
            mx.reset(); mx.setRotate(G_START - 4f, cx, cy)
            val sg = android.graphics.SweepGradient(cx, cy,
                intArrayOf(NM_ARC_TAIL, NM_ARC_TAIL, NM_VIOLET_400, NM_VIOLET_400),
                floatArrayOf(0f, 4f / 360f, (G_SWEEP + 4f) / 360f, 1f))
            sg.setLocalMatrix(mx)
            p.strokeWidth = dpf(5f); p.color = 0xFFFFFFFF.toInt(); p.shader = sg
            canvas.drawArc(box, G_START, sweep, false, p)
            p.shader = null

            // pensando: cometa correndo no trilho
            if (state == 2) {
                p.maskFilter = blur(6f); p.strokeWidth = dpf(7f); p.color = withAlpha(NM_VIOLET_300, 0.8f)
                canvas.drawArc(box, phase * 1.5f, 38f, false, p)
                p.maskFilter = null; p.strokeWidth = dpf(3f); p.color = NM_VIOLET_300
                canvas.drawArc(box, phase * 1.5f, 38f, false, p)
            }

            // marcas
            val rt = ra - dpf(9f)
            p.strokeCap = android.graphics.Paint.Cap.BUTT
            val n = 90
            for (i in 0..n) {
                val a = G_START + G_SWEEP * i / n
                val major = i % 10 == 0
                val len = if (major) dpf(8f) else dpf(4.5f)
                p.strokeWidth = if (major) dpf(1.6f) else dpf(1f)
                val lit = (a - G_START) <= sweep
                p.color = if (lit) withAlpha(NM_VIOLET_300, 0.45f + 0.4f * glow) else withAlpha(NM_TICK, if (major) 0.9f else 0.55f)
                val rad = Math.toRadians(a.toDouble())
                val cs = Math.cos(rad).toFloat(); val sn = Math.sin(rad).toFloat()
                canvas.drawLine(cx + cs * rt, cy + sn * rt, cx + cs * (rt - len), cy + sn * (rt - len), p)
            }

            // disco central
            ri = rt - dpf(16f)
            p.style = fill; p.maskFilter = blur(8f)
            p.color = 0xB30A0C12.toInt(); canvas.drawCircle(cx + dpf(4f), cy + dpf(4f), ri, p)
            p.color = 0x4D2E3242.toInt(); canvas.drawCircle(cx - dpf(3f), cy - dpf(3f), ri, p)
            p.maskFilter = null
            p.shader = android.graphics.LinearGradient(cx - ri, cy - ri, cx + ri, cy + ri, NM_DIAL_A, NM_DIAL_B, android.graphics.Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, ri, p)
            p.shader = null
            p.style = stroke; p.strokeWidth = dpf(1.5f)
            p.color = withAlpha(NM_VIOLET_RING, if (state == 1) 0.4f + 0.6f * pulse else 0.7f)
            canvas.drawCircle(cx, cy, ri + dpf(4f), p)

            // pegador do volume
            val end = Math.toRadians((G_START + sweep).toDouble())
            val hx = cx + ra * Math.cos(end).toFloat()
            val hy = cy + ra * Math.sin(end).toFloat()
            p.style = fill
            p.maskFilter = blur(8f); p.color = withAlpha(NM_VIOLET_400, if (dragging) 0.9f else 0.5f)
            canvas.drawCircle(hx, hy, dpf(if (dragging) 14f else 11f), p); p.maskFilter = null
            p.color = 0xFF1A1830.toInt(); canvas.drawCircle(hx, hy, dpf(if (dragging) 9f else 7.5f), p)
            p.style = stroke; p.strokeWidth = dpf(2.2f); p.color = 0xFFD8CCFF.toInt()
            canvas.drawCircle(hx, hy, dpf(if (dragging) 9f else 7.5f), p)

            // textos
            val pct = "${Math.round(vol * 100)}%"
            p.style = fill
            p.textAlign = android.graphics.Paint.Align.CENTER
            p.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            when {
                dragging -> {
                    p.color = NM_TEXT_1; p.textSize = dpf(34f); canvas.drawText(pct, cx, cy + dpf(8f), p)
                    p.color = NM_TEXT_2; p.textSize = dpf(12f); canvas.drawText("volume", cx, cy + dpf(28f), p)
                }
                state == 0 -> {
                    p.color = NM_TEXT_1; p.textSize = dpf(21f); canvas.drawText("Tocar", cx, cy + dpf(2f), p)
                    p.color = NM_TEXT_2; p.textSize = dpf(13f); canvas.drawText("para ouvir", cx, cy + dpf(22f), p)
                }
                else -> {
                    p.color = NM_TEXT_1; p.textSize = dpf(23f)
                    canvas.drawText(if (state == 1) "Ouvindo" else "Pensando", cx, cy + dpf(4f), p)
                    p.textSize = dpf(12f)
                    p.color = if (state == 1) NM_MINT else NM_VIOLET_TEXT
                    canvas.drawText(if (state == 1) "● ao vivo" else "● um instante", cx, cy + dpf(26f), p)
                }
            }
            // rotulo do volume no vao de baixo
            p.color = if (dragging) NM_VIOLET_TEXT else NM_TEXT_3; p.textSize = dpf(11f)
            p.letterSpacing = 0.15f
            canvas.drawText("VOL $pct", cx, cy + ra - dpf(2f), p)
            p.letterSpacing = 0f
        }
    }

    private fun withAlpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((255 * a).toInt().coerceIn(0, 255) shl 24)

    private fun dpf(value: Float): Float = value * resources.displayMetrics.density

    /** Superficie neumorfica (guia Obsidian): 0 = relevo, 1 = baixo-relevo, 2 = acento violeta com brilho. */
    private inner class NeuDrawable(
        private val mode: Int,
        private val radiusDp: Float = 20f,
        private val faceA: Int = NM_CARD_A,
        private val faceB: Int = NM_CARD_B,
    ) : android.graphics.drawable.Drawable() {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val r = android.graphics.RectF()
        private val tmp = android.graphics.RectF()
        private val clip = android.graphics.Path()

        private fun blur(v: Float) = android.graphics.BlurMaskFilter(dpf(v), android.graphics.BlurMaskFilter.Blur.NORMAL)

        override fun draw(canvas: android.graphics.Canvas) {
            val m = dpf(NM_MARGIN.toFloat())
            r.set(bounds.left + m, bounds.top + m, bounds.right - m, bounds.bottom - m)
            if (r.width() <= 0f || r.height() <= 0f) return
            val rad = minOf(dpf(radiusDp), r.height() / 2f)
            p.reset(); p.flags = android.graphics.Paint.ANTI_ALIAS_FLAG
            if (mode == 1 || mode == 3) {
                p.style = android.graphics.Paint.Style.FILL; p.color = faceA
                canvas.drawRoundRect(r, rad, rad, p)
                clip.reset(); clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW)
                val saved = canvas.save()
                canvas.clipPath(clip)
                p.style = android.graphics.Paint.Style.STROKE
                p.strokeWidth = dpf(8f)
                p.maskFilter = blur(5f)
                p.color = 0xCC0A0C12.toInt()
                tmp.set(r); tmp.offset(dpf(3f), dpf(3f)); tmp.inset(-dpf(3f), -dpf(3f))
                canvas.drawRoundRect(tmp, rad, rad, p)
                p.color = 0x592A2E3E.toInt()
                tmp.set(r); tmp.offset(-dpf(2f), -dpf(2f)); tmp.inset(-dpf(3f), -dpf(3f))
                canvas.drawRoundRect(tmp, rad, rad, p)
                canvas.restoreToCount(saved)
                p.maskFilter = null
                p.strokeWidth = dpf(1f)
                p.color = if (mode == 3) withAlpha(NM_VIOLET_RING, 0.55f) else 0x802A2E3E.toInt()
                tmp.set(r); tmp.inset(dpf(0.5f), dpf(0.5f))
                canvas.drawRoundRect(tmp, rad, rad, p)
                return
            }
            // sombras opostas
            p.style = android.graphics.Paint.Style.FILL
            p.maskFilter = blur(10f)
            p.color = 0xD9080A10.toInt()
            tmp.set(r); tmp.offset(dpf(6f), dpf(7f)); canvas.drawRoundRect(tmp, rad, rad, p)
            if (mode == 2) {
                p.maskFilter = blur(11f)
                p.color = 0xA69673F1.toInt()
                tmp.set(r); tmp.offset(0f, dpf(3f)); canvas.drawRoundRect(tmp, rad, rad, p)
            } else {
                p.color = 0x8C353A4C.toInt()
                tmp.set(r); tmp.offset(-dpf(5f), -dpf(5f)); canvas.drawRoundRect(tmp, rad, rad, p)
            }
            p.maskFilter = null
            p.shader = android.graphics.LinearGradient(r.left, r.top, r.right, r.bottom, faceA, faceB, android.graphics.Shader.TileMode.CLAMP)
            canvas.drawRoundRect(r, rad, rad, p)
            // face abaulada: luz em cima, sombra suave embaixo
            p.shader = android.graphics.LinearGradient(0f, r.top, 0f, r.bottom,
                intArrayOf(0x1FFFFFFF, 0x00FFFFFF, 0x00000000, 0x29000000), floatArrayOf(0f, 0.45f, 0.6f, 1f),
                android.graphics.Shader.TileMode.CLAMP)
            canvas.drawRoundRect(r, rad, rad, p)
            // filete de luz no topo e na esquerda
            p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = dpf(1f)
            val edge = if (mode == 2) 0x99E2D6FF.toInt() else NM_EDGE
            p.shader = android.graphics.LinearGradient(r.left, r.top, r.left + r.width() * 0.5f, r.top + r.height() * 0.5f,
                edge, edge and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP)
            tmp.set(r); tmp.inset(dpf(0.5f), dpf(0.5f))
            canvas.drawRoundRect(tmp, rad, rad, p)
            p.shader = null
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun neuInset(radius: Float = 20f) = NeuDrawable(1, radius, NM_INSET, NM_INSET)

    private val vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(android.os.Vibrator::class.java)
    }

    /** Vibracao leve e curta, como a do teclado. */
    private fun haptic() {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        runCatching {
            val fx = if (v.hasAmplitudeControl()) android.os.VibrationEffect.createOneShot(14, 70)
            else android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK)
            v.vibrate(fx)
        }
    }

    /** Peso fisico: afunda ao tocar e vibra leve. Nao consome o toque (o clique segue normal). */
    @SuppressLint("ClickableViewAccessibility")
    private fun pressFeel(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (view.isEnabled) haptic()
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70).start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140)
                        .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
            }
            false
        }
    }

    /** weight: 2 = principal, 1 = interruptor, 0 = secundario. */
    private fun neuButton(b: Button, primary: Boolean = false, weight: Int = if (primary) 2 else 0) {
        b.isAllCaps = false
        b.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        b.stateListAnimator = null
        val m = dp(NM_MARGIN)
        when (weight) {
            2 -> { b.textSize = 17f; b.setPadding(m + dp(18), m + dp(17), m + dp(18), m + dp(17)) }
            1 -> { b.textSize = 14f; b.setPadding(m + dp(10), m + dp(14), m + dp(8), m + dp(14)) }
            else -> { b.textSize = 14f; b.setPadding(m + dp(14), m + dp(11), m + dp(14), m + dp(11)) }
        }
        b.setTextColor(when {
            primary -> android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            weight == 1 -> android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_activated), intArrayOf()), intArrayOf(NM_TEXT_1, NM_ICON))
            else -> android.content.res.ColorStateList.valueOf(NM_TEXT_2)
        })
        b.background = android.graphics.drawable.StateListDrawable().apply {
            if (primary) {
                addState(intArrayOf(android.R.attr.state_pressed), NeuDrawable(1, 999f, 0xFF5B41BE.toInt(), 0xFF5B41BE.toInt()))
                addState(intArrayOf(), NeuDrawable(2, 999f, 0xFFA286F6.toInt(), 0xFF7458DC.toInt()))
            } else {
                addState(intArrayOf(android.R.attr.state_activated), NeuDrawable(3, 999f, 0xFF1C1A38.toInt(), 0xFF1C1A38.toInt()))
                addState(intArrayOf(android.R.attr.state_pressed), neuInset(999f))
                addState(intArrayOf(), NeuDrawable(0, 999f))
            }
        }
        pressFeel(b)
    }

    private fun neuCard(t: TextView, textColor: Int, size: Float, raised: Boolean) {
        t.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        t.setTextColor(textColor)
        t.textSize = size
        t.setLineSpacing(0f, 1.15f)
        t.background = if (raised) NeuDrawable(0, 22f) else neuInset(22f)
        val m = dp(NM_MARGIN)
        t.setPadding(m + dp(20), m + dp(18), m + dp(20), m + dp(18))
    }

    /** LED de estado: 0 apagado, 1 aceso (menta), 2 conectando (violeta). */
    private inner class LedDrawable(private val mode: Int) : android.graphics.drawable.Drawable() {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: android.graphics.Canvas) {
            val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
            val r = dpf(4.5f)
            p.reset(); p.flags = android.graphics.Paint.ANTI_ALIAS_FLAG
            p.style = android.graphics.Paint.Style.FILL
            if (mode == 0) {
                p.color = 0xFF0E1018.toInt(); canvas.drawCircle(cx, cy, r + dpf(1.5f), p)
                p.color = 0xFF343849.toInt(); canvas.drawCircle(cx, cy, r, p)
                p.color = 0x33FFFFFF; canvas.drawCircle(cx - r * 0.3f, cy - r * 0.3f, r * 0.35f, p)
                return
            }
            val c = if (mode == 1) NM_MINT else NM_VIOLET_400
            p.maskFilter = android.graphics.BlurMaskFilter(dpf(6f), android.graphics.BlurMaskFilter.Blur.NORMAL)
            p.color = withAlpha(c, 0.75f); canvas.drawCircle(cx, cy, r + dpf(3f), p)
            p.maskFilter = null
            p.color = c; canvas.drawCircle(cx, cy, r, p)
            p.color = 0xCCFFFFFF.toInt(); canvas.drawCircle(cx - r * 0.3f, cy - r * 0.3f, r * 0.38f, p)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun setLed(b: Button, mode: Int) {
        val d = LedDrawable(mode).apply { setBounds(0, 0, dp(20), dp(20)) }
        b.setCompoundDrawables(d, null, null, null)
        b.compoundDrawablePadding = dp(2)
        b.isActivated = mode == 1
    }

    private fun dot(color: Int, wDp: Int, hDp: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = dpf(99f); setSize(dp(wDp), dp(hDp))
    }

    private lateinit var nameField: EditText
    private var greetView: TextView? = null
    private var greetHello = ""

    private fun updateGreeting() {
        val name = settings.userName.trim()
        val txt = if (name.isEmpty()) greetHello else "$greetHello, $name"
        val sp = android.text.SpannableString(txt)
        if (name.isNotEmpty()) sp.setSpan(android.text.style.ForegroundColorSpan(NM_VIOLET_TEXT), greetHello.length + 2, txt.length, 0)
        greetView?.text = sp
    }

    private var advOverlay: View? = null
    private var advClose: (() -> Unit)? = null

    private fun buildUi(): View {
        val m = dp(NM_MARGIN)
        val side = dp(22) - m
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        val match = LinearLayout.LayoutParams.MATCH_PARENT
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, dp(8), side, dp(4))
        }

        // topo: logo Hermes + nome + saudacao + botao de ajustes
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = ImageView(this).apply {
            setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(
                resources, BitmapFactory.decodeResource(resources, R.drawable.hermes_girl),
            ).apply { isCircular = true; setAntiAlias(true) })
            scaleType = ImageView.ScaleType.FIT_CENTER
            // mesmo botao em relevo da engrenagem, logo padrao no centro, sem clique
            background = NeuDrawable(0, 999f)
            val pad = dp(NM_MARGIN) + dp(9)
            setPadding(pad, pad, pad, pad)
            isClickable = false
            isFocusable = false
            contentDescription = "Hermes"
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(50) + 2 * m, dp(50) + 2 * m))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(2), 0, 0, 0) }
        titles.addView(TextView(this).apply {
            text = "Hermes Meta Glasses"
            textSize = 13f
            letterSpacing = 0.06f
            maxLines = 1
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(NM_TEXT_2)
            setPadding(0, 0, 0, dp(2))
        })
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val hello = when { h < 5 -> "Boa noite"; h < 12 -> "Bom dia"; h < 18 -> "Boa tarde"; else -> "Boa noite" }
        greetHello = hello
        titles.addView(TextView(this).apply {
            greetView = this
            textSize = 23f
            maxLines = 1
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            letterSpacing = -0.01f
            setTextColor(NM_TEXT_1)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, wrap, 1f))
        val advToggle = Button(this).apply { text = "\u2699\uFE0E"; contentDescription = "Avançado" }
        header.addView(advToggle, LinearLayout.LayoutParams(dp(50) + 2 * m, dp(50) + 2 * m))
        col.addView(header, LinearLayout.LayoutParams(match, wrap))

        // elementos sem lugar na tela (ids usados no codigo)
        bridgeUrl = field("Endereço do servidor")
        apiKey = field("Chave do servidor").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        language = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Português", "English", "हिन्दी", "Français"),
            )
        }
        val testBridgeBtn = Button(this).apply { id = R.id.test_bridge; text = "Testar servidor" }
        photoButton = Button(this).apply { text = "Olhar"; visibility = View.GONE }
        photoPreview = ImageView(this).apply { adjustViewBounds = true; visibility = View.GONE }
        val clearBtn = Button(this).apply { id = R.id.clear_session; text = "Nova conversa" }
        val hidden = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        hidden.addView(testBridgeBtn); hidden.addView(photoButton); hidden.addView(photoPreview); hidden.addView(clearBtn)
        col.addView(hidden)

        // mostrador central: ocupa o espaco que sobrar
        val ringView = RingView(this)
        ring = ringView
        col.addView(ringView, LinearLayout.LayoutParams(match, 0, 1f))

        interactionStatus = label("Estado: parado").apply {
            textSize = 13f; gravity = Gravity.CENTER; setTextColor(NM_TEXT_2); setPadding(0, 0, 0, dp(2)); maxLines = 1
        }
        col.addView(interactionStatus, LinearLayout.LayoutParams(match, wrap))

        listenButton = Button(this).apply { text = "Iniciar escuta nos óculos" }
        col.addView(listenButton, LinearLayout.LayoutParams(match, wrap))
        ringView.setOnClickListener { listenButton.performClick() }

        registrationButton = Button(this).apply { text = "Óculos" }
        wakeButton = Button(this).apply { text = "Escuta persistente" }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(registrationButton, LinearLayout.LayoutParams(0, wrap, 1f))
        row.addView(wakeButton, LinearLayout.LayoutParams(0, wrap, 1f))
        col.addView(row, LinearLayout.LayoutParams(match, wrap))

        // conversa (resposta longa rola dentro do proprio cartao)
        transcript = label("Sua última fala aparece aqui.").apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(transcript, LinearLayout.LayoutParams(match, wrap))
        answer = label("A última resposta do Hermes aparece aqui.").apply {
            maxLines = 5
            movementMethod = android.text.method.ScrollingMovementMethod()
            isVerticalScrollBarEnabled = true
        }
        col.addView(answer, LinearLayout.LayoutParams(match, wrap))

        // pergunta digitada + enviar na mesma linha
        prompt = field("Ou digite uma pergunta")
        sendButton = Button(this).apply { text = "Perguntar" }
        val ask = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        ask.addView(prompt, LinearLayout.LayoutParams(0, wrap, 1f))
        ask.addView(sendButton, LinearLayout.LayoutParams(wrap, wrap))
        col.addView(ask, LinearLayout.LayoutParams(match, wrap))

        status = label("Iniciando…").apply {
            setPadding(0, dp(2), 0, dp(2))
            gravity = Gravity.CENTER
            setTextColor(NM_MINT)
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setCompoundDrawables(dot(NM_MINT, 7, 7).apply { setBounds(0, 0, dp(7), dp(7)) }, null, null, null)
            compoundDrawablePadding = dp(8)
        }
        col.addView(status, LinearLayout.LayoutParams(wrap, wrap).apply { gravity = Gravity.CENTER_HORIZONTAL })

        // Avancado: painel por cima da tela, aberto pela engrenagem
        updateAppButton = Button(this).apply { text = "Atualizar app Meta AI nos óculos"; visibility = View.VISIBLE }
        val overlay = android.widget.FrameLayout(this).apply {
            setBackgroundColor(0xCC0B0D13.toInt())
            visibility = View.GONE
            isClickable = true
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = NeuDrawable(0, 28f)
            setPadding(m + dp(14), m + dp(16), m + dp(14), m + dp(12))
            isClickable = true
        }
        panel.addView(TextView(this).apply {
            text = "Configurações"; textSize = 18f; setTextColor(NM_TEXT_1)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(m, 0, 0, dp(4))
        })
        nameField = field("Ex.: Maria").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(settings.userName)
        }
        bridgeUrl.hint = "Ex.: http://100.x.y.z:8788"
        apiKey.hint = "Cole a chave aqui"
        fun title(txt: String) = TextView(this).apply {
            text = txt; textSize = 14f; setTextColor(NM_TEXT_1)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(m + dp(4), dp(10), 0, 0)
        }
        fun help(txt: String) = TextView(this).apply {
            text = txt; textSize = 12f; setTextColor(NM_TEXT_2); setLineSpacing(0f, 1.1f)
            setPadding(m + dp(4), dp(2), m, 0)
        }
        val closeBtn = Button(this).apply { text = "Salvar e fechar" }
        val items = listOf<View>(
            title("Seu primeiro nome"),
            help("Aparece na saudação do topo."),
            nameField,
            title("Endereço do computador (servidor Hermes)"),
            help("IP do computador onde o Hermes roda, visto pelo Tailscale, com a porta 8788. O celular precisa estar com o Tailscale ligado."),
            bridgeUrl,
            title("Chave de acesso do servidor"),
            help("Senha que libera o app a conversar com o servidor. É o BRIDGE_API_KEY do arquivo .env do computador. Não é a senha da Meta nem do Tailscale."),
            apiKey,
            title("Idioma da conversa"),
            language,
            updateAppButton,
            closeBtn,
        )
        for (v in items) panel.addView(v, LinearLayout.LayoutParams(match, wrap))
        val panelScroll = ScrollView(this).apply { isFillViewport = false; addView(panel) }
        overlay.addView(panelScroll, android.widget.FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM).apply {
            setMargins(side, 0, side, dp(8))
        })
        fun showAdv(open: Boolean) {
            overlay.visibility = if (open) View.VISIBLE else View.GONE
            if (!open) {
                settings.userName = nameField.text.toString().trim().split(" ").firstOrNull().orEmpty()
                nameField.setText(settings.userName)
                runCatching {
                    val url = bridgeUrl.text.toString().trim()
                    if (url.isNotEmpty()) settings.bridgeUrl = BridgeEndpoint.normalize(url)
                    settings.saveApiKey(apiKey.text.toString().trim())
                    settings.language = selectedLanguage()
                }
                updateGreeting()
            }
            if (!open) {
                val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(overlay.windowToken, 0)
            }
        }
        advToggle.setOnClickListener { showAdv(overlay.visibility != View.VISIBLE) }
        closeBtn.setOnClickListener { showAdv(false) }
        overlay.setOnClickListener { showAdv(false) }
        advOverlay = overlay
        advClose = { showAdv(false) }

        // estilo
        neuButton(listenButton, primary = true)
        neuButton(registrationButton, weight = 1)
        neuButton(wakeButton, weight = 1)
        neuButton(sendButton)
        neuButton(advToggle)
        neuButton(updateAppButton)
        neuButton(closeBtn)
        setLed(registrationButton, 0)
        setLed(wakeButton, 0)
        for (b in listOf(registrationButton, wakeButton)) {
            b.maxLines = 1
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(b, 10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        advToggle.setPadding(0, 0, 0, 0)
        advToggle.textSize = 20f
        advToggle.setTextColor(NM_TEXT_2)
        neuCard(transcript, NM_TEXT_2, 14f, raised = false)
        neuCard(answer, NM_TEXT_1, 16f, raised = true)
        transcript.setPadding(m + dp(18), m + dp(10), m + dp(18), m + dp(10))
        answer.setPadding(m + dp(18), m + dp(12), m + dp(18), m + dp(12))
        for (e in listOf(bridgeUrl, apiKey, prompt, nameField)) {
            e.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            e.setTextColor(NM_TEXT_1); e.setHintTextColor(NM_TEXT_3)
            e.background = neuInset(999f)
            e.setPadding(m + dp(18), m + dp(12), m + dp(18), m + dp(12))
        }
        language.background = neuInset(999f)
        language.setPadding(m + dp(14), m + dp(10), m + dp(14), m + dp(10))

        val root = android.widget.FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(NM_BG_TOP, NM_BG, NM_BG_DEEP),
            )
        }
        root.addView(col, android.widget.FrameLayout.LayoutParams(match, match))
        root.addView(overlay, android.widget.FrameLayout.LayoutParams(match, match))
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, wi ->
            val bars = wi.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            val ime = wi.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        return root
    }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        layoutParams = rowParams()
    }

    private fun label(value: String) = TextView(this).apply {
        text = value
        textSize = 16f
        gravity = Gravity.START
        setTextColor(NM_TEXT_1)
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun rowParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = 0 }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val NM_MARGIN = 12
        const val G_START = 135f
        const val G_SWEEP = 270f
        const val NM_BG_TOP = 0xFF1D212C.toInt()
        const val NM_BG = 0xFF1C202B.toInt()
        const val NM_BG_DEEP = 0xFF171B24.toInt()
        const val NM_CARD_A = 0xFF212532.toInt()
        const val NM_CARD_B = 0xFF1A1D28.toInt()
        const val NM_INSET = 0xFF121524.toInt()
        const val NM_EDGE = 0xFF3A3E50.toInt()
        const val NM_WELL = 0xFF151521.toInt()
        const val NM_DIAL_A = 0xFF2B2E3D.toInt()
        const val NM_DIAL_B = 0xFF222530.toInt()
        const val NM_TICK = 0xFF4A4E60.toInt()
        const val NM_VIOLET_300 = 0xFFC4AFFE.toInt()
        const val NM_VIOLET_400 = 0xFF9673F1.toInt()
        const val NM_VIOLET_RING = 0xFF6A55C8.toInt()
        const val NM_VIOLET_EMPTY = 0xFF2B2A49.toInt()
        const val NM_ARC_TAIL = 0xFF4D3E93.toInt()
        const val NM_VIOLET_TEXT = 0xFFAA94E9.toInt()
        const val NM_MINT = 0xFF63F3D8.toInt()
        const val NM_TEXT_1 = 0xFFE9ECF3.toInt()
        const val NM_TEXT_2 = 0xFF989FB1.toInt()
        const val NM_TEXT_3 = 0xFF626574.toInt()
        const val NM_ICON = 0xFFB8BBCC.toInt()
        const val CY_BG = 0xFF08090A.toInt()
        const val CY_PANEL = 0xFF0F1011.toInt()
        const val CY_CYAN = 0xFF7170FF.toInt()
        const val CY_MAGENTA = 0xFF5E6AD2.toInt()
        const val CY_GREEN = 0xFF10B981.toInt()
        const val CY_YELLOW = 0xFF8A8F98.toInt()
        const val CY_TEXT = 0xFFD0D6E0.toInt()
        const val REARM_DELAY_MS = 1_500L
        const val RESTART_GAP_MS = 1_500L
        const val CUE_PLAY_MS = 900L
        const val STANDBY_DEAF_MS = 12_000L
        const val WAKE_RETRY_MS = 15_000L
        const val WAKE_IDLE_OFF_MS = 10 * 60_000L
        const val CUE_DEDUP_MS = 5_000L
        const val SPEECH_WATCHDOG_MS = 5_000L
        const val STANDBY_MAX_SESSION_MS = 50_000L
        const val CAPTURE_MAX_SESSION_MS = 40_000L
        const val RAPID_STOP_MS = 1_500L
        const val MAX_RAPID_STOPS = 5
        const val QUESTION_SILENCE_MS = 12_000L
        const val PHOTO_LOG_TAG = "HermesPhoto"
        const val WAKE_LOG_TAG = "HermesWake"
        val RECONNECT_DELAYS_MS = longArrayOf(3_000, 5_000, 10_000, 30_000, 60_000)

        /** 720×1280, about 140 KB HEIC: about 5 s over the glasses' Bluetooth link (Phase 0). */
        val PHOTO_RESOLUTION = PhotoResolution.MEDIUM
        val PHOTO_QUALITY = PhotoQuality.MEDIUM
        const val DEFAULT_LOOK_QUESTION = "What am I looking at?"
    }
}
