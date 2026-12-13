package com.custom.vnote

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================================
// 1. 전체 앱 동작 제어 엔진 (상태, 타이머, 녹음/전송/저장 흐름)
// ============================================================================
class VNoteEngine(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onStatusChanged(message: String, isError: Boolean)
        fun onResultTextChanged(text: String, visible: Boolean)
        fun onToast(message: String)
        fun onExitRequested(removeTask: Boolean)
    }

    private var wavRecorder: WavRecorder? = null
    private var audioFile: File? = null
    private var hasPendingAudio = false
    private var isProcessing = false
    private var isStartupCheckInProgress = false
    private var isDestroyed = false

    var isExiting = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val maxRecordMs = 10 * 60 * 1000L
    private val autoTimeoutRunnable = Runnable { processAudio(autoClose = true) }

    private val netWatchRunnable = object : Runnable {
        override fun run() {
            if (wavRecorder?.isRecording != true && !isProcessing && !isDestroyed && !isExiting) {
                attemptStartWhenReady()
            }
        }
    }

    fun playStartupChime() {
        VNoteAudio.playChimeSound()
    }

    fun isBusyOrRecording(): Boolean {
        return wavRecorder?.isRecording == true || isProcessing || isExiting
    }

    fun prepareInitialState() {
        if (isBusyOrRecording() || isDestroyed) return
        mainHandler.removeCallbacks(netWatchRunnable)
        attemptStartWhenReady()
    }

    fun onAudioPermissionDenied() {
        listener.onStatusChanged("연결상태확인", isError = true)
        mainHandler.removeCallbacks(netWatchRunnable)
        mainHandler.postDelayed(netWatchRunnable, 3000)
    }

    fun checkReadyState(): Boolean {
        if (wavRecorder?.isRecording == true || isProcessing) return true
        val hasPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm || !VNoteApi.isNetworkConnected(context) || VNotePrefs.getApiKey(context).isEmpty()) {
            listener.onStatusChanged("연결상태확인", isError = true)
            return false
        }
        listener.onStatusChanged("준비완료", isError = false)
        return true
    }

    private fun attemptStartWhenReady() {
        if (isBusyOrRecording() || isStartupCheckInProgress || isDestroyed) return

        val hasRecordPermission = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val apiKey = VNotePrefs.getApiKey(context)
        if (!hasRecordPermission || !VNoteApi.isNetworkConnected(context) || apiKey.isEmpty()) {
            listener.onStatusChanged("연결상태확인", isError = true)
            mainHandler.removeCallbacks(netWatchRunnable)
            mainHandler.postDelayed(netWatchRunnable, 3000)
            return
        }

        isStartupCheckInProgress = true
        listener.onStatusChanged("연결상태확인", isError = true)
        val baseUrl = VNotePrefs.getBaseUrl(context)
        val modelName = VNotePrefs.getModel(context)

        Thread {
            val isReady = VNoteApi.verifyApiKeyAndModel(baseUrl, apiKey, modelName)
            mainHandler.post {
                isStartupCheckInProgress = false
                if (isBusyOrRecording() || isDestroyed) return@post

                if (isReady) {
                    mainHandler.removeCallbacks(netWatchRunnable)
                    listener.onStatusChanged("준비완료", isError = false)
                } else {
                    listener.onStatusChanged("연결상태확인", isError = true)
                    mainHandler.removeCallbacks(netWatchRunnable)
                    mainHandler.postDelayed(netWatchRunnable, 5000)
                }
            }
        }.start()
    }

    fun handleAutoAction() {
        if (isProcessing || isExiting || isDestroyed) return

        if (wavRecorder?.isRecording == true || (hasPendingAudio && audioFile?.exists() == true)) {
            processAudio(autoClose = true)
        } else {
            if (!checkReadyState()) return
            listener.onResultTextChanged("", visible = false)
            hasPendingAudio = false
            startRecording()
        }
    }

    fun handleRecordOnlyAction() {
        if (isProcessing || isExiting || isDestroyed) return
        if (wavRecorder?.isRecording == true) {
            listener.onToast("이미 녹음 중입니다.")
            return
        }
        if (!checkReadyState()) return
        listener.onResultTextChanged("", visible = false)
        hasPendingAudio = false
        startRecording()
    }

    fun handleSaveAndClose(currentBoxText: String) {
        if (isProcessing || isExiting || isDestroyed) return

        if (wavRecorder?.isRecording == true) {
            mainHandler.removeCallbacks(autoTimeoutRunnable)
            wavRecorder?.stop()
            wavRecorder = null
        }

        val trimmed = currentBoxText.trim()
        if (trimmed.isNotEmpty() && trimmed != VNoteStorage.NO_SPEECH_TEXT) {
            hasPendingAudio = false
            saveTextAndExit(trimmed)
        } else {
            exitWithoutSaving(removeTask = true)
        }
    }

    fun resetToInitial() {
        if (isProcessing || isExiting || isDestroyed) {
            listener.onToast("전송 중에는 지울 수 없습니다.")
            return
        }

        listener.onResultTextChanged("", visible = false)
        if (wavRecorder?.isRecording == true) {
            listener.onStatusChanged("녹음중..", isError = false)
        } else {
            hasPendingAudio = false
            audioFile?.delete()
            audioFile = null
            checkReadyState()
        }
    }

    private fun startRecording() {
        if (wavRecorder?.isRecording == true || isExiting || isDestroyed) return
        val file = File(context.cacheDir, "voice_record.wav")
        audioFile = file
        hasPendingAudio = false
        val rec = WavRecorder(file)
        if (rec.start()) {
            wavRecorder = rec
            listener.onStatusChanged("녹음중..", isError = false)
            mainHandler.removeCallbacks(autoTimeoutRunnable)
            mainHandler.postDelayed(autoTimeoutRunnable, maxRecordMs)
        } else {
            listener.onStatusChanged("연결상태확인", isError = true)
            mainHandler.removeCallbacks(netWatchRunnable)
            mainHandler.postDelayed(netWatchRunnable, 3000)
        }
    }

    fun processAudio(autoClose: Boolean) {
        if (isProcessing || isExiting || isDestroyed) return

        var stoppedJustNow = false
        if (wavRecorder?.isRecording == true) {
            mainHandler.removeCallbacks(autoTimeoutRunnable)
            wavRecorder?.stop()
            wavRecorder = null
            hasPendingAudio = true
            stoppedJustNow = true
        }

        val file = audioFile
        if (!hasPendingAudio || file == null || !file.exists() || file.length() < 500) {
            hasPendingAudio = false
            if (stoppedJustNow) {
                showNoSpeechState()
            } else {
                listener.onStatusChanged("녹음파일 없음", isError = true)
            }
            return
        }

        if (!VNoteApi.isNetworkConnected(context)) {
            listener.onStatusChanged("연결확인", isError = true)
            return
        }

        val apiKey = VNotePrefs.getApiKey(context)
        if (apiKey.isEmpty()) {
            listener.onStatusChanged("API 입력 확인", isError = true)
            return
        }

        if (!VNoteAudio.hasVoiceActivity(file)) {
            showNoSpeechState()
            return
        }

        isProcessing = true
        listener.onStatusChanged("전송중..", isError = false)
        val baseUrl = VNotePrefs.getBaseUrl(context)
        val modelName = VNotePrefs.getModel(context)
        val language = VNotePrefs.getLanguage(context)

        Thread {
            try {
                val formattedText = VNoteApi.transcribeAudio(baseUrl, file, apiKey, modelName, language)
                mainHandler.post {
                    isProcessing = false
                    if (isExiting || isDestroyed) return@post

                    if (formattedText.isNotEmpty()) {
                        hasPendingAudio = false
                        if (autoClose) {
                            listener.onResultTextChanged("", visible = false)
                            saveTextAndExit(formattedText)
                        } else {
                            file.delete()
                            audioFile = null
                            listener.onResultTextChanged(formattedText, visible = true)
                            listener.onStatusChanged("수신 완료!", isError = false)
                        }
                    } else {
                        showNoSpeechState()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    isProcessing = false
                    if (isExiting || isDestroyed) return@post
                    if (!VNoteApi.isNetworkConnected(context)) {
                        listener.onStatusChanged("연결확인", isError = true)
                    } else {
                        listener.onStatusChanged("전송실패 (${e.message})", isError = true)
                    }
                }
            }
        }.start()
    }

    private fun showNoSpeechState() {
        hasPendingAudio = false
        audioFile?.delete()
        audioFile = null
        listener.onResultTextChanged(VNoteStorage.NO_SPEECH_TEXT, visible = true)
        listener.onStatusChanged(VNoteStorage.NO_SPEECH_TEXT, isError = true)
    }

    private fun saveTextAndExit(text: String) {
        try {
            val saved = VNoteStorage.saveNote(text)
            audioFile?.delete()
            audioFile = null
            listener.onToast("저장됨: ${saved.folderName}/${saved.fileName}")
            exitWithSound(removeTask = true)
        } catch (_: Exception) {
            listener.onStatusChanged("기타오류", isError = true)
        }
    }

    fun exitWithoutSaving(removeTask: Boolean) {
        hasPendingAudio = false
        audioFile?.delete()
        audioFile = null
        exitWithSound(removeTask = removeTask)
    }

    private fun exitWithSound(removeTask: Boolean) {
        if (isExiting || isDestroyed) return
        isExiting = true
        mainHandler.removeCallbacksAndMessages(null)
        if (wavRecorder?.isRecording == true) {
            wavRecorder?.stop()
            wavRecorder = null
        }
        VNoteAudio.playChimeSound {
            if (!isDestroyed) {
                listener.onExitRequested(removeTask)
            }
        }
    }

    fun testAndFetchModels(
        baseUrl: String,
        apiKey: String,
        onResult: (VNoteApi.ModelFetchResult) -> Unit
    ) {
        if (!VNoteApi.isNetworkConnected(context)) {
            onResult(VNoteApi.ModelFetchResult(emptyList(), "▶ 실패: 인터넷 연결이 끊겨 있습니다."))
            return
        }
        if (apiKey.isEmpty()) {
            onResult(VNoteApi.ModelFetchResult(emptyList(), "▶ 실패: API Key를 먼저 입력하세요."))
            return
        }
        Thread {
            val result = VNoteApi.fetchAvailableModels(baseUrl, apiKey)
            mainHandler.post {
                if (!isDestroyed) onResult(result)
            }
        }.start()
    }

    fun destroy() {
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        wavRecorder?.stop()
        wavRecorder = null
    }
}

// ============================================================================
// 2. 설정값 저장소 (SharedPreferences)
// ============================================================================
object VNotePrefs {
    private const val PREFS_NAME = "stt_prefs"
    const val DEFAULT_MODEL = "whisper-large-v3-turbo"

    fun getDefaultBaseUrl(): String {
        return StringBuilder()
            .append("https://")
            .append("api.")
            .append("groq.")
            .append("com/")
            .append("openai/")
            .append("v1/")
            .toString()
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.replace(Regex("\\s+"), "").ifEmpty { getDefaultBaseUrl() }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    fun getBaseUrl(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("api_base_url", getDefaultBaseUrl()) ?: getDefaultBaseUrl()
        return normalizeBaseUrl(saved)
    }

    fun getApiKey(context: Context): String {
        return (context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("groq_api_key", "") ?: "").replace(Regex("\\s+"), "")
    }

    fun getModel(context: Context): String {
        return (context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("groq_model", DEFAULT_MODEL) ?: DEFAULT_MODEL).trim()
    }

    fun getModelList(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("cached_models_list", "") ?: ""
        val parsed = raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val current = getModel(context)
        if (current.isNotEmpty() && !parsed.contains(current)) {
            parsed.add(0, current)
        }
        return parsed.distinct()
    }

    fun getLanguage(context: Context): String {
        return (context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("stt_language", "ko") ?: "ko").trim()
    }

    fun getStatusFontSize(context: Context): Float {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat("status_font_size", 23f)
    }

    fun getBodyFontSize(context: Context): Float {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat("body_font_size", 18f)
    }

    fun getButtonFontSize(context: Context): Float {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat("button_font_size", 13.5f)
    }

    fun getAutoSaveKey(context: Context): Int {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt("auto_save_key_code", KeyEvent.KEYCODE_NUMPAD_1)
    }

    fun saveSettings(
        context: Context,
        baseUrl: String,
        apiKey: String,
        model: String,
        models: List<String>,
        language: String,
        statusSize: Float,
        bodySize: Float,
        buttonSize: Float,
        autoSaveKeyCode: Int
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("api_base_url", baseUrl)
            .putString("groq_api_key", apiKey)
            .putString("groq_model", model)
            .putString("cached_models_list", models.joinToString("\n"))
            .putString("stt_language", language)
            .putFloat("status_font_size", statusSize)
            .putFloat("body_font_size", bodySize)
            .putFloat("button_font_size", buttonSize)
            .putInt("auto_save_key_code", autoSaveKeyCode)
            .apply()
    }
}

// ============================================================================
// 3. WAV 녹음기 (16kHz, 16-bit PCM, Mono)
// ============================================================================
class WavRecorder(private val outFile: File) {
    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null
    @Volatile var isRecording = false
        private set

    fun start(): Boolean {
        if (isRecording) return true
        return try {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            if (outFile.exists()) outFile.delete()

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                minBufSize * 2
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                false
            } else {
                audioRecord?.startRecording()
                isRecording = true
                recordThread = Thread {
                    writeWavFile(minBufSize * 2, sampleRate)
                }.apply { start() }
                true
            }
        } catch (_: Exception) {
            isRecording = false
            false
        }
    }

    fun stop() {
        if (!isRecording) return
        isRecording = false
        try {
            recordThread?.join(1000)
        } catch (_: Exception) {}
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        recordThread = null
    }

    private fun writeWavFile(bufferSize: Int, sampleRate: Int) {
        val data = ByteArray(bufferSize)
        var totalAudioLen = 0L
        try {
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.write(ByteArray(44))
                while (isRecording) {
                    val read = audioRecord?.read(data, 0, data.size) ?: -1
                    if (read > 0) {
                        raf.write(data, 0, read)
                        totalAudioLen += read
                    }
                }
                val totalDataLen = totalAudioLen + 36
                val byteRate = (sampleRate * 2).toLong()
                val header = ByteArray(44)
                header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
                header[4] = (totalDataLen and 0xff).toByte(); header[5] = ((totalDataLen shr 8) and 0xff).toByte()
                header[6] = ((totalDataLen shr 16) and 0xff).toByte(); header[7] = ((totalDataLen shr 24) and 0xff).toByte()
                header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
                header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
                header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
                header[20] = 1; header[21] = 0
                header[22] = 1; header[23] = 0
                header[24] = (sampleRate and 0xff).toByte(); header[25] = ((sampleRate shr 8) and 0xff).toByte()
                header[26] = ((sampleRate shr 16) and 0xff).toByte(); header[27] = ((sampleRate shr 24) and 0xff).toByte()
                header[28] = (byteRate and 0xff).toByte(); header[29] = ((byteRate shr 8) and 0xff).toByte()
                header[30] = ((byteRate shr 16) and 0xff).toByte(); header[31] = ((byteRate shr 24) and 0xff).toByte()
                header[32] = 2; header[33] = 0
                header[34] = 16; header[35] = 0
                header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
                header[40] = (totalAudioLen and 0xff).toByte(); header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
                header[42] = ((totalAudioLen shr 16) and 0xff).toByte(); header[43] = ((totalAudioLen shr 24) and 0xff).toByte()
                raf.seek(0)
                raf.write(header)
            }
        } catch (_: Exception) {}
    }
}

// ============================================================================
// 4. 오디오 유틸 (시작/종료 "띠링" 알람음 + 무음/잡음 1차 감지)
// ============================================================================
object VNoteAudio {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun playChimeSound(onComplete: (() -> Unit)? = null) {
        val sampleRate = 22050
        val durationMs = 280
        val numSamples = sampleRate * durationMs / 1000
        val pcm = ShortArray(numSamples)

        val splitSample = sampleRate * 85 / 1000
        for (i in 0 until numSamples) {
            val isFirst = i < splitSample
            val noteIndex = if (isFirst) i else (i - splitSample)
            val noteLen = if (isFirst) splitSample else (numSamples - splitSample)
            val t = noteIndex.toDouble() / sampleRate
            val freq = if (isFirst) 1046.5 else 1568.0 // C6 -> G6 ("띠-링")

            val attackSamples = max(1.0, sampleRate * 0.005)
            val attack = if (noteIndex < attackSamples) noteIndex / attackSamples else 1.0
            val decayRate = if (isFirst) 18.0 else 12.0
            val decay = exp(-decayRate * t)
            val tailSamples = (sampleRate * 0.010).toInt()
            val tail = if (noteLen - noteIndex < tailSamples) {
                max(0, noteLen - noteIndex).toDouble() / tailSamples
            } else {
                1.0
            }

            val wave = sin(2.0 * Math.PI * freq * t) + 0.2 * sin(2.0 * Math.PI * (freq * 2.0) * t)
            val sampleVal = (wave * 0.35 * attack * decay * tail * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = sampleVal.toShort()
        }

        Thread {
            var track: AudioTrack? = null
            try {
                val bufferBytes = pcm.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(durationMs.toLong() + 40L)
                track.stop()
            } catch (_: Exception) {
            } finally {
                try {
                    track?.release()
                } catch (_: Exception) {}
                if (onComplete != null) {
                    mainHandler.post { onComplete() }
                }
            }
        }.start()
    }

    fun hasVoiceActivity(file: File): Boolean {
        val headerSize = 44L
        if (!file.exists() || file.length() <= headerSize + 3200L) return false

        return try {
            val bytes = file.readBytes()
            val totalSamples = (bytes.size - 44) / 2
            if (totalSamples < 1600) return false

            val skipSamples = if (totalSamples > 3200) 1280 else 320 // 초반 마이크 온 틱 잡음 스킵
            val usableSamples = totalSamples - skipSamples
            val frameSize = 320 // 20ms @ 16kHz
            val frameCount = usableSamples / frameSize
            if (frameCount <= 0) return false

            val frameRmsList = ArrayList<Double>(frameCount)
            val framePeakList = ArrayList<Int>(frameCount)
            var overallPeak = 0

            var offset = 44 + skipSamples * 2
            for (f in 0 until frameCount) {
                var sumSq = 0.0
                var framePeak = 0
                for (s in 0 until frameSize) {
                    val low = bytes[offset].toInt() and 0xFF
                    val high = bytes[offset + 1].toInt()
                    val sample = ((high shl 8) or low).toShort().toInt()
                    offset += 2

                    val absSample = abs(sample)
                    if (absSample > framePeak) framePeak = absSample
                    sumSq += sample.toDouble() * sample.toDouble()
                }
                if (framePeak > overallPeak) overallPeak = framePeak
                frameRmsList.add(sqrt(sumSq / frameSize))
                framePeakList.add(framePeak)
            }

            if (overallPeak < 200) return false

            val sortedRms = frameRmsList.sorted()
            val p20 = sortedRms[(sortedRms.size * 0.2).toInt().coerceIn(0, sortedRms.lastIndex)]
            val noiseFloor = min(p20, 300.0)
            val rmsThreshold = max(80.0, noiseFloor * 2.0)

            var activeFrames = 0
            for (i in frameRmsList.indices) {
                if (frameRmsList[i] >= rmsThreshold && framePeakList[i] >= 200) {
                    activeFrames++
                }
            }
            activeFrames >= 3
        } catch (_: Exception) {
            true
        }
    }
}

// ============================================================================
// 5. STT API 통신 및 무음 환각 필터링
// ============================================================================
object VNoteApi {
    data class ModelFetchResult(
        val models: List<String>,
        val message: String
    )

    private class HttpStatusException(val code: Int) : RuntimeException("HTTP $code")

    fun isNetworkConnected(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun isAudioModelId(id: String): Boolean {
        val lower = id.lowercase(Locale.ROOT)
        return lower.contains("whisper") ||
            lower.contains("transcribe") ||
            lower.contains("stt") ||
            lower.contains("asr") ||
            lower.contains("audio")
    }

    fun fetchAvailableModels(baseUrl: String, apiKey: String): ModelFetchResult {
        return try {
            val url = URL(baseUrl + "models")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, "UTF-8")).use { r -> r.readText() } } ?: ""

            when (code) {
                200 -> {
                    val dataArray = JSONObject(body).optJSONArray("data")
                    val rawIds = mutableListOf<String>()
                    if (dataArray != null) {
                        for (i in 0 until dataArray.length()) {
                            val id = dataArray.optJSONObject(i)?.optString("id", "")?.trim() ?: ""
                            if (id.isNotEmpty()) rawIds.add(id)
                        }
                    }
                    val distinctIds = rawIds.distinct()
                    val audioModels = distinctIds.filter { isAudioModelId(it) }.sorted()
                    val otherModels = distinctIds.filterNot { isAudioModelId(it) }.sorted()
                    val sorted = audioModels + otherModels

                    if (sorted.isEmpty()) {
                        ModelFetchResult(emptyList(), "▶ 실패: 사용 가능한 모델 목록이 비어 있습니다.")
                    } else {
                        ModelFetchResult(sorted, "▶ 연결 성공! 사용 가능한 모델 ${sorted.size}개를 불러왔습니다.")
                    }
                }
                401 -> ModelFetchResult(emptyList(), "▶ 실패: API 키가 유효하지 않음 (401)")
                404 -> ModelFetchResult(emptyList(), "▶ 실패: 서버 주소(URL)를 찾을 수 없음 (404)")
                else -> ModelFetchResult(emptyList(), "▶ 실패: 서버 응답 오류 (HTTP $code)")
            }
        } catch (e: Exception) {
            ModelFetchResult(emptyList(), "▶ 실패: 네트워크/서버 오류 (${e.message})")
        }
    }

    fun verifyApiKeyAndModel(baseUrl: String, apiKey: String, modelName: String): Boolean {
        return try {
            val url = URL(baseUrl + "models/" + modelName)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            val code = conn.responseCode
            if (code == 200) {
                true
            } else if (code == 404) {
                val listResult = fetchAvailableModels(baseUrl, apiKey)
                listResult.models.contains(modelName)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun transcribeAudio(
        baseUrl: String,
        file: File,
        apiKey: String,
        modelName: String,
        language: String
    ): String {
        val useVerboseJson = modelName.contains("whisper", ignoreCase = true)
        val rawText = try {
            executeTranscriptionRequest(
                baseUrl = baseUrl,
                file = file,
                apiKey = apiKey,
                modelName = modelName,
                language = language,
                responseFormat = if (useVerboseJson) "verbose_json" else "json"
            )
        } catch (e: HttpStatusException) {
            if (useVerboseJson && e.code == 400) {
                executeTranscriptionRequest(
                    baseUrl = baseUrl,
                    file = file,
                    apiKey = apiKey,
                    modelName = modelName,
                    language = language,
                    responseFormat = "json"
                )
            } else {
                throw RuntimeException("HTTP ${e.code}")
            }
        }
        return formatSentencesWithDoubleSpace(rawText)
    }

    private fun executeTranscriptionRequest(
        baseUrl: String,
        file: File,
        apiKey: String,
        modelName: String,
        language: String,
        responseFormat: String
    ): String {
        val boundary = "----VNoteBoundary" + System.currentTimeMillis()
        val url = URL(baseUrl + "audio/transcriptions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            useCaches = false
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        DataOutputStream(conn.outputStream).use { out ->
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
            out.writeBytes("$modelName\r\n")

            if (language.isNotEmpty()) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"language\"\r\n\r\n")
                out.writeBytes("$language\r\n")
            }

            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"temperature\"\r\n\r\n")
            out.writeBytes("0\r\n")

            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"response_format\"\r\n\r\n")
            out.writeBytes("$responseFormat\r\n")

            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")

            FileInputStream(file).use { fis ->
                val buf = ByteArray(4096)
                var len: Int
                while (fis.read(buf).also { len = it } != -1) {
                    out.write(buf, 0, len)
                }
            }
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.let {
            BufferedReader(InputStreamReader(it, "UTF-8")).use { r -> r.readText() }
        } ?: ""
        if (code !in 200..299) {
            throw HttpStatusException(code)
        }

        val json = JSONObject(response)
        val segments = json.optJSONArray("segments")
        if (segments != null) {
            if (segments.length() == 0) return ""
            val validParts = mutableListOf<String>()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONObject(i) ?: continue
                val segText = seg.optString("text", "").trim()
                if (!containsLetterOrDigit(segText)) continue

                val noSpeechProb = seg.optDouble("no_speech_prob", 0.0)
                val avgLogprob = seg.optDouble("avg_logprob", 0.0)
                val compressionRatio = seg.optDouble("compression_ratio", 1.0)

                val isLikelyNoSpeech =
                    noSpeechProb >= 0.72 ||
                    (noSpeechProb >= 0.50 && avgLogprob <= -0.85) ||
                    avgLogprob <= -1.35 ||
                    (compressionRatio >= 2.4 && noSpeechProb >= 0.35) ||
                    isStrongHallucinationPhrase(segText) ||
                    (isAmbiguousHallucinationPhrase(segText) && (noSpeechProb >= 0.25 || avgLogprob <= -0.65))

                if (!isLikelyNoSpeech) {
                    validParts.add(segText)
                }
            }
            return validParts.joinToString(" ").trim()
        }

        val resultText = json.optString("text", "").trim()
        if (!containsLetterOrDigit(resultText)) return ""
        if (isStrongHallucinationPhrase(resultText)) return ""
        return resultText
    }

    private fun containsLetterOrDigit(text: String): Boolean {
        return text.any { it.isLetterOrDigit() }
    }

    private fun normalizeForHallucinationCheck(text: String): String {
        return text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    }

    private fun isStrongHallucinationPhrase(text: String): Boolean {
        val norm = normalizeForHallucinationCheck(text)
        if (norm.isEmpty()) return true
        val strongSet = setOf(
            "시청해주셔서감사합니다",
            "시청해줘서감사합니다",
            "영상시청해주셔서감사합니다",
            "구독과좋아요",
            "좋아요와구독",
            "구독좋아요",
            "구독과좋아요부탁드립니다",
            "구독과좋아요알림설정",
            "다음영상에서만나요",
            "자막제공",
            "자막제작",
            "한글자막",
            "mbc뉴스",
            "kbs뉴스",
            "sbs뉴스",
            "ytn뉴스",
            "jtbc뉴스",
            "연합뉴스",
            "이덕영입니다",
            "thanksforwatching",
            "thankyouforwatching",
            "pleasesubscribe",
            "subtitlesby",
            "amaraorg",
            "ご視聴ありがとうございました",
            "チャンネル登録お願いします",
            "谢谢观看",
            "请订阅"
        )
        return norm in strongSet ||
            norm.contains("시청해주셔서감사") ||
            norm.contains("구독과좋아요") ||
            norm.contains("이덕영입니다") ||
            norm.contains("thanksforwatching") ||
            norm.contains("thankyouforwatching")
    }

    private fun isAmbiguousHallucinationPhrase(text: String): Boolean {
        val norm = normalizeForHallucinationCheck(text)
        val set = setOf(
            "안녕하세요",
            "안녕하세요반갑습니다",
            "감사합니다",
            "고맙습니다",
            "수고하셨습니다",
            "죄송합니다",
            "안녕히계세요",
            "안녕히가세요",
            "네",
            "아니요",
            "응",
            "아",
            "음",
            "어",
            "어어",
            "음음",
            "hello",
            "hi",
            "thankyou",
            "thanks",
            "bye",
            "goodbye",
            "you",
            "yes",
            "no",
            "okay",
            "ok",
            "こんにちは",
            "ありがとうございます",
            "ありがとうございました",
            "你好",
            "谢谢"
        )
        return norm in set
    }

    private fun formatSentencesWithDoubleSpace(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.replace(Regex("([.!?])\\s+"), "$1  ").trim()
    }
}

// ============================================================================
// 6. 파일 저장소 (V-Note/vnoteYY/vnoteYYMMDD_키워드.txt)
// ============================================================================
object VNoteStorage {
    const val NO_SPEECH_TEXT = "음성 없음"

    data class SaveResult(
        val folderName: String,
        val fileName: String
    )

    fun saveNote(text: String): SaveResult {
        val firstTwoWords = text.trim()
            .split(Regex("\\s+"))
            .take(2)
            .joinToString("")
        val cleanChars = firstTwoWords.filter { it.isLetterOrDigit() }
        val keyword = cleanChars.take(10).ifEmpty { "메모" }

        val now = Date()
        val yearStr = SimpleDateFormat("yy", Locale.US).format(now)
        val dateStr = SimpleDateFormat("yyMMdd", Locale.US).format(now)
        val folderName = "vnote$yearStr"

        val rootDir = File(Environment.getExternalStorageDirectory(), "V-Note")
        val dir = File(rootDir, folderName)
        if (!dir.exists()) dir.mkdirs()

        val baseName = "vnote" + dateStr + "_" + keyword
        var targetFile = File(dir, "$baseName.txt")
        var index = 1
        while (targetFile.exists()) {
            targetFile = File(dir, "${baseName}_$index.txt")
            index++
        }

        targetFile.writeText(text + "\n")
        return SaveResult(folderName, targetFile.name)
    }
}
