package com.jeraypop.adkit

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 广告总开关：从多个服务端地址并行读取开关配置，谁先解析成功用谁。
 *
 * 支持两种返回格式：
 * 1. 直接返回配置 JSON；
 * 2. GitHub Release API 返回的 JSON，配置 JSON 放在 body 字段里。
 *
 * 配置 JSON 写法：
 * ```
 * {
 *   "adswitch": true,                 // 全局总开关：所有版本都读它
 *   "versionSwitch": {                // 版本开关：只有命中 versionCode 的版本才生效
 *     "versionCode": 400,
 *     "switch": false
 *   },
 *   "splashIntervalMins": 6          // 回前台补开屏的最小间隔（分钟）；不写则用宿主本地配置，0 表示不限制
 * }
 * ```
 *
 * - 当前 App 的 versionCode == versionSwitch.versionCode：按 versionSwitch.switch 决定；
 * - 其它情况：按 adswitch 决定，缺省视为 true；
 * - 老版本客户端只认 adswitch，永远不会被 versionSwitch 影响；
 * - splashIntervalMins 用于覆盖宿主配置的回前台补开屏间隔（单位分钟，最长按 24 小时处理）。
 *
 * 所有地址都请求失败或超时也按 true 处理，避免服务不可用时广告全部消失。
 */
internal object AdSwitch {

    private const val CONNECT_TIMEOUT_MS = 1500
    private const val READ_TIMEOUT_MS = 1500

    /** 开关缓存时间：长时间运行的应用可定期刷新，无需重启 */
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    /** 服务端下发的「回前台补开屏」间隔字段名，单位分钟 */
    private const val KEY_SPLASH_INTERVAL_MINS = "splashIntervalMins"

    /** 服务端可配置的间隔上限：24 小时，避免配错导致开屏长期不出现 */
    private const val MAX_SPLASH_INTERVAL_MINS = 24 * 60L

    private const val MS_PER_MINUTE = 60_000L

    private const val USER_AGENT = "AdKit"

    private const val KEY_ADSWITCH = "adswitch"

    /** 剩余配额低于该值时不再请求，等限流重置后再试 */
    private const val MIN_REMAINING_REQUESTS = 2L

    private const val PREFS_NAME = "adkit_ad_switch"

    private var appContext: Context? = null

    @Volatile
    private var enabled = true

    /** 服务端下发的开屏间隔；null 表示服务端没配，用宿主本地值 */
    @Volatile
    private var splashIntervalOverrideMs: Long? = null

    @Volatile
    private var resolved = false

    @Volatile
    private var fetching = false

    @Volatile
    private var lastResolvedAt = 0L

    /** 宿主 App 的 versionCode，用于 versionSwitch 判断；未设置时视为 -1 */
    @Volatile
    private var appVersionCode = -1L

    private var fetchedUrls: List<String> = emptyList()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val waiters = mutableListOf<(Boolean) -> Unit>()

    /**
     * 由 AdKit.setup 传入宿主 Context，库内自己读取 versionCode，
     * 宿主不需要额外传版本号。必须在第一次 fetch 之前调用。
     */
    fun attach(context: Context) {
        appContext = context.applicationContext
        if (appVersionCode >= 0) return

        val ctx = context.applicationContext

        appVersionCode = runCatching {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }.getOrDefault(-1L)

        AdLog.d("宿主 versionCode=$appVersionCode")
    }

    fun isEnabled(): Boolean = enabled

    fun isResolved(): Boolean = resolved

    /** 该次拉取解析出的配置：开关 + 服务端开屏间隔（null 表示没配） */
    private data class SwitchResult(
        val enabled: Boolean,
        val splashIntervalMs: Long?
    )

    /**
     * 当前生效的「回前台补开屏」间隔：服务端下发了就用服务端值，否则用宿主本地配置。
     */
    fun splashIntervalMs(defaultMs: Long): Long = splashIntervalOverrideMs ?: defaultMs

    /**
     * 拉取开关：多个地址并行请求，谁先解析成功就用谁。
     * 同一批地址在缓存有效期（10 分钟）内只请求一次；全部失败时保持默认开启。
     * 只应在隐私政策同意后调用。
     */
    fun fetch(urls: List<String>) {
        val targets = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { AdConfig.DEFAULT_AD_SWITCH_URLS }
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (fetching) return
            if (resolved && fetchedUrls == targets && now - lastResolvedAt < CACHE_TTL_MS) return
            fetching = true
            fetchedUrls = targets
        }

        Thread({
            AdLog.d("开始请求广告开关：$targets")
            val result = fetchFirst(targets)
                ?: SwitchResult(enabled = true, splashIntervalMs = null)
            resolve(result)
        }, "adkit-ad-switch").start()
    }

    /** 并行请求所有地址，返回第一个解析成功的结果；全部失败或超时返回 null */
    private fun fetchFirst(urls: List<String>): SwitchResult? {
        val result = AtomicReference<SwitchResult?>(null)
        val latch = CountDownLatch(1)
        urls.forEach { url ->
            Thread({
                val parsed = request(url) ?: return@Thread
                if (result.compareAndSet(null, parsed)) {
                    AdLog.d("广告开关命中：$url")
                    latch.countDown()
                }
            }, "adkit-ad-switch-fetch").apply { isDaemon = true }.start()
        }
        latch.await(CONNECT_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS)
        return result.get()
    }

    /** 请求单个地址；失败返回 null，不抛异常 */
    private fun request(url: String): SwitchResult? {
        val cache = loadCache(url)
        val now = System.currentTimeMillis()
        if (now < cache.blockedUntil) {
            AdLog.w("广告开关跳过 $url：限流中，${(cache.blockedUntil - now) / 1000}s 后重试")
            return null
        }
        val startedAt = System.currentTimeMillis()
        return try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
                if (!cache.etag.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", cache.etag)
                }
            }
            try {
                val code = connection.responseCode
                updateRateLimit(url, connection, code, now)
                when {
                    // 304 不消耗 GitHub 未认证配额，直接复用本地缓存
                    code == HttpURLConnection.HTTP_NOT_MODIFIED -> {
                        AdLog.d("广告开关未变更（304）：$url 耗时=${System.currentTimeMillis() - startedAt}ms")
                        cache.result
                    }
                    code in 200..299 -> {
                        val text = connection.inputStream.bufferedReader().use { it.readText() }
                        val json = extractConfig(text)
                        if (json == null) {
                            AdLog.w("广告开关未解析到 $KEY_ADSWITCH：$url 耗时=${System.currentTimeMillis() - startedAt}ms")
                            return null
                        }
                        val result = parseConfig(json)
                        saveResult(url, connection.getHeaderField("ETag"), result)
                        AdLog.d("广告开关请求完成：$url 耗时=${System.currentTimeMillis() - startedAt}ms")
                        result
                    }
                    else -> {
                        AdLog.w("广告开关请求失败 $url httpCode=$code 耗时=${System.currentTimeMillis() - startedAt}ms")
                        null
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            AdLog.w("广告开关请求异常 $url: ${e.message} 耗时=${System.currentTimeMillis() - startedAt}ms")
            null
        }
    }

    /**
     * 读取 GitHub 限流响应头：
     * - 剩余配额见底时，按 X-RateLimit-Reset 记录恢复时间，期间不再请求；
     * - 403/429 时按 Retry-After 或 X-RateLimit-Reset 退避。
     */
    private fun updateRateLimit(
        url: String,
        connection: HttpURLConnection,
        code: Int,
        now: Long
    ) {
        val remaining = connection.getHeaderField("X-RateLimit-Remaining")?.toLongOrNull()
        val resetMs = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()?.let { it * 1000L }
        val blockedUntil = when {
            remaining != null && remaining <= MIN_REMAINING_REQUESTS && resetMs != null -> resetMs
            code == 403 || code == 429 -> {
                connection.getHeaderField("Retry-After")?.toLongOrNull()?.let { now + it * 1000L }
                    ?: resetMs
            }
            else -> null
        }
        if (blockedUntil != null && blockedUntil > now) {
            saveBlockedUntil(url, blockedUntil)
            AdLog.w("广告开关限流 $url：剩余=${remaining ?: -1}，${(blockedUntil - now) / 1000}s 内跳过")
        }
    }

    /** 单个地址的本地缓存：ETag、上次解析结果、限流截止时间 */
    private data class SourceCache(
        val etag: String?,
        val result: SwitchResult?,
        val blockedUntil: Long
    )

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun cacheKey(url: String) = url

    private fun loadCache(url: String): SourceCache {
        val p = prefs() ?: return SourceCache(null, null, 0L)
        val k = cacheKey(url)
        val splash = p.getLong("${k}_splash", -1L)
        val result = if (p.getBoolean("${k}_has", false)) {
            SwitchResult(
                enabled = p.getBoolean("${k}_enabled", true),
                splashIntervalMs = splash.takeIf { it >= 0L }
            )
        } else {
            null
        }
        return SourceCache(
            etag = p.getString("${k}_etag", null),
            result = result,
            blockedUntil = p.getLong("${k}_blocked", 0L)
        )
    }

    private fun saveResult(url: String, etag: String?, result: SwitchResult) {
        val p = prefs() ?: return
        val k = cacheKey(url)
        p.edit()
            .putString("${k}_etag", etag)
            .putBoolean("${k}_has", true)
            .putBoolean("${k}_enabled", result.enabled)
            .putLong("${k}_splash", result.splashIntervalMs ?: -1L)
            .apply()
    }

    private fun saveBlockedUntil(url: String, until: Long) {
        val p = prefs() ?: return
        val k = cacheKey(url)
        p.edit().putLong("${k}_blocked", until).apply()
    }

    /**
     * 兼容两种返回格式：
     * 1. 直接返回开关 JSON；
     * 2. GitHub Release API 返回的 JSON，开关 JSON 放在 body 字段里。
     */
    private fun extractConfig(text: String): JSONObject? {
        val direct = runCatching { JSONObject(text) }.getOrNull()
        if (direct != null) {
            if (direct.has(KEY_ADSWITCH)) return direct
            val body = direct.optString("body")
            if (body.isNotBlank()) {
                extractSwitchJson(body)?.let { return it }
            }
        }
        return extractSwitchJson(text)
    }

    /** 从任意文本（如 release body、代码块）里找出包含 adswitch 的 JSON 对象 */
    private fun extractSwitchJson(text: String): JSONObject? {
        var start = text.indexOf('{')
        while (start >= 0) {
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until text.length) {
                val c = text[i]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                    continue
                }
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val candidate = text.substring(start, i + 1)
                            val json = runCatching { JSONObject(candidate) }.getOrNull()
                            if (json?.has(KEY_ADSWITCH) == true) return json
                            break
                        }
                    }
                }
            }
            start = text.indexOf('{', start + 1)
        }
        return null
    }

    /**
     * 解析整份配置：广告开关 + 可选的「回前台补开屏」间隔。
     * splashIntervalMins 单位为分钟，缺省或为负数视为未配置；0 表示不限制；超过上限按上限处理。
     */
    private fun parseConfig(json: JSONObject): SwitchResult {
        val enabled = resolveEnabled(json)
        val rawMins = json.optLong(KEY_SPLASH_INTERVAL_MINS, -1L)
        val intervalMs = when {
            rawMins < 0L -> null
            rawMins > MAX_SPLASH_INTERVAL_MINS -> {
                AdLog.w("服务端 $KEY_SPLASH_INTERVAL_MINS=$rawMins 超过上限，按 $MAX_SPLASH_INTERVAL_MINS 分钟处理")
                MAX_SPLASH_INTERVAL_MINS * MS_PER_MINUTE
            }
            else -> rawMins * MS_PER_MINUTE
        }
        if (intervalMs != null) {
            AdLog.d("服务端 $KEY_SPLASH_INTERVAL_MINS=${intervalMs / MS_PER_MINUTE} 分钟（${intervalMs}ms）")
        }
        return SwitchResult(enabled, intervalMs)
    }

    /**
     * 计算本次生效的开关值：
     * - 版本号命中 versionSwitch.versionCode → 用 versionSwitch.switch；
     * - 否则用全局 adswitch（缺省 true）。
     */
    private fun resolveEnabled(json: JSONObject): Boolean {
        val globalEnabled = json.optBoolean("adswitch", true)
        val versionSwitch = json.optJSONObject("versionSwitch")
            ?: return globalEnabled

        val targetVersionCode = versionSwitch.optLong("versionCode", -1L)

        if (targetVersionCode < 0 || targetVersionCode != appVersionCode) {
            AdLog.d("versionSwitch 未命中（当前 $appVersionCode，目标 $targetVersionCode），使用 adswitch=$globalEnabled")
            return globalEnabled
        }

        val effective = versionSwitch.optBoolean("switch", globalEnabled)
        AdLog.d("versionSwitch 命中 versionCode=$targetVersionCode switch=$effective")

        return effective
    }

    private fun resolve(result: SwitchResult) {
        val value = result.enabled
        val listeners = synchronized(this) {
            enabled = value
            resolved = true
            fetching = false
            lastResolvedAt = System.currentTimeMillis()
            // 请求失败时 result.splashIntervalMs 为 null：保留上一次的服务端值，不清空
            result.splashIntervalMs?.let { splashIntervalOverrideMs = it }
            val copy = waiters.toList()
            waiters.clear()
            copy
        }
        AdLog.d("广告开关 enabled=$value appVersionCode=$appVersionCode（等待中 ${listeners.size} 个）")
        if (listeners.isNotEmpty()) {
            mainHandler.post {
                AdLog.d("唤醒等待中的 await，enabled=$value")
                listeners.forEach { it(value) }
            }
        }
    }

    /**
     * 等待开关结果；超时则使用当前值（默认 true）。回调切到主线程。
     */
    fun await(timeoutMs: Long, callback: (Boolean) -> Unit) {
        AdLog.d("await 进入：resolved=$resolved enabled=$enabled timeout=${timeoutMs}ms")
        if (resolved) {
            mainHandler.post {
                AdLog.d("await 已解析立即回调 enabled=$enabled")
                callback(enabled)
            }
            return
        }
        synchronized(this) {
            if (!resolved) {
                waiters.add(callback)
                mainHandler.postDelayed({
                    var timedOut = false
                    synchronized(this) {
                        if (!resolved) {
                            waiters.remove(callback)
                            timedOut = true
                        }
                    }
                    if (timedOut) {
                        AdLog.w("await 超时（${timeoutMs}ms），按当前值放行 enabled=$enabled")
                        callback(enabled)
                    }
                }, timeoutMs)
                return
            }
        }
        mainHandler.post {
            AdLog.d("await 注册时已被解析，回调 enabled=$enabled")
            callback(enabled)
        }
    }
}
