// RE specific changes
/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

// RE changes start
package org.microg.gms.phenotype

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object PhenotypeReachability {
    private const val TAG = "PhenotypeReachability"
    private const val STATE_PREFS = "phenotype_reachability"
    private const val PREF_PROBE_REQUIRED = "probe_required"
    private const val PROBE_TIMEOUT_MS = 3000
    private val registrationLock = Any()
    private var registeredManager: ConnectivityManager? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    private fun state(context: Context) = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    internal fun isProbeRequired(context: Context): Boolean =
        state(context).getBoolean(PREF_PROBE_REQUIRED, false)

    internal fun initialize(context: Context) {
        if (isProbeRequired(context)) {
            ensureCallbackRegistered(context)
        }
    }

    internal fun setProbeRequired(context: Context, required: Boolean) {
        val app = context.applicationContext
        val preferences = state(app)
        if (preferences.getBoolean(PREF_PROBE_REQUIRED, false) == required) {
            if (required) ensureCallbackRegistered(app)
            return
        }
        preferences.edit(commit = true) {
            putBoolean(PREF_PROBE_REQUIRED, required)
        }
        if (required) {
            ensureCallbackRegistered(app)
        } else {
            unregisterCallback()
        }
    }

    internal fun isServerReachable(): Boolean {
        if (usesProxy()) {
            Log.d(TAG, "HTTP proxy configured; deferring reachability check to the HTTP request")
            return true
        }
        val addresses = try {
            InetAddress.getAllByName(PhenotypeSyncClient.SERVER_HOST)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to resolve ${PhenotypeSyncClient.SERVER_HOST} (${e.javaClass.simpleName})")
            return false
        }
        if (addresses.isEmpty()) return false
        val connected = CountDownLatch(1)
        val sockets = addresses.map { Socket() }
        addresses.forEachIndexed { index, address ->
            Thread({
                try {
                    sockets[index].connect(
                        InetSocketAddress(address, PhenotypeSyncClient.SERVER_PORT),
                        PROBE_TIMEOUT_MS
                    )
                    connected.countDown()
                } catch (_: Exception) {
                    // Other addresses may still succeed; the main thread waits for the shared timeout.
                }
            }, "PhenotypeReachability").apply {
                isDaemon = true
                start()
            }
        }
        val reachable = try {
            connected.await(PROBE_TIMEOUT_MS + 100L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        for (socket in sockets) {
            try {
                socket.close()
            } catch (_: Exception) {
                // Ignore close failures.
            }
        }
        return reachable
    }

    private fun usesProxy(): Boolean {
        return try {
            val proxies = ProxySelector.getDefault()
                ?.select(URI.create(PhenotypeSyncClient.PRIMARY_URL))
            proxies?.any { it.type() != Proxy.Type.DIRECT } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureCallbackRegistered(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        synchronized(registrationLock) {
            if (registeredManager != null) return
            val app = context.applicationContext
            val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = DefaultNetworkCallback(app, try {
                manager.activeNetwork
            } catch (_: Exception) {
                null
            })
            try {
                manager.registerDefaultNetworkCallback(callback)
                registeredManager = manager
                registeredCallback = callback
            } catch (e: Exception) {
                Log.w(TAG, "Unable to register default network callback (${e.javaClass.simpleName})")
            }
        }
    }

    private fun unregisterCallback() {
        synchronized(registrationLock) {
            val manager = registeredManager ?: return
            val callback = registeredCallback
            registeredManager = null
            registeredCallback = null
            if (callback != null) {
                try {
                    manager.unregisterNetworkCallback(callback)
                } catch (_: Exception) {
                    // Callback may already be unregistered.
                }
            }
        }
    }

    private class DefaultNetworkCallback(
        context: Context,
        initialNetwork: Network?
    ) : ConnectivityManager.NetworkCallback() {
        private val appContext = context.applicationContext
        private val lock = Any()
        private var lastNetwork: Network? = initialNetwork

        private fun onNetworkSeen(network: Network) {
            synchronized(lock) {
                if (lastNetwork == network) return
                lastNetwork = network
            }
            if (PhenotypeReachability.isProbeRequired(appContext)) {
                Log.d(TAG, "Default network changed while reachability probe is required; retrying phenotype sync")
                PhenotypeSyncDebouncer.trigger(appContext, FetchReason.PERIODIC)
            }
        }

        override fun onAvailable(network: Network) {
            onNetworkSeen(network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                onNetworkSeen(network)
            }
        }
    }
}
// RE changes end
