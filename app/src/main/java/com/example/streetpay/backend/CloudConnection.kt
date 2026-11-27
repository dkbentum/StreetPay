package com.example.streetpay.backend

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Checks the link to the TransPay Firebase project: anonymous sign-in (each phone gets its own
 * private identity) and one read of /health/ping. Nothing is written. Used by Settings > About.
 */
object CloudConnection {
    private const val TAG = "CloudConnection"
    private const val TIMEOUT_MS = 15_000L

    enum class Status { UNKNOWN, CHECKING, CONNECTED, CONNECTED_LOCKED, NOT_SET_UP, ERROR }

    data class State(val status: Status = Status.UNKNOWN, val message: String = "Not checked yet")

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** True when the app was built with a google-services.json. */
    fun isConfigured(context: Context) = FirebaseApp.getApps(context).isNotEmpty()

    suspend fun check(context: Context): State {
        if (!isConfigured(context)) {
            return publish(Status.NOT_SET_UP, "This build has no Firebase settings")
        }
        _state.value = State(Status.CHECKING, "Checking...")
        val result = withTimeoutOrNull(TIMEOUT_MS) { attempt() }
            ?: State(Status.ERROR, "No answer from the cloud. Check the internet connection.")
        _state.value = result
        return result
    }

    private suspend fun attempt(): State {
        try {
            val auth = FirebaseAuth.getInstance()
            if (auth.currentUser == null) auth.signInAnonymously().await()
        } catch (e: Exception) {
            Log.w(TAG, "Sign-in failed: ${e.javaClass.simpleName}")
            return State(Status.ERROR, signInMessage(e))
        }
        return try {
            FirebaseFirestore.getInstance().collection("health").document("ping").get(Source.SERVER).await()
            State(Status.CONNECTED, "Connected")
        } catch (e: FirebaseFirestoreException) {
            Log.w(TAG, "Health read failed: ${e.code}")
            when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    State(Status.CONNECTED_LOCKED, "Connected (database locked until the security rules are published)")
                FirebaseFirestoreException.Code.NOT_FOUND, FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
                    State(Status.ERROR, "Signed in, but the Firestore database hasn't been created yet")
                FirebaseFirestoreException.Code.UNAVAILABLE ->
                    State(Status.ERROR, "Can't reach the cloud. Check the internet connection.")
                else -> State(Status.ERROR, "Cloud database error. Try again later.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Health read failed: ${e.javaClass.simpleName}")
            State(Status.ERROR, "Cloud database error. Try again later.")
        }
    }

    /** Signs this install in anonymously if needed. Returns its user ID, or null if offline/failed. */
    suspend fun ensureSignedIn(): String? = try {
        val auth = FirebaseAuth.getInstance()
        auth.currentUser?.uid ?: withTimeoutOrNull(TIMEOUT_MS) { auth.signInAnonymously().await().user?.uid }
    } catch (e: Exception) {
        Log.w(TAG, "Sign-in failed: ${e.javaClass.simpleName}")
        null
    }

    private fun signInMessage(e: Exception): String = when {
        e is FirebaseNetworkException -> "No internet connection"
        e is FirebaseAuthException && e.errorCode in setOf("ERROR_OPERATION_NOT_ALLOWED", "ERROR_ADMIN_RESTRICTED_OPERATION") ->
            "Anonymous sign-in isn't turned on in the Firebase console yet"
        else -> "Couldn't sign in to the cloud. Try again later."
    }

    private fun publish(status: Status, message: String) = State(status, message).also { _state.value = it }

    /** Awaits a Play Services Task without an extra library. */
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            val error = task.exception
            if (error != null) cont.resumeWithException(error)
            else if (task.isCanceled) cont.resumeWithException(IllegalStateException("cancelled"))
            else cont.resume(task.result)
        }
    }
}
