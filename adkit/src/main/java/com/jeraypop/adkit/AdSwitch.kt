package com.jeraypop.adkit

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 广告总开关：从服务端 JSON 读取开关配置。
 *
 * 两种写法可以共存：
 * ```
 * {
 *   "adswitch": true,                 // 全局总开关：所有版本都读它
 *   "versionSwitch": {                // 版本开关：只有命中 versionCode 的版本才生效
 *     "versionCode": 400,
 *     "switch": false
 *   }
 * }
 * ```
 *
 * - 当前 App 的 versionCode == versionSwitch.versionCode：按 versionSwitch.switch 决定；
 * - 其它情况：按 adswitch 决定，缺省视为 true；
 * - 老版本客户端只认 adswitch，永远不会被 versionSwitch 影响。
 *
 * 请求失败或超时也按 true 处理，避免服务不可用时广告全部消失。
 */
internal object AdSwitch {

    private const val CONNECT_TIMEOUT_MS = 3000
    private const val READ_TIMEOUT_MS = 3000

    /** 开关缓存时间：长时间运行的应用可定期刷新，无需重启 */
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var enabled = true

    @Volatile
    private var resolved = false

    @Volatile
    private var fetching = false

    @Volatile
    private var lastResolvedAt = 0L

    /** 宿主 App 的 versionCode，用于 versionSwitch 判断；未设置时视为 -1 */
    @Volatile
    private var appVersionCode = -1L

    private var fetchedUrl: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val waiters = mutableListOf<(Boolean) -> Unit>()

    /**
     * 由 AdKit.setup 传入宿主 Context，库内自己读取 versionCode，
     * 宿主不需要额外传版本号。必须在第一次 fetch 之前调用。
     */
    fun attach(context: Context) {
        if (appVersionCode >= 0) return

        val appContext = context.applicationContext

        appVersionCode = runCatching {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)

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

    /**
     * 拉取开关。同一 url 在缓存有效期（10 分钟）内只请求一次；失败时保持默认开启。
     * 只应在隐私政策同意后调用。
     */
    fun fetch(url: String?) {
        val target = url?.takeIf { it.isNotBlank() } ?: AdConfig.DEFAULT_AD_SWITCH_URL
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (fetching) return
            if (resolved && fetchedUrl == target && now - lastResolvedAt < CACHE_TTL_MS) return
            fetching = true
            fetchedUrl = target
        }

        Thread({
            AdLog.d("开始请求广告开关：$target")
            var result = true
            try {
                val connection = (URL(target).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                }
                try {
                    val code = connection.responseCode
                    if (code in 200..299) {
                        val body = connection.inputStream.bufferedReader().use { it.readText() }
                        result = resolveEnabled(JSONObject(body))
                    } else {
                        AdLog.w("广告开关请求失败 httpCode=$code")
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                AdLog.w("广告开关请求异常: ${e.message}")
            }
            resolve(result)
        }, "adkit-ad-switch").start()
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

    private fun resolve(value: Boolean) {
        val listeners = synchronized(this) {
            enabled = value
            resolved = true
            fetching = false
            lastResolvedAt = System.currentTimeMillis()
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
