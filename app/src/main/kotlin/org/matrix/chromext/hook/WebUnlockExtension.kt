package org.matrix.chromext.hook

import android.os.SystemClock
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookMethod

/**
 * Bypass Quark's local CMS URL rules for all URL-scan requests.
 *
 * The scan callback, network decision path, warning handling and TLS validation remain native.
 * Only the local CMS rule list returned during UrlScanManager.u() is suppressed.
 */
object WebUnlockExtension {
  private data class ScanContext(val network: Boolean, val flag2: Boolean)

  @Volatile private var ready = false
  private val scanScope = ThreadLocal<ArrayDeque<ScanContext>>()
  private val scanStartedAt = ThreadLocal<ArrayDeque<Long>>()
  private val observedCallbackClasses = ConcurrentHashMap.newKeySet<Class<*>>()
  private val observedCallbackMethods = ConcurrentHashMap.newKeySet<Method>()

  private fun callbackValueShape(value: Any?): String = when (value) {
    null -> "null"
    is String -> "String(len=${value.length},scheme=${schemeOf(value)})"
    is Boolean -> "Boolean($value)"
    is Number -> "${value.javaClass.simpleName}($value)"
    is Collection<*> -> "${value.javaClass.simpleName}(size=${value.size})"
    is Map<*, *> -> "Map(size=${value.size})"
    else -> value.javaClass.name
  }

  private fun callbackMethodShape(method: Method): String =
      "${method.declaringClass.simpleName}#${method.name}(${method.parameterTypes.joinToString { it.simpleName }}):${method.returnType.simpleName}"

  /**
   * URL scans with network=true dispatch asynchronously. Observe the concrete callback
   * object so the eventual allow/block decision is visible instead of treating u()'s
   * short dispatch return as the end of the scan.
   */
  private fun observeCallback(callback: Any?) {
    if (callback == null) {
      Log.w("[WebUnlock] URL scan callback is null")
      return
    }
    val type = callback.javaClass
    if (!observedCallbackClasses.add(type)) return

    val signatures = mutableListOf<String>()
    var current: Class<*>? = type
    while (current != null && current != Any::class.java) {
      for (method in runCatching { current!!.declaredMethods }.getOrDefault(emptyArray())) {
        signatures.add(callbackMethodShape(method))
        if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers) ||
            Modifier.isStatic(method.modifiers) || method.isSynthetic || method.isBridge ||
            method.name in setOf("toString", "hashCode", "equals", "finalize", "clone")) continue
        if (!observedCallbackMethods.add(method)) continue
        runCatching {
          method.hookMethod {
            before { param ->
              Log.i("[WebUnlock] scan callback enter ${callbackMethodShape(method)} " +
                  "args=${param.args.joinToString { callbackValueShape(it) }}")
            }
            after { param ->
              Log.i("[WebUnlock] scan callback exit ${callbackMethodShape(method)} " +
                  "result=${callbackValueShape(param.result)} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }.onFailure {
          Log.w("[WebUnlock] callback hook unavailable ${callbackMethodShape(method)}: ${it.javaClass.simpleName}")
        }
      }
      current = current.superclass
    }
    Log.i("[WebUnlock] scan callback class=${type.name} " +
        "methods=${signatures.distinct().joinToString(";").take(1800)}")
  }

  private fun schemeOf(value: Any?): String =
      runCatching {
        URI((value as? String)?.trim() ?: "").scheme?.lowercase(Locale.ROOT)
      }.getOrNull() ?: "unknown"

  // i() may expose internal state text; record only its shape, never its contents.
  private fun stateShape(value: Any?): String = when (value) {
    null -> "null"
    is String -> {
      val kind = when {
        value.isBlank() -> "blank"
        value.length <= 16 && value.all { it.isDigit() } -> "numeric"
        schemeOf(value) in setOf("http", "https") -> "url"
        else -> "text"
      }
      "$kind(len=${value.length})"
    }
    else -> value.javaClass.simpleName
  }

  @Synchronized
  fun install(loader: ClassLoader) {
    if (ready) return
    runCatching {
      // Signatures verified in Quark 10.15.0.1125 classes5.dex.
      val manager = Class.forName("com.ucpro.feature.urlsecurity.UrlScanManager", false, loader)
      val callback = Class.forName("com.ucpro.feature.urlsecurity.a", false, loader)
      val policy = Class.forName("ha3.a", false, loader)
      val scan = manager.getDeclaredMethod("u", String::class.java,
          Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!, callback)
      val cmsRules = policy.getDeclaredMethod("a")
      check(scan.returnType == Void.TYPE && cmsRules.returnType == List::class.java)

      scan.hookMethod {
        before { param ->
          val now = SystemClock.elapsedRealtime()
          val stack = scanScope.get() ?: ArrayDeque<ScanContext>().also { scanScope.set(it) }
          val context = ScanContext(
              param.args.getOrNull(1) == true,
              param.args.getOrNull(2) == true)
          stack.addLast(context)
          runCatching { observeCallback(param.args.getOrNull(3)) }
              .onFailure { Log.w("[WebUnlock] callback observation failed: ${it.javaClass.simpleName}") }
          val times = scanStartedAt.get() ?: ArrayDeque<Long>().also { scanStartedAt.set(it) }
          times.addLast(now)
          runCatching {
            Log.i("[WebUnlock] UrlScanManager#u start scheme=${schemeOf(param.args.firstOrNull())} " +
                "network=${context.network} flag2=${context.flag2} " +
                "callback=${param.args.getOrNull(3)?.javaClass?.simpleName ?: "null"}")
          }
        }
        after { param ->
          val times = scanStartedAt.get()
          val started = times?.removeLastOrNull()
          if (times?.isEmpty() == true) scanStartedAt.remove()
          val stack = scanScope.get()
          stack?.removeLastOrNull()
          if (stack?.isEmpty() == true) scanScope.remove()
          runCatching {
            val elapsed = started?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
            val error = param.throwable?.javaClass?.simpleName ?: "none"
            Log.i("[WebUnlock] UrlScanManager#u returned dispatchMs=${elapsed ?: -1} error=$error")
          }
        }
      }

      cmsRules.hookMethod {
        after { param ->
          val context = scanScope.get()?.lastOrNull()
          if (context != null && param.throwable == null && param.result is List<*>) {
            val count = (param.result as List<*>).size
            // Replace only this method's returned value for the active scan; never mutate
            // Quark's stored CMS rules or affect calls made outside URL scanning.
            param.result = emptyList<Any>()
            Log.i("[WebUnlock] CMS local rules bypassed count=$count " +
                "network=${context.network} flag2=${context.flag2}")
          }
        }
      }

      ready = true

      runCatching {
        val state = manager.getDeclaredMethod("i")
        check(state.parameterCount == 0 && state.returnType == String::class.java)
        state.hookMethod {
          after { param ->
            runCatching {
              Log.i("[WebUnlock] UrlScanManager#i resultShape=${stateShape(param.result)} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }
      }.onFailure {
        Log.w("[WebUnlock] UrlScanManager#i observer unavailable: ${it.javaClass.simpleName}")
      }

      runCatching {
        val protection = manager.getDeclaredMethod("p")
        check(protection.parameterCount == 0 && protection.returnType == Boolean::class.javaPrimitiveType)
        protection.hookMethod {
          after { param ->
            runCatching {
              Log.i("[WebUnlock] UrlScanManager#p enabled=${param.result == true} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }
      }.onFailure {
        Log.w("[WebUnlock] UrlScanManager#p observer unavailable: ${it.javaClass.simpleName}")
      }

      Log.i("[WebUnlock] global CMS URL-rule bypass installed; native network/TLS checks retained")
    }.onFailure {
      ready = false
      Log.w("[WebUnlock] URL policy bypass unavailable: ${it.javaClass.simpleName}")
    }
  }
}
