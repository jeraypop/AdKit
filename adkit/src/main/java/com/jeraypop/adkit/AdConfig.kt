package com.jeraypop.adkit

import android.app.Activity
import android.content.Context
import android.graphics.Color
import androidx.annotation.DrawableRes
import com.bytedance.sdk.openadsdk.TTCustomController

/**
 * 单个应用接入 AdKit 的配置。
 */
data class AdConfig @JvmOverloads constructor(
    val appId: String,
    val appName: String,
    val splashAdId: String? = null,
    val bannerAdId: String? = null,
    val nativeAdId: String? = null,
    val interstitialAdId: String? = null,
    val fullScreenAdId: String? = null,
    val rewardAdId: String? = null,
    val debug: Boolean = false,
    val useMediation: Boolean = true,
    val splashUi: SplashUiConfig = SplashUiConfig(),
    /** 广告结束后要打开的 Activity；不设置则使用 AdNavigator */
    val nextActivity: Class<out Activity>? = null,
    /**
     * 两次开屏之间的最小间隔（毫秒），用于「从后台回到前台补开屏」的频控。
     * 这是本地兜底值：服务端 [adSwitchUrls] JSON 里的 splashIntervalMins（分钟，0 表示不限制）会覆盖它。
     */
    val splashIntervalMs: Long = 30_000L,
    /**
     * 开屏加载失败后的重试次数（不含首次请求），默认 3，建议 3~5。
     *
     * 只对可重试错误生效（10003 超时、20005 聚合失败、40004 SDK 内部异常）；
     * 聚合明细全部为 reason 228（无匹配广告资源）时直接放弃，不重试。
     * 且受开屏倒计时预算约束：剩余时间不足时不再重试，避免拖慢启动。
     */
    val splashRetryCount: Int = 3,
    /**
     * 广告总开关地址列表；多个地址并行请求，谁先解析成功用谁。
     * 默认包含 GitLab 和 GitHub Release 两个地址，后续可继续追加；
     * 只需要单个地址时传 listOf("...")。
     */
    val adSwitchUrls: List<String> = DEFAULT_AD_SWITCH_URLS,
    /**
     * Banner 期望高度（dp），默认 0 表示不限制，使用 SDK 默认尺寸；
     * 传正数时按「宽度 x 该高度」请求模板 Banner。
     * 尺寸已由穿山甲后台的代码位配置限制时，保持默认即可。
     */
    val bannerHeightDp: Float = 0f,
    /**
     * 穿山甲隐私控制入口，原样透传给 TTAdConfig.Builder.customController()。
     *
     * 不传时库会使用默认控制器：**禁止穿山甲读取手机已安装应用列表**（国内商店合规要求）；
     * 需要放开或额外关闭其它采集项时，传一个自己的 TTCustomController 覆盖对应方法，
     * 此时完全以宿主传入的为准。
     */
    val customController: TTCustomController? = null
) {
    companion object {
        const val DEFAULT_AD_SWITCH_URL =
            "https://gitlab.com/mytiper/qxz/-/raw/master/public/adswitch.json"

        /** GitHub Release API；把开关 JSON 放到 release body 里即可作为备用地址 */
        const val GITHUB_AD_SWITCH_URL =
            "https://api.github.com/repos/miaoqidong/miaoqidong.github.io/releases/latest"

        /** Release 附件直链：把 adswitch.json 作为附件上传后可直接下载，不消耗 API 配额 */
        const val GITHUB_ASSET_AD_SWITCH_URL =
            "https://github.com/miaoqidong/miaoqidong.github.io/releases/latest/download/adswitch.json"

        /** jsDelivr 直链（仓库文件方式） */
        const val JSDELIVR_AD_SWITCH_URL =
            "https://cdn.jsdelivr.net/gh/miaoqidong/miaoqidong.github.io@main/adkit/adswitch.json"

        /** GitHub 的两种开关地址：API + Release 附件直链 */
        val GITHUB_AD_SWITCH_URLS: List<String> =
            listOf(GITHUB_AD_SWITCH_URL, GITHUB_ASSET_AD_SWITCH_URL)

        val DEFAULT_AD_SWITCH_URLS: List<String> =
            listOf(DEFAULT_AD_SWITCH_URL) + GITHUB_AD_SWITCH_URLS

        /** 存放开关文件的 GitHub 仓库、分支和目录 */
        const val GITHUB_SWITCH_REPO = "miaoqidong/miaoqidong.github.io"
        const val GITHUB_SWITCH_BRANCH = "main"
        const val GITHUB_SWITCH_DIR = "adkit"

        /** 备用镜像站，目录与 GitHub 的 adkit 一致 */
        const val MIRROR_AD_SWITCH_BASE = "https://520821.cn/adkit/"

        /**
         * 同一个仓库按文件名区分多个 App 的开关时使用。
         * 返回 jsDelivr（fastly / gcore 两个可用镜像）、raw 和镜像站四个直链；
         * 注意 jsDelivr 边缘缓存 12 小时、raw 无缓存，内容新鲜度由最先成功的那个决定。
         */
        fun githubSwitchUrls(fileName: String): List<String> {
            val name = fileName.trim().trimStart('/')
            return listOf(
                "https://fastly.jsdelivr.net/gh/$GITHUB_SWITCH_REPO@$GITHUB_SWITCH_BRANCH/$GITHUB_SWITCH_DIR/$name",
                "https://gcore.jsdelivr.net/gh/$GITHUB_SWITCH_REPO@$GITHUB_SWITCH_BRANCH/$GITHUB_SWITCH_DIR/$name",
                "https://raw.githubusercontent.com/$GITHUB_SWITCH_REPO/$GITHUB_SWITCH_BRANCH/$GITHUB_SWITCH_DIR/$name",
                "$MIRROR_AD_SWITCH_BASE$name"
            )
        }

        /**
         * 一个 tag 对应一个 App：从该 tag 的 Release body 里解析开关。
         * 注意 tag 必须实际发布过 Release，只有 git tag 会返回 404。
         */
        fun githubTagSwitchUrls(tag: String): List<String> = listOf(
            "https://api.github.com/repos/$GITHUB_SWITCH_REPO/releases/tags/${tag.trim()}"
        )
    }
}

/**
 * 开屏广告页的 UI 配置。
 */
data class SplashUiConfig @JvmOverloads constructor(
    /** 0 表示使用应用图标 */
    @DrawableRes val brandIconRes: Int = 0,
    val countdownSeconds: Int = 5,
    val exposedFallbackMs: Long = 5000L,
    val backgroundColor: Int = Color.WHITE,
    val countdownTextColor: Int = Color.parseColor("#99000000")
)

/**
 * 各应用自己的隐私判断，AdKit 不绑定具体存储 key。
 */
fun interface PrivacyChecker {
    fun isAgreed(context: Context): Boolean
}

/**
 * 广告结束后的主页跳转。Activity 型应用也可以直接用 AdConfig.nextActivity。
 */
fun interface AdNavigator {
    fun openHome(context: Context)
}
