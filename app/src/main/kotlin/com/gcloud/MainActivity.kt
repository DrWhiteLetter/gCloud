package com.gcloud

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.gcloud.icloud.TwoFactorChallenge

class MainActivity : ComponentActivity() {
    private val model by viewModels<DriveViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val dark = when (state.appearance) {
                Appearance.System -> isSystemInDarkTheme()
                Appearance.Light -> false
                Appearance.Dark -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                Surface(Modifier.fillMaxSize()) {
                    var showPrivacy by remember { mutableStateOf(false) }
                    GCloudNavigation(state, model, ::sendFile) { showPrivacy = true }
                    if (showPrivacy) PrivacyDialog { showPrivacy = false }
                }
            }
        }
    }

    private fun sendFile(file: LocalDownload, share: Boolean): String? {
        return try {
            val type = contentResolver.getType(file.uri) ?: "application/octet-stream"
            val intent = if (share) {
                Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, file.uri)
            } else {
                Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, type)
            }.apply {
                clipData = ClipData.newRawUri(file.name, file.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(if (share) Intent.createChooser(intent, "Datei teilen") else intent)
            null
        } catch (_: ActivityNotFoundException) {
            "Auf diesem Gerät ist keine passende App installiert."
        } catch (_: SecurityException) {
            "Die lokale Datei ist nicht mehr verfügbar. Lade sie erneut herunter."
        } catch (_: IllegalArgumentException) {
            "Die lokale Datei ist nicht mehr verfügbar. Lade sie erneut herunter."
        }
    }
}

private val lightColors = lightColorScheme(
    primary = Color(0xFF235DA7), onPrimary = Color.White,
    primaryContainer = Color(0xFFD8E6FF), onPrimaryContainer = Color(0xFF103764),
    surface = Color(0xFFF9F9FF), surfaceContainer = Color(0xFFEDEFF8),
)
private val darkColors = darkColorScheme(
    primary = Color(0xFFA9C8FF), onPrimary = Color(0xFF00305F),
    primaryContainer = Color(0xFF164777), onPrimaryContainer = Color(0xFFD8E6FF),
    surface = Color(0xFF11141D), surfaceContainer = Color(0xFF202532),
)

@Composable
private fun GCloudNavigation(
    state: DriveState,
    model: DriveViewModel,
    sendFile: (LocalDownload, Boolean) -> String?,
    onPrivacy: () -> Unit,
) {
    val nav = rememberNavController()
    var showOffline by remember { mutableStateOf(false) }
    LaunchedEffect(state.page) {
        if (state.page == AccountPage.SignIn || state.page == AccountPage.Code) showOffline = false
        if (nav.currentDestination?.route != state.page.name) {
            nav.navigate(state.page.name) {
                popUpTo(nav.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
    NavHost(nav, startDestination = AccountPage.Checking.name, modifier = Modifier.safeDrawingPadding().imePadding()) {
        composable(AccountPage.Checking.name) {
            if (state.page == AccountPage.Checking) AccountCard("Sitzung wiederherstellen") {
                if (state.accountBusy) CircularProgressIndicator()
                state.accountMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    state.accountDiagnosis?.let { diagnostic -> CopyDiagnosis(diagnostic) }
                    Button(onClick = model::restore, enabled = !state.accountBusy) { Text("Erneut versuchen") }
                    TextButton(onClick = model::logout, enabled = !state.accountBusy) { Text("Lokal abmelden") }
                }
                TextButton(onClick = { showOffline = true }) { Text("Offline-Dateien") }
                TextButton(onClick = onPrivacy) { Text("Datenschutz") }
            }
        }
        composable(AccountPage.SignIn.name) {
            if (state.page == AccountPage.SignIn) SignInScreen(state, model, onPrivacy) { showOffline = true }
        }
        composable(AccountPage.Code.name) {
            if (state.page == AccountPage.Code) CodeScreen(state, model, onPrivacy)
        }
        composable(AccountPage.Drive.name) {
            if (state.page == AccountPage.Drive) DriveScreen(state, model, sendFile, onPrivacy) { showOffline = true }
        }
    }
    if (showOffline) {
        OfflineDialog(sendFile, onSignIn = if (state.page != AccountPage.SignIn) model::reauthenticate else null, locationHint = { id ->
            state.items.firstOrNull { it.id == id }?.let(state::offlineLocation)
        }) { showOffline = false }
    }
}

@Composable
private fun AccountCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("gCloud", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                Text(title, style = MaterialTheme.typography.headlineSmall)
                content()
            }
        }
    }
}

@Composable
private fun SignInScreen(state: DriveState, model: DriveViewModel, onPrivacy: () -> Unit, onOffline: () -> Unit) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AccountCard("Mit Apple Account anmelden") {
        if (BuildConfig.DEBUG) {
            Text("Demo mit Testdaten. Gib beliebige Testdaten und einen sechsstelligen Code ein.")
        } else {
            Text("gCloud verarbeitet dein Passwort auf dem Gerät. Kontodaten und Anmeldenachweise gehen direkt per HTTPS an Apple.")
        }
        OutlinedTextField(
            username, { username = it }, Modifier.fillMaxWidth(), label = { Text("Apple Account") },
            enabled = !state.accountBusy, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Passwort") },
            enabled = !state.accountBusy, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        AccountStatus(state)
        Button(
            enabled = !state.accountBusy && username.isNotBlank() && password.isNotEmpty(),
            onClick = {
                val secret = password.toCharArray()
                password = ""
                model.login(username, secret)
            },
        ) { Text(if (state.accountDiagnosis == null) "Anmelden" else "Erneut anmelden") }
        TextButton(onClick = onOffline, enabled = !state.accountBusy) { Text("Offline-Dateien") }
        TextButton(onClick = onPrivacy) { Text("Datenschutz") }
    }
}

@Composable
private fun CodeScreen(state: DriveState, model: DriveViewModel, onPrivacy: () -> Unit) {
    var code by remember { mutableStateOf("") }
    BackHandler { if (!state.accountBusy) model.logout() }
    AccountCard("Zwei-Faktor-Authentifizierung") {
        val phones = when (val challenge = state.challenge) {
            is TwoFactorChallenge.Device -> {
                TextButton(enabled = !state.accountBusy, onClick = {
                    code = ""
                    model.requestCode(null, "vertrauenswürdiges Gerät")
                }) { Text("Gerätecode anfordern") }
                challenge.phones
            }
            is TwoFactorChallenge.Sms -> challenge.phones
            null -> emptyList()
        }
        if (state.challenge is TwoFactorChallenge.Sms && phones.isEmpty()) {
            Text("Apple hat keine erreichbare vertrauenswürdige Telefonnummer gemeldet.")
        }
        for (phone in phones) {
            TextButton(enabled = !state.accountBusy, onClick = {
                code = ""
                model.requestCode(phone.id, "SMS an ${phone.label}")
            }) { Text("SMS an ${phone.label}") }
        }
        state.codeDestination?.let { destination ->
            Text("Code angefordert · $destination")
            OutlinedTextField(
                code, { code = it.filter { char -> char in '0'..'9' }.take(6) }, Modifier.fillMaxWidth(),
                label = { Text("Bestätigungscode") }, singleLine = true, enabled = !state.accountBusy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
            Button(enabled = code.length == 6 && !state.accountBusy, onClick = {
                val secret = code.toCharArray()
                code = ""
                model.verifyCode(secret)
            }) { Text("Code bestätigen") }
        }
        AccountStatus(state)
        TextButton(onClick = model::cancelSignIn) { Text("Anmeldung abbrechen") }
        TextButton(onClick = onPrivacy) { Text("Datenschutz") }
    }
}

@Composable
private fun PrivacyDialog(onDismiss: () -> Unit) {
    val resources = LocalContext.current.resources
    val notice = remember(resources) {
        resources.openRawResource(R.raw.privacy_notice).bufferedReader().use { it.readText().trim() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Datenschutz") },
        text = { Text(notice, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } },
    )
}

@Composable
private fun AccountStatus(state: DriveState) {
    state.accountMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    state.accountDiagnosis?.let { CopyDiagnosis(it) }
    if (state.accountBusy) CircularProgressIndicator()
}
