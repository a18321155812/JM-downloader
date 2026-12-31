# JMComic 4.1.0 R8/ProGuard 规则

# Python (Chaquopy) 通过反射调用 WebpDecryptor 的 @JvmStatic 方法，类名和方法名都不能被混淆
-keep class com.jmcomic.app.WebpDecryptor {
    public static *;
}

# Python 在任务完成后通过反射调用 ExternalExporter 的静态方法，同样不能被混淆
-keep class com.jmcomic.app.ExternalExporter {
    public static *;
}

# jmcomic 通过反射访问部分字段/方法（如 download_failed_image），保留下载器及 Chaquopy 运行时
-keep class com.chaquo.python.** { *; }
-keep class com.chaquo.python.android.** { *; }
-dontwarn com.chaquo.python.**

# OkHttp / Conscrypt 的可选平台类（没有引入 conscrypt、bouncycastle 时 R8 会提示缺失）
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
