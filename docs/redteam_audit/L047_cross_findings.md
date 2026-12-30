# L047 Cross-Module Integration Findings: `SceneTransitionGate` 最小接线清单

> **边界说明**：本清单仅记录跨模块接线点与调用顺序，不直接修改 `Session.java`、`GameHandler.java`、`StageLifecycleRouter.java`、`StageLoadRouter.java`、`SessionGatewayRouter.java` 与 `RoleIdentityFrames.java`。待并发整合窗口按以下最小补丁合入。

## 1. `GameHandler.java`（统一入口快照、分发前闸门与断线清理）

1. **字段持有**：
   - 在 `GameHandler` 中持有 `final SceneTransitionGate transitionGate = SceneTransitionGate.DEFAULT;`（或实例级 `new SceneTransitionGate()`）。
2. **`onPacket(Session clientSession, Packet packet)`（约 L132-L162）**：
   - 在 `clientSession.isRevoked()` 校验通过后、进入 `handlePacket(...)` 前捕获入站时刻纪元令牌：
     `SceneTransitionGate.SceneEpochToken token = this.transitionGate.snapshotToken(clientSession);`
   - 若 `!token.isValid()`（空会话或已撤销），直接关闭通道并返回（Fail-Closed）。
3. **`dispatchTarget(Session session, Packet packet, Target<GameHandler> target, boolean solo)`（约 L519-L547）**：
   - 在 `session.gate() != null && session.gate().isOpen() && !target.allowDuringLoading()` 位置，升级为调用 `transitionGate.validateInFlight(session, token.epoch(), ScenePolicy.of(op, target.requiresCharacter(), target.allowDuringLoading()))`。
   - 任何返回 `!decision.allowed()` 的请求按 `decision.reason()`（`STALE_SCENE_EPOCH` / `TRANSITION_IN_PROGRESS` / `CHARACTER_REQUIRED` / `SESSION_REVOKED`）记审丢弃，不再调用 `target.action().run(...)`。
   - 保留 `OpcodeCatalog.isAllowedDuringLoading` 定义的 14 条原版读条控制包放行行为。
4. **`onDisconnect(Session session)`（约 L683-L703）**：
   - 在断开清理结束时调用 `this.transitionGate.clearSession(session);` 确定性释放槽位（同时由 `WeakHashMap` 兜底防止异常路径泄漏）。

## 2. `StageLifecycleRouter.java`（进城 / 切本 / 退本状态跃迁锁）

1. **`onStageEnter(GameHandler game, Session clientSession, Packet packet)`（约 L606-L648）**：
   - 在通过 `rejectIfAlreadyEntered` 校验、确定 `entryRoute` 后，调用：
     `game.transitionGate.beginTransition(clientSession, entryRoute.village() ? ScenePhase.VILLAGE : ScenePhase.DUNGEON);`
2. **`onStageEnterMid` / `prepareStageEntryInTxn` / `deliverCommittedEntry`（约 L179-L321）**：
   - 在 `ENTRY_IN_PROGRESS.add(clientSession)` 成功后调用：
     `game.transitionGate.beginTransition(clientSession, targetVillage ? ScenePhase.VILLAGE : ScenePhase.DUNGEON);`
   - 若授权失败或事务回滚（`finally` 中 `!entered`），调用 `game.transitionGate.commitTransition(clientSession)` 恢复为当前实际场景指纹对应的阶段并递增纪元，防止锁死。
3. **`onReturnVillage(GameHandler game, Session clientSession, Packet packet)`（约 L357-L387）**：
   - 在 `TownServiceRouter.onReturnVillage(...)` 前调用 `game.transitionGate.beginTransition(clientSession, ScenePhase.RETURN_VILLAGE);` 立即作废所有在途副本结算/拾取包。
   - 在 `clearEntryInProgress(clientSession)` 后、若未开启新读条窗口则提交 `commitTransition(clientSession, ScenePhase.VILLAGE)`；若已开启读条窗口则交由 `StageLoadRouter.onStageLoadRequest` 关窗时提交。

## 3. `StageLoadRouter.java`（读条完成提交新纪元）

1. **`onStageLoadRequest(GameHandler game, Session clientSession, Packet packet)`（约 L66-L105）**：
   - 在 `clientSession.gate().close(...)` 之后、`clearEntryInProgress(clientSession)` 完成场景就绪发布时，调用：
     `game.transitionGate.commitTransition(clientSession, clientSession.villageEntry() ? ScenePhase.VILLAGE : ScenePhase.DUNGEON);`
   - 确保读条完成瞬间所有滞留在途的旧纪元包全部失效。

## 4. `SessionGatewayRouter.java`（登录 / 选角 / 换角 / 登出跃迁与清理）

1. **`onSwitchChannel`（约 L96-L113）**：
   - 频道移交完成时调用 `game.transitionGate.commitTransition(clientSession, ScenePhase.CHARACTER_SELECT);`。
2. **`onListPlayers` / `unbindActiveCharacter`（约 L161-L169, L387-L395）**：
   - 卸载当前角色返回选角大厅时调用 `game.transitionGate.beginTransition(clientSession, ScenePhase.CHARACTER_SELECT)` 与 `commitTransition(clientSession, ScenePhase.CHARACTER_SELECT)`，立即递增纪元作废旧角色所有在途包。
3. **`onLogOff` / `onDisconnect`（约 L61-L79, L424-L428）**：
   - 登出与断线路径调用 `game.transitionGate.evict(clientSession);`。

## 5. `RoleIdentityFrames.java`（`0x1DD9` 身份帧序号与纪元协同校验）

1. **`buildIdentityBody(...)`（约 L104）**：
   - 现有 `SceneOwnership.matches(scene.actorSerial(), body)` 可平滑升级为：
     `SceneOwnership.verifyWithEpoch(game.transitionGate, clientSession, scene.actorSerial(), body, token.epoch(), ScenePolicy.forOpcode(OpcodeCatalog.F_CREATE_PLAYER_ACTOR, true))`
   - 在验证 `0x1DD9` 载荷偏移 4 处 32 位 `actorSerial` 的同时，确保身份帧发布未落入已过期纪元或已撤销会话。
