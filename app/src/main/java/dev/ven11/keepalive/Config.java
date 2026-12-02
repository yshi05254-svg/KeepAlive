package dev.ven11.keepalive;

import android.os.FileObserver;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 配置管理：
 * - 手动名单：/data/system/keepalive/pkgs.conf（支持 # 注释与 enabled=0 总开关，默认开启）
 * - 作用域自动名单：/data/system/keepalive/scope_auto.conf（由 system_server 原地截断覆写）
 *
 * system_server 侧：首次按需加载 + 开机完成后使用 FileObserver 监听配置目录；
 * Athena 侧：不常驻监听，拦截触发时通过 lastModified + length 按需刷新。
 */
final class Config {

    static final String DIR_PATH = "/data/system/keepalive";
    static final String FILE_PATH = "/data/system/keepalive/pkgs.conf";
    static final String AUTO_FILE_PATH = "/data/system/keepalive/scope_auto.conf";

    // FileObserver.CLOSE_WRITE (8) | MOVED_TO (128) | CREATE (256) | DELETE (512) = 904 (0x388)
    private static final int WATCH_MASK = FileObserver.CLOSE_WRITE
            | FileObserver.MOVED_TO
            | FileObserver.CREATE
            | FileObserver.DELETE;

    private static final Object sStateLock = new Object();
    private static final ConcurrentHashMap<Integer, Boolean> sUidCache = new ConcurrentHashMap<>();

    private static volatile Set<String> sManualPkgs = Collections.emptySet();
    private static volatile Set<String> sAutoPkgs = Collections.emptySet();
    private static volatile boolean sEnabled = true;
    private static volatile long sMtimeManual = -1L;
    private static volatile long sLenManual = -1L;
    private static volatile long sMtimeAuto = -1L;
    private static volatile long sLenAuto = -1L;
    private static volatile boolean sEverLoaded = false;
    private static volatile boolean sInitAttempted = false;
    private static volatile FileObserver sObserver;
    private static volatile boolean sObserverStarted = false;
    private static volatile Runnable sRefreshCallback;

    private Config() {
    }

    static void initOnce() {
        if (sInitAttempted) {
            return;
        }
        sInitAttempted = true;
        refresh();
    }

    static void setRefreshCallback(Runnable callback) {
        sRefreshCallback = callback;
    }

    /**
     * 解析 pkgs.conf 中的 enabled= 开关：
     * - 文件不存在或未写 enabled= 时默认返回 true，避免仅使用 Vector 作用域勾选时不生效；
     * - 若写入 enabled=0 或 enabled=false 则总开关关闭；
     * - 若文件存在但读取失败，安全降级返回 false（宁可不保护，也不误伤）。
     */
    private static boolean parseEnabled(File file) {
        if (!file.exists()) {
            return true;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("enabled=")) {
                    String val = line.substring(8).trim();
                    if ("0".equals(val) || "false".equalsIgnoreCase(val)) {
                        return false;
                    }
                    if ("1".equals(val) || "true".equalsIgnoreCase(val)) {
                        return true;
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            Diag.logw("读取 enabled 开关失败，安全降级关闭保护: " + t);
            return false;
        }
    }

    private static Set<String> parseFile(String path) {
        File file = new File(path);
        Set<String> pkgs = new HashSet<>();
        if (!file.exists()) {
            return pkgs;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("enabled=")) {
                    continue;
                }
                if (line.indexOf('=') >= 0) {
                    continue;
                }
                pkgs.add(line);
            }
            return pkgs;
        } catch (Throwable t) {
            Diag.logw("读取 " + path + " 失败，保留该名单旧值: " + t);
            return null;
        }
    }

    static void refresh() {
        File manualFile = new File(FILE_PATH);
        File autoFile = new File(AUTO_FILE_PATH);
        long mtimeManual;
        long lenManual;
        long mtimeAuto;
        long lenAuto;
        try {
            mtimeManual = manualFile.lastModified();
            lenManual = manualFile.length();
            mtimeAuto = autoFile.lastModified();
            lenAuto = autoFile.length();
            if (sEverLoaded
                    && mtimeManual == sMtimeManual && lenManual == sLenManual
                    && mtimeAuto == sMtimeAuto && lenAuto == sLenAuto) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }

        synchronized (sStateLock) {
            mtimeManual = manualFile.lastModified();
            lenManual = manualFile.length();
            mtimeAuto = autoFile.lastModified();
            lenAuto = autoFile.length();
            if (sEverLoaded
                    && mtimeManual == sMtimeManual && lenManual == sLenManual
                    && mtimeAuto == sMtimeAuto && lenAuto == sLenAuto) {
                return;
            }

            boolean enabled = parseEnabled(manualFile);
            Set<String> manual = parseFile(FILE_PATH);
            Set<String> auto = parseFile(AUTO_FILE_PATH);

            if (manual == null && sManualPkgs.isEmpty() && !sEverLoaded) {
                Diag.logw("配置不可读，名单视为空；下次触发时重试");
                if (auto == null) {
                    return;
                }
            }

            sEnabled = enabled;
            if (manual != null) {
                sManualPkgs = Collections.unmodifiableSet(manual);
            } else {
                Diag.logw("pkgs.conf 读取失败，保留旧手动名单");
            }
            if (auto != null) {
                sAutoPkgs = Collections.unmodifiableSet(auto);
            }

            sMtimeManual = mtimeManual;
            sLenManual = lenManual;
            sMtimeAuto = mtimeAuto;
            sLenAuto = lenAuto;
            sEverLoaded = true;
            sUidCache.clear();

            String autoDetail = sAutoPkgs.isEmpty() ? "" : " " + sAutoPkgs;
            String manualDetail = sManualPkgs.isEmpty() ? "" : " " + sManualPkgs;
            Diag.logi("配置已加载: enabled=" + sEnabled
                    + ", 作用域 " + sAutoPkgs.size() + " 包" + autoDetail
                    + ", 手动 " + sManualPkgs.size() + " 包" + manualDetail);
        }

        Runnable cb = sRefreshCallback;
        if (cb != null) {
            try {
                cb.run();
            } catch (Throwable t) {
                Diag.loge("配置变更回调失败", t);
            }
        }
    }

    static void ensureFresh() {
        try {
            File manualFile = new File(FILE_PATH);
            File autoFile = new File(AUTO_FILE_PATH);
            long mtimeManual = manualFile.lastModified();
            long lenManual = manualFile.length();
            long mtimeAuto = autoFile.lastModified();
            long lenAuto = autoFile.length();
            if (!sEverLoaded
                    || mtimeManual != sMtimeManual || lenManual != sLenManual
                    || mtimeAuto != sMtimeAuto || lenAuto != sLenAuto) {
                refresh();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * system_server 启动时清空作用域自动名单，仅保留本轮开机实际由 Vector 注入并自注册的应用。
     */
    static void resetAutoScope() {
        synchronized (sStateLock) {
            sAutoPkgs = Collections.emptySet();
            try {
                File dir = new File(DIR_PATH);
                if (!dir.exists() && !dir.mkdirs()) {
                    Diag.logw("配置目录创建失败，自动名单暂不可用");
                    return;
                }
                writeAutoFileLocked();
            } catch (Throwable t) {
                Diag.loge("重建自动名单失败", t);
            }
        }
        refresh();
    }

    static void addAutoScope(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        boolean added;
        synchronized (sStateLock) {
            Set<String> next = new HashSet<>(sAutoPkgs);
            added = next.add(pkg);
            if (added) {
                sAutoPkgs = Collections.unmodifiableSet(next);
                try {
                    File dir = new File(DIR_PATH);
                    if (!dir.exists() && !dir.mkdirs()) {
                        Diag.logw("配置目录创建失败，自动名单暂不可持久化");
                        return;
                    }
                    writeAutoFileLocked();
                } catch (Throwable t) {
                    Diag.loge("写自动名单失败", t);
                }
            }
        }
        if (added) {
            refresh();
        }
    }

    /**
     * 原地截断覆写 scope_auto.conf（不要写临时文件再 rename，保持 inode 不变以配合 Athena mtime 检查）。
     */
    private static void writeAutoFileLocked() throws Throwable {
        File file = new File(AUTO_FILE_PATH);
        try (FileWriter fw = new FileWriter(file, false)) {
            for (String pkg : new TreeSet<>(sAutoPkgs)) {
                fw.write(pkg);
                fw.write('\n');
            }
        }
        // 权限 0644：system 可读写，system_app(Athena) 可读
        file.setReadable(true, false);
        file.setWritable(true, true);
    }

    static void startObserverOnce() {
        if (sObserverStarted) {
            return;
        }
        synchronized (Config.class) {
            if (sObserverStarted) {
                return;
            }
            File dir = new File(DIR_PATH);
            if (!dir.exists() && !dir.mkdirs()) {
                Diag.logw("配置目录不存在且创建失败，目录监听延后");
                return;
            }
            try {
                sObserver = new FileObserver(dir, WATCH_MASK) {
                    @Override
                    public void onEvent(int event, String path) {
                        if (path != null
                                && !"pkgs.conf".equals(path)
                                && !"scope_auto.conf".equals(path)) {
                            return;
                        }
                        Diag.logi("检测到配置变更 event=0x" + Integer.toHexString(event));
                        refresh();
                    }
                };
                sObserver.startWatching();
                sObserverStarted = true;
                Diag.logi("已开始监听配置目录 " + DIR_PATH);
            } catch (Throwable t) {
                Diag.loge("启动目录监听失败", t);
            }
        }
    }

    static boolean isEnabled() {
        return sEnabled;
    }

    static boolean containsPkg(String pkg) {
        if (pkg == null) {
            return false;
        }
        return sManualPkgs.contains(pkg) || sAutoPkgs.contains(pkg);
    }

    static boolean isAutoScoped(String pkg) {
        return pkg != null && sAutoPkgs.contains(pkg);
    }

    static boolean isProtectedPkg(String pkg) {
        return sEnabled && containsPkg(pkg);
    }

    static boolean isProtectedPkgChecked(String pkg) {
        ensureFresh();
        return isProtectedPkg(pkg);
    }

    static boolean isProtectedUid(int uid) {
        if (!sEnabled || uid <= 0) {
            return false;
        }
        Boolean cached = sUidCache.get(uid);
        if (cached != null) {
            return cached;
        }
        String[] pkgs = Sys.packagesForUid(uid);
        if (pkgs == null || pkgs.length == 0) {
            // 仅在 PM 返回非 null（确认查到空数组）时缓存 false；PM 未就绪时返回 null，不缓存以便下次重试
            if (pkgs != null) {
                sUidCache.put(uid, Boolean.FALSE);
            }
            return false;
        }
        boolean hit = false;
        for (String pkg : pkgs) {
            if (isProtectedPkg(pkg)) {
                hit = true;
                break;
            }
        }
        sUidCache.put(uid, hit ? Boolean.TRUE : Boolean.FALSE);
        return hit;
    }

    static void addProtectedUid(int uid) {
        if (uid > 0) {
            sUidCache.put(uid, Boolean.TRUE);
        }
    }

    static Set<Integer> protectedUidSnapshot() {
        Set<Integer> out = new HashSet<>();
        for (ConcurrentHashMap.Entry<Integer, Boolean> e : sUidCache.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    static Set<String> getActivePkgs() {
        if (!sEnabled) {
            return Collections.emptySet();
        }
        Set<String> all = new HashSet<>(sManualPkgs);
        all.addAll(sAutoPkgs);
        return all;
    }
}
