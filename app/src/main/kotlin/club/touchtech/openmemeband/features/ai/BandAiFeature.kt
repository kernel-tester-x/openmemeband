package club.touchtech.openmemeband.features.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.data.BandConnection
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.BandAppLink
import club.touchtech.openmemeband.features.remote.RemoteAccessibilityService
import club.touchtech.openmemeband.protocol.features.Alerts
import club.touchtech.openmemeband.protocol.features.BandNotification
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

enum class AiProvider(val id: String, val label: String) {
    GEMINI("gemini", "Gemini API"),
    OPENAI("openai", "OpenAI / Local"),
    ;

    companion object {
        fun fromId(id: String?): AiProvider = entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class BandAiStatus(
    val bandConnected: Boolean = false,
    val busy: Boolean = false,
    val provider: AiProvider = AiProvider.GEMINI,
    val hasApiKey: Boolean = false,
    val model: String = BandAiFeature.DEFAULT_GEMINI_MODEL,
    val baseUrl: String = BandAiFeature.DEFAULT_OPENAI_URL,
    val wakeNotify: Boolean = true,
    val lastQuestion: String = "",
    val lastAnswer: String = "",
    val pendingApprovalTitle: String? = null,
    val lastDecision: String = "",
    val logs: List<String> = emptyList(),
)

/**
 * Built-in Band AI companion engine for `club.touchtech.openmemeband.ai`.
 *
 * Bridges Mi Band 10 over OpenMemeBand's direct [BandAppLink] channel to:
 * - Google Gemini REST API or any OpenAI-compatible endpoint (DeepSeek, Groq, OpenRouter, local GGUF server)
 * - Hands-free phone/Bluetooth-earbuds Voice AI via Android [SpeechRecognizer]
 * - Context-aware "Read Screen" via [RemoteAccessibilityService.captureScreenText]
 * - Two-way AI Agent Approval Console with optional wake-up band notifications
 */
class BandAiFeature(
    private val context: Context,
    private val bandApps: BandAppLink,
    private val connection: BandConnection,
) : BandAppLink.Handler {

    companion object {
        const val PACKAGE = "club.touchtech.openmemeband.ai"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_OPENAI_MODEL = "deepseek-chat"
        const val DEFAULT_OPENAI_URL = "https://api.deepseek.com/v1/chat/completions"

        private const val PREFS = "band_ai_prefs"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_WAKE_NOTIFY = "wake_notify"

        private const val SYSTEM_PROMPT =
            "You are Band AI on a tiny Xiaomi Smart Band 10 wrist screen. " +
                "Reply in plain text only. No markdown, no bold/asterisks, no emojis. " +
                "Keep answers crisp: at most 3 short bullet points or 65 words."

        private const val MAX_BAND_TEXT_CHARS = 1200
        private const val APPROVAL_NOTIF_ID = 9812
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val reqSeq = AtomicInteger(0)
    private val logFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val logBuf = ArrayDeque<String>()

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private var recognizer: SpeechRecognizer? = null
    private var pendingApprovalId: String? = null

    private val _status = MutableStateFlow(loadInitialStatus())
    val status: StateFlow<BandAiStatus> = _status.asStateFlow()

    init {
        bandApps.register(PACKAGE, this)
    }

    private fun loadInitialStatus(): BandAiStatus {
        val prov = AiProvider.fromId(prefs.getString(KEY_PROVIDER, AiProvider.GEMINI.id))
        val key = prefs.getString(KEY_API_KEY, "").orEmpty()
        val defaultModel = if (prov == AiProvider.GEMINI) DEFAULT_GEMINI_MODEL else DEFAULT_OPENAI_MODEL
        val model = prefs.getString(KEY_MODEL, defaultModel).orEmpty().ifBlank { defaultModel }
        val url = prefs.getString(KEY_BASE_URL, DEFAULT_OPENAI_URL).orEmpty().ifBlank { DEFAULT_OPENAI_URL }
        val wake = prefs.getBoolean(KEY_WAKE_NOTIFY, true)
        return BandAiStatus(
            provider = prov,
            hasApiKey = key.isNotBlank(),
            model = model,
            baseUrl = url,
            wakeNotify = wake,
        )
    }

    fun currentApiKey(): String = prefs.getString(KEY_API_KEY, "").orEmpty()

    fun saveConfig(provider: AiProvider, apiKey: String, model: String, baseUrl: String) {
        val cleanModel = model.trim().ifBlank {
            if (provider == AiProvider.GEMINI) DEFAULT_GEMINI_MODEL else DEFAULT_OPENAI_MODEL
        }
        val cleanUrl = baseUrl.trim().ifBlank { DEFAULT_OPENAI_URL }
        val cleanKey = apiKey.trim()
        prefs.edit()
            .putString(KEY_PROVIDER, provider.id)
            .putString(KEY_API_KEY, cleanKey)
            .putString(KEY_MODEL, cleanModel)
            .putString(KEY_BASE_URL, cleanUrl)
            .apply()
        _status.update {
            it.copy(
                provider = provider,
                hasApiKey = cleanKey.isNotBlank(),
                model = cleanModel,
                baseUrl = cleanUrl,
            )
        }
        appendLog("Saved config: ${provider.label} · $cleanModel")
        pushConfigToBand()
    }

    fun setWakeNotify(on: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_NOTIFY, on).apply()
        _status.update { it.copy(wakeNotify = on) }
    }

    fun openOnBand(): Boolean {
        appendLog("Opening Band AI on band")
        return bandApps.open(PACKAGE)
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onConnected() {
        LogBook.i("Band AI connected on band")
        _status.update { it.copy(bandConnected = true) }
        appendLog("Band AI connected")
        pushConfigToBand()
    }

    override fun onDisconnected() {
        cancelActive()
        _status.update { it.copy(bandConnected = false, busy = false) }
    }

    override fun onMessage(payload: ByteArray) {
        _status.update { if (it.bandConnected) it else it.copy(bandConnected = true) }
        val obj = runCatching { JSONObject(payload.decodeToString()) }.getOrNull() ?: return
        when (obj.optString("t")) {
            "hello" -> pushConfigToBand()
            "voice" -> startVoiceCapture()
            "read_screen" -> handleReadScreen()
            "preset" -> handlePreset(obj.optString("k"))
            "follow" -> handleFollowUp(obj.optString("m"))
            "cancel" -> cancelActive()
            "decision" -> handleDecision(obj.optString("id"), obj.optString("c"))
        }
    }

    private fun pushConfigToBand() {
        val s = _status.value
        val shortModel = s.model.substringAfterLast('/').take(18)
        val label = if (s.hasApiKey || isLocalEndpoint(s)) shortModel else "Set API Key"
        bandApps.send(PACKAGE, JSONObject().put("t", "cfg").put("model", label).toString())
    }

    private fun isLocalEndpoint(s: BandAiStatus): Boolean =
        s.provider == AiProvider.OPENAI &&
            (s.baseUrl.contains("127.0.0.1") || s.baseUrl.contains("localhost") || s.baseUrl.contains("192.168."))

    fun askFromPhone(prompt: String, title: String = "Answer") {
        val q = prompt.trim()
        if (q.isEmpty()) return
        runPrompt(q, title)
    }

    fun startVoiceCapture() {
        main.post {
            if (!hasMicPermission()) {
                appendLog("Mic permission missing")
                sendAnswer("Mic Needed", "Allow Microphone permission in OpenMemeBand -> Band AI first.")
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                appendLog("SpeechRecognizer unavailable on device")
                sendAnswer("Voice Error", "Android speech recognition is not available on this phone.")
                return@post
            }
            val seq = reqSeq.incrementAndGet()
            stopRecognizerLocked()
            _status.update { it.copy(busy = true) }
            sendStatus("listening", "Speak now...")
            appendLog("Voice listening started")

            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (seq == reqSeq.get()) sendStatus("listening", "Listening...")
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    if (seq == reqSeq.get()) sendStatus("thinking", "Transcribing...")
                }
                override fun onError(error: Int) {
                    if (seq != reqSeq.get()) return
                    stopRecognizerLocked()
                    _status.update { it.copy(busy = false) }
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Tap Voice AI and try again."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Try again closer to mic/buds."
                        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error."
                        else -> "Voice error ($error)."
                    }
                    appendLog("Voice error: $msg")
                    sendAnswer("Voice", msg)
                }
                override fun onResults(results: Bundle?) {
                    if (seq != reqSeq.get()) return
                    stopRecognizerLocked()
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) {
                        _status.update { it.copy(busy = false) }
                        sendAnswer("Voice", "No speech recognized. Try again.")
                        return
                    }
                    appendLog("Heard: ${text.take(60)}")
                    runPrompt(text, "Voice AI")
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    if (seq != reqSeq.get()) return
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotEmpty()) {
                        sendStatus("listening", sanitizeForBand(partial).take(70))
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            runCatching { sr.startListening(intent) }.onFailure { err ->
                stopRecognizerLocked()
                _status.update { it.copy(busy = false) }
                appendLog("Voice start failed: ${err.message}")
                sendAnswer("Voice Error", "Could not start mic: ${err.message ?: "unknown"}")
            }
        }
    }

    private fun handleReadScreen() {
        val svc = RemoteAccessibilityService.instance
        if (svc == null) {
            appendLog("Read Screen: Accessibility service not running")
            sendAnswer("Read Screen", "Enable OpenMemeBand Accessibility in Band Remote settings first.")
            return
        }
        val screenText = svc.captureScreenText(1600)
        if (screenText.isNullOrBlank()) {
            appendLog("Read Screen: no text on active window")
            sendAnswer("Read Screen", "No readable text found on the current phone screen.")
            return
        }
        appendLog("Read Screen captured ${screenText.length} chars")
        runPrompt(
            "Summarize and explain what is currently on this phone screen in 3 short bullet points:\n\n$screenText",
            "Screen Summary",
        )
    }

    private fun handlePreset(kind: String) {
        val (title, prompt) = when (kind) {
            "fact" -> "Smart Tip" to "Give me one surprisingly useful science, tech, or productivity tip in 2 short sentences."
            "translate" -> "Phrase" to "Give one practical everyday English phrase with its natural Hindi meaning (in Romanized Hindi) in 2 short lines."
            "debug" -> "Debug Check" to "Give a 3-point rapid checklist for debugging a tricky Android or web bug."
            else -> "Band AI" to "Say hello and list 3 quick things you can help with from a wrist band."
        }
        runPrompt(prompt, title)
    }

    private fun handleFollowUp(mode: String) {
        val prev = _status.value.lastAnswer
        if (prev.isBlank()) {
            sendAnswer("Band AI", "No previous answer yet. Tap Voice AI to ask something.")
            return
        }
        val prompt = if (mode == "shorter") {
            "Rewrite this in one ultra-short sentence (max 18 words):\n$prev"
        } else {
            "Give 3 brief next-level details or follow-up points for this:\n$prev"
        }
        runPrompt(prompt, if (mode == "shorter") "Shorter" else "More Detail")
    }

    fun sendApproval(title: String, body: String): Boolean {
        val cleanTitle = sanitizeForBand(title.trim().ifBlank { "Agent Action" }).take(60)
        val cleanBody = sanitizeForBand(body.trim().ifBlank { "Approve this step?" }).take(260)
        val id = UUID.randomUUID().toString().take(8)
        pendingApprovalId = id
        _status.update { it.copy(pendingApprovalTitle = cleanTitle) }
        appendLog("Sent approval [$id]: $cleanTitle")

        val payload = JSONObject()
            .put("t", "approval")
            .put("id", id)
            .put("title", cleanTitle)
            .put("body", cleanBody)
            .toString()
        val sent = bandApps.send(PACKAGE, payload)
        bandApps.open(PACKAGE)

        if (_status.value.wakeNotify && connection.isReady) {
            connection.send(
                Alerts.notify(
                    BandNotification(
                        id = APPROVAL_NOTIF_ID,
                        packageName = context.packageName,
                        appName = context.getString(R.string.app_name),
                        title = "Band AI: $cleanTitle",
                        body = cleanBody,
                        postedAt = LocalDateTime.now(),
                    ),
                ),
                "band ai approval wake",
            )
        }
        return sent
    }

    private fun handleDecision(id: String, choice: String) {
        val label = when (choice.lowercase(Locale.US)) {
            "approve" -> "Approved"
            "retry" -> "Retry requested"
            "deny" -> "Denied"
            else -> choice
        }
        val title = _status.value.pendingApprovalTitle ?: "Request $id"
        val stamp = logFmt.format(Date())
        pendingApprovalId = null
        _status.update {
            it.copy(
                pendingApprovalTitle = null,
                lastDecision = "$label · $title ($stamp)",
            )
        }
        appendLog("Wrist decision [$id]: $label")
    }

    private fun cancelActive() {
        reqSeq.incrementAndGet()
        main.post { stopRecognizerLocked() }
        _status.update { it.copy(busy = false) }
        appendLog("Cancelled active request")
    }

    private fun stopRecognizerLocked() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }

    private fun runPrompt(prompt: String, title: String) {
        val s = _status.value
        val apiKey = currentApiKey()
        if (apiKey.isBlank() && !isLocalEndpoint(s)) {
            appendLog("No API key configured")
            sendAnswer("Setup Needed", "Add your Gemini or OpenAI API key in OpenMemeBand -> Band AI.")
            return
        }
        val seq = reqSeq.incrementAndGet()
        _status.update { it.copy(busy = true, lastQuestion = prompt.take(200)) }
        sendStatus("thinking", "Asking ${s.model.substringAfterLast('/').take(20)}...")
        appendLog("Prompt -> ${s.provider.label} (${s.model})")

        io.execute {
            val result = runCatching {
                when (s.provider) {
                    AiProvider.GEMINI -> callGemini(apiKey, s.model, prompt)
                    AiProvider.OPENAI -> callOpenAi(apiKey, s.baseUrl, s.model, prompt)
                }
            }
            if (seq != reqSeq.get()) return@execute
            result.fold(
                onSuccess = { raw ->
                    val clean = sanitizeForBand(raw).take(MAX_BAND_TEXT_CHARS)
                    _status.update { it.copy(busy = false, lastAnswer = clean) }
                    appendLog("Reply (${clean.length} chars)")
                    sendAnswer(title, clean)
                },
                onFailure = { err ->
                    val msg = sanitizeForBand(err.message ?: err.javaClass.simpleName).take(220)
                    _status.update { it.copy(busy = false) }
                    appendLog("LLM error: $msg")
                    sendAnswer("Error", msg)
                },
            )
        }
    }

    private fun callGemini(apiKey: String, model: String, prompt: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val bodyJson = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))),
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt))),
                ),
            )
            put("generationConfig", JSONObject().put("maxOutputTokens", 220).put("temperature", 0.5))
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") }.getOrNull()
                throw IllegalStateException("HTTP ${resp.code}: ${errMsg?.take(120) ?: "Gemini request failed"}")
            }
            val root = JSONObject(raw)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()
            if (text.isBlank()) throw IllegalStateException("Empty reply from Gemini")
            return text
        }
    }

    private fun callOpenAi(apiKey: String, baseUrl: String, model: String, prompt: String): String {
        val bodyJson = JSONObject().apply {
            put("model", model)
            put("max_tokens", 220)
            put("temperature", 0.5)
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                    .put(JSONObject().put("role", "user").put("content", prompt)),
            )
        }
        val builder = Request.Builder()
            .url(baseUrl)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer $apiKey")
        }
        http.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") }.getOrNull()
                throw IllegalStateException("HTTP ${resp.code}: ${errMsg?.take(120) ?: "API request failed"}")
            }
            val root = JSONObject(raw)
            val text = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
            if (text.isBlank()) throw IllegalStateException("Empty reply from endpoint")
            return text
        }
    }

    private fun sendStatus(phase: String, text: String) {
        val payload = JSONObject()
            .put("t", "status")
            .put("phase", phase)
            .put("text", text)
            .toString()
        bandApps.send(PACKAGE, payload)
    }

    private fun sendAnswer(title: String, text: String) {
        val payload = JSONObject()
            .put("t", "answer")
            .put("title", title.take(28))
            .put("text", text.take(MAX_BAND_TEXT_CHARS))
            .toString()
        bandApps.send(PACKAGE, payload)
    }

    private fun sanitizeForBand(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val count = Character.charCount(cp)
            // Strip emojis/non-BMP glyphs that Mi Band 10's font renders as blank boxes
            if (cp <= 0xFFFF && cp != 0xFE0F && cp != 0x200D) {
                sb.append(cp.toChar())
            }
            i += count
        }
        return sb.toString()
            .replace("**", "")
            .replace("__", "")
            .replace("`", "")
            .replace(Regex("(?m)^#+\\s*"), "")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun appendLog(msg: String) {
        LogBook.i("BandAI: $msg")
        val line = "${logFmt.format(Date())} $msg"
        val snap = synchronized(logBuf) {
            logBuf.addLast(line)
            while (logBuf.size > 30) logBuf.removeFirst()
            logBuf.toList()
        }
        _status.update { it.copy(logs = snap) }
    }

    fun report(): List<String> = listOf(
        "BandAI: connected=${_status.value.bandConnected}, provider=${_status.value.provider.id}, model=${_status.value.model}, keySet=${_status.value.hasApiKey}",
    )
}
