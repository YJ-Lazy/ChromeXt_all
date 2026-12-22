package org.matrix.chromext

import org.junit.Assert.*
import org.junit.Test

class ScriptSearchTest {
  private val index = ScriptSearch()
  private fun search(q: String, vararg rules: String) = index.find("Studio:阅读助手",
      "\uFEFF// ==UserScript==\r\n// @version 2\r\n" +
      rules.joinToString("") { "  //@$it\r\n" } + "// ==/UserScript==\r\n// @match https://fake.cc/*",
      ScriptSearch.Query(q))

  @Test fun siteFindsEachScriptOnceWithoutNameOrNamespaceHits() {
    val rule = "*://*.cocoaview.cc/book/*"
    assertEquals(rule, search(" Cocoaview.CC ", "match $rule", "include https://cocoaview.cc/*")?.rule)
    assertNotNull(search("cocoaview.cc", "include\thttps://m.cocoaview.cc/page"))
    assertNotNull(search("m.cocoaview.cc", "match $rule"))
    assertNotNull(search("cocoaview.cc", """include /^https?:\/\/cocoaview\.cc\//"""))
    assertNull(search("cocoaview.cc", "match *://*/*", "match https://notcocoaview.cc/*",
        "match https://cocoaview.cc.example.org/*"))
  }

  @Test fun pageSearchChecksProtocolPathAndExclusions() {
    val rule = "match https://*.cocoaview.cc/book/*"
    val link = "https://m.cocoaview.cc/book/1?lang=zh#top"
    assertNotNull(search(link, rule))
    assertNotNull(search("cocoaview.cc/book/1", rule))
    assertNull(search("http://cocoaview.cc/book/1", rule))
    assertNull(search("https://cocoaview.cc/news/1", rule))
    assertNull(search(link, rule, "exclude *://*/book/1*"))
    assertNull(search(link, rule, "exclude-match https://m.cocoaview.cc/*"))
    assertNotNull(search(link, "match *://*/*"))
  }

  @Test fun excludeAndSourceBodyAreNotTargets() {
    assertNull(search("fake.cc", "exclude *://fake.cc/*", "require https://fake.cc/lib.js"))
    assertNull(search("cocoaview.cc", "match https://example.com/?q=cocoaview.cc"))
  }

  @Test fun metadataRefreshesOnEditAndKeywordSearchStillWorks() {
    assertEquals("2", search("stuDio")?.version)
    assertNotNull(search("阅读"))
    assertNull(search("", "match https://cocoaview.cc/*")?.rule)
    assertNotNull(search("cocoa", "include https://cocoaview.cc/*"))
    assertNull(search("cocoa", "include https://other.cc/*"))
  }
}
