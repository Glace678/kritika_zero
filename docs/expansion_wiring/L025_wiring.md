# L025 混沌之塔隐藏楼层、持久化 Buff 池与同步帧去重挂载指南

## 1. 模块清单（零冲突独占包 `org.jfzr.expansion.l025`）

| 文件 | 职责 | 持久化表 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosHiddenFloorEngine.java` | 隐藏楼层/秘境 Boss 彩蛋判定器与秘境掉落原子幂等落盘 | `l025_hidden_floor_settlement` |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffPoolStore.java` | 按层锁定 SQLite 候选祝福池与单次领取校验 | `l025_tower_buff_pool` |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffCatalogLoader.java` | Buff 配置 XML 安全解析、脚本/延迟型 Buff 显式白名单映射与结构化记录 | 无（只读 XML） |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025SyncChaosTowerGuard.java` | `0x73D2 (SyncChaosTower)` 按 `(run_id, floor, change_type)` 去重守卫与真实运行时字段构建 | 内存有界映射（按 `run_id` 回收） |

> 本次交付严格遵守零冲突独占路径，未修改 `ChaosTower.java`、`ChaosTowerPlanFiles.java`、`TowerBuffs.java`、`StageTowerSession.java` 或任何既有核心文件。

---

## 2. 数据库初始化挂载点

在服务端启动完成数据库就绪后（事务外、幂等调用）：

```java
new L025ChaosHiddenFloorEngine().ensureSchema(db);
new L025TowerBuffPoolStore().ensureSchema(db);
```

对应表结构：
- `l025_tower_buff_pool(character_id, run_id, floor, candidate_buff_ids, claimed_buff_id, updated_at)`，主键 `(character_id, run_id, floor)`。
- `l025_hidden_floor_settlement(character_id, run_id, difficulty, boss_type, special_type, affix_level, reward_table_id, reward_payload, settled_at)`，主键 `(character_id, run_id)`。

---

## 3. 核心挂载点清单

### 挂载点 A：进图包真实词缀/特殊房字段（`ChaosTower.java:L173-L187`）
- **现状**：`ChaosTower.start(...)` 将 `IntrusionType`、`SpecialType`、`AffixLevel` 硬编码为 `0L`。
- **接入方式**：在构建 `36249` 开局包前调用 `L025ChaosHiddenFloorEngine.evaluate(runCtx, planSummary)`，将返回的 `decision.intrusionType()`、`decision.specialType()`、`decision.affixLevel()` 填入对应字段；保持原版 20 层基础倍率与第 5/10/15/19 层里程碑节点不变。

### 挂载点 B：`0x82C2` 随机祝福候选池锁定与防断线重摇（`TowerBuffs.java:L54-L92, L120-L144` & `StageTowerSession.java:L45-L51`）
- **现状**：`TowerBuffs` 静默丢弃 `ConditionFunc` 非空或 `StartTime != 0` 的 Buff 且未持久化候选池；`StageTowerSession.claimTowerBuff` 仅发计数不回传具体 Buff ID。
- **接入方式**：
  1. 启动/加载阶段调用 `L025TowerBuffPoolStore.loadCatalog(resourceRoot)` 替代静默过滤，脚本型 Buff 按白名单显式映射、延迟型 Buff 保留延迟元数据、未知脚本记录至 `recordedUnsupported()`。
  2. 收到 `0x82C2` 时：
     - 首次请求调用 `buffPoolStore.drawOrLoadPool(db, charId, runId, floor, 3, catalog)` 锁定候选池并下发 `candidateBuffIds`。
     - 玩家选定后调用 `buffPoolStore.claimBuff(db, charId, runId, floor, requestedBuffId, catalog, room.modifiers, System.nanoTime())`，仅当 `result.accepted()` 时下发真实 `result.claimedBuffId()` 并通过 `L025SyncChaosTowerGuard` 发送 `SYNC_BUFF`。

### 挂载点 C：第 20 层 `0x73D2 (SYNC_CLEAR)` 去重与真实字段填充（`StageTowerSession.java:L65-L88`、`ChaosTower.java:L108-L115`、`ChaosTowerPlanFiles.java:L133-L141`、`CombatActionRouter.java:L510-L519`）
- **现状**：`StageTowerSession.checkTowerClear:L82` 下发第 1 次 `SYNC_CLEAR`，随后 `CombatActionRouter.settleOnOwner:L513` 调用 `ChaosTower.prepareSettlement:L113` 再次下发第 2 次 `SYNC_CLEAR`；且 `Season=1L`、`BossType=0L`、`Players=List.of()` 为硬编码占位。
- **接入方式**：
  1. 两处发送 `0x73D2` 统一经由共享的 `L025SyncChaosTowerGuard.emitIfAllowed(clientSession, syncContext)` 发出。
  2. `syncContext` 填充真实运行时 `season`、`decision.bossType()` 与 `L025SyncChaosTowerGuard.collectOnlinePlayers(partySessions)`。
  3. 同一 `(run_id, 20, SYNC_CLEAR)` 仅首次生效，第二次调用返回 `DUPLICATE_SUPPRESSED` 不再写通道；本局退出/结算收尾时调用 `syncGuard.clearRun(runId)` 释放去重键。
  4. 当 `decision.hiddenTriggered()` 为真且隐藏 Boss 房清场后，调用 `hiddenFloorEngine.settleHiddenBossReward(db, charId, runId, decision, difficulty, grants)` 原子幂等落盘彩蛋掉落。

> **协议表兼容说明**：当前 `server-source/src/main/resources/native_structured_schema.xml:L12` 中 `SyncChaosTower.Info.Players` 的值类型 `Apple::ChaosTowerPlayerInfo`（writer `014cc470`）标记为 `kind="unsupported"`。`L025SyncChaosTowerGuard` 在 `SyncContext.players()` 完整保留真实在线队伍列表，并在 wire 编码时对 `Players` 暂传 `List.of()` 以确保 `NativeStructuredCodec` 编解码稳定；待后续导出 `014cc470` 结构定义后，直接将 `SyncContext.players()` 映射写入 `info.put("Players", ...)` 即可。

---

## 4. 验证与回滚

- **构建验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- **新增单测**：`org.jfzr.expansion.l025.L025HiddenFloorAndBuffPoolTest`
- **回归验证**：`org.jfzr.combat.ChaosTowerDifficultyBuffSyncRegression`
- **回滚方式**：删除 `server-source/src/main/java/org/jfzr/expansion/l025/`、`server-source/src/test/java/org/jfzr/expansion/l025/` 与本文件即可零副作用回退。
