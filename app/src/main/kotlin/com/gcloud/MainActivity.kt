package com.gcloud

import androidx.compose.ui.res.stringResource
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
import androidx.core.content.IntentCompat
import android.net.Uri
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
        if (savedInstanceState == null) receiveSharedFiles(intent)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveSharedFiles(intent)
    }

    private fun receiveSharedFiles(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val files = try {
            val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            } else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            val clip = intent.clipData
            (streams + List(clip?.itemCount ?: 0) { clip?.getItemAt(it)?.uri }.filterNotNull())
                .distinct()
                .filter { it.scheme == "content" && it.authority?.startsWith("$packageName.") == false }
        } catch (_: RuntimeException) {
            emptyList()
        }
        model.receiveSharedFiles(files)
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
            startActivity(if (share) Intent.createChooser(intent, getString(R.string.share_file_title)) else intent)
            null
        } catch (_: ActivityNotFoundException) {
            getString(R.string.no_handler)
        } catch (_: SecurityException) {
            getString(R.string.temp_file_missing)
        } catch (_: IllegalArgumentException) {
            getString(R.string.temp_file_missing)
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
            if (state.page == AccountPage.Checking) AccountCard(stringResource(R.string.restore_session)) {
                if (state.accountBusy) CircularProgressIndicator()
                state.accountMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    state.accountDiagnosis?.let { diagnostic -> CopyDiagnosis(diagnostic) }
                    Button(onClick = model::restore, enabled = !state.accountBusy) { Text(stringResource(R.string.try_again)) }
                    TextButton(onClick = model::logout, enabled = !state.accountBusy) { Text(stringResource(R.string.sign_out)) }
                }
                TextButton(onClick = { showOffline = true }) { Text(stringResource(R.string.offline_files)) }
                TextButton(onClick = onPrivacy) { Text(stringResource(R.string.privacy)) }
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
    AccountCard(stringResource(R.string.sign_in_title)) {
        if (BuildConfig.DEBUG) {
            Text(stringResource(R.string.demo_sign_in))
        } else {
            Text(stringResource(R.string.sign_in_privacy))
        }
        OutlinedTextField(
            username, { username = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.apple_account)) },
            enabled = !state.accountBusy, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.password)) },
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
        ) { Text(stringResource(if (state.accountDiagnosis == null) R.string.sign_in else R.string.sign_in_again)) }
        TextButton(onClick = onOffline, enabled = !state.accountBusy) { Text(stringResource(R.string.offline_files)) }
        TextButton(onClick = onPrivacy) { Text(stringResource(R.string.privacy)) }
    }
}

@Composable
private fun CodeScreen(state: DriveState, model: DriveViewModel, onPrivacy: () -> Unit) {
    var code by remember { mutableStateOf("") }
    BackHandler(onBack = model::cancelSignIn)
    AccountCard(stringResource(R.string.two_factor)) {
        val phones = when (val challenge = state.challenge) {
            is TwoFactorChallenge.Device -> {
                val deviceLabel = stringResource(R.string.trusted_device)
                TextButton(enabled = !state.accountBusy, onClick = {
                    code = ""
                    model.requestCode(null, deviceLabel)
                }) { Text(stringResource(R.string.request_device_code)) }
                challenge.phones
            }
            is TwoFactorChallenge.Sms -> challenge.phones
            null -> emptyList()
        }
        if (state.challenge is TwoFactorChallenge.Sms && phones.isEmpty()) {
            Text(stringResource(R.string.no_trusted_phone))
        }
        for (phone in phones) {
            val smsLabel = stringResource(R.string.sms_to, phone.label)
            TextButton(enabled = !state.accountBusy, onClick = {
                code = ""
                model.requestCode(phone.id, smsLabel)
            }) { Text(stringResource(R.string.sms_to, phone.label)) }
        }
        state.codeDestination?.let { destination ->
            Text(stringResource(R.string.code_requested, destination))
            OutlinedTextField(
                code, { code = it.filter { char -> char in '0'..'9' }.take(6) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.code_label)) }, singleLine = true, enabled = !state.accountBusy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
            Button(enabled = code.length == 6 && !state.accountBusy, onClick = {
                val secret = code.toCharArray()
                code = ""
                model.verifyCode(secret)
            }) { Text(stringResource(R.string.verify_code)) }
        }
        AccountStatus(state)
        TextButton(onClick = model::cancelSignIn) { Text(stringResource(R.string.cancel_sign_in)) }
        TextButton(onClick = onPrivacy) { Text(stringResource(R.string.privacy)) }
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
        title = { Text(stringResource(R.string.privacy)) },
        text = { Text(notice, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close_action)) } },
    )
}

@Composable
private fun AccountStatus(state: DriveState) {
    state.accountMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    state.accountDiagnosis?.let { CopyDiagnosis(it) }
    if (state.accountBusy) CircularProgressIndicator()
}
