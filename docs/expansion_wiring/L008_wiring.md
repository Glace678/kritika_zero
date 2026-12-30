# L008 断线延迟保护、贡献快照恢复与 0xFA8B 全员同步次日接线清单

## 1. 模块位置与隔离边界

- 断线保护与 0x555D 重连闭环：`server-source/src/main/java/org/jfzr/expansion/l008/L008DisconnectDelayManager.java`
- 失败重开清零与超时单一口径对账器：`server-source/src/main/java/org/jfzr/expansion/l008/L008DelayReconciler.java`
- 独立旁路表：`l008_raid_delay_session`（不修改任何存量表结构，不改动存量共享 `.java` 文件）
- 与 `L008TimeoutAndVoteCoordinator` 共享统一宽限期 `DEFAULT_GRACE_MS = 180_000L` ms 与 `is_delayed = 1` 判定口径。

## 2. 次日 2 行核心接线

### 2.1 断线钩子替换（`GameHandler.cleanupOnlineModesOnDisconnect`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L715`：

```java
// 原实现：
// runDisconnectCleanup("raid", characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));

// 次日接线：IN_PROGRESS 团本由 L008DisconnectDelayManager 接管并广播 0xFA8B，其余状态回退存量逻辑
runDisconnectCleanup("raid", characterId, () -> {
  if (!L008DisconnectDelayManager.onDisconnect(dao, characterId, "")) {
    RaidInstanceService.onDisconnect(dao, characterId);
  }
});
```

### 2.2 `OP_AUTO_JOIN_DELAY (0x555D)` 接管路由注册（`GameHandler.buildRoutes`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 中 `buildRoutes()` / `bindPhaseCEAndCombatRoutes(index)`：

```java
index.game(
    "raid.l008.autoJoinDelay",
    (h, s, p) -> {
      var lane = h.endgameLane != null
          ? h.endgameLane
          : P12WaveRouter.batchEngineFor(h.ctx.database());
      P12WaveStateDao dao = new P12WaveStateDao(h.ctx.database(), lane);
      Map<String, Object> overrides = new LinkedHashMap<>();
      L008DisconnectDelayManager.handleAutoJoinDelay(dao, s.characterId(), s, overrides);
      Packet reply = P12BinaryWireCodec.encodeReply(
          P12BinaryWireCodec.route(RaidInstanceService.OP_AUTO_JOIN_DELAY), overrides);
      h.ctx.sendPacket(s, reply);
    },
    RaidInstanceService.OP_AUTO_JOIN_DELAY);
```

### 2.3 启动期监听器与会话登记（推荐配套）

- 服务端启动初始化 `P12WaveStateDao` 后挂载失败/重开对账监听器：
  ```java
  L008DelayReconciler.installEventListener(dao);
  ```
- 玩家进入或操作团本会话时登记活跃连接（以便事务外异步广播 `0xFA8B` 与 `0x0432`）：
  ```java
  L008DisconnectDelayManager.registerSession(session.characterId(), session);
  ```
- 超时清理路由统一委托至 `L008DelayReconciler.evictExpiredDelayedMembers(dao, raidSerial, nowMs, L008DisconnectDelayManager.DEFAULT_GRACE_MS)`。

## 3. 瞬时回退开关（Zero-Migration Rollback）

- JVM 启动参数设置：
  ```text
  -Djfzr.l008.delay.enabled=false
  ```
- 行为说明：关闭开关后 `L008DisconnectDelayManager.onDisconnect` 直接返回 `false`，立即回退至存量 `RaidInstanceService.onDisconnect`；独立旁路表 `l008_raid_delay_session` 无外键侵入，无需数据迁移或表结构回滚。

## 4. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CLASSPATH="server-source/build/server.jar:$(ls app/lib/*.jar | tr '\n' ':')"
javac --release 21 -encoding UTF-8 -cp "$CLASSPATH" -d server-source/build/l008-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L008DisconnectDelayRejoinTest.java
java -cp "server-source/build/l008-test-classes:$CLASSPATH" \
  org.jfzr.expansion.L008DisconnectDelayRejoinTest
```
