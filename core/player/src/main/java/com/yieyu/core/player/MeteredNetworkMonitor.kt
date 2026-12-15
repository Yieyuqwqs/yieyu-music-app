package com.yieyu.core.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 默认网络是否计费（移动数据 / 计费热点）的监听，省流量模式的数据源。 */
internal class MeteredNetworkMonitor(context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _metered = MutableStateFlow(currentMetered())
    val metered: StateFlow<Boolean> = _metered.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            // 只认默认网络：registerDefaultNetworkCallback 给的本来就是默认网络，
            // 但切换瞬间旧网络的回调可能后到，用 activeNetwork 对一下身份。
            network.takeIf { it == connectivityManager?.activeNetwork }
                ?.let { _metered.value = isMetered(caps) }
        }

        override fun onAvailable(network: Network) {
            _metered.value = currentMetered()
        }

        override fun onLost(network: Network) {
            _metered.value = currentMetered()
        }
    }

    init {
        runCatching { connectivityManager?.registerDefaultNetworkCallback(callback) }
    }

    fun release() {
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }

    private fun currentMetered(): Boolean {
        val cm = connectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return isMetered(caps)
    }

    private fun isMetered(caps: NetworkCapabilities): Boolean =
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
}
