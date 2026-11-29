package com.example.streetpay.tts

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.data.TransactionEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * One app-wide TextToSpeech engine, created on first use.
 *
 * - Requests made before the engine is ready are queued and spoken once it is.
 * - Automatic announcements of the same transaction within [DEDUPE_MS] are dropped, so the
 *   receiver and the in-app observer can't make it speak twice.
 * - "Interrupt" setting: a new payment either waits its turn (QUEUE_ADD) or cuts off the
 *   current announcement (QUEUE_FLUSH).
 * - If the chosen language is missing it falls back to the phone's language, then English.
 */
object TransactionAnnouncer {
    private const val TAG = "TransactionAnnouncer"
    private const val DEDUPE_MS = 15_000L

    const val KEY_AUTO = "tts_auto_announce"
    const val KEY_RATE = "tts_rate"
    const val KEY_LANGUAGE = "tts_language"
    const val KEY_INTERRUPT = "tts_interrupt"

    enum class Status { NOT_STARTED, STARTING, READY, UNAVAILABLE }

    private val _status = MutableStateFlow(Status.NOT_STARTED)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Languages offered in Settings (English variants, plus Akan/Twi if the engine has them). */
    private val _languages = MutableStateFlow<List<Locale>>(emptyList())
    val languages: StateFlow<List<Locale>> = _languages.asStateFlow()

    /** Set when the chosen language couldn't be used and a fallback was spoken instead. */
    private val _languageFallback = MutableStateFlow<Locale?>(null)
    val languageFallback: StateFlow<Locale?> = _languageFallback.asStateFlow()

    private var tts: TextToSpeech? = null
    private val pending = mutableListOf<Pair<String, Boolean>>() // text, flush
    private val recentlySpoken = LinkedHashMap<String, Long>()
    private var utteranceCounter = 0L

    /** Starts the engine early (e.g. when Settings opens) so the language list is available. */
    @Synchronized
    fun warmUp(context: Context) {
        ensureEngine(context.applicationContext)
    }

    fun isAutoAnnounceEnabled(context: Context): Boolean =
        AppPrefs.prefs(context).getBoolean(KEY_AUTO, false)

    /** Automatic announcement of a newly arrived transaction (respects the setting and dedupe). */
    fun announceNew(context: Context, tx: TransactionEntity) {
        if (!isAutoAnnounceEnabled(context)) return
        if (!claim(tx.transactionId)) return
        val interrupt = AppPrefs.prefs(context).getBoolean(KEY_INTERRUPT, false)
        speak(context, AnnouncementText.forTransaction(tx), flush = interrupt)
    }

    /** Manual announcement (triple-tap): always speaks, cutting off anything playing. */
    fun announceNow(context: Context, tx: TransactionEntity) {
        speak(context, AnnouncementText.forTransaction(tx), flush = true)
    }

    fun speakTest(context: Context) {
        speak(context, "Received 50 cedis from Kofi Mensah, MTN.", flush = true)
    }

    /** Reads any text aloud (lessons, shared warnings), cutting off what's playing. */
    fun speakText(context: Context, text: String) {
        if (text.isNotBlank()) speak(context, text.take(3_900), flush = true)
    }

    fun stop() {
        synchronized(this) { pending.clear() }
        tts?.stop()
    }

    @Synchronized
    internal fun claim(key: String, now: Long = SystemClock.elapsedRealtime()): Boolean {
        recentlySpoken.entries.removeAll { now - it.value > DEDUPE_MS }
        if (recentlySpoken.containsKey(key)) return false
        recentlySpoken[key] = now
        return true
    }

    @Synchronized
    private fun speak(context: Context, text: String, flush: Boolean) {
        val appContext = context.applicationContext
        when (_status.value) {
            Status.UNAVAILABLE -> {
                Log.w(TAG, "Text-to-speech unavailable; skipping announcement")
                // Try again: the user may have installed or enabled a voice engine since.
                runCatching { tts?.shutdown() }
                tts = null
                _status.value = Status.NOT_STARTED
                if (flush) pending.clear()
                pending += text to flush
                ensureEngine(appContext)
            }
            Status.READY -> speakNow(appContext, text, flush)
            else -> {
                if (flush) pending.clear()
                pending += text to flush
                ensureEngine(appContext)
            }
        }
    }

    private fun ensureEngine(appContext: Context) {
        if (tts != null) return
        _status.value = Status.STARTING
        tts = try {
            TextToSpeech(appContext) { result -> onInit(appContext, result) }
        } catch (e: Exception) {
            Log.e(TAG, "Could not create TextToSpeech", e)
            _status.value = Status.UNAVAILABLE
            null
        }
    }

    @Synchronized
    private fun onInit(appContext: Context, result: Int) {
        val engine = tts
        if (result != TextToSpeech.SUCCESS || engine == null) {
            Log.w(TAG, "TextToSpeech init failed: $result")
            _status.value = Status.UNAVAILABLE
            pending.clear()
            return
        }
        _status.value = Status.READY
        _languages.value = offeredLanguages(engine)
        val queued = pending.toList()
        pending.clear()
        queued.forEach { (text, flush) -> speakNow(appContext, text, flush) }
    }

    private fun speakNow(appContext: Context, text: String, flush: Boolean) {
        val engine = tts ?: return
        val prefs = AppPrefs.prefs(appContext)
        engine.setSpeechRate(prefs.getFloat(KEY_RATE, 1.0f).coerceIn(0.5f, 2.0f))
        applyLanguage(engine, prefs.getString(KEY_LANGUAGE, null))
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val result = engine.speak(Pronunciation.forSpeech(text), mode, null, "streetpay-${utteranceCounter++}")
        if (result != TextToSpeech.SUCCESS) Log.w(TAG, "speak() returned $result")
    }

    private fun applyLanguage(engine: TextToSpeech, tag: String?) {
        val wanted = tag?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        val candidates = listOf(wanted, Locale.getDefault(), Locale.UK, Locale.US).distinct()
        for (locale in candidates) {
            if (isUsable(engine.setLanguage(locale))) {
                _languageFallback.value = if (tag != null && locale != wanted) locale else null
                return
            }
        }
        _languageFallback.value = null // keep the engine's own default
    }

    private fun isUsable(result: Int) =
        result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED

    private fun offeredLanguages(engine: TextToSpeech): List<Locale> {
        val available = runCatching { engine.availableLanguages?.toList() }.getOrNull().orEmpty()
        val english = available.filter { it.language == "en" }
            .sortedWith(compareBy({ it.country != "GH" }, { it.country != "GB" }, { it.displayName }))
        // Twi is part of Akan (ISO 639: "ak"; some engines use "tw").
        val akan = available.filter { it.language == "ak" || it.language == "tw" }
        return (akan + english).distinct()
    }
}
