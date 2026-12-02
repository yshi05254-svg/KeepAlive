package dev.ven11.keepalive;

import android.util.Log;

import de.robv.android.xposed.XposedBridge;

/**
 * 统一日志输出：同时写入 logcat（tag=KeepAlive）与 LSPosed/Vector 模块日志。
 */
final class Diag {

    static final String TAG = "KeepAlive";

    private Diag() {
    }

    static void logi(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log("KeepAlive: " + msg);
    }

    static void logw(String msg) {
        Log.w(TAG, msg);
        XposedBridge.log("KeepAlive: W " + msg);
    }

    static void logd(String msg) {
        Log.d(TAG, msg);
        XposedBridge.log("KeepAlive: D " + msg);
    }

    static void loge(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        XposedBridge.log("KeepAlive: E " + msg);
        if (t != null) {
            XposedBridge.log(t);
        }
    }
}
