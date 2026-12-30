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
