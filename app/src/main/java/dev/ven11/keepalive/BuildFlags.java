package dev.ven11.keepalive;

/**
 * 编译期功能开关（按需独立开关各防护层与诊断钩子）。
 */
final class BuildFlags {

    /** 第 1 层：Hans 冻结拦截（addToManagedMap / isImportantPkg / HansCGroup）与 AOSP Freezer 拦截 */
    static final boolean LAYER_HANS = true;

    /** 第 2 层：system_server / Athena / Osense 查杀与强停拦截 */
    static final boolean LAYER_KILL = true;

    /** 第 3 层：OomAdjuster adj 与 procState 托底 */
    static final boolean LAYER_OOM = true;

    /** 诊断日志开关：记录命中受保护进程的 killLocked / Osense.killLocked / sendSignal 调用栈 */
    static final boolean DIAG_HOOKS = true;

    private BuildFlags() {
    }
}
