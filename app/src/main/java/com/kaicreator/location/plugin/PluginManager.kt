package com.kaicreator.location.plugin

import android.content.Context
import dalvik.system.DexClassLoader
import com.kaicreator.location.contract.CONTRACT_VERSION
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import com.kaicreator.location.core.AppConfig
import com.kaicreator.location.core.Downloader
import com.kaicreator.location.core.L
import com.kaicreator.location.core.PluginState
import com.kaicreator.location.core.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** 已加载到内存的插件 */
internal class LoadedPlugin(val name: String, val version: Int, val collectors: List<Collector>)

/** 服务器下发的一行插件信息 */
internal class RemotePlugin(val name: String, val version: Int, val url: String, val sha256: String) {
    companion object {
        private val NAME_RE = Regex("[a-z0-9_-]{1,32}")

        fun parseAll(arr: JSONArray?): List<RemotePlugin> {
            if (arr == null) return emptyList()
            val out = ArrayList<RemotePlugin>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "")
                val url = o.optString("url", "")
                val sha = o.optString("sha256", "").lowercase()
                val version = o.optInt("version", 0)
                if (version > 0 && NAME_RE.matches(name) && url.isNotBlank() && url.length <= 2048 && sha.matches(Regex("[0-9a-f]{64}"))) {
                    out.add(RemotePlugin(name, version, url, sha))
                }
            }
            return out
        }
    }
}

/** 插件产生的一条记录:data 为插件自定义的 JSON 文本 */
internal class PluginRecord(val plugin: String, val ts: Long, val data: String)

/**
 * 插件管理器:安装(验签 → 落盘 → 加载)、运行、失败回滚、与服务器同步。
 * 全部方法只能在服务的工作线程上调用。
 *
 * 插件来源有两个,走同一条路径、同样验签:
 * - 内置:宿主安装包 assets/plugins/ 里的首批发插件,首次运行时装入,保证装完即用;
 * - 服务器:上报响应里列出更高版本时下载安装。
 *
 * 回滚规则:同一插件连续 [MAX_FAILURES] 次采集抛异常,就回退到上一个版本;没有上一个版本就停用,
 * 并把这个版本记入黑名单,不再安装。服务器下发更新的版本时再重新启用。
 */
internal class PluginManager(private val context: Context, private val prefs: Prefs) {

    private val loaded = LinkedHashMap<String, LoadedPlugin>()
    private var states: MutableMap<String, PluginState> = LinkedHashMap()
    private var initialized = false

    val isInitialized: Boolean get() = initialized

    fun init() {
        if (initialized) return
        states = prefs.pluginStates()
        installBundled()
        loadAll()
        initialized = true
    }

    /** 已加载的插件,按名字排序 */
    fun plugins(): List<LoadedPlugin> = loaded.values.sortedBy { it.name }

    fun state(name: String): PluginState = states.getOrPut(name) { PluginState() }

    /** 是否到了该插件采一次的时候 */
    fun isDue(name: String, cfg: AppConfig, now: Long): Boolean {
        if (!cfg.pluginEnabled(name)) return false
        val st = state(name)
        if (st.lastRunAt <= 0 || now < st.lastRunAt) return true
        return now - st.lastRunAt >= cfg.pluginIntervalSec(name) * 1000L / 2
    }

    /** 运行一个插件。任何一个采集器抛异常都只记为失败,不会拖垮宿主。 */
    fun collect(plugin: LoadedPlugin, host: HostApi): List<PluginRecord> {
        val st = state(plugin.name)
        st.lastRunAt = System.currentTimeMillis()
        val out = ArrayList<PluginRecord>()
        var failed = false
        for (collector in plugin.collectors) {
            try {
                for (r in collector.collect(host)) out.add(PluginRecord(plugin.name, r.ts, r.data.toString()))
            } catch (e: Throwable) {
                if (e is ThreadDeath || e is VirtualMachineError) throw e
                failed = true
                st.fail++
                st.lastError = "${e.javaClass.simpleName}: ${e.message}".take(160)
                L.w("plugin ${plugin.name} v${plugin.version} failed (${st.fail}/$MAX_FAILURES): $e")
                if (st.fail >= MAX_FAILURES) rollback(plugin.name)
                break
            }
        }
        if (!failed) {
            st.fail = 0
            st.lastError = null
        }
        save()
        return out
    }

    /** 供状态页与诊断使用的插件状态 */
    fun diagnostics(): JSONArray = JSONArray().apply {
        for (name in (loaded.keys + states.keys).toSortedSet()) {
            val st = state(name)
            put(
                JSONObject().apply {
                    put("name", name)
                    put("version", st.version)
                    put("loaded", loaded.containsKey(name))
                    put("fail", st.fail)
                    put("disabled", st.disabled)
                    put("lastRunAt", st.lastRunAt)
                    put("error", st.lastError ?: JSONObject.NULL)
                }
            )
        }
    }

    /** 按服务器下发的清单同步:只装比本机新的版本,黑名单里的不装 */
    fun sync(list: List<RemotePlugin>, baseUrl: String, token: String) {
        for (remote in list) {
            val st = state(remote.name)
            if (remote.version <= st.version || remote.version in st.bad) continue
            L.i("server offers plugin ${remote.name} v${remote.version} (have v${st.version}); downloading")
            val tmp = File(context.cacheDir, "plugin-download.spk")
            val file = Downloader.download(context, baseUrl, remote.url, token, remote.sha256, tmp, MAX_PLUGIN_BYTES)
            if (file == null) {
                L.w("plugin ${remote.name} v${remote.version} download failed; will retry on next report")
                continue
            }
            try {
                val plugin = install(file)
                if (plugin.name != remote.name || plugin.version != remote.version) {
                    throw IOException("包内容与清单不符: ${plugin.name} v${plugin.version}")
                }
                activate(plugin)
                st.disabled = false
                save()
                L.i("plugin ${plugin.name} updated to v${plugin.version} (previous v${st.prev})")
            } catch (e: Exception) {
                L.w("plugin ${remote.name} v${remote.version} rejected: $e")
                st.bad.add(remote.version)
                save()
            } finally {
                file.delete()
            }
        }
    }

    // ---------- 安装与加载 ----------

    /** 首次运行:把安装包里内置的插件装进来(已装过更高或相同版本的不动) */
    private fun installBundled() {
        val names = try {
            context.assets.list("plugins")
        } catch (e: Exception) {
            null
        } ?: return
        for (asset in names.filter { it.endsWith(".spk") }.sorted()) {
            try {
                val tmp = File(context.cacheDir, "bundled-$asset")
                context.assets.open("plugins/$asset").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                val plugin = try {
                    install(tmp)
                } finally {
                    tmp.delete()
                }
                val st = state(plugin.name)
                if (st.disabled) continue
                if (plugin.version > st.version) {
                    activate(plugin)
                    L.i("installed bundled plugin ${plugin.name} v${plugin.version}")
                }
            } catch (e: Exception) {
                L.w("bundled plugin $asset rejected: $e")
            }
        }
    }

    private fun loadAll() {
        for ((name, st) in states.toList()) {
            if (st.version > 0 && !loaded.containsKey(name)) {
                try {
                    loaded[name] = load(name, st.version)
                } catch (e: Exception) {
                    L.w("plugin $name v${st.version} failed to load: $e")
                    st.lastError = "${e.javaClass.simpleName}: ${e.message}".take(160)
                }
            }
        }
        save()
    }

    /**
     * 把插件包放进安装目录并加载:验签 → 契约版本检查 → 落盘为只读 → 加载。
     * 任何一步失败都抛异常且不留半成品。
     */
    private fun install(source: File): LoadedPlugin {
        val manifest = verify(source)
        val name = manifest.getString("name")
        val version = manifest.getInt("version")
        if (!NAME_RE.matches(name) || version <= 0) throw IOException("插件清单不合法")
        val target = pluginFile(name, version)
        if (source != target) {
            target.delete()
            source.copyTo(target, overwrite = true)
        }
        // Android 14 起,动态加载的 DEX 文件必须是只读的
        target.setReadOnly()
        return try {
            load(name, version, target, manifest)
        } catch (e: Exception) {
            if (source != target) target.delete()
            throw e
        }
    }

    private fun verify(file: File): JSONObject = ZipFile(file).use { zip ->
        if (!PluginSignature.verify(zip)) throw SecurityException("插件签名校验失败")
        val manifestBytes = zip.readEntry("plugin.json") ?: throw IOException("插件包里没有 plugin.json")
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        if (manifest.getInt("contractVersion") != CONTRACT_VERSION) {
            throw IOException("契约版本不符: 插件 ${manifest.getInt("contractVersion")}, 宿主 $CONTRACT_VERSION")
        }
        manifest
    }

    private fun load(name: String, version: Int): LoadedPlugin {
        val file = pluginFile(name, version)
        if (!file.isFile) throw IOException("插件文件不存在: ${file.name}")
        return load(name, version, file, verify(file))
    }

    private fun load(name: String, version: Int, file: File, manifest: JSONObject): LoadedPlugin {
        val odex = File(context.codeCacheDir, "plugin-odex").apply { mkdirs() }
        // 父加载器是宿主:契约类和 Kotlin 标准库都从宿主取,插件包里不带这些
        val loader = DexClassLoader(file.absolutePath, odex.absolutePath, null, PluginManager::class.java.classLoader)
        val classes = manifest.getJSONArray("collectors")
        val collectors = (0 until classes.length()).map { i ->
            val cls = loader.loadClass(classes.getString(i))
            cls.getDeclaredConstructor().newInstance() as? Collector ?: throw IOException("${cls.name} 不是采集器")
        }
        return LoadedPlugin(name, version, collectors)
    }

    private fun activate(plugin: LoadedPlugin) {
        val st = state(plugin.name)
        if (st.version > 0 && st.version != plugin.version && pluginFile(plugin.name, st.version).isFile) st.prev = st.version
        st.version = plugin.version
        st.fail = 0
        st.lastError = null
        loaded[plugin.name] = plugin
        save()
    }

    private fun rollback(name: String) {
        val st = state(name)
        st.bad.add(st.version)
        if (st.prev > 0) {
            try {
                val previous = load(name, st.prev)
                st.version = st.prev
                st.prev = 0
                st.fail = 0
                st.lastError = null
                loaded[name] = previous
                L.w("plugin $name keeps failing: rolled back to v${previous.version}")
                save()
                return
            } catch (e: Exception) {
                L.w("plugin $name rollback to v${st.prev} failed: $e")
            }
        }
        loaded.remove(name)
        st.disabled = true
        st.fail = 0
        st.prev = 0
        L.w("plugin $name v${st.version} keeps failing and has no previous version: disabled")
        save()
    }

    private fun save() = prefs.savePluginStates(states)

    private fun pluginFile(name: String, version: Int): File = File(File(context.filesDir, "plugins"), "$name-v$version.spk")

    companion object {
        private const val MAX_FAILURES = 3
        private val MAX_PLUGIN_BYTES = 20L * 1024 * 1024
        private val NAME_RE = Regex("[a-z0-9_-]{1,32}")
    }
}
