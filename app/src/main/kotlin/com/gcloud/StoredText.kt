package com.gcloud

import android.content.Context
import android.content.res.Configuration
import org.json.JSONArray
import org.json.JSONException
import java.util.Locale

/** Journals retain both renderings so a saved notice follows the app's current language. */
internal fun Context.storeText(render: (Context) -> String): String = JSONArray().apply {
    for (locale in listOf(Locale.GERMAN, Locale.ENGLISH)) {
        val configuration = Configuration(resources.configuration).apply { setLocale(locale) }
        put(render(createConfigurationContext(configuration)))
    }
}.toString()

internal fun Context.readStoredText(value: String, legacyFallback: String): String {
    val english = resources.configuration.locales[0].language == Locale.ENGLISH.language
    return try {
        JSONArray(value).getString(if (english) 1 else 0)
    } catch (_: JSONException) {
        if (english) legacyFallback else value
    }
}
