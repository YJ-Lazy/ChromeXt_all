package org.matrix.chromext

import java.net.URI
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Only HTTP script declarations are portable to the browser. Never import proxy or certificate settings. */
internal data class NetworkModule(
    val name: String, val formats: Set<String>, val rules: List<Rule>,
    val hosts: List<String>, val skipped: Int, val origin: String?, val wildcardCount: Int
) {
  data class Rule(val phase: String, val pattern: String, val script: String,
                  val body: Boolean, val argument: String, val timeout: Int, val limit: Int)

  val links get() = rules.map { it.script }.distinct()
  val id get() = PREFIX + name + " · " + fingerprint(origin ?: links.sorted().joinToString("\n"))

  fun compile(runtime: String, approved: List<String>, sources: Map<String,String>): String {
    require(approved.isNotEmpty() && approved == domains(approved.joinToString(",")))
    val scripts = JSONObject()
    links.forEachIndexed { i, link ->
      val source = sources.getValue(link)
      require(source.isNotBlank() && !source.trimStart().startsWith("<")) { "脚本为空或返回网页" }
      scripts.put(i.toString(), source)
    }
    val entries = JSONArray()
    rules.forEach {
      entries.put(JSONObject().put("phase", it.phase).put("pattern", it.pattern)
          .put("index", links.indexOf(it.script)).put("body", it.body).put("argument", it.argument)
          .put("timeout", it.timeout).put("limit", it.limit))
    }
    val data = JSONObject().put("id",id).put("hosts",JSONArray(approved)).put("scripts",scripts).put("rules",entries)
    return buildString {
      appendLine("// ==UserScript==")
      appendLine("// @name " + id.removePrefix(PREFIX))
      appendLine("// @namespace " + PREFIX.dropLast(1))
      appendLine("// @description " + formats.joinToString(" / ") + " · " + rules.size + " 条网络规则")
      approved.forEach { appendLine("// @match https://$it/*") }
      appendLine("// @noframes")
      appendLine("// @run-at document-start")
      appendLine("// @grant none")
      appendLine("// ==/UserScript==")
      appendLine("($runtime)($data);")
    }
  }

  companion object {
    const val MAX_APPROVED = 20
    const val PREFIX = "ScriptHub.Network:"
    private const val MAX = 1024 * 1024
    private val domain = Regex("""(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?""")
    private val qx = Regex("""(\S+)\s+url\s+script-(request|response)-(body|header)\s+(\S+)(?:\s+(?:#|;|//).*)?""", RegexOption.IGNORE_CASE)
    private val loon = Regex("""http-(request|response)\s+(\S+)\s+(.+)""", RegexOption.IGNORE_CASE)
    private val params = Regex("""(?:^|,)\s*([\w-]+)\s*=\s*("(?:\\.|[^"\\])*"|'[^']*'|.*?)(?=,\s*[\w-]+\s*=|$)""")
    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    fun domains(input: String): List<String> {
      val result = input.lowercase().split(Regex("[,，\\s]+")).filter { it.isNotBlank() }.distinct()
      require(result.size in 1..MAX_APPROVED && result.all { domain.matches(it) }) { "请填写 1 到 $MAX_APPROVED 个完整域名，不能含通配符、协议或路径" }
      return result
    }

    // Retain the user's previously reviewed exact hosts on update, including manual entries.
    fun suggestedHosts(hosts: List<String>, previous: String?): List<String> {
      if (previous == null) return if (hosts.size <= MAX_APPROVED) hosts else emptyList()
      val saved = previous.lineSequence().takeWhile { it.trim() != "// ==/UserScript==" }
          .filter { it.startsWith("// @match https://") && it.endsWith("/*") }
          .map { it.removePrefix("// @match https://").removeSuffix("/*") }
          .filter { domain.matches(it) }.distinct().take(MAX_APPROVED + 1).toList()
      return if (saved.size <= MAX_APPROVED) saved else emptyList()
    }

    fun looksLike(text: String) = Regex("""(?im)^\s*(?:\[(?:rewrite_local|script|url rewrite)]|(?:http|script-providers)\s*:|\S+\s+url\s+script-(?:request|response)-|http-(?:request|response)\s+)""").containsMatchIn(text)

    fun parse(raw: String, origin: String? = null): NetworkModule {
      require(raw.length <= 512 * 1024) { "网络配置超过 512 Ki 字符" }
      val text = raw.removePrefix("\uFEFF")
      val formats = linkedSetOf<String>()
      val hosts = linkedSetOf<String>()
      val wildcards = linkedSetOf<String>()
      val rules = mutableListOf<Rule>()
      var skipped = 0
      val name = Regex("""(?im)^\s*(?:#!\s*name\s*=|name\s*:)\s*(.+)$""").find(text)?.groupValues?.get(1)
      fun host(value: String) {
        val entries = value.substringBefore('#').substringBefore(';').lowercase()
        for (entry in entries.split(Regex("""[,，\s]+"""))) {
          when {
            domain.matches(entry) -> hosts.add(entry)
            '*' in entry -> wildcards.add(entry)
          }
        }
      }
      fun add(format: String, phase: String, pattern: String, path: String, options: Map<String,String>) {
        val uri = runCatching { (origin?.let { URI(it).resolve(path) } ?: URI(path)).normalize() }.getOrNull()
        if (phase !in setOf("request","response") || pattern.isBlank() || pattern.length > 1024 ||
            path.isBlank() || uri == null || uri.scheme != "https" || uri.host == null || uri.userInfo != null || uri.toASCIIString().length > 2048 ||
            listOf("enable","enabled").any { options[it].equals("false",true) || options[it]=="0" } ||
            listOf("binary-mode","binary-body-mode").any { options[it].toBoolean() }) {
          skipped++
          return
        }
        formats.add(format)
        val timeout = options["timeout"]?.toIntOrNull()?.coerceIn(1,10) ?: 3
        val limit = options["max-size"]?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX) ?: MAX
        rules.add(Rule(phase, pattern, uri.toASCIIString(),
            (options["require-body"] ?: options["requires-body"]).toBoolean(),
            options["argument"].orEmpty(), timeout * 1000, limit))
        require(rules.size <= 64) { "单份配置最多支持 64 条网络规则" }
      }
      if (Regex("""(?m)^http\s*:""").containsMatchIn(text)) {
        val limits = LoaderOptions().apply {
          maxAliasesForCollections = 0
          nestingDepthLimit = 12
          isAllowDuplicateKeys = false
        }
        val root = Yaml(SafeConstructor(limits)).load<Any>(text) as? Map<*,*> ?: error("Stash 配置无效")
        val http = root["http"] as? Map<*,*> ?: error("缺少 http 配置")
        val providers = root["script-providers"] as? Map<*,*>
        (http["mitm"] as? List<*>)?.filterIsInstance<String>()?.forEach { host(it) }
        for (item in (http["script"] as? List<*>).orEmpty()) {
          val row = item as? Map<*,*> ?: continue
          val provider = providers?.get(row["name"]) as? Map<*,*>
          add("Stash",row["type"] as? String ?: "",row["match"] as? String ?: "",
              provider?.get("url") as? String ?: "", row.entries.filter { it.value is String || it.value is Number || it.value is Boolean }
                  .associate { it.key.toString() to it.value.toString() })
        }
      } else {
        var section = ""
        for (line in text.lineSequence().map { it.trim() }) {
          if (line.isBlank() || line.startsWith("#") || line.startsWith(";") || line.startsWith("//")) continue
          require(line.length <= 8192) { "网络规则过长" }
          if (line.startsWith("[")) { section = line.substringAfter('[').substringBefore(']').lowercase(); continue }
          if (section in setOf("", "mitm", "rewrite_local") &&
              line.substringBefore('=').trim().equals("hostname",true)) {
            host(line.substringAfter('=', ""))
            continue
          }
          if (section !in setOf("", "rewrite_local", "url rewrite", "script")) continue
          val q = qx.matchEntire(line)?.groupValues
          if (q != null) {
            add("Quantumult X",q[2].lowercase(),q[1],q[4],mapOf("requires-body" to q[3].equals("body",true).toString()))
            continue
          }
          val l = loon.matchEntire(line)?.groupValues
          val args = l?.get(3) ?: if (line.startsWith("type=")) line else line.substringAfter('=',line)
          val fields = params.findAll(args).associate {
            it.groupValues[1].lowercase() to it.groupValues[2].trim().removeSurrounding("\"").removeSurrounding("'")
          }
          if (l != null) add("Loon",l[1].lowercase(),l[2],fields["script-path"].orEmpty(),fields)
          else if (fields["type"]?.startsWith("http-")==true)
            add("Surge / Shadowrocket",fields.getValue("type").removePrefix("http-"),fields["pattern"].orEmpty(),
                fields["script-path"].orEmpty(),fields)
          else if (section.isNotEmpty()) skipped++
        }
      }
      require(rules.isNotEmpty()) { "未找到可用的 HTTP 脚本，请检查规则类型与 HTTPS 脚本地址" }
      require(rules.distinctBy { it.script }.size <= 12) { "单份配置最多支持 12 个脚本地址" }
      val title = (name ?: origin?.let { URI(it).path.substringAfterLast('/') } ?: "网络脚本")
          .replace(Regex("""[^\p{L}\p{N} ._-]"""),"").trim().take(48).ifBlank { "网络脚本" }
      return NetworkModule(title, formats, rules, hosts.toList(), skipped, origin, wildcards.size)
    }
  }
}
