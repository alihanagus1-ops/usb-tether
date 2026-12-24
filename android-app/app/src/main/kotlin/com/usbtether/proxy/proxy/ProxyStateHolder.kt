package com.usbtether.proxy.proxy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide state holder bridging the foreground [com.usbtether.proxy.service.ProxyService]
 * and the Compose UI.
 */
object ProxyStateHolder {
    private val _state = MutableStateFlow(ProxyStats())
    val state: StateFlow<ProxyStats> = _state.asStateFlow()

    fun update(transform: (ProxyStats) -> ProxyStats) {
        _state.update(transform)
    }

    fun setNetworkLabel(label: String) {
        _state.update { it.copy(networkLabel = label) }
    }

    fun setError(message: String?) {
        _state.update { it.copy(errorMessage = message) }
    }
}
