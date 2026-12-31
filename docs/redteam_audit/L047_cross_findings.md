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

---

<!-- PR #1112 -->

# L047 跨模块接入审计记录：GameHandler.dispatchTarget() 场景归属防火墙接线建议

## 1. 背景与写锁边界说明

在 L047 独占写锁下，本批次仅修改 `org/jfzr/gateway/SceneOwnership.java` 与 `org/jfzr/gateway/UnifiedOpcodeDispatcher.java`，构建了全阶段场景生命周期模型（`ScenePhase`）、零分配位掩码策略矩阵（`ScenePolicy`）、只读 `Session` 阶段推导（`resolvePhase`）以及 727 条活跃路由 100% 覆盖的默认拒绝优先映射表。

`server-source/src/main/java/org/jfzr/handler/GameHandler.java` 位于 L047 写锁边界之外，因此本批次**严禁直接修改 `GameHandler.java`**，将主分派链路的一行接线方案记录于本文档，供跨模块整合阶段合入。

## 2. 建议接线位置

目标文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`  
目标方法：`GameHandler.dispatchTarget(Session session, Packet packet, Target<GameHandler> target, boolean solo)`（基线提交 `7762519c` 第 519–558 行）。

当前逻辑在第 534–546 行依次执行了：
1. 会话非空、未撤销、活跃账号拥有者校验；
2. `target.requiresCharacter() && session.characterId() <= 0` 选角前拦截；
3. `session.gate() != null && session.gate().isOpen() && !target.allowDuringLoading()` LoadingGate 拦截；
4. 随后直接进入 `TownServiceRouter.notePosition` / `SessionPreparation.prepareSession` / `target.action().run(...)`，缺少场景归属策略校验。

## 3. 建议补丁（跨模块整合阶段合入）

在 `GameHandler.dispatchTarget()` 第 546 行（LoadingGate 校验之后、`try` 执行业务之前）插入：

```java
    if (!org.jfzr.gateway.SceneOwnership.allows(session, target)) {
      recordScenePolicyBlocked(session, packet, target);
      return;
    }
```

配套限频脱敏审计方法（复用既有 `OpcodeRateLimiter` 与 `AUDIT_LOG_WINDOW_MS`，避免日志洪泛且不打印敏感载荷）：

```java
  private final AtomicLong scenePolicyBlockedHits = new AtomicLong();
  private final OpcodeRateLimiter scenePolicyLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);

  long scenePolicyBlockedHits() {
    return this.scenePolicyBlockedHits.get();
  }

  private void recordScenePolicyBlocked(
      Session session, Packet packet, Target<GameHandler> target) {
    long hits = this.scenePolicyBlockedHits.incrementAndGet();
    if (this.scenePolicyLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      var phase = org.jfzr.gateway.SceneOwnership.resolvePhase(session);
      log.warn(
          "[Game] blocked cross-scene packet route={} op={} phase={} policy={} session={} charId={} hits={}",
          target.name(),
          packet.opcodeHex(),
          phase,
          target.scenePolicy(),
          sessionId(session),
          session == null ? -1 : session.characterId(),
          hits);
    }
  }
```

## 4. 性能与原版机制兼容性核对

- **零分配快速路径**：正常放行路径仅调用 `SceneOwnership.allows(session, target)`，内部全为只读字段访问与位掩码运算，不产生任何堆分配；仅在被拒包且通过 `OpcodeRateLimiter` 窗口时记录脱敏告警日志。
- **原版机制保留**：
  - `OP_SWITCH_CHANNEL` 在 `GameHandler.onPacket()` 第 138–151 行先完成 `claimSwitch` 绑定账号后再进入 `dispatchTarget()`，此时 `resolvePhase` 判定为 `LOBBY`，与 `LOADING_ALLOWED` 策略兼容；
  - `0x80EA`、`0x7593` 及 6 条选角前二次密码 `binary` 路由策略为 `ANY_AUTHENTICATED`，选角大厅与游戏内均可正常放行；
  - `OpcodeCatalog.isAllowedDuringLoading` 14 条切图读条白名单路由策略为 `LOADING_ALLOWED`，切图期间不误杀；
  - 邮件（`character.mail`）、仓库（`character.bank`）、交易/分解/强化订单（`economy.order`）在城镇（`TOWN`）正常放行，在选角大厅/副本/Loading 期间 100% 拦截；
  - 副本战斗（`combat.*`）、结算（`stage.clear`/`stage.reward`）、切区（`stage.sector`）与拾取（`inventory.pickup`）在副本（`DUNGEON`）正常放行，在城镇/大厅/Loading 期间 100% 拦截。

## 5. 整合阶段验证清单

1. `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 退出码 0；
2. `org.jfzr.handler.ZenithDispatchRegression` 全量 65536 × 4 模式与 `allocated=0` 断言通过；
3. `ZenithIdentityRegression` 30 项断言通过；
4. `org.jfzr.zenith.L047SceneSmugglingMatrixTest` 全矩阵通过；
5. 新增/复跑 `GameHandler.dispatchTarget()` 实机跨场景拒包单测，验证 `scenePolicyBlockedHits()` 递增且目标 `Action` 未被调用。

---

# L047 补充记录：123 条 P12 binary 策略细化与 RequestGroup 场景裁决统一

## 1. 网关层已焊死的策略闭环（不改动跨模块共享类）

- **`SceneOwnership.defaultPolicyForOpcode(...)` + `UnifiedOpcodeDispatcher.Builder.freeze()`**：在冻结期对 `"binary"` 路由只读查询 `P12BinaryWireCodec.route(opcode)`，将 39 条 Wave-1 战斗路由固化为 `DUNGEON_ONLY`、84 条 Wave-2 城镇经济路由（`BankSystem`、`BettingSystem`、`CashExchangeSystem`、`CashShopSystem`、`ItemTransformSystem`、`LuckyNumbersSystem`、`ShopSystem`）固化为 `TOWN_ONLY`，其余 342 条共享与 6 条选角前二次密码（`ANY_AUTHENTICATED`）路由保持原策略；运行时 65536 槽位仍为 O(1) 零分配查询。
- **`RequestGroup` 统一裁决**：将 `character.mail` 收紧为 `TOWN_ONLY`（与 `SceneOwnership` 一致）；`RequestGroup.ScenePolicy.allows(Session)` 改为委托 `SceneOwnership.resolvePhase(session)`，消除 `PRE_AUTH`/`LOBBY` 被误判为 `DUNGEON_ONLY` 的缺陷；`Compatibility.passesSecurityGates()` 新增空账号拦截（审计原因 `account_required`），阻断 `PRE_AUTH` 绕过 `0x80EA`。

## 2. 上游 `GameHandler.dispatchTarget()` 接入状态提醒

- 当前 `GameHandler.dispatchTarget()` 仍调用 `OpcodeCatalog.scenePolicyFor()`，尚未接入 `SceneOwnership.allows(session, target)`；待跨模块整合窗口按上文第 3 节建议补丁合入后，上述 123 条冻结期固化的 P12 binary 策略即可在主分发链路上零分配生效，且与 `OpcodeCatalog.scenePolicyForP12Binary()` 100% 保持一致。

