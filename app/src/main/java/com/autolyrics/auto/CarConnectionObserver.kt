package com.autolyrics.auto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Observes Android Auto / Android Automotive OS connection state via the
 * Jetpack CarConnection ContentProvider & broadcast contract without pulling
 * in `androidx.car.app` (avoids manifest merger conflicts with media apps).
 */
class CarConnectionObserver private constructor(private val appContext: Context) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _isCarConnected = MutableStateFlow(false)
    val isCarConnected: StateFlow<Boolean> = _isCarConnected.asStateFlow()

    @Volatile
    private var started = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CAR_CONNECTION_UPDATED) {
                refresh()
            }
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        try {
            val filter = IntentFilter(ACTION_CAR_CONNECTION_UPDATED)
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (_: Exception) {
            started = false
            return
        }
        refresh()
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        try {
            appContext.unregisterReceiver(receiver)
        } catch (_: Exception) { }
    }

    fun refresh() {
        scope.launch {
            val connected = queryConnectionState()
            _isCarConnected.value = connected
        }
    }

    private fun queryConnectionState(): Boolean {
        return try {
            appContext.contentResolver.query(
                CONTENT_URI,
                arrayOf(COLUMN_STATE),
                null,
                null,
                null
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(COLUMN_STATE)
                if (idx >= 0 && cursor.moveToFirst()) {
                    val state = cursor.getInt(idx)
                    state == CONNECTION_TYPE_NATIVE || state == CONNECTION_TYPE_PROJECTION
                } else {
                    false
                }
            } ?: false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private val CONTENT_URI: Uri = Uri.parse("content://androidx.car.app.connection")
        private const val COLUMN_STATE = "CarConnectionState"
        private const val ACTION_CAR_CONNECTION_UPDATED =
            "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"

        const val CONNECTION_TYPE_NOT_CONNECTED = 0
        const val CONNECTION_TYPE_NATIVE = 1
        const val CONNECTION_TYPE_PROJECTION = 2

        @Volatile
        private var instance: CarConnectionObserver? = null

        fun getInstance(context: Context): CarConnectionObserver {
            return instance ?: synchronized(this) {
                instance ?: CarConnectionObserver(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
