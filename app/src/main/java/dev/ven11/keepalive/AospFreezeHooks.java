package dev.ven11.keepalive;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第 1 层（AOSP Freezer）：
 * 拦截 CachedAppOptimizer.freezeAppAsyncInternalLSP(ProcessRecord, long, boolean)。
 * freezeAppAsyncLSP 与 forceFreezeAppAsyncLSP 均汇聚到此方法。
 */
final class AospFreezeHooks {

    private static final String CLS_CAO = "com.android.server.am.CachedAppOptimizer";
    private static final String CLS_PR = "com.android.server.am.ProcessRecord";

    private AospFreezeHooks() {
    }

    static void hook(ClassLoader cl) {
        Class<?> caoCls = XposedHelpers.findClassIfExists(CLS_CAO, cl);
        Class<?> prCls = XposedHelpers.findClassIfExists(CLS_PR, cl);
        if (caoCls == null || prCls == null) {
            HookStatus.check("aosp.freeze", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    caoCls, "freezeAppAsyncInternalLSP",
                    prCls, long.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || param.args[0] == null) {
                                    return;
                                }
                                String pkg = Sys.pkgOfProcessRecord(param.args[0]);
                                if (Config.isProtectedPkg(pkg)) {
                                    Diag.logi("拦截 AOSP 冻结 " + pkg + " (CachedAppOptimizer)");
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("freezeAppAsyncInternalLSP Hook 异常", t);
                            }
                        }
                    });
            HookStatus.check("aosp.freeze", true);
        } catch (Throwable t) {
            HookStatus.check("aosp.freeze", false);
            Diag.loge("挂载 CachedAppOptimizer 失败", t);
        }
    }
}
