# L019 阶梯停服倒计时与 0xAD41/0xFF6D 扩展接线指南

本文档用于次日将 `org.jfzr.expansion.l019` 扩展包挂载到 `kritika_zero` 服务端管理端、世界状态推送与停机链路。当前扩展包已完全隔离在新增目录中，未修改任何存量共享文件。

## 1. 模块清单与职责

- `server-source/src/main/java/org/jfzr/expansion/l019/WorldStatusBroadcastEncoder.java`
  - `OP_SET_SHUTDOWN_INFO = 0xAD41` (`44353`)：`SessionSystem::SetShutDownInfo`，严格按 `p12_s2c_catalog.tsv:L791` 写入 `Shutdown|i32;KickTime|i32`（固定 8 字节）。
  - `OP_WORLD_INFO = 0xFF6D` (`65389`)：`SessionSystem::WorldInfo`，严格按 `p12_s2c_catalog.tsv:L807` 写入全部 11 字段（含 `Info|struct_hdr|16655|45571`、实时 `TotalCapacity`/`TotalPlayerCount`、`PlayerCreateDisabled`、`BannerListUrl`、`ErrorReportUrl`），默认参数与 `WorldStatusPush.buildBody` 逐字节一致。
  - 启动自检：`WorldStatusBroadcastEncoder.verifyWireParity()`。
- `server-source/src/main/java/org/jfzr/expansion/l019/ShutdownCountdownCoordinator.java`
  - 状态机：`IDLE -> COUNTING_DOWN -> FREEZING_AND_FLUSHING -> SHUTDOWN_READY`。
  - 默认阶梯：`600s (10m) -> 300s (5m) -> 60s (1m) -> 30s -> 10s`，默认归零前 5 秒进入冻结落盘窗口，落盘超时保护默认 30 秒。
  - 幂等与防幽灵帧：单调递增 `generation` 令牌校验；`AutoCloseable` 释放自有调度器。

---

## 2. 精确挂载点与接线代码

### 2.1 协调器实例化与优雅停机信号接线
- **目标文件**：`server-source/src/main/java/org/jfzr/ServerListenerRun.java:L177-236`
- **挂载位置**：
  1. 在 `awaitShutdown()`（`L177-198`）创建 `AdminControlPlane` 前初始化 `ShutdownCountdownCoordinator`，将 `onShutdownReady` 绑定到 `shutdownSignal::countDown`。
  2. 在 `close()`（`L213-236`）中 `closeStep("admin-console", ...)` 之后增加 `closeStep("shutdown-countdown", () -> closeIfPresent(shutdownCoordinator))`，确保异常退出时取消未执行定时器。
- **推荐组装代码**：

```java
WorldStatusBroadcastEncoder.verifyWireParity();

ShutdownCountdownCoordinator shutdownCoordinator =
    new ShutdownCountdownCoordinator(
        ShutdownCountdownCoordinator.Config.defaults(),
        () -> new WorldStatusBroadcastEncoder.WorldInfoSnapshot(
            1L,
            config.worldName(),
            config.worldName(),
            config.advertiseHost() + ":" + config.gatewayPort(),
            config.worldStatusText(),
            500L, // 可替换为 config.maxPlayers() 或容量配置
            context.sessions().byStage(Stage.GAME).size(),
            false,
            "",
            ""),
        packet -> {
          int delivered = 0;
          for (var session : context.sessions().byStage(Stage.GAME)) {
            if (session.characterId() > 0 && session.channel() != null && session.channel().isActive()) {
              context.sendPacket(session, packet);
              delivered++;
            }
          }
          return delivered;
        },
        flushCtx -> {
          long t0 = System.currentTimeMillis();
          // 在此调用业务冻结与脏数据刷盘（如 SaveGuardian / GameContext flush）
          if (guardian != null) {
            guardian.flushNow(); // 按实际刷盘入口替换
          }
          return ShutdownCountdownCoordinator.FlushResult.ok(
              System.currentTimeMillis() - t0, "pre_shutdown_flush_ok");
        },
        shutdownSignal::countDown);
```

### 2.2 动态 `0xFF6D` 世界状态接入单播替换
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/handler/WorldStatusHandler.java:L29-32`
  - `server-source/src/main/java/org/jfzr/game/GameMessageDelivery.java:L222-237`
- **挂载方式**：
  - `WorldStatusHandler.onConnect`（`L29-32`）仍调用 `this.ctx.sendWorldStatus(clientSession)`，无需改动 `WorldStatusHandler` 签名。
  - 在 `GameMessageDelivery.sendWorldStatus(Session clientSession)`（`L222-237`）中，若已挂载 `shutdownCoordinator`，优先发送 `shutdownCoordinator.currentWorldInfoPacket()`，否则回退原 `WorldStatusPush.buildBody(...)`：

```java
void sendWorldStatus(Session clientSession) {
  ShutdownCountdownCoordinator coordinator = context.shutdownCoordinator();
  if (coordinator != null) {
    Packet dynamicPacket = coordinator.currentWorldInfoPacket();
    this.sendPacket(clientSession, dynamicPacket);
    return;
  }
  // 回退存量静态单播逻辑 (L223-236)
}
```

### 2.3 HTTP 管理端接口 (`/api/gm`) 权限与路由接线
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/admin/AdminControlPlane.java:L546-551`（复用现有 `/api/gm` POST 入口与审计落库，无需新增裸露路由）
  - `server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java:L243-286`
- **权限要求**：
  - 停服倒计时属于高危操作，**强制限制为 `AdminAuth.Role.SUPER_ADMIN`**（与 `edit_character`、`backup`、`rollback` 保持一致；非 `SUPER_ADMIN` 记录 `recordSecurityDenial(..., 403)` 并抛出 `AdminAuth.Denied(403)`）。
- **推荐 `LiveGmOperator.execute` 分支（`L251-285`）**：

```java
case "shutdown_schedule", "shutdown_extend", "shutdown_cancel", "shutdown_status" -> {
  if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
    recordSecurityDenial(user.address(), user.user(), user.role(), action, 403);
    throw new AdminAuth.Denied(403);
  }
  yield handleShutdownAction(user, action, args);
}
```

其中 `handleShutdownAction` 映射：
- `shutdown_schedule`：解析 `duration_sec`（默认 `600`）、`reason`，调用 `shutdownCoordinator.scheduleShutdown(durationSec, reason, user.user())`。
- `shutdown_extend`：解析 `remaining_sec`、`reason`，调用 `shutdownCoordinator.extendShutdown(remainingSec, reason, user.user())`。
- `shutdown_cancel`：解析 `reason`，调用 `shutdownCoordinator.cancelShutdown(reason, user.user())`。
- `shutdown_status`：返回 `shutdownCoordinator.snapshot()` 序列化视图。

### 2.4 游戏内 `/gm` 命令接线
- **目标文件**：`server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java:L575-605`
- **权限要求**：
  - 在 `executeInGameCommand`（`L591-605`）中，仅允许 `role == AdminAuth.Role.SUPER_ADMIN`（或显式授权的高级 GM 角色）执行 `/gm shutdown` 子命令；普通 GM/VIEWER 调用记录 `recordDeniedGmAttempt` 并返回 `access_denied`。
- **推荐子命令语法（`L597-604` switch 新增分支）**：
  - `/gm shutdown <seconds> [reason]` -> `scheduleShutdown(seconds, reason, account)`
  - `/gm shutdown extend <seconds> [reason]` -> `extendShutdown(seconds, reason, account)`
  - `/gm shutdown cancel [reason]` -> `cancelShutdown(reason, account)`
  - `/gm shutdown status` -> `snapshot()`

---

## 3. 次日真实客户端联调核验清单

以下两项在服务端静态源码中无客户端硬编码定义，次日接通真实客户端时需逐项核验（均已在 `ShutdownCountdownCoordinator.Config` 中参数化，无需改代码即可调整）：

1. **`0xAD41` (`SessionSystem::SetShutDownInfo`, 客户端 `OnPacket` `0x00c5c5b0`)**：
   - 验证 `Shutdown=1, KickTime=600` 是否弹出/刷新系统停服倒计时条。
   - 验证 `Shutdown=0, KickTime=0` 是否立即关闭倒计时条且不误踢玩家。
   - 若客户端要求其他非零标志值（如 `2`），仅需调整 `Config.activeShutdownFlag`。
2. **`0xFF6D` (`SessionSystem::WorldInfo`, 客户端 `OnPacket` `0x00c69280`)**：
   - 验证 `WorldStatus="MAINTENANCE"` 与 `PlayerCreateDisabled=true` 在选服界面是否展示维护态并禁用创角按钮。
   - 若客户端选服文案映射为 `"CLOSE"` / `"INSPECTION"` / `"CHECK"`，仅需调整 `Config.maintenanceWorldStatus`。
   - 验证取消倒计时后重推 `"COMFORTABLE"` 与 `PlayerCreateDisabled=false` 客户端能实时恢复。

---

## 4. 回滚策略

1. **接线前**：直接删除以下 4 个新增文件即可 100% 恢复基线，零存量影响：
   - `server-source/src/main/java/org/jfzr/expansion/l019/WorldStatusBroadcastEncoder.java`
   - `server-source/src/main/java/org/jfzr/expansion/l019/ShutdownCountdownCoordinator.java`
   - `server-source/src/test/java/org/jfzr/expansion/L019ShutdownCountdownTest.java`
   - `docs/expansion_wiring/L019_wiring.md`
2. **接线后**：在 `ServerListenerRun` 将 `shutdownCoordinator` 置空或移除上述 4 处调用，`GameMessageDelivery.sendWorldStatus` 自动回退至原 `WorldStatusPush.buildBody`，`AdminControlPlane`/`LiveGmOperator` 恢复原路由表，不影响存量单播与 `STOP` 停机流程。
