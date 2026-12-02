package dev.ven11.keepalive;

import android.app.ActivityManager;
import android.os.Process;

import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 第 2 层（com.oplus.athena 查杀拦截）：
 * - Process.sendSignal / sendSignalQuiet (SIGKILL=9)
 * - Process.killProcess / killProcessQuiet
 * - Process.killProcessGroup（返回 int，必须 setResult(0)，严禁 setResult(null)！）
 * - ActivityManager.forceStopPackage / forceStopPackageAsUser
 *
 * ColorOS 16 兼容说明：
 * com.oplus.athena 部分系统服务组件（com.oplus.athena.systemservice.*）直接运行在 system_server
 * 进程内（processName="system"）。当处于 system_server 进程时，仅当调用栈包含 com.oplus.athena.*
 * 时才放行拦截，避免误伤用户在"设置 -> 强行停止"触发的正常查杀。
 */
final class AthenaHooks {

    private AthenaHooks() {
    }

    static void hook(ClassLoader cl, boolean inSystemServer) {
        hookProcessSignals(inSystemServer);
        hookProcessKills(inSystemServer);
        hookActivityManager(cl, inSystemServer);
    }

    /**
     * 独立 com.oplus.athena 进程直接拦截；
     * 运行在 system_server 中时，仅拦截来自 com.oplus.athena.* 的调用栈。
     */
    private static boolean shouldIntercept(boolean inSystemServer) {
        if (!inSystemServer) {
            return true;
        }
        StackTraceElement[] trace = Thread.currentThread().getStackTrace();
        for (StackTraceElement el : trace) {
            if (el.getClassName().startsWith("com.oplus.athena.")) {
                return true;
            }
        }
        return false;
    }

    private static void hookProcessSignals(final boolean inSystemServer) {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 2
                                || !(param.args[0] instanceof Integer)
                                || !(param.args[1] instanceof Integer)) {
                            return;
                        }
                        int sig = (Integer) param.args[1];
                        if (sig != 9) {
                            return;
                        }
                        Config.ensureFresh();
                        if (!Config.isEnabled()) {
                            return;
                        }
                        int pid = (Integer) param.args[0];
                        int uid = Sys.uidForPid(pid);
                        if (uid > 0 && Config.isProtectedUid(uid)
                                && shouldIntercept(inSystemServer)) {
                            Diag.logi("拦截 Athena sendSignal(SIGKILL) pid=" + pid + " uid=" + uid);
                            Sys.returnDefaultResult(param);
                        }
                    } catch (Throwable t) {
                        Diag.loge("sendSignal Hook 异常", t);
                    }
                }
            };
            int count = hookAll(Process.class, "sendSignal", hook)
                    + hookAll(Process.class, "sendSignalQuiet", hook);
            HookStatus.check("athena.sendSignal", count > 0);
            if (count == 0) {
                Diag.logw("Process.sendSignal(Quiet) 未找到，Athena 信号拦截未挂载");
            }
        } catch (Throwable t) {
            HookStatus.check("athena.sendSignal", false);
            Diag.loge("挂载 Process.sendSignal 失败", t);
        }
    }

    private static void hookProcessKills(final boolean inSystemServer) {
        try {
            XC_MethodHook killPidHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Config.ensureFresh();
                        if (!Config.isEnabled()
                                || param.args == null || param.args.length == 0
                                || !(param.args[0] instanceof Integer)) {
                            return;
                        }
                        int pid = (Integer) param.args[0];
                        int uid = Sys.uidForPid(pid);
                        if (uid > 0 && Config.isProtectedUid(uid)
                                && shouldIntercept(inSystemServer)) {
                            Diag.logi("拦截 Athena " + param.method.getName()
                                    + " pid=" + pid + " uid=" + uid);
                            Sys.returnDefaultResult(param);
                        }
                    } catch (Throwable t) {
                        Diag.loge("killProcess Hook 异常", t);
                    }
                }
            };

            XC_MethodHook killGroupHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Config.ensureFresh();
                        if (!Config.isEnabled()
                                || param.args == null || param.args.length == 0
                                || !(param.args[0] instanceof Integer)) {
                            return;
                        }
                        int uid = (Integer) param.args[0];
                        if (uid > 0 && Config.isProtectedUid(uid)
                                && shouldIntercept(inSystemServer)) {
                            Object pidArg = param.args.length > 1 ? param.args[1] : null;
                            Diag.logi("拦截 Athena killProcessGroup uid=" + uid
                                    + " pid=" + pidArg);
                            // Process.killProcessGroup 返回原生 int（0 表示成功），严禁传入 null！
                            param.setResult(0);
                        }
                    } catch (Throwable t) {
                        Diag.loge("killProcessGroup Hook 异常", t);
                    }
                }
            };

            int count = hookAll(Process.class, "killProcess", killPidHook)
                    + hookAll(Process.class, "killProcessQuiet", killPidHook)
                    + hookAll(Process.class, "killProcessGroup", killGroupHook);
            HookStatus.check("athena.killProcess", count >= 3);
            if (count < 3) {
                Diag.logw("Process.kill* 部分未找到，仅挂载 " + count + "/3");
            }
        } catch (Throwable t) {
            HookStatus.check("athena.killProcess", false);
            Diag.loge("挂载 Process.kill* 失败", t);
        }
    }

    private static void hookActivityManager(ClassLoader cl, final boolean inSystemServer) {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Config.ensureFresh();
                        if (!Config.isEnabled()
                                || param.args == null || param.args.length == 0
                                || !(param.args[0] instanceof String)) {
                            return;
                        }
                        String pkg = (String) param.args[0];
                        if (Config.isProtectedPkg(pkg)
                                && shouldIntercept(inSystemServer)) {
                            Diag.logi("拦截 Athena " + param.method.getName() + " " + pkg);
                            Sys.returnDefaultResult(param);
                        }
                    } catch (Throwable t) {
                        Diag.loge("Athena forceStop Hook 异常", t);
                    }
                }
            };
            int count = hookAll(ActivityManager.class, "forceStopPackageAsUser", hook)
                    + hookAll(ActivityManager.class, "forceStopPackage", hook);
            HookStatus.check("athena.forceStop", count > 0);
            if (count == 0) {
                Diag.logw("ActivityManager.forceStop* 未找到，Athena 强停拦截未挂载");
            }
        } catch (Throwable t) {
            HookStatus.check("athena.forceStop", false);
            Diag.loge("挂载 ActivityManager.forceStop* 失败", t);
        }
    }

    private static int hookAll(Class<?> cls, String name, XC_MethodHook hook) {
        try {
            Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(cls, name, hook);
            return set != null ? set.size() : 0;
        } catch (Throwable t) {
            Diag.logw("hookAll " + cls.getName() + "." + name + " 失败: " + t);
            return 0;
        }
    }
}
