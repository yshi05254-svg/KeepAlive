package dev.ven11.keepalive;

import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import java.util.Arrays;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第 2 层（system_server 查杀与强停拦截 + 诊断）：
 * - OplusAthenaAmManager.forceStopPackage / proactiveCleanUpProcess
 * - ConfigUtil.isProtectPkg -> true（Osense 内置白名单）
 * - OplusOsenseKillAction.executeCommonExternalKill / executeCommonExternalForceStop
 * - ActivityTaskSupervisor.removeTask（killProcess=true 改为 false，仅移除任务卡片）
 * - ActivityManagerService.killUid / killPids / killBackgroundProcesses（调用方为 Athena 时拦截）
 * - 诊断钩子（BuildFlags.DIAG_HOOKS）：ProcessRecord.killLocked / Osense.killLocked / sendSignal
 */
final class KillHooks {

    private static final String CLS_AAM = "com.android.server.am.OplusAthenaAmManager";
    private static final String CLS_CONFIG_UTIL = "com.android.server.am.ConfigUtil";
    private static final String CLS_OSENSE = "com.android.server.am.OplusOsenseKillAction";
    private static final String CLS_ATMS = "com.android.server.wm.ActivityTaskSupervisor";
    private static final String CLS_TASK = "com.android.server.wm.Task";
    private static final String CLS_AMS = "com.android.server.am.ActivityManagerService";
    private static final String CLS_PR = "com.android.server.am.ProcessRecord";

    private KillHooks() {
    }

    static void hook(ClassLoader cl) {
        hookAthenaAmManager(cl);
        hookConfigUtil(cl);
        hookOsense(cl);
        hookRemoveTask(cl);
        hookAmsKills(cl);
        if (BuildFlags.DIAG_HOOKS) {
            hookDiag(cl);
        }
    }

    private static void hookAthenaAmManager(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_AAM, cl);
        if (cls == null) {
            HookStatus.check("kill.athenaAm", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    cls, "forceStopPackage",
                    String.class, int.class, int.class, int.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof String)) {
                                    return;
                                }
                                String pkg = (String) param.args[0];
                                if (Config.isProtectedPkg(pkg)) {
                                    Diag.logi("拦截 AthenaAm.forceStopPackage " + pkg);
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("forceStopPackage Hook 异常", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    cls, "proactiveCleanUpProcess",
                    int.class, int.class, String.class, long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length < 2
                                        || !(param.args[1] instanceof Integer)) {
                                    return;
                                }
                                int uid = (Integer) param.args[1];
                                if (Config.isProtectedUid(uid)) {
                                    Diag.logi("拦截 AthenaAm.proactiveCleanUpProcess uid=" + uid
                                            + " pid=" + param.args[0]);
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("proactiveCleanUpProcess Hook 异常", t);
                            }
                        }
                    });

            HookStatus.check("kill.athenaAm", true);
        } catch (Throwable t) {
            HookStatus.check("kill.athenaAm", false);
            Diag.loge("挂载 OplusAthenaAmManager 失败", t);
        }
    }

    private static void hookConfigUtil(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_CONFIG_UTIL, cl);
        if (cls == null) {
            HookStatus.check("kill.isProtectPkg", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    cls, "isProtectPkg",
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof String)) {
                                    return;
                                }
                                String pkg = (String) param.args[0];
                                if (Config.isProtectedPkg(pkg)) {
                                    param.setResult(Boolean.TRUE);
                                }
                            } catch (Throwable t) {
                                Diag.loge("isProtectPkg Hook 异常", t);
                            }
                        }
                    });
            HookStatus.check("kill.isProtectPkg", true);
        } catch (Throwable t) {
            HookStatus.check("kill.isProtectPkg", false);
            Diag.loge("挂载 ConfigUtil.isProtectPkg 失败", t);
        }
    }

    private static void hookOsense(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_OSENSE, cl);
        if (cls == null) {
            HookStatus.check("kill.osense", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    cls, "executeCommonExternalKill",
                    Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Bundle)) {
                                    return;
                                }
                                Bundle b = (Bundle) param.args[0];
                                int pid = b.getInt("pid", -1);
                                if (pid <= 0) {
                                    return;
                                }
                                int uid = Sys.uidForPid(pid);
                                if (uid > 0 && Config.isProtectedUid(uid)) {
                                    String reason = b.getString("reason");
                                    Diag.logi("拦截 Osense 外部查杀 pid=" + pid
                                            + " uid=" + uid + " reason=" + reason);
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("executeCommonExternalKill Hook 异常", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    cls, "executeCommonExternalForceStop",
                    Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Bundle)) {
                                    return;
                                }
                                Bundle b = (Bundle) param.args[0];
                                String pkg = b.getString("pkgName");
                                if (Config.isProtectedPkg(pkg)) {
                                    String reason = b.getString("reason");
                                    Diag.logi("拦截 Osense 外部强停 " + pkg
                                            + " reason=" + reason);
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("executeCommonExternalForceStop Hook 异常", t);
                            }
                        }
                    });

            HookStatus.check("kill.osense", true);
        } catch (Throwable t) {
            HookStatus.check("kill.osense", false);
            Diag.loge("挂载 OplusOsenseKillAction 失败", t);
        }
    }

    private static void hookRemoveTask(ClassLoader cl) {
        Class<?> atmsCls = XposedHelpers.findClassIfExists(CLS_ATMS, cl);
        Class<?> taskCls = XposedHelpers.findClassIfExists(CLS_TASK, cl);
        if (atmsCls == null || taskCls == null) {
            HookStatus.check("kill.removeTask", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    atmsCls, "removeTask",
                    taskCls, boolean.class, boolean.class, String.class,
                    int.class, int.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length < 4
                                        || !Boolean.TRUE.equals(param.args[1])) {
                                    return;
                                }
                                String pkg = Sys.pkgOfTask(param.args[0]);
                                if (Config.isProtectedPkg(pkg)) {
                                    Diag.logi("拦截 removeTask " + pkg
                                            + " reason=" + param.args[3] + " → 仅移除卡片");
                                    param.args[1] = Boolean.FALSE;
                                }
                            } catch (Throwable t) {
                                Diag.loge("removeTask Hook 异常", t);
                            }
                        }
                    });
            HookStatus.check("kill.removeTask", true);
        } catch (Throwable t) {
            HookStatus.check("kill.removeTask", false);
            Diag.loge("挂载 removeTask 失败", t);
        }
    }

    private static void hookAmsKills(ClassLoader cl) {
        Class<?> amsCls = XposedHelpers.findClassIfExists(CLS_AMS, cl);
        if (amsCls == null) {
            HookStatus.check("kill.ams", false);
            return;
        }
        try {
            Set<XC_MethodHook.Unhook> killUidHooks = XposedBridge.hookAllMethods(
                    amsCls, "killUid", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled() || !callerIsAthena(param.thisObject)
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                int targetAppId = (Integer) param.args[0];
                                Set<Integer> uids = Config.protectedUidSnapshot();
                                for (Integer uid : uids) {
                                    if (Sys.appId(uid) == Sys.appId(targetAppId)) {
                                        Diag.logi("拦截 killUid appId=" + targetAppId
                                                + " (调用方 Athena)");
                                        Sys.returnDefaultResult(param);
                                        return;
                                    }
                                }
                            } catch (Throwable t) {
                                Diag.loge("killUid Hook 异常", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    amsCls, "killPids",
                    int[].class, String.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled() || !callerIsAthena(param.thisObject)
                                        || param.args == null || param.args.length < 2
                                        || !(param.args[0] instanceof int[])) {
                                    return;
                                }
                                int[] pids = (int[]) param.args[0];
                                if (pids.length == 0) {
                                    return;
                                }
                                int[] kept = new int[pids.length];
                                int count = 0;
                                for (int pid : pids) {
                                    int uid = Sys.uidForPid(pid);
                                    if (uid > 0 && Config.isProtectedUid(uid)) {
                                        Diag.logi("拦截 killPids pid=" + pid + " uid=" + uid
                                                + " reason=" + param.args[1]);
                                    } else {
                                        kept[count++] = pid;
                                    }
                                }
                                if (count == 0) {
                                    param.setResult(Boolean.FALSE);
                                } else if (count != pids.length) {
                                    param.args[0] = Arrays.copyOf(kept, count);
                                }
                            } catch (Throwable t) {
                                Diag.loge("killPids Hook 异常", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    amsCls, "killBackgroundProcesses",
                    String.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled() || !callerIsAthena(param.thisObject)
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof String)) {
                                    return;
                                }
                                String pkg = (String) param.args[0];
                                if (Config.isProtectedPkg(pkg)) {
                                    Diag.logi("拦截 killBackgroundProcesses " + pkg
                                            + " (调用方 Athena)");
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("killBackgroundProcesses Hook 异常", t);
                            }
                        }
                    });

            boolean hasKillUid = killUidHooks != null && !killUidHooks.isEmpty();
            HookStatus.check("kill.ams", hasKillUid);
            if (!hasKillUid) {
                Diag.logw("AMS killUid 方法未找到");
            }
        } catch (Throwable t) {
            HookStatus.check("kill.ams", false);
            Diag.loge("挂载 AMS kill 方法失败", t);
        }
    }

    private static boolean callerIsAthena(Object ams) {
        try {
            int callingPid = Binder.getCallingPid();
            if (callingPid == Process.myPid()) {
                return false;
            }
            Object pr = Sys.processRecordForPid(ams, callingPid);
            return pr != null && Sys.ATHENA_PKG.equals(Sys.pkgOfProcessRecord(pr));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void hookDiag(ClassLoader cl) {
        Class<?> prCls = XposedHelpers.findClassIfExists(CLS_PR, cl);
        Class<?> osenseCls = XposedHelpers.findClassIfExists(CLS_OSENSE, cl);

        if (prCls != null) {
            try {
                Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                        prCls, "killLocked", new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!Config.isEnabled()) {
                                        return;
                                    }
                                    String pkg = Sys.pkgOfProcessRecord(param.thisObject);
                                    if (!Config.isProtectedPkg(pkg)) {
                                        return;
                                    }
                                    Diag.logw("[诊断] killLocked 目标=" + pkg
                                            + " 参数=" + joinArgs(param.args)
                                            + "\n调用栈: " + Sys.stackBrief(new Throwable(), 8));
                                } catch (Throwable t) {
                                    Diag.loge("killLocked 诊断异常", t);
                                }
                            }
                        });
                HookStatus.check("diag.killLocked", hooks != null && !hooks.isEmpty());
            } catch (Throwable t) {
                HookStatus.check("diag.killLocked", false);
            }
        }

        if (osenseCls != null) {
            try {
                Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                        osenseCls, "killLocked", new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!Config.isEnabled()
                                            || param.args == null || param.args.length == 0) {
                                        return;
                                    }
                                    String pkg = Sys.pkgOfProcessRecord(param.args[0]);
                                    if (!Config.isProtectedPkg(pkg)) {
                                        return;
                                    }
                                    Diag.logw("[诊断] Osense.killLocked 目标=" + pkg
                                            + " 参数=" + joinArgs(param.args)
                                            + "\n调用栈: " + Sys.stackBrief(new Throwable(), 8));
                                } catch (Throwable t) {
                                    Diag.loge("Osense.killLocked 诊断异常", t);
                                }
                            }
                        });
                HookStatus.check("diag.osenseKill", hooks != null && !hooks.isEmpty());
            } catch (Throwable t) {
                HookStatus.check("diag.osenseKill", false);
            }
        }

        try {
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                    Process.class, "sendSignal", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args == null || param.args.length != 2
                                        || !(param.args[0] instanceof Integer)
                                        || !(param.args[1] instanceof Integer)) {
                                    return;
                                }
                                if (!Config.isEnabled()) {
                                    return;
                                }
                                int sig = (Integer) param.args[1];
                                if (sig != 9) {
                                    return;
                                }
                                int pid = (Integer) param.args[0];
                                int uid = Sys.uidForPid(pid);
                                if (uid > 0 && Config.isProtectedUid(uid)) {
                                    Diag.logw("[诊断] sendSignal(SIGKILL) pid=" + pid
                                            + " uid=" + uid
                                            + "\n调用栈: " + Sys.stackBrief(new Throwable(), 8));
                                }
                            } catch (Throwable t) {
                                Diag.loge("sendSignal 诊断异常", t);
                            }
                        }
                    });
            HookStatus.check("diag.sendSignal", hooks != null && !hooks.isEmpty());
        } catch (Throwable t) {
            HookStatus.check("diag.sendSignal", false);
        }
    }

    private static String joinArgs(Object[] args) {
        if (args == null) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(args[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
