package com.example.streetpay.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.streetpay.actions.Validation
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.safety.AlertChannel
import com.example.streetpay.safety.OverLimitPolicy
import com.example.streetpay.safety.SafetySettings
import com.example.streetpay.safety.TrusteeAlertEntity
import com.example.streetpay.safety.TrusteeAlerts
import com.example.streetpay.safety.TrusteeEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Limits, over-limit policy, trustees and alerts. PIN checks happen in the UI before calling these. */
class SafetyViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getDatabase(application)
    private val trusteeDao = db.trusteeDao()
    private val alertDao = db.trusteeAlertDao()

    val settings: StateFlow<SafetySettings.State> = SafetySettings.state

    val trustees: StateFlow<List<TrusteeEntity>> =
        trusteeDao.all().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** All alerts, for the history summaries. */
    val alerts: StateFlow<List<TrusteeAlertEntity>> =
        alertDao.all().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        SafetySettings.load(application)
    }

    fun alertsFor(runId: String): Flow<List<TrusteeAlertEntity>> = alertDao.forRun(runId)

    fun setGeneralLimit(pesewas: Long?) = viewModelScope.launch {
        SafetySettings.setGeneralLimit(getApplication(), pesewas, "admin PIN")
    }

    fun setActionLimit(actionId: String, pesewas: Long?) = viewModelScope.launch {
        SafetySettings.setActionLimit(getApplication(), actionId, pesewas, "admin PIN")
    }

    fun setPolicy(policy: OverLimitPolicy) = viewModelScope.launch {
        SafetySettings.setPolicy(getApplication(), policy, "admin PIN")
    }

    fun setChannel(channel: AlertChannel) = viewModelScope.launch { SafetySettings.setChannel(getApplication(), channel) }

    fun setAlertName(name: String) = viewModelScope.launch { SafetySettings.setAlertName(getApplication(), name) }

    fun sendAlertsManually(runId: String) = TrusteeAlerts.prepareManual(getApplication(), runId)

    sealed class SaveResult {
        object Saved : SaveResult()
        data class Error(val field: String, val message: String) : SaveResult()
    }

    fun saveTrustee(existing: TrusteeEntity?, name: String, phone: String, relationship: String, onResult: (SaveResult) -> Unit) {
        viewModelScope.launch {
            val cleanName = name.trim()
            val normalized = Validation.normalizePhone(phone)
            val result = when {
                cleanName.isEmpty() || cleanName.length > Validation.MAX_NAME -> SaveResult.Error("name", "Enter a name")
                normalized == null -> SaveResult.Error("phone", "Enter a 10-digit mobile number")
                else -> {
                    val clash = trusteeDao.findByPhone(normalized)
                    if (clash != null && clash.id != existing?.id) {
                        SaveResult.Error("phone", "${clash.name} already has this number")
                    } else {
                        val now = System.currentTimeMillis()
                        val rel = relationship.trim().take(30).takeIf { it.isNotEmpty() }
                        if (existing == null) {
                            trusteeDao.insert(TrusteeEntity(name = cleanName, phone = normalized, relationship = rel, createdAt = now, updatedAt = now))
                            SafetySettings.audit(getApplication(), "Trustee added: $cleanName", "this phone")
                        } else {
                            trusteeDao.update(existing.copy(name = cleanName, phone = normalized, relationship = rel, updatedAt = now))
                            SafetySettings.audit(getApplication(), "Trustee edited: $cleanName", "this phone")
                        }
                        SaveResult.Saved
                    }
                }
            }
            onResult(result)
        }
    }

    fun setTrusteeNotify(trustee: TrusteeEntity, overLimit: Boolean) = viewModelScope.launch {
        trusteeDao.update(trustee.copy(notifyOnOverLimit = overLimit, updatedAt = System.currentTimeMillis()))
    }

    /** Caller has verified the admin PIN. */
    fun removeTrustee(trustee: TrusteeEntity) = viewModelScope.launch {
        trusteeDao.delete(trustee.id)
        SafetySettings.audit(getApplication(), "Trustee removed: ${trustee.name}", "admin PIN")
    }
}
