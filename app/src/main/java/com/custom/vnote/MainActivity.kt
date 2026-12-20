package com.custom.vnote

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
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
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity(), VNoteEngine.Listener {
    private lateinit var engine: VNoteEngine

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
    private var lastCapturedKeyCode = KeyEvent.KEYCODE_UNKNOWN

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        engine = VNoteEngine(applicationContext, this)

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

        if (savedInstanceState == null) {
            engine.playStartupChime()
        }

        val perms = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (perms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(perms, 100)
        } else {
            engine.prepareInitialState()
        }
    }

    override fun onResume() {
        super.onResume()
        modelView.text = formatMainModelLabel()
        resultEdit.textSize = VNotePrefs.getBodyFontSize(this)
    }

    override fun onStatusChanged(message: String, isError: Boolean) {
        if (isFinishing || isDestroyed) return
        if (::modelView.isInitialized) {
            modelView.text = formatMainModelLabel()
        }
        updateStatus(message, isError)
    }

    override fun onResultTextChanged(text: String, visible: Boolean) {
        if (isFinishing || isDestroyed) return
        resultEdit.setText(text)
        resultEdit.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun onToast(message: String) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onExitRequested(removeTask: Boolean) {
        if (isFinishing || isDestroyed) return
        if (removeTask) {
            finishAndRemoveTask()
        } else {
            finish()
        }
    }

    private fun refreshMainPageUI() {
        val currentText = if (::resultEdit.isInitialized) resultEdit.text.toString() else ""
        val isResultVisible = if (::resultEdit.isInitialized) resultEdit.visibility == View.VISIBLE else false

        rootContainer.removeView(mainPageLayout)
        mainPageLayout = buildMainPageLayout()
        rootContainer.addView(mainPageLayout, 0)

        if (isResultVisible || currentText.isNotEmpty()) {
            resultEdit.setText(currentText)
            resultEdit.visibility = View.VISIBLE
        }
    }

    private fun formatMainModelLabel(): String {
        val lang = VNotePrefs.getLanguage(this)
        val langDisplay = if (lang.isEmpty()) "auto" else lang
        return if (VNotePrefs.isInternalStt(this)) {
            "내부 STT ($langDisplay)"
        } else {
            "외부 STT | ${VNotePrefs.getModel(this)} ($langDisplay)"
        }
    }

    private fun triggerAutoAction() {
        engine.handleAutoAction()
    }

    private fun triggerRecordOnlyAction() {
        engine.handleRecordOnlyAction()
    }

    private fun triggerSendCheckAction() {
        engine.processAudio(autoClose = false)
    }

    private fun triggerSaveCloseAction() {
        val boxText = if (::resultEdit.isInitialized && resultEdit.visibility == View.VISIBLE) {
            resultEdit.text.toString().trim()
        } else {
            ""
        }
        engine.handleSaveAndClose(boxText)
    }

    private fun triggerResetAction() {
        engine.resetToInitial()
    }

    private fun buildMainPageLayout(): LinearLayout {
        val btnSize = VNotePrefs.getButtonFontSize(this)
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
                if (!engine.isBusyOrRecording()) engine.checkReadyState()
            }
        }
        updateStatus(lastStatusMessage, isError = lastStatusIsError)

        val settingBtn = createEinkButton("☰", btnSize * 0.96f, 18, 9).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            setOnClickListener {
                if (engine.isExiting) return@setOnClickListener
                if (engine.isSendingAudio()) {
                    Toast.makeText(this@MainActivity, "전송 중에는 설정을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                openSettingsPage()
            }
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
            textSize = VNotePrefs.getBodyFontSize(this@MainActivity)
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
            setOnClickListener { triggerAutoAction() }
        }
        val recordBtn = createEinkButton("◉", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { triggerRecordOnlyAction() }
        }
        val sendCheckBtn = createEinkButton("➤ | ✓", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { triggerSendCheckAction() }
        }
        val saveCloseBtn = createEinkButton("↓| X", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { triggerSaveCloseAction() }
        }
        val resetBtn = createEinkButton("⌫", btnSize, 4, 7).apply {
            layoutParams = equalBtnParams()
            setSingleLine(true)
            setOnClickListener { triggerResetAction() }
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

    private fun updateStatus(message: String, isError: Boolean = false) {
        lastStatusMessage = message
        lastStatusIsError = isError
        val baseStatusSize = VNotePrefs.getStatusFontSize(this)
        if (isError) {
            statusView.text = "⚠\uFE0E ${message}!! ⚠\uFE0E"
            statusView.setTypeface(Typeface.create("sans-serif-black", Typeface.BOLD))
            statusView.textSize = baseStatusSize + 2f
        } else {
            statusView.text = message
            statusView.setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
            statusView.textSize = baseStatusSize
        }
    }

    private fun createEinkButton(label: String, size: Float, padH: Int, padV: Int): Button {
        val scale = VNotePrefs.getButtonFontSize(this) / 13.5f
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
        val scale = VNotePrefs.getButtonFontSize(this) / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())
        return GradientDrawable().apply {
            setColor(Color.WHITE)
            setStroke(strokeWidthPx, Color.BLACK)
            cornerRadius = cornerDp * scale
        }
    }

    private fun createEinkUnderlineDrawable(): LayerDrawable {
        val scale = VNotePrefs.getButtonFontSize(this) / 13.5f
        val strokeWidthPx = max(1, (2f * scale).roundToInt())
        val lineLayer = GradientDrawable().apply {
            setColor(Color.BLACK)
        }
        val fillLayer = GradientDrawable().apply {
            setColor(Color.WHITE)
        }
        return LayerDrawable(arrayOf(lineLayer, fillLayer)).apply {
            setLayerInset(1, 0, 0, 0, strokeWidthPx)
        }
    }

    private fun formatKeyName(keyCode: Int): String {
        if (keyCode <= KeyEvent.KEYCODE_UNKNOWN) return "미지정"
        return KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
    }

    private fun formatSizeNumber(value: Float): String {
        return if (value % 1f == 0f) value.toInt().toString() else value.toString()
    }

    private fun closeSettingsPage() {
        isCapturingKey = false
        onKeyCaptured = null
        lastCapturedKeyCode = KeyEvent.KEYCODE_UNKNOWN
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
        lastCapturedKeyCode = KeyEvent.KEYCODE_UNKNOWN

        val uiSize = VNotePrefs.getButtonFontSize(this)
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

        // --------------------------------------------------------------------
        // 최상단 STT 방식 선택 ('◉내부 stt' / '○외부 stt ai')
        // --------------------------------------------------------------------
        var pendingUseInternalStt = VNotePrefs.isInternalStt(this)

        val sttModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 18) }
        }

        val internalSttBtn = createEinkButton("", uiSize, 10, 10).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setSingleLine(true)
        }

        val externalSttBtn = createEinkButton("", uiSize, 10, 10).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setSingleLine(true)
        }

        val externalSttSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun updateSttModeUI() {
            if (pendingUseInternalStt) {
                internalSttBtn.text = "◉내부 stt"
                internalSttBtn.setTypeface(null, Typeface.BOLD)
                externalSttBtn.text = "○외부 stt ai"
                externalSttBtn.setTypeface(null, Typeface.NORMAL)
                externalSttSection.visibility = View.GONE
            } else {
                internalSttBtn.text = "○내부 stt"
                internalSttBtn.setTypeface(null, Typeface.NORMAL)
                externalSttBtn.text = "◉외부 stt ai"
                externalSttBtn.setTypeface(null, Typeface.BOLD)
                externalSttSection.visibility = View.VISIBLE
            }
        }

        internalSttBtn.setOnClickListener {
            pendingUseInternalStt = true
            updateSttModeUI()
        }

        externalSttBtn.setOnClickListener {
            pendingUseInternalStt = false
            updateSttModeUI()
        }

        sttModeRow.addView(internalSttBtn)
        sttModeRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(12, 1) })
        sttModeRow.addView(externalSttBtn)

        // --------------------------------------------------------------------
        // 외부 STT AI 전용 설정 영역
        // --------------------------------------------------------------------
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
            hint = VNotePrefs.getDefaultBaseUrl()
            setText(VNotePrefs.getBaseUrl(this@MainActivity))
            setTextColor(Color.BLACK)
            textSize = uiSize
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val resetUrlBtn = createEinkButton("기본값", uiSize * 0.9f, 16, 10).apply {
            setOnClickListener {
                urlInput.setText(VNotePrefs.getDefaultBaseUrl())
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
            setText(VNotePrefs.getApiKey(this@MainActivity))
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

        val testResultView = TextView(this).apply {
            text = "▶ URL과 API Key 입력 후 [모델 불러오기 & 연결테스트]를 누르세요."
            setTextColor(Color.BLACK)
            textSize = uiSize
            setPadding(0, 10, 0, 14)
        }

        val customModelLabel = "직접 기입"
        val availableModels = VNotePrefs.getModelList(this)
            .filter { it != customModelLabel }
            .toMutableList()
        val spinnerModels = (availableModels + customModelLabel).toMutableList()
        val modelAdapter = createEinkSpinnerAdapter(spinnerModels, uiSize)

        val modelLabel = TextView(this).apply {
            text = "음성인식 모델 선택"
            setTextColor(Color.BLACK)
            textSize = uiSize
            setPadding(0, 6, 0, 6)
        }

        val savedModel = VNotePrefs.getModel(this)
        val customModelInput = EditText(this).apply {
            hint = "직접 기입할 모델명을 입력하세요"
            setText(savedModel)
            setTextColor(Color.BLACK)
            textSize = uiSize
            isSingleLine = true
            isEnabled = false
            background = createEinkUnderlineDrawable()
            setPadding(8, 12, 8, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 6, 0, 4) }
        }

        val modelSpinner = Spinner(this).apply {
            adapter = modelAdapter
            background = createEinkBoxDrawable()
            setPopupBackgroundDrawable(createEinkBoxDrawable(4f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            val savedIndex = availableModels.indexOf(savedModel)
            if (savedIndex >= 0) {
                setSelection(savedIndex)
                customModelInput.setText(savedModel)
                customModelInput.isEnabled = false
            } else {
                setSelection(spinnerModels.lastIndex)
                customModelInput.setText(savedModel)
                customModelInput.isEnabled = true
            }
        }

        var isModelSpinnerReady = false
        modelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = spinnerModels.getOrNull(position) ?: return
                if (!isModelSpinnerReady) {
                    isModelSpinnerReady = true
                    if (selected == customModelLabel) {
                        customModelInput.isEnabled = true
                    } else {
                        customModelInput.setText(selected)
                        customModelInput.isEnabled = false
                    }
                    return
                }

                if (selected == customModelLabel) {
                    customModelInput.isEnabled = true
                    customModelInput.setText("")
                    customModelInput.requestFocus()
                } else {
                    customModelInput.setText(selected)
                    customModelInput.isEnabled = false
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val loadAndTestBtn = createEinkButton("모델 불러오기 & 연결테스트", uiSize, 20, 12).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 18, 0, 0) }
            setOnClickListener {
                val testUrl = VNotePrefs.normalizeBaseUrl(urlInput.text.toString())
                val testKey = keyInput.text.toString().replace(Regex("\\s+"), "")
                val previouslySelected = if (modelSpinner.selectedItem?.toString() == customModelLabel) {
                    customModelInput.text.toString().trim()
                } else {
                    modelSpinner.selectedItem?.toString() ?: VNotePrefs.getModel(this@MainActivity)
                }

                isEnabled = false
                testResultView.text = "▶ 연결 확인 및 모델 목록 불러오는 중..."
                engine.testAndFetchModels(testUrl, testKey) { fetchResult ->
                    if (isFinishing || isDestroyed) return@testAndFetchModels
                    isEnabled = true
                    testResultView.text = fetchResult.message
                    if (fetchResult.models.isNotEmpty()) {
                        availableModels.clear()
                        availableModels.addAll(fetchResult.models.filter { it != customModelLabel })
                        spinnerModels.clear()
                        spinnerModels.addAll(availableModels)
                        spinnerModels.add(customModelLabel)
                        modelAdapter.notifyDataSetChanged()

                        val preferredIndex = when {
                            availableModels.contains(previouslySelected) -> availableModels.indexOf(previouslySelected)
                            availableModels.contains(VNotePrefs.DEFAULT_MODEL) -> availableModels.indexOf(VNotePrefs.DEFAULT_MODEL)
                            availableModels.contains("whisper-1") -> availableModels.indexOf("whisper-1")
                            else -> 0
                        }
                        modelSpinner.setSelection(preferredIndex)
                        val chosen = spinnerModels.getOrNull(preferredIndex) ?: customModelLabel
                        if (chosen == customModelLabel) {
                            customModelInput.isEnabled = true
                        } else {
                            customModelInput.setText(chosen)
                            customModelInput.isEnabled = false
                        }
                    }
                }
            }
        }

        externalSttSection.addView(urlLabel)
        externalSttSection.addView(urlRow)
        externalSttSection.addView(keyLabel)
        externalSttSection.addView(keyRow)
        externalSttSection.addView(loadAndTestBtn)
        externalSttSection.addView(testResultView)
        externalSttSection.addView(modelLabel)
        externalSttSection.addView(modelSpinner)
        externalSttSection.addView(customModelInput)

        updateSttModeUI()

        // --------------------------------------------------------------------
        // 공통 설정 영역 (언어, 외부 STT 감도, 글씨 크기, 하드웨어 키 매핑)
        // --------------------------------------------------------------------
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

        val savedLang = VNotePrefs.getLanguage(this)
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

        val inputBoxWidth = max(120, (140f * scale).roundToInt())

        val sensitivityInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(VNotePrefs.getVoiceSensitivity(this@MainActivity).toString())
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val sensitivityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 18, 0, 2)
            addView(TextView(this@MainActivity).apply {
                text = "외부 STT 감도 (1:둔감~10:예민, 기본5)"
                setTextColor(Color.BLACK)
                textSize = uiSize
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(sensitivityInput)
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

        val statusSizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(VNotePrefs.getStatusFontSize(this@MainActivity)))
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val bodySizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(VNotePrefs.getBodyFontSize(this@MainActivity)))
            setTextColor(Color.BLACK)
            textSize = uiSize
            gravity = Gravity.CENTER
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(inputBoxWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val buttonSizeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatSizeNumber(VNotePrefs.getButtonFontSize(this@MainActivity)))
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

        class KeyMappingSlot(
            val title: String,
            var keyCode: Int
        ) {
            lateinit var displayBox: TextView
        }

        val keySlots = listOf(
            KeyMappingSlot("1. Auto", VNotePrefs.getAutoSaveKey(this)),
            KeyMappingSlot("2. ◉ (녹음)", VNotePrefs.getRecordOnlyKey(this)),
            KeyMappingSlot("3. ➤|✓ (전송)", VNotePrefs.getSendCheckKey(this)),
            KeyMappingSlot("4. ↓|X (저장)", VNotePrefs.getSaveCloseKey(this)),
            KeyMappingSlot("5. ⌫ (지움)", VNotePrefs.getResetKey(this))
        )
        var activeCaptureSlot: KeyMappingSlot? = null

        val keyMapHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 22, 0, 6)
        }

        val keyMapSectionLabel = TextView(this).apply {
            text = "키 매핑 설정 (하단 기능 버튼)"
            setTextColor(Color.BLACK)
            textSize = uiSize
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val resetKeysBtn = createEinkButton("기본값", uiSize * 0.9f, 16, 8).apply {
            setOnClickListener {
                activeCaptureSlot = null
                isCapturingKey = false
                onKeyCaptured = null
                keySlots.forEachIndexed { idx, slot ->
                    slot.keyCode = if (idx == 0) KeyEvent.KEYCODE_NUMPAD_1 else KeyEvent.KEYCODE_UNKNOWN
                    slot.displayBox.text = formatKeyName(slot.keyCode)
                }
            }
        }

        keyMapHeaderRow.addView(keyMapSectionLabel)
        keyMapHeaderRow.addView(resetKeysBtn)

        val keyMapRowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        keySlots.forEach { slot ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 4, 0, 4)
            }

            val labelView = TextView(this).apply {
                text = slot.title
                setTextColor(Color.BLACK)
                textSize = uiSize * 0.92f
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
            }

            val displayBox = TextView(this).apply {
                text = formatKeyName(slot.keyCode)
                setTextColor(Color.BLACK)
                textSize = uiSize * 0.9f
                gravity = Gravity.CENTER
                setSingleLine(true)
                background = createEinkBoxDrawable()
                setPadding(8, 8, 8, 8)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            slot.displayBox = displayBox

            val captureBtn = createEinkButton("키값받기", uiSize * 0.85f, 12, 8).apply {
                setSingleLine(true)
                setOnClickListener {
                    urlInput.clearFocus()
                    keyInput.clearFocus()
                    customModelInput.clearFocus()
                    customLangInput.clearFocus()
                    sensitivityInput.clearFocus()
                    statusSizeInput.clearFocus()
                    bodySizeInput.clearFocus()
                    buttonSizeInput.clearFocus()

                    activeCaptureSlot?.let { prev ->
                        prev.displayBox.text = formatKeyName(prev.keyCode)
                    }
                    activeCaptureSlot = slot
                    isCapturingKey = true
                    displayBox.text = "키 입력.."
                    onKeyCaptured = { code ->
                        keySlots.forEach { other ->
                            if (other !== slot && other.keyCode == code) {
                                other.keyCode = KeyEvent.KEYCODE_UNKNOWN
                                other.displayBox.text = formatKeyName(KeyEvent.KEYCODE_UNKNOWN)
                                Toast.makeText(
                                    this@MainActivity,
                                    "중복 키 해제: ${other.title}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        slot.keyCode = code
                        displayBox.text = formatKeyName(code)
                        activeCaptureSlot = null
                        isCapturingKey = false
                        onKeyCaptured = null
                    }
                }
            }

            val clearBtn = createEinkButton("해제", uiSize * 0.85f, 10, 8).apply {
                setSingleLine(true)
                setOnClickListener {
                    if (activeCaptureSlot === slot) {
                        activeCaptureSlot = null
                        isCapturingKey = false
                        onKeyCaptured = null
                    }
                    slot.keyCode = KeyEvent.KEYCODE_UNKNOWN
                    displayBox.text = formatKeyName(KeyEvent.KEYCODE_UNKNOWN)
                }
            }

            row.addView(labelView)
            row.addView(displayBox)
            row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(6, 1) })
            row.addView(captureBtn)
            row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(6, 1) })
            row.addView(clearBtn)
            keyMapRowsContainer.addView(row)
        }

        savePageBtn.setOnClickListener {
            val newUrl = VNotePrefs.normalizeBaseUrl(urlInput.text.toString())
            val newKey = keyInput.text.toString().replace(Regex("\\s+"), "")
            val selectedModelItem = modelSpinner.selectedItem?.toString() ?: ""
            val newModel = if (selectedModelItem == customModelLabel) {
                val typed = customModelInput.text.toString().trim()
                if (!pendingUseInternalStt && typed.isEmpty()) {
                    Toast.makeText(this, "직접 기입할 모델명을 입력하세요.", Toast.LENGTH_SHORT).show()
                    customModelInput.requestFocus()
                    return@setOnClickListener
                }
                typed.ifEmpty { VNotePrefs.getModel(this) }
            } else {
                selectedModelItem.trim().ifEmpty { VNotePrefs.DEFAULT_MODEL }
            }

            val selectedLangCode = langPresets[langSpinner.selectedItemPosition].second
            val newLanguage = if (selectedLangCode == "__custom__") {
                customLangInput.text.toString().trim().lowercase(Locale.ROOT).ifEmpty { "ko" }
            } else {
                selectedLangCode
            }

            val newSensitivity = (sensitivityInput.text.toString().trim().toIntOrNull()
                ?: VNotePrefs.DEFAULT_VOICE_SENSITIVITY).coerceIn(1, 10)
            val newStatusSize = (statusSizeInput.text.toString().trim().toFloatOrNull() ?: 23f).coerceIn(10f, 50f)
            val newBodySize = (bodySizeInput.text.toString().trim().toFloatOrNull() ?: 18f).coerceIn(10f, 50f)
            val newButtonSize = (buttonSizeInput.text.toString().trim().toFloatOrNull() ?: 13.5f).coerceIn(8f, 36f)

            VNotePrefs.saveSettings(
                context = this,
                useInternalStt = pendingUseInternalStt,
                baseUrl = newUrl,
                apiKey = newKey,
                model = newModel,
                models = availableModels,
                language = newLanguage,
                voiceSensitivity = newSensitivity,
                statusSize = newStatusSize,
                bodySize = newBodySize,
                buttonSize = newButtonSize,
                autoSaveKeyCode = keySlots[0].keyCode,
                recordOnlyKeyCode = keySlots[1].keyCode,
                sendCheckKeyCode = keySlots[2].keyCode,
                saveCloseKeyCode = keySlots[3].keyCode,
                resetKeyCode = keySlots[4].keyCode
            )

            refreshMainPageUI()
            closeSettingsPage()
            engine.onSettingsSaved()
        }

        container.addView(sttModeRow)
        container.addView(externalSttSection)
        container.addView(langLabel)
        container.addView(langSpinner)
        container.addView(customLangInput)
        container.addView(sensitivityRow)
        container.addView(sizeHeaderRow)
        container.addView(statusSizeRow)
        container.addView(bodySizeRow)
        container.addView(buttonSizeRow)
        container.addView(keyMapHeaderRow)
        container.addView(keyMapRowsContainer)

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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            engine.prepareInitialState()
        } else {
            engine.onAudioPermissionDenied()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (engine.isExiting) return true
        if (settingsPageLayout.visibility == View.VISIBLE) {
            if (isCapturingKey) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    return super.dispatchKeyEvent(event)
                }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        lastCapturedKeyCode = event.keyCode
                        onKeyCaptured?.invoke(event.keyCode)
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == lastCapturedKeyCode) {
                lastCapturedKeyCode = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode
        if (keyCode > KeyEvent.KEYCODE_UNKNOWN) {
            val action: (() -> Unit)? = when (keyCode) {
                VNotePrefs.getAutoSaveKey(this) -> ::triggerAutoAction
                VNotePrefs.getRecordOnlyKey(this) -> ::triggerRecordOnlyAction
                VNotePrefs.getSendCheckKey(this) -> ::triggerSendCheckAction
                VNotePrefs.getSaveCloseKey(this) -> ::triggerSaveCloseAction
                VNotePrefs.getResetKey(this) -> ::triggerResetAction
                else -> null
            }
            if (action != null) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        action()
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if (engine.isExiting) return
        if (settingsPageLayout.visibility == View.VISIBLE) {
            closeSettingsPage()
        } else {
            engine.exitWithoutSaving(removeTask = false)
        }
    }

    override fun onDestroy() {
        engine.destroy()
        super.onDestroy()
    }
}
