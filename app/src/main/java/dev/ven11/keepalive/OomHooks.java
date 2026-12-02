package dev.ven11.keepalive;

import android.app.ActivityManager;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第 3 层（防 LMK/OOM 内存回收托底）：
 * - 在 OomAdjuster.computeOomAdjLSP 执行后（早于多余 cached/empty 清理循环及 apply 阶段），
 *   将受保护进程的 curRawAdj / curAdj 钳制至 <= 100（VISIBLE/PERCEPTIBLE 档位），
 *   将 curRawProcState / curProcState 钳制至 <= PROCESS_STATE_IMPORTANT_BACKGROUND。
 * - 同时在 ProcessList.setOomAdj 前拦截，保证直接写入的 adj 值同样不超过 100。
 */
final class OomHooks {

    static final int ADJ_FLOOR = 100;

    private static final String CLS_OOM = "com.android.server.am.OomAdjuster";
    private static final String CLS_PL = "com.android.server.am.ProcessList";
    private static final String CLS_PR = "com.android.server.am.ProcessRecord";

    private static int sImportantBg = 12;
    private static final Map<Integer, Long> sLastLogged = new ConcurrentHashMap<>();

    private OomHooks() {
    }

    static void hook(ClassLoader cl) {
        try {
            sImportantBg = XposedHelpers.getStaticIntField(
                    ActivityManager.class, "PROCESS_STATE_IMPORTANT_BACKGROUND");
        } catch (Throwable t) {
            Diag.logw("读取 PROCESS_STATE_IMPORTANT_BACKGROUND 失败，回退 12: " + t);
            sImportantBg = 12;
        }

        Class<?> oomCls = XposedHelpers.findClassIfExists(CLS_OOM, cl);
        Class<?> prCls = XposedHelpers.findClassIfExists(CLS_PR, cl);
        hookComputeOomAdj(oomCls);
        hookSetOomAdj(cl, prCls);
    }

    private static void hookComputeOomAdj(Class<?> oomCls) {
        if (oomCls == null) {
            HookStatus.check("oom.computeOomAdj", false);
            return;
        }
        try {
            XposedBridge.hookAllMethods(oomCls, "computeOomAdjLSP", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!Config.isEnabled()
                                || param.args == null || param.args.length == 0
                                || param.args[0] == null) {
                            return;
                        }
                        Object pr = param.args[0];
                        String pkg = Sys.pkgOfProcessRecord(pr);
                        if (!Config.isProtectedPkg(pkg)) {
                            return;
                        }
                        floorState(pr, pkg);
                    } catch (Throwable t) {
                        Diag.loge("computeOomAdjLSP 托底异常", t);
                    }
                }
            });
            HookStatus.check("oom.computeOomAdj", true);
        } catch (Throwable t) {
            HookStatus.check("oom.computeOomAdj", false);
            Diag.loge("挂载 computeOomAdjLSP 失败", t);
        }
    }

    private static void floorState(Object pr, String pkg) {
        Object state = XposedHelpers.getObjectField(pr, "mState");
        if (state == null) {
            return;
        }
        int curRawAdj = (Integer) XposedHelpers.callMethod(state, "getCurRawAdj");
        int curAdj = (Integer) XposedHelpers.callMethod(state, "getCurAdj");
        int curRawProcState = (Integer) XposedHelpers.callMethod(state, "getCurRawProcState");
        int curProcState = (Integer) XposedHelpers.callMethod(state, "getCurProcState");

        boolean changed = false;
        if (curRawAdj > ADJ_FLOOR) {
            XposedHelpers.callMethod(state, "setCurRawAdj", ADJ_FLOOR);
            changed = true;
        }
        if (curAdj > ADJ_FLOOR) {
            XposedHelpers.callMethod(state, "setCurAdj", ADJ_FLOOR);
            changed = true;
        }
        if (curRawProcState > sImportantBg) {
            XposedHelpers.callMethod(state, "setCurRawProcState", sImportantBg);
            changed = true;
        }
        if (curProcState > sImportantBg) {
            XposedHelpers.callMethod(state, "setCurProcState", sImportantBg);
            changed = true;
        }

        if (changed) {
            int uid = Sys.uidOfProcessRecord(pr);
            long sig = (((long) curRawAdj) << 32) | (curRawProcState & 0xffffffffL);
            Long prev = sLastLogged.get(uid);
            if (prev == null || prev != sig) {
                sLastLogged.put(uid, sig);
                Diag.logd("托底 " + pkg + " uid=" + uid
                        + " adj " + curRawAdj + "/" + curAdj + "→" + ADJ_FLOOR
                        + ", procState " + curRawProcState + "/" + curProcState
                        + "→" + sImportantBg);
            }
        }
    }

    private static void hookSetOomAdj(ClassLoader cl, Class<?> prCls) {
        Class<?> plCls = XposedHelpers.findClassIfExists(CLS_PL, cl);
        if (plCls == null) {
            HookStatus.check("oom.setOomAdj", false);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    plCls, "setOomAdj",
                    int.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!Config.isEnabled()
                                        || param.args == null || param.args.length < 3
                                        || !(param.args[1] instanceof Integer)
                                        || !(param.args[2] instanceof Integer)) {
                                    return;
                                }
                                int amt = (Integer) param.args[2];
                                if (amt <= ADJ_FLOOR) {
                                    return;
                                }
                                int uid = (Integer) param.args[1];
                                if (Config.isProtectedUid(uid)) {
                                    param.args[2] = ADJ_FLOOR;
                                }
                            } catch (Throwable t) {
                                Diag.loge("setOomAdj 钳制异常", t);
                            }
                        }
                    });
            HookStatus.check("oom.setOomAdj", true);
        } catch (Throwable t) {
            HookStatus.check("oom.setOomAdj", false);
            Diag.loge("挂载 ProcessList.setOomAdj 失败", t);
        }
    }
}
