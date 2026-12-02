package dev.ven11.keepalive;

import android.os.Bundle;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第 1 层（ColorOS Hans 防冻结）：
 * - 防线 1：拦截 HansSceneManager.addToManagedMap，阻止受保护应用进入场景受管表（1/2/4），
 *           同时保留 DBConfig 分类表不动以免误触严格模式拦截；并在 updateHansConfig/配置变更后
 *           对账清理残留与解冻，取消勾选或关闭总开关时按原表还原。
 * - 防线 2：OplusHansImportance.isImportantPkg 返回 true。
 * - 防线 3：兜底拦截 HansCGroup.hansFreezeLocked 与 FastFreezeEnter。
 */
final class HansHooks {

    static final int ALL_TABLES = 7;

    private static final String CLS_SCENE = "com.android.server.hans.scene.HansSceneManager";
    private static final String CLS_HANS_MGR = "com.android.server.am.OplusHansManager";
    private static final String CLS_IMPORTANCE = "com.android.server.hans.OplusHansImportance";
    private static final String CLS_CGROUP = "com.android.server.hans.freeze.HansCGroup";
    private static final String CLS_HANS_PKG = "com.android.server.hans.OplusHansPackage";

    private static final Map<Integer, Record> sRecords = new HashMap<>();
    private static volatile ClassLoader sCl;

    private static final class Record {
        final Object hansPkg;
        final int targetTable;
        final String pkgName;

        Record(Object hansPkg, int targetTable, String pkgName) {
            this.hansPkg = hansPkg;
            this.targetTable = targetTable;
            this.pkgName = pkgName;
        }
    }

    private HansHooks() {
    }

    static void hook(ClassLoader cl) {
        sCl = cl;
        Config.setRefreshCallback(new Runnable() {
            @Override
            public void run() {
                onConfigChanged();
            }
        });

        Class<?> sceneCls = XposedHelpers.findClassIfExists(CLS_SCENE, cl);
        Class<?> hansMgrCls = XposedHelpers.findClassIfExists(CLS_HANS_MGR, cl);
        Class<?> impCls = XposedHelpers.findClassIfExists(CLS_IMPORTANCE, cl);
        Class<?> cgroupCls = XposedHelpers.findClassIfExists(CLS_CGROUP, cl);
        Class<?> hansPkgCls = XposedHelpers.findClassIfExists(CLS_HANS_PKG, cl);

        hookAddToManagedMap(sceneCls);
        hookUpdateHansConfig(hansMgrCls);
        hookIsImportantPkg(impCls, hansPkgCls);
        hookCgroup(cgroupCls, hansPkgCls);
    }

    private static void hookAddToManagedMap(Class<?> sceneCls) {
        if (sceneCls == null) {
            HookStatus.check("hans.addToManagedMap", false);
            return;
        }
        try {
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                    sceneCls, "addToManagedMap", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length < 2
                                        || param.args[0] == null
                                        || !(param.args[1] instanceof Integer)) {
                                    return;
                                }
                                Object hansPkg = param.args[0];
                                String pkg = pkgNameOf(hansPkg);
                                if (!Config.isProtectedPkg(pkg)) {
                                    return;
                                }
                                int uid = uidOf(hansPkg);
                                int targetTable = (Integer) param.args[1];
                                synchronized (sRecords) {
                                    sRecords.put(uid, new Record(hansPkg, targetTable, pkg));
                                }
                                Config.addProtectedUid(uid);
                                Diag.logi("防线1: 拦截 addToManagedMap " + pkg
                                        + " uid=" + uid + " 原表=" + targetTable);
                                Sys.returnDefaultResult(param);
                            } catch (Throwable t) {
                                Diag.loge("addToManagedMap Hook 异常", t);
                            }
                        }
                    });
            boolean ok = hooks != null && !hooks.isEmpty();
            HookStatus.check("hans.addToManagedMap", ok);
            if (!ok) {
                Diag.logw("addToManagedMap 方法未找到，防线1未挂载！");
            }
        } catch (Throwable t) {
            HookStatus.check("hans.addToManagedMap", false);
            Diag.loge("挂载 addToManagedMap 失败", t);
        }
    }

    private static void hookUpdateHansConfig(Class<?> hansMgrCls) {
        if (hansMgrCls == null) {
            HookStatus.check("hans.updateHansConfig", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    hansMgrCls, "updateHansConfig", Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Config.refresh();
                                if (Boolean.TRUE.equals(param.getResult())) {
                                    Config.startObserverOnce();
                                    reconcile("updateHansConfig");
                                }
                            } catch (Throwable t) {
                                Diag.loge("updateHansConfig 对账异常", t);
                            }
                        }
                    });
            HookStatus.check("hans.updateHansConfig", true);
        } catch (Throwable t) {
            HookStatus.check("hans.updateHansConfig", false);
            Diag.loge("挂载 updateHansConfig 失败", t);
        }
    }

    static void reconcile(String reason) {
        try {
            if (!Config.isEnabled()) {
                return;
            }
            Object sceneMgr = sceneManager();
            if (sceneMgr == null) {
                return;
            }
            Object hansMgr = hansManager();
            Set<Integer> uids = collectProtectedUids();
            int cleared = 0;

            for (Integer uidObj : uids) {
                int uid = uidObj;
                Object hansPkg = XposedHelpers.callMethod(
                        sceneMgr, "getHansPkgByUid", uid, ALL_TABLES);
                if (hansPkg == null) {
                    continue;
                }
                String pkg = pkgNameOf(hansPkg);
                rememberResidue(sceneMgr, uid, hansPkg, pkg);
                XposedHelpers.callMethod(sceneMgr, "removeFromManagedMap", uid, ALL_TABLES);
                if (hansMgr != null) {
                    try {
                        XposedHelpers.callMethod(hansMgr, "hansUnFreeze", uid, "force", "");
                    } catch (Throwable t) {
                        Diag.logw("hansUnFreeze(" + uid + ") 失败: " + t);
                    }
                }
                Config.addProtectedUid(uid);
                Diag.logi("对账[" + reason + "]: " + pkg
                        + " uid=" + uid + " 残留在受管表，已移出并解冻");
                cleared++;
            }

            Diag.logi("对账[" + reason + "] 完成: 名单 " + Config.getActivePkgs().size()
                    + " 包, 拦截记录 " + recordCount() + " 条, 清除残留 " + cleared + " 条");
        } catch (Throwable t) {
            Diag.loge("对账[" + reason + "] 失败", t);
        }
    }

    private static void rememberResidue(
            Object sceneMgr, int uid, Object hansPkg, String pkg) {
        synchronized (sRecords) {
            if (sRecords.containsKey(uid)) {
                return;
            }
            try {
                int appClass = (Integer) XposedHelpers.callMethod(hansPkg, "getAppClass");
                int targetTable = (Integer) XposedHelpers.callMethod(
                        sceneMgr, "getTargetFlagByAppClass", pkg, appClass);
                sRecords.put(uid, new Record(hansPkg, targetTable, pkg));
            } catch (Throwable t) {
                Diag.logw("记录残留还原信息失败 uid=" + uid + ": " + t);
            }
        }
    }

    private static Set<Integer> collectProtectedUids() {
        Set<Integer> uids = new HashSet<>();
        synchronized (sRecords) {
            for (Map.Entry<Integer, Record> e : sRecords.entrySet()) {
                if (Config.isProtectedPkg(e.getValue().pkgName)) {
                    uids.add(e.getKey());
                }
            }
        }
        for (String pkg : Config.getActivePkgs()) {
            int uid0 = Sys.packageUid(pkg, 0);
            if (uid0 > 0) {
                uids.add(uid0);
            }
            // 双开用户 (u999) 包名相同，一并纳入保护与对账
            int uid999 = Sys.packageUid(pkg, 999);
            if (uid999 > 0) {
                uids.add(uid999);
            }
        }
        return uids;
    }

    static void onConfigChanged() {
        try {
            restoreRemoved();
            reconcile("config");
        } catch (Throwable t) {
            Diag.loge("配置变更处理失败", t);
        }
    }

    private static void restoreRemoved() {
        Object sceneMgr = sceneManager();
        if (sceneMgr == null) {
            return;
        }
        synchronized (sRecords) {
            Iterator<Map.Entry<Integer, Record>> it = sRecords.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, Record> e = it.next();
                Record rec = e.getValue();
                if (Config.isProtectedPkg(rec.pkgName)) {
                    continue;
                }
                try {
                    XposedHelpers.callMethod(
                            sceneMgr, "addToManagedMap", rec.hansPkg, rec.targetTable);
                    Diag.logi("还原 " + rec.pkgName + " uid=" + e.getKey()
                            + " 到表 " + rec.targetTable);
                    it.remove();
                } catch (Throwable t) {
                    Diag.loge("还原 " + rec.pkgName + " 失败", t);
                }
            }
        }
    }

    private static void hookIsImportantPkg(Class<?> impCls, Class<?> hansPkgCls) {
        if (impCls == null || hansPkgCls == null) {
            HookStatus.check("hans.isImportantPkg", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    impCls, "isImportantPkg",
                    hansPkgCls, int.class, boolean.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || param.args[0] == null) {
                                    return;
                                }
                                String pkg = pkgNameOf(param.args[0]);
                                if (Config.isProtectedPkg(pkg)) {
                                    param.setResult(Boolean.TRUE);
                                }
                            } catch (Throwable t) {
                                Diag.loge("isImportantPkg Hook 异常", t);
                            }
                        }
                    });
            HookStatus.check("hans.isImportantPkg", true);
        } catch (Throwable t) {
            HookStatus.check("hans.isImportantPkg", false);
            Diag.loge("挂载 isImportantPkg 失败", t);
        }
    }

    private static void hookCgroup(Class<?> cgroupCls, Class<?> hansPkgCls) {
        if (cgroupCls == null) {
            HookStatus.check("hans.cgroup", false);
            return;
        }
        try {
            if (hansPkgCls != null) {
                XposedHelpers.findAndHookMethod(
                        cgroupCls, "hansFreezeLocked",
                        hansPkgCls, String.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!Config.isEnabled()
                                            || param.args == null || param.args.length == 0
                                            || param.args[0] == null) {
                                        return;
                                    }
                                    String pkg = pkgNameOf(param.args[0]);
                                    if (Config.isProtectedPkg(pkg)) {
                                        Diag.logw("防线3: hansFreezeLocked 触发(前两道防线有漏洞) " + pkg);
                                        param.setResult(Boolean.FALSE);
                                    }
                                } catch (Throwable t) {
                                    Diag.loge("hansFreezeLocked(pkg) Hook 异常", t);
                                }
                            }
                        });
            }

            XposedHelpers.findAndHookMethod(
                    cgroupCls, "hansFreezeLocked",
                    int.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                int pid = (Integer) param.args[0];
                                int uid = Sys.uidForPid(pid);
                                if (uid > 0 && Config.isProtectedUid(uid)) {
                                    Diag.logw("防线3: hansFreezeLocked(pid) 触发 pid="
                                            + pid + " uid=" + uid);
                                    param.setResult(Boolean.FALSE);
                                }
                            } catch (Throwable t) {
                                Diag.loge("hansFreezeLocked(pid) Hook 异常", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    cgroupCls, "FastFreezeEnter",
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                int uid = (Integer) param.args[0];
                                if (Config.isProtectedUid(uid)) {
                                    Diag.logw("防线3: FastFreezeEnter 触发 uid=" + uid);
                                    Sys.returnDefaultResult(param);
                                }
                            } catch (Throwable t) {
                                Diag.loge("FastFreezeEnter Hook 异常", t);
                            }
                        }
                    });

            HookStatus.check("hans.cgroup", true);
        } catch (Throwable t) {
            HookStatus.check("hans.cgroup", false);
            Diag.loge("挂载 HansCGroup 失败", t);
        }
    }

    private static Object sceneManager() {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_SCENE, sCl);
        if (cls == null) {
            return null;
        }
        return XposedHelpers.callStaticMethod(cls, "getInstance");
    }

    private static Object hansManager() {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_HANS_MGR, sCl);
        if (cls == null) {
            return null;
        }
        return XposedHelpers.callStaticMethod(cls, "getInstance");
    }

    static String pkgNameOf(Object hansPkg) {
        Object res = XposedHelpers.callMethod(hansPkg, "getPkgName");
        return (res instanceof String) ? (String) res : null;
    }

    static int uidOf(Object hansPkg) {
        Object res = XposedHelpers.callMethod(hansPkg, "getUid");
        return (res instanceof Integer) ? (Integer) res : -1;
    }

    private static int recordCount() {
        synchronized (sRecords) {
            return sRecords.size();
        }
    }
}
