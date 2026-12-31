package org.matrix.chromext

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.*
import org.matrix.chromext.utils.LogRecorder

class DiagnosticsActivity : HubActivity() {
  private lateinit var status: TextView
  private lateinit var logText: TextView
  private var generation = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    title = getString(R.string.hub_scripthub_diagnostics)
    val root = column()
    val body = column().apply { setPadding(dp(16),dp(4),dp(16),dp(10)) }
    val bar = row()
    bar.addView(tool("back",getString(R.string.hub_back)) { finish() })
    bar.addView(label("ScriptHub  " + BuildConfig.VERSION_NAME + " · " + BuildConfig.VERSION_CODE,14f),weight())
    bar.addView(tool("refresh",getString(R.string.hub_refresh_module_logs)) { refreshLogs() })
    bar.addView(tool("upload",getString(R.string.hub_share_logs)) { shareLogs() })
    body.addView(bar,full())
    val compact = resources.configuration.screenHeightDp < 500
    val titleRow = row()
    titleRow.addView(label(getString(R.string.hub_diagnostics),if (compact) 21f else 32f,true),weight())
    titleRow.addView(action(getString(R.string.hub_delete)) { deleteLogs() }.apply {
      setTextColor(destructive)
      background = touch(Color.TRANSPARENT)
    },LinearLayout.LayoutParams(-2,-2))
    body.addView(titleRow,full(if (compact) 0 else 6,4))
    status = label("",14f).apply { setTextColor(muted) }
    body.addView(status,full(0,if (compact) 6 else 14))
    val scroll = ScrollView(this).apply {
      background = panel(surface,18)
      clipToOutline = true
      isFillViewport = true
    }
    logText = TextView(this).apply {
      typeface = Typeface.MONOSPACE
      textSize = 13f
      setTextColor(ink)
      setTextIsSelectable(true)
      setLineSpacing(dp(3).toFloat(),1f)
      setPadding(dp(15),dp(14),dp(15),dp(14))
      hint = getString(R.string.hub_no_logs_open_a_selected_browser)
      setHintTextColor(muted)
    }
    scroll.addView(logText)
    body.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
    val actions = row()
    actions.addView(action(getString(R.string.hub_read_via_root)) { refreshLogs(true) },weight().apply { marginEnd = dp(5) })
    actions.addView(action(getString(R.string.hub_copy_browser_logs)) { copyReport() }.apply {
      setTextColor(Color.WHITE)
      background = touch(primaryFill)
    },weight().apply { marginStart = dp(5) })
    body.addView(actions,full(if (compact) 6 else 12))
    root.addView(body,LinearLayout.LayoutParams(-1,-1))
    mount(root)
    refreshLogs()
  }

  private fun copyReport() {
    val report = "Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT +
        "\nModule " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") " +
        BuildConfig.BUILD_TYPE + "\n" + logText.text
    val result = runCatching {
      getSystemService(android.content.ClipboardManager::class.java)
          .setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.hub_browser_compatibility_logs),report))
    }
    Toast.makeText(this, if (result.isSuccess) getString(R.string.hub_browser_logs_copied) else getString(R.string.hub_copy_failed_select_a_smaller_section),
        Toast.LENGTH_SHORT).show()
  }

  private fun refreshLogs(rootMode: Boolean = false) {
    val token=++generation
    status.text = if (rootMode) getString(R.string.hub_reading_root_logs) else getString(R.string.hub_reading_module_logs)
    Thread {
      val result = if (rootMode) LogRecorder.readRoot(this) else LogRecorder.read(this)
      runOnUiThread {
        if (token != generation || isDestroyed) return@runOnUiThread
        logText.text = result
        val source = if (rootMode) getString(R.string.hub_read_via_root) else getString(R.string.hub_module_logs)
        val time = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date())
        status.text = "$source  ·  $time  ·  " + (if (result.isBlank()) getString(R.string.hub_no_records) else getString(R.string.hub_refreshed))
      }
    }.start()
  }

  private fun deleteLogs() {
    android.app.AlertDialog.Builder(this,R.style.ScriptHubDialog)
      .setTitle(getString(R.string.hub_delete_module_logs))
      .setMessage(getString(R.string.hub_clear_saved_history_for_this_module))
      .setNegativeButton(getString(R.string.hub_cancel), null)
      .setPositiveButton(getString(R.string.hub_delete)) { _, _ ->
        val token=++generation
        status.text = getString(R.string.hub_clearing_logs)
        Thread {
          val ok = LogRecorder.clear(this)
          runOnUiThread {
            if (token != generation || isDestroyed) return@runOnUiThread
            if (ok) logText.text = ""
            status.text = if (ok) getString(R.string.hub_history_cleared) else getString(R.string.hub_clear_failed_try_again)
          }
        }.start()
      }.show()
  }

  private fun shareLogs() {
    startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_SUBJECT, getString(R.string.hub_scripthub_browser_logs))
          putExtra(Intent.EXTRA_TEXT, logText.text.toString().takeLast(200000))
        },
        getString(R.string.hub_share_diagnostics),
    ))
  }
}
