package io.github.livetrans.app

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.AdapterView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var apiKeyInput: EditText
    private lateinit var status: TextView
    private val vault by lazy { ApiKeyVault(this) }
    private var pendingSettings: String? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val key = apiKeyInput.text?.toString()?.trim().orEmpty()
            if (key.isBlank()) {
                status.text = "请先填写 Gemini API Key"
                return@registerForActivityResult
            }
            vault.save(key)
            val service = Intent(this, SubtitleForegroundService::class.java)
                .setAction(SubtitleForegroundService.ACTION_START)
                .putExtra(SubtitleForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SubtitleForegroundService.EXTRA_PROJECTION_DATA, data)
                .putExtra(SubtitleForegroundService.EXTRA_API_KEY, key)
            ContextCompat.startForegroundService(this, service)
            status.text = "正在启动音频采集与 Gemini 翻译服务…"
        } else {
            status.text = "未授予屏幕/音频采集权限"
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) requestProjection() else status.text = "需要通知权限来保持前台服务运行"
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) beginStartFlow() else status.text = "需要录音权限以启用系统播放音频采集"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticLogger.info(this, "MainActivity", "Application opened sdk=" + Build.VERSION.SDK_INT + " package=" + packageName)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(TextView(this).apply {
            text = "LiveTrans"
            textSize = 28f
        }, matchWidth())
        root.addView(TextView(this).apply {
            text = "全新 Gemini 4 实时语音翻译架构"
            textSize = 15f
            setPadding(0, dp(8), 0, dp(22))
        }, matchWidth())
        root.addView(TextView(this).apply {
            text = "Gemini API Key"
            textSize = 14f
        }, matchWidth())
        apiKeyInput = EditText(this).apply {
            hint = "粘贴 Gemini API Key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(vault.read().orEmpty())
        }
        root.addView(apiKeyInput, matchWidth())
        status = TextView(this).apply {
            text = "先填写 API Key，再授权媒体音频采集。"
            textSize = 13f
            setPadding(0, dp(16), 0, dp(16))
        }
        root.addView(status, matchWidth())
        root.addView(Button(this).apply {
            text = "授权并开始翻译"
            setOnClickListener { beginStartFlow() }
        }, matchWidth())
        root.addView(Button(this).apply {
            text = "停止翻译"
            setOnClickListener {
                startService(Intent(this@MainActivity, SubtitleForegroundService::class.java)
                    .setAction(SubtitleForegroundService.ACTION_STOP))
                status.text = "已发送停止指令"
            }
        }, matchWidth())
        root.addView(Button(this).apply {
            text = "导出诊断日志到 Download"
            setOnClickListener {
                runCatching { DiagnosticLogger.exportToDownloads(this@MainActivity) }
                    .onSuccess { name ->
                        status.text = "诊断日志已保存：Download/$name"
                        Toast.makeText(this@MainActivity, "已导出到 Download/$name", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { error ->
                        DiagnosticLogger.error(this@MainActivity, "Diagnostics", "Export failed", error)
                        status.text = "导出失败：" + error.message
                        Toast.makeText(this@MainActivity, "日志导出失败：" + error.message, Toast.LENGTH_LONG).show()
                    }
            }
        }, matchWidth())
        root.addView(Button(this).apply {
            text = "清除已保存的 API Key"
            setOnClickListener {
                vault.clear()
                apiKeyInput.setText("")
                status.text = "API Key 已清除"
            }
        }, matchWidth())
        val appearancePrefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        root.addView(TextView(this).apply {
            text = "字幕外观"
            textSize = 18f
            setPadding(0, dp(18), 0, dp(6))
        }, matchWidth())
        root.addView(TextView(this).apply {
            text = "字体大小"
            textSize = 13f
        }, matchWidth())
        val fontSizes = listOf("14", "16", "18", "20", "22", "24")
        val fontSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, fontSizes).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(fontSizes.indexOf(appearancePrefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "16")).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    appearancePrefs.edit().putString(SubtitleAppearancePrefs.FONT_SIZE, fontSizes[position]).apply()
                }
            }
        }
        root.addView(fontSpinner, matchWidth())
        root.addView(TextView(this).apply {
            text = "字体颜色"
            textSize = 13f
        }, matchWidth())
        val colorOptions = listOf(
            "白色" to "#FFFFFF",
            "暖黄色" to "#FFE66D",
            "青色" to "#70E1FF",
            "绿色" to "#8CFF9A",
        )
        val colorSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, colorOptions.map { it.first }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val savedColor = appearancePrefs.getString(SubtitleAppearancePrefs.FONT_COLOR, "#FFFFFF")
            setSelection(colorOptions.indexOfFirst { it.second.equals(savedColor, ignoreCase = true) }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    appearancePrefs.edit().putString(SubtitleAppearancePrefs.FONT_COLOR, colorOptions[position].second).apply()
                }
            }
        }
        root.addView(colorSpinner, matchWidth())
        root.addView(TextView(this).apply {
            text = "媒体切换会建立新的隔离会话；已完成字幕在重连时保留，切换媒体时按规则清理。音频只在检测到活动媒体会话后送入模型。"
            textSize = 12f
            setPadding(0, dp(24), 0, 0)
        }, matchWidth())
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "MainActivity onResume pendingSettings=$pendingSettings overlayAllowed=${OverlayPermissionCompat.hasPermission(this)} notificationListenerAllowed=${hasNotificationListenerAccess()}")
        when (pendingSettings) {
            "overlay" -> {
                if (OverlayPermissionCompat.hasPermission(this)) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    Log.w(TAG, "Overlay permission still denied after returning from settings")
                    status.text = "悬浮窗权限尚未确认。请开启后返回，再点击“授权并开始翻译”。"
                }
            }
            "notification" -> {
                if (hasNotificationListenerAccess()) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    status.text = "媒体通知访问权限尚未开启。请开启后返回，再点击“授权并开始翻译”。"
                }
            }
        }
    }


    private fun beginStartFlow() {
        if (SubtitleForegroundService.running) {
            status.text = "LiveTrans 已经在运行，无需重复授权。"
            return
        }
        val key = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (key.isBlank()) {
            status.text = "请先填写 Gemini API Key"
            return
        }
        vault.save(key)
        val overlayAllowed = OverlayPermissionCompat.hasPermission(this)
        val listenerAllowed = hasNotificationListenerAccess()
        Log.i(TAG, "Start flow permission check overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed package=$packageName")
        DiagnosticLogger.info(this, "Permissions", "Start requested overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed audioPermission=" + (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED))
        if (!overlayAllowed) {
            pendingSettings = "overlay"
            Log.w(TAG, "Launching overlay settings screen action=${Settings.ACTION_MANAGE_OVERLAY_PERMISSION} uri=package:$packageName")
            status.text = "请允许 LiveTrans 显示悬浮字幕"
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (!hasNotificationListenerAccess()) {
            pendingSettings = "notification"
            status.text = "请允许 LiveTrans 读取活动媒体会话"
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        }
        continueStartFlow()
    }

    private fun continueStartFlow() {
        if (SubtitleForegroundService.running) {
            status.text = "LiveTrans 已经在运行，无需重复授权。"
            return
        }
        val key = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (key.isBlank()) {
            status.text = "请先填写 Gemini API Key"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestProjection()
    }

    private fun hasNotificationListenerAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        val allowed = enabled.contains(packageName)
        Log.d(TAG, "Notification listener check allowed=$allowed settingContainsPackage=${enabled.contains(packageName)}")
        return allowed
    }

    private fun requestProjection() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = dp(10) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "LiveTransPermission"
    }
}
