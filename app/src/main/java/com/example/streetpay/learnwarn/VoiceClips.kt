package com.example.streetpay.learnwarn

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Records short voice warnings: mono AAC at 24 kbps, 16 kHz, stopped automatically at 60 s.
 * That keeps a full minute around 180 KB, under the cloud limit.
 */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var startedAt = 0L
    var file: File? = null
        private set

    val isRecording get() = recorder != null

    fun start(onAutoStop: () -> Unit): Boolean {
        stopQuietly()
        val out = File(context.filesDir, "warn_recordings/${System.currentTimeMillis()}.m4a").apply { parentFile?.mkdirs() }
        return try {
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16_000)
            r.setAudioEncodingBitRate(24_000)
            r.setMaxDuration(LearnWarnRules.MAX_AUDIO_SECONDS * 1000)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onAutoStop()
            }
            r.setOutputFile(out.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            startedAt = SystemClock.elapsedRealtime()
            file = out
            true
        } catch (e: Exception) {
            Log.e("VoiceRecorder", "Could not start recording", e)
            out.delete()
            false
        }
    }

    /** Stops and returns the clip length in seconds (null if nothing usable was recorded). */
    fun stop(): Int? {
        val r = recorder ?: return null
        recorder = null
        val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt().coerceIn(0, LearnWarnRules.MAX_AUDIO_SECONDS)
        return try {
            r.stop()
            r.release()
            if (seconds < 1) { discard(); null } else seconds
        } catch (e: Exception) {
            r.release()
            discard()
            null
        }
    }

    fun elapsedSeconds(): Int = if (recorder == null) 0 else ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()

    fun discard() {
        file?.delete()
        file = null
    }

    private fun stopQuietly() {
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
    }
}

/** Plays one clip at a time. */
object VoicePlayer {
    private var player: MediaPlayer? = null

    fun play(file: File, onDone: () -> Unit) {
        stop()
        player = try {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stop(); onDone() }
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.e("VoicePlayer", "Could not play", e)
            onDone()
            null
        }
    }

    fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
    }
}
