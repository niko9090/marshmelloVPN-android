package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.BuildConfig
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.MarshmallowMood
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.data.SignInRequest

/**
 * Primo avvio (e «Cambia account…»): accesso o registrazione con il codice, nome del telefono, oppure «Importa file di
 * configurazione». Le chiavi della VPN nascono sul telefono.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(vm: AppViewModel, onImport: () -> Unit, onCancel: (() -> Unit)?) {
    val prefill = vm.prefill
    var register by rememberSaveable { mutableStateOf(false) }
    var server by rememberSaveable { mutableStateOf(prefill.serverUrl.ifEmpty { if (vm.changingAccount) "" else vm.serverUrl }) }
    var user by rememberSaveable { mutableStateOf(prefill.username) }
    var password by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf(prefill.registrationCode) }
    var phone by rememberSaveable { mutableStateOf(vm.phoneName) }

    // «Nome già usato»: il primo nome libero entra nel campo, l'utente può cambiarlo.
    LaunchedEffect(vm.phoneSuggestion) {
        vm.phoneSuggestion?.let {
            phone = it
            vm.phoneSuggestion = null
        }
    }

    LaunchedEffect(prefill) {
        if (prefill.serverUrl.isNotEmpty()) server = prefill.serverUrl
        if (prefill.username.isNotEmpty()) user = prefill.username
        if (prefill.registrationCode.isNotEmpty()) {
            code = prefill.registrationCode
            register = true
        }
    }

    val busy = vm.busy
    val phoneOk = DeviceNames.isValid(phone.trim())
    val canGo = busy == null && server.isNotBlank() && user.isNotBlank() && password.isNotEmpty() && phoneOk

    fun go() {
        if (!canGo) return
        vm.signIn(SignInRequest(server, user, password, phone.trim(), register, code.takeIf { register }))
    }

    Column(
        // Bordo a bordo (obbligatorio da Android 15): niente sotto barra di stato, barra di navigazione e tastiera.
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BouncingMarshmallow(MarshmallowMood.Felice, 112.dp, bounceKey = register, brand = true)
        Text(PlanciaText.windowTitle(BuildConfig.VERSION_NAME), style = MaterialTheme.typography.headlineSmall)
        Text(
            if (vm.changingAccount) "Entra in un altro account: il telefono riceve chiavi nuove e viene registrato lì."
            else "La VPN per raggiungere i tuoi PC da qualsiasi posto. Entra con il tuo account o importa il file di configurazione.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (prefill.message.isNotEmpty()) {
            Text(prefill.message, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center)
        }

        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(selected = !register, onClick = { register = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Accedi") }
            SegmentedButton(selected = register, onClick = { register = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Registrati") }
        }

        OutlinedTextField(
            value = server, onValueChange = { server = it }, label = { Text("Indirizzo del server") },
            placeholder = { Text("vpn.example.com:8443") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = user, onValueChange = { user = it }, label = { Text("Nome utente") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
        )
        if (register) {
            OutlinedTextField(
                value = code, onValueChange = { code = it }, label = { Text("Codice di registrazione") },
                supportingText = { Text("Te lo dà chi gestisce il server (se il server lo chiede).") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = phone, onValueChange = { phone = it }, label = { Text("Nome del telefono nella rete") }, singleLine = true,
            isError = !phoneOk,
            supportingText = { Text(if (phoneOk) "Così lo vedranno i PC." else "Solo lettere senza accenti, numeri, spazi, - _ . (al massimo 64).") },
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        )

        vm.setupError?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }

        if (busy != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(busy)
            }
        }

        Button(onClick = { go() }, enabled = canGo, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(if (register) "Registrati" else "Accedi")
        }
        OutlinedButton(onClick = onImport, enabled = busy == null, modifier = Modifier.fillMaxWidth()) {
            Text("Importa file di configurazione")
        }
        if (onCancel != null) {
            TextButton(onClick = onCancel, enabled = busy == null) { Text("Annulla") }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Al server va solo la chiave pubblica del telefono; password e chiave privata restano cifrate qui.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
