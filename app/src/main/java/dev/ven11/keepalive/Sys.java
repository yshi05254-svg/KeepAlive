package dev.ven11.keepalive;

import android.os.Process;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 系统反射查询与安全默认值返回工具。
 */
final class Sys {

    static final String ATHENA_PKG = "com.oplus.athena";
    private static final String PER_USER_FIELD = "PER_USER_RANGE";
    private static final int DEFAULT_PER_USER_RANGE = 100000;

    private static volatile Object sPm;
    private static volatile Integer sPerUserRange;

    private Sys() {
    }

    static Object packageManager() {
        Object pm = sPm;
        if (pm != null) {
            return pm;
        }
        synchronized (Sys.class) {
            if (sPm == null) {
                try {
                    Class<?> appGlobals = Class.forName("android.app.AppGlobals");
                    sPm = XposedHelpers.callStaticMethod(appGlobals, "getPackageManager");
                } catch (Throwable t) {
                    Diag.logw("获取 PackageManager 失败: " + t);
                }
            }
            return sPm;
        }
    }

    static String[] packagesForUid(int uid) {
        try {
            Object pm = packageManager();
            if (pm == null) {
                return null;
            }
            Object res = XposedHelpers.callMethod(pm, "getPackagesForUid", uid);
            if (res instanceof String[]) {
                return (String[]) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static int packageUid(String pkg, int userId) {
        if (pkg == null) {
            return -1;
        }
        try {
            Object pm = packageManager();
            if (pm == null) {
                return -1;
            }
            Object res;
            try {
                // Android 13+ AIDL 签名为 getPackageUid(String, long, int)
                res = XposedHelpers.callMethod(pm, "getPackageUid", pkg, 0L, userId);
            } catch (Throwable ignored) {
                // 兼容早期 (String, int, int) 签名
                res = XposedHelpers.callMethod(pm, "getPackageUid", pkg, 0, userId);
            }
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    static int uidForPid(int pid) {
        if (pid <= 0) {
            return -1;
        }
        try {
            Object res = XposedHelpers.callStaticMethod(Process.class, "getUidForPid", pid);
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    static int perUserRange() {
        Integer cached = sPerUserRange;
        if (cached != null) {
            return cached;
        }
        int range;
        try {
            range = XposedHelpers.getStaticIntField(Process.class, PER_USER_FIELD);
        } catch (Throwable ignored) {
            range = DEFAULT_PER_USER_RANGE;
        }
        if (range <= 0) {
            range = DEFAULT_PER_USER_RANGE;
        }
        sPerUserRange = range;
        return range;
    }

    static int appId(int uid) {
        int range = perUserRange();
        return uid >= 0 && range > 0 ? (uid % range) : uid;
    }

    static String pkgOfApplicationInfo(Object appInfo) {
        if (appInfo == null) {
            return null;
        }
        try {
            Object pkg = XposedHelpers.getObjectField(appInfo, "packageName");
            return (pkg instanceof String) ? (String) pkg : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String pkgOfProcessRecord(Object pr) {
        if (pr == null) {
            return null;
        }
        try {
            Object info = XposedHelpers.getObjectField(pr, "info");
            return pkgOfApplicationInfo(info);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static int uidOfProcessRecord(Object pr) {
        if (pr == null) {
            return -1;
        }
        try {
            Object info = XposedHelpers.getObjectField(pr, "info");
            return XposedHelpers.getIntField(info, "uid");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    static String pkgOfTask(Object task) {
        if (task == null) {
            return null;
        }
        try {
            Object taskInfo = XposedHelpers.callMethod(task, "getTaskInfo");
            if (taskInfo != null) {
                Object baseActivity = XposedHelpers.getObjectField(taskInfo, "baseActivity");
                if (baseActivity != null) {
                    Object pkg = XposedHelpers.callMethod(baseActivity, "getPackageName");
                    if (pkg instanceof String) {
                        return (String) pkg;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object realActivity = XposedHelpers.getObjectField(task, "realActivity");
            if (realActivity != null) {
                Object pkg = XposedHelpers.callMethod(realActivity, "getPackageName");
                if (pkg instanceof String) {
                    return (String) pkg;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static Object processRecordForPid(Object ams, int pid) {
        if (ams == null || pid <= 0) {
            return null;
        }
        try {
            Object pidsSelfLocked = XposedHelpers.getObjectField(ams, "mPidsSelfLocked");
            if (pidsSelfLocked == null) {
                return null;
            }
            return XposedHelpers.callMethod(pidsSelfLocked, "get", pid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String stackBrief(Throwable t, int maxDepth) {
        if (t == null || maxDepth <= 0) {
            return "";
        }
        StackTraceElement[] trace = t.getStackTrace();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trace.length && i < maxDepth; i++) {
            if (sb.length() > 0) {
                sb.append(" <- ");
            }
            StackTraceElement el = trace[i];
            sb.append(el.getClassName())
                    .append('.')
                    .append(el.getMethodName())
                    .append(':')
                    .append(el.getLineNumber());
        }
        return sb.toString();
    }

    /**
     * 安全跳过目标方法执行：若方法返回基本类型，严禁传入 null，
     * 否则 LSPosed/Vector 拆箱会抛出 NullPointerException 导致 system_server 崩溃重启。
     */
    static void returnDefaultResult(XC_MethodHook.MethodHookParam param) {
        if (param == null) {
            return;
        }
        if (param.method instanceof Method) {
            Class<?> ret = ((Method) param.method).getReturnType();
            if (ret == void.class) {
                param.setResult(null);
                return;
            }
            if (ret == boolean.class) {
                param.setResult(Boolean.FALSE);
                return;
            }
            if (ret == int.class) {
                param.setResult(0);
                return;
            }
            if (ret == long.class) {
                param.setResult(0L);
                return;
            }
            if (ret == float.class) {
                param.setResult(0f);
                return;
            }
            if (ret == double.class) {
                param.setResult(0d);
                return;
            }
            if (ret == byte.class) {
                param.setResult((byte) 0);
                return;
            }
            if (ret == short.class) {
                param.setResult((short) 0);
                return;
            }
            if (ret == char.class) {
                param.setResult('\0');
                return;
            }
        }
        param.setResult(null);
    }
}
