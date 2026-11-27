package com.example.streetpay.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.streetpay.actions.ActionCoordinator
import com.example.streetpay.actions.ActionDefinition
import com.example.streetpay.actions.ActionRunEntity
import com.example.streetpay.actions.Validation
import com.example.streetpay.actions.ValidAction
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.contacts.ContactKind
import com.example.streetpay.contacts.ContactRules
import com.example.streetpay.data.AppDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ActionsViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getDatabase(application)
    private val contactDao = db.contactDao()
    private val runDao = db.actionRunDao()

    val recipients: StateFlow<List<ContactEntity>> =
        contactDao.byKind(ContactKind.RECIPIENT.name).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val agents: StateFlow<List<ContactEntity>> =
        contactDao.byKind(ContactKind.AGENT.name).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val history: StateFlow<List<ActionRunEntity>> =
        runDao.recent().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun contacts(kind: ContactKind): StateFlow<List<ContactEntity>> =
        if (kind == ContactKind.AGENT) agents else recipients

    fun observeRun(id: String): Flow<ActionRunEntity?> = runDao.observe(id)

    /** Starts the run; [onStarted] gets its ID for the run screen. */
    fun startAction(action: ActionDefinition, valid: ValidAction, contactId: Long?, save: Boolean, onStarted: (String) -> Unit) {
        viewModelScope.launch {
            onStarted(ActionCoordinator.start(getApplication(), action, valid, contactId, save))
        }
    }

    fun cancelRun(id: String) = ActionCoordinator.cancel(getApplication(), id)

    sealed class SaveResult {
        object Saved : SaveResult()
        data class Error(val field: String, val message: String) : SaveResult()
    }

    /** Adds or edits a saved contact. Same phone twice in the same list is refused. */
    fun saveContact(existing: ContactEntity?, kind: ContactKind, name: String, phone: String, network: String?, agentCode: String, onResult: (SaveResult) -> Unit) {
        viewModelScope.launch {
            val cleanName = name.trim()
            val normalized = Validation.normalizePhone(phone)
            val result = when {
                cleanName.isEmpty() || cleanName.length > Validation.MAX_NAME -> SaveResult.Error("name", "Enter a name")
                normalized == null -> SaveResult.Error("phone", "Enter a 10-digit mobile number")
                network !in Validation.NETWORKS -> SaveResult.Error("network", "Choose the network")
                else -> {
                    val clash = ContactRules.duplicateOf(normalized, kind, listOfNotNull(contactDao.findByPhone(kind.name, normalized)), existing?.id)
                    if (clash != null) {
                        SaveResult.Error("phone", "${clash.name} already has this number")
                    } else {
                        val now = System.currentTimeMillis()
                        val code = agentCode.trim().takeIf { it.isNotEmpty() && kind == ContactKind.AGENT }
                        if (existing == null) {
                            contactDao.insert(
                                ContactEntity(kind = kind.name, name = cleanName, phone = normalized, network = network!!,
                                    agentCode = code, createdAt = now, updatedAt = now)
                            )
                        } else {
                            contactDao.update(existing.copy(name = cleanName, phone = normalized, network = network!!, agentCode = code, updatedAt = now))
                        }
                        SaveResult.Saved
                    }
                }
            }
            onResult(result)
        }
    }

    fun deleteContact(contact: ContactEntity) {
        viewModelScope.launch { contactDao.delete(contact) }
    }
}
