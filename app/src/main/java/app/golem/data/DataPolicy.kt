package app.golem.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Thrown instead of going online over mobile data when the user turned that off. */
class NoWifiException : IOException("Not on Wi-Fi, and mobile data is off for this app (Settings → Data use)")

/**
 * Whether the app may go online right now: always on an unmetered network (Wi-Fi, Ethernet),
 * on mobile data (or a metered hotspot) only if "Use mobile data" is on.
 */
class DataPolicy(context: Context, scope: CoroutineScope) {
    private val store = context.applicationContext.golemStore
    private val key = booleanPreferencesKey("use_mobile_data")
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    /** The user's setting; off by default (Wi-Fi only). */
    val mobileDataAllowed: StateFlow<Boolean> = store.data.map { it[key] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, runBlocking { store.data.first()[key] ?: false })

    private val _metered = MutableStateFlow(activeMetered())
    /** The default network costs data (mobile, metered hotspot). False when offline. */
    val metered: StateFlow<Boolean> = _metered

    val allowed: StateFlow<Boolean> = combine(mobileDataAllowed, _metered) { mobile, metered -> mobile || !metered }
        .stateIn(scope, SharingStarted.Eagerly, mobileDataAllowed.value || !_metered.value)

    init {
        cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                _metered.value = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            override fun onLost(network: Network) {
                _metered.value = activeMetered()
            }
        })
    }

    /** Checked before every request; reads the live values, not the (lagging) combined flow. */
    fun allowedNow(): Boolean = mobileDataAllowed.value || !activeMetered().also { _metered.value = it }

    suspend fun setMobileDataAllowed(on: Boolean) {
        store.edit { it[key] = on }
    }

    private fun activeMetered(): Boolean {
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
