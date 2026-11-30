package com.homecinema.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest

/** Grace period before reporting offline, so a Wi-Fi to mobile handover does not pause downloads. */
private const val OFFLINE_GRACE_MS = 2_000L

/** Whether the default network can reach the internet; emits the current value first. */
@OptIn(ExperimentalCoroutinesApi::class)
fun networkAvailability(context: Context): Flow<Boolean> {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    return callbackFlow {
        fun hasInternet(caps: NetworkCapabilities?) =
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(hasInternet(caps))
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        trySend(hasInternet(cm.getNetworkCapabilities(cm.activeNetwork)))
        cm.registerDefaultNetworkCallback(callback)
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }
        .distinctUntilChanged()
        .transformLatest { available ->
            if (!available) delay(OFFLINE_GRACE_MS)
            emit(available)
        }
        .distinctUntilChanged()
        .onEach { Log.i("NetworkMonitor", "network available=$it") }
}
