# L007 统一接线清单（唯一权威版）

本清单以 `org.jfzr.expansion.l007.L007UnifiedWiringFacade`（实现 `AutoCloseable`）为唯一入口，已彻底收敛原 6 份分散接线说明中的编译错误、行号漂移、主城门禁绕过、线程泄漏与多组互斥冲突。

> **架构原则**：
> 1. 所有核心共享文件仅需 **1–2 行** 门面调用，零互斥、零变量重声明、一次编译通过。
> 2. 停机时通过 `AutoCloseable` 句柄统一关闭 `l007-betting-lifecycle` 与 `minigame-timeout-scheduler` 调度线程，杜绝线程泄漏。
> 3. 组队小游戏 `Event_Bind_EnhanceStone` 仅由主线 `PartyMiniGameService` 单源发奖，**禁止**叠加挂载 `L007TileRewardEscrow` 造成双发；`0x52B8` (`End`) 默认保持原生安全空数组模式。

---

## 权威 1–2 行接线总表

| 编号 | 目标文件与真实主线锚点 | 职责 | 接线代码（直接粘贴） |
| --- | --- | --- | --- |
| 1 | `Bootstrap.java:L333-348, L452-475` | 统一拉起竞猜调度与小游戏引导，停机自动释放全部线程 | `try (AutoCloseable l007 = L007UnifiedWiringFacade.installAll(gameContext, gameContext.database())) { ... }` |
| 2 | `P12WaveRouter.java:L159, L163`（L160 & L167 之后） | 在主城门禁之后统一路由 `0xC5DB` / `0x30A2` / `0xAB57` | `if (L007UnifiedWiringFacade.tryHandleWave2Betting(context, clientSession, packet)) { return true; }` |
| 3 | `P12MarketAudit.java:L395-413`（`inspectConservationInTx` L408-410） | 严格等式守恒巡检 + `system:betting` 遗留旁路扫描 | `var betSummary = L007UnifiedWiringFacade.runBettingAuditPatrol(conn); bettingChecked = betSummary.checked(); violations += betSummary.violations();` |
| 4 | `PartyRuntimeService.java:L120, L1184, L1296` | 退队/踢人释放锁后联动逃逸账本与前盾缓存清理 | `L007UnifiedWiringFacade.onPartyMemberRemoved(this.database, this, removed.charId, true/false);` |
| 5 | `PartyMiniGameService.java:L1318, L1925, L1988`（及 L894, L1165, L1502） | 小游戏入局/结算/超时/断线清理与逃逸读侧校验；`0x52B8` 维持原生安全模式 | `L007UnifiedWiringFacade.onMiniGameLifecycleEvent(...)` + `canClaimMiniGameReward(...)` |
| 6 | `RoleSelection.java:L295-308`（`sendSessionPreferenceRestoration` L307 之后，可选） | 角色选角登录推送 `0x00A7` (`OnNoticeBettingRewardStatus`) | `L007UnifiedWiringFacade.pushBettingRewardStatusOnLogin(prefDao, clientSession.characterId(), pkt -> StagePresentationFrames.sendCapturedPacket(game, clientSession, pkt));` |

---

## 1. 启动装配与停机回收（`Bootstrap.java`）

- **真实锚点**：
  - 核心服务装配：`server-source/src/main/java/org/jfzr/Bootstrap.java:L452-475`（`installCoreServices(GameContext gameContext)`）
  - 生命周期托管：`server-source/src/main/java/org/jfzr/Bootstrap.java:L333-348`（`run(...)` 的 `try (GameContext gameContext = ...)` 块）
- **为何不可丢弃句柄**：`L007UnifiedWiringFacade.installAll` 内部同时拉起 `L007BettingLifecycleEngine`（线程名 `l007-betting-lifecycle`）与 `L007PartyMiniGameBootstrap`（线程名 `minigame-timeout-scheduler`），且安全兼容启动期 `P12WaveRouter.batchEngineFor(db) == null`（自动降级为独立事务连接并延迟解析在线会话推送器）。必须在 `Bootstrap.run(...)` 中持有 `AutoCloseable` 句柄并在退出时关闭：

```java
// Bootstrap.java:L333-348 — 在 try (GameContext gameContext = contextFactory.apply(serverConfig)) 内包裹：
try (AutoCloseable l007Handle =
    org.jfzr.expansion.l007.L007UnifiedWiringFacade.installAll(
        gameContext, gameContext.database())) {
  installCoreServices(gameContext);
  // ... 原有 L335-343 逻辑不变 ...
}
```

---

## 2. Wave-2 竞猜路由与主城门禁（`P12WaveRouter.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java:L159, L163`
  - `L159`：`P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(opcode);`
  - `L160`：`if (isRedlineOpcode(opcode) || isDirectOwnedOverlap(opcode) || routeSchema == null) { return false; }`
  - `L163-167`：`if (!isSceneAllowed(routeSchema, clientSession)) { rejectWrongScene(...); return true; }`
- **接线动作（2 行，严格遵守主城门禁）**：
  1. `0x30A2`（下注）与 `0xAB57`（领奖/流局退款）在 `p12_wire_schemas.tsv` 中属于 Wave-2 `BettingSystem`，会正常通过 `L163` 的 `isSceneAllowed(routeSchema, clientSession)` 主城门禁；在 `L167` 之后插入统一路由：
  2. `0xC5DB`（`RequestActivatedBettingList`）当前未写入 `p12_wire_schemas.tsv`，`L159` 返回 `routeSchema == null`；在 `L160` 拆分 `routeSchema == null` 分支交由 `tryHandleWave2Betting` 处理，门面内部同样强制校验 `clientSession.villageEntry()` 主城门禁（与 `isSceneAllowed` 完全等价），杜绝副本/野外绕过。

```java
// P12WaveRouter.java:L160（替换原 || routeSchema == null）
if (isRedlineOpcode(opcode) || isDirectOwnedOverlap(opcode)) { return false; }
if (routeSchema == null) { return org.jfzr.expansion.l007.L007UnifiedWiringFacade.tryHandleWave2Betting(context, clientSession, packet); }

// P12WaveRouter.java:L167（紧跟 isSceneAllowed 主城门禁之后）
if (org.jfzr.expansion.l007.L007UnifiedWiringFacade.tryHandleWave2Betting(context, clientSession, packet)) { return true; }
```

> **冲突消除说明**：`0xC5DB`、`0x30A2` 与 `0xAB57` 已全部收口到 `tryHandleWave2Betting`，**无需**再修改 `P12EconomyService.handleBettingAndLucky`（避免原 PR #983 / #989 / #1000 三组路由争夺同一入口）。

---

## 3. 竞猜总账守恒巡检（`P12MarketAudit.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/feature/P12MarketAudit.java:L395-413`（私有事务内方法 `inspectConservationInTx(Connection conn)`，非外层包装方法 `runConservationPatrol`）
- **局部变量说明**：局部变量 `bettingChecked`（`L398`）与 `violations`（`L399`）均已声明，直接复用并赋值累加，**严禁重复声明类型**。
- **接线动作（替换 `L408-410`）**：

```java
// P12MarketAudit.java:L408-410（inspectConservationInTx 内）
var betSummary = org.jfzr.expansion.l007.L007UnifiedWiringFacade.runBettingAuditPatrol(conn);
bettingChecked = betSummary.checked();
violations += betSummary.violations();
```

该调用同时完成严格等式守恒校验与 `economy_double_entry_journal` 中遗留 `system:betting` 未授权退本旁路扫描，并将告警直接写入日志且把违例数正确累加至 `violations`。

---

## 4. 退队 / 踢人联动清理（`PartyRuntimeService.java`）

- **真实锚点**：
  - 构造器与 `Database` 来源：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java:L120-122`（`PartyRuntimeService(GameContext ctx)`）。`PartyRuntimeService` 与 `PartyState` 均无 `database()` 方法；接线时在 `PartyRuntimeService` 新增字段 `private final Database database;`（从 `ctx == null ? null : ctx.database()` 赋值，无 `GameContext` 的测试构造器置 `null`）。
  - 踢人释放锁后：`PartyRuntimeService.java:L1184`（`kick(...)` 内 `finishEnterWaiting(completed);` 之后），传入局部变量 `removed.charId` 与字面量 `true`。
  - 退队/断线释放锁后：`PartyRuntimeService.java:L1296`（`leaveInternal(...)` 内 `finishEnterWaiting(completed);` 之后），传入局部变量 `removed.charId` 与字面量 `false`。
- **接线动作（各 1 行，严禁在 `synchronized (state)` 锁内调用）**：

```java
// PartyRuntimeService.java:L1184（kick 方法 finishEnterWaiting(completed); 之后）
org.jfzr.expansion.l007.L007UnifiedWiringFacade.onPartyMemberRemoved(this.database, this, removed.charId, true);

// PartyRuntimeService.java:L1296（leaveInternal 方法 finishEnterWaiting(completed); 之后）
org.jfzr.expansion.l007.L007UnifiedWiringFacade.onPartyMemberRemoved(this.database, this, removed.charId, false);
```

该调用自动串联：① 重置 `L007ActionAntiCheatShield` 活跃房索引与限流桶；② 写入 `l007_pmg_escape_ledger`（若处于 `PLAYING`）并触发 2 人局留局保底结算。

---

## 5. 组队小游戏生命周期清理、逃逸读侧与 `0x52B8` 策略（`PartyMiniGameService.java`）

- **三处 `encodeEnd` 真实锚点**：
  1. `PartyMiniGameService.java:L1318`（`publishEndStage`，正常结算）
  2. `PartyMiniGameService.java:L1925`（`publishTimeoutSettledMatch`，超时自动结算）
  3. `PartyMiniGameService.java:L1988`（`publishPlayerRemoved`，提前关房 `END_TYPE_EARLY_CLOSE`）
- **`0x52B8` 默认保持原生安全空数组模式**：上述 3 处保持调用 `PartyMiniGameBroadcaster.encodeEnd(...)`（空数组安全包），**禁止**仅替换其中 1 处或强行注入未联调的扩展结构导致客户端解包错位。
- **防双发声明**：`L007PartyMiniGameBootstrap.install` 已绑定主线 `PartyMiniGameService.setTileRewardPushHook(...)` 与原生 `tryStageTileReward` 结算入包，**严禁**再额外调用 `L007TileRewardEscrow.stageTileRewardInConn` / `settleAndRedeemInConn`，避免双发 `Event_Bind_EnhanceStone`。
- **前盾缓存清理 + 逃逸读侧接线（各 1 行）**：

```java
// 1) PartyMiniGameService.java:L1171（OP_AUTO_MATCHING 进房成功后）
org.jfzr.expansion.l007.L007UnifiedWiringFacade.onMiniGameLifecycleEvent(dao.database(), org.jfzr.expansion.l007.L007UnifiedWiringFacade.MiniGameLifecycleEvent.MATCH_JOINED, matchedId, characterId, now);

// 2) PartyMiniGameService.java:L1318（publishEndStage）/ L1925（publishTimeoutSettledMatch）/ L1988（publishPlayerRemoved）
//    三处保持原生 PartyMiniGameBroadcaster.encodeEnd(...) 不变，同时清理前盾索引：
org.jfzr.expansion.l007.L007UnifiedWiringFacade.onMiniGameLifecycleEvent(null, org.jfzr.expansion.l007.L007UnifiedWiringFacade.MiniGameLifecycleEvent.MATCH_SETTLED, matchId, 0L, nowMillis()); // L1318 / L1925（L1988 使用 outcome.matchId() 与 MATCH_TIMEOUT_CLOSED）

// 3) PartyMiniGameService.java:L1502（onDisconnect 断线清理前盾 + 记录逃逸）
org.jfzr.expansion.l007.L007UnifiedWiringFacade.onMiniGameLifecycleEvent(dao.database(), org.jfzr.expansion.l007.L007UnifiedWiringFacade.MiniGameLifecycleEvent.PLAYER_DISCONNECTED, 0L, characterId, nowMillis());

// 4) PartyMiniGameService.java:L914（applyRewardCaps 事务内发奖前逃逸读侧守卫：追加至 eligible 条件）
&& org.jfzr.expansion.l007.L007UnifiedWiringFacade.canClaimMiniGameRewardInTx(conn, row.characterId(), nowMillis)
```

---

## 6. 选角登录推送 `0x00A7`（`RoleSelection.java`，可选）

- **真实锚点**：`server-source/src/main/java/org/jfzr/handler/RoleSelection.java:L295-308`（`sendSessionPreferenceRestoration(GameHandler game, Session clientSession)` 末尾 `L307` 之后）

```java
org.jfzr.expansion.l007.L007UnifiedWiringFacade.pushBettingRewardStatusOnLogin(
    prefDao, clientSession.characterId(),
    pkt -> StagePresentationFrames.sendCapturedPacket(game, clientSession, pkt));
```

---

## 7. 构建、验证与回滚

```bash
# 1. 全量编译（0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007

# 2. 门面启停、路由与巡检单测
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.L007UnifiedWiringFacadeTest

# 3. 既有 L007 全套安全与守恒回归
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.L007BettingLifecycleTest
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.l007.L007BettingCloseLockSecurityTest
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.l007.L007BettingConservationTest
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.l007.L007MiniGameAntiCheatTest
java -ea -Djfzr.p12.stockSync=true -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.l007.L007MiniGameModesAndSnapshotTest
```

- **回滚方式**：移除上述 1–2 行 `L007UnifiedWiringFacade.*` 调用即可 100% 恢复原版行为；`l007_*` 扩展表独立隔离，不影响任何存量表结构。
