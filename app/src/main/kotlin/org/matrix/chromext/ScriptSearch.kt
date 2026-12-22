package org.matrix.chromext

/** Local metadata only. The runtime parser would also download @require libraries. */
internal class ScriptSearch {
  private data class Header(val source: String, val targets: List<String>,
                            val excluded: List<String>, val version: String?)
  data class Hit(val version: String?, val rule: String?)
  private val headers = mutableMapOf<String, Header>()

  fun retain(ids: Collection<String>) {
    headers.keys.retainAll(ids.toSet())
  }

  private fun read(source: String): Header {
    var inside = false
    var version: String? = null
    val targets = mutableListOf<String>()
    val excluded = mutableListOf<String>()
    for (line in source.lineSequence()) {
      val comment = line.trimStart('\uFEFF',' ','\t')
      if (!comment.startsWith("//")) continue
      val field = comment.drop(2).trim()
      if (!inside) {
        inside = field == "==UserScript=="
        continue
      }
      if (field == "==/UserScript==") return Header(source, targets, excluded, version)
      val split = field.indexOfAny(charArrayOf(' ', '\t'))
      if (split < 0) continue
      val value = field.substring(split).trim()
      when (field.substring(0, split)) {
        "@version" -> version = value
        "@match", "@include" -> targets.add(value)
        "@exclude", "@exclude-match" -> excluded.add(value)
      }
    }
    return Header(source, emptyList(), emptyList(), null)
  }

  fun find(id: String, source: String, query: Query): Hit? {
    val header = headers[id]?.takeIf { it.source === source }
        ?: read(source).also { headers[id] = it }
    val rule = if (query.text.isEmpty() || header.excluded.any(query::excludes)) null
        else header.targets.firstOrNull(query::matches)
    return if (rule != null || id.contains(query.text, true)) Hit(header.version, rule) else null
  }

  class Query(input: String) {
    val text = input.trim()
    private val explicit = "://" in text
    private val address = text.substringAfter("://").removePrefix("//").substringBefore('#')
    private val authority = address.takeWhile { it != '/' && it != '?' }
    private val host = authority.substringAfterLast('@').substringBefore(':').lowercase().trimEnd('.')
    private val domain = !explicit && address == authority && '.' in host && '*' !in host &&
        host.none { it.isWhitespace() }
    private val page = '*' !in text && (explicit || ('.' in host && address != authority))
    private val path = address.drop(authority.length).let { if (it.startsWith('/')) it else "/$it" }
    private val scheme = if (explicit) text.substringBefore("://").lowercase() else "*"

    fun excludes(rule: String) = page && pageMatches(rule)

    fun matches(rule: String): Boolean {
      if (page) return pageMatches(rule)
      val literal = rule.replace("\\.", ".").replace("\\/", "/")
      if (!domain || rule.startsWith("/") || "://" !in literal) return literal.contains(text, true)
      val target = literal.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
      // Include site-specific subdomains without flooding a domain lookup with global rules.
      return target != "*" && (hostMatches(target) || target.endsWith(".$host"))
    }

    private fun hostMatches(target: String) =
        target.removePrefix("*.") == host || glob(target, host)

    private fun pageMatches(rule: String): Boolean {
      if (host.isEmpty() || rule.startsWith("/")) return false
      if (rule == "<all_urls>" || rule == "*") return true
      if ("://" !in rule) return glob(rule, host + path)
      val protocol = rule.substringBefore("://").lowercase()
      if (scheme != "*" && !glob(protocol, scheme)) return false
      val rest = rule.substringAfter("://")
      val target = rest.substringBefore('/').lowercase()
      if (':' in target && !glob(target.substringAfter(':'), authority.substringAfter(':', ""))) return false
      return hostMatches(target.substringBefore(':')) && glob("/" + rest.substringAfter('/', "*"), path)
    }

    // Only '*' is special. Never run arbitrary script regexes on the UI thread.
    private fun glob(pattern: String, value: String): Boolean {
      if ('*' !in pattern) return pattern == value
      val parts = pattern.split('*')
      if (!value.startsWith(parts.first()) || !value.endsWith(parts.last())) return false
      var offset = parts.first().length
      for (i in 1 until parts.lastIndex) {
        val start = value.indexOf(parts[i], offset)
        if (start < 0) return false
        offset = start + parts[i].length
      }
      return offset <= value.length - parts.last().length
    }
  }
}
