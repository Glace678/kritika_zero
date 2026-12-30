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
