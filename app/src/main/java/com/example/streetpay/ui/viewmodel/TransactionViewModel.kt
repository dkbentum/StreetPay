package com.example.streetpay.ui.viewmodel

import android.app.Application
import android.content.Context
import android.media.RingtoneManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.server.DashboardSessions
import com.example.streetpay.server.StreetPayServerService
import com.example.streetpay.tts.TransactionAnnouncer
import com.example.streetpay.data.TransactionEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.*

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getDatabase(application)
    private val dao = db.transactionDao()
    private val prefs = application.getSharedPreferences(AppPrefs.NAME, Context.MODE_PRIVATE)

    private val _appMode: MutableStateFlow<AppMode> = MutableStateFlow(AppPrefs.appMode(application))
    val appMode: StateFlow<AppMode> = _appMode.asStateFlow()

    private val _serverPort: MutableStateFlow<Int> = MutableStateFlow(AppPrefs.serverPort(application))
    val serverPort: StateFlow<Int> = _serverPort.asStateFlow()

    // ---- Voice announcements ----
    private val _autoAnnounce = MutableStateFlow(prefs.getBoolean(TransactionAnnouncer.KEY_AUTO, false))
    val autoAnnounce: StateFlow<Boolean> = _autoAnnounce.asStateFlow()

    private val _speechRate = MutableStateFlow(prefs.getFloat(TransactionAnnouncer.KEY_RATE, 1.0f))
    val speechRate: StateFlow<Float> = _speechRate.asStateFlow()

    /** BCP-47 tag, or null for the phone's language. */
    private val _speechLanguage = MutableStateFlow(prefs.getString(TransactionAnnouncer.KEY_LANGUAGE, null))
    val speechLanguage: StateFlow<String?> = _speechLanguage.asStateFlow()

    private val _interruptSpeech = MutableStateFlow(prefs.getBoolean(TransactionAnnouncer.KEY_INTERRUPT, false))
    val interruptSpeech: StateFlow<Boolean> = _interruptSpeech.asStateFlow()

    fun setAutoAnnounce(enabled: Boolean) {
        _autoAnnounce.value = enabled
        prefs.edit().putBoolean(TransactionAnnouncer.KEY_AUTO, enabled).apply()
        if (!enabled) TransactionAnnouncer.stop()
    }

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 2.0f)
        _speechRate.value = clamped
        prefs.edit().putFloat(TransactionAnnouncer.KEY_RATE, clamped).apply()
    }

    fun setSpeechLanguage(tag: String?) {
        _speechLanguage.value = tag
        prefs.edit().putString(TransactionAnnouncer.KEY_LANGUAGE, tag).apply()
    }

    fun setInterruptSpeech(enabled: Boolean) {
        _interruptSpeech.value = enabled
        prefs.edit().putBoolean(TransactionAnnouncer.KEY_INTERRUPT, enabled).apply()
    }

    /** Triple-tap on a card. */
    fun speak(transaction: TransactionEntity) {
        TransactionAnnouncer.announceNow(getApplication(), transaction)
    }

    /** Live status of the Server-mode web dashboard (running, URL, error). */
    val serverState: StateFlow<StreetPayServerService.State> = StreetPayServerService.state

    private val _selectedTransactionId = MutableStateFlow<String?>(null)
    val selectedTransactionId = _selectedTransactionId.asStateFlow()

    private val _selectedDate = MutableStateFlow(Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis)
    val selectedDate = _selectedDate.asStateFlow()

    private val _selectedNetworks = MutableStateFlow(setOf("MTN", "Telecel", "AirtelTigo"))
    val selectedNetworks = _selectedNetworks.asStateFlow()

    private val _isGestureEnabled = MutableStateFlow(prefs.getBoolean("gesture_enabled", true))
    val isGestureEnabled = _isGestureEnabled.asStateFlow()

    private val _isSoundEnabled = MutableStateFlow(prefs.getBoolean("sound_enabled", true))
    val isSoundEnabled = _isSoundEnabled.asStateFlow()

    private val _isWakeUpEnabled = MutableStateFlow(prefs.getBoolean("wake_up_enabled", true))
    val isWakeUpEnabled = _isWakeUpEnabled.asStateFlow()

    private val _isShowOverLockScreenEnabled = MutableStateFlow(prefs.getBoolean("show_over_lock_screen", true))
    val isShowOverLockScreenEnabled = _isShowOverLockScreenEnabled.asStateFlow()

    private val _isKeepScreenOnEnabled = MutableStateFlow(prefs.getBoolean("keep_screen_on", true))
    val isKeepScreenOnEnabled = _isKeepScreenOnEnabled.asStateFlow()

    private val _notificationSoundUri = MutableStateFlow(prefs.getString("sound_uri", null))
    val notificationSoundUri = _notificationSoundUri.asStateFlow()

    val notificationSoundName = _notificationSoundUri.map { uriString ->
        if (uriString == null) "Default"
        else {
            try {
                val ringtone = RingtoneManager.getRingtone(application, android.net.Uri.parse(uriString))
                ringtone.getTitle(application) ?: "Unknown"
            } catch (e: Exception) {
                "Default"
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), "Default")

    private val _toastMessage = MutableSharedFlow<String>()
    val toastMessage = _toastMessage.asSharedFlow()

    val transactions = combine(_selectedDate, _selectedNetworks) { dateMillis, networks ->
        dateMillis to networks
    }.flatMapLatest { (dateMillis, networks) ->
        val calendar = Calendar.getInstance().apply { timeInMillis = dateMillis }
        val startOfDay = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_YEAR, 1)
        val endOfDay = calendar.timeInMillis - 1
        dao.getTransactionsByDateRange(startOfDay, endOfDay)
            .map { list -> list.filter { it.network in networks } }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Callers must check the admin PIN first when leaving Kiosk/Server mode (see SettingsScreen). */
    fun setAppMode(mode: AppMode) {
        // commit() so the server service / boot receiver read the new value straight away.
        prefs.edit().putString(AppPrefs.KEY_APP_MODE, mode.name).commit()
        _appMode.value = mode
    }

    /** Returns false if the port is outside 1024-65535. Restarts the server if it is running. */
    fun setServerPort(port: Int): Boolean {
        if (!AppPrefs.isValidPort(port)) return false
        prefs.edit().putInt(AppPrefs.KEY_SERVER_PORT, port).commit()
        _serverPort.value = port
        if (_appMode.value == AppMode.SERVER) {
            StreetPayServerService.start(getApplication())
        }
        return true
    }

    /** Signs every browser out of the web dashboard, e.g. after the dashboard PIN changes. */
    fun signOutDashboardSessions() {
        DashboardSessions.revokeAll()
    }

    fun setDate(dateMillis: Long) {
        _selectedDate.value = dateMillis
        _selectedTransactionId.value = null
    }

    fun toggleNetwork(network: String) {
        val current = _selectedNetworks.value.toMutableSet()
        if (current.contains(network)) {
            if (current.size > 1) { // Keep at least one selected
                current.remove(network)
            }
        } else {
            current.add(network)
        }
        _selectedNetworks.value = current
    }

    fun toggleGestureEnabled() {
        _isGestureEnabled.value = !_isGestureEnabled.value
        prefs.edit().putBoolean("gesture_enabled", _isGestureEnabled.value).apply()
    }

    fun toggleSoundEnabled() {
        _isSoundEnabled.value = !_isSoundEnabled.value
        prefs.edit().putBoolean("sound_enabled", _isSoundEnabled.value).apply()
    }

    fun toggleWakeUpEnabled() {
        _isWakeUpEnabled.value = !_isWakeUpEnabled.value
        prefs.edit().putBoolean("wake_up_enabled", _isWakeUpEnabled.value).apply()
    }

    fun toggleShowOverLockScreenEnabled() {
        _isShowOverLockScreenEnabled.value = !_isShowOverLockScreenEnabled.value
        prefs.edit().putBoolean("show_over_lock_screen", _isShowOverLockScreenEnabled.value).apply()
    }

    fun toggleKeepScreenOnEnabled() {
        _isKeepScreenOnEnabled.value = !_isKeepScreenOnEnabled.value
        prefs.edit().putBoolean("keep_screen_on", _isKeepScreenOnEnabled.value).apply()
    }

    fun setNotificationSound(uriString: String?) {
        _notificationSoundUri.value = uriString
        prefs.edit().putString("sound_uri", uriString).apply()
    }

    /** Suspends until the delete has finished, so a rescan afterwards can't race it. */
    suspend fun clearAllTransactions() {
        dao.deleteAll()
    }

    /** Idempotent: marking an already-seen card seen again changes nothing. */
    fun setSeen(transaction: TransactionEntity, isSeen: Boolean) {
        if (transaction.isSeen == isSeen) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            dao.setSeen(transaction.id, isSeen, if (isSeen) now else null, now)
        }
    }

    fun markSeen(transaction: TransactionEntity) = setSeen(transaction, true)

    fun markUnseen(transaction: TransactionEntity) = setSeen(transaction, false)

    fun handleExternalCommand(command: String) {
        android.util.Log.d("TransactionViewModel", "Received command: $command")
        val currentList = transactions.value
        val currentIndex = currentList.indexOfFirst { it.transactionId == _selectedTransactionId.value }

        when (command.uppercase()) {
            "NEXT" -> {
                if (currentIndex < currentList.size - 1) {
                    _selectedTransactionId.value = currentList[currentIndex + 1].transactionId
                } else if (currentList.isNotEmpty()) {
                    _selectedTransactionId.value = currentList[0].transactionId
                }
            }
            "PREV" -> {
                if (currentIndex > 0) {
                    _selectedTransactionId.value = currentList[currentIndex - 1].transactionId
                } else if (currentList.isNotEmpty()) {
                    _selectedTransactionId.value = currentList.last().transactionId
                }
            }
            "SEEN" -> {
                currentList.find { it.transactionId == _selectedTransactionId.value }?.let {
                    setSeen(it, true)
                }
            }
            "UNSEEN" -> {
                currentList.find { it.transactionId == _selectedTransactionId.value }?.let {
                    setSeen(it, false)
                }
            }
        }
    }
}
