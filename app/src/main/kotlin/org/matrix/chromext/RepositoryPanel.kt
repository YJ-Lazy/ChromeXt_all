package org.matrix.chromext

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** One instance per manager. Local filters and remote queries never share an input field. */
internal class RepositoryPanel(
  private val host: HubActivity,
  state: Bundle?,
  private val download: (String) -> Unit
) {
  private val workers = Executors.newFixedThreadPool(5)
  private val jobs = mutableListOf<Future<*>>()
  private var generation = 0
  private val settings = host.getSharedPreferences("catalog_preferences", 0)
  private val custom = CustomSource.restore(settings.getString("sources", "[]").orEmpty()).toMutableList()
  private val choices: List<RepositorySource> get() = custom + CatalogSource.entries
  private var selected: RepositorySource? = choices.find { it.key == state?.getString("catalogSource") }
  private var query = state?.getString("catalogQuery").orEmpty()
  private var page = state?.getInt("catalogPage", 1) ?: 1
  private val items = mutableListOf<CatalogItem>()
  private val errors = mutableListOf<String>()
  private val viewAdapter = Results()
  val view = host.column()
  private val input = EditText(host)
  private val filters = host.row()
  private val status = host.label("", 13f)
  private val results = ListView(host)
  private val previous = host.action(host.getString(R.string.hub_previous)) { load(page - 1) }
  private val next = host.action(host.getString(R.string.hub_next)) { load(page + 1) }
  private val retry = host.action(host.getString(R.string.hub_retry)) { load(page) }

  init {
    with(host) {
      view.isFocusableInTouchMode = true
      view.setPadding(dp(18), dp(8), dp(18), 0)
      val heading = row()
      heading.addView(label(host.getString(R.string.hub_catalog), 31f, true), weight())
      heading.addView(action(host.getString(R.string.hub_custom)) { manageSources() }.apply {
        background = touch(Color.TRANSPARENT)
        contentDescription = host.getString(R.string.hub_manage_custom_sources)
      }, LinearLayout.LayoutParams(-2, -2))
      heading.addView(action(host.getString(R.string.hub_directory)) { directory() }.apply {
        background = touch(Color.TRANSPARENT)
      }, LinearLayout.LayoutParams(-2, -2))
      heading.addView(tool("refresh", host.getString(R.string.hub_refresh_catalog)) { load(page) })
      view.addView(heading, full(0, 10))

      val box = row().apply { background = panel(soft, 12) }
      input.apply {
        hint = host.getString(R.string.hub_search_scripts_or_repositories)
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        this.filters = arrayOf(InputFilter.LengthFilter(120))
        textSize = 16f
        setTextColor(ink)
        setHintTextColor(muted)
        background = null
        setPadding(dp(13), dp(7), 0, dp(7))
        setText(query)
        setSelection(length())
        setOnEditorActionListener { _, action, event ->
          if (action == EditorInfo.IME_ACTION_SEARCH || (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                  event.action == android.view.KeyEvent.ACTION_DOWN)) {
            submit()
            true
          } else false
        }
      }
      box.addView(input, weight())
      box.addView(tool("clear", host.getString(R.string.hub_clear_and_browse_popular), muted) {
        input.setText("")
        submit()
      })
      box.addView(tool("search", host.getString(R.string.hub_search_catalog)) { submit() })
      view.addView(box, full(0, 10))
      view.addView(HorizontalScrollView(host).apply {
        isHorizontalScrollBarEnabled = false
        addView(filters)
      }, full())
      view.addView(status, full(10, 10))
      status.setOnClickListener { if (errors.isNotEmpty()) showErrors() }

      results.apply {
        divider = null
        dividerHeight = dp(8)
        isVerticalScrollBarEnabled = false
        val pager = row()
        pager.addView(previous, weight())
        pager.addView(retry, weight())
        pager.addView(next, weight())
        addFooterView(pager, null, false)
        adapter = viewAdapter
        setOnItemClickListener { _, _, position, _ -> items.getOrNull(position)?.let { details(it) } }
      }
      view.addView(results, LinearLayout.LayoutParams(-1, 0, 1f))
      drawFilters()
      load(page)
    }
  }

  private fun drawFilters(): Unit = with(host) {
    filters.removeAllViews()
    (listOf<RepositorySource?>(null) + choices).forEach { source ->
      val active = selected == source
      val chip = label(source?.title ?: host.getString(R.string.hub_combined), 14f, active).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        minHeight = dp(40)
        setTextColor(if (active) Color.WHITE else ink)
        background = touch(if (active) primaryFill else surface, 20)
        isSelected = active
        isFocusable = true
        if (source is CustomSource) setOnLongClickListener { editSource(source); true }
        setOnClickListener {
          selected = source
          submit()
          drawFilters()
        }
      }
      filters.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(7) })
      if (active) chip.post { chip.requestRectangleOnScreen(android.graphics.Rect(0,0,chip.width,chip.height)) }
    }
  }

  private fun submit() {
    host.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
    view.requestFocus()
    query = input.text.toString().trim()
    load(1)
  }

  private fun load(number: Int) {
    val current = ++generation
    jobs.forEach { it.cancel(true) }
    jobs.clear()
    errors.clear()
    items.clear()
    viewAdapter.notifyDataSetChanged()
    results.setSelection(0)
    page = number.coerceAtLeast(1)
    val term = query
    val sources = selected?.let { listOf(it) } ?: choices.filter {
      it != CatalogSource.SLEAZY && (it !is CustomSource || it.combined)
    }
    var hasNext = false
    var pending = sources.size
    fun update() {
      val title = if (term.isBlank()) (if (selected is CustomSource) host.getString(R.string.hub_all) else host.getString(R.string.hub_popular)) else "“${term.take(14)}”"
      val progress = when {
        pending > 0 -> host.getString(R.string.hub_searching_sources, pending)
        items.isEmpty() && errors.size == sources.size -> host.getString(R.string.hub_load_failed)
        items.isEmpty() -> host.getString(R.string.hub_no_results)
        else -> host.getString(R.string.hub_results, items.size)
      }
      val warning = if (errors.isEmpty()) "" else host.getString(R.string.hub_failed_sources, errors.size)
      status.text = host.getString(R.string.hub_page, title, page, progress, warning)
      previous.visibility = if (page > 1) View.VISIBLE else View.GONE
      next.visibility = if (pending == 0 && hasNext) View.VISIBLE else View.GONE
      retry.visibility = if (pending == 0 && errors.isNotEmpty()) View.VISIBLE else View.GONE
    }
    update()
    for (source in sources) {
      jobs.add(workers.submit {
        val response = runCatching { ScriptCatalog.search(source, term, number) }
        host.runOnUiThread {
          if (current != generation || host.isDestroyed || host.isFinishing) return@runOnUiThread
          pending--
          response.onSuccess {
            if (it.isNotEmpty() && (source !is CustomSource || source.paged)) hasNext = true
            items.addAll(it)
            viewAdapter.notifyDataSetChanged()
          }.onFailure {
            val reason = if (it is IllegalStateException) it.message else host.getString(R.string.hub_network_or_data_format_error)
            errors.add("${source.title} · $reason")
          }
          update()
        }
      })
    }
  }

  private fun showErrors() {
    AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(host.getString(R.string.hub_unavailable_sources))
        .setMessage(errors.joinToString("\n")).setNegativeButton(host.getString(R.string.hub_close), null)
        .setNeutralButton(host.getString(R.string.hub_directory)) { _, _ -> directory() }
        .setPositiveButton(host.getString(R.string.hub_retry)) { _, _ -> load(page) }.show()
  }

  private fun open(url: String) {
    runCatching { host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { Toast.makeText(host, host.getString(R.string.hub_no_browser_available), Toast.LENGTH_SHORT).show() }
  }

  private fun manageSources() {
    if (custom.isEmpty()) { editSource(null); return }
    val rows = custom.map { it.title + if (it.combined) host.getString(R.string.hub_combined_search) else host.getString(R.string.hub_separate_search) }
    AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(host.getString(R.string.hub_custom_sources))
        .setItems(rows.toTypedArray()) { _, i -> editSource(custom[i]) }
        .setPositiveButton(host.getString(R.string.hub_add_source)) { _, _ -> editSource(null) }
        .setNegativeButton(host.getString(R.string.hub_close), null).show()
  }

  private fun editSource(original: CustomSource?) {
    val context = android.view.ContextThemeWrapper(host, R.style.ScriptHubDialog)
    fun field(placeholder: String, value: String?, limit: Int) = EditText(context).apply {
      setSingleLine(true)
      hint = placeholder
      setTextColor(host.ink)
      setHintTextColor(host.muted)
      background = host.panel(host.soft, 12)
      setPadding(host.dp(12), host.dp(12), host.dp(12), host.dp(12))
      this.filters = arrayOf(InputFilter.LengthFilter(limit))
      setText(value.orEmpty())
    }
    val name = field(host.getString(R.string.hub_source_name), original?.title, 32)
    val address = field("https://…", original?.address, 2048).apply {
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
    }
    val combined = CheckBox(context).apply {
      text = host.getString(R.string.hub_include_in_combined_search)
      setTextColor(host.ink)
      isChecked = original?.combined == true
    }
    val form = host.column().apply {
      setPadding(host.dp(22), host.dp(8), host.dp(22), host.dp(8))
      addView(name, host.full(6))
      addView(address, host.full(10, 10))
      addView(host.label(host.getString(R.string.hub_use_a_github_or_gitlab_repository), 13f))
      addView(host.label(host.getString(R.string.hub_use_q_for_keywords_and_page), 13f), host.full(8))
      addView(combined, host.full(8))
      addView(host.label(host.getString(R.string.hub_urls_with_q_send_search_terms), 12f))
    }
    val builder = AlertDialog.Builder(host, R.style.ScriptHubDialog)
        .setTitle(if (original == null) host.getString(R.string.hub_add_custom_source) else host.getString(R.string.hub_edit_custom_source))
        .setView(ScrollView(context).apply { addView(form) })
        .setNegativeButton(host.getString(R.string.hub_cancel), null).setPositiveButton(host.getString(R.string.hub_save), null)
    if (original != null) builder.setNeutralButton(host.getString(R.string.hub_delete), null)
    val dialog = builder.show()
    if (original != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
      AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(host.getString(R.string.hub_delete_alt, original.title))
          .setMessage(host.getString(R.string.hub_imported_scripts_will_be_kept)).setNegativeButton(host.getString(R.string.hub_cancel), null)
          .setPositiveButton(host.getString(R.string.hub_delete)) { _, _ ->
            dialog.dismiss()
            custom.remove(original)
            saveSources(if (selected == original) null else selected)
          }.show()
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
      val title = name.text.toString().trim()
      val url = address.text.toString().trim()
      if (title.isEmpty() || title == host.getString(R.string.hub_combined) || choices.any { it != original && it.title.equals(title, true) }) {
        name.error = if (title.isEmpty()) host.getString(R.string.hub_enter_a_name) else host.getString(R.string.hub_name_already_in_use)
        return@setOnClickListener
      }
      if (custom.any { it != original && it.address == url }) {
        address.error = host.getString(R.string.hub_url_already_added)
        return@setOnClickListener
      }
      val source = try {
        original?.copy(title = title, address = url, combined = combined.isChecked)
            ?: CustomSource(title, url, combined.isChecked)
      } catch (e: IllegalArgumentException) {
        address.error = e.message
        return@setOnClickListener
      }
      if (original == null) custom.add(0, source) else custom[custom.indexOf(original)] = source
      dialog.dismiss()
      saveSources(source)
    }
  }

  private fun saveSources(active: RepositorySource?) {
    settings.edit().putString("sources", CustomSource.serialize(custom)).apply()
    selected = active
    input.setText("")
    drawFilters()
    submit()
  }

  private fun directory() {
    val term = input.text.toString().trim()
    val encoded = URLEncoder.encode(term, "UTF-8")
    val topics = listOf("userscripts", "tampermonkey", "violentmonkey", "greasemonkey").map {
      "GitHub · $it" to "https://github.com/search?type=repositories&q=topic%3A$it+$encoded"
    }
    val sites = custom.map { it.title to it.url(term) } + CatalogSource.entries.map { it.title to it.pageUrl(term) } + topics + listOf(
        "GitHub Gist" to "https://gist.github.com/search?l=JavaScript&q=%22%3D%3DUserScript%3D%3D%22+$encoded",
        "Userscript.Zone" to "https://www.userscript.zone/search?q=$encoded",
        host.getString(R.string.hub_x_browser_mobile_scripts) to "https://www.xbext.com/user-scripts/",
        "Awesome Userscripts" to "https://github.com/awesome-scripts/awesome-userscripts",
        host.getString(R.string.hub_maomao_userscripts) to "https://github.com/maomao1996/tampermonkey-scripts",
        host.getString(R.string.hub_sharedbench_userscripts) to "https://github.com/SharedBench/userscripts"
    )
    AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(host.getString(R.string.hub_open_in_browser_alt))
        .setItems(sites.map { it.first }.toTypedArray()) { _, i -> open(sites[i].second) }
        .setNegativeButton(host.getString(R.string.hub_cancel), null).show()
  }

  private fun details(item: CatalogItem) {
    val url = item.download
    val target = if (item.source is CustomSource && url != null && url != item.page) host.getString(R.string.hub_download_url, url) else ""
    AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(item.title)
        .setMessage(listOf(item.source.title, item.detail, item.page, target).filter { it.isNotBlank() }.joinToString("\n\n"))
        .setNegativeButton(host.getString(R.string.hub_cancel), null)
        .setNeutralButton(host.getString(R.string.hub_original_page)) { _, _ -> open(item.page) }
        .setPositiveButton(if (url == null) host.getString(R.string.hub_view_script) else host.getString(R.string.hub_preview_import)) { _, _ ->
          if (url == null) browse(item) else download(url)
        }.show()
  }

  private fun browse(repo: CatalogItem) {
    val progress = AlertDialog.Builder(host, R.style.ScriptHubDialog).setMessage(host.getString(R.string.hub_finding_scripts_and_network_configs))
        .setNegativeButton(host.getString(R.string.hub_cancel), null).show()
    val job = workers.submit {
      val response = runCatching { ScriptCatalog.files(repo) }
      host.runOnUiThread {
        if (host.isDestroyed || host.isFinishing || !progress.isShowing) return@runOnUiThread
        progress.dismiss()
        val files = response.getOrNull().orEmpty()
        val dialog = AlertDialog.Builder(host, R.style.ScriptHubDialog).setTitle(repo.title)
            .setNegativeButton(host.getString(R.string.hub_close), null).setNeutralButton(host.getString(R.string.hub_original_page)) { _, _ -> open(repo.page) }
        if (files.isEmpty()) {
          dialog.setMessage(if (response.isFailure) host.getString(R.string.hub_cannot_read_directory_open_the_original)
              else host.getString(R.string.hub_no_scripts_or_configs_here_open))
        } else {
          dialog.setItems(files.map { it.title }.toTypedArray()) { _, i -> details(files[i]) }
        }
        dialog.show()
      }
    }
    progress.setOnDismissListener { job.cancel(true) }
  }

  private inner class Results : BaseAdapter() {
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = with(host) {
      val card = convertView as? LinearLayout ?: column().apply {
        background = panel(surface, 16)
        setPadding(dp(16), dp(13), dp(16), dp(14))
        addView(label("", 12f).apply { setTextColor(accent) })
        addView(label("", 16f, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, full(5))
        addView(label("", 13f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, full(5))
      }
      val item = items[position]
      (card.getChildAt(0) as TextView).text = item.source.title +
          if (item.download == null) host.getString(R.string.hub_repository) else host.getString(R.string.hub_userscript)
      (card.getChildAt(1) as TextView).text = item.title
      (card.getChildAt(2) as TextView).apply {
        text = item.detail
        visibility = if (item.detail.isBlank()) View.GONE else View.VISIBLE
      }
      card
    }
  }

  fun save(state: Bundle) {
    state.putString("catalogSource", selected?.key)
    state.putString("catalogQuery", query)
    state.putInt("catalogPage", page)
  }

  fun close() {
    generation++
    workers.shutdownNow()
  }
}
