package com.fujiang.answer

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fujiang.answer.data.Db
import com.fujiang.answer.data.TemplateRepo
import com.fujiang.answer.databinding.ActivityMainBinding
import com.fujiang.answer.service.AnswerService
import com.fujiang.answer.ui.FloatingBall
import com.fujiang.answer.ui.PermissionGate
import com.fujiang.answer.tiku.DeepSeekSource
import com.fujiang.answer.util.LogX
import com.fujiang.answer.util.Settings
import java.io.File

/**
 * 主页：授权引导、模板管理、题库配置、启动入口。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: Settings
    private lateinit var repo: TemplateRepo
    private lateinit var db: Db
    private lateinit var ball: FloatingBall

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            startAnswerService(result.resultCode, data)
        } else {
            toast("未授予屏幕捕获，无法启动")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        LogX.init(this)
        settings = Settings(this)
        repo = TemplateRepo(this)
        db = Db.get(this)
        ball = FloatingBall(this)

        bindActions()
        loadTemplates()
        restoreSettings()
        refreshStats()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun bindActions() {
        binding.btnOverlay.setOnClickListener {
            if (PermissionGate.hasOverlay(this)) toast("已授权")
            else PermissionGate.openOverlaySettings(this)
        }
        binding.btnAccess.setOnClickListener {
            if (PermissionGate.hasAccessibility(this)) toast("已授权")
            else PermissionGate.openAccessibilitySettings(this)
        }
        binding.btnReload.setOnClickListener { loadTemplates() }

        binding.btnStart.setOnClickListener { startFlow() }
        binding.btnStop.setOnClickListener { stopFlow() }

        binding.btnExport.setOnClickListener { exportCsv() }

        binding.rgLevel.setOnCheckedChangeListener { _, id ->
            settings.autoLevel = when (id) {
                R.id.rbL1 -> Settings.LEVEL_L1
                R.id.rbL2 -> Settings.LEVEL_L2
                else -> Settings.LEVEL_L3
            }
        }

        binding.etToken.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveToken()
        }

        // ---- DeepSeek AI ----
        binding.cbAiFix.setOnCheckedChangeListener { _, checked ->
            settings.useAiFix = checked
            refreshCacheInfo()
        }
        binding.cbAiDirect.setOnCheckedChangeListener { _, checked ->
            settings.useAiDirect = checked
            refreshCacheInfo()
        }
        binding.cbAiOnly.setOnCheckedChangeListener { _, checked ->
            settings.forceAiOnly = checked
            refreshCacheInfo()
        }
        binding.etAiKey.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveAiKey()
        }
        binding.btnAiTest.setOnClickListener { testAiConnection() }
    }

    private fun saveAiKey() {
        val k = binding.etAiKey.text.toString().trim()
        if (k.isNotEmpty() && !k.startsWith("sk-")) {
            toast("Key 应该以 sk- 开头")
            return
        }
        settings.deepseekKey = k
        binding.tvAiStatus.text = if (k.isBlank()) "未配置 Key" else "已配置，点「测试连接」验证"
    }

    private fun testAiConnection() {
        saveAiKey()
        val key = settings.deepseekKey
        if (key.isBlank()) {
            toast("先填 DeepSeek Key")
            return
        }
        binding.tvAiStatus.text = "正在测试…"
        binding.btnAiTest.isEnabled = false

        Thread {
            val ok = runCatching {
                kotlinx.coroutines.runBlocking {
                    DeepSeekSource(
                        apiKey = key,
                        baseUrl = settings.deepseekBaseUrl,
                        model = settings.deepseekModel
                    ).ping()
                }
            }.getOrDefault(false)

            runOnUiThread {
                binding.btnAiTest.isEnabled = true
                binding.tvAiStatus.text = if (ok) "✓ 连接正常（模型 ${settings.deepseekModel}）"
                else "✗ 连接失败，检查 Key 或网络"
            }
        }.start()
    }

    private fun saveToken() {
        val t = binding.etToken.text.toString().trim()
        if (t.isNotEmpty() && t.length != 10) {
            toast("Token 必须是 10 位")
            return
        }
        settings.wannengToken = t
        settings.usePaidSource = t.length == 10
        refreshCacheInfo()
    }

    private fun restoreSettings() {
        binding.etToken.setText(settings.wannengToken)
        binding.etAiKey.setText(settings.deepseekKey)
        binding.cbAiFix.isChecked = settings.useAiFix
        binding.cbAiDirect.isChecked = settings.useAiDirect
        binding.cbAiOnly.isChecked = settings.forceAiOnly
        binding.tvAiStatus.text = if (settings.deepseekKey.isBlank()) "未配置 Key" else "已配置 Key"
        when (settings.autoLevel) {
            Settings.LEVEL_L1 -> binding.rbL1.isChecked = true
            Settings.LEVEL_L2 -> binding.rbL2.isChecked = true
            else -> binding.rbL3.isChecked = true
        }
        refreshCacheInfo()
    }

    private fun refreshPermissions() {
        val overlay = PermissionGate.hasOverlay(this)
        val access = PermissionGate.hasAccessibility(this)

        binding.tvOverlay.text = "悬浮窗：" + if (overlay) "已授权" else "未授权"
        binding.tvAccess.text = "无障碍：" + if (access) "已授权" else "未授权"
        binding.tvCapture.text = "屏幕捕获：启动时授权"

        binding.btnOverlay.text = if (overlay) "已完成" else "去开启"
        binding.btnAccess.text = if (access) "已完成" else "去开启"

        val ready = overlay && access
        binding.tvStatus.text = if (ready) {
            "第 1、2 步就绪 · 点击启动会请求第 3 步（屏幕捕获）"
        } else {
            "请先完成悬浮窗与无障碍授权"
        }
        binding.btnStart.isEnabled = true
    }

    private fun loadTemplates() {
        val list = repo.loadAll()
        if (list.isEmpty()) {
            binding.tvTemplates.text = "未加载到模板\n" +
                    repo.lastErrors.joinToString("\n") { "· ${it.file}: ${it.reason}" }
        } else {
            val ok = list.joinToString("\n") { "· ${it.name}（${it.packages.firstOrNull().orEmpty()}）" }
            val err = repo.lastErrors.takeIf { it.isNotEmpty() }
                ?.joinToString("\n") { "✗ ${it.file}: ${it.reason}" }
            binding.tvTemplates.text = ok + if (err != null) "\n$err" else ""
        }
    }

    private fun refreshCacheInfo() {
        binding.tvCache.text = buildString {
            append("本地缓存：${db.cacheCount()} 题")
            append(" · 免费源：${if (settings.useFreeSources) "开" else "关"}")
            append(" · 付费源：${if (settings.usePaidSource) "开" else "关"}")
            append(" · AI：${if (settings.forceAiOnly) "纯AI" else if (settings.aiEnabled()) "开" else "关"}")
        }
    }

    private fun startFlow() {
        if (!PermissionGate.hasOverlay(this)) {
            toast("先开启悬浮窗")
            PermissionGate.openOverlaySettings(this)
            return
        }
        if (!PermissionGate.hasAccessibility(this)) {
            toast("先开启无障碍")
            PermissionGate.openAccessibilitySettings(this)
            return
        }
        saveToken()
        PermissionGate.requestProjection(this) { intent ->
            projectionLauncher.launch(intent)
        }
    }

    private fun startAnswerService(resultCode: Int, data: Intent) {
        val intent = Intent(this, AnswerService::class.java).apply {
            action = AnswerService.ACTION_START
            putExtra(AnswerService.EXTRA_RESULT_CODE, resultCode)
            putExtra(AnswerService.EXTRA_RESULT_DATA, data)
        }
        ContextCompat.startForegroundService(this, intent)

        AnswerService.stateListener = { state -> ball.setState(state) }
        AnswerService.messageListener = { msg ->
            runOnUiThread { binding.tvStatus.text = msg }
        }

        ball.onClick = { toast("状态：${binding.tvStatus.text}") }
        ball.onLongPress = { stopFlow() }
        ball.show()

        binding.btnStart.visibility = android.view.View.GONE
        binding.btnStop.visibility = android.view.View.VISIBLE
        binding.tvStatus.text = "运行中 · 打开目标 App 即可"
        toast("已启动，悬浮球已出现")
    }

    private fun stopFlow() {
        startService(Intent(this, AnswerService::class.java).apply {
            action = AnswerService.ACTION_STOP
        })
        ball.hide()
        binding.btnStart.visibility = android.view.View.VISIBLE
        binding.btnStop.visibility = android.view.View.GONE
        binding.tvStatus.text = "已停止"
        refreshStats()
    }

    private fun refreshStats() {
        val s = db.todayStats()
        binding.tvStats.text = "今日：${s.total} 题 · ${s.credits} 积分 · 平均 ${s.avgCostMs}ms"
    }

    private fun exportCsv() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val file = File(dir, "run-log-${System.currentTimeMillis()}.csv")
        val rows = runCatching { db.exportCsv(file) }.getOrDefault(0)
        if (rows > 0) toast("已导出 $rows 行：\n${file.absolutePath}")
        else toast("没有可导出的记录")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        ball.hide()
        super.onDestroy()
    }
}
