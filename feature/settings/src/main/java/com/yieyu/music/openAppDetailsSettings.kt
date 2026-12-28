package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings


internal fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    runCatching { context.startActivity(intent) }
}
