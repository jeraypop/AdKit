package com.jeraypop.adkit

/**
 * 疑似脚本/无障碍注入点击的调用栈判定，移植自 XpqUtils 的 ScriptTouchDetector
 * （其结构对齐微信 AccExptService 的做法）。
 *
 * 原理：脚本注入的点击，其调用链里会留下特征帧（如 Instrumentation.sendPointerSync、
 * InputManager.injectInputEvent、autojs 等）。在触摸入口取一次栈，命中特征即判定为脚本，
 * 直接截断事件，不再下发到广告视图。
 *
 * 局限：
 * - 跨进程的无障碍点击（另一款辅助功能 App 调 performAction）看不到对方的栈帧，
 *   只能看到无障碍框架帧，无法与真人读屏点击区分；
 * - 纯系统级手势注入（dispatchGesture）同样没有脚本栈帧。
 * 所以它只能挡住「调用链里带脚本特征」的那部分，不强求全覆盖。
 */
internal object ScriptTouchDetector {

    /** 命中后的拦截概率：100 = 命中即拦 */
    private const val STRIKE_FACTOR = 100

    /** 特征栈帧，子串匹配，写包名前缀即可覆盖该引擎下所有类 */
    private val EVIL_STACK_LIST = listOf(
        // 无障碍模拟点击（真人走 dispatchTouchEvent，链路里不会出现）
        "android.view.View.performAccessibilityAction",
        "android.view.accessibility.AccessibilityNodeInfo.performAction",
        // 触摸 / 输入事件注入 API
        "android.app.Instrumentation.sendPointerSync",
        "android.hardware.input.InputManager.injectInputEvent",
        // 已知自动点击 / 脚本引擎
        "org.autojs",
        "com.stardust",
    )

    private fun randomPass(percent: Int): Boolean =
        percent >= 100 || kotlin.random.Random.nextInt(1, 101) <= percent

    private fun hasEvilConfig(): Boolean =
        EVIL_STACK_LIST.isNotEmpty() && randomPass(STRIKE_FACTOR)

    private fun isEvilTraceStrings(frames: List<String>): Boolean {
        for (frame in frames) {
            for (mark in EVIL_STACK_LIST) {
                if (mark.isNotEmpty() && frame.contains(mark)) return true
            }
        }
        return false
    }

    /** 传入外部抓到的栈判定（触摸入口用这个，能覆盖到注入源头帧） */
    fun isEvilTraces(stack: Array<StackTraceElement>): Boolean {
        if (!hasEvilConfig()) return false
        return isEvilTraceStrings(stack.map { it.className + "." + it.methodName })
    }

    /** 取当前线程栈判定（点击回调等无 MotionEvent 的场景用） */
    fun isEvilTraceNow(): Boolean = isEvilTraces(Throwable().stackTrace)
}
