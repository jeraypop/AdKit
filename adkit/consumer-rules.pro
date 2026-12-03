# 穿山甲（GroMore）7.9.1.3 / 优量汇适配器的可选依赖（未引入时 R8 会报缺失类）
-dontwarn com.bytedance.component.sdk.annotation.**
-dontwarn com.bytedance.framwork.core.sdkmonitor.**
-dontwarn com.bytedance.keva.**
-dontwarn com.bytedance.msdk.report.plugin.**
-dontwarn android.app.Activity$TranslucentConversionListener
-dontwarn com.bytedance.JProtect

# GroMore 清单里声明、但本项目没有引入的其它广告网络（gms / 快手 / sigmob / unity）
-dontwarn com.google.android.gms.ads.**
-dontwarn com.google.android.gms.gass.**
-dontwarn com.kwad.sdk.**
-dontwarn com.sigmob.**
-dontwarn com.unity3d.ads.**

# ===== 宿主开启 R8 时必须保留的穿山甲核心类 =====
# SDK 的 aar 只自带 pangle / byazt / ms.bz.bd 等部分 keep，
# openadsdk、msdk、ss.android 这些需要宿主补，这里统一由库提供给所有宿主，
# 宿主即使自己开了 minifyEnabled 也不用再抄一遍官方规则。
-keep class com.bytedance.sdk.openadsdk.** { *; }
-keep class com.bytedance.gromore.** { *; }
-keep class com.bytedance.msdk.** { *; }
-keep class com.bytedance.mobsec.** { *; }
-keep class com.bytedance.embedapplog.** { *; }
-keep class com.bytedance.embed_dr.** { *; }
-keep class com.bytedance.keva.** { *; }
-keep class com.bytedance.pangle.** { *; }
-keep class com.bykv.vk.** { *; }
-keep class com.ss.android.** { *; }
-keep class ms.bd.c.Pgl.** { *; }
-keep class com.byazt.** { *; }
-keep class com.byakv.** { *; }
-keep class com.byted.live.** { *; }
-keep class com.bytedance.android.** { *; }
# 广告落地页的 H5 JS 桥
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# 优量汇适配器由 GroMore 按类名反射加载，混淆时不能裁剪或改名
-keep class com.bytedance.msdk.adapter.gdt.** { *; }
