-dontwarn com.google.common.**

# VLC / libvlc：JNI 按完整类名反射查找 Java 类与方法，必须全部保留，禁止混淆/裁剪
-keep class org.videolan.libvlc.** { *; }
-keep class org.videolan.vlc.** { *; }
-keep interface org.videolan.libvlc.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn org.videolan.**
