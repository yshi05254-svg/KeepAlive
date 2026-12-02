# KeepAlive (`dev.ven11.keepalive`)

面向 ColorOS 16 / Android 16（如一加 PKG110）的 LSPosed / Vector 保活模块源码工程（`v1.0.1`）。
目标是让在 Vector 作用域中勾选的 App 不被后台冻结、不被系统自动查杀、内存紧张时有托底，同时做到**无常驻进程、无开机自启、无轮询、无管理 UI、重启后依然生效**。

## 架构概览

1. **Vector 作用域自注册 (`ScopeSync`) + 动态配置 (`Config`)**
   - 核心原则：**Vector 作用域 = 模块注入到目标 App 进程**。
   - 当被勾选的目标 App 启动进入 `Application.attach` 时，模块发送显式定向广播 `dev.ven11.keepalive.SCOPE_ADD`（模块本身无 `<receiver>`，不会唤醒模块进程）。
   - `system_server` 中的 `ActivityManagerService.broadcastIntent*` Hook 拦截该广播并校验 `Binder.getCallingUid()` 归属后，写入 `/data/system/keepalive/scope_auto.conf` 并触发残留对账。
   - **共享 UID 防护**：若某系统进程（如 `appId < 10000`，兼容主用户与双开用户 `u999`）被作用域名单顺带注入，`ScopeSync.announceInApp` 与 `handleAnnounce` 都会跳过并拒绝，避免误将共享系统 UID 当成用户勾选对象。
   - 支持手动配置文件 `/data/system/keepalive/pkgs.conf`（每行一个包名，`#` 注释，`enabled=0` 总开关）。

2. **第 1 层：防冻结 (`HansHooks`, `AospFreezeHooks`)**
   - **防线 1（不进受管表）**：拦截 `HansSceneManager.addToManagedMap` 阻止受保护应用进入表 1/2/4，同时保留 `OplusHansDBConfig` 记录不动以免触发严格模式拦截；在 `OplusHansManager.updateHansConfig` 与配置变更时对账移出残留并调用 `hansUnFreeze`，取消勾选或关闭总开关时按记录还原回原表。
   - **防线 2**：`OplusHansImportance.isImportantPkg` 返回 `true`。
   - **防线 3**：兜底拦截 `HansCGroup.hansFreezeLocked`（两个重载）和 `FastFreezeEnter`。
   - **AOSP Freezer**：拦截 `CachedAppOptimizer.freezeAppAsyncInternalLSP`。

3. **第 2 层：防查杀 (`KillHooks`, `AthenaHooks`)**
   - **`system_server` 侧 (`KillHooks`)**：
     - 拦截 `OplusAthenaAmManager.forceStopPackage` / `proactiveCleanUpProcess`
     - `ConfigUtil.isProtectPkg` 返回 `true`
     - 拦截 `OplusOsenseKillAction.executeCommonExternalKill` / `executeCommonExternalForceStop`
     - `ActivityTaskSupervisor.removeTask` 在 `killProcess=true` 时改为 `false`（仅划掉最近任务卡片，不杀进程）
     - 调用方为 `com.oplus.athena` 时拦截 `ActivityManagerService.killUid` / `killPids` / `killBackgroundProcesses`
     - `BuildFlags.DIAG_HOOKS=true` 时打印命中受保护进程的 `killLocked` / `Osense.killLocked` / `sendSignal(SIGKILL)` 调用栈
   - **`com.oplus.athena` 侧 (`AthenaHooks`)**：
     - 拦截 `Process.sendSignal(Quiet)`（`SIGKILL=9`）、`Process.killProcess(Quiet)`、`Process.killProcessGroup`、`ActivityManager.forceStopPackage(AsUser)`。

4. **第 3 层：防内存回收托底 (`OomHooks`)**
   - 在 `OomAdjuster.computeOomAdjLSP` 后置阶段（早于 `applyOomAdjLSP` 与多余 cached 清理循环）将受保护进程的 `curRawAdj` / `curAdj` 钳制至 `<= 100`，`curRawProcState` / `curProcState` 钳制至 `<= ActivityManager.PROCESS_STATE_IMPORTANT_BACKGROUND`（回退值 `12`）。
   - 在 `ProcessList.setOomAdj` 前置阶段同步钳制写入的 `amt <= 100`。

## v1.0.1 关键修复说明

1. **修复低电量开启省电模式触发 `system_server` 崩溃重启的致命 Bug (`AthenaHooks`)**
   - 原版在 Hook `android.os.Process.killProcessGroup(int uid, int pid)` 时调用了 `param.setResult(null)`。该方法返回原生 `int`（非 `void` / 对象），LSPosed/Vector 拆箱 `null` 触发 `NullPointerException: Hook returned null for a primitive return type`，当低电量省电清理触发时直接拖垮 `system_server` 导致软重启循环。
   - 本工程已将 `killProcessGroup` 修复为 `param.setResult(0)`，并增加了 `Sys.returnDefaultResult(param)` 对所有拦截点的原生返回类型（`int`/`boolean`/`long` 等）做安全兜底。

2. **ColorOS 16 `com.oplus.athena` 双进程部署误伤防护 (`AthenaHooks` + `MainHook`)**
   - ColorOS 16 中 `com.oplus.athena`（`sharedUserId=android.uid.system`）除了独立进程外，还有 `com.oplus.athena.systemservice.*` 组件直接运行在 `system_server` 进程中。
   - `MainHook` 会传入 `inSystemServer` 标记；当命中受保护进程并处于 `system_server` 时，`AthenaHooks` 会校验调用栈是否包含 `com.oplus.athena.*`，确保既能拦截低电量省电清理，又不会误伤系统设置中的手动“强行停止”。

3. **配置开关与文件变更检测完善 (`Config`)**
   - 若尚未创建 `/data/system/keepalive/pkgs.conf`，`enabled` 默认视为 `true`，仅勾选 Vector 作用域即可开箱生效（写入 `enabled=0` 或 `enabled=false` 时关闭）。
   - `ensureFresh()` 与 `refresh()` 同时对比文件 `lastModified()` 与 `length()`，防止同毫秒覆写配置漏刷。

## 构建方法（离线 CLI 工具链）

已配置 `gradle.properties` / `build.gradle` 供 Android Studio 查看工程结构；构建脚本会自动读取被 Git 忽略的 `local.properties`（或环境变量 `ANDROID_SDK_ROOT` / `ANDROID_HOME` 及 `JAVA_HOME`）完成离线编译打包：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

构建产物位于 `dist\KeepAlive-v1.0.1.apk`（`compileOnly` 存根不会打入 `classes.dex`）。

## 安装注意事项

默认会在被 Git 忽略的 `keystore\debug.keystore` 下生成本地调试签名密钥（也可通过环境变量 `KEEPALIVE_KEYSTORE`、`KEEPALIVE_KEY_ALIAS`、`KEEPALIVE_STORE_PASS`、`KEEPALIVE_KEY_PASS` 指定自定义签名）。若手机上已安装不同签名的旧版 `dev.ven11.keepalive`，请先卸载旧版再安装新版 APK，随后在 Vector 管理器中重新启用模块并勾选 `android`、`com.oplus.athena` 及需要保活的目标 App，重启生效。
