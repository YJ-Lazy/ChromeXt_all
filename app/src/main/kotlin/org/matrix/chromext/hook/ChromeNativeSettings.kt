package org.matrix.chromext.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Insets
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.lang.ref.WeakReference
import java.io.File
import java.util.WeakHashMap
import org.matrix.chromext.Listener
import org.matrix.chromext.script.Local
import org.matrix.chromext.script.ScriptDbManager
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.findMethodOrNull
import org.matrix.chromext.utils.hookAfter
import org.matrix.chromext.utils.hookBefore

/** Preserve Chromium's developer fragment and use only Android framework widgets for our UI. */
object ChromeNativeSettings {
  private val entries = WeakHashMap<Any, PopupWindow>()
  private val pending = WeakHashMap<Any, Runnable>()
  private val tokens = WeakHashMap<Any, Any>()
  private var gestureInstalled = false
  private fun dp(ctx: Context, n: Int) = (ctx.resources.displayMetrics.density * n + 0.5f).toInt()
  private fun prefs(ctx: Context) = ctx.getSharedPreferences("ChromeXt", Context.MODE_PRIVATE)

  fun install(loader: ClassLoader) {
    // These hooks are independent: a missing fragment or a changed internal method cannot prevent
    // Chrome's own developer page from opening.
    runCatching { installGestures() }.onFailure { Log.ex(it, "[CX-SETTINGS] Gesture hook unavailable") }
    val type = loader.loadClass("org.chromium.chrome.browser.tracing.settings.DeveloperSettings")
    val resume = findMethodOrNull(type, true) { name == "onResume" && parameterCount == 0 }
        ?: return
    val pause = findMethodOrNull(type, true) { name == "onPause" && parameterCount == 0 }
        ?: return
    val destroy = findMethodOrNull(type, true) { name == "onDestroyView" && parameterCount == 0 }
    val getView = findMethodOrNull(type, true) {
      name == "getView" && parameterCount == 0 && View::class.java.isAssignableFrom(returnType)
    } ?: return
    pause.hookBefore { if (type.isInstance(it.thisObject)) dismiss(it.thisObject) }
    destroy?.hookBefore { if (type.isInstance(it.thisObject)) dismiss(it.thisObject) }
    resume.hookAfter { param ->
      if (param.throwable != null || !type.isInstance(param.thisObject)) return@hookAfter
      val fragment = param.thisObject
      runCatching {
        val view = getView.invoke(fragment) as? View ?: return@runCatching
        dismiss(fragment)
        val token = Any()
        val task = Runnable {
          if (tokens[fragment] !== token) return@Runnable
          tokens.remove(fragment)
          pending.remove(fragment)
          if (view.isAttachedToWindow && view.isShown) {
            runCatching { attach(fragment, view) }
                .onFailure { Log.ex(it, "[CX-SETTINGS] Native button unavailable") }
          }
        }
        tokens[fragment] = token
        pending[fragment] = task
        view.post(task)
      }.onFailure { Log.ex(it, "[CX-SETTINGS] Developer entry unavailable") }
    }
    Log.i("[CX-SETTINGS] Native developer entry installed; original resource retained")
  }
  private fun dismiss(fragment: Any) {
    // Removing the pending token also prevents a posted task from attaching after pause.
    tokens.remove(fragment)
    pending.remove(fragment)
    entries.remove(fragment)?.dismiss()
  }
  private fun attach(fragment: Any, view: View) {
    val context = view.context
    val activity = activityOf(context) ?: return
    if (activity.isFinishing || activity.isDestroyed || entries.containsKey(fragment)) return
    val button = Button(context).apply {
      text = "ChromeXt 设置"
      contentDescription = "打开 ChromeXt 扩展设置"
      isAllCaps = false
      setOnClickListener { show(activity) }
    }
    val popup = PopupWindow(button, dp(context, 152), dp(context, 52), false).apply {
      isTouchable = true
      elevation = dp(context, 6).toFloat()
    }
    popup.setOnDismissListener { if (entries[fragment] === popup) entries.remove(fragment) }
    popup.showAtLocation(view, Gravity.BOTTOM or Gravity.RIGHT, dp(context, 16), dp(context, 24))
    entries[fragment] = popup
  }
  private fun activityOf(context: Context): Activity? {
    var ctx = context
    while (ctx is android.content.ContextWrapper) {
      if (ctx is Activity) return ctx
      val next = ctx.baseContext
      if (next === ctx) return null
      ctx = next
    }
    return ctx as? Activity
  }

  fun show(a: Activity) {
    if (a.isFinishing || a.isDestroyed) return
    runCatching {
      val scroll = ScrollView(a)
      val body = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(a, 20), dp(a, 8), dp(a, 20), dp(a, 12))
      }
      scroll.addView(body)
      fun section(label: String) {
        body.addView(TextView(a).apply {
          text = label; textSize = 16f
          setTypeface(null, android.graphics.Typeface.BOLD)
          setPadding(0, dp(a, 14), 0, dp(a, 6))
        })
      }
      fun toggle(label: String, value: Boolean, action: (Boolean) -> Unit) {
        body.addView(Switch(a).apply {
          text = label; isChecked = value
          minHeight = dp(a, 52)
          setOnCheckedChangeListener { _, checked ->
            runCatching { action(checked) }.onFailure { Log.ex(it, "[CX-SETTINGS] Toggle failed"); Log.toast(a, "设置保存失败") }
          }
        })
      }
      fun action(label: String, callback: () -> Unit) {
        body.addView(Button(a).apply {
          text = label; isAllCaps = false
          setOnClickListener {
            runCatching { callback() }.onFailure { Log.ex(it, "[CX-SETTINGS] Action failed"); Log.toast(a, "操作失败") }
          }
        })
      }
      section("悬浮窗")
      toggle("显示 CX 悬浮窗", ChromeFloatingEntry.enabled(a)) { ChromeFloatingEntry.setEnabled(a, it) }
      action("恢复默认位置") { ChromeFloatingEntry.resetPosition(a); Log.toast(a, "位置已重置") }
      body.addView(TextView(a).apply { text = "短按菜单，长按拖动；位置自动保存。" })
      section("脚本与开发工具")
      toggle("保留脚本存储", prefs(a).getBoolean("keep_storage", true)) {
        prefs(a).edit().putBoolean("keep_storage", it).apply()
        ScriptDbManager.keepStorage = it
      }
      if (Build.VERSION.SDK_INT >= 29 && gestureInstalled) {
        toggle("浏览器手势导航", prefs(a).getBoolean("gesture_mod", true)) {
          prefs(a).edit().putBoolean("gesture_mod", it).apply()
          applyGestureExclusion()
        }
      }
      action("更新 Eruda 控制台") { Listener.on("updateEruda") }
      section("数据与维护")
      action("导出书签") { exportBookmarks(a) }
      action("重置 ChromeXt 数据") {
        AlertDialog.Builder(a).setTitle("确认重置？")
            .setMessage("将删除 ChromeXt 脚本、控制台文件和扩展设置，不清除 Chrome 原生浏览数据。请先备份脚本。")
            .setNegativeButton("取消", null)
            .setPositiveButton("重置") { _, _ ->
              runCatching {
                arrayOf("ChromeXt", "CosmeticFilter", "UserAgent", "CSPRule", "chromext_floating_position").forEach {
                  a.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().apply()
                }
                File(a.filesDir, "Eruda.js").delete()
                Local.eruda_version = null
                a.deleteDatabase("userscript")
                Log.toast(a, "已重置，请重启浏览器")
              }.onFailure { Log.ex(it, "[CX-SETTINGS] Reset failed"); Log.toast(a, "重置失败") }
            }.show()
      }
      AlertDialog.Builder(a).setTitle("ChromeXt 设置").setView(scroll)
          .setPositiveButton("完成", null).show()
    }.onFailure { Log.ex(it, "[CX-SETTINGS] Dialog failed"); Log.toast(a, "扩展设置暂不可用") }
  }

  // Limit legacy gesture overrides to a focused tabbed browser, never Chrome settings or dialogs.
  private fun installGestures() {
    if (Build.VERSION.SDK_INT < 29 || gestureInstalled) return
    var count = 0
    findMethodOrNull(WindowInsets::class.java) { name == "getSystemGestureInsets" && parameterCount == 0 }
        ?.let { method ->
          method.hookBefore {
            val a = ChromeFloatingEntry.foregroundActivity() ?: return@hookBefore
            if (prefs(a).getBoolean("gesture_mod", true)) it.result = Insets.of(0, 0, 0, 0)
          }
          count++
        }
    if (Build.VERSION.SDK_INT >= 30) {
      findMethodOrNull(WindowInsets::class.java) {
        name == "getInsets" && parameterTypes.contentEquals(arrayOf(Int::class.java))
      }?.let { method ->
        method.hookBefore {
          val a = ChromeFloatingEntry.foregroundActivity() ?: return@hookBefore
          if (it.args[0] == WindowInsets.Type.systemGestures() && prefs(a).getBoolean("gesture_mod", true))
            it.result = Insets.of(0, 0, 0, 0)
        }
        count++
      }
    }
    gestureInstalled = count > 0
  }
  internal fun applyGestureExclusion() {
    if (Build.VERSION.SDK_INT < 29 || !gestureInstalled) return
    val a = ChromeFloatingEntry.foregroundActivity() ?: return
    val root = a.window.decorView
    val height = dp(a, 100)
    root.systemGestureExclusionRects = if (prefs(a).getBoolean("gesture_mod", true))
        listOf(Rect(root.width / 2, (root.height / 2 - height).coerceAtLeast(0),
            root.width, (root.height / 2 + height).coerceAtMost(root.height))) else emptyList()
  }

  private fun exportBookmarks(a: Activity) {
    val file = File(a.filesDir, "../app_chrome/Default/Bookmarks")
    if (!file.isFile) { Log.toast(a, "未找到书签文件"); return }
    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")
    val roots = org.json.JSONObject(file.readText()).getJSONObject("roots")
    val html = StringBuilder("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n")
    fun append(node: org.json.JSONObject) {
      val name = escape(node.optString("name"))
      if (node.optString("type") == "folder") {
        html.append("<DT><H3>").append(name).append("</H3>\n<DL><p>\n")
        val children = node.optJSONArray("children")
        if (children != null) for (i in 0 until children.length()) children.optJSONObject(i)?.let { append(it) }
        html.append("</DL><p>\n")
      } else if (node.optString("type") == "url") {
        html.append("<DT><A HREF=\"").append(escape(node.optString("url"))).append("\">").append(name).append("</A>\n")
      }
    }
    val keys = roots.keys()
    while (keys.hasNext()) roots.optJSONObject(keys.next())?.let { append(it) }
    html.append("</DL><p>\n")
    if (Build.VERSION.SDK_INT >= 29) {
      val resolver = a.contentResolver
      val values = android.content.ContentValues().apply {
        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "Bookmarks.html")
        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/html")
        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
      }
      val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: error("Unable to create export")
      try {
        requireNotNull(resolver.openOutputStream(uri)).use { it.write(html.toString().toByteArray(Charsets.UTF_8)) }
        resolver.update(uri, android.content.ContentValues().apply {
          put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
      } catch (e: Throwable) { resolver.delete(uri, null, null); throw e }
    } else {
      @Suppress("DEPRECATION")
      File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
          "Bookmarks.html").writeText(html.toString())
    }
    Log.toast(a, "书签已导出至 Download")
  }
}
