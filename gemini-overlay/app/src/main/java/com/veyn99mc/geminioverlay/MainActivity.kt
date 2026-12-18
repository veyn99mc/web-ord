package com.veyn99mc.geminioverlay

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var statusAssistant: TextView
    private lateinit var statusAccess: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }
        fun title(t: String, size: Float, color: String = "#FFFFFF", bold: Boolean = false) =
            TextView(this).apply {
                text = t; textSize = size; setTextColor(Color.parseColor(color))
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(0, pad / 2, 0, pad / 3)
            }
        fun btn(t: String, action: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1B6AC9"))
            val lp = LinearLayout.LayoutParams(-1, -2)
            lp.topMargin = pad / 2; layoutParams = lp
            setOnClickListener { action() }
        }

        root.addView(title("GEMINI OVERLAY", 26f, bold = true))
        root.addView(title("Đè lên Jovi/Blue AI: bấm giữ nút nguồn hoặc vuốt góc là gọi Gemini, tự chạm mic. Không nghe nền, mic chỉ mở khi bạn gọi.", 15f, "#B8C4CE"))

        root.addView(title("Bước 1 · Đặt làm trợ lý mặc định", 18f, bold = true))
        statusAssistant = title("", 15f, "#8FE3A8"); root.addView(statusAssistant)
        root.addView(btn("Đặt Gemini Overlay làm trợ lý mặc định") { requestAssistantRole() })

        root.addView(title("Bước 2 · Bật trợ năng chạm mic", 18f, bold = true))
        root.addView(title("Chỉ chạm nút mic trong Gemini sau khi bạn gọi. Không đọc nội dung khác.", 15f, "#B8C4CE"))
        statusAccess = title("", 15f, "#8FE3A8"); root.addView(statusAccess)
        root.addView(btn("Mở cài đặt Trợ năng") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Tìm Gemini Overlay - chạm mic rồi bật lên", Toast.LENGTH_LONG).show()
        })

        root.addView(title("Bước 3 · Thử gọi", 18f, bold = true))
        root.addView(btn("Gọi Gemini ngay") { GeminiLauncher.launch(this) })
        root.addView(title("Dự phòng: thêm ô \"Gọi Gemini\" vào Quick Settings (vuốt thanh thông báo, bấm sửa ô). Nếu OriginOS không cho đổi trợ lý mặc định, dùng ô này hoặc biểu tượng app.", 14f, "#B8C4CE"))
        root.addView(title("Độ trễ chạm mic sau khi Gemini mở:", 15f, "#B8C4CE"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for ((label, ms) in listOf("0ms" to 0L, "350ms" to 350L, "700ms" to 700L)) {
            row.addView(Button(this).apply {
                text = label; isAllCaps = false
                setOnClickListener {
                    getSharedPreferences("overlay", MODE_PRIVATE).edit().putLong("tap_delay", ms).apply()
                    Toast.makeText(this@MainActivity, "Độ trễ chạm mic: $label", Toast.LENGTH_SHORT).show()
                }
            })
        }
        root.addView(row)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        statusAssistant.text = if (isDefaultAssistant()) "✓ Đã là trợ lý mặc định" else "Chưa đặt làm trợ lý mặc định"
        statusAssistant.setTextColor(Color.parseColor(if (isDefaultAssistant()) "#8FE3A8" else "#FFC46B"))
        statusAccess.text = if (isAccessibilityOn()) "✓ Trợ năng đã bật" else "Chưa bật trợ năng"
        statusAccess.setTextColor(Color.parseColor(if (isAccessibilityOn()) "#8FE3A8" else "#FFC46B"))
    }

    private fun isDefaultAssistant(): Boolean {
        val rm = getSystemService(RoleManager::class.java)
        if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
        val assistant = Settings.Secure.getString(contentResolver, "assistant") ?: ""
        val voice = Settings.Secure.getString(contentResolver, "voice_interaction_service") ?: ""
        return assistant.contains(packageName) || voice.contains(packageName)
    }

    private fun isAccessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.contains(packageName)
    }

    private fun requestAssistantRole() {
        val rm = getSystemService(RoleManager::class.java)
        if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
            try {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT), 42)
                return
            } catch (e: Exception) { /* roi xuong cai dat */ }
        }
        val intents = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            try { startActivity(i); return } catch (e: Exception) { }
        }
    }
}

class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GeminiLauncher.launch(this)
        finish()
    }
}
