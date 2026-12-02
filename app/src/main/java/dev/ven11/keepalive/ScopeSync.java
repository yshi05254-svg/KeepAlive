package dev.ven11.keepalive;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Process;

import java.util.List;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Vector 作用域自注册同步：
 * 核心原则：Vector 作用域勾选 = KeepAlive 模块注入到目标 App 进程。
 *
 * 目标 App 启动时在 Application.attach 发送定向 Intent 给 system_server（模块自身无 Receiver，
 * 不唤醒模块进程），由 system_server 中的 broadcastIntent* Hook 拦截识别并校验 Binder UID 归属，
 * 再写入 /data/system/keepalive/scope_auto.conf 供 Athena 进程共享及防残留对账使用。
 *
 * 坑点防护：android.uid.system（appId < 10000）等共享 UID 进程可能被系统作用域名单顺带注入，
 * 这些系统进程绝对不能视为用户在 Vector 勾选了保活对象。
 */
final class ScopeSync {

    static final String ACTION = "dev.ven11.keepalive.SCOPE_ADD";
    static final String EXTRA_PKG = "pkg";
    static final String MODULE_PKG = "dev.ven11.keepalive";

    private static final String CLS_AMS = "com.android.server.am.ActivityManagerService";

    private static volatile boolean sAnnounceSent = false;

    private ScopeSync() {
    }

    static void hookSystemServer(ClassLoader cl) {
        Class<?> amsCls = XposedHelpers.findClassIfExists(CLS_AMS, cl);
        if (amsCls == null) {
            HookStatus.check("scope.announce", false);
            return;
        }
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    scanArgs(param.args);
                } catch (Throwable t) {
                    Diag.loge("作用域注册处理异常", t);
                }
            }
        };
        int hooked = 0;
        hooked += hookAll(amsCls, "broadcastIntentWithFeature", hook);
        hooked += hookAll(amsCls, "broadcastIntent", hook);
        hooked += hookAll(amsCls, "broadcastIntentMultiple", hook);
        HookStatus.check("scope.announce", hooked > 0);
        if (hooked == 0) {
            Diag.logw("AMS broadcastIntent* 未找到，作用域自注册不可用");
        }
    }

    private static void scanArgs(Object[] args) {
        if (args == null) {
            return;
        }
        for (Object arg : args) {
            if (arg instanceof Intent) {
                handleAnnounce((Intent) arg);
            } else if (arg instanceof List) {
                for (Object item : (List<?>) arg) {
                    if (item instanceof Intent) {
                        handleAnnounce((Intent) item);
                    }
                }
            }
        }
    }

    private static void handleAnnounce(Intent intent) {
        if (!ACTION.equals(intent.getAction())) {
            return;
        }
        String pkg = intent.getStringExtra(EXTRA_PKG);
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        int callingUid = Binder.getCallingUid();
        if (callingUid <= 0 || Sys.appId(callingUid) < 10000) {
            Diag.logw("作用域注册被拒绝(非普通应用 uid): " + pkg + " uid=" + callingUid);
            return;
        }
        String[] callerPkgs = Sys.packagesForUid(callingUid);
        if (callerPkgs == null) {
            return;
        }
        boolean matched = false;
        for (String cp : callerPkgs) {
            if (pkg.equals(cp)) {
                matched = true;
                break;
            }
        }
        if (!matched) {
            Diag.logw("作用域注册被拒绝(包名与 uid 不符): " + pkg + " uid=" + callingUid);
            return;
        }
        if (Config.isAutoScoped(pkg)) {
            return;
        }
        Config.addAutoScope(pkg);
        Diag.logi("作用域注册: " + pkg + " uid=" + callingUid + " → 加入保活名单");
        HansHooks.reconcile("scope");
    }

    private static int hookAll(Class<?> cls, String name, XC_MethodHook hook) {
        try {
            Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(cls, name, hook);
            return set != null ? set.size() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    static void announceInApp(final String pkg, ClassLoader cl) {
        try {
            int myUid = Process.myUid();
            // 同时过滤主用户 (uid < 10000) 及双开用户 (u999 系统共享 uid，如 99901000)
            if (Sys.appId(myUid) < 10000) {
                Diag.logi("跳过作用域注册(系统 uid 共享注入不作为勾选证据): " + pkg + " uid=" + myUid);
                return;
            }
            Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(
                    Application.class, "attach", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (sAnnounceSent || param.args == null || param.args.length == 0
                                        || !(param.args[0] instanceof Context)) {
                                    return;
                                }
                                sAnnounceSent = true;
                                Context ctx = (Context) param.args[0];
                                Intent intent = new Intent(ACTION)
                                        .setPackage(MODULE_PKG)
                                        .putExtra(EXTRA_PKG, pkg);
                                ctx.sendBroadcast(intent);
                                Diag.logi("已向 system_server 发送作用域注册: " + pkg);
                            } catch (Throwable t) {
                                Diag.loge("发送作用域注册失败: " + pkg, t);
                            }
                        }
                    });
            HookStatus.check("scope.appAnnounce", set != null && !set.isEmpty());
        } catch (Throwable t) {
            HookStatus.check("scope.appAnnounce", false);
            Diag.loge("挂载 Application.attach 失败: " + pkg, t);
        }
    }
}
