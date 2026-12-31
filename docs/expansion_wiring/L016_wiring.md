# L016 密室门禁状态机与穿墙拦截 — 次日总路由一键接线清单

## 1. 概述与设计原则

本模块位于独立包 `org.jfzr.expansion.l016`，严格遵守零冲突硬文件锁，不修改任何存量共享 `.java` 文件，也不依赖 `-Djfzr.p9.physics` 或 `-Djfzr.p9.enforceReports` 系统开关。

- `L016SecretRoomBarrierRegistry`：不可变只读密室空间与障碍物注册表，复用 `org.jfzr.physics.SweptColliderCCD.Box`、`Vec` 与 `HULL = new Vec(0.2, 0.35, 0.2)`。
- `L016WallclipGatekeeper`：按 `(runKey, sessionId)` 隔离的前置状态机与四段式穿墙拦截核心守卫（边界检查 → 冷却窗与高风险阻断 → 单步位移与 `SweptColliderCCD.first` 连续扫描 → 未解锁密室点包含兜底），违规时保持锚点不变、进入冷却惩罚窗并节流调用 `FairPlayReportBridge.recordGeometryViolation`。
- `L016MovementAndLocationGate`：面向总路由的统一前置门面，所有异常在门面边界隔离，绝不向 Netty EventLoop 抛出未捕获异常。

---

## 2. 次日合入总路由 2 行最小注册代码

### 位置 1：`GameHandler.java:L548`（`TownServiceRouter.notePosition` 调用之前）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `dispatchTarget` 方法中，第 548 行 `if (target.preparation() != Preparation.IMMEDIATE)` 之前插入：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.preCheckPacket(this.ctx.database(), session, packet)) {
  return;
}
```

**作用**：在移动类数据包进入 `TownServiceRouter.notePosition`（`EncounterGeometry` 与 `StageWaveRuntime.onValidatedPosition`）之前优先执行 L016 密室门禁与 `SweptColliderCCD` 穿墙扫描，从执行顺序上根除 `GameHandler.java:L549` 先于 `L557` 的 TOCTOU 倒挂。非移动包、城镇会话及未注册密室的普通扇区直接快速放行（零行为变化）。

### 位置 2：`FeatureCommandRouter.java:L210`（`onLocationConditionAchieve` 入口）

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `onLocationConditionAchieve`（`0xD67A`）方法第一行插入：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.allowLocationTrigger(game.ctx.database(), clientSession, packet)) {
  return;
}
```

**作用**：对 `0xD67A` 独立核验当前锚点、密室前置解锁状态与违规冷却时间窗，彻底封堵未解锁密室的抢跑触发。

---

## 3. 公开方法签名速查

### `org.jfzr.expansion.l016.L016MovementAndLocationGate`

```java
// 静态总路由接线入口（默认实例）
public static boolean preCheckPacket(Database db, Session session, Packet packet);
public static boolean allowLocationTrigger(Database db, Session session, Packet packet);
public static L016MovementAndLocationGate defaultGate();

// 实例门面方法
public boolean preCheckMovement(Database db, Session session, float[] pos, long nowMs);
public boolean allowLocationEvent(Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs);
public void markPrerequisiteUnlocked(String runKey, String prerequisiteKey);
public void syncAuthorizedAnchor(Session session, String stageId, String sectorId, float[] spawnPos, long nowMs);
public void clearSession(Session session);
```

### 建议配套生命周期调用（可选扩展）

- 机关解锁暗门 / 击破隐藏雕像时：调用 `L016MovementAndLocationGate.defaultGate().markPrerequisiteUnlocked(session.dungeonRunId(), prerequisiteKey)`。
- 合法切区 / 复活传送时：调用 `L016MovementAndLocationGate.defaultGate().syncAuthorizedAnchor(session, stageId, sectorId, spawnPos, System.currentTimeMillis())`。
- 会话断线 / 换角清理时：调用 `L016MovementAndLocationGate.defaultGate().clearSession(session)`。

---

## 4. 一键回滚指引

如需紧急回滚，**仅需移除上述 2 行接线调用**（`GameHandler.java:L548` 与 `FeatureCommandRouter.java:L210`）并重新编译发布即可瞬间退回基线行为：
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
