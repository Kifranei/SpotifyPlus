package dev.kifranei.spotifyplus.hook

import android.app.Application
import android.content.Context
import dev.kifranei.spotifyplus.BuildConfig
import dev.kifranei.spotifyplus.util.SpotifyPlusLog
import org.luckypray.dexkit.DexKitBridge

/**
 * Follows Spotify's own lyrics-translation selection so the Lyricon bridge mirrors what the user sees.
 *
 * The host persists the selection through a tiny facade class whose `<clinit>` uses the exact string
 * `key_selected_lyrics_translation_language` (obfuscated name; discovered with DexKit, cached per version).
 * Writes go through its `a(String)` method: a BCP-47 language code when the user picks a translation, or a
 * `__`-prefixed sentinel (`__off__` / `__original__`) when translation is switched off. The instance holds the
 * store object in field `a` and the static key object in field `c`; the store's string getter is invoked
 * reflectively for the initial value, so neither the backing format nor the read API needs to be known.
 *
 * State exposed to LyricsBridgeHook: [language] = selected code, [off] = user disabled translation.
 */
object TranslationFollowHook {
    private const val T = "tr-follow: "
    private const val ANCHOR = "key_selected_lyrics_translation_language"
    private const val CACHE = "spotifyplus_trfollow_cache"

    /** Selected translation language (e.g. "zh", "en"); null when unknown/not chosen. */
    @Volatile var language: String? = null
        private set

    /** True once the user explicitly switched translation off (`__`-sentinel written). */
    @Volatile var off: Boolean = false
        private set

    @Volatile private var installed = false

    data class Target(val cls: Class<*>, val write: java.lang.reflect.Method)

    fun install(app: Application, cl: ClassLoader) {
        if (installed) return
        runCatching { installUnsafe(app, cl) }.onFailure { SpotifyPlusLog.w(T + "install failed", it) }
    }

    private fun installUnsafe(app: Application, cl: ClassLoader) {
        val name = resolveClassName(app, cl) ?: run { SpotifyPlusLog.w(T + "writer class not found"); return }
        val cls = runCatching { cl.loadClass(name) }.getOrNull() ?: run { SpotifyPlusLog.w(T + "load $name failed"); return }
        val write = cls.declaredMethods.firstOrNull {
            !it.isSynthetic && it.parameterTypes.toList() == listOf(String::class.java) && it.returnType == Void.TYPE
        }?.also { it.isAccessible = true } ?: run { SpotifyPlusLog.w(T + "a(String) not found on $name"); return }

        // initial value: instance field a = store, static field c = key; store getter (key, null) -> String
        ModernHookRuntime.hookMethod(cls.declaredConstructors.first { !it.isSynthetic }, object : ModernHookRuntime.MethodHook() {
            override fun afterHookedMethod(p: ModernHookRuntime.MethodHookParam) {
                runCatching {
                    val self = p.thisObject ?: return@runCatching
                    val store = fld(self, "a") ?: return@runCatching
                    val key = cls.getDeclaredField("c").also { it.isAccessible = true }.get(null)
                    val getter = store.javaClass.declaredMethods.firstOrNull {
                        !it.isSynthetic && it.parameterTypes.size == 2 && it.parameterTypes[1] == String::class.java && it.returnType == String::class.java
                    }?.also { it.isAccessible = true } ?: return@runCatching
                    val cur = runCatching { getter.invoke(store, key, null) as? String }.getOrNull()
                    apply(cur, "initial")
                }.onFailure { SpotifyPlusLog.w(T + "initial read failed", it) }
            }
        })
        ModernHookRuntime.hookMethod(write, object : ModernHookRuntime.MethodHook() {
            override fun beforeHookedMethod(p: ModernHookRuntime.MethodHookParam) {
                apply(p.args.getOrNull(0) as? String, "write")
            }
        })
        installed = true
        SpotifyPlusLog.i(T + "hooked $name (writes + initial state)")
        hookMobiusUpdate(app, cl)
    }

    /**
     * Off-state is session-only Mobius model state — it never reaches the persisted writer. The update function
     * (static, two params, uses the exact "__off__" sentinel) runs on every state transition; afterwards the model
     * is duck-scanned for a field whose value is the selection sentinel / a BCP-47 code.
     */
    private fun hookMobiusUpdate(app: Application, cl: ClassLoader) {
        if (!DexResolver.ensureNative()) return
        val ai = app.applicationInfo
        val apks = (listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())).distinct()
        var target: Pair<String, String>? = null
        for (apk in apks) {
            if (target != null) break
            runCatching {
                DexKitBridge.create(apk).use { b ->
                    target = b.findMethod { matcher { usingEqStrings("__off__") } }
                        .firstOrNull { it.isMethod && it.paramTypeNames.size == 2 && java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        ?.let { it.className to it.methodName }
                }
            }
        }
        val (cn, mn) = target ?: run { SpotifyPlusLog.w(T + "mobius update not found"); return }
        val cls = runCatching { cl.loadClass(cn) }.getOrNull() ?: return
        val m = cls.declaredMethods.firstOrNull { it.name == mn && it.parameterTypes.size == 2 } ?: return
        ModernHookRuntime.hookMethod(m, object : ModernHookRuntime.MethodHook() {
            override fun afterHookedMethod(p: ModernHookRuntime.MethodHookParam) {
                for (a in p.args) {
                    val sel = scanSelection(a) ?: continue
                    apply(sel, "model")
                    return
                }
            }
        })
        SpotifyPlusLog.i(T + "mobius update hooked $cn.$mn")
    }

    private val SEL_LANG = Regex("^[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8})*$")

    /** Finds the translation-selection value inside a Mobius model: a String field (1 level deep) that is either
     *  a `__…__` sentinel or a bare language code. Lyrics text never matches these shapes. */
    private fun scanSelection(model: Any?, depth: Int = 0): String? {
        if (model == null || depth > 1) return null
        val cls = model.javaClass
        if (!cls.name.startsWith("p.")) return null
        for (f in cls.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            runCatching {
                f.isAccessible = true
                when (val v = f.get(model)) {
                    is String -> if (v.startsWith("__") && v.endsWith("__") || SEL_LANG.matches(v)) return v
                    else -> if (depth == 0 && v != null && v.javaClass.name.startsWith("p.")) scanSelection(v, depth + 1)?.let { return it }
                }
            }
        }
        return null
    }

    private fun fld(o: Any, name: String): Any? = runCatching {
        o.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(o)
    }.getOrNull()

    private fun apply(value: String?, how: String) {
        if (value == null) return
        val newOff: Boolean
        val newLang: String?
        if (value.startsWith("__")) { newOff = true; newLang = null } else { newOff = false; newLang = value }
        if (newOff == off && newLang == language) return  // Mobius updates fire per event; only act on real changes
        off = newOff; language = newLang
        SpotifyPlusLog.i(T + "$how: value=$value -> language=$language off=$off")
        LyricsBridgeHook.onTranslationSelectionChanged()
    }

    /** DexKit discovery of the writer class by its clinit anchor; cached per (version, update, module). */
    private fun resolveClassName(app: Application, cl: ClassLoader): String? {
        val sp = app.getSharedPreferences(CACHE, Context.MODE_PRIVATE)
        val info = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val key = "${info?.versionName}|${info?.lastUpdateTime}|${BuildConfig.VERSION_CODE}"
        if (sp.getString("key", null) == key) sp.getString("writer", null)?.let { cached ->
            if (runCatching { cl.loadClass(cached) }.isSuccess) return cached
        }
        if (!DexResolver.ensureNative()) return null
        val ai = app.applicationInfo
        val apks = (listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())).distinct()
        var found: String? = null
        for (apk in apks) {
            if (found != null) break
            runCatching {
                DexKitBridge.create(apk).use { b ->
                    found = b.findMethod { matcher { usingEqStrings(ANCHOR) } }
                        .firstOrNull { it.isStaticInitializer }?.className
                }
            }.onFailure { SpotifyPlusLog.w(T + "dexkit scan failed on $apk", it) }
        }
        if (found != null) sp.edit().putString("key", key).putString("writer", found).apply()
        SpotifyPlusLog.i(T + "writer=$found")
        return found
    }
}
