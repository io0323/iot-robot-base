package com.io.iot.robot.base.presentation.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.presentation.common.DeviceEffects
import com.io.iot.robot.base.presentation.common.ErrorText
import com.io.iot.robot.base.presentation.common.ScreenColumn
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ConnectScreen(
    state: ConnectUiState,
    viewModel: ConnectViewModel,
    effects: DeviceEffects,
    onPair: () -> Unit,
    onSettings: () -> Unit,
) {
    ScreenColumn(stringResource(Res.string.connect_title)) {
        if (state.network != NetworkAccess.GRANTED) {
            NetworkCard(state.network, effects)
        } else {
            DisposableEffect(viewModel) {
                viewModel.startSearch()
                onDispose { viewModel.stopSearch() }
            }
            if (state.damaged) {
                Text(stringResource(Res.string.connect_damaged), color = MaterialTheme.colorScheme.error)
            }
            Paired(state.paired, viewModel::open)
            Found(state, viewModel::open)
            Address(state, viewModel)
            Button(onClick = onPair) { Text(stringResource(Res.string.connect_pair)) }
        }
        TextButton(onClick = onSettings) { Text(stringResource(Res.string.settings)) }
    }
}

@Composable
private fun NetworkCard(
    access: NetworkAccess,
    effects: DeviceEffects,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Text(stringResource(Res.string.network_title), style = MaterialTheme.typography.titleMedium)
            if (access == NetworkAccess.DENIED) {
                Text(stringResource(Res.string.network_denied))
                Button(onClick = effects::openAppSettings) { Text(stringResource(Res.string.network_open_settings)) }
            } else {
                Text(stringResource(Res.string.network_reason))
                Button(onClick = effects::requestNetworkAccess) { Text(stringResource(Res.string.network_allow)) }
            }
        }
    }
}

@Composable
private fun Paired(
    robots: List<PairedRobot>,
    onOpen: (PairedRobot) -> Unit,
) {
    if (robots.isEmpty()) {
        return
    }
    SectionTitle(stringResource(Res.string.connect_paired))
    robots.forEach { robot -> RobotCard(robot.name, robot.host) { onOpen(robot) } }
}

@Composable
private fun Found(
    state: ConnectUiState,
    onOpen: (DiscoveredRobot) -> Unit,
) {
    SectionTitle(stringResource(Res.string.connect_found))
    state.found.forEach { robot -> RobotCard(robot.name, robot.host) { onOpen(robot) } }
    when {
        state.discoveryError != null -> {
            Text(stringResource(state.discoveryError.text))
        }

        state.notFound -> {
            Text(stringResource(Res.string.connect_not_found))
            Text(stringResource(Res.string.connect_use_address))
        }

        state.found.isEmpty() && state.searching -> {
            Text(stringResource(Res.string.connect_searching))
        }
    }
}

@Composable
private fun RobotCard(
    name: String,
    host: String,
    onOpen: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(host, style = MaterialTheme.typography.bodySmall)
            Button(onClick = onOpen) { Text(stringResource(Res.string.connect_open)) }
        }
    }
}

@Composable
private fun Address(
    state: ConnectUiState,
    viewModel: ConnectViewModel,
) {
    OutlinedTextField(
        value = state.address,
        onValueChange = viewModel::setAddress,
        label = { Text(stringResource(Res.string.connect_address)) },
        placeholder = { Text(stringResource(Res.string.connect_address_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    ErrorText(state.error)
    OutlinedButton(onClick = viewModel::openAddress, enabled = !state.checking && state.address.isNotBlank()) {
        Text(stringResource(if (state.checking) Res.string.connect_checking else Res.string.connect_by_address))
    }
}
