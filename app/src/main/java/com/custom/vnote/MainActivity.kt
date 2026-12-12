package com.custom.vnote

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private var wavRecorder: WavRecorder? = null
    private var audioFile: File? = null
    private var hasPendingAudio = false
    private var isProcessing = false
    private var isStartupCheckInProgress = false
    private var receivedText = ""

    private var lastStatusMessage = "연결확인"
    private var lastStatusIsError = true

    private lateinit var rootContainer: FrameLayout
    private lateinit var mainPageLayout: LinearLayout
    private lateinit var settingsPageLayout: LinearLayout

    private lateinit var statusView: TextView
    private lateinit var modelView: TextView
    private lateinit var resultEdit: EditText

    private var isCapturingKey = false
    private var onKeyCaptured: ((Int) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val maxRecordMs = 10 * 60 * 1000L
    private val autoTimeoutRunnable = Runnable { processAudio(autoClose = true) }

    private val netWatchRunnable = object : Runnable {
        override fun run() {
            if (wavRecorder?.isRecording != true && !isProcessing) {
                attemptStartWhenReady()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = Color.WHITE
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            setBackgroundDrawableResource(android.R.color.white)
        }

        rootContainer = FrameLayout(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setBackgroundColor(Color.WHITE)
        }

        mainPageLayout = buildMainPageLayout()
        settingsPageLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(32, 28, 32, 28)
            visibility = View.GONE
        }

        rootContainer.addView(mainPageLayout)
        rootContainer.addView(settingsPageLayout)
        setContentView(rootContainer)

        val perms = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (perms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(perms, 100)
        } else {
            prepareInitialState()
        }
    }

    private fun refreshMainPageUI() {
        val currentText = if (::resultEdit.isInitialized) resultEdit.text.toString() else receivedText
        val isResultVisible = if (::resultEdit.isInitialized) resultEdit.visibility == View.VISIBLE else false

        rootContainer.removeView(mainPageLayout)
        mainPageLayout = buildMainPageLayout()
        rootContainer.addView(mainPageLayout, 0)

        if (isResultVisible || receivedText.isNotEmpty()) {
            resultEdit.setText(currentText.ifEmpty { receivedText })
            resultEdit.visibility = View.VISIBLE
        }
    }

    private fun formatMainModelLabel(): String {
        val lang = getSavedLanguage()
        val langDisplay = if (lang.isEmpty()) "auto" else lang
        return "Model: ${getSavedModel()} ($langDisplay)"
    }

    private fun buildMainPageLayout(): LinearLayout {
        val btnSize = getSavedButtonFontSize()
        val scale = btnSize / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())
        val outerMarginPx = 10

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setBackgroundColor(Color.WHITE)
            setPadding(outerMarginPx, 28, outerMarginPx, outerMarginPx)
        }

        val topBar = FrameLayout(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setPadding(22, 0, 22, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 6, 0, 8) }
        }

        statusView = TextView(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setOnClickListener {
                if (wavRecorder?.isRecording != true && !isProcessing) checkReadyState()
            }
        }
        updateStatus(lastStatusMessage, isError = lastStatusIsError)

        val settingBtn = createEinkButton("☰", btnSize * 0.96f, 18, 9).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            setOnClickListener { openSettingsPage() }
        }

        topBar.addView(statusView)
        topBar.addView(settingBtn)

        modelView = TextView(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabled = false
            text = formatMainModelLabel()
            textSize = 13f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(22, 0, 22, 18)
        }

        val topDivider = View(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                strokeWidthPx
            )
        }

        val bottomDivider = View(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                strokeWidthPx
            ).apply { setMargins(0, 0, 0, outerMarginPx) }
        }

        val scrollView = ScrollView(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setBackgroundColor(Color.WHITE)
            setPadding(24, 24, 24, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        resultEdit = EditText(this).apply {
            setText("")
            textSize = getSavedFontSize()
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
            gravity = Gravity.START or Gravity.TOP
            visibility = View.GONE
        }

        scrollView.addView(resultEdit)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(outerMarginPx, 0, outerMarginPx, outerMarginPx)
            }
        }

        val gapPx = max(4, (6f * scale).roundToInt())

        fun equalBtnParams(): LinearLayout.LayoutParams {
            return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val autoBtn = createEinkButton("Auto", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { handleAutoButton() }
        }
        val recordBtn = createEinkButton("◉", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { handleRecordOnlyButton() }
        }
        val sendCheckBtn = createEinkButton("➤ | ✓", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { processAudio(autoClose = false) }
        }
        val saveCloseBtn = createEinkButton("↓| X", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { handleSaveAndClose() }
        }
        val resetBtn = createEinkButton("⌫", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { resetAppToInitial() }
        }

        btnRow.addView(autoBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(gapPx, 1) })
        btnRow.addView(recordBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(gapPx, 1) })
        btnRow.addView(sendCheckBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(gapPx, 1) })
        btnRow.addView(saveCloseBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(gapPx, 1) })
        btnRow.addView(resetBtn)

        layout.addView(topBar)
        layout.addView(modelView)
        layout.addView(topDivider)
        layout.addView(scrollView)
        layout.addView(bottomDivider)
        layout.addView(btnRow)
        return layout
    }

    override fun onResume() {
        super.onResume()
        modelView.text = formatMainModelLabel()
        resultEdit.textSize = getSavedFontSize()
    }

    private fun updateStatus(message: String, isError: Boolean = false) {
        lastStatusMessage = message
        lastStatusIsError = isError
        val baseStatusSize = getSavedStatusFontSize()
        if (isError) {
            statusView.text = "⚠\uFE0E ${message}!! ⚠\uFE0E"
            statusView.setTypeface(Typeface.create("sans-serif-black", Typeface.BOLD))
            statusView.textSize = baseStatusSize + 2f
        } else {
            statusView.text = "[ $message ]"
            statusView.setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
            statusView.textSize = baseStatusSize
        }
    }

    private fun createEinkButton(label: String, size: Float, padH: Int, padV: Int): Button {
        val scale = getSavedButtonFontSize() / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())
        val scaledPadH = max(2, (padH * scale).roundToInt())
        val scaledPadV = max(4, (padV * scale).roundToInt())

        val border = GradientDrawable().apply {
            setColor(Color.WHITE)
            setStroke(strokeWidthPx, Color.BLACK)
            cornerRadius = 10f * scale
        }
        return Button(this).apply {
            text = label
            textSize = size
            setTextColor(Color.BLACK)
            background = border
            stateListAnimator = null
            isFocusable = false
            defaultFocusHighlightEnabled = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(scaledPadH, scaledPadV, scaledPadH, scaledPadV)
        }
    }

    private fun createEinkBoxDrawable(cornerDp: Float = 8f): GradientDrawable {
        val scale = getSavedButtonFontSize() / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())
        return GradientDrawable().apply {
            setColor(Color.WHITE)
            setStroke(strokeWidthPx, Color.BLACK)
            cornerRadius = cornerDp * scale
        }
    }

    private fun getDefaultBaseUrl(): String {
        return StringBuilder()
            .append("https://")
            .append("api.")
            .append("groq.")
            .append("com/")
            .append("openai/")
            .append("v1/")
            .toString()
    }

    private fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.replace(Regex("\\s+"), "").ifEmpty { getDefaultBaseUrl() }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    private fun getSavedBaseUrl(): String {
        val saved = getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getString("api_base_url", getDefaultBaseUrl()) ?: getDefaultBaseUrl()
        return normalizeBaseUrl(saved)
    }

    private fun getSavedApiKey(): String {
        return (getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getString("groq_api_key", "") ?: "").replace(Regex("\\s+"), "")
    }

    private fun getSavedModel(): String {
        return (getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getString("groq_model", "whisper-large-v3-turbo") ?: "whisper-large-v3-turbo").trim()
    }

    private fun getSavedModelList(): List<String> {
        val raw = getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getString("cached_models_list", "") ?: ""
        val parsed = raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val current = getSavedModel()
        if (current.isNotEmpty() && !parsed.contains(current)) {
            parsed.add(0, current)
        }
        return parsed.distinct()
    }

    private fun getSavedLanguage(): String {
        return (getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getString("stt_language", "ko") ?: "ko").trim()
    }

    private fun getSavedStatusFontSize(): Float {
        return getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getFloat("status_font_size", 23f)
    }

    private fun getSavedFontSize(): Float {
        return getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getFloat("body_font_size", 18f)
    }

    private fun getSavedButtonFontSize(): Float {
        return getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getFloat("button_font_size", 13.5f)
    }

    private fun getSavedAutoSaveKey(): Int {
        return getSharedPreferences("stt_prefs", Context.MODE_PRIVATE)
            .getInt("auto_save_key_code", KeyEvent.KEYCODE_NUMPAD_1)
    }

    private fun formatKeyName(keyCode: Int): String {
        return KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
    }

    private fun formatSizeNumber(value: Float): String {
        return if (value % 1f == 0f) value.toInt().toString() else value.toString()
    }

    private fun isNetworkConnected(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun checkReadyState(): Boolean {
        if (wavRecorder?.isRecording == true || isProcessing) return true
        val hasPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm || !isNetworkConnected() || getSavedApiKey().isEmpty()) {
            updateStatus("연결상태확인", isError = true)
            return false
        }
        updateStatus("준비완료", isError = false)
        return true
    }

    // 대기 상태에서 누르면 녹음 시작, 녹음 중(또는 전송 실패 대기 중)에 누르면
    // 녹음 완료 -> 전송 -> 수신(화면 미표시) -> 저장 -> 앱 종료
    private fun handleAutoButton() {
        if (isProcessing) return

        if (wavRecorder?.isRecording == true || (hasPendingAudio && audioFile?.exists() == true)) {
            processAudio(autoClose = true)
        } else {
            if (!checkReadyState()) return
            receivedText = ""
            resultEdit.setText("")
            resultEdit.visibility = View.GONE
            hasPendingAudio = false
            startRecording()
        }
    }

    private fun handleRecordOnlyButton() {
        if (isProcessing) return
        if (wavRecorder?.isRecording == true) {
            Toast.makeText(this, "이미 녹음 중입니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!checkReadyState()) return
        receivedText = ""
        resultEdit.setText("")
        resultEdit.visibility = View.GONE
        hasPendingAudio = false
        startRecording()
    }

    private fun handleSaveAndClose() {
        if (isProcessing) return
        val currentBoxText = if (resultEdit.visibility == View.VISIBLE) {
            resultEdit.text.toString().trim()
        } else {
            ""
        }

        if (wavRecorder?.isRecording == true) {
            handler.removeCallbacks(autoTimeoutRunnable)
            wavRecorder?.stop()
            wavRecorder = null
        }

        if (currentBoxText.isNotEmpty()) {
            hasPendingAudio = false
            saveTextAndExit(currentBoxText)
        } else {
            handler.removeCallbacksAndMessages(null)
            hasPendingAudio = false
            audioFile?.delete()
            audioFile = null
            finishAndRemoveTask()
        }
    }

    private fun closeSettingsPage() {
        isCapturingKey = false
        onKeyCaptured = null
        settingsPageLayout.visibility = View.GONE
        mainPageLayout.visibility = View.VISIBLE
    }

    private fun createEinkSpinnerAdapter(items: List<String>, uiSize: Float): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.BLACK)
                    setBackgroundColor(Color.TRANSPARENT)
                    textSize = uiSize
                    setPadding(16, 14, 16, 14)
                }
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.BLACK)
                    setBackgroundColor(Color.WHITE)
                    textSize = uiSize
                    setPadding(24, 20, 24, 20)
                }
            }
        }
    }

    private fun openSettingsPage() {
        settingsPageLayout.removeAllViews()
        isCapturingKey = false
        onKeyCaptured = null

        val uiSize = getSavedButtonFontSize()
        val scale = uiSize / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val backArrowView = TextView(this).apply {
            text = "←"
            textSize = uiSize * 1.75f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(6, 4, 18, 4)
            setOnClickListener { closeSettingsPage() }
        }

        val titleView = TextView(this).apply {
            text = "API 및 모델 설정"
            textSize = uiSize * 1.3f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val cancelPageBtn = createEinkButton("취소", uiSize, 18, 8).apply {
            setOnClickListener { closeSettingsPage() }
        }

        val savePageBtn = createEinkButton("저장", uiSize, 18, 8)

        headerRow.addView(backArrowView)
        headerRow.addView(titleView)
        headerRow.addView(cancelPageBtn)
        headerRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(10, 1) })
        headerRow.addView(savePageBtn)

        val divider = View(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                strokeWidthPx
            ).apply { setMargins(0, 0, 0, 18) }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 4, 8, 24)
        }

        val urlLabel = TextView(this).apply {
            text = "API 서버 주소 (Base URL)"
            setTextColor(Color.BLACK)
            textSize = uiSize
        }

        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val urlInput = EditText(this).apply {
            hint = getDefaultBaseUrl()
            setText(getSavedBaseUrl())
            setTextColor(Color.BLACK)
            textSize = uiSize
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val resetUrlBtn = createEinkButton("기본값", uiSize * 0.9f, 16, 10).apply {
            setOnClickListener {
                urlInput.setText(getDefaultBaseUrl())
                urlInput.setSelection(urlInput.text.length)
            }
        }

        urlRow.addView(urlInput)
        urlRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(10, 1) })
        urlRow.addView(resetUrlBtn)

        val keyLabel = TextView(this).apply {
            text = "\nAPI Key (1회 저장 시 영구 유지)"
            setTextColor(Color.BLACK)
            textSize = uiSize
        }

        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        var isKeyVisible = false
        val keyInput = EditText(this).apply {
            hint = "gsk_... 또는 sk-..."
            setText(getSavedApiKey())
            setTextColor(Color.BLACK)
            textSize = uiSize
            transformationMethod = PasswordTransformationMethod.getInstance()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val toggleKeyBtn = createEinkButton("보기", uiSize * 0.95f, 18, 10).apply {
            setOnClickListener {
                isKeyVisible = !isKeyVisible
                keyInput.transformationMethod = if (isKeyVisible) null else PasswordTransformationMethod.getInstance()
                text = if (isKeyVisible) "숨기기" else "보기"
                keyInput.setSelection(keyInput.text.length)
            }
        }

        keyRow.addView(keyInput)
        keyRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(10, 1) })
        keyRow.addView(toggleKeyBtn)

        // [모델 불러오기&연결테스트] 버튼 및 하단 상태/에러 메시지
        val testResultView = TextView(this).apply {
            text = "▶ URL과 API Key 입력 후 [모델 불러오기 & 연결테스트]를 누르세요."
            setTextColor(Color.BLACK)
            textSize = uiSize
            setPadding(0, 10, 0, 14)
        }

        val availableModels = getSavedModelList().toMutableList()
        val modelAdapter = createEinkSpinnerAdapter(availableModels, uiSize)

        val modelLabel = TextView(this).apply {
            text = "음성인식 모델 선택"
            setTextColor(Color.BLACK)
            textSize = uiSize
            setPadding(0, 6, 0, 6)
        }

        val modelSpinner = Spinner(this).apply {
            adapter = modelAdapter
            background = createEinkBoxDrawable()
            setPopupBackgroundDrawable(createEinkBoxDrawable(4f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            val savedIndex = availableModels.indexOf(getSavedModel())
            if (savedIndex >= 0) setSelection(savedIndex)
        }

        val loadAndTestBtn = createEinkButton("모델 불러오기 & 연결테스트", uiSize, 20, 12).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 18, 0, 0) }
            setOnClickListener {
                val testUrl = normalizeBaseUrl(urlInput.text.toString())
                val testKey = keyInput.text.toString().replace(Regex("\\s+"), "")
                if (!isNetworkConnected()) {
                    testResultView.text = "▶ 실패: 인터넷 연결이 끊겨 있습니다."
                    return@setOnClickListener
                }
                if (testKey.isEmpty()) {
                    testResultView.text = "▶ 실패: API Key를 먼저 입력하세요."
                    return@setOnClickListener
                }

                isEnabled = false
                testResultView.text = "▶ 연결 확인 및 모델 목록 불러오는 중..."
                val previouslySelected = modelSpinner.selectedItem?.toString() ?: getSavedModel()

                Thread {
                    val fetchResult = fetchAvailableModels(testUrl, testKey)
                    runOnUiThread {
                        isEnabled = true
                        testResultView.text = fetchResult.message
                        if (fetchResult.models.isNotEmpty()) {
                            availableModels.clear()
                            availableModels.addAll(fetchResult.models)
                            modelAdapter.notifyDataSetChanged()

                            val preferredIndex = when {
                                availableModels.contains(previouslySelected) -> availableModels.indexOf(previouslySelected)
                                availableModels.contains("whisper-large-v3-turbo") -> availableModels.indexOf("whisper-large-v3-turbo")
                                availableModels.contains("whisper-1") -> availableModels.indexOf("whisper-1")
                                else -> 0
                            }
                            modelSpinner.setSelection(preferredIndex)
                        }
                    }
                }.start()
            }
        }

        // 언어 선택 드롭박스 (기본값: 한국어)
        val langLabel = TextView(this).apply {
            text = "\n음성인식 언어 선택 (기본값: 한국어)"
            setTextColor(Color.BLACK)
            textSize = uiSize
            setPadding(0, 4, 0, 6)
        }

        val langPresets = listOf(
            "한국어 (ko)" to "ko",
            "영어 (en)" to "en",
            "일본어 (ja)" to "ja",
            "중국어 (zh)" to "zh",
            "스페인어 (es)" to "es",
            "프랑스어 (fr)" to "fr",
            "독일어 (de)" to "de",
            "자동 감지 (언어 미지정)" to "",
            "직접 입력 (ISO 코드)" to "__custom__"
        )
        val langLabels = langPresets.map { it.first }
        val langAdapter = createEinkSpinnerAdapter(langLabels, uiSize)

        val customLangInput = EditText(this).apply {
            hint = "언어 코드 직접 입력 (예: ko, en, vi, th)"
            setTextColor(Color.BLACK)
            textSize = uiSize
            isSingleLine = true
            visibility = View.GONE
        }

        val langSpinner = Spinner(this).apply {
            adapter = langAdapter
            background = createEinkBoxDrawable()
            setPopupBackgroundDrawable(createEinkBoxDrawable(4f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val savedLang = getSavedLanguage()
        val matchedLangIdx = langPresets.indexOfFirst { it.second == savedLang }
        if (matchedLangIdx >= 0) {
            langSpinner.setSelection(matchedLangIdx)
            customLangInput.visibility = View.GONE
        } else {
            langSpinner.setSelection(langPresets.lastIndex)
            customLangInput.setText(savedLang)
            customLangInput.visibility = View.VISIBLE
        }

        langSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val code = langPresets[position].second
                customLangInput.visibility = if (code == "__custom__") View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val sizeHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 22, 0, 6)
        }

        val sizeSectionLabel = TextView(this).apply {
            text = "글씨 크기 설정 (에러는 상태창 +2)"
            setTextColor(Color.BLACK)
            textSize = uiSize
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val inputBoxWidth = max(120, (140f * scale).roundToInt())

        val statusSizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(getSavedStatusFontSize()))
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val bodySizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(getSavedFontSize()))
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val buttonSizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(getSavedButtonFontSize()))
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val resetSizeBtn = createEinkButton("기본값", uiSize * 0.9f, 16, 8).apply {
            setOnClickListener {
                statusSizeInput.setText("23")
                bodySizeInput.setText("18")
                buttonSizeInput.setText("13.5")
            }
        }

        sizeHeaderRow.addView(sizeSectionLabel)
        sizeHeaderRow.addView(resetSizeBtn)

        fun createSizeInputRow(labelText: String, edit: EditText): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 2, 0, 2)
                addView(TextView(this@MainActivity).apply {
                    text = labelText
                    setTextColor(Color.BLACK)
                    textSize = uiSize
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(edit)
            }
        }

        val statusSizeRow = createSizeInputRow("1. 상태창 글씨 크기", statusSizeInput)
        val bodySizeRow = createSizeInputRow("2. 본문 글씨 크기", bodySizeInput)
        val buttonSizeRow = createSizeInputRow("3. 버튼/설정 글씨 크기", buttonSizeInput)

        var pendingKeyCode = getSavedAutoSaveKey()

        val keyMapRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 6)
        }

        val keyMapLabel = TextView(this).apply {
            text = "Auto 버튼 매핑 : "
            setTextColor(Color.BLACK)
            textSize = uiSize
        }

        val keyDisplayBox = TextView(this).apply {
            text = formatKeyName(pendingKeyCode)
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            background = createEinkBoxDrawable()
            setPadding(12, 8, 12, 8)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val captureKeyBtn = createEinkButton("키값받기", uiSize * 0.9f, 16, 8).apply {
            setOnClickListener {
                urlInput.clearFocus()
                keyInput.clearFocus()
                customLangInput.clearFocus()
                statusSizeInput.clearFocus()
                bodySizeInput.clearFocus()
                buttonSizeInput.clearFocus()

                isCapturingKey = true
                keyDisplayBox.text = "키를 누르세요..."
                onKeyCaptured = { code ->
                    pendingKeyCode = code
                    keyDisplayBox.text = formatKeyName(code)
                    isCapturingKey = false
                    onKeyCaptured = null
                }
            }
        }

        keyMapRow.addView(keyMapLabel)
        keyMapRow.addView(keyDisplayBox)
        keyMapRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(10, 1) })
        keyMapRow.addView(captureKeyBtn)

        savePageBtn.setOnClickListener {
            val newUrl = normalizeBaseUrl(urlInput.text.toString())
            val newKey = keyInput.text.toString().replace(Regex("\\s+"), "")
            val newModel = (modelSpinner.selectedItem?.toString() ?: getSavedModel())
                .trim()
                .ifEmpty { "whisper-large-v3-turbo" }

            val selectedLangCode = langPresets[langSpinner.selectedItemPosition].second
            val newLanguage = if (selectedLangCode == "__custom__") {
                customLangInput.text.toString().trim().lowercase(Locale.ROOT).ifEmpty { "ko" }
            } else {
                selectedLangCode
            }

            val newStatusSize = (statusSizeInput.text.toString().trim().toFloatOrNull() ?: 23f).coerceIn(10f, 50f)
            val newBodySize = (bodySizeInput.text.toString().trim().toFloatOrNull() ?: 18f).coerceIn(10f, 50f)
            val newButtonSize = (buttonSizeInput.text.toString().trim().toFloatOrNull() ?: 13.5f).coerceIn(8f, 36f)

            getSharedPreferences("stt_prefs", Context.MODE_PRIVATE).edit()
                .putString("api_base_url", newUrl)
                .putString("groq_api_key", newKey)
                .putString("groq_model", newModel)
                .putString("cached_models_list", availableModels.joinToString("\n"))
                .putString("stt_language", newLanguage)
                .putFloat("status_font_size", newStatusSize)
                .putFloat("body_font_size", newBodySize)
                .putFloat("button_font_size", newButtonSize)
                .putInt("auto_save_key_code", pendingKeyCode)
                .apply()

            refreshMainPageUI()
            closeSettingsPage()
            if (wavRecorder?.isRecording != true && !isProcessing) {
                prepareInitialState()
            }
        }

        container.addView(urlLabel)
        container.addView(urlRow)
        container.addView(keyLabel)
        container.addView(keyRow)
        container.addView(loadAndTestBtn)
        container.addView(testResultView)
        container.addView(modelLabel)
        container.addView(modelSpinner)
        container.addView(langLabel)
        container.addView(langSpinner)
        container.addView(customLangInput)
        container.addView(sizeHeaderRow)
        container.addView(statusSizeRow)
        container.addView(bodySizeRow)
        container.addView(buttonSizeRow)
        container.addView(keyMapRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(container)
        }

        settingsPageLayout.addView(headerRow)
        settingsPageLayout.addView(divider)
        settingsPageLayout.addView(scroll)

        mainPageLayout.visibility = View.GONE
        settingsPageLayout.visibility = View.VISIBLE
    }

    private data class ModelFetchResult(
        val models: List<String>,
        val message: String
    )

    private fun isAudioModelId(id: String): Boolean {
        val lower = id.lowercase(Locale.ROOT)
        return lower.contains("whisper") ||
            lower.contains("transcribe") ||
            lower.contains("stt") ||
            lower.contains("asr") ||
            lower.contains("audio")
    }

    private fun fetchAvailableModels(baseUrl: String, apiKey: String): ModelFetchResult {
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

    private fun verifyApiKeyAndModel(baseUrl: String, apiKey: String, modelName: String): Boolean {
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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            prepareInitialState()
        } else {
            updateStatus("연결상태확인", isError = true)
            handler.removeCallbacks(netWatchRunnable)
            handler.postDelayed(netWatchRunnable, 3000)
        }
    }

    private fun prepareInitialState() {
        if (wavRecorder?.isRecording == true || isProcessing) return
        handler.removeCallbacks(netWatchRunnable)
        attemptStartWhenReady()
    }

    // 앱 시작 시 연결/권한/모델을 확인하고 정상일 때만 '준비완료(대기)' 상태로 전환한다.
    private fun attemptStartWhenReady() {
        if (wavRecorder?.isRecording == true || isProcessing || isStartupCheckInProgress) return

        val hasRecordPermission = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val apiKey = getSavedApiKey()
        if (!hasRecordPermission || !isNetworkConnected() || apiKey.isEmpty()) {
            updateStatus("연결상태확인", isError = true)
            handler.removeCallbacks(netWatchRunnable)
            handler.postDelayed(netWatchRunnable, 3000)
            return
        }

        isStartupCheckInProgress = true
        updateStatus("연결상태확인", isError = true)
        val baseUrl = getSavedBaseUrl()
        val modelName = getSavedModel()

        Thread {
            val isReady = verifyApiKeyAndModel(baseUrl, apiKey, modelName)
            runOnUiThread {
                isStartupCheckInProgress = false
                if (wavRecorder?.isRecording == true || isProcessing || isFinishing) return@runOnUiThread

                if (isReady) {
                    handler.removeCallbacks(netWatchRunnable)
                    updateStatus("준비완료", isError = false)
                } else {
                    updateStatus("연결상태확인", isError = true)
                    handler.removeCallbacks(netWatchRunnable)
                    handler.postDelayed(netWatchRunnable, 5000)
                }
            }
        }.start()
    }

    private fun startRecording() {
        if (wavRecorder?.isRecording == true) return
        val file = File(cacheDir, "voice_record.wav")
        audioFile = file
        hasPendingAudio = false
        val rec = WavRecorder(file)
        if (rec.start()) {
            wavRecorder = rec
            updateStatus("녹음중..")
            handler.removeCallbacks(autoTimeoutRunnable)
            handler.postDelayed(autoTimeoutRunnable, maxRecordMs)
        } else {
            updateStatus("연결상태확인", isError = true)
            handler.removeCallbacks(netWatchRunnable)
            handler.postDelayed(netWatchRunnable, 3000)
        }
    }

    private fun resetAppToInitial() {
        if (isProcessing) {
            Toast.makeText(this, "전송 중에는 지울 수 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        receivedText = ""
        resultEdit.setText("")
        resultEdit.visibility = View.GONE

        if (wavRecorder?.isRecording == true) {
            updateStatus("녹음중..")
        } else {
            // 녹음 중이 아닐 때는 미전송 임시 파일 상태를 초기화해 Auto 버튼으로 새 녹음을 시작할 수 있게 함
            hasPendingAudio = false
            audioFile?.delete()
            audioFile = null
            checkReadyState()
        }
    }

    private fun processAudio(autoClose: Boolean) {
        if (isProcessing) return

        if (wavRecorder?.isRecording == true) {
            handler.removeCallbacks(autoTimeoutRunnable)
            wavRecorder?.stop()
            wavRecorder = null
            hasPendingAudio = true
        }

        val file = audioFile
        if (!hasPendingAudio || file == null || !file.exists() || file.length() < 500) {
            hasPendingAudio = false
            updateStatus("녹음파일 없음", isError = true)
            return
        }

        if (!isNetworkConnected()) {
            updateStatus("연결확인", isError = true)
            return
        }

        val apiKey = getSavedApiKey()
        if (apiKey.isEmpty()) {
            updateStatus("API 입력 확인", isError = true)
            return
        }

        isProcessing = true
        updateStatus("전송중..")
        val baseUrl = getSavedBaseUrl()
        val modelName = getSavedModel()
        val language = getSavedLanguage()

        Thread {
            try {
                val rawText = uploadToWhisperApi(baseUrl, file, apiKey, modelName, language)
                val formattedText = formatSentencesWithDoubleSpace(rawText)
                runOnUiThread {
                    isProcessing = false
                    if (formattedText.isNotEmpty()) {
                        hasPendingAudio = false
                        receivedText = formattedText

                        if (autoClose) {
                            resultEdit.setText("")
                            resultEdit.visibility = View.GONE
                            saveTextAndExit(formattedText)
                        } else {
                            file.delete()
                            audioFile = null
                            resultEdit.setText(formattedText)
                            resultEdit.visibility = View.VISIBLE
                            updateStatus("수신 완료!")
                        }
                    } else {
                        hasPendingAudio = false
                        file.delete()
                        audioFile = null
                        updateStatus("내용없음", isError = true)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isProcessing = false
                    if (!isNetworkConnected()) {
                        updateStatus("연결확인", isError = true)
                    } else {
                        updateStatus("전송실패 (${e.message})", isError = true)
                    }
                }
            }
        }.start()
    }

    private fun getPromptForLanguage(language: String): String {
        return when (language.lowercase(Locale.ROOT)) {
            "ko" -> "안녕하세요. 오늘 할 일을 말씀드리겠습니다. 문장이 끝날 때마다 마침표를 찍어주세요."
            "en" -> "Hello. Please transcribe accurately and punctuate each sentence properly."
            "ja" -> "こんにちは。今日やることをお話しします。文末には句点をつけてください。"
            "zh" -> "你好。请准确转录并加上标点符号。"
            else -> ""
        }
    }

    private fun uploadToWhisperApi(
        baseUrl: String,
        file: File,
        apiKey: String,
        modelName: String,
        language: String
    ): String {
        val boundary = "----VoiceToTxtBoundary" + System.currentTimeMillis()
        val promptText = getPromptForLanguage(language)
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

            if (promptText.isNotEmpty()) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"prompt\"\r\n\r\n")
                out.write((promptText + "\r\n").toByteArray(Charsets.UTF_8))
            }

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
        val response = BufferedReader(InputStreamReader(stream, "UTF-8")).use { it.readText() }
        if (code !in 200..299) {
            throw RuntimeException("HTTP $code")
        }
        val resultText = JSONObject(response).optString("text", "").trim()
        return if (promptText.isNotEmpty() && resultText == promptText) "" else resultText
    }

    private fun formatSentencesWithDoubleSpace(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.replace(Regex("([.!?])\\s+"), "$1  ").trim()
    }

    private fun saveTextAndExit(text: String) {
        try {
            val firstTwoWords = text.trim()
                .split(Regex("\\s+"))
                .take(2)
                .joinToString("")
            val cleanChars = firstTwoWords.filter { it.isLetterOrDigit() }
            val keyword = cleanChars.take(10).ifEmpty { "메모" }

            val dateStr = SimpleDateFormat("yyMMdd", Locale.getDefault()).format(Date())
            val dir = File(Environment.getExternalStorageDirectory(), "EinkSTT")
            if (!dir.exists()) dir.mkdirs()

            val baseName = "stt" + dateStr + "_" + keyword
            var targetFile = File(dir, "$baseName.txt")
            var index = 1
            while (targetFile.exists()) {
                targetFile = File(dir, "${baseName}_$index.txt")
                index++
            }

            targetFile.writeText(text + "\n")
            audioFile?.delete()
            audioFile = null
            Toast.makeText(this, "저장됨: " + targetFile.name, Toast.LENGTH_SHORT).show()
            finishAndRemoveTask()
        } catch (_: Exception) {
            updateStatus("기타오류", isError = true)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (settingsPageLayout.visibility == View.VISIBLE) {
            if (isCapturingKey && event.action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    return super.dispatchKeyEvent(event)
                }
                onKeyCaptured?.invoke(event.keyCode)
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == getSavedAutoSaveKey()) {
            handleAutoButton()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if (settingsPageLayout.visibility == View.VISIBLE) {
            closeSettingsPage()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        wavRecorder?.stop()
        super.onDestroy()
    }
}
