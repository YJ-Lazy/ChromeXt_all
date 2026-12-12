package org.matrix.chromext.hook

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.*
import org.json.JSONObject
import org.matrix.chromext.utils.Log

/** Separate from script policies; only explicit, allowlisted settings are exchanged. */
internal object EnhancementConfig {
  val keys = linkedMapOf(
      "restriction" to "关闭夸克网址限制检测（实验性）",
      "cms" to "CMS 推广弹窗过滤",
      "web" to "网页推广弹窗过滤",
      "download" to "下载增强",
      "performance" to "启动性能诊断")
  private val endpoint = Uri.parse("content://org.matrix.chromext.diagnostics")
  private const val PREF = "browser_enhancement_v1"
  private const val APP = "org.matrix.chromext"
  private const val QUARK = "com.quark.browser"

  @Volatile private var flags = emptyMap<String, Boolean>()
  fun enabled(key: String) = flags[key] == true
  fun snapshot() = flags.toMap()
  private fun local(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
  fun provider(ctx: Context, caller: String, method: String, request: Bundle?): Bundle {
    require(caller == APP || caller == QUARK)
    val prefs = local(ctx)
    return when (method) {
      "enhancement_read" -> Bundle().apply {
        for (key in keys.keys) putBoolean(key, prefs.getBoolean(key, false))
        putLong("scan", prefs.getLong("scan", 0))
        putString("status", prefs.getString("status", "尚未收到夸克运行状态"))
        putLong("heartbeat", prefs.getLong("heartbeat", 0))
      }
      "enhancement_write" -> {
        val edit = prefs.edit()
        for (key in keys.keys) if (request?.containsKey(key) == true)
          edit.putBoolean(key, request.getBoolean(key))
        check(edit.commit())
        Bundle.EMPTY
      }
      "enhancement_scan" -> {
        check(prefs.edit().putLong("scan", System.currentTimeMillis()).commit())
        Bundle.EMPTY
      }
      "enhancement_status" -> {
        require(caller == QUARK)
        val status = request?.getString("status").orEmpty().take(8192)
        prefs.edit().putString("status", status).putLong("heartbeat", System.currentTimeMillis()).apply()
        Bundle.EMPTY
      }
      else -> error("Unknown enhancement operation")
    }
  }

  private fun call(ctx: Context, operation: String, request: Bundle? = null): Bundle =
      if (ctx.packageName == APP) provider(ctx, APP, operation, request)
      else requireNotNull(ctx.contentResolver.call(endpoint, operation, null, request))

  fun read(ctx: Context): Bundle = call(ctx, "enhancement_read")
  fun refresh(ctx: Context): Bundle? = runCatching {
    read(ctx).also { data ->
      flags = keys.keys.associateWith { data.getBoolean(it, false) }
    }
  }.onFailure {
    // Fail closed: unavailable config cannot keep a restriction override active.
    flags = emptyMap()
  }.getOrNull()
  fun set(ctx: Context, key: String, value: Boolean) {
    require(key in keys)
    call(ctx, "enhancement_write", Bundle().apply { putBoolean(key, value) })
    refresh(ctx)
  }
  fun publish(ctx: Context, status: String) {
    runCatching { call(ctx, "enhancement_status", Bundle().apply { putString("status", status) }) }
  }
  fun show(ctx: Context) {
    val scroll = ScrollView(ctx)
    val body = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      val padding = (20 * resources.displayMetrics.density).toInt()
      setPadding(padding, padding / 2, padding, padding / 2)
    }
    scroll.addView(body)
    val state = refresh(ctx)
    fun report(data: Bundle?): String {
      if (data == null) return "配置服务不可用"
      val time = data.getLong("heartbeat")
      val recent = time > 0 && System.currentTimeMillis() - time in 0..12000
      return (if (recent) "夸克运行中" else "夸克未报告近期心跳（以下为上次状态）") + "\n" +
          (data.getString("status") ?: "暂无状态")
    }
    val status = TextView(ctx).apply { text = "适配状态\n" + report(state) }
    body.addView(status)
    fun reload() {
      val data = refresh(ctx)
      status.text = "适配状态\n" + report(data)
    }
    fun save(key: String, checked: Boolean) = runCatching {
      set(ctx, key, checked)
      if (ctx.packageName == QUARK && key == "restriction") WebUnlockExtension.applySetting(checked)
      true
    }.getOrElse { Log.toast(ctx, "配置保存失败"); false }
    val toggles = linkedMapOf<String, Switch>()
    for ((key, title) in keys) {
      val toggle = Switch(ctx).apply { text = title; isChecked = enabled(key); isEnabled = state != null }
      toggles[key] = toggle
      body.addView(toggle)
      toggle.setOnClickListener {
        val value = toggle.isChecked
        if (key == "restriction" && value) {
          toggle.isChecked = false
          AlertDialog.Builder(ctx).setTitle("确认开启网址限制绕过？")
              .setMessage("实验性功能可能降低夸克自身的风险提示。仅用于你信任的网站。关闭后恢复模块对原生检测的干预；建议重新加载网页或重启夸克。系统安全浏览及 TLS 证书验证不由本开关关闭。")
              .setNegativeButton("取消", null)
              .setPositiveButton("开启") { _, _ -> toggle.isChecked = save(key, true) }.show()
        } else if (!save(key, value)) toggle.isChecked = !value
      }
    }
    fun button(title: String, run: () -> Unit) {
      body.addView(Button(ctx).apply {
        text = title; isAllCaps = false
        setOnClickListener { runCatching(run).onFailure { Log.toast(ctx, "操作失败") } }
      })
    }
    body.addView(TextView(ctx).apply {
      text = "新增增强默认关闭。重新扫描需要夸克运行；开启网页推广过滤或下载增强后建议强制停止并重新打开夸克，以捕获首次注册的回调。已加载网页、已显示弹窗或下载任务不自动恢复。"
    })
    button("刷新运行状态") { reload() }
    button("重新扫描适配目标") { call(ctx, "enhancement_scan"); Log.toast(ctx, "已请求扫描，请打开夸克"); reload() }
    val clipboard = ctx.getSystemService(android.content.ClipboardManager::class.java)
    button("复制增强配置") {
      val data = requireNotNull(refresh(ctx))
      val json = JSONObject().put("format", "scripthub-enhancement-v1")
      for (key in keys.keys) json.put(key, data.getBoolean(key))
      clipboard.setPrimaryClip(android.content.ClipData.newPlainText("ScriptHub 增强配置", json.toString()))
      Log.toast(ctx, "已复制配置")
    }
    button("恢复增强配置") {
      val input = EditText(ctx).apply { hint = "粘贴配置 JSON" }
      AlertDialog.Builder(ctx).setTitle("恢复配置").setView(input).setNegativeButton("取消", null)
          .setPositiveButton("恢复") { _, _ ->
            runCatching {
              val json = JSONObject(input.text.toString().also { require(it.length <= 4096) })
              require(json.getString("format") == "scripthub-enhancement-v1")
              val data = Bundle()
              for (key in keys.keys) {
                val value = json.get(key)
                require(value is Boolean)
                // A backup must not silently enable the restriction override.
                data.putBoolean(key, if (key == "restriction") false else value)
              }
              call(ctx, "enhancement_write", data); refresh(ctx)
              for ((key, toggle) in toggles) toggle.isChecked = enabled(key)
              if (ctx.packageName == QUARK) WebUnlockExtension.applySetting(false)
              reload()
              Log.toast(ctx, "已恢复，网址限制开关需手动开启")
            }.onFailure { Log.toast(ctx, "无效配置") }
          }.show()
    }
    button("关闭全部增强") {
      call(ctx, "enhancement_write", Bundle().apply { for (key in keys.keys) putBoolean(key, false) })
      refresh(ctx)
      if (ctx.packageName == QUARK) WebUnlockExtension.applySetting(false)
      for (toggle in toggles.values) toggle.isChecked = false
      reload()
    }
    AlertDialog.Builder(ctx).setTitle("ScriptHub 浏览器增强 · 夸克")
        .setView(scroll).setPositiveButton("完成", null).show()
  }
}
