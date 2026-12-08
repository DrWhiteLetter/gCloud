package com.gcloud

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FailureReason
import com.gcloud.icloud.ProtocolFailure
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalizedFeedbackTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun englishChangeDialogShowsAndRunsItsStatusAction() {
        val english = context(Locale.ENGLISH)
        val checked = AtomicBoolean()
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides english,
                LocalConfiguration provides english.resources.configuration,
            ) {
                MaterialTheme {
                    ChangeDialog(
                        ChangeReport("Upload", pending = listOf(WriteCheck("Report.txt") { false })),
                        close = {},
                        onCheck = { checked.set(true) },
                    )
                }
            }
        }
        compose.onNodeWithText("Report.txt · outcome unclear").assertIsDisplayed()
        compose.onNodeWithText("Check status").performClick()
        compose.runOnIdle { assertTrue(checked.get()) }
    }

    @Test
    fun diagnosticsAreLocalizedAndDoNotDiscloseTheExceptionMessage() {
        val failure = ProtocolFailure("private.txt https://example.invalid/?token=test", 400, FailureReason.InvalidCode)
        val english = failure.feedback(context(Locale.ENGLISH), "Sign in")
        val german = failure.feedback(context(Locale.GERMAN), "Anmelden")
        assertTrue(english.message.contains("The verification code is invalid"))
        assertTrue(german.message.contains("Der Bestätigungscode ist ungültig"))
        assertTrue(english.diagnostic.contains("HTTP: 400"))
        assertTrue(english.diagnostic.contains("App version:"))
        assertFalse(english.message.contains("private.txt"))
        assertFalse(english.diagnostic.contains("token="))
    }

    @Test
    fun trashDialogLocalizesFailureAfterLanguageChangeWithoutDisclosingRawDetails() {
        val english = context(Locale.ENGLISH)
        val german = context(Locale.GERMAN)
        val locale = mutableStateOf(english)
        val raw = "private.txt https://example.invalid/?token=test"
        val loadEntries: suspend () -> List<DriveItem> = { throw ProtocolFailure(raw, 503) }
        compose.setContent {
            val current = locale.value
            CompositionLocalProvider(
                LocalContext provides current,
                LocalConfiguration provides current.resources.configuration,
            ) {
                MaterialTheme { TrashBrowserDialog(loadEntries, restoreEntry = {}, close = {}) }
            }
        }
        compose.onNodeWithText("Read trash · Apple service HTTP 503 · The Apple service could not complete the request.")
            .assertIsDisplayed()
        compose.onNodeWithText("private.txt", substring = true).assertDoesNotExist()
        compose.onNodeWithText("example.invalid", substring = true).assertDoesNotExist()
        compose.runOnIdle { locale.value = german }
        compose.onNodeWithText("Papierkorb lesen", substring = true).assertIsDisplayed()
        compose.onNodeWithText("private.txt", substring = true).assertDoesNotExist()
        compose.onNodeWithText("example.invalid", substring = true).assertDoesNotExist()
    }

    @Test
    fun savedOfflineNoticeFollowsTheCurrentLanguage() {
        val german = context(Locale.GERMAN)
        val english = context(Locale.ENGLISH)
        val saved = german.storeText { it.getString(R.string.offline_check_failed) }
        assertTrue(german.readStoredText(saved, "").contains("Versionsprüfung fehlgeschlagen"))
        assertTrue(english.readStoredText(saved, "").contains("Version check failed"))
        assertFalse(english.readStoredText("Alte deutsche Meldung", "Unavailable").contains("deutsche"))
    }

    private fun context(locale: Locale): Context {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(target.resources.configuration).apply { setLocale(locale) }
        return target.createConfigurationContext(configuration)
    }
}
