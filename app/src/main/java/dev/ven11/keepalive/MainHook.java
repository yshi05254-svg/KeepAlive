package dev.ven11.keepalive;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed 模块入口：
 * - android（system_server）：挂载作用域自注册监听、Hans 三道防线、AOSP 冻结、AMS/Osense 查杀拦截、OOM 托底
 * - com.oplus.athena（含独立进程及 system_server 内嵌服务）：拦截信号/killProcess/killProcessGroup/forceStop
 * - 其他非本模块包（Vector 作用域中勾选的目标 App）：启动时向 system_server 自注册
 */
public class MainHook implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null) {
            return;
        }
        try {
            String pkg = lpparam.packageName;
            ClassLoader cl = lpparam.classLoader;

            if ("android".equals(pkg)) {
                Diag.logi("=== KeepAlive 模块加载 (system_server) ===");
                Config.initOnce();
                Config.resetAutoScope();
                ScopeSync.hookSystemServer(cl);
                if (BuildFlags.LAYER_HANS) {
                    HansHooks.hook(cl);
                    AospFreezeHooks.hook(cl);
                }
                if (BuildFlags.LAYER_KILL) {
                    KillHooks.hook(cl);
                }
                if (BuildFlags.LAYER_OOM) {
                    OomHooks.hook(cl);
                }
                Diag.logi("自检: " + HookStatus.summary());
            } else if (Sys.ATHENA_PKG.equals(pkg)) {
                boolean inSystemServer = "system".equals(lpparam.processName)
                        || "android".equals(lpparam.processName);
                Diag.logi("=== KeepAlive 模块加载 (com.oplus.athena, proc="
                        + lpparam.processName + ") ===");
                Config.initOnce();
                if (BuildFlags.LAYER_KILL) {
                    AthenaHooks.hook(cl, inSystemServer);
                }
                Diag.logi("自检: " + HookStatus.summary());
            } else if (!ScopeSync.MODULE_PKG.equals(pkg)) {
                ScopeSync.announceInApp(pkg, cl);
            }
        } catch (Throwable t) {
            Diag.loge("模块初始化失败", t);
        }
    }
}
