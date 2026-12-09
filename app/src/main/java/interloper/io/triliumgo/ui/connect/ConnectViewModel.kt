package interloper.io.triliumgo.ui.connect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.account.ConnectResult
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.account.ServerUrls
import interloper.io.triliumgo.sync.SyncScheduler
import interloper.io.triliumgo.sync.net.SyncException.Reason
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ConnectUiState(
    val url: String = "",
    val password: String = "",
    val totp: String = "",
    val probe: ServerProbe? = null,
    val probing: Boolean = false,
    val insecure: Boolean = false,
    /** The server said a two-factor code is required. */
    val totpNeeded: Boolean = false,
    val connecting: Boolean = false,
    val error: String? = null,
    val connected: Boolean = false,
) {
    val canConnect: Boolean
        get() = !connecting && url.isNotBlank() && password.isNotEmpty() &&
            probe !is ServerProbe.InvalidUrl && probe !is ServerProbe.NotSetUp
}

@HiltViewModel
class ConnectViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val scheduler: SyncScheduler,
) : ViewModel() {
    private val _state = MutableStateFlow(ConnectUiState())
    val state: StateFlow<ConnectUiState> = _state.asStateFlow()
    private var probeJob: Job? = null

    fun onUrlChange(url: String) {
        val normalized = ServerUrls.normalize(url)
        _state.update {
            it.copy(url = url, probe = null, probing = normalized != null, error = null, insecure = normalized?.let(ServerUrls::isInsecure) ?: false)
        }
        probeJob?.cancel()
        if (normalized == null) return
        probeJob = viewModelScope.launch {
            delay(PROBE_DELAY_MS) // wait until typing pauses
            val probe = accounts.probe(url)
            _state.update { if (it.url == url) it.copy(probe = probe, probing = false) else it }
        }
    }

    fun onPasswordChange(password: String) = _state.update { it.copy(password = password, error = null) }

    fun onTotpChange(code: String) = _state.update { it.copy(totp = code.filter(Char::isDigit).take(8), error = null) }

    fun connect() {
        val current = _state.value
        if (!current.canConnect) return
        _state.update { it.copy(connecting = true, error = null) }
        viewModelScope.launch {
            when (val result = accounts.connect(current.url, current.password, current.totp)) {
                is ConnectResult.Connected -> {
                    scheduler.schedule()
                    // Drop the password from memory as soon as it has done its job.
                    _state.update { it.copy(connecting = false, connected = true, password = "", totp = "") }
                }
                is ConnectResult.Failed -> _state.update {
                    it.copy(
                        connecting = false,
                        error = messageFor(result),
                        totpNeeded = it.totpNeeded || result.reason == Reason.TOTP_REQUIRED || result.reason == Reason.WRONG_TOTP,
                    )
                }
            }
        }
    }

    private fun messageFor(result: ConnectResult.Failed): String = when (result.reason) {
        Reason.WRONG_PASSWORD -> "Wrong password."
        Reason.TOTP_REQUIRED -> "This server uses two-factor sign-in. Enter the code from your authenticator app."
        Reason.WRONG_TOTP -> "That two-factor code didn't work. Codes change every 30 seconds; try the current one."
        Reason.CLOCK_SKEW -> "This phone's clock is more than 5 minutes off the server's. Set the time automatically and try again."
        else -> result.message
    }

    private companion object {
        const val PROBE_DELAY_MS = 600L
    }
}
