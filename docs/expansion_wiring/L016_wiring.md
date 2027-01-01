# L016 单一权威门面引擎 — 次日无编译错误 2 行接线与回滚清单

> **基线核实版本**：`Glace678/kritika_zero@c76e293b7c4418ee9f28afb345869eede2877633`  
> **适用范围**：`org.jfzr.expansion.l016` 独立扩展包次日合并窗口一键挂载与紧急回滚。  
> **前置条件（生产放量红线）**：本清单消除全部接线编译阻断、跨包 `package-private` 可见性死锁与四套平行引擎冲突；**生产开启真实客户端流量前需同步完成 L016 协议线格式修复**（`0x43D1` 避免将 `warpGateId` 误编码进 `Result|i32`、`0xD67A` 协同放行 3 字节原生 trailer、以及 `0x2997 -> 0x31F1` 乱入闭环）。

---

## 1. 架构收敛结论（单一权威真相源）

| 能力域 | 唯一权威入口 / 真相源 | 已收口 / 退出生产路径的旧实现 |
| --- | --- | --- |
| 对外注册与运行期门面 | `org.jfzr.expansion.l016.L016ExpansionModule` | `L016SecretRoomRouter`（`@Deprecated(forRemoval = true)`，不再注册非原生扩展协议号） |
| 密室状态机与统一碰撞尺度 | `org.jfzr.expansion.l016.L016SecretRoomEngine`（`DEFAULT_PLAYER_HALF_EXTENT = (0.2, 0.35, 0.2)`，对齐 `L016SecretRoomBarrierRegistry.HULL` 与 `ServerPhysicsWorld.HULL`，支持 `-Djfzr.l016.playerHalfExtent=x,y,z` 覆写） | `L016SecretRoomCoordinator`、`L016SharedRoomState`、`L016PartyRoomBroadcaster`（均标注 `@Deprecated(forRemoval = true)`） |
| 独立 SQLite 幂等账本 | `org.jfzr.expansion.l016.L016ChestLootLedger`（`l016_secret_egg_claims`、`l016_chest_drop_items`） | `L016ChestLedgerStore`（独立表 `l016_secret_chest_ledger` 退出生产路径） |
| 跨包回调桥接 | `org.jfzr.expansion.l016.L016WiringCallbacks` + `L016ScriptedExpiryClearHook` | 移除旧版跨包直接引用包级类型的错误代码片段 |
| `0xD67A` 位置事件单轨入口 | `L016ExpansionModule.handleLocationCondition(...)`（先走穿墙门禁，密室压力板走服务端权威判定与风控，合法宽容事件单轨交由 `L016LocationEventDispatcher`） | 移除原清单中三套互相覆盖的 `0xD67A` 接线 |
| 拾取步进防瞬移与 `0x2997` | 主干 `org.jfzr.game.MonsterLootSync`（`L379-L397`、`L433-L456` 已内置 `consumePlayerStep` 令牌桶）；`0x2997` 保留由 `org.jfzr.feature.StageVisitRequests.handleIntrusionNpcPop`（`L439`）托管 | 彻底移除已失效的旧方法接线，禁止旁路覆写 `0x2997` |

- 全程不依赖默认关闭的 JVM 开关 `-Djfzr.p9.physics` 或 `-Djfzr.p9.enforceReports`。
- 零修改存量 SQLite 核心表（角色、背包、怪物掉落主表）。

---

## 2. 次日核心 2 行注册与回调绑定（`org.jfzr.handler.GameHandler`）

> 定位方式以“**目标类 + 方法签名 + 锚点语句**”为主，括号内为基线 `c76e293b7` 核实行号。

### 第 1 行：路由初始化期校验 L016 权威门面（静态方法 `GameHandler.buildRoutes`）

- **目标类**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`
- **方法签名**：`static UnifiedOpcodeDispatcher<GameHandler> buildRoutes()`（`c76e293b7:L604-L619`）
- **锚点语句**：紧接 `bindPhaseCEAndCombatRoutes(index);`（`L612`）之后插入 1 行：

```java
    bindPhaseCEAndCombatRoutes(index);
    org.jfzr.expansion.l016.L016ExpansionModule.register(index);
```

> 说明：`register(index)` 完成权威引擎与门禁就绪初始化，**绝不抢占**既有 `0xD67A` 或 `0x2997` 所有权，不会触发 `UnifiedOpcodeDispatcher` 重复注册冲突。

### 第 2 行：构造期绑定跨包开门回调（实例构造器 `GameHandler`）

- **目标类**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`
- **方法签名**：`public GameHandler(GameContext inputCtx, org.jfzr.admin.SqliteWriteBatchEngine lane)`（`c76e293b7:L129-L147`）
- **锚点语句**：紧接 `SocialRuntimeBridge.bind(this);`（`L146`）之后插入 1 行：

```java
    SocialRuntimeBridge.bind(this);
    org.jfzr.expansion.l016.L016WiringCallbacks.registerWarpGateOpener(
        (session, trigger) -> CombatActionRouter.sendWarpGateOpen(this, session, trigger));
```

> **可见性与静态上下文核对**：`GameHandler.buildRoutes()` 为 `static` 方法不可使用 `this`；将开门回调注册置于同属 `org.jfzr.handler` 包的 `GameHandler` 实例构造器内，既合法捕获 `this`，又合法调用同包 package-private 的 `CombatActionRouter.sendWarpGateOpen(GameHandler, Session, String)`（`CombatActionRouter.java:L644-L649`），零编译错误。

---

## 3. 运行期单轨挂载点（按需粘贴，零跨包可见性死锁）

### 挂载点 A：移动包前检（`GameHandler.dispatchTarget`，返回 `boolean`）

- **目标类**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`
- **方法签名**：`boolean dispatchTarget(Session session, Packet packet, Target<GameHandler> target, boolean solo)`（`c76e293b7:L899`）
- **锚点语句**：在 `if (target.preparation() != Preparation.IMMEDIATE`（`L947`，紧接 `TownServiceRouter.notePosition` 调用前）之前插入：

```java
      if (!org.jfzr.expansion.l016.L016ExpansionModule.preCheckMovementPacket(
          this.ctx.database(), session, packet)) {
        return true;
      }
```

> **返回值契约**：`dispatchTarget` 返回 `boolean`，拦截非法穿墙包时必须 `return true;`（表示该合法会话数据包已被路由层消费并短路 `TownServiceRouter.notePosition`，不触发外层未分发报错或断连）。

### 挂载点 B：`0xD67A` 位置事件单轨处理（`FeatureCommandRouter.onLocationConditionAchieve`）

- **目标类**：`server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java`
- **方法签名**：`static void onLocationConditionAchieve(GameHandler game, Session clientSession, Packet packet)`（`c76e293b7:L260-L264`，由 `bindProgression` `L67` 绑定 `OP_LOCATION_CONDITION`）
- **锚点语句**：在方法体内单轨委托至 `L016ExpansionModule`：

```java
  static void onLocationConditionAchieve(GameHandler game, Session clientSession, Packet packet) {
    org.jfzr.expansion.l016.L016ExpansionModule.handleLocationCondition(
        game.ctx, clientSession, packet);
  }
```

> **单轨语义**：`handleLocationCondition` 按固定顺序执行：① 前置穿墙/冷却/未解锁密室门禁；② 若 `EventId` 属于密室压力板规则，严格走服务端权威判定并记 FairPlay 风控（绝不信任盲发包开暗门）；③ 若为合法宽容位置事件，单轨交由 `L016LocationEventDispatcher` 处理并回发 `0x7BCD`。

### 挂载点 C：脚本对象到期补清场探针（`StageWaveRuntime.registerScripts`）

- **目标类**：`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java`
- **方法签名**：`public void registerScripts(Session owner, StageActionCatalog scripts, List<Packet> packets)`（`c76e293b7:L180-L190`）
- **锚点语句**：将 `L187` 原 `objects = new StageObjectTimeline(owner, scripts, () -> current(bound), () -> refresh(bound));` 替换为精确 2 行：

```java
    var expiryHook = org.jfzr.expansion.l016.L016WiringCallbacks.createScriptedExpiryHook(
        bound.stage(), bound.sector(), bound.entry(), owner,
        () -> blocksClear(owner, owner.stageRoom().combat().defeatedWaveNpcCounts(owner)),
        () -> owner.clearedSectors().contains(bound.stage() + "/" + bound.sector()),
        () -> current(bound) && owner.stageRoom().combat().sectorEntryGeneration() == bound.entry());
    objects = new StageObjectTimeline(owner, scripts, () -> current(bound),
        () -> { refresh(bound); expiryHook.onTimelineChanged(bound.stage(), bound.sector(), bound.entry()); });
```

> **可见性解耦说明**：package-private 的 `bound`（`StageWaveView.Binding`，`StageWaveView.java:L12-L25`）仅在 `org.jfzr.world.stage.StageWaveRuntime` 内部被 Lambda 闭包捕获，永不跨出 `org.jfzr.world.stage`；`StageWaveRuntime` 无需持有 `GameHandler` 字段，也不引用 `org.jfzr.handler.CombatActionRouter`。

### 可选配套点位（按需接入）

- **数据库只读目录绑定**：在 `GameHandler` 构造器拿到 `inputCtx.database()` 后可调用 `org.jfzr.expansion.l016.L016ExpansionModule.bindDatabaseCatalog(inputCtx.database());`。
- **清场 `pendingAlive` 阻断**：`StageSectorProgress.checkOrdinarySectorClear`（`StageSectorProgress.java:L246-L263`）在 `rememberClearedSector(session);`（`L258`）前可按需调用 `L016SectorClearGuard.allowOrdinaryClear(...)`。
- **传送门踏门/切区门距拦截**：`StageLifecycleRouter.register`（`StageLifecycleRouter.java:L166`、`L172`）可按需包装 `WarpGateGuardInterceptor`。

---

## 4. 线程模型与异常隔离契约

| 约束项 | 保证机制 |
| --- | --- |
| **Netty EventLoop 归属** | `L016WiringCallbacks.dispatchScriptedExpiryClear` 通过 `owner.stageRoom().runOnOwner(...)`（`StageRoom.java:L153`）将探针与发包投递至会话所属 EventLoop，切区或通道关闭后任务自动静默失效。 |
| **代次二次核验与单次开门** | `L016ScriptedExpiryClearHook` 通过 `AtomicReference<BindingSlot>` + `AtomicBoolean` 保证同代次阻塞解除仅触发 1 次；进入 EventLoop 后再次校验 `current(bound) && sectorEntryGeneration() == bound.entry()`，并仅当 `sendSectorClearProbe` 返回 `true` 时调用已注册开门回调。 |
| **未注册回调安全降级** | 若开门回调未注册或回滚后清空，`L016WiringCallbacks.openWarpGate` 安全降级为空操作，绝不抛出 `NullPointerException`。 |
| **门面异常边界隔离** | `L016ExpansionModule.preCheckMovementPacket` 与 `handleLocationCondition` 捕获并记录运行期异常，绝不向 Netty EventLoop 抛出未捕获异常。 |

---

## 5. 一键零残留回滚指引

1. 从 `GameHandler.java` 移除第 2 节中的 2 行注册代码（`L612` 后 `L016ExpansionModule.register(index);` 与 `L146` 后 `L016WiringCallbacks.registerWarpGateOpener(...)`），并撤回第 3 节已粘贴的运行期挂载点（`GameHandler.dispatchTarget`、`FeatureCommandRouter.onLocationConditionAchieve`、`StageWaveRuntime.registerScripts`）。
2. 重新构建 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 并重启服务即可瞬间恢复基线行为；`org.jfzr.expansion.l016` 未接线时零运行时副作用、零残留引用。
3. 如需清理 L016 独立账本表（零触碰任何存量角色、背包、怪物掉落表）：

```sql
DROP TABLE IF EXISTS l016_chest_drop_items;
DROP TABLE IF EXISTS l016_secret_egg_claims;
```

---

## 6. 次日合并门禁与验证命令

### 6.1 离线构建与 L016 契约/核心测试（合入本包前必跑）

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

mkdir -p /tmp/l016-test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l016-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L016WiringContractTest.java \
  server-source/src/test/java/org/jfzr/expansion/L016SecretRoomEngineTest.java \
  server-source/src/test/java/org/jfzr/expansion/L016RedTeamSecurityTest.java \
  server-source/src/test/java/org/jfzr/expansion/L016ScriptedExpiryClearHookTest.java \
  server-source/src/test/java/org/jfzr/expansion/L016WallclipGatekeeperTest.java

for cls in \
  org.jfzr.expansion.L016WiringContractTest \
  org.jfzr.expansion.L016SecretRoomEngineTest \
  org.jfzr.expansion.L016RedTeamSecurityTest \
  org.jfzr.expansion.L016ScriptedExpiryClearHookTest \
  org.jfzr.expansion.L016WallclipGatekeeperTest; do
  LC_ALL=C.UTF-8 java -ea -Xmx512m \
    -cp "/tmp/l016-test-classes:server-source/build/server.jar:app/lib/*" "$cls"
done
```

### 6.2 次日粘贴挂载后的主干合流门禁（合并执行方必跑）

次日合并窗口在共享 `.java` 文件完成挂载后，必须立即执行全量构建及既有主干回归套件，全部通过方可放量：
- `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- `StageWaveRegression`
- `StageWaveOwnerLaneRegression`
- `ZenithDispatchRegression`
- `PhysicsAuthorityRegressionTest`
- 并在挂载正式版外部 `Resource/` 的预发布环境复核 `DEFAULT_PLAYER_HALF_EXTENT`（`0.2, 0.35, 0.2`）在真实地图碰撞体上的最终阈值。
