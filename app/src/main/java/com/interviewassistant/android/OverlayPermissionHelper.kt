package com.interviewassistant.android

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

object OverlayPermissionHelper {
    fun canDrawOverlays(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            Settings.canDrawOverlays(context)
        } else {
            @Suppress("DEPRECATION")
            Settings.canDrawOverlays(context)
        }
    }

    fun requestOverlayPermission(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
            data = android.net.Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    }
}
