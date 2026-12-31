package org.matrix.chromext

import org.junit.Assert.*
import org.junit.Test

class NetworkModuleTest {
  private val origin = "https://cdn.example/demo/config.snippet"
  private val sample = """
    #!name=Demo
    [rewrite_local]
    ^https://api\.example/echo url script-request-body ./test.js
    ^https://api\.example/echo url script-response-body ./test.js
    ^ignored url reject
    [mitm]
    hostname = %APPEND% api.example, *.example, site.example
  """.trimIndent()

  @Test fun quantumultUsesOnePinnedDependencyForBothPhases() {
    assertTrue(NetworkModule.looksLike(sample))
    val mod = NetworkModule.parse(sample,origin)
    assertEquals("Demo",mod.name)
    assertEquals(listOf("request","response"),mod.rules.map { it.phase })
    assertEquals(listOf("https://cdn.example/demo/test.js"),mod.links)
    assertEquals(listOf("api.example","site.example"),mod.hosts)
    assertEquals(1,mod.skipped)
    val source = mod.compile("function(config){}",listOf("site.example"),
        mapOf(mod.links.single() to "first\n// @grant GM_cookie\nlast"))
    assertTrue(source.contains("// @match https://site.example/*"))
    assertFalse(source.contains("// @match https://api.example"))
    assertFalse(source.contains("\n// @grant GM_cookie"))
    assertFalse(source.contains("// @require"))
  }

  @Test fun largeQuantumultHostListsAreNotSilentlyTruncatedOrAutoApproved() {
    val hosts = (1..30).map { "cdn$it.example" }
    val entries = hosts.joinToString(", ") { "$it, *.$it" }
    val mod = NetworkModule.parse(sample.substringBefore("hostname") + "hostname = $entries",origin)
    assertEquals(hosts,mod.hosts)
    assertEquals(30,mod.wildcardCount)
    assertTrue(NetworkModule.suggestedHosts(mod.hosts,null).isEmpty())
    assertThrows(IllegalArgumentException::class.java) { NetworkModule.domains(hosts.joinToString()) }
    val approved = listOf(hosts.last(),"manual.example")
    val compiled = mod.compile("function(config){}",approved,mapOf(mod.links.single() to "ok"))
    assertEquals(approved,NetworkModule.suggestedHosts(listOf("other.example"),compiled))
    val index = ScriptSearch()
    assertNotNull(index.find(mod.id,compiled,ScriptSearch.Query(hosts.last())))
    assertNull(index.find(mod.id,compiled,ScriptSearch.Query(hosts.first())))
  }

  @Test fun standaloneHostnameAndCommentsAreHandled() {
    val qx = "hostname = a.example,\tb.example, *.example # ignore.example"
    for (head in listOf("", "[rewrite_local]\n")) {
      val module = NetworkModule.parse(head + qx + "\n^https://a.example url script-request-header ./test.js",origin)
      assertEquals(listOf("a.example","b.example"),module.hosts)
      assertEquals(1,module.wildcardCount)
      assertEquals(0,module.skipped)
      assertEquals(module.hosts,NetworkModule.suggestedHosts(module.hosts,null))
    }
  }

  @Test fun loonAndSurgeAndShadowrocket() {
    val mod = NetworkModule.parse("""
      [Script]
      http-response ^https?:\/\/site\.example script-path=https://cdn.example/test.js, requires-body = true, argument="a=1,b=2"
      demo = type=http-request, pattern=^https://site\.example, script-path=./req.js, timeout=99
      other = type=http-response,pattern=echo,script-path=./res.js,requires-body=true,max-size=50
      off = type=http-response,pattern=echo,script-path=./off.js,enabled=false
    """.trimIndent(), origin)
    assertEquals(3,mod.rules.size)
    assertEquals("a=1,b=2",mod.rules.first().argument)
    assertTrue(mod.rules.first().body)
    assertEquals(10000,mod.rules[1].timeout)
    assertFalse(mod.rules[1].body)
    assertEquals(50,mod.rules.last().limit)
    assertEquals(1,mod.skipped)
  }

  @Test fun stashUsesProviderAndLiteralDomainsOnly() {
    val mod = NetworkModule.parse("""
      name: Stash
      http:
        mitm: [site.example, '*.invalid']
        script:
          - {name: demo, type: response, match: 'site\.example', require-body: true}
          - {name: demo, type: request, match: 'site\.example', binary-mode: true}
      script-providers:
        demo:
          url: https://cdn.example/demo.js
    """.trimIndent())
    assertEquals(listOf("site.example"),mod.hosts)
    assertTrue(mod.rules.single().body)
    assertEquals("site\\.example",mod.rules.single().pattern)
    assertEquals(1,mod.skipped)
  }

  @Test fun unsafeOrMissingConfigurationFailsClosed() {
    for (domain in listOf("", "*", "*.example", "foo.example/path", "user@site.example", "https://site.example", "127.0.0.1")) {
      assertThrows(IllegalArgumentException::class.java) { NetworkModule.domains(domain) }
    }
    for (url in listOf("http://test.example/a","file:///a","https://user:password@test.example/a","./local.js")) {
      assertThrows(IllegalArgumentException::class.java) { NetworkModule.parse("^a url script-request-body "+url) }
    }
    assertThrows(IllegalArgumentException::class.java) { NetworkModule.parse("[MITM]\nhostname = test.example") }
    assertThrows(Exception::class.java) { NetworkModule.parse("http: !!java.lang.System {}") }
  }

  @Test fun customSourcesAndRepositoryFiles() {
    for (ext in listOf("plugin","sgmodule","module","snippet","stoverride")) {
      val url = "https://cdn.example/demo.$ext"
      val source = CustomSource("测试",url)
      assertEquals(url,source.search("",1) { error("no download") }.single().download)
    }
    assertFalse(isScriptPath("unrelated.conf"))
  }

  @Test fun qxTrailingCommentsPreserveUrlAndFlags() {
    val mod = NetworkModule.parse("""
      [rewrite_local]
      (?i)^https://site\.example/api url script-response-body ./res.js?v=2 # test
      ^https://site\.example url script-request-header ./req.js ; test
      ^https://site\.example url script-response-header ./meta.js // test
      [mitm]
      hostname = site.example
    """.trimIndent(), origin)
    assertEquals(3, mod.rules.size)
    assertEquals("https://cdn.example/demo/res.js?v=2", mod.links.first())
    assertTrue(mod.rules.first().pattern.startsWith("(?i)"))
    assertEquals(listOf(true, false, false), mod.rules.map { it.body })
  }
}
