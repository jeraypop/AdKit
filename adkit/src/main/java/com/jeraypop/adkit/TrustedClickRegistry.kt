package com.jeraypop.adkit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock

/**
 * 可信点击白名单（配合 XpqUtils 的 TrustedClickReporter）。
 *
 * 背景：无障碍服务注入的点击，在目标进程里拿不到调用方身份（调用栈只有系统输入分发），
 * 所以只能由点击方主动上报。宿主签名各不相同，无法用签名权限做身份校验，
 * 因此这里是纯广播：谁发都收，不做发送方校验（按需求接受该风险）。
 *
 * 语义：收到一次上报后，在有效期内放行注入点击，不做坐标绑定、不限制次数（宽松模式）。
 */
internal object TrustedClickRegistry {

    /** 上报广播 action */
    const val ACTION = "com.jeraypop.adkit.action.TRUSTED_CLICK"

    private const val EXTRA_TTL = "ttl"

    /** 接收端兜底上限，防止上报方传一个超大 ttl 变成永久白名单 */
    private const val MAX_TTL_MS = 5_000L

    private var registered = false

    @Volatile
    private var expireAt = 0L

    /** 在 AdKit.setup 时调用一次，进程内单例注册 */
    fun ensureRegistered(context: Context) {
        if (registered) return
        registered = true

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION) return
                val ttl = intent.getLongExtra(EXTRA_TTL, 0L).coerceIn(0L, MAX_TTL_MS)
                if (ttl <= 0L) return
                expireAt = SystemClock.elapsedRealtime() + ttl
                AdLog.d("收到可信点击上报 ttl=${ttl}ms")
            }
        }
        val filter = IntentFilter(ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, null, null, Context.RECEIVER_EXPORTED)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.registerReceiver(receiver, filter, null, null)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }.onFailure { AdLog.w("可信点击广播注册失败：${it.message}") }
    }

    /** 当前是否处在可信窗口内 */
    fun isTrusted(): Boolean {
        val remaining = expireAt - SystemClock.elapsedRealtime()
        if (remaining <= 0L) return false
        AdLog.d("放行可信注入点击 剩余=${remaining}ms")
        return true
    }
}
