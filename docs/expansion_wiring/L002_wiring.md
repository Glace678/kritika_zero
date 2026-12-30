# L002 只读观战闭环、写隔离闸门与断线清理 — 次日最小挂载指南

本模块严格位于独占包 `org.jfzr.expansion.l002`，当前阶段未修改任何存量共享 `.java` 文件。次日合入共享主干时，仅需以下最小挂载点即可完成全链路接线。

## 1. 路由注册（收口 9 条 `DevEnvSystem` 上行路由）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中（`bindPhaseCEAndCombatRoutes(index)` 之后）追加一行：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index, h -> h.ctx);
```

或先在 `GameHandler` 构造器中绑定上下文后直接调用单参重载：

```java
// GameHandler(GameContext inputCtx, SqliteWriteBatchEngine lane)
org.jfzr.expansion.l002.DevEnvGuardRouter.bindContext(this, inputCtx);

// GameHandler.buildRoutes()
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index);
```

纳入收口的 9 条 `DevEnvSystem` 路由：
- `0x55C3` (`21955`): `ToServer::DevEnvSystem::RequestWatchMode`（只读观战进入/退出闭环，回发 `0xE34F` 与真实线协议 `0x6B10` / `27408`）
- `0x0C98` (`3224`): `Cheat`
- `0x88D2` (`35026`): `CheatOptionList`
- `0xB0DA` (`45274`): `CheatCommandList`
- `0x084B` (`2123`): `UiMemoryProfile`
- `0x0BE1` (`3041`): `TotalMemoryProfile`
- `0x1659` (`5721`): `LuaAndSoundMemoryProfile`
- `0x1CDE` (`7390`): `FileBufferMemoryProfile`
- `0xC323` (`49955`): `CacheMemoryProfile`

## 2. 前置写隔离钩子（观战态 100% 拦截 8 类写操作）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `handlePacket(Session clientSession, Packet packet)` 分派前最顶部加入：

```java
if (!org.jfzr.expansion.l002.L002SpectatorWriteGuard.beforeDispatch(
    clientSession, packet, this.ctx == null ? null : this.ctx.database())) {
  return;
}
```

拦截范围覆盖全部 8 类写操作：
1. 攻击/命中/战斗上报（`0xA6B8`/`42680`、`0x04B1`、`0x2F74`、`0x493E`、`0x8FBC`、`0xBF6A`、`16108`、`2522`、`29041` 及 P12 战斗回报码）
2. 施法（`43422`、`0xFEDA`、`0xF8F0`、`0xF395`）
3. 拾取掉落（`0x825B`）
4. 开箱/礼包/奖励/道具与背包变更（`0xB11E`、`0x1B1D`、`0xBBC1`、`0x0C66`、`0xC89D`、`0xE4DA`）
5. 移动与 AOI 同步（`0x66DC`、`0xA8B2`、`0x1379`）
6. 传送门/切扇区/刷波/进图（`0x65D5`、`0x75AA`、`0xD753`、`0x59CB`、`0x8C56`、`0x82C2`、`26606`、`53775`）
7. 复活（`0xBF61`）
8. 通关与结算（`15295`）

## 3. 房间登记与频道绑定

1. **频道绑定**：在 `GameHandler.onPacket` 完成 `OP_SWITCH_CHANNEL` 后，绑定当前连接频道：
   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .bindSessionChannel(clientSession, currentChannelId);
   ```
2. **存活副本房登记**：在 `StageLifecycleRouter.onStageEnter` 成功进入非城镇副本后登记房主房间策略（含频道、私密标记、密码、允许观战开关）：
   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .registerHostRoom(clientSession, channelId, isSecret, roomPassword, allowWatch);
   ```

## 4. 全路径退出/断线/通关清理钩子（防内存泄漏与 NPE）

1. **连接断开与顶号踢旧**（`GameHandler.cleanupOnlineModesOnDisconnect(Session session)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onSessionDisconnect(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       session,
       this.ctx::sendPacket);
   ```
2. **退回选角 / 切换角色**（`SessionGatewayRouter.unbindActiveCharacter(GameHandler game, Session session)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onSessionDisconnect(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       session,
       game.ctx::sendPacket);
   ```
3. **副本通关结算**（`StageClearRewards.handle(GameHandler game, Session clientSession, Packet packet)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onHostStageClosed(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       clientSession,
       game.ctx::sendPacket);
   ```
4. **回城 / 切图**（`StageLifecycleRouter.onReturnVillage` 与 `CrossStageTransfer` 离房前）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onHostStageClosed(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       clientSession,
       game.ctx::sendPacket);
   ```

## 5. 验证入口

- 编译：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- 回归测试：`org.jfzr.expansion.L002WatchModeIsolationTest`
