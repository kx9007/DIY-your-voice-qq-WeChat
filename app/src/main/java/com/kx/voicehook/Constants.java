package com.kx.voicehook;

import android.os.Environment;

import java.io.File;

/**
 * 全局常量。注意：这里不要引用任何 Android 组件，保证在 zygote / 任意进程都能安全加载。
 */
public final class Constants {

    public static final String TAG = "VoiceHook";

    /** 模块自身版本名（banner/日志用；与 build-apk.sh 的 VERSION_NAME 同步维护） */
    public static final String VERSION_NAME = "1.0.120";

    public static final String MODULE_PKG = "com.kx.voicehook";

    /** 配置桥（模块进程 <-> 宿主进程） */
    public static final String PROVIDER_AUTHORITY = "com.kx.voicehook.config";
    public static final String PROVIDER_URI = "content://" + PROVIDER_AUTHORITY + "/config";

    public static final String WECHAT_PKG = "com.tencent.mm";
    public static final String QQ_PKG = "com.tencent.mobileqq";

    /** 模块 APK 内置的默认接口文件 */
    public static final String DEFAULT_ASSET_ENTRY = "assets/interfaces.default.json";

    /** 外部接口文件：/sdcard/VoiceHook/interfaces.json（部分机型可能因分区存储不可读，会自动回退） */
    public static final String CONFIG_DIR = "VoiceHook";
    public static final String CONFIG_FILE = "interfaces.json";

    /** SILK v3 文件头 */
    public static final String SILK_HEADER = "#!SILK_V3";
    /** 每帧 20ms */
    public static final int SILK_FRAME_MS = 20;

    public static final String PREFS_NAME = "voicehook_config";
    public static final String PREFS_KEY_JSON = "interfaces_json";

    /**
     * 内置接口文件的配置版本。
     *
     * 宿主进程会把上一次加载成功的配置缓存到私有目录，模块 App 导入的配置也存在
     * ContentProvider 里 —— 这两处都可能比新装的 APK 旧。升级后如果继续读旧缓存，
     * 就会出现「装了新版本，行为还是老的」这种假死现象。
     *
     * 所以：内置 assets 的 {@code _revision} 记为基准，低版本的缓存一律跳过。
     * 用户自己维护的配置只要写一个足够大的 _revision（如 999）就能长期固定。
     */
    public static final int CONFIG_REVISION = 65;

    public static final String APP_WECHAT = "wechat";
    public static final String APP_QQ = "qq";

    private Constants() {
    }

    public static File externalConfigFile() {
        File dir = new File(Environment.getExternalStorageDirectory(), CONFIG_DIR);
        return new File(dir, CONFIG_FILE);
    }
}
