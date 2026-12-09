package interloper.io.triliumgo.ui.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.ui.theme.SyncedGreen

@Composable
fun ConnectScreen(
    initialUrl: String?,
    onConnected: () -> Unit,
    viewModel: ConnectViewModel = hiltViewModel(),
) {
    LaunchedEffect(initialUrl) { if (initialUrl != null) viewModel.onUrlChange(initialUrl) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.connected) { if (state.connected) onConnected() }
    ConnectContent(
        state = state,
        onUrlChange = viewModel::onUrlChange,
        onPasswordChange = viewModel::onPasswordChange,
        onTotpChange = viewModel::onTotpChange,
        onConnect = viewModel::connect,
    )
}

@Composable
fun ConnectContent(
    state: ConnectUiState,
    onUrlChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onTotpChange: (String) -> Unit,
    onConnect: () -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Connect to Trilium", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Trilium Go keeps a full copy of your notes on this phone and syncs with your server, just like the desktop app.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = state.url,
                onValueChange = onUrlChange,
                label = { Text("Server URL") },
                placeholder = { Text("notes.example.com") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().testTag("url"),
            )
            ProbeLine(state)

            OutlinedTextField(
                value = state.password,
                onValueChange = onPasswordChange,
                label = { Text("Trilium password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().testTag("password"),
            )
            OutlinedTextField(
                value = state.totp,
                onValueChange = onTotpChange,
                label = { Text(if (state.totpNeeded) "Two-factor code" else "Two-factor code (if enabled)") },
                singleLine = true,
                isError = state.totpNeeded && state.totp.isBlank(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().testTag("totp"),
            )

            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("error"))
            }

            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.Lock, null, Modifier.size(18.dp).padding(top = 2.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.size(8.dp))
                Text(
                    "Your password is used once to fetch the sync secret, which is kept in the Android Keystore. The password itself is never stored.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onConnect,
                enabled = state.canConnect,
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("connect"),
            ) {
                if (state.connecting) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.size(12.dp))
                    Text("Connecting…")
                } else {
                    Text("Connect and sync")
                }
            }
        }
    }
}

@Composable
private fun ProbeLine(state: ConnectUiState) {
    val (icon, color, text) = when (val probe = state.probe) {
        null -> if (state.probing) Triple(Icons.Filled.Info, MaterialTheme.colorScheme.onSurfaceVariant, "Checking server…") else return
        is ServerProbe.Compatible -> Triple(Icons.Filled.CheckCircle, SyncedGreen, "Found Trilium · sync v${probe.syncVersion} · compatible")
        is ServerProbe.Untested -> Triple(
            Icons.Filled.Warning, MaterialTheme.colorScheme.tertiary,
            "Found Trilium · sync v${probe.syncVersion} · not tested with this app yet. You can still connect.",
        )
        ServerProbe.NotSetUp -> Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.tertiary, "This Trilium server has no notes yet. Finish its setup in a browser.")
        ServerProbe.InvalidUrl -> Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "That doesn't look like a server address")
        is ServerProbe.Unreachable -> Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "Couldn't reach it: ${probe.message}")
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusRow(icon, color, text)
        if (state.insecure) {
            StatusRow(
                Icons.Filled.Warning, MaterialTheme.colorScheme.tertiary,
                "Plain HTTP over the internet: your password and notes travel unencrypted. Use https:// if your server supports it.",
            )
        }
    }
}

@Composable
private fun StatusRow(icon: ImageVector, color: Color, text: String) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.testTag("probe")) {
        Icon(icon, null, Modifier.size(16.dp).padding(top = 2.dp), tint = color)
        Spacer(Modifier.size(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}
