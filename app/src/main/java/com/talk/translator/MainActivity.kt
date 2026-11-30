package com.talk.translator

import android.Manifest
import android.app.Activity
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.DialogInterface
import android.content.ServiceConnection
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.view.Window
import android.view.animation.LinearInterpolator
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Нейросетевая озвучка (реализация PiperImpl подключается при сборке, если доступна). */
interface NeuralTts {
    fun load(modelDir: String): Boolean
    fun speak(text: String): Float
    fun stop()
    fun release()
}

/** Офлайн-распознавание речи (реализация WhisperImpl подключается при сборке, если доступна). */
interface OfflineAsr {
    fun load(modelDir: String, lang: String, maxLoaded: Int): Boolean
    fun transcribe(samples: FloatArray, lang: String): String
    fun release()
}

class MainActivity : Activity() {
    class Lang(val name: String, val tag: String)
    class Voice(val id: String, val title: String, val model: String)

    private val langs = listOf(
        Lang("русский", "ru-RU"), Lang("английский", "en-US"), Lang("немецкий", "de-DE"),
        Lang("французский", "fr-FR"), Lang("испанский", "es-ES"), Lang("итальянский", "it-IT"),
        Lang("португальский", "pt-BR"), Lang("польский", "pl-PL"), Lang("украинский", "uk-UA"),
        Lang("турецкий", "tr-TR"), Lang("китайский", "zh-CN"), Lang("японский", "ja-JP"),
        Lang("корейский", "ko-KR"), Lang("арабский", "ar-SA")
    )

    // нейросетевые голоса Piper (офлайн)
    private val voices: Map<String, List<Voice>> = mapOf(
        "ru" to listOf(
            Voice("irina", "Ирина (жен.)", "vits-piper-ru_RU-irina-medium"),
            Voice("denis", "Денис (муж.)", "vits-piper-ru_RU-denis-medium"),
            Voice("dmitri", "Дмитрий (муж.)", "vits-piper-ru_RU-dmitri-medium"),
            Voice("ruslan", "Руслан (муж.)", "vits-piper-ru_RU-ruslan-medium")),
        "en" to listOf(
            Voice("lessac", "Lessac (жен.)", "vits-piper-en_US-lessac-medium"),
            Voice("ryan", "Ryan (муж.)", "vits-piper-en_US-ryan-medium")),
        "es" to listOf(Voice("davefx", "DaveFX (муж.)", "vits-piper-es_ES-davefx-medium")),
        "de" to listOf(Voice("thorsten", "Thorsten (муж.)", "vits-piper-de_DE-thorsten-medium")),
        "fr" to listOf(Voice("siwis", "Siwis (жен.)", "vits-piper-fr_FR-siwis-medium"))
    )
    private val sampleText = mapOf(
        "ru" to "Здравствуйте! Это проверка голоса.", "en" to "Hello! This is a voice test.",
        "es" to "¡Hola! Esto es una prueba de voz.", "de" to "Hallo! Das ist ein Stimmtest.",
        "fr" to "Bonjour ! Ceci est un test de voix.")

    private val TEAL = Color.parseColor("#009688")
    private val DARK = Color.parseColor("#00796B")
    private val LIGHT = Color.parseColor("#B2E5DD")
    private val GOOGLE = "com.google.android.googlequicksearchbox"
    private val GTTS = "com.google.android.tts"
    private val REPO = "pugachej4-sudo/talking-translator-android"
    private val ACTION_INSTALL = "com.talk.translator.INSTALL_RESULT"

    private val prefs: SharedPreferences get() = getSharedPreferences("tt", MODE_PRIVATE)
    private val ui = Handler(Looper.getMainLooper())

    private var topText = ""
    private var botText = ""
    private var listeningSide = -1
    private var pendingSide = -1
    private var rec: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsEngine: String? = null
    private var ttsRetry = 0

    private lateinit var topTv: TextView
    private lateinit var botTv: TextView
    private lateinit var micTop: MicView
    private lateinit var micBot: MicView
    private fun micFor(side: Int) = if (side == 0) micBot else micTop
    private lateinit var spSrc: Spinner
    private lateinit var spDst: Spinner
    private lateinit var pb: ProgressBar
    private lateinit var ttsInfo: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun src() = langs[spSrc.selectedItemPosition]
    private fun dst() = langs[spDst.selectedItemPosition]

    // ---------------------------------------------------------------- интерфейс
    private fun circle(label: String, bg: Int, size: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 24f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(12), dp(6), dp(12), dp(6)) }
        setOnClickListener { onClick() }
    }

    private fun icon(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 22f; setTextColor(color)
        setPadding(dp(12), dp(8), dp(12), dp(8)); setOnClickListener { onClick() }
    }

    private fun spacer() = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

    private fun makeSpinner(sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.name })
        setSelection(sel)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { runSetup(); ensureModel(langs[pos]); preloadAsr() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // запись причины вылета (покажем при следующем запуске)
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e)) } catch (x: Throwable) { }
            oldHandler?.uncaughtException(t, e)
        }
        val inf = IntentFilter(ACTION_INSTALL)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, inf, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(installReceiver, inf)
        initTts("com.google.android.tts")
        // освободить место: удалить старые офлайн-модели (Vosk, ИИ-перевод)
        thread { File(filesDir, "vosk").deleteRecursively(); File(filesDir, "llm").deleteRecursively() }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Color.WHITE) }

        // верхняя половина: перевёрнута на 180° для собеседника
        val micRes = resources.getIdentifier("mic", "drawable", packageName)
        micTop = MicView(this, 84, 54, micRes).apply { setOnClickListener { listen(1) } }
        topTv = TextView(this).apply {
            textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; text = "Собеседник…"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val topRow = LinearLayout(this).apply {
            gravity = Gravity.END
            addView(icon("🔊", Color.WHITE) { speak(topText, dst()) })
            addView(icon("⧉", Color.WHITE) { copy(topText) })
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(TEAL); rotation = 180f; setPadding(dp(16), dp(16), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(micTop); addView(topTv); addView(topRow)
        }

        // нижняя половина
        val tools = LinearLayout(this).apply {
            addView(icon("★", TEAL) { fav() }); addView(spacer())
            addView(icon("🔊", TEAL) { speak(botText, src()) })
            addView(icon("⧉", TEAL) { copy(botText) })
            addView(icon("⋮", Color.DKGRAY) { }.also { v -> v.setOnClickListener { menu(v) } })
        }
        botTv = TextView(this).apply {
            textSize = 20f; setTextColor(Color.BLACK); gravity = Gravity.CENTER; text = "Нажмите микрофон"
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        ttsInfo = TextView(this).apply {
            textSize = 12f; setTextColor(Color.GRAY); gravity = Gravity.CENTER; text = ""
            setPadding(dp(16), 0, dp(16), dp(4))
        }
        pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(32), 0, dp(32), dp(8)) }
        }
        micBot = MicView(this, 104, 68, micRes).apply { setOnClickListener { listen(0) } }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(circle("🕘", LIGHT, 52) { showHist(false) })
            addView(micBot)
            addView(circle("✕", Color.LTGRAY, 52) { clearAll() })
        }
        spSrc = makeSpinner(0)
        spDst = makeSpinner(1)
        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        val langRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), dp(12))
            addView(spSrc, lp())
            addView(icon("⇄", Color.DKGRAY) { swap() })
            addView(spDst, lp())
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(tools); addView(botTv); addView(ttsInfo); addView(pb); addView(bar); addView(langRow)
        }
        root.addView(top); root.addView(bottom)
        setContentView(root)
        root.post { runSetup(); autoMaintenance() }
        if (asrOk) {
            try { bindService(Intent(this, AsrService::class.java), asrConn, Context.BIND_AUTO_CREATE) } catch (e: Throwable) { }
        }
        val cf = File(filesDir, "crash.txt")
        if (cf.exists()) {
            val txt = try { cf.readText().take(1800) } catch (e: Throwable) { "" }
            cf.delete()
            root.post {
                XD(this).setTitle("Приложение закрылось из-за ошибки")
                    .setMessage(txt + "\n\nПришлите этот текст разработчику.")
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    // ---------------------------------------------------------------- распознавание речи
    private var retryLeft = 1
    private var failCount = 0
    private var useDefaultRec = false
    private var dlgSide = 0
    private var dlgA: Lang? = null
    private var dlgB: Lang? = null

    private fun newRecognizer(): SpeechRecognizer {
        if (useDefaultRec) return SpeechRecognizer.createSpeechRecognizer(this)
        val cn = ComponentName("com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        return try {
            val found = packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE).setComponent(cn), 0).isNotEmpty()
            if (found) SpeechRecognizer.createSpeechRecognizer(this, cn)
            else SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) { SpeechRecognizer.createSpeechRecognizer(this) }
    }

    private fun idle() { listeningSide = -1; micBot.text = "🎙"; micTop.text = "🎙" }

    private fun errText(c: Int) = when (c) {
        7 -> "Не расслышал. Нажмите микрофон и говорите сразу, ближе к телефону."
        6 -> "Не услышал речь. Нажмите микрофон и начните говорить."
        1, 2 -> "Нет интернета. Для работы без интернета скачайте офлайн-пакеты: ⋮ → ⚙ → Офлайн: состояние и скачивание."
        3 -> "Ошибка записи звука."
        8 -> "Распознаватель занят, повторите."
        9 -> "Нет разрешения на микрофон."
        12, 13 -> "Служба распознавания не поддерживает этот язык (код $c). Включите системное окно: ⋮ → ⚙ → Распознавание речи."
        else -> "Ошибка распознавания ($c)."
    }

    private fun listen(side: Int, retry: Boolean = false) {
        if (listeningSide == side) { if (recording) recording = false else rec?.stopListening(); return }
        if (listeningSide != -1) return
        if (!retry) { retryLeft = 1; asrNote = "" }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSide = side
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        val a = if (side == 0) src() else dst()
        val b = if (side == 0) dst() else src()
        if (useOffline()) { listenOffline(side, a, b); return }
        if (prefs.getBoolean("sys", false)) {
            dlgSide = side; dlgA = a; dlgB = b
            val di = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, a.tag)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Говорите: ${a.name}")
            try { startActivityForResult(di, 3) } catch (e: Exception) { botTv.text = "Нет системного голосового ввода." }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            botTv.text = "Нет службы распознавания речи. Установите приложение «Google»."; return
        }
        rec?.destroy()
        rec = newRecognizer().apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) { micFor(side).level((v + 2f) / 12f) }
                override fun onBufferReceived(buf: ByteArray?) {}
                override fun onEndOfSpeech() { micFor(side).complete { } }
                override fun onEvent(t: Int, p: Bundle?) {}
                override fun onPartialResults(p: Bundle?) {
                    val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                    if (side == 0) botTv.text = t else topTv.text = t
                }
                override fun onError(code: Int) {
                    idle()
                    if (code == 9) { botTv.text = errText(code); return }
                    if (code != 7 && code != 6 && asrOk && whisperReady()) {
                        botTv.text = "Переключаюсь на офлайн-распознавание…"
                        ui.postDelayed({ if (listeningSide == -1) listenOffline(side, a, b) }, 200)
                        return
                    }
                    if (code == 1 || code == 2) { botTv.text = errText(code); return }
                    if ((code == 7 || code == 6) && retryLeft > 0) {
                        retryLeft--
                        botTv.text = "Слушаю…"
                        ui.postDelayed({ if (listeningSide == -1) listen(side, true) }, 300)
                        return
                    }
                    if (code != 7 && code != 6 && !useDefaultRec) {
                        useDefaultRec = true
                        botTv.text = "Пробую другую службу распознавания…"
                        ui.postDelayed({ if (listeningSide == -1) listen(side, true) }, 300)
                        return
                    }
                    failCount++
                    if (failCount >= 2 && !prefs.getBoolean("sys", false)) {
                        prefs.edit().putBoolean("sys", true).apply()
                        botTv.text = "Встроенное распознавание не сработало ($code). Включил системное окно голосового ввода — нажмите микрофон ещё раз."
                    } else botTv.text = errText(code)
                }
                override fun onResults(r: Bundle?) {
                    idle(); failCount = 0
                    val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (t.isNullOrBlank()) { botTv.text = "Речь не распознана"; return }
                    translate(side, t, a, b)
                }
            })
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, a.tag)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        listeningSide = side
        (if (side == 0) micBot else micTop).text = "⏹"
        botTv.text = "Слушаю…"
        rec?.startListening(i)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, g: IntArray) {
        if (c == 2) { runSetup(); return }
        if (g.isNotEmpty() && g[0] == PackageManager.PERMISSION_GRANTED && pendingSide != -1) listen(pendingSide)
        pendingSide = -1
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 3) return
        val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        val a = dlgA; val b = dlgB
        if (resultCode == RESULT_OK && !t.isNullOrBlank() && a != null && b != null) translate(dlgSide, t, a, b)
        else botTv.text = "Речь не распознана. Нажмите микрофон и повторите."
    }

    // ---------------------------------------------------------------- сеть и офлайн-режим
    private fun hasNet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun useOffline() = prefs.getBoolean("offline_only", false) || !hasNet()

    // --- офлайн-перевод (Google ML Kit) ---
    private fun mlCode(l: Lang): String? = TranslateLanguage.fromLanguageTag(l.tag.substringBefore('-'))

    private fun translateMl(side: Int, text: String, a: Lang, b: Lang) {
        val sc = mlCode(a); val tc = mlCode(b)
        if (sc == null || tc == null) { botTv.text = "Этот язык не поддерживается офлайн-переводом."; return }
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(sc).setTargetLanguage(tc).build())
        t.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                t.translate(text)
                    .addOnSuccessListener { res -> show(side, text, res, a, b); speak(res, b) }
                    .addOnFailureListener { botTv.text = "Ошибка офлайн-перевода: ${it.message}" }
            }
            .addOnFailureListener {
                botTv.text = "Нет языковой модели для офлайн-перевода. Подключитесь к интернету: модели скачаются сами."
            }
    }

    private fun ensureModel(l: Lang) {
        val code = mlCode(l) ?: return
        if (code == TranslateLanguage.ENGLISH || !hasNet()) return
        val mm = RemoteModelManager.getInstance()
        val m = TranslateRemoteModel.Builder(code).build()
        mm.isModelDownloaded(m).addOnSuccessListener { ok ->
            if (!ok) {
                val k = "Офлайн-перевод: ${l.name}"
                taskStart(k)
                mm.download(m, DownloadConditions.Builder().build())
                    .addOnSuccessListener { taskDone(k, "Офлайн-перевод «${l.name}» скачан ✓") }
                    .addOnFailureListener { taskDone(k, "Не удалось скачать офлайн-перевод «${l.name}». Нужен интернет.") }
            }
        }
    }

    // --- офлайн-распознавание речи (Whisper через sherpa-onnx, в ОТДЕЛЬНОМ процессе) ---
    private val asrOk: Boolean by lazy {
        try { Class.forName("com.talk.translator.WhisperImpl", false, javaClass.classLoader); true } catch (e: Throwable) { false }
    }
    @Volatile private var recording = false
    private var asrNote = ""

    class WModel(val id: String, val title: String, val repo: String, val prefix: String, val encMb: Int, val decMb: Int)
    private val wmodels = listOf(
        WModel("tiny", "tiny — самая быстрая, качество хуже", "csukuangfj/sherpa-onnx-whisper-tiny", "tiny", 13, 90),
        WModel("base", "base — быстрая, качество среднее", "csukuangfj/sherpa-onnx-whisper-base", "base", 29, 131),
        WModel("small", "small — хорошее качество, быстро", "csukuangfj/sherpa-onnx-whisper-small", "small", 110, 260),
        WModel("medium", "medium — очень хорошее качество, медленнее", "csukuangfj/sherpa-onnx-whisper-medium", "medium", 330, 490),
        WModel("turbo", "large-v3-turbo — высокое качество, долго", "soniqo/Whisper-Large-v3-Turbo-ONNX", "turbo", 643, 344),
        WModel("large-v3", "large-v3 — максимум качества, очень долго", "csukuangfj/sherpa-onnx-whisper-large-v3", "large-v3", 767, 1010))
    private fun wmodel(id: String) = wmodels.firstOrNull { it.id == id } ?: wmodels[2]
    private fun whisperSize() = prefs.getString("whisper", "small") ?: "small"
    private fun whisperMb(id: String) = wmodel(id).encMb + wmodel(id).decMb
    private fun bigModel(id: String = whisperSize()) = wmodel(id).encMb > 500
    // у больших моделей язык определяется автоматически: так не нужно перезагружать модель при смене языка
    private fun asrLang(l: Lang, size: String = whisperSize()) = if (bigModel(size)) "" else l.tag.substringBefore('-')
    private fun whisperDir(size: String) = File(filesDir, "whisper/$size")
    private fun whisperReady(size: String = whisperSize()) = File(whisperDir(size), ".ok").exists()

    private fun fetchFile(url: String, dest: File, onPct: (Int) -> Unit) {
        if (dest.exists() && dest.length() > 0) { onPct(100); return }
        val part = File(dest.path + ".part")
        var existing = if (part.exists()) part.length() else 0L
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "TalkingTranslator")
        if (existing > 0) c.setRequestProperty("Range", "bytes=$existing-")
        val code = c.responseCode
        if (code == 416) { part.renameTo(dest); onPct(100); return }
        if (code != 200 && code != 206) throw Exception("HTTP $code (${url.substringAfterLast('/')})")
        if (code == 200) existing = 0L
        val total = existing + c.contentLengthLong
        c.inputStream.use { inp ->
            java.io.FileOutputStream(part, code == 206).use { out ->
                val buf = ByteArray(1 shl 16); var done = existing; var last = -1
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) { val pc = (done * 100 / total).toInt(); if (pc != last) { last = pc; onPct(pc) } }
                }
            }
        }
        part.renameTo(dest)
        onPct(100)
    }

    private fun downloadWhisper(size: String = whisperSize()) {
        val m = wmodel(size)
        val k = "Распознавание речи офлайн (${m.id})"
        if (tasks.containsKey(k)) return
        val need = (m.encMb + m.decMb) * 1048576L * 12 / 10
        if (filesDir.usableSpace < need) { note("Недостаточно места: нужно около ${need / 1048576} МБ свободно."); return }
        taskStart(k, 0, 7200000)
        thread {
            try {
                val dir = whisperDir(size); dir.mkdirs(); File(dir, ".ok").delete()
                val base = "https://huggingface.co/${m.repo}/resolve/main/"
                val names = listOf("${m.prefix}-encoder.int8.onnx", "${m.prefix}-decoder.int8.onnx", "${m.prefix}-tokens.txt")
                val tot = (m.encMb + m.decMb + 1).toDouble()
                val weight = doubleArrayOf(m.encMb / tot, m.decMb / tot, 1 / tot)
                val start = doubleArrayOf(0.0, weight[0], weight[0] + weight[1])
                for (idx in names.indices) {
                    fetchFile(base + names[idx], File(dir, names[idx])) { pc ->
                        val total = ((start[idx] + pc / 100.0 * weight[idx]) * 100).toInt().coerceIn(0, 99)
                        runOnUiThread { taskStart(k, total) }
                    }
                }
                File(dir, ".ok").writeText("ok")
                runOnUiThread {
                    taskDone(k, "Модель распознавания «${m.id}» скачана ✓")
                    if (size == whisperSize()) preloadAsr()
                }
            } catch (e: Throwable) {
                runOnUiThread { taskDone(k, "Загрузка прервана: ${e.message}. Нажмите «Скачать» ещё раз — она продолжится с того же места.") }
            }
        }
    }

    // --- связь с отдельным процессом распознавания (если он упадёт, приложение останется) ---
    private var asrMessenger: Messenger? = null
    private var asrReqId = 0
    private val asrCallbacks = HashMap<Int, (String, String?, Long) -> Unit>()
    private val loadedKeys = LinkedHashSet<String>()

    private val asrReply = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(m: Message) {
            val cb = asrCallbacks.remove(m.arg1) ?: return
            val d = m.data
            cb(d.getString("text") ?: "", d.getString("err"), d.getLong("ms"))
        }
    })

    private val asrConn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) { asrMessenger = Messenger(b); preloadAsr() }
        override fun onServiceDisconnected(n: ComponentName?) {
            asrMessenger = null; loadedKeys.clear()
            failPendingAsr("Процесс распознавания остановился — вероятно, не хватило памяти. Выберите модель поменьше (small).")
        }
    }

    private fun failPendingAsr(msg: String) {
        val list = ArrayList(asrCallbacks.values); asrCallbacks.clear()
        list.forEach { it("", msg, 0L) }
    }

    private fun asrSend(what: Int, data: Bundle, cb: (String, String?, Long) -> Unit) {
        val m = asrMessenger
        if (m == null) { cb("", "служба распознавания ещё не запущена, повторите через секунду", 0L); return }
        val id = ++asrReqId
        asrCallbacks[id] = cb
        val msg = Message.obtain(null, what, id, 0)
        msg.data = data; msg.replyTo = asrReply
        try { m.send(msg) } catch (e: Exception) { asrCallbacks.remove(id); cb("", e.message ?: "ошибка связи", 0L) }
    }

    private fun ensureAsr(l: Lang, cb: (String?) -> Unit) {
        val size = whisperSize()
        val lang = asrLang(l, size)
        val key = "$size:$lang"
        if (loadedKeys.contains(key)) { cb(null); return }
        val maxN = if (bigModel(size)) 1 else 2
        val b = Bundle().apply { putString("dir", whisperDir(size).absolutePath); putString("lang", lang); putInt("max", maxN) }
        asrSend(1, b) { _, err, _ ->
            if (err == null) {
                loadedKeys.removeAll { !it.startsWith("$size:") }
                while (loadedKeys.size >= maxN) loadedKeys.remove(loadedKeys.first())
                loadedKeys.add(key)
            }
            cb(err)
        }
    }

    // заранее загружаем модель в память, чтобы первая фраза не ждала загрузки
    private fun preloadAsr() {
        if (!asrOk || !whisperReady() || asrMessenger == null) return
        ensureAsr(src()) { }
        if (!bigModel()) ensureAsr(dst()) { }
    }

    private fun releaseAsr() {
        loadedKeys.clear()
        if (asrMessenger != null) asrSend(3, Bundle()) { _, _, _ -> }
    }

    private fun listenOffline(side: Int, a: Lang, b: Lang) {
        if (!asrOk) { botTv.text = "Офлайн-распознавание недоступно: сборка ${variantInfo()}. Нужен интернет."; return }
        if (!whisperReady()) {
            botTv.text = "Офлайн-распознавание ещё не скачано. Подключитесь к интернету: ⋮ → ⚙ → Модель офлайн-распознавания."
            return
        }
        listeningSide = side
        micFor(side).text = "⏹"
        botTv.text = "Слушаю… (офлайн)"
        recording = true
        ensureAsr(a) { }   // пока вы говорите, модель уже загружается
        thread {
            val sr = 16000
            val buf = FloatArray(sr * 30)
            var n = 0; var speech = false; var silentMs = 0
            var ar: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r0 = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr))
                ar = r0
                val chunk = ShortArray(sr / 10)
                r0.startRecording()
                while (recording && n + chunk.size <= buf.size) {
                    val r = r0.read(chunk, 0, chunk.size)
                    if (r <= 0) continue
                    var sum = 0.0
                    for (i in 0 until r) { val f = chunk[i] / 32768f; buf[n + i] = f; sum += (f * f).toDouble() }
                    n += r
                    val rms = Math.sqrt(sum / r)
                    val lvl = (rms * 8).toFloat()
                    runOnUiThread { micFor(side).level(lvl) }
                    if (rms > 0.012) { speech = true; silentMs = 0 }
                    else if (speech) { silentMs += 100; if (silentMs >= 1000) break }
                    else if (n > sr * 8) break
                    if (n > sr * 12) break
                }
            } catch (e: Throwable) {
                recording = false
                runOnUiThread { idle(); botTv.text = "Ошибка записи звука: ${e.message}" }
                return@thread
            } finally {
                try { ar?.stop() } catch (e: Throwable) { }
                try { ar?.release() } catch (e: Throwable) { }
            }
            recording = false
            if (!speech) { runOnUiThread { idle(); botTv.text = errText(6) }; return@thread }
            val f = File(cacheDir, "asr_in.f32")
            try {
                val bb = java.nio.ByteBuffer.allocate(n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bb.asFloatBuffer().put(buf, 0, n)
                f.writeBytes(bb.array())
            } catch (e: Throwable) {
                runOnUiThread { idle(); botTv.text = "Ошибка записи файла: ${e.message}" }
                return@thread
            }
            runOnUiThread {
                // кольцо дорисовывается — и сразу начинается распознавание и перевод
                micFor(side).complete {
                    idle()
                    botTv.text = "Распознаю…"
                    ensureAsr(a) { err ->
                        if (err != null) { botTv.text = "Ошибка загрузки модели: $err"; return@ensureAsr }
                        val bd = Bundle().apply { putString("path", f.absolutePath); putString("lang", asrLang(a)) }
                        asrSend(2, bd) { text, err2, ms ->
                            if (err2 != null) { botTv.text = "Ошибка офлайн-распознавания: $err2"; return@asrSend }
                            val t = text.trim()
                            if (t.length < 2) { botTv.text = "Речь не распознана. Нажмите микрофон и повторите."; return@asrSend }
                            asrNote = "⏱ распознавание " + String.format("%.1f", ms / 1000.0) + " с"
                            translate(side, t, a, b)
                        }
                    }
                }
            }
        }
    }

    private fun prepareOffline() {
        if (!hasNet()) { note("Нужен интернет, чтобы скачать офлайн-пакеты."); return }
        if (asrOk && !whisperReady()) downloadWhisper()
        for (l in listOf(src(), dst()).distinct()) {
            ensureModel(l)
            val v = selectedVoice(l)
            if (v != null && neural != null && !voiceReady(v)) downloadVoice(v)
        }
    }

    private fun showOffline() {
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnCompleteListener { task ->
                val codes: Set<String> = if (task.isSuccessful) task.result.map { it.language }.toSet() else emptySet()
                val sb = StringBuilder()
                sb.append("Сборка: ").append(variantInfo()).append(" (sherpa-onnx ").append(sherpaInfo()).append(")\n\n")
                sb.append("Распознавание речи (модель ${whisperSize()}): ")
                    .append(if (!asrOk) "недоступно в этой сборке" else if (whisperReady()) "✓ скачано" else "✗ не скачано")
                    .append("\n\n")
                for (l in listOf(src(), dst()).distinct()) {
                    val code = mlCode(l)
                    val tr = code == TranslateLanguage.ENGLISH || (code != null && code in codes)
                    val v = selectedVoice(l)
                    sb.append(l.name).append(":\n   перевод ").append(if (tr) "✓" else "✗")
                        .append("   голос ")
                        .append(if (v == null) "системный" else if (voiceReady(v)) "✓ ${v.title}" else "✗ ${v.title}")
                        .append("\n")
                }
                sb.append("\nСейчас: ").append(
                    if (prefs.getBoolean("offline_only", false)) "всегда офлайн"
                    else if (hasNet()) "есть интернет (без сети включится офлайн)" else "нет сети — работает офлайн")
                XD(this).setTitle("Офлайн-режим").setMessage(sb.toString())
                    .setPositiveButton("Скачать недостающее") { _, _ -> prepareOffline() }
                    .show()
            }
    }

    private fun showWhisperSize() {
        val boxes = ArrayList<CheckBox>()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(2), dp(14), dp(8)) }
        var dlg: Dialog? = null
        fun label(m: WModel): String {
            val st = if (whisperReady(m.id)) "✓ скачана" else "не скачана"
            val use = if (m.id == whisperSize()) "   ▶ используется" else ""
            return m.title + "\nоколо " + whisperMb(m.id) + " МБ · " + st + use
        }
        fun refresh() { wmodels.forEachIndexed { i, m -> boxes[i].text = label(m) } }
        for (m in wmodels) {
            val cb = CheckBox(this).apply { textSize = 14f; setPadding(dp(4), dp(8), dp(4), dp(8)) }
            boxes.add(cb); col.addView(cb)
        }
        refresh()
        fun selected() = wmodels.filterIndexed { i, _ -> boxes[i].isChecked }
        fun btn(t: String, bg: Int, onClick: () -> Unit) = Button(this).apply {
            text = t; setTextColor(Color.WHITE); textSize = 13f; isAllCaps = false
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(22).toFloat() }
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { setMargins(dp(3), dp(10), dp(3), 0) }
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Скачать", TEAL) {
                val sel = selected()
                if (sel.isEmpty()) { note("Отметьте модели галочками"); return@btn }
                if (!hasNet()) { note("Нужен интернет, чтобы скачать модель."); return@btn }
                val todo = sel.filter { !whisperReady(it.id) }
                if (todo.isEmpty()) { note("Выбранные модели уже скачаны."); return@btn }
                dlg?.dismiss()
                todo.forEach { downloadWhisper(it.id) }
            })
            addView(btn("Использовать", DARK) {
                val sel = selected()
                if (sel.size != 1) { note("Отметьте ровно одну модель."); return@btn }
                val m = sel[0]
                if (!whisperReady(m.id)) { note("Сначала скачайте модель «${m.id}»."); return@btn }
                prefs.edit().putString("whisper", m.id).apply()
                releaseAsr(); refresh(); preloadAsr()
                note("Используется модель: ${m.id}")
            })
            addView(btn("Удалить", Color.parseColor("#C62828")) {
                val sel = selected().filter { whisperDir(it.id).exists() }
                if (sel.isEmpty()) { note("Нечего удалять."); return@btn }
                releaseAsr()
                thread {
                    sel.forEach { whisperDir(it.id).deleteRecursively() }
                    runOnUiThread { refresh(); note("Удалено: " + sel.joinToString { it.id }) }
                }
            })
        }
        col.addView(row)
        dlg = XD(this).setTitle("Модель офлайн-распознавания").setView(ScrollView(this).apply { addView(col) }).show()
    }

    // ---------------------------------------------------------------- перевод (онлайн: Google → Microsoft Edge)
    private fun translate(side: Int, text: String, a: Lang, b: Lang) {
        botTv.text = "Перевожу…"
        if (useOffline()) { translateMl(side, text, a, b); return }
        thread {
            var r: String? = try { googleTranslate(text, a, b) } catch (e: Exception) { null }
            if (r.isNullOrBlank()) r = try { edgeTranslate(text, a, b) } catch (e: Exception) { null }
            val res = r
            runOnUiThread {
                if (!res.isNullOrBlank()) { show(side, text, res, a, b); speak(res, b) }
                else translateMl(side, text, a, b)
            }
        }
    }

    private fun gcode(l: Lang) = l.tag.substringBefore('-').let { if (it == "zh") "zh-CN" else it }

    private fun googleTranslate(text: String, a: Lang, b: Lang): String? {
        val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=${gcode(a)}&tl=${gcode(b)}&dt=t&q=" +
            java.net.URLEncoder.encode(text, "UTF-8")
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        if (c.responseCode != 200) return null
        val arr = JSONArray(c.inputStream.bufferedReader().readText()).getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until arr.length()) sb.append(arr.getJSONArray(i).optString(0))
        return sb.toString().trim()
    }

    private var edgeToken: String? = null
    private fun ecode(l: Lang) = l.tag.substringBefore('-').let { if (it == "zh") "zh-Hans" else it }

    private fun edgeTranslate(text: String, a: Lang, b: Lang): String? {
        if (edgeToken == null) {
            val t = URL("https://edge.microsoft.com/translate/auth").openConnection() as HttpURLConnection
            t.connectTimeout = 8000; t.readTimeout = 8000
            t.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (t.responseCode != 200) return null
            edgeToken = t.inputStream.bufferedReader().readText().trim()
        }
        val u = "https://api-edge.cognitive.microsofttranslator.com/translate?from=${ecode(a)}&to=${ecode(b)}&api-version=3.0"
        val c = URL(u).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Authorization", "Bearer $edgeToken")
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONArray().put(JSONObject().put("Text", text)).toString().toByteArray()) }
        if (c.responseCode == 401) { edgeToken = null; return null }
        if (c.responseCode != 200) return null
        return JSONArray(c.inputStream.bufferedReader().readText())
            .getJSONObject(0).getJSONArray("translations").getJSONObject(0).getString("text")
    }

    private fun show(side: Int, text: String, res: String, a: Lang, b: Lang) {
        if (side == 0) { botText = text; topText = res } else { topText = text; botText = res }
        botTv.text = botText; topTv.text = topText
        val h = loadHist()
        h.add(0, JSONObject().put("src", a.name).put("dst", b.name).put("text", text).put("tr", res)
            .put("fav", false).put("time", SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date())))
        saveHist(h)
    }

    // ---------------------------------------------------------------- озвучка
    private val neural: NeuralTts? by lazy {
        try { Class.forName("com.talk.translator.PiperImpl").getDeclaredConstructor().newInstance() as NeuralTts }
        catch (e: Throwable) { null }
    }
    private val neuralLock = Any()
    private var loadedModel = ""

    private fun voiceDir(v: Voice) = File(filesDir, "piper/" + v.model)
    private fun voiceReady(v: Voice) = File(voiceDir(v), ".ok").exists()
    private fun selectedVoice(l: Lang): Voice? {
        val key = l.tag.substringBefore('-')
        val list = voices[key] ?: return null
        val id = prefs.getString("voice_$key", list[0].id)
        return list.firstOrNull { it.id == id } ?: list[0]
    }

    private fun initTts(engine: String?) {
        ttsEngine = engine
        val cb = TextToSpeech.OnInitListener { st ->
            if (st == TextToSpeech.SUCCESS) { ttsReady = true; runSetup() }
            else if (engine != null) initTts(null)
        }
        tts = if (engine != null) TextToSpeech(this, cb, engine) else TextToSpeech(this, cb)
    }

    private fun sherpaInfo(): String =
        try { assets.open("sherpa.txt").bufferedReader().readText().trim() } catch (e: Exception) { "нет" }

    private fun variantInfo(): String = try {
        when (assets.open("variant.txt").bufferedReader().readText().trim()) {
            "full" -> "полная (нейроголоса + офлайн-распознавание)"
            "tts" -> "без офлайн-распознавания (только нейроголоса)"
            "none" -> "без sherpa-onnx (нет ни нейроголосов, ни офлайн-распознавания)"
            else -> "неизвестно"
        }
    } catch (e: Exception) { "неизвестно" }

    private fun note(msg: String) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun ttsStatus(msg: String) { runOnUiThread { ttsInfo.text = (if (asrNote.isNotEmpty()) "$asrNote · " else "") + msg } }

    private fun systemSpeak(text: String, l: Lang): Boolean {
        val t = tts
        if (t == null || !ttsReady) return false
        val r = t.setLanguage(Locale.forLanguageTag(l.tag))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) return false
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u")
        ttsStatus("🔊 Системный синтезатор")
        return true
    }

    private fun speakNeural(n: NeuralTts, v: Voice, text: String, l: Lang) {
        ttsStatus("🔊 Нейроголос «${v.title}»: готовлю звук…")
        thread {
            try {
                val sec = synchronized(neuralLock) {
                    n.stop()
                    if (loadedModel != v.model) {
                        if (!n.load(voiceDir(v).absolutePath)) throw Exception("файлы голоса не найдены")
                        loadedModel = v.model
                    }
                    n.speak(text)
                }
                if (sec <= 0f) throw Exception("голос вернул пустой звук")
                ttsStatus("🔊 Нейроголос «${v.title}» (" + String.format("%.1f", sec) + " с)")
            } catch (e: Throwable) {
                loadedModel = ""
                runOnUiThread {
                    ttsInfo.text = "🔇 Нейроголос не сработал"
                    XD(this).setTitle("Нейроголос не сработал")
                        .setMessage("${e.javaClass.simpleName}: ${e.message}\n\nПришлите этот текст разработчику. Пробую системный синтезатор.")
                        .setPositiveButton("OK", null).show()
                    if (!systemSpeak(text, l)) ttsInfo.text = "🔇 Озвучки нет: нейроголос не сработал, а у системы нет голоса"
                }
            }
        }
    }

    private fun speak(text: String, l: Lang) {
        if (text.isBlank()) return
        val n = neural
        val v = selectedVoice(l)
        val wantNeural = prefs.getString("tts", "neural") == "neural"
        if (wantNeural && n != null && v != null && voiceReady(v)) { speakNeural(n, v, text, l); return }
        if (systemSpeak(text, l)) return
        // у системного синтезатора нет голоса для языка — берём нейроголос, если он скачан
        if (n != null && v != null && voiceReady(v)) { speakNeural(n, v, text, l); return }
        val why = when {
            n == null -> "нейроголоса недоступны в этой сборке"
            v == null -> "для языка «${l.name}» нет нейроголоса, а у системы нет голоса"
            else -> "голос «${v.title}» не скачан (⋮ → Озвучка → Выбрать голос)"
        }
        ttsStatus("🔇 Нет озвучки: $why")
        note("Нет озвучки: $why")
    }

    private fun downloadVoice(v: Voice, then: (() -> Unit)? = null) {
        val k = "Голос: ${v.title}"
        if (tasks.containsKey(k)) return
        taskStart(k, 0, 1800000)
        thread {
            try {
                val arch = File(cacheDir, v.model + ".tar.bz2")
                val c = URL("https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/${v.model}.tar.bz2")
                    .openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 30000
                if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
                val total = c.contentLengthLong
                c.inputStream.use { inp ->
                    arch.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16); var done = 0L; var last = -1
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (total > 0) {
                                val p = (done * 90 / total).toInt()
                                if (p != last) { last = p; runOnUiThread { taskStart(k, p) } }
                            }
                        }
                    }
                }
                runOnUiThread { taskStart(k, 92) }
                val dir = voiceDir(v); dir.deleteRecursively(); dir.mkdirs()
                untarBz2(arch, dir); arch.delete()
                File(dir, ".ok").writeText("ok")
                runOnUiThread { taskDone(k, "Голос «${v.title}» установлен ✓ Он работает без интернета."); then?.invoke() }
            } catch (e: Throwable) {
                runOnUiThread { taskDone(k, "Не удалось скачать голос «${v.title}»: ${e.message}") }
            }
        }
    }

    private fun untarBz2(src: File, dest: File) {
        org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
            org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(src.inputStream().buffered())
        ).use { tis ->
            var e = tis.nextTarEntry
            while (e != null) {
                val f = File(dest, e.name)
                if (!f.canonicalPath.startsWith(dest.canonicalPath)) throw Exception("bad archive")
                if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { tis.copyTo(it) } }
                e = tis.nextTarEntry
            }
        }
    }

    private fun sample(l: Lang) { speak(sampleText[l.tag.substringBefore('-')] ?: "Test", l) }

    private fun sampleCurrent() {
        val cands = listOf(dst(), src()).distinct().filter { selectedVoice(it) != null }
        val l = cands.firstOrNull { c -> selectedVoice(c)?.let { voiceReady(it) } == true } ?: cands.firstOrNull()
        if (l == null) { note("Для выбранных языков нет нейросетевых голосов. Выберите голос: ⋮ → Озвучка → Выбрать голос."); return }
        sample(l)
    }

    private fun showDiag() {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val vol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        val mx = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val ready = voices.values.flatten().filter { voiceReady(it) }.joinToString { it.title }
        val msg = "Сборка: " + variantInfo() + "\n" +
            "sherpa-onnx: " + sherpaInfo() + "\n" +
            "Нейроголоса в этой сборке: " + (if (neural != null) "да" else "НЕТ") + "\n" +
            "Тип озвучки: " + (if (prefs.getString("tts", "neural") == "neural") "нейросетевой" else "системный") + "\n" +
            "Скачанные голоса: " + (if (ready.isEmpty()) "нет" else ready) + "\n" +
            "Системный синтезатор: " + (if (ttsReady) "готов" else "не готов") + (ttsEngine?.let { " ($it)" } ?: " (по умолчанию)") + "\n" +
            "Громкость мультимедиа: $vol из $mx" + (if (vol == 0) " — ВЫКЛЮЧЕНА!" else "")
        XD(this).setTitle("Проверка озвучки").setMessage(msg).setPositiveButton("OK", null).show()
    }

    private fun showVoiceDialog() {
        val neuralOn = prefs.getString("tts", "neural") == "neural"
        val items = arrayOf(
            "Тип озвучки: " + if (neuralOn) "НЕЙРОСЕТЕВОЙ ГОЛОС, офлайн (переключить на системный)" else "СИСТЕМНЫЙ (переключить на нейросетевой)",
            "Выбрать голос…",
            "Прослушать текущий голос",
            "Проверка озвучки (диагностика)")
        XD(this)
            .setTitle("Озвучка" + if (neural == null) " (нейроголоса недоступны в этой сборке)" else "")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> { prefs.edit().putString("tts", if (neuralOn) "system" else "neural").apply()
                           Toast.makeText(this, if (neuralOn) "Системная озвучка" else "Нейросетевой голос", Toast.LENGTH_SHORT).show()
                           wizardSeen.clear(); runSetup() }
                    1 -> pickVoiceLang()
                    2 -> sampleCurrent()
                    3 -> showDiag()
                }
            }.show()
    }

    private fun pickVoiceLang() {
        val ls = langs.filter { voices.containsKey(it.tag.substringBefore('-')) }
        val labels = ls.map { it.name + " — " + (selectedVoice(it)?.title ?: "") }.toTypedArray()
        XD(this).setTitle("Язык озвучки").setItems(labels) { _, i -> showVoices(ls[i]) }.show()
    }

    private fun showVoices(l: Lang) {
        val key = l.tag.substringBefore('-')
        val list = voices[key] ?: return
        val cur = list.indexOf(selectedVoice(l))
        val labels = list.map { it.title + if (voiceReady(it)) "   ✓ скачан" else "   — скачать (~70 МБ)" }.toTypedArray()
        XD(this).setTitle("Голос: ${l.name}")
            .setSingleChoiceItems(labels, cur) { d, i ->
                val v = list[i]
                prefs.edit().putString("voice_$key", v.id).putString("tts", "neural").apply()
                d.dismiss()
                if (voiceReady(v)) sample(l) else downloadVoice(v) { sample(l) }
            }.show()
    }

    // ---------------------------------------------------------------- мастер настройки
    private val wizardSeen = HashSet<String>()
    private var dialogOpen = false
    private var resumeWizard = false

    private fun installed(pkg: String) =
        try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }

    private fun openPlay(pkg: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))) }
        catch (e: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
        }
    }

    private fun ask(key: String, title: String, msg: String, yes: String, action: () -> Unit): Boolean {
        if (dialogOpen) return true
        if (!wizardSeen.add(key)) return false
        dialogOpen = true
        var answered = false
        XD(this).setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ ->
                answered = true; dialogOpen = false; resumeWizard = true
                try { action() } catch (e: Exception) { resumeWizard = false; runSetup() }
            }
            .setNegativeButton("Позже") { _, _ -> }
            .setOnDismissListener { if (!answered) { dialogOpen = false; runSetup() } }
            .show()
        return true
    }

    private fun runSetup() {
        if (dialogOpen) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            && wizardSeen.add("mic")) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!installed(GOOGLE) && ask("g", "Нужно приложение Google",
                "Для распознавания речи нужно приложение «Google». Открыть Google Play? Останется нажать «Установить».",
                "Да, открыть") { openPlay(GOOGLE) }) return
        if (asrOk && !whisperReady() && hasNet() && ask("off", "Офлайн-режим",
                "Скачать распознавание речи для работы без интернета (модель ${whisperSize()}, около ${whisperMb(whisperSize())} МБ, лучше по Wi-Fi)? Перевод и голоса для выбранных языков скачаются сами.",
                "Да, скачать") { prepareOffline() }) return
        val neuralOn = prefs.getString("tts", "neural") == "neural" && neural != null
        if (neuralOn) {
            for (l in listOf(src(), dst()).distinct()) {
                val v = selectedVoice(l) ?: continue
                if (!voiceReady(v) && ask("pv:" + v.id, "Нейросетевой голос",
                        "Скачать голос «${v.title}» для языка «${l.name}» (около 70 МБ)? Он работает без интернета.",
                        "Да, скачать") { downloadVoice(v) }) return
            }
        } else {
            if (!installed(GTTS) && ask("t", "Голоса Google",
                    "Для озвучки нужны «Службы речи от Google». Открыть Google Play? Останется нажать «Установить».",
                    "Да, открыть") { openPlay(GTTS) }) return
            if (ttsReady) {
                val miss = listOf(src(), dst()).filter {
                    tts?.isLanguageAvailable(Locale.forLanguageTag(it.tag)) == TextToSpeech.LANG_MISSING_DATA
                }
                if (miss.isNotEmpty() && ask("v:" + miss.joinToString { it.tag }, "Голоса для озвучки",
                        "Нужно скачать голоса: ${miss.joinToString { it.name }}. Открыть список голосов? Нажмите на язык и значок загрузки.",
                        "Да, открыть") { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) }) return
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val rw = resumeWizard; resumeWizard = false
        pendingApk?.let { f ->
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) { pendingApk = null; installApk(f) }
        }
        if (ttsEngine != GTTS && ttsRetry < 3 && installed(GTTS)) {
            ttsRetry++; ttsReady = false; tts?.shutdown(); initTts(GTTS); return
        }
        if (rw) runSetup()
    }

    // ---------------------------------------------------------------- индикатор загрузок
    private val tasks = LinkedHashMap<String, Int>()
    private var totalTasks = 0
    private var doneTasks = 0
    private var startMs = 0L
    private var ticking = false
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (tasks.isNotEmpty()) { showTasks(); ui.postDelayed(this, 1000) } else ticking = false
        }
    }

    private fun taskStart(key: String, pct: Int = -1, timeoutMs: Long = 180000) {
        if (!tasks.containsKey(key)) {
            if (tasks.isEmpty()) { totalTasks = 0; doneTasks = 0; startMs = System.currentTimeMillis() }
            totalTasks++
            ui.postDelayed({
                if (tasks.containsKey(key)) taskDone(key, "$key: загрузка идёт в фоне.")
            }, timeoutMs)
        }
        tasks[key] = pct
        showTasks()
        if (!ticking) { ticking = true; ui.postDelayed(tick, 1000) }
    }

    private fun taskDone(key: String, msg: String) {
        if (tasks.remove(key) != null) doneTasks++
        if (tasks.isEmpty()) { pb.visibility = View.GONE; botTv.text = msg } else showTasks()
    }

    private fun showTasks() {
        val sec = ((System.currentTimeMillis() - startMs) / 1000).toInt()
        val lines = tasks.entries.joinToString("\n") { it.key + if (it.value >= 0) " — ${it.value}%" else "…" }
        botTv.text = lines + "\n\nЗагружено $doneTasks из $totalTasks · прошло %d:%02d\nПодождите, пожалуйста".format(sec / 60, sec % 60)
        pb.visibility = View.VISIBLE
        val partial = tasks.values.filter { it >= 0 }.sum() / 100.0
        if (totalTasks <= 1 && partial == 0.0) pb.isIndeterminate = true
        else {
            pb.isIndeterminate = false
            pb.progress = (((doneTasks + partial) / totalTasks) * 100).toInt().coerceIn(0, 100)
        }
    }

    // ---------------------------------------------------------------- обновление приложения
    private var pendingApk: File? = null

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val conf = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    conf?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it) }
                }
                PackageInstaller.STATUS_SUCCESS -> botTv.text = "Обновление установлено ✓"
                else -> botTv.text = "Не удалось установить обновление: " +
                    i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) +
                    ". Если это ошибка подписи — удалите старую версию и поставьте новую вручную."
            }
        }
    }

    private fun autoMaintenance() { if (prefs.getBoolean("auto", true)) checkUpdate(true) }

    private fun checkUpdate(silent: Boolean) {
        if (!silent) botTv.text = "Проверяю обновления…"
        thread {
            try {
                val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "TalkingTranslator")
                c.connectTimeout = 10000; c.readTimeout = 10000
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                val remote = j.getString("tag_name").substringAfterLast('-').toIntOrNull() ?: 0
                var url = ""
                val assets = j.getJSONArray("assets")
                for (k in 0 until assets.length()) {
                    val a = assets.getJSONObject(k)
                    if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
                }
                runOnUiThread {
                    if (remote > BuildConfig.VERSION_CODE && url.isNotEmpty()) askUpdate(remote, url)
                    else if (!silent) botTv.text = "У вас последняя версия (${BuildConfig.VERSION_CODE}) ✓"
                }
            } catch (e: Exception) {
                if (!silent) runOnUiThread { botTv.text = "Не удалось проверить обновления. Нужен интернет." }
            }
        }
    }

    private fun askUpdate(remote: Int, url: String) {
        XD(this).setTitle("Доступно обновление")
            .setMessage("Новая версия $remote (у вас ${BuildConfig.VERSION_CODE}). Скачать и установить?")
            .setPositiveButton("Да, обновить") { _, _ -> downloadApk(url) }
            .setNegativeButton("Позже", null).show()
    }

    private fun downloadApk(url: String) {
        taskStart("Обновление приложения", 0, 600000)
        thread {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                val total = c.contentLengthLong
                val f = File(cacheDir, "update.apk")
                c.inputStream.use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(65536); var done = 0L; var last = -1
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                if (p != last) { last = p; runOnUiThread { taskStart("Обновление приложения", p, 600000) } }
                            }
                        }
                    }
                }
                runOnUiThread { taskDone("Обновление приложения", "Устанавливаю обновление…"); installApk(f) }
            } catch (e: Exception) {
                runOnUiThread { taskDone("Обновление приложения", "Ошибка загрузки обновления: ${e.message}") }
            }
        }
    }

    private fun installApk(f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            pendingApk = f
            botTv.text = "Разрешите приложению устанавливать обновления и вернитесь назад."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        try {
            val pi = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = pi.createSession(params)
            pi.openSession(id).use { sess ->
                f.inputStream().use { inp ->
                    sess.openWrite("app.apk", 0, f.length()).use { out -> inp.copyTo(out); sess.fsync(out) }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pend = PendingIntent.getBroadcast(this, id, Intent(ACTION_INSTALL).setPackage(packageName), flags)
                sess.commit(pend.intentSender)
            }
            botTv.text = "Устанавливаю обновление…"
        } catch (e: Exception) { botTv.text = "Ошибка установки: ${e.message}" }
    }

    // ---------------------------------------------------------------- меню, настройки, история
    private fun menu(anchor: View) {
        val items = arrayOf("⚙ Настройки и обновления", "Озвучка (голоса)", "История", "Избранное",
            "Офлайн: состояние и скачивание", "Мастер настройки")
        XD(this).setTitle("Меню").setItems(items) { _, i ->
            when (i) {
                0 -> showSettings()
                1 -> showVoiceDialog()
                2 -> showHist(false)
                3 -> showHist(true)
                4 -> showOffline()
                5 -> { wizardSeen.clear(); runSetup() }
            }
        }.show()
    }

    private fun showSettings() {
        val auto = prefs.getBoolean("auto", true)
        val tt = if (prefs.getString("tts", "neural") == "neural") "нейросетевой" else "системный"
        val items = arrayOf(
            "Обновить приложение (версия ${BuildConfig.VERSION_CODE})",
            "Озвучка: $tt, голоса",
            "Офлайн: состояние и скачивание",
            "Всегда офлайн (без интернета): " + if (prefs.getBoolean("offline_only", false)) "ВКЛ" else "ВЫКЛ",
            "Модель офлайн-распознавания: ${whisperSize()}",
            "Автообновление при запуске: " + if (auto) "ВКЛ" else "ВЫКЛ",
            "Распознавание речи онлайн: " + if (prefs.getBoolean("sys", false)) "СИСТЕМНОЕ ОКНО (переключить на встроенное)" else "ВСТРОЕННОЕ (переключить на системное окно)",
            "Мастер настройки (Google, голоса)")
        XD(this).setTitle("Настройки").setItems(items) { _, i ->
            when (i) {
                0 -> checkUpdate(false)
                1 -> showVoiceDialog()
                2 -> showOffline()
                3 -> { val v = !prefs.getBoolean("offline_only", false); prefs.edit().putBoolean("offline_only", v).apply()
                       Toast.makeText(this, if (v) "Всегда офлайн: включено" else "Офлайн только без сети", Toast.LENGTH_SHORT).show() }
                4 -> showWhisperSize()
                5 -> { prefs.edit().putBoolean("auto", !auto).apply()
                       Toast.makeText(this, if (!auto) "Автообновление включено" else "Автообновление выключено", Toast.LENGTH_SHORT).show() }
                6 -> { val v = !prefs.getBoolean("sys", false); prefs.edit().putBoolean("sys", v).apply(); failCount = 0
                       Toast.makeText(this, if (v) "Системное окно голосового ввода" else "Встроенное распознавание", Toast.LENGTH_SHORT).show() }
                7 -> { wizardSeen.clear(); runSetup() }
            }
        }.show()
    }

    private fun loadHist(): MutableList<JSONObject> {
        val arr = JSONArray(prefs.getString("h", "[]"))
        return MutableList(arr.length()) { arr.getJSONObject(it) }
    }

    private fun saveHist(l: List<JSONObject>) { prefs.edit().putString("h", JSONArray(l).toString()).apply() }

    private fun fav() {
        val h = loadHist(); if (h.isEmpty()) return
        val f = !h[0].optBoolean("fav"); h[0].put("fav", f); saveHist(h)
        Toast.makeText(this, if (f) "★ В избранном" else "Убрано из избранного", Toast.LENGTH_SHORT).show()
    }

    private fun showHist(onlyFav: Boolean) {
        val items = loadHist().filter { !onlyFav || it.optBoolean("fav") }
        if (items.isEmpty()) { Toast.makeText(this, "Пусто", Toast.LENGTH_SHORT).show(); return }
        val labels = items.map { (if (it.optBoolean("fav")) "★ " else "") + it.getString("time") + "\n" + it.getString("text") + "  →  " + it.getString("tr") }
        XD(this).setTitle(if (onlyFav) "Избранное" else "История")
            .setItems(labels.toTypedArray()) { _, i ->
                val h = items[i]
                spSrc.setSelection(langs.indexOfFirst { it.name == h.getString("src") })
                spDst.setSelection(langs.indexOfFirst { it.name == h.getString("dst") })
                botText = h.getString("text"); topText = h.getString("tr")
                botTv.text = botText; topTv.text = topText
            }.show()
    }

    private fun swap() {
        val a = spSrc.selectedItemPosition; spSrc.setSelection(spDst.selectedItemPosition); spDst.setSelection(a)
    }

    private fun clearAll() { topText = ""; botText = ""; topTv.text = "Собеседник…"; botTv.text = "Нажмите микрофон" }

    private fun copy(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", s))
        Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        try { unregisterReceiver(installReceiver) } catch (e: Exception) { }
        try { neural?.release() } catch (e: Throwable) { }
        try { unbindService(asrConn) } catch (e: Throwable) { }
        rec?.destroy(); tts?.shutdown()
        super.onDestroy()
    }
}


/** Окно с крестиком ✕ в правом верхнем углу (замена AlertDialog). */
class XD(private val ctx: Activity) {
    private var title = ""
    private var message: CharSequence? = null
    private var items: Array<String>? = null
    private var itemClick: ((DialogInterface, Int) -> Unit)? = null
    private var checked = -1
    private var pos: Pair<String, ((DialogInterface, Int) -> Unit)?>? = null
    private var neg: Pair<String, ((DialogInterface, Int) -> Unit)?>? = null
    private var body: View? = null
    private var onDismiss: (() -> Unit)? = null

    fun setTitle(t: CharSequence) = apply { title = t.toString() }
    fun setMessage(m: CharSequence) = apply { message = m }
    fun setCancelable(b: Boolean) = apply { }
    fun setView(v: View) = apply { body = v }
    fun setItems(arr: Array<String>, l: (DialogInterface, Int) -> Unit) = apply { items = arr; itemClick = l; checked = -1 }
    fun setSingleChoiceItems(arr: Array<String>, c: Int, l: (DialogInterface, Int) -> Unit) = apply { items = arr; itemClick = l; checked = maxOf(c, 0) }
    fun setPositiveButton(t: String, l: ((DialogInterface, Int) -> Unit)?) = apply { pos = Pair(t, l) }
    fun setNegativeButton(t: String, l: ((DialogInterface, Int) -> Unit)?) = apply { neg = Pair(t, l) }
    fun setOnDismissListener(l: () -> Unit) = apply { onDismiss = l }

    fun show(): Dialog {
        val d = Dialog(ctx)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dens = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * dens).toInt()
        val its = items
        val single = checked >= 0
        val tall = (its != null && its.size > 5) || (message?.length ?: 0) > 260 || body != null
        val bodyLp = if (tall) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(16).toFloat() }
        }
        val head = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(6), dp(6), dp(2))
            addView(TextView(ctx).apply {
                text = title; textSize = 18f; setTextColor(Color.BLACK); typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(ctx).apply {
                text = "✕"; textSize = 26f; setTextColor(Color.DKGRAY)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener { d.dismiss() }
            })
        }
        root.addView(head)
        val m = message
        if (m != null) {
            root.addView(ScrollView(ctx).apply {
                addView(TextView(ctx).apply { text = m; textSize = 15f; setTextColor(Color.BLACK); setPadding(dp(20), dp(8), dp(20), dp(12)) })
            }, bodyLp)
        }
        if (its != null) {
            val lv = ListView(ctx)
            lv.adapter = ArrayAdapter(ctx, if (single) android.R.layout.simple_list_item_single_choice else android.R.layout.simple_list_item_1, its)
            if (single) { lv.choiceMode = ListView.CHOICE_MODE_SINGLE; lv.setItemChecked(checked, true) }
            lv.setOnItemClickListener { _, _, i, _ ->
                itemClick?.invoke(d, i)
                if (!single) d.dismiss()
            }
            root.addView(lv, bodyLp)
        }
        body?.let { root.addView(it, bodyLp) }
        if (pos != null || neg != null) {
            val row = LinearLayout(ctx).apply { gravity = Gravity.END; setPadding(dp(8), dp(4), dp(12), dp(10)) }
            fun btn(t: String, onClick: () -> Unit) = TextView(ctx).apply {
                text = t; textSize = 15f; setTextColor(Color.parseColor("#009688")); typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(dp(16), dp(10), dp(16), dp(10)); setOnClickListener { onClick() }
            }
            neg?.let { n -> row.addView(btn(n.first) { n.second?.invoke(d, -2); d.dismiss() }) }
            pos?.let { p -> row.addView(btn(p.first) { p.second?.invoke(d, -1); d.dismiss() }) }
            root.addView(row)
        }
        d.setContentView(root)
        d.setOnDismissListener { onDismiss?.invoke() }
        d.show()
        val dm = ctx.resources.displayMetrics
        d.window?.setLayout((dm.widthPixels * 0.92).toInt(),
            if (tall) (dm.heightPixels * 0.8).toInt() else ViewGroup.LayoutParams.WRAP_CONTENT)
        d.window?.setBackgroundDrawableResource(android.R.color.transparent)
        return d
    }
}

/** Кольцо вокруг микрофона: рисуется зелёная дуга, пока идёт запись; пульсирует от громкости голоса. */
class RingView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5 * d; color = Color.parseColor("#33009688")
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 6 * d; color = Color.parseColor("#00C853"); strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * d; color = Color.parseColor("#6600C853")
    }
    private var active = false
    private var progress = 0f
    private var level = 0f
    private var anim: ValueAnimator? = null

    fun begin(durationMs: Long) {
        anim?.cancel()
        active = true; progress = 0f; level = 0f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs; interpolator = LinearInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    fun complete(onDone: () -> Unit) {
        if (!active) { onDone(); return }
        val from = progress
        anim?.cancel()
        anim = ValueAnimator.ofFloat(from, 1f).apply {
            duration = 250
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { onDone() }
            })
            start()
        }
    }

    fun end() { anim?.cancel(); anim = null; active = false; progress = 0f; level = 0f; invalidate() }

    fun setLevel(l: Float) { level = l.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(c: Canvas) {
        if (!active) return
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) / 2f - 8 * d
        if (r <= 0f) return
        c.drawCircle(w / 2, h / 2, r, track)
        c.drawCircle(w / 2, h / 2, r + 2 * d + level * 6 * d, glow)
        c.drawArc(RectF(w / 2 - r, h / 2 - r, w / 2 + r, h / 2 + r), -90f, 360f * progress, false, arc)
    }
}

/** Кнопка-микрофон: картинка + кольцо визуализации. Совместима с присвоением text = "⏹" / "🎙". */
class MicView(ctx: Context, sizeDp: Int, imgDp: Int, imgRes: Int) : FrameLayout(ctx) {
    private val dens = ctx.resources.displayMetrics.density
    private val ring = RingView(ctx)
    var text: CharSequence = "🎙"
        set(v) { field = v; if (v.toString() == "⏹") ring.begin(12000) else ring.end() }

    init {
        val s = (sizeDp * dens).toInt()
        layoutParams = LinearLayout.LayoutParams(s, s).apply { val m = (8 * dens).toInt(); setMargins(m, m, m, m) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke((2 * dens).toInt(), Color.parseColor("#B2DFDB"))
        }
        addView(ring, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val isz = (imgDp * dens).toInt()
        val iv: View = if (imgRes != 0) ImageView(ctx).apply {
            setImageResource(imgRes); scaleType = ImageView.ScaleType.FIT_CENTER
        } else TextView(ctx).apply { setText("🎙"); textSize = 28f; gravity = Gravity.CENTER }
        addView(iv, FrameLayout.LayoutParams(isz, isz, Gravity.CENTER))
    }

    fun level(l: Float) = ring.setLevel(l)
    fun complete(onDone: () -> Unit) = ring.complete(onDone)
}
