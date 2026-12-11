# Xposed 入口类不能被混淆
-keep class com.kx.voicehook.HookMain { *; }
-keep class com.kx.voicehook.audio.SilkCodec { *; }
-keep class com.kx.voicehook.app.Status { *; }
-keepclassmembers class * {
    native <methods>;
}
