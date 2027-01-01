# L016 密室门禁状态机与穿墙拦截 — 次日总路由一键接线清单

## 1. 概述与设计原则

本模块位于独立包 `org.jfzr.expansion.l016`，严格遵守零冲突硬文件锁，不修改任何存量共享 `.java` 文件，也不依赖 `-Djfzr.p9.physics` 或 `-Djfzr.p9.enforceReports` 系统开关。

- `L016SecretRoomBarrierRegistry` & `L016StageBarrierLoader`：不可变只读六面封闭密室空间与障碍物注册表（自动补齐顶底封盖与 `HULL = new Vec(0.2, 0.35, 0.2)` 胶囊体膨胀判定），支持从外部只读屏障配置文件（`-Djfzr.l016.barrierConfig`）与 `UniversalStageCatalog` 只读关卡元数据数据驱动加载，并通过 `StagePortals.spawn` 解析权威出生点。
- `L016WallclipGatekeeper`：按 `(runKey, sessionId)` 隔离的零信任冷启动门禁与穿墙拦截核心守卫（边界检查 → 单调时钟冷却窗 → 冷启动权威锚点/出生点扫掠或单步位移 + `SweptColliderCCD.first` 连续扫描 → 未解锁密室点包含兜底），违规时保持锚点不变、进入冷却惩罚窗并按单调时钟节流调用 `FairPlayReportBridge.recordGeometryViolation`；状态表与解锁表均受有界容量与单调时钟 TTL 惰性淘汰保护。
- `L016MovementAndLocationGate`：面向总路由的统一前置门面，全条目严审 `0x1E82` 及全部三类移动上行，屏障扇区内空解码/serial 异常/运行时异常默认 Fail-Closed，所有异常在门面边界隔离，绝不向 Netty EventLoop 抛出未捕获异常。
- `L016AuthoritativeTransitionBridge`：进扇区、切区、权威传送/复活与断线清理的一站式联动桥接（**强前置必接项**）。

---

## 2. 次日合入总路由唯一推荐接线顺序（零冲突去重）

> **统一执行顺序（严禁颠倒）**：
> 1. **进扇区 / 切区 / 复活（强前置必接）**：调用 `L016AuthoritativeTransitionBridge.shared().onSectorTransition(...)` 或 `onAuthoritativeWarp(...)`，同步刷新 `L016MovementAndLocationGate`、`L016AuthoritativePositionGate` 与 `VillagePositionStream` 的权威出生点锚点。
> 2. **移动上行前置门控（`0xA8B2` / `0x66DC` / `0x1379` / `0x1E82`）**：在 `GameHandler.dispatchTarget`（`L947`）调用 `TownServiceRouter.notePosition` 之前执行 `L016MovementAndLocationGate.preCheckPacket(...)`，拒收时直接 `return true;` 短路该包（保持连接活跃、不触发断线）。
> 3. **AOI 移动流与权威坐标门控（`0xA8B2` / `0x66DC` / `0x1379`）**：在 `GameHandler.checkAndDispatchAoiMovement`（`L737-L743`）统一经由 `L016AuthoritativePositionGate.shared().dispatchAndCommit(...)` 先执行令牌桶预检、再投递 `VillagePositionStream.onMovementUplink`，拒收时同步调用 `VillagePositionStream.syncAuthoritativePosition` 回滚。
> 4. **位置条件触发门控（`0xD67A`）**：在 `FeatureCommandRouter.onLocationConditionAchieve`（`L260`）入口执行 `L016MovementAndLocationGate.allowLocationTrigger(...)`，未解锁密室或处于冷却窗时直接 `return;` 阻断。
> 5. **断线 / 换角 / 副本结束清理（强前置必接）**：在 `GameHandler.onDisconnect`（`L1287`）调用 `L016AuthoritativeTransitionBridge.shared().onSessionDisconnect(session)`，副本结束时调用 `onRunEnded(runKey)`。

### 位置 1：`GameHandler.java:L947`（`dispatchTarget` 方法 `L899`，`TownServiceRouter.notePosition` `L950` 调用之前）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `boolean dispatchTarget(...)` 方法中，第 947 行 `if (target.preparation() != Preparation.IMMEDIATE` 之前插入（注意 `dispatchTarget` 返回类型为 `boolean`，必须 `return true;` 而非 `return;`）：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.preCheckPacket(this.ctx.database(), session, packet)) {
  return true;
}
```

**作用**：在 `0xA8B2`/`0x66DC`/`0x1379`/`0x1E82` 移动类数据包进入 `TownServiceRouter.notePosition`（`L950`）之前优先执行 L016 冷启动锚点核验、`0x1E82` 全条目严审与六面封闭 `SweptColliderCCD` 穿墙扫描，根除 TOCTOU 倒挂。非移动包、城镇会话及未注册密室的普通扇区直接快速放行（零行为变化）。

### 位置 2：`FeatureCommandRouter.java:L260`（`onLocationConditionAchieve` 入口，路由注册位于 `L67`）

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `onLocationConditionAchieve`（`0xD67A`，第 260 行）方法第一行插入：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.allowLocationTrigger(game.ctx.database(), clientSession, packet)) {
  return;
}
```

**作用**：对 `0xD67A` 独立核验当前锚点、密室前置解锁状态与单调时钟违规冷却窗，彻底封堵未解锁密室的抢跑触发。

---

## 3. 公开方法签名速查与强前置必接生命周期

### `org.jfzr.expansion.l016.L016MovementAndLocationGate`

```java
// 静态总路由接线入口（默认实例）
public static boolean preCheckPacket(Database db, Session session, Packet packet);
public static boolean allowLocationTrigger(Database db, Session session, Packet packet);
public static L016MovementAndLocationGate defaultGate();
public static void installDefaultRegistry(L016SecretRoomBarrierRegistry registry);
public static void installDefaultRegistry(
    L016SecretRoomBarrierRegistry registry,
    L016WallclipGatekeeper.SpawnAnchorResolver spawnResolver);

// 实例门面方法
public boolean preCheckMovement(Database db, Session session, float[] pos, long nowMs);
public boolean allowLocationEvent(Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs);
public void markPrerequisiteUnlocked(String runKey, String prerequisiteKey);
public void syncAuthorizedAnchor(Session session, String stageId, String sectorId, float[] spawnPos, long nowMs);
public void clearSession(Session session);
public void clearRun(String runKey);
```

### 强前置必接项（冷启动零信任必须配套接线）

> **重要**：由于 L016 已启用冷启动零信任（无权威锚点且无出生点回调时直接拒绝首包并返回 `DENY_UNANCHORED_COLD_START` / `PICKUP_NO_AUTHORITATIVE_BASELINE`），以下过渡桥接调用属于**强前置必接项**（非可选扩展）：

1. **启动期数据驱动加载真实副本屏障与出生点解析器**：
   ```java
   var registry = org.jfzr.expansion.l016.L016StageBarrierLoader.loadCombined(
       barrierConfigPath, stageCatalog, true);
   var spawnResolver = org.jfzr.expansion.l016.L016StageBarrierLoader.spawnResolverFromCatalog(stageCatalog);
   org.jfzr.expansion.l016.L016MovementAndLocationGate.installDefaultRegistry(registry, spawnResolver);
   ```
2. **进扇区 / 切区 / 复活传送时（必须调用）**：
   ```java
   org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared()
       .onSectorTransition(session, villagePositions, stageId, sectorId, spawnPos, System.currentTimeMillis());
   // 或权威传送 / 复活：
   org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared()
       .onAuthoritativeWarp(session, villagePositions, stageId, sectorId, warpPos, System.currentTimeMillis());
   ```
3. **机关解锁暗门 / 击破隐藏雕像时**：
   ```java
   org.jfzr.expansion.l016.L016MovementAndLocationGate.defaultGate()
       .markPrerequisiteUnlocked(session.dungeonRunId(), prerequisiteKey);
   ```
4. **会话断线 / 换角 / 副本结束清理时（必须调用）**：
   ```java
   org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared().onSessionDisconnect(session);
   // 副本结束时同步回收 runUnlockedKeys：
   org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared().onRunEnded(runKey);
   ```

---

## 4. 一键回滚指引

如需紧急回滚，**仅需移除上述接线调用**（`GameHandler.java:L947`、`GameHandler.java:L737-L743`、`FeatureCommandRouter.java:L260` 与过渡桥接点，并保持 `-Djfzr.l016.barrierConfig` 为空）并重新编译发布即可瞬间退回基线行为：
- 无需修改任何数据库表结构。
- 无需改动任何存量业务类或配置项。
- `org.jfzr.expansion.l016` 包内类无主动副作用，未接线时不会影响任何既有路由逻辑。

---

## 5. 验证命令

```bash
# 1. 编译主工程
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L016 红队单元测试（默认关闭 P9 开关）
mkdir -p /tmp/l016-test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l016-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L016WallclipGatekeeperTest.java
java -Djfzr.p9.enforceReports=false -Djfzr.p9.physics=false \
  -cp "/tmp/l016-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L016WallclipGatekeeperTest

# 3. 重跑既有物理权威回归
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l016-test-classes \
  server-source/src/test/java/PhysicsAuthorityRegressionTest.java
java -cp "/tmp/l016-test-classes:server-source/build/server.jar:app/lib/*" \
  PhysicsAuthorityRegressionTest
```

---

<!-- Merged from PR #882 -->

# L016 独立传送门距离拦截器与踏门节流缓存接线指南

## 1. 概述

本模块（`org.jfzr.expansion.l016`）在零修改存量共享 Java 文件的前提下提供：

1. `0x75AA`（踏门）前置权威坐标门距核验 + 内存节流缓存（吸收重复踏门，避免 Netty EventLoop 同步写 SQLite）。
2. `0xD753`（切区）前置权威坐标门距核验（及可选严格踏门先行开关）+ 切区成功后清理内存踏门缓存并同步调用 `FairPlayReportBridge.recordWarp`。
3. 拦截超距或非法请求时通过 `FairPlayReportBridge.checkProtocolMessage` 上报只读协议风控信号（`Signal.Kind.PHASE`）。

## 2. 次日一键挂载（2 行注册修改）

目标文件：`server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java`（`register` 方法，`L169` 与 `L175`）

### 修改前

```java
// L169
index.game("stage.gate", StageSectorRouter::onStepInWarpGate, OP_STAGE_GATE);
// ...
// L175
index.game("stage.sector", StageSectorRouter::onChangeSector, OP_STAGE_SECTOR);
```

### 修改后

```java
// L169
index.game("stage.gate", (h, s, p) -> org.jfzr.expansion.l016.WarpGateGuardInterceptor.handleStepIn(h.ctx, s, p, () -> StageSectorRouter.onStepInWarpGate(h, s, p)), OP_STAGE_GATE);
// ...
// L175
index.game("stage.sector", (h, s, p) -> org.jfzr.expansion.l016.WarpGateGuardInterceptor.handleChangeSector(h.ctx, s, p, () -> StageSectorRouter.onChangeSector(h, s, p)), OP_STAGE_SECTOR);
```

> 说明：`h.ctx` 与 `StageSectorRouter.onStepInWarpGate` / `StageSectorRouter.onChangeSector` 均为 `org.jfzr.handler` 包内可见符号，`StageLifecycleRouter` 同属 `org.jfzr.handler` 包，无需改动任何访问修饰符即可直接编译通过。

## 3. 回滚步骤

将 `StageLifecycleRouter.java` 的 `L169` 与 `L175` 恢复为以下 2 行即可实现秒级零残留回滚（`org.jfzr.expansion.l016` 独立类不产生任何运行时副作用）：

```java
index.game("stage.gate", StageSectorRouter::onStepInWarpGate, OP_STAGE_GATE);
index.game("stage.sector", StageSectorRouter::onChangeSector, OP_STAGE_SECTOR);
```

## 4. 系统属性配置参数表

所有参数均通过 JVM `-D` 系统属性动态读取，非法或负值自动回退默认值：

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `jfzr.l016.planarTolerance` | `4.5` | 平面距离容差（单位与场景坐标一致），用于覆盖客户端与服务端同步延迟偏移 |
| `jfzr.l016.verticalTolerance` | `6.0` | 垂直高度容差，校验 `\|scenePosition.y - sectorInfo.centerY\|` |
| `jfzr.l016.defaultGateRadius` | `3.0` | 当 `WarpGateTable.SectorInfo.radius` 未声明该门半径时的兜底半径 |
| `jfzr.l016.rejectMissingRadius` | `false` | 设为 `true` 时，对未声明半径的门严格拒绝而非使用兜底半径 |
| `jfzr.l016.rejectUnavailableGeometry` | `false` | 设为 `true` 时，对静态门表缺失几何信息的门严格拒绝；默认 `false` 保守透传给下游原有校验 |
| `jfzr.l016.stepInThrottleMs` | `500` | 同一角色同扇区同门重复 `0x75AA` 写库节流窗口（毫秒） |
| `jfzr.l016.requireStepIn` | `false` | 设为 `true` 时，要求 `0xD753` 必须先在内存缓存中存在有效 `stepIn=true` 踏门记录 |
| `jfzr.l016.stepInTtlMs` | `15000` | 严格踏门模式（`requireStepIn=true`）下踏门记录的有效期（毫秒） |

---

<!-- Merged from PR #896 -->

# L016 共享房间 CAS 锁与独立 SQLite 幂等账本接线清单

## 1. 模块概述与落盘边界

- **所属扩展包**：`org.jfzr.expansion.l016`
- **生产文件清单**（严格零修改存量共享 `.java` 文件）：
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016SharedRunKeyResolver.java`：统一解析队伍共享运行键 `party:<partySerial>:<runId>` 与单人回退键 `solo:<dungeonRunId>`。
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016SharedRoomState.java`：无锁 CAS 暗门（`LOCKED -> UNLOCKED`）与宝箱（`LOCKED -> UNLOCKED -> CLAIMING -> CLAIMED`）状态槽及重放计数。
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016ChestLedgerStore.java`：基于 `Database.open()` 与 `WriteTxn.withFiveSecondWait(conn)` 的独立幂等表 `l016_secret_chest_ledger`。
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016PartyRoomBroadcaster.java`：跨 EventLoop 全队独立拷贝广播（暗门开启 `0xF973`、宝箱状态 `0xF974`）。
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016SecretRoomCoordinator.java`：协调 CAS 状态机、SQLite 写事务闭环、`PartyDungeonSync.assignDrop`、`FairPlayReportBridge` 风控上报与运行结束/TTL 回收。
  - `server-source/src/main/java/org/jfzr/expansion/l016/L016SecretRoomRouter.java`：总路由注册入口（上行 `0xF971` / `0xF972`）与 `GameHandler` 生命周期绑定器。
- **红队回归测试**：
  - `server-source/src/test/java/org/jfzr/expansion/L016PartyConcurrentLootTest.java`

## 2. 次日一键挂载（精确 2 行注册代码）

> 本模块当前处于纯增量未挂载态，对线上运行零影响。次日合入总路由时，仅需在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 添加以下 2 行代码：

### 第 1 行：在 `GameHandler` 构造器中绑定生命周期清理与状态桥接

位置：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（紧接 `this.partyService = new org.jfzr.party.PartyRuntimeService(inputCtx);` 之后，约 L113）

```java
this.partyService.setDungeonEventListener(org.jfzr.expansion.l016.L016SecretRoomRouter.bind(this, inputCtx, this.partyService));
```

> **多监听器注意**：`PartyRuntimeService.setDungeonEventListener` 当前仅持有单个监听器引用。若次日接线时已有其他扩展模块注册了 `DungeonEventListener`，请在接线处使用组合分发器同时转发 `onRunCompleted` 与 `onRunAborted` 给 `L016SecretRoomRouter.bind(...)` 返回的监听器；即使未转发，`L016SecretRoomCoordinator` 亦内置 30 分钟单调时钟 TTL 惰性回收作为兜底。

### 第 2 行：在 `GameHandler.bindPhaseCEAndCombatRoutes(index)` 中注册扩展路由

位置：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`bindPhaseCEAndCombatRoutes` 末尾，约 L342）

```java
org.jfzr.expansion.l016.L016SecretRoomRouter.register(index);
```

## 3. 扩展协议号清单（已核实全仓无冲突）

| 方向 | 常量名 | Opcode | 说明 |
| :--- | :--- | :---: | :--- |
| C2S | `L016SecretRoomRouter.OP_C2S_TRIGGER_SECRET_DOOR` | `0xF971` | 踩点触发密室暗门（载荷：`lenPrefixedUtf8(sectorId)`） |
| C2S | `L016SecretRoomRouter.OP_C2S_OPEN_SECRET_CHEST` | `0xF972` | 开启密室宝箱（载荷：`sectorId`, `chestId`, `itemId`, `u32(quantity)`） |
| S2C | `L016PartyRoomBroadcaster.OP_S2C_SECRET_DOOR_UNLOCKED` | `0xF973` | 全队/单人广播暗门已解锁状态 |
| S2C | `L016PartyRoomBroadcaster.OP_S2C_SECRET_CHEST_STATE` | `0xF974` | 全队/单人广播宝箱已开启及归属快照 |

## 4. 依赖的既有 `public` 接口清单（零修改存量代码）

- `org.jfzr.party.PartyRuntimeService`: `getMyPartyInfo(int)`, `dungeonSync()`, `memberIdsOf(int)`, `setDungeonEventListener(DungeonEventListener)`
- `org.jfzr.party.PartyDungeonSync`: `snapshot(int)`, `assignDrop(int, String, String, int, int)`, `DungeonEventListener` (`onRunCompleted`, `onRunAborted`)
- `org.jfzr.data.Database`: `open()`
- `org.jfzr.feature.WriteTxn`: `withFiveSecondWait(Connection)`, `commit()`, `rollback()`
- `org.jfzr.game.GameContext`: `database()`, `sessions()`, `sendPacket(Session, Packet)`
- `org.jfzr.session.SessionManager`: `byStage(Stage)`
- `org.jfzr.session.Session`: `characterId()`, `dungeonRunId()`, `currentStage()`, `combatSector()`, `isRevoked()`
- `org.jfzr.fairplay.FairPlayReportBridge`: `checkProtocolMessage(Database, Session, Scene, Scene, long, long)`
- `org.jfzr.gateway.UnifiedOpcodeDispatcher.Builder<GameHandler>`: `game(String, Action, int...)`

## 5. 独立 SQLite 表结构与回滚策略

- **独立表**：`l016_secret_chest_ledger`，主键 `PRIMARY KEY (shared_run_key, sector_id, chest_id)`，不改动存量 `monster_ground_loot` / `monster_loot_death` 表结构，不依赖 `-Djfzr.p9.enforceReports` 等默认关闭 JVM 开关。
- **一键回滚步骤**：
  1. 撤销 `GameHandler.java` 中的上述 2 行挂载代码并重新构建 `server-source/build/server.jar`。
  2. 独立表 `l016_secret_chest_ledger` 可直接保留用于事后审计，或按需执行 `DROP TABLE IF EXISTS l016_secret_chest_ledger;` 清理，对存量角色与掉落存档零影响。

---

<!-- Merged from PR #900 -->

# L016 位置事件引擎次日一键挂载与回滚清单

## 1. 模块概述
- **扩展包位置**：`server-source/src/main/java/org/jfzr/expansion/l016/`
  - `L016LocationEventSpec.java`：不可变位置事件模型（多区域、多人、非零怪物计数、刷怪、Buff）。
  - `L016LocationEventCodec.java`：`0xD67A`（`54906`）严格解码与 `0x7BCD`（`31693`，`Result|i32;EventId|wstring`）编码。
  - `L016LenientEventCatalog.java`：禁用 DTD/外部实体（XXE 防护）的宽容版 Stage XML / SQLite 只读解析器，兼容回退 `StageInfoDao.catalog()`。
  - `L016LocationFairPlayGuard.java`：服务端权威位置/扇区/拓扑/存活怪校验、红队跨区盲发与百次重放 `FairPlayReportBridge.checkProtocolMessage` 上报、跨会话 `(dungeonRunId, stageId, sectorId, eventId)` CAS 原子幂等锁与多人站位聚合。
  - `L016LocationEventDispatcher.java`：统一公开静态调度入口 `L016LocationEventDispatcher.handle(GameContext, Session, Packet)`。
- **零冲突写锁说明**：当前分支仅新增上述独立包、自动化测试与本文档，未修改任何存量共享 `.java` 文件，无数据库 schema 变更。

## 2. 次日解除并发写锁后的精确 2 行接线
目标文件：`server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java`

1. **第 1 行（导入区域新增）**：
```java
import org.jfzr.expansion.l016.L016LocationEventDispatcher;
```

2. **第 2 行（替换 `bindProgression` 中原 L66 的 `quest.place` 注册）**：
```java
    index.game("quest.place", (h, s, p) -> L016LocationEventDispatcher.handle(h.ctx, s, p), OP_LOCATION_CONDITION);
```

> 可选启动期预加载（推荐在非热路径初始化阶段调用一次，避免 EventLoop 磁盘扫描）：
> `L016LocationEventDispatcher.preloadCatalog(Path.of(config.effectiveResourceRoot()));`

## 3. 一键回滚步骤
若上线观察期需要立即恢复原日志空壳行为：
1. 将 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java:L66` 恢复为：
```java
    index.game("quest.place", FeatureCommandRouter::onLocationConditionAchieve, OP_LOCATION_CONDITION);
```
2. 移除 `FeatureCommandRouter.java` 顶部的 `import org.jfzr.expansion.l016.L016LocationEventDispatcher;`。
3. 重新构建 `server-source/build.py` 并重启服务即可；本模块无任何持久化表结构变更，零回滚残留。

## 4. 外部资源挂载与预发布复测清单
由于主仓不含正式版外部 `Resource/`（568 份正式版 Stage XML）与 `data/jfzr.db`，次日合入上述 2 行接线后需在挂载正式资源的预发布环境补跑以下验证：
1. **全量 Stage XML 宽容解析覆盖率**：调用 `L016LenientEventCatalog.loadFromResourceRoot(resourceRoot)` 确认 568 份正式版 Stage XML 零未捕获异常，统计多人/带怪/Buff 位置事件解析总数。
2. **协议与路由回归**：运行 `ZenithDispatchRegression` 与 `StageWaveRegression`，确认既有单人移动驱动路径（`StageWaveRuntime.serverLanding` / `onValidatedPosition`）与 `emittedLocations` 幂等保护未被破坏。
3. **实机客户端抓包验证**：实机触发副本位置彩蛋，抓包核对上行 `0xD67A` → 下行 `0x7BCD`（`Result=0`, `EventId` 匹配）客户端确认弹窗/效果正常；验证跨区盲发与重放脚本均收到非零拒绝码并写入 `FairPlayRiskRegistry`。

---

<!-- Merged from PR #902 -->

# L016 密室彩蛋引擎接线指南（零冲突次日一键挂载清单）

本模块生产代码完全隔离在 `server-source/src/main/java/org/jfzr/expansion/l016/` 下，当前处于零侵入旁路状态，未修改任何存量共享 `.java` 文件。

## 1. `GameHandler.buildRoutes()` 精确 2 行一键注册

打开 `server-source/src/main/java/org/jfzr/handler/GameHandler.java`（第 `290-299` 行 `buildRoutes()` 方法），在 `bindPhaseCEAndCombatRoutes(index);` 之后增加以下 **2 行**：

```java
    // server-source/src/main/java/org/jfzr/handler/GameHandler.java:L290-L299
    bindPhaseCEAndCombatRoutes(index);
    org.jfzr.expansion.l016.L016ExpansionModule.register(index);
    // 可选：在 GameHandler 构造拿到 ctx.database() 后调用一次只读规则表绑定：
    // org.jfzr.expansion.l016.L016ExpansionModule.bindDatabaseCatalog(ctx.database());
```

说明：
- `L016ExpansionModule.register(index)` 不会与既有的 `0xD67A`（`FeatureCommandRouter`）或 `0x2997`（`StageVisitRequests`）发生 `UnifiedOpcodeDispatcher` 重复注册冲突。
- 运行期无需开启 `-Djfzr.p9.enforceReports=true` 或 `-Djfzr.p9.physics=true`，L016 内建 `SweptColliderCCD` 封闭暗门拦截、状态机门禁与 SQLite `WriteTxn` 幂等校验均默认生效。

## 2. 四类运行期钩子调用点

在完成上方 2 行注册后，将以下 4 个既有业务点位转发至 `L016ExpansionModule` 门面，并将返回的 `result.outboundPackets()` 通过 `ctx.sendPacket(session, packet)`（或队伍广播器）下发：

| 彩蛋机制 | 存量对接位置 | 接入调用 | 下发报文 |
| --- | --- | --- | --- |
| 1. 踩点开暗门 & 穿墙拦截 | 房间位置核实点（`StageWaveRuntime` / 移动同步已核实坐标后）与 `FeatureCommandRouter.onLocationConditionAchieve`（`0xD67A`） | 核实坐标调用 `L016ExpansionModule.onVerifiedPosition(db, session, partyRunId, stageId, sectorId, fromX, fromY, fromZ, toX, toY, toZ)`；裸 `0xD67A` 仅调用 `L016ExpansionModule.onLocationConditionHint(...)` 记风控不触发开门 | `0x7BCD`（`LocationConditionAchieveResult`）+ `0x43D1`（`EnableWarpGate`） |
| 2. 隐藏雕像刷出、击破与密室切区 | 进扇区刷怪后调用 `spawnSectorStatues`；雕像死亡时在 `CombatHandler.onActorDestroyed` 后调用 `onStatueDestroyed`；切区时在 `StageSectorRouter.onChangeSector` 前调用 `onSectorChangeAttempt` | `L016ExpansionModule.spawnSectorStatues(...)`、`L016ExpansionModule.onStatueDestroyed(...)`、`L016ExpansionModule.onSectorChangeAttempt(...)` | 刷雕像 `0x6D54`（`IsStageObject=true`）；击破雕像 `0x43D1` |
| 3. 隐藏哥布林 / 稀有乱入 | `StageVisitRequests.handleIntrusionNpcPop`（`0x2997`）与乱入怪击杀回调 | 触发时调用 `L016ExpansionModule.onIntrusionRequest(db, session, partyRunId, stageId, sectorId, requestedId)`；击杀时调用 `L016ExpansionModule.onIntrusionNpcKilled(...)` | 顺序下发 `0x1DFB`（`NotifyIntrusion`）+ `0x6D54`（`intrusionNpcDropItem=true`）；击杀下发 `0x75A0` |
| 4. 密室宝箱开启结算 | 密室宝箱交互/击破入口（绕开 `MonsterDropGeneration.java:L30` 的 `HOSTILE` 过滤） | `L016ExpansionModule.onChestOpen(db, session, partyRunId, stageId, sectorId, chestId, x, y, z)`；副本结束时调用 `L016ExpansionModule.onRunEnded(partyRunId)` | `0x75A0`（`GroundLootCodec.drops`），并原子桥接 `monster_ground_loot` 供既有 `0x825B`（`MonsterLootDao.claim`）直接拾取 |

## 3. 一键零残留回滚步骤

1. 在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L290-L299` 移除上述 `L016ExpansionModule.register(index);` 与 `bindDatabaseCatalog(...)` 2 行注册代码，以及第 2 节中的钩子转发调用。
2. 如需清理独立账本表，执行以下只影响 L016 独立表的 SQL（零触碰任何存量角色、背包或怪物掉落表）：
   ```sql
   DROP TABLE IF EXISTS l016_chest_drop_items;
   DROP TABLE IF EXISTS l016_secret_egg_claims;
   ```
3. 重新执行 `python3 server-source/build.py` 即可零残留回退至挂载前状态。

## 4. 离线验证命令与实机联调前提

- 离线确定性回归与红队安全测试已覆盖 4 类状态机、5 类 S2C 线格式编解码、SQLite `WriteTxn` 事务原子性、`monster_ground_loot` 桥接拾取及 4 线程并发开箱：
  - `org.jfzr.expansion.L016SecretRoomEngineTest`
  - `org.jfzr.expansion.L016RedTeamSecurityTest`
- 端到端实机 Netty 全链路联调需在完成本清单第 1-2 节接线后，结合真实客户端或 `EmbeddedChannel` 补充验收。

---

<!-- Merged from PR #1722 -->

# L016 清场守卫次日接线说明（`pendingAlive` 阻断）

## 1. 背景与根因

- `StageMonsterRoster.registerAlive`（`server-source/src/main/java/org/jfzr/protocol/StageMonsterRoster.java#L77-L91`）在遇到 `NpcClassifier.kindOf(npcId) == NpcClassifier.Kind.UNKNOWN` 时，仅将实体写入 `pendingAlive`，不计入 `room.sectors.alive` 与 `room.sectors.classified`。
- `StageSectorProgress.checkOrdinarySectorClear`（`server-source/src/main/java/org/jfzr/protocol/StageSectorProgress.java#L249-L266`）仅检查 `cleared`、`knownNpcCount`、`classifiedCount` 与 `livingCount <= clearThreshold`，漏检 `room.roster.pendingAlive`，导致已分类怪清空后提前执行 `rememberClearedSector(session)` 并下发 `0x3D5E + 0x43D1` 开门。
- `StageWaveRuntime.passage`（`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java#L105-L133`）优先命中 `session.clearedSectors().contains(stage + "/" + sector)`，使 `livePassage` 中基于 `combat.pendingAliveCount() > 0` 的 `Passage.PENDING_ACTORS` 门禁被绕过。

## 2. 独立守卫模块与可见性核对

- 守卫类：`org.jfzr.expansion.l016.L016SectorClearGuard`（声明为 `public final class`，无任何外部状态依赖，线程安全）。
- 目标调用点：`StageSectorProgress` 位于 `org.jfzr.protocol` 包内，与 `StageMonsterRoster` 同包，可直接访问包级字段 `room.roster.pendingAlive`（`final Map<Integer, String>`，已在 `StageSectorProgress.java#L295` 使用）。
- 所需导入：在 `StageSectorProgress.java` 顶部导入 `import org.jfzr.expansion.l016.L016SectorClearGuard;`。

## 3. 次日两行挂载代码（`StageSectorProgress.java#L249-L266`）

在 `StageSectorProgress.checkOrdinarySectorClear` 的 `rememberClearedSector(session);`（当前第 261 行）之前，插入如下 **2 行接线**（核对所有参数名与方法签名完全一致）：

```java
  boolean checkOrdinarySectorClear(Session session, String reason, String sector, int livingCount,
      int clearThreshold, int knownNpcCount, int classifiedCount) {
    if (cleared || knownNpcCount <= 0) {
      return false;
    }
    if (classifiedCount <= 0) {
      log.info("[combat] 清图进度[{}]：已知NPC={} 但尚未分类任何怪（分类表未就绪）⇒ 暂不判清", reason, knownNpcCount);
      return false;
    }
    if (livingCount > clearThreshold) {
      return false;
    }
    // --- L016 两行接线（BEGIN） ---
    if (!L016SectorClearGuard.allowOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, room.roster.pendingAlive.size())) {
      return false;
    }
    // --- L016 两行接线（END） ---
    rememberClearedSector(session);
    cleared = true;
    log.info("[combat] ★★★区域清空{}：存活={} ≤ 门槛={} ⇒ 下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门）",
        sector == null ? "" : " " + sector, livingCount, clearThreshold);
    return true;
  }
```

### 可选：带诊断原因码的写入前二次校验

如需在风控/排障日志中输出精准阻断原因（例如 `PENDING_UNCLASSIFIED_ACTORS`），可直接改用 `evaluateOrdinaryClear` 或在 `rememberClearedSector` 写入前追加 `validateClearedSectorWrite`：

```java
    var decision = L016SectorClearGuard.evaluateOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, room.roster.pendingAlive.size());
    if (decision.isBlocked()) {
      log.info("[combat] 清图阻断[{}]：reason={} pendingAlive={}",
          reason, decision.rejectReason(), room.roster.pendingAlive.size());
      return false;
    }
```

或在写入 `session.clearedSectors()` 前进行二次校验：

```java
    if (!L016SectorClearGuard.canRememberClearedSector(
        session == null ? null : session.currentStage(),
        session == null ? null : session.combatSector(),
        session == null ? null : session.clearedSectors(),
        room.roster.pendingAlive.size(),
        livingCount,
        clearThreshold)) {
      return false;
    }
```

## 4. 可选：`StageWaveRuntime.passage` 双重防御（`StageWaveRuntime.java#L105-L120`）

为防止其他路径误写 `session.clearedSectors()` 后绕过 `PENDING_ACTORS` 门禁，可在 `StageWaveRuntime.passage` 命中 `session.clearedSectors().contains(...)` 分支前增加防线：

```java
    if (!L016SectorClearGuard.allowClearedSectorBypass(combat.pendingAliveCount())) {
      return Passage.PENDING_ACTORS;
    }
    if (session.clearedSectors().contains(stage + "/" + sector)) {
      ...
    }
```

`combat.pendingAliveCount()` 在 `StageCombatState` 中为 `public int` 方法（`StageCombatState.java#L244`），`L016SectorClearGuard.allowClearedSectorBypass` 为 `public static boolean`，跨包调用无任何可见性阻碍。

## 5. 接线后验证清单

1. `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 编译 0 错误。
2. 运行确定性回归：`L016PendingAliveClearGuardTest`、`SectorActionScopeSmoke`、`PhysicsAuthorityRegressionTest`、`StageIntrusionSummonTransformRegression`、`MovementValidationIsolationTest` 全绿。
3. 确认存在 `Kind.UNKNOWN` 未分类存活怪时，扇区不记入 `session.clearedSectors()` 且不下发 `0x3D5E/0x43D1`，发送 `0xD753` 过门稳定返回 `Passage.PENDING_ACTORS`；待全部存活怪分类清空后正常开门。

---

<!-- Merged from PR #1726 -->

# L016 消耗型拾取令牌桶与权威坐标写入门控 — 次日接线手册

本文档记录 L016 扩展模块在主干解除写锁后的最小接线步骤（2 行核心接入 + 合法瞬移重置与登出清理挂点）。

## 1. `GameHandler.java#L737-L743`（`checkAndDispatchAoiMovement`，全三类移动上行权威坐标门控）

### 当前代码（漏洞点）
`GameHandler.checkAndDispatchAoiMovement`（`L672-L744`）丢弃 `villagePositions.onMovementUplink(session, packet)` 的超速拒收与回滚结果，无条件调用 `P12CombatReports.recordVerifiedPositionSync` 将被拒坐标写回 `session.scenePosition`，且仅覆盖 `0xA8B2` 未统一管控 `0x66DC`/`0x1379`：

```java
    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC && validDecode) {
      org.jfzr.feature.P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs);
    }
```

### 次日接线（全三类移动包统一替换）
将 `OP_POSITION_SYNC`（`0xA8B2`）、`OP_ACTION_SYNC`（`0x66DC`）与 `OP_DIRECTION_SYNC`（`0x1379`）统一交由 `L016AuthoritativePositionGate.shared().dispatchAndCommit(...)` 执行前置令牌桶核验、主干流投递与 `VillagePositionStream.syncAuthoritativePosition` 同步回滚：

```java
    if (org.jfzr.net.aoi.VillagePositionStream.isMovementUplink(opcode) && validDecode) {
      org.jfzr.expansion.l016.L016AuthoritativePositionGate.shared()
          .dispatchAndCommit(db, session, villagePositions, packet, pos, clientTs, System.currentTimeMillis());
    } else if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
```

> 说明：`dispatchAndCommit` 先校验包完整性、单调时间戳与 `L016LootMotionTokenBucket` 预算，再投递 `villagePositions.onMovementUplink(session, packet)`，彻底废弃 `samePoint` 猜测逻辑；任一环节拒收均显式调用 `VillagePositionStream.syncAuthoritativePosition(session, lastAccepted)` 同步回滚 `motionStates` 与 `session.scenePosition`，禁止调用 `recordVerifiedPositionSync`，并按单调时钟节流调用 `FairPlayReportBridge.recordGeometryViolation(db, session)`。

> **双桶参数协调说明**：R4 主干 `VillagePositionStream` 内置更严的移动令牌桶（`burst=150u, maxSpeed=350u/s`），`L016LootMotionTokenBucket` 定位为拾取防吸箱与二次兜底预算（默认 `burstH=450u, speedH=1280u/s, burstV=300u, speedV=600u/s`），并支持通过 JVM 系统属性 `-Djfzr.l016.bucket.maxBurstHorizontal` / `maxSpeedHorizontal` / `maxBurstVertical` / `maxSpeedVertical` / `maxRefillDt` 校准，避免正常副本位移因双桶错配被误杀。

## 2. `MonsterLootSync.java#L379-L397` 与 `#L433-L456`（拾取步进令牌桶校验）

### 当前代码（漏洞点）
`observePlayerPosition`（`L379-L397`）与 `isPickupMotionAuthorized`（`L433-L456`）缺乏与 `L016AuthoritativePositionGate` 统一的零信任基线与拾取令牌桶联动：

```java
    synchronized (guard) {
      if (guard.lastPlayerPos == null) {
        guard.lastPlayerPos = candidate.clone();
        guard.lastPlayerMs = nowMs;
        guard.horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
        guard.verticalBudget = MAX_PLAYER_BURST_VERTICAL;
        return;
      }
      if (!consumePlayerStep(guard, candidate, nowMs)) {
        log.warn("[loot-position] Rejected player teleport observation char={} dist={}",
            session.characterId(), planarDistance(guard.lastPlayerPos, candidate));
      }
    }
```

### 次日接线（2 行委托）
1. 在 `MonsterLootSync.observePlayerPosition`（`#L379-L397`）中委托 `L016LootMotionTokenBucket.shared().verifyAndConsumeStep(...)`：

```java
    long sessionKey = org.jfzr.expansion.l016.L016LootMotionTokenBucket.sessionKeyOf(session);
    if (!org.jfzr.expansion.l016.L016LootMotionTokenBucket.shared().verifyAndConsumeStep(sessionKey, candidate, nowMs).accepted()) {
      log.warn("[loot-position] Rejected token-bucket player step char={}", session.characterId());
      return;
    }
```

2. 在 `MonsterLootSync.isPickupMotionAuthorized`（`#L433-L456`）中委托 `L016AuthoritativePositionGate.shared().isPickupAuthorized(...)`（缺失权威基线时严格返回 `false` 并记 `PICKUP_NO_AUTHORITATIVE_BASELINE`）：

```java
    if (!org.jfzr.expansion.l016.L016AuthoritativePositionGate.shared()
        .isPickupAuthorized(null, session, position, position, nowMs,
            org.jfzr.expansion.l016.L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            org.jfzr.expansion.l016.L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL)) {
      return false;
    }
```

## 3. 强前置必接：合法换区 / 复活传送重置与登出会话清理挂点

### 3.1 换区、复活、服务端权威瞬移重置（强前置必接）
在服务端执行合法进扇区、传送门换区、切图、复活重置玩家坐标处（与 `VillagePositionStream.syncAuthoritativePosition` / `FairPlayReportBridge.recordWarp` 同挂点）统一调用：

```java
org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared()
    .onSectorTransition(session, villagePositions, stageId, sectorId, authoritativePos, System.currentTimeMillis());
```

### 3.2 登出 / 断线内存清理（强前置必接）
在 `GameHandler.onDisconnect(Session session)`（`#L1287-L1313`）或 `cleanupOnlineModesOnDisconnect(Session session)`（`#L1315-L1345`）中调用（`sessionKeyOf` 已按 `session.id()` 隔离，顶号清理旧连接不会误清新建连接状态）：

```java
org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge.shared().onSessionDisconnect(session);
```

## 4. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 运行 L016 回归与既有基线回归（MovementValidationIsolationTest / PhysicsAuthorityRegressionTest）
```

---

<!-- Merged from PR #1727 -->

# L016 脚本对象到期补发清场探针适配器接线指南

## 1. 背景与根因

在实时副本房间中，当玩家先清空扇区所有敌对怪，再等待 `Destructibleobject` / `SelfDestroy` 脚本对象到期退场解除 `StageWaveRuntime.blocksClear` 阻塞时：

- `StageSectorProgress.java#L169-L186`：实时房间（`room.formulas != null`）中 `onActorDestroyed` 恒返回 `false`，开门仅依赖怪物死亡或重入已清扇区触发。
- `StageSectorProgress.java#L214-L218`：清怪时因 `StageWaveRuntime.blocksClear` 为 `true`，`sendSectorClearProbe` 返回 `false`，扇区暂不开门。
- `StageObjectTimeline.java#L116-L131`：脚本对象到期后退场实体、记入 `scripted` 集合，但仅回调 `changed.run()`。
- `StageWaveRuntime.java#L167-L186`：`registerScripts` 传入 `StageObjectTimeline` 的 `changed` 回调仅为 `() -> refresh(bound)`，只刷新了内存快照，未补调 `sendSectorClearProbe` 或下发 `0x3D5E SectorClear` + `0x43D1 EnableWarpGate`，导致客户端传送门永久锁死。

## 2. 次日挂载到 `StageWaveRuntime.java#L167-L186` 的 2 行接线代码

在 `StageWaveRuntime.java` 中，为 `registerScripts(Session owner, StageActionCatalog scripts, List<Packet> packets)`（约第 176–186 行）替换 `changed` 回调时，仅需如下 **2 行核心接线代码**（不修改 `StageObjectTimeline` 倒计时时长与 `StageObjectPermit` 语义）：

```java
// StageWaveRuntime.java#L182-L186（次日接线位置）
var bound = state.binding();
var expiryHook = new org.jfzr.expansion.l016.L016ScriptedExpiryClearHook(
    new org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.SectorContextKey(bound.stage(), bound.sector(), bound.entry()),
    () -> blocksClear(owner, owner.stageRoom().combat().defeatedWaveNpcCounts(owner)),
    () -> owner.clearedSectors().contains(bound.stage() + "/" + bound.sector()),
    org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.onExecutor(
        owner.channel().eventLoop(), () -> dispatchExpiryClearProbe(owner, bound)));
objects = new StageObjectTimeline(owner, scripts, () -> current(bound), () -> { refresh(bound); expiryHook.onTimelineChanged(bound.stage(), bound.sector(), bound.entry()); });
```

精简为 `registerScripts` 内与 `objects` 构造直接对应的 **2 行接线**：

1. **第 1 行（创建代次绑定钩子）**：以 `(bound.stage(), bound.sector(), bound.entry())`、`blocksClear(...)`、`clearedSectors().contains(...)` 及经 `owner.channel().eventLoop()` 包装的探针回调构造 `L016ScriptedExpiryClearHook`（并在 `invalidate()` 中同步调用 `expiryHook.invalidate()`）。
2. **第 2 行（挂载 `changed` 回调）**：将 `StageObjectTimeline` 的 `changed` 回调由 `() -> refresh(bound)` 改为 `() -> { refresh(bound); expiryHook.onTimelineChanged(bound.stage(), bound.sector(), bound.entry()); }`，确保先刷新 `snapshot` 再判定阻塞解除。

## 3. 事件循环线程安全派发契约（`sendSectorClearProbe` / `sendWarpGateOpen`）

`StageObjectTimeline.expire` 虽默认由 `owner.channel().eventLoop().schedule(...)` 调度，但在扩展测试、并发定时器或跨线程通知场景下仍可能从非事件循环线程触发回调。`L016ScriptedExpiryClearHook` 已在内部通过 `AtomicReference<BindingSlot>` + `AtomicBoolean` 保证幂等状态线程安全，而**实际探针判定与协议发包必须严格在会话所属 Netty `EventLoop` 中执行**：

```java
// 建议在 StageRoom / GameHandler 接线回调中执行（通过 owner.stageRoom().runOnOwner 或 owner.channel().eventLoop().execute 派发）
private void dispatchExpiryClearProbe(GameHandler game, Session owner, StageWaveView.Binding bound) {
  owner.stageRoom().runOnOwner(() -> {
    // 1. 二次核验房间归属、通道活跃、扇区与绑定代次，防止切区或重进后的延迟回调误开门
    if (!current(bound) || owner.stageRoom().combat().sectorEntryGeneration() != bound.entry()) {
      return;
    }
    // 2. 仍在所属 EventLoop 内执行既有清场探针；若仍有敌对怪存活，返回 false 不开门
    if (owner.stageRoom().combat().sendSectorClearProbe(owner, "L016_SCRIPTED_EXPIRY")) {
      // 3. 仅当探针确认清空并写入 clearedSectors() 后，下发单次 0x3D5E + 0x43D1
      CombatActionRouter.sendWarpGateOpen(game, owner, "L016脚本对象到期");
    }
  });
}
```

### 线程与不变量清单

| 约束项 | 保证机制 |
| --- | --- |
| **定时线程到事件循环切换** | 通过 `L016ScriptedExpiryClearHook.onExecutor(owner.channel().eventLoop(), ...)` 或 `owner.stageRoom().runOnOwner(...)` 将探针与发包投递到会话所属 Netty `EventLoop`，不在调度线程直接写 `Channel` 或竞争战斗锁。 |
| **先清怪后到期单次开门** | `StageObjectTimeline.expire` 调用 `refresh(bound)` 后 `blocksClear` 由 `true` 转为 `false`，钩子原子抢占本代次 `triggered` 标记并派发 1 次探针；`sendSectorClearProbe` 写入 `clearedSectors()` 并返回 `true`，随后下发单次 `0x3D5E + 0x43D1`。 |
| **多脚本对象先后/并发到期** | 前序对象到期时 `blocksClear` 仍为 `true`，钩子仅记录已进入阻塞态且不消耗触发权；最后一个对象到期解除阻塞时，即便并发触发也仅 1 次 CAS 胜出。 |
| **仍有敌对怪存活不误开** | 探针进入 `StageSectorProgress.sendSectorClearProbe` 后因 `livingCount > clearThreshold` 返回 `false`，保持关门；后续击杀最后一只怪仍走 `CombatActionRouter.java#L483-L486` 既有路径正常开门。 |
| **切区/重置防跨扇区误开** | `invalidate()` 或新扇区 `bind(newKey, ...)` 立即原子替换活跃槽位；旧定时器携带旧 `generation` 回调被代次锁拦截，且事件循环内再次比对 `sectorEntryGeneration() == bound.entry()`。 |

## 4. 验证与回滚

- **编译验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- **回归验证**：编译并运行 `org.jfzr.expansion.L016ScriptedExpiryClearHookTest` 及 `StageWaveRegression`、`StageWaveOwnerLaneRegression`、`StageFailureRegression`、`StageTransferRegression`。
- **回滚方式**：次日接线若需回退，只需将 `StageWaveRuntime.java#L183` 恢复为 `() -> refresh(bound)` 并移除 `expiryHook` 引用，不涉及数据库结构或协议字段变更。
