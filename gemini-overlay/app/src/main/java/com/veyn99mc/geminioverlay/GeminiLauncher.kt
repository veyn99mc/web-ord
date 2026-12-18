package com.veyn99mc.geminioverlay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

object GeminiLauncher {
    const val PKG_BARD = "com.google.android.apps.bard"
    const val PKG_GOOGLE = "com.google.android.googlequicksearchbox"

    /** Danh dau "vua duoc goi" de accessibility biet ma cham mic. */
    fun arm(context: Context) {
        context.getSharedPreferences("overlay", Context.MODE_PRIVATE)
            .edit().putLong("armed_at", System.currentTimeMillis()).apply()
    }

    fun launch(context: Context) {
        arm(context)
        val pm = context.packageManager
        val bard = pm.getLaunchIntentForPackage(PKG_BARD)
        if (bard != null) {
            bard.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(bard)
            return
        }
        // Du phong: app Google (Gemini nam trong do o nhieu may)
        val google = pm.getLaunchIntentForPackage(PKG_GOOGLE)
        if (google != null) {
            google.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(google)
            Toast.makeText(context, "Chua co app Gemini rieng, mo app Google thay the", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://gemini.google.com"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(web)
        } catch (e: Exception) {
            Toast.makeText(context, "Khong tim thay Gemini tren may", Toast.LENGTH_LONG).show()
        }
    }
}
