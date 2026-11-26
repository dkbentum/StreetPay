package com.example.streetpay.server

import android.os.SystemClock
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** In-memory session tokens for the web dashboard. Cleared when the PIN changes or the app restarts. */
object DashboardSessions {
    const val TTL_SECONDS = 12 * 60 * 60
    private const val TTL_MS = TTL_SECONDS * 1000L
    private const val MAX_SESSIONS = 50

    private val random = SecureRandom()
    private val sessions = ConcurrentHashMap<String, Long>() // token -> expiry (elapsedRealtime)

    fun create(): String {
        prune()
        if (sessions.size >= MAX_SESSIONS) {
            sessions.entries.minByOrNull { it.value }?.let { sessions.remove(it.key) }
        }
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        sessions[token] = SystemClock.elapsedRealtime() + TTL_MS
        return token
    }

    fun isValid(token: String): Boolean {
        val expiry = sessions[token] ?: return false
        if (SystemClock.elapsedRealtime() > expiry) {
            sessions.remove(token)
            return false
        }
        return true
    }

    fun revoke(token: String) {
        sessions.remove(token)
    }

    fun revokeAll() {
        sessions.clear()
    }

    private fun prune() {
        val now = SystemClock.elapsedRealtime()
        sessions.entries.removeIf { it.value < now }
    }
}

/** Slows down PIN guessing: 5 wrong PINs from one address, or 20 overall, locks login for 5 minutes. */
object LoginThrottle {
    private const val MAX_PER_CLIENT = 5
    private const val MAX_GLOBAL = 20
    private const val LOCK_MS = 5 * 60 * 1000L

    private data class Entry(var failures: Int, var lockedUntil: Long)

    private val clients = ConcurrentHashMap<String, Entry>()
    private val global = Entry(0, 0)

    @Synchronized
    fun isLocked(client: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (global.lockedUntil > now) return true
        return (clients[client]?.lockedUntil ?: 0) > now
    }

    @Synchronized
    fun recordFailure(client: String) {
        val now = SystemClock.elapsedRealtime()
        val entry = clients.getOrPut(client) { Entry(0, 0) }
        entry.failures++
        if (entry.failures >= MAX_PER_CLIENT) {
            entry.lockedUntil = now + LOCK_MS
            entry.failures = 0
        }
        global.failures++
        if (global.failures >= MAX_GLOBAL) {
            global.lockedUntil = now + LOCK_MS
            global.failures = 0
        }
    }

    @Synchronized
    fun recordSuccess(client: String) {
        clients.remove(client)
    }
}
