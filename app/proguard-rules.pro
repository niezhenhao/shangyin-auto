# v4.3.11 R8 混淆保留规则
# 策略：保守优先，宁可多保留（体积略大），也不能因混淆导致运行期崩溃。

# 只保留行号用于崩溃堆栈定位，去掉源文件名与行号之外的调试信息
-keepattributes LineNumberTable
-renamesourcefileattribute Src

# ---------- 加固壳：JNI 方法名与类名必须固定，否则 so 找不到入口 ----------
-keep class com.shangyin.auto.security.SyGuard { *; }
-keep class com.shangyin.auto.security.GuardSession { *; }

# ---------- 自定义音源 JS 桥接：脚本按方法名调用，不能改名 ----------
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.shangyin.auto.music.LxSourceEngine { *; }

# ---------- 自定义 View：XML inflate 依赖构造函数 ----------
-keepclasseswithmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# ---------- 腾讯 Bugly 崩溃上报 ----------
-keep class com.tencent.bugly.** { *; }
-dontwarn com.tencent.bugly.**

# ---------- Shizuku ----------
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# ---------- Rhino JS 引擎 ----------
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**

# ---------- MLKit 中文 OCR ----------
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# ---------- Kotlin / 注解 / 泛型 ----------
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Deprecated
-dontwarn kotlinx.coroutines.**
-dontwarn org.jetbrains.annotations.**

# 去掉无关注释与警告，避免构建噪音
-dontnote **
