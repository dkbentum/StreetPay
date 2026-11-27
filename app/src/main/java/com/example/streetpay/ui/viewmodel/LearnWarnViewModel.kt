package com.example.streetpay.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.learnwarn.CommunityPostEntity
import com.example.streetpay.learnwarn.CommunityRepository
import com.example.streetpay.learnwarn.LearnWarnRules
import com.example.streetpay.learnwarn.MyPostEntity
import com.example.streetpay.learnwarn.VoicePlayer
import com.example.streetpay.tts.TransactionAnnouncer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

class LearnWarnViewModel(application: Application) : AndroidViewModel(application) {
    private val dao = AppDatabase.getDatabase(application).learnWarnDao()

    val published: StateFlow<List<CommunityPostEntity>> =
        dao.published().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val mine: StateFlow<List<MyPostEntity>> =
        dao.mine().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** null = not tried yet, true = up to date, false = offline / couldn't refresh. */
    private val _online = MutableStateFlow<Boolean?>(null)
    val online: StateFlow<Boolean?> = _online.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** ID of the post whose recording is playing or loading. */
    private val _playing = MutableStateFlow<String?>(null)
    val playing: StateFlow<String?> = _playing.asStateFlow()

    fun refresh() {
        if (_refreshing.value) return
        _refreshing.value = true
        viewModelScope.launch {
            _online.value = CommunityRepository.refreshPublished(getApplication())
            CommunityRepository.refreshMine(getApplication())
            _refreshing.value = false
        }
    }

    /** Saves the warning on this phone (numbers masked) and queues it for sending. */
    fun share(text: String, audio: File?, audioSeconds: Int?, firstName: String, area: String): LearnWarnRules.Check {
        val check = LearnWarnRules.validate(text, audioSeconds, audio?.length()?.toInt(), firstName, area)
        if (check is LearnWarnRules.Check.Problem) return check
        val now = System.currentTimeMillis()
        val post = MyPostEntity(
            id = CommunityRepository.newPostId(),
            text = LearnWarnRules.maskPhoneNumbers(text.trim()),
            firstName = firstName.trim().takeIf { it.isNotEmpty() }?.let(LearnWarnRules::maskPhoneNumbers),
            area = area.trim().takeIf { it.isNotEmpty() }?.let(LearnWarnRules::maskPhoneNumbers),
            audioPath = audio?.absolutePath,
            audioDurationSec = audioSeconds ?: 0,
            sendState = LearnWarnRules.SendState.QUEUED.name,
            remoteStatus = null,
            rejectReason = null,
            lastError = null,
            createdAt = now,
            updatedAt = now
        )
        viewModelScope.launch {
            dao.insertMine(post)
            CommunityRepository.scheduleSend(getApplication())
        }
        return LearnWarnRules.Check.Ok
    }

    fun retry(post: MyPostEntity) {
        viewModelScope.launch {
            dao.setSendState(post.id, LearnWarnRules.SendState.QUEUED.name, null, System.currentTimeMillis())
            CommunityRepository.scheduleSend(getApplication())
        }
    }

    /** Removes a post that was never sent (nothing to undo in the cloud). */
    fun discard(post: MyPostEntity) {
        viewModelScope.launch {
            post.audioPath?.let { File(it).delete() }
            dao.deleteMine(post.id)
        }
    }

    fun playShared(post: CommunityPostEntity) {
        if (_playing.value == post.id) { stopAudio(); return }
        _playing.value = post.id
        viewModelScope.launch {
            val file = CommunityRepository.audioFile(getApplication(), post.id)
            if (file == null || _playing.value != post.id) { if (_playing.value == post.id) _playing.value = null; return@launch }
            VoicePlayer.play(file) { _playing.value = null }
        }
    }

    fun playLocal(id: String, file: File) {
        if (_playing.value == id) { stopAudio(); return }
        _playing.value = id
        VoicePlayer.play(file) { _playing.value = null }
    }

    fun stopAudio() {
        VoicePlayer.stop()
        _playing.value = null
    }

    fun listen(text: String) = TransactionAnnouncer.speakText(getApplication(), text)

    fun report(post: CommunityPostEntity, reason: String, onDone: (Boolean) -> Unit) {
        viewModelScope.launch { onDone(CommunityRepository.report(getApplication(), post.id, reason)) }
    }

    override fun onCleared() {
        VoicePlayer.stop()
        super.onCleared()
    }
}
