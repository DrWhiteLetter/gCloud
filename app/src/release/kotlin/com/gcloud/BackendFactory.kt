package com.gcloud

import com.gcloud.icloud.AppleClient

internal const val SESSION_SLOT = "apple"

internal fun createBackend(app: GCloudApplication): Backend {
    val apple = AppleClient(app.sessionStore)
    return Backend(apple, apple)
}
