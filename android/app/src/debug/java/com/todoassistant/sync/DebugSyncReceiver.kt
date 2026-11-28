package com.todoassistant.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.ApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Debug-only exported BroadcastReceiver for ADB-driven M2 LAN pairing & sync verification.
 *
 * Examples:
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_PAIR -n com.todoassistant/.sync.DebugSyncReceiver --es uri "todoassist://pair?..."`
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_SYNC -n com.todoassistant/.sync.DebugSyncReceiver`
 */
@AndroidEntryPoint
class DebugSyncReceiver : BroadcastReceiver() {

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_DEBUG_PAIR -> {
                val uri = intent.getStringExtra(EXTRA_URI).orEmpty()
                if (uri.isBlank()) {
                    Log.w(TAG, "DEBUG_PAIR_ERROR missing --es uri")
                    return
                }
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val result = syncEngine.pairFromUri(uri)
                        result.onSuccess { peer ->
                            Log.i(
                                TAG,
                                "DEBUG_PAIR_OK serverId=${peer.serverDeviceId} serverName=\"${peer.serverDeviceName}\" endpoint=${peer.lastKnownEndpoint}",
                            )
                        }.onFailure { err ->
                            Log.e(TAG, "DEBUG_PAIR_ERROR err=${err.message}", err)
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_SYNC -> {
                val forceFull = intent.getBooleanExtra(EXTRA_FULL, false)
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        when (val outcome = syncEngine.syncNow(reason = "adb_debug", forceFull = forceFull)) {
                            SyncResult.NotPaired -> {
                                Log.w(TAG, "DEBUG_SYNC_NOT_PAIRED")
                            }

                            is SyncResult.Success -> {
                                Log.i(
                                    TAG,
                                    "DEBUG_SYNC_OK endpoint=${outcome.endpoint} pulled=${outcome.pulledApplied} " +
                                        "pushed=${outcome.pushedApplied} matched=${outcome.digestMatched} " +
                                        "digest=${outcome.localDigest} summary=\"${outcome.summary}\"",
                                )
                            }

                            is SyncResult.Failure -> {
                                Log.e(TAG, "DEBUG_SYNC_ERROR err=${outcome.message}", outcome.cause)
                            }
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "TodoSyncDebug"
        const val ACTION_DEBUG_PAIR = "com.todoassistant.DEBUG_PAIR"
        const val ACTION_DEBUG_SYNC = "com.todoassistant.DEBUG_SYNC"
        const val EXTRA_URI = "uri"
        const val EXTRA_FULL = "full"
    }
}
