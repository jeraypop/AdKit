package com.jeraypop.adkit

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.bytedance.sdk.openadsdk.AdSlot
import com.bytedance.sdk.openadsdk.CSJAdError
import com.bytedance.sdk.openadsdk.CSJSplashAd
import com.bytedance.sdk.openadsdk.TTAdNative
import com.bytedance.sdk.openadsdk.TTAdSdk
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray

/**
 * AdKit 内置开屏页：白底 + 应用图标 + 右上角倒计时，
 * 曝光后等广告关闭，超时/失败兜底进主页。
 */
class AdSplashActivity : Activity(),
    TTAdNative.CSJSplashAdListener,
    CSJSplashAd.SplashAdListener {

    internal companion object {
        /** 开屏结束后是否跳主页；从后台回前台补开屏时为 false */
        const val EXTRA_OPEN_HOME_AFTER = "com.jeraypop.adkit.extra_open_home_after"

        /** 外网可达探测站点：任意一个 HEAD 请求成功即视为能联网 */
        private val NET_PROBE_URLS = listOf(
            "https://www.baidu.com",
            "https://www.taobao.com",
            "https://www.jd.com",
            "https://www.qq.com"
        )

        private const val NET_PROBE_TIMEOUT_MS = 2000

        /** 开屏请求总预算（含重试），需小于开屏倒计时，避免拖慢启动 */
        private const val SPLASH_FETCH_BUDGET_MS = 4_500L
        /** 首次请求超时 */
        private const val FIRST_LOAD_TIMEOUT_MS = 2_500L
        /** 重试请求超时（更短，给后续重试留时间） */
        private const val RETRY_LOAD_TIMEOUT_MS = 1_500L
        /** 两次重试之间的间隔 */
        private const val RETRY_DELAY_MS = 250L
        /** 剩余预算低于该值时不再重试 */
        private const val MIN_RETRY_BUDGET_MS = 600L
    }

    /**
     * 联网失败的具体原因，判定顺序与文案对齐 XpqUtils 的 NetworkHelperFullSmart；
     * 探测出来时倒计时已经走掉几秒，所以会重新从 5 秒开始。
     */
    private enum class NetStatus(val hint: String) {
        /** 清单里缺少 INTERNET / ACCESS_NETWORK_STATE 权限 */
        NO_PERMISSION("网络异常：清单文件中未添加网络权限"),

        /** WiFi 和移动数据都没开 */
        UNAVAILABLE("网络异常：请检查WiFi或移动数据开关是否开启"),

        /** 有网络但对外请求全部失败：被防火墙或管家类软件禁止联网 */
        BLOCKED_BY_FIREWALL("网络异常：可能被防火墙阻止，或被管家类软件禁止联网"),

        /** 能拿到响应但站点不可用，多为 DNS 解析或目标站点异常 */
        SERVER_OR_DNS_ERROR("网络异常：目标网站维护或DNS解析问题")
    }

    private lateinit var root: RelativeLayout
    private lateinit var brandIcon: ImageView
    private lateinit var container: FrameLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvHint: TextView

    private var config: AdConfig? = null
    private var splashAd: CSJSplashAd? = null

    /** 结束后是否跳主页；后台回前台补开屏时为 false，只关掉自己 */
    private var openHomeAfter = true

    private var countdown = 0
    @Volatile
    private var clickableAd = false
    @Volatile
    private var blockByAccessibility = false
    @Volatile
    private var adExposure = false

    /** 已确认联网失败，界面转成「具体原因 + 倒计时」兜底 */
    private var networkFailed = false

    /** 系统启动页是否可以继续盖着（API 31+ 且成功接管） */
    private var systemSplashKept = false

    /** 开屏是否已经有结论（广告展示 / 无需等待），决定何时放走系统启动页 */
    @Volatile
    private var decided = false

    private var stopNext = false
    /** 已重试次数（不含首次请求） */
    private var retryCount = 0
    /** 首次请求开屏的开始时间，用于把重试限制在倒计时预算内 */
    private var fetchStartAt = 0L
    /** 已排队重试，期间忽略 SDK 紧随其后回调的 RenderFail */
    private var retryScheduled = false

    private val handler = Handler(Looper.getMainLooper())
    private val forceNext = Runnable { next() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        openHomeAfter = intent?.getBooleanExtra(EXTRA_OPEN_HOME_AFTER, true) ?: true

        val config = AdKit.currentConfig()
        if (config == null || config.splashAdId.isNullOrBlank()) {
            AdLog.w("跳过开屏：config 为空或未配置开屏广告位")
            next()
            return
        }
        this.config = config

        // 接管系统启动页（必须在 setContentView 之前），成功后等待阶段完全交给系统启动页
        systemSplashKept = attachSystemSplash()

        setContentView(createContentView(config))
        // 拿不到系统启动页（低版本等）才自绘品牌页；能接管时全程交给系统启动页，不再插兜底页
        if (!systemSplashKept) showLoadingPage()
        startCountdown(config.splashUi.countdownSeconds)

        // 断网（WiFi/移动数据都没开）时广告必然拉不到：直接给出具体原因，让 5 秒倒计时走完，
        // 不再白等 SDK 超时，也不会因为拉取瞬间失败而一闪就进主页。
        val issue = detectNetworkIssue()
        if (issue != null) {
            onNetworkUnavailable(issue, restartCountdown = false)
            return
        }

        // 系统说有网时再探一次外网是否真的可达：被管家类软件单独禁止联网时系统仍报「已联网」，
        // 但本应用对外请求会全部失败。探测与广告请求并行，谁先出结果用谁；
        // 探测结果通常要 1~2 秒，此时倒计时已走掉几秒，所以重新从 5 秒开始。
        probeNetworkAvailable { status ->
            if (status != null) onNetworkUnavailable(status, restartCountdown = true)
        }

        waitForSdkThenFetch()
    }

    /**
     * 首次安装时 SDK 可能刚 init，TTAdSdk.start 还是异步的。
     * 这里等 start 成功后再请求开屏，避免初始化未完成导致首次拉不到广告；
     * 等待期间倒计时照常走，倒计时结束仍未就绪就直接进主页。
     */
    private fun waitForSdkThenFetch() {
        if (!AdKit.initIfAgreed(this)) {
            AdLog.w("跳过开屏：广告 SDK 未初始化")
            next()
            return
        }

        // 等广告总开关，关闭时直接进主页。
        // 1.5s：实测常用地址（api.github.com 275ms、fastly 336ms、520821.cn 342ms）都在 1s 内返回，
        // 超过 1.5s 视为超时，按当前值（默认开启）放行，避免开屏被拖慢。
        AdSwitch.await(1500L) { enabled ->
            if (isFinishing || isDestroyed) return@await
            if (!enabled) {
                AdLog.d("广告开关已关闭，跳过开屏")
                next()
                return@await
            }
            AdKit.whenSdkStarted(this) { success ->
                if (isFinishing || isDestroyed) return@whenSdkStarted
                if (success) {
                    fetchSplash()
                } else {
                    // 网络是通的，只是 SDK 没起来：不强制等待，直接进主页
                    next()
                }
            }
        }
    }

    private fun dp(value: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        ).toInt()
    }

    private fun createContentView(config: AdConfig): View {
        // 背景/图标先不画：能接管系统启动页时，等待阶段完全交给系统启动页，避免两套图标大小位置不一致
        val root = RelativeLayout(this).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
        }
        this.root = root

        val brandIcon = ImageView(this).apply {
            id = View.generateViewId()
            if (config.splashUi.brandIconRes != 0) {
                setImageResource(config.splashUi.brandIconRes)
            } else {
                setImageDrawable(applicationInfo.loadIcon(packageManager))
            }
            visibility = View.INVISIBLE
        }
        this.brandIcon = brandIcon
        val brandLp = RelativeLayout.LayoutParams(dp(160f), dp(160f)).apply {
            addRule(RelativeLayout.CENTER_IN_PARENT)
        }
        root.addView(brandIcon, brandLp)

        tvTitle = TextView(this).apply {
            setTextColor(config.splashUi.countdownTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            isEnabled = false
            text = config.splashUi.countdownSeconds.toString()
            // 只有「广告拉不到」时才露出倒计时，正常有广告时不显示
            visibility = View.INVISIBLE
            setOnClickListener { next() }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x1F000000)
            }
        }

        val size = dp(32f)
        val titleLp = RelativeLayout.LayoutParams(size, size).apply {
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
            addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
            topMargin = statusBarHeight() + dp(12f)
            rightMargin = dp(16f)
        }
        root.addView(tvTitle, titleLp)

        tvHint = TextView(this).apply {
            setTextColor(config.splashUi.countdownTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val hintLp = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.WRAP_CONTENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            addRule(RelativeLayout.BELOW, brandIcon.id)
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            topMargin = dp(16f)
        }
        root.addView(tvHint, hintLp)

        container = FrameLayout(this).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(container)

        return root
    }

    private fun statusBarHeight(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 0
    }

    private fun startCountdown(seconds: Int) {
        countdown = seconds
        tvTitle.text = countdown.toString()
        handler.postDelayed(ticker, 1000L)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (adExposure) return

            countdown--
            if (countdown <= 0) {
                onCountdownEnd()
                return
            }
            tvTitle.text = countdown.toString()
            handler.postDelayed(this, 1000L)
        }
    }

    /** 倒计时走完：有广告就交给广告自己收尾，没广告直接进主页（网络正常时不强制等待） */
    private fun onCountdownEnd() {
        if (adExposure) return
        next()
    }

    /**
     * 联网失败时的兜底：不提前进主页，露出右上角倒计时并给出具体原因，等倒计时走完再进主页。
     * 网络正常但广告 SDK 拉取/渲染失败时不走这里，直接进主页。
     *
     * @param restartCountdown 探测类失败判定得比较晚（1~2 秒），需要重新从 5 秒开始倒计时
     */
    private fun onNetworkUnavailable(status: NetStatus, restartCountdown: Boolean) {
        if (adExposure || networkFailed) return
        networkFailed = true
        AdLog.w("开屏联网异常：${status.name}")

        // 回前台补开屏时主页就在后面，没必要再让用户干等
        if (!openHomeAfter) {
            next()
            return
        }

        if (restartCountdown) {
            handler.removeCallbacks(ticker)
            countdown = config?.splashUi?.countdownSeconds ?: 5
            tvTitle.text = countdown.toString()
            handler.postDelayed(ticker, 1000L)
            showFallbackHint(status.hint)
            return
        }

        // 倒计时已走完就直接进主页
        if (countdown <= 0) {
            next()
            return
        }
        showFallbackHint(status.hint)
    }

    private fun showFallbackHint(text: String) {
        if (isFinishing || isDestroyed) return
        showLoadingPage()
        decideSplash()
        tvHint.text = text
        tvHint.visibility = View.VISIBLE
        tvTitle.visibility = View.VISIBLE
    }

    /** 同步能判定的联网问题：权限缺失、WiFi/移动数据都没开；返回 null 表示需要再探外网 */
    private fun detectNetworkIssue(): NetStatus? {
        if (!hasNetworkPermission()) return NetStatus.NO_PERMISSION
        if (!isNetworkAvailable()) return NetStatus.UNAVAILABLE
        return null
    }

    /** 清单里是否声明了联网与网络状态权限（对应 XpqUtils 的 hasRequiredPermissions） */
    private fun hasNetworkPermission(): Boolean {
        val internet = checkSelfPermission(android.Manifest.permission.INTERNET) ==
                PackageManager.PERMISSION_GRANTED
        val networkState = checkSelfPermission(android.Manifest.permission.ACCESS_NETWORK_STATE) ==
                PackageManager.PERMISSION_GRANTED
        return internet && networkState
    }

    /**
     * 尝试把系统启动页（Starting Window）当作等待页留住：
     * 系统启动页的图标尺寸/位置由系统保证，各机型一致，比自绘品牌页更统一。
     * 低版本拿不到系统启动页，返回 false 由调用方画自绘品牌页。
     */
    private fun attachSystemSplash(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            AdLog.d("系统无启动页（API<31），使用自绘品牌页")
            return false
        }
        return try {
            installSplashScreen().setKeepOnScreenCondition { !decided }
            AdLog.d("已接管系统启动页，保持到开屏有结论")
            true
        } catch (e: Throwable) {
            AdLog.w("接管系统启动页失败：${e.message}")
            false
        }
    }

    /** 画自己的品牌页（背景色 + 图标），用在拿不到系统启动页或需要展示兜底提示时 */
    private fun showLoadingPage() {
        val config = config ?: return
        root.setBackgroundColor(config.splashUi.backgroundColor)
        brandIcon.visibility = View.VISIBLE
    }

    /** 给系统启动页一个放行的信号；keep 条件在下次绘制时才会重新求值，这里主动触发一帧 */
    private fun decideSplash() {
        if (decided) return
        decided = true
        if (!systemSplashKept) return
        window?.decorView?.let { decor ->
            decor.postInvalidateOnAnimation()
            decor.invalidate()
        }
    }

    /**
     * 系统层网络是否可用（对应 XpqUtils 的 isNetworkAvailable）。
     * 只用 NET_CAPABILITY_INTERNET：刚开机/刚联网时 VALIDATED 可能还没置位，用它会把好网络误判成断网。
     */
    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * 外网是否真的可达（对应 XpqUtils 的 canAccessAnyExternalSiteFastCached / checkFirewallStatus）：
     * 并发 HEAD 几个国内站点，任意一个 2xx/3xx 即视为可联网；
     * 拿到响应但都不正常判为站点/DNS 异常；全部连不上判为被防火墙或管家类软件拦截。
     * 可正常联网时回调 null。
     */
    private fun probeNetworkAvailable(onResult: (NetStatus?) -> Unit) {
        Thread({
            val reachable = AtomicBoolean(false)
            val responded = AtomicBoolean(false)
            val latch = CountDownLatch(NET_PROBE_URLS.size)

            NET_PROBE_URLS.forEach { url ->
                Thread({
                    try {
                        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "HEAD"
                            instanceFollowRedirects = false
                            connectTimeout = NET_PROBE_TIMEOUT_MS
                            readTimeout = NET_PROBE_TIMEOUT_MS
                            useCaches = false
                        }
                        try {
                            val code = connection.responseCode
                            responded.set(true)
                            if (code in 200..399) reachable.set(true)
                        } finally {
                            connection.disconnect()
                        }
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }, "adkit-net-probe").apply { isDaemon = true }.start()
            }

            latch.await(NET_PROBE_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS)
            val status = when {
                reachable.get() -> null
                responded.get() -> NetStatus.SERVER_OR_DNS_ERROR
                else -> NetStatus.BLOCKED_BY_FIREWALL
            }
            AdLog.d("开屏外网探测：${status?.name ?: "可正常联网"}")
            handler.post {
                if (!isFinishing && !isDestroyed) onResult(status)
            }
        }, "adkit-net-check").apply { isDaemon = true }.start()
    }

    private fun fetchSplash() {
        AdLog.d("开始请求开屏广告")
        val config = config ?: run {
            next()
            return
        }
        if (!AdKit.initIfAgreed(this)) {
            AdLog.w("跳过开屏：广告 SDK 未初始化")
            next()
            return
        }

        val adNative = TTAdSdk.getAdManager()?.createAdNative(this)
        if (adNative == null) {
            AdLog.e("TTAdNative 为空")
            next()
            return
        }

        if (fetchStartAt == 0L) fetchStartAt = SystemClock.uptimeMillis()
        retryScheduled = false
        val elapsed = SystemClock.uptimeMillis() - fetchStartAt
        val remaining = (SPLASH_FETCH_BUDGET_MS - elapsed).coerceAtLeast(MIN_RETRY_BUDGET_MS)
        val timeout = if (retryCount == 0) {
            minOf(FIRST_LOAD_TIMEOUT_MS, remaining)
        } else {
            minOf(RETRY_LOAD_TIMEOUT_MS, remaining)
        }

        val metrics = resources.displayMetrics
        val slot = AdSlot.Builder()
            .setCodeId(config.splashAdId)
            .setImageAcceptedSize(metrics.widthPixels, metrics.heightPixels)
            // 打开聚合各 ADN 的失败明细：onError 的 message 会带上每个 ADN 的错误码/原因
            .setMediationAdSlot(
                com.bytedance.sdk.openadsdk.mediation.ad.MediationAdSlot.Builder()
                    .setExtraObject("show_adn_load_error_detail", true)
                    .build()
            )
            .build()

        adNative.loadSplashAd(slot, this, timeout.toInt())
    }

    /**
     * 第一道防线（对应 XpqUtils 的 TouchGuardDelegate）：
     * 1. 虚拟设备判定：注入触摸（adb input、无障碍 dispatchGesture、Instrumentation）
     *    的 deviceId 固定为 -1，InputDevice 为 Virtual，toolType 为 UNKNOWN；
     *    真手指来自物理触摸屏（deviceId=7、isVirtual=false、toolType=FINGER）。该标记与时长无关；
     * 2. 调用链判定：进程内脚本注入会留下特征帧，命中即截断。
     *
     * 注意不能用 MotionEvent.flags 的 0x800（FLAG_IS_ACCESSIBILITY_EVENT）判：
     * 本机开了无障碍服务后，真手指的触摸同样带该标记，会误伤真人。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.action) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP -> {
                if (isInjectedTouch(ev)) {
                    // 同一签名下的 XpqUtils 宿主（含宿主自己）上报过可信点击，直接放行
                    if (TrustedClickRegistry.isTrusted()) {
                        return super.dispatchTouchEvent(ev)
                    }
                    AdLog.d("拦截虚拟设备触摸 action=${ev.action} deviceId=${ev.deviceId}")
                    return true
                }
                if (ScriptTouchDetector.isEvilTraces(Throwable().stackTrace)) {
                    AdLog.d("拦截疑似脚本触摸 action=${ev.action}")
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 注入触摸的共同特征：没有物理设备，或来自虚拟设备，或工具类型未知 */
    private fun isInjectedTouch(ev: MotionEvent): Boolean {
        if (ev.deviceId <= 0) return true
        val device = android.view.InputDevice.getDevice(ev.deviceId)
        if (device == null || device.isVirtual) return true
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
    }

    /**
     * 第二道防线（对应 XpqUtils 第③层 onClick 兜底）：
     * 无障碍服务调用 performAction(ACTION_CLICK) 时不产生 MotionEvent，触摸入口根本收不到，
     * 但它在目标进程里会走 View.performAccessibilityAction → 跳转点击，栈里带这个特征帧。
     * 这里给广告视图树挂 delegate，在该入口用同一个 ScriptTouchDetector 判定并截断。
     */
    private fun attachA11yGuard(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun performAccessibilityAction(
                host: View,
                action: Int,
                args: Bundle?
            ): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_CLICK ||
                    action == AccessibilityNodeInfo.ACTION_LONG_CLICK
                ) {
                    // 可信上报窗口内放行（同一签名下的 XpqUtils 宿主）
                    if (TrustedClickRegistry.isTrusted()) {
                        AdLog.d("放行可信节点点击 host=${host.javaClass.simpleName} action=$action")
                        return super.performAccessibilityAction(host, action, args)
                    }
                    if (ScriptTouchDetector.isEvilTraces(Throwable().stackTrace)) {
                        AdLog.d("拦截无障碍节点点击 host=${host.javaClass.simpleName} action=$action")
                        return true
                    }
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) attachA11yGuard(view.getChildAt(i))
        }
    }

    override fun onSplashLoadSuccess(ad: CSJSplashAd?) {
        AdLog.d("onSplashLoadSuccess")
        retryScheduled = false
        splashAd = ad
    }

    override fun onSplashLoadFail(error: CSJAdError?) {
        val code = error?.code ?: -1
        val message = error?.msg
        AdLog.e("onSplashLoadFail code=$code msg=$message")

        // reason 228（没有匹配到合适的广告资源）是设备维度无填充，重试也拿不到，直接进主页
        if (isNoFillMessage(message)) {
            AdLog.w("开屏无填充（reason 228），不重试，直接进主页")
            next()
            return
        }

        val maxRetry = config?.splashRetryCount ?: 3
        // 只对可重试错误重试：10003 超时、20005 聚合失败、40004 SDK 内部异常
        val retryable = code == 10003 || code == 20005 || code == 40004
        val remaining = SPLASH_FETCH_BUDGET_MS - (SystemClock.uptimeMillis() - fetchStartAt)
        if (retryable && retryCount < maxRetry && remaining > MIN_RETRY_BUDGET_MS &&
            !isFinishing && !isDestroyed && !stopNext
        ) {
            retryCount++
            retryScheduled = true
            AdLog.w("开屏加载失败，${RETRY_DELAY_MS}ms 后重试 $retryCount/$maxRetry（code=$code，剩余 ${remaining}ms）")
            container.removeAllViews()
            handler.postDelayed({
                if (!isFinishing && !isDestroyed && !stopNext) fetchSplash()
            }, RETRY_DELAY_MS)
            return
        }

        // 不可重试、次数用尽或时间不够：不强制等待，直接进主页
        AdLog.w("开屏放弃重试 code=$code 已重试=$retryCount/$maxRetry 剩余=${remaining}ms")
        next()
    }

    /**
     * 聚合明细里所有 ADN 都返回 reason 228（没有匹配到合适的广告资源）时，
     * 属于设备维度无填充，重试拿不到，直接放弃。
     * message 不是明细 JSON 时退回字符串判断。
     */
    private fun isNoFillMessage(message: String?): Boolean {
        val msg = message ?: return false
        if (!msg.contains("228")) return false
        if (!msg.trimStart().startsWith("[")) {
            return msg.contains("reason: 228") || msg.contains("reason:228")
        }
        return try {
            val arr = JSONArray(msg)
            arr.length() > 0 && (0 until arr.length()).all { i ->
                arr.optJSONObject(i)?.optString("error_msg")?.contains("228") == true
            }
        } catch (_: Exception) {
            msg.contains("reason: 228") || msg.contains("reason:228")
        }
    }

    override fun onSplashRenderSuccess(ad: CSJSplashAd?) {
        AdLog.d("onSplashRenderSuccess")
        ad ?: return

        splashAd = ad
        ad.setSplashAdListener(this)

        val splashView = ad.splashView ?: return
        (splashView.parent as? ViewGroup)?.removeView(splashView)
        container.removeAllViews()
        container.addView(splashView)
    }

    override fun onSplashRenderFail(ad: CSJSplashAd?, error: CSJAdError?) {
        AdLog.e("onSplashRenderFail code=${error?.code} msg=${error?.msg}")
        // 20005 时 SDK 会在 LoadFail 之后紧接着回调 RenderFail；
        // 如果已经排了重试，这里忽略，否则会把开屏直接关掉导致重试失效
        if (retryScheduled) {
            AdLog.w("已排队重试，忽略 RenderFail")
            return
        }
        next()
    }

    override fun onSplashAdShow(ad: CSJSplashAd?) {
        AdLog.d("onSplashAdShow")
        AdLoaders.logMediationInfo("开屏", ad?.mediationManager)
        adExposure = true
        tvTitle.visibility = View.GONE
        tvHint.visibility = View.GONE
        // 广告已经铺满，放走系统启动页，用户看到的是图标淡出直接接广告
        decideSplash()

        val fallback = config?.splashUi?.exposedFallbackMs ?: 5000L
        handler.postDelayed(forceNext, fallback)
        handler.postDelayed({ clickableAd = true }, 1100L)

        // 跳过按钮等子 View 可能是在 show 之后才挂上来的，这里再覆盖一次
        (window?.decorView as? View)?.let { attachA11yGuard(it) }
        handler.postDelayed({
            (window?.decorView as? View)?.let { attachA11yGuard(it) }
        }, 500L)
    }

    override fun onSplashAdClick(ad: CSJSplashAd?) {
        AdLog.d("onSplashAdClick")
    }

    override fun onSplashAdClose(ad: CSJSplashAd?, closeType: Int) {
        AdLog.d("onSplashAdClose closeType=$closeType")

        if (!clickableAd) {
            blockByAccessibility = true
        }
        if (blockByAccessibility) {
            return
        }
        next()
    }

    private fun next() {
        if (stopNext) return
        stopNext = true
        decideSplash()
        handler.removeCallbacksAndMessages(null)
        if (openHomeAfter) {
            AdKit.openHome(this)
        }
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        splashAd?.mediationManager?.destroy()
        super.onDestroy()
    }
}
