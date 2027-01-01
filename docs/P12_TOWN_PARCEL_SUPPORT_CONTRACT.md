# P12 城镇便利跨模块接口契约（经验支援上游 & 召唤 NPC 实体化）

本文档定义 `0xE1A6 (RequestExpSupportItem)` 与 `0x5018 (SummonNpcByItem)` 两条城镇便利协议的跨模块对接契约。当前 PR 仅在 C03 边界内修复城镇存活门禁、失败推送、包裹绑定/过期校验与在线收件 `60812` 同步；以下两项涉及副本结算与场景实体管理，由后续跨模块 PR 承接，严禁在 C03 范围内越界修改副本/战斗结算与场景刷怪模块。

---

## 1. `0xE1A6` 经验支援上游契约（待副本/结算 PR 接线）

### 1.1 现状与缺口
- 消费端已就绪：`P12TownParcelSupportService.handleRequestExpSupportItem` 从 `p12_exp_support_state` 读取 `point`、`received_count`、`receivable_count`，按 `exp_support_rewards.tsv` 发放道具并调用 `StageGradedRewardExp.applyInTx` 结算角色经验。
- 生产上游缺失：`P12TownConvenienceService.recordExpSupportProgressInTx` 目前无生产调用方，导致线上 `p12_exp_support_state.receivable_count` 恒为 0。

### 1.2 上游调用入口与事务契约
经验结算模块（`StageGradedRewardExp` 或副本通关奖励事务 `StageGradedRewardStore` / 结算写事务）在提交角色经验增长的**同一 SQLite 写事务（`Connection conn`）**内调用：

```java
P12TownConvenienceService.recordExpSupportProgressInTx(
    Connection conn,
    int characterId,
    long pointDelta,
    int receivableDelta,
    long nowMillis
) throws SQLException;
```

- **事务不变量**：
  - 必须复用外层已开启的 `BEGIN IMMEDIATE` 写事务连接 `conn`，不得在方法内自行 `commit` 或开启新连接。
  - 若外层通关/分级奖励事务回滚，`p12_exp_support_state` 变更必须同步回滚，保证经验与支援点数原子一致。
  - `pointDelta < 0` 或 `receivableDelta < 0` 或 `characterId <= 0` 会抛出 `BusinessRejectionException` 触发外层回滚；两者同时为 0 为无操作（no-op）。
- **幂等与防刷要求**：
  - 上游必须在自己的事件去重键（如 `character_exp_event` / 通关单次结算幂等键）校验通过后再调用 `recordExpSupportProgressInTx`，避免重复结算叠加 `receivable_count`。
- **提交后客户端同步**：
  - 事务提交成功后，若角色在线且 `receivableDelta > 0` 或 `pointDelta > 0`，上游应读取最新 `(point, received_count, receivable_count)` 并下发：
    - `P12TownConvenienceService.buildExpSupportCountChangedPush(newReceivableCount)`（`0x5B62`）
    - `P12TownConvenienceService.buildSyncExpSupportInfoPush(point, receivedCount, receivableCount)`（`0xFF30`）

---

## 2. `0x5018` 召唤 NPC 场景实例化契约（待场景/刷怪 PR 接线）

### 2.1 现状与缺口
- 道具扣减与限次已就绪：`P12TownParcelSupportService.summonNpcInTx` 在单事务内校验道具、日限次（`p12_npc_summon_daily`）、扣减道具并向 `p12_npc_summon_instance` 写入召唤记录，同时通过 `SUMMON_NPC_PUSH_KEY` 向在线客户端推送 `0xD66C`。
- 场景实体缺失：`p12_npc_summon_instance` 当前仅有 `INSERT`，尚无场景模块消费该表并向房间/玩家广播 `OP_CREATE_NPC (0x6D54)`。

### 2.2 表结构与消费契约
`p12_npc_summon_instance` 表字段（由 `P12TownParcelSupportService.SCHEMA_DDLS` 维护）：

| 列名 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `INTEGER PRIMARY KEY AUTOINCREMENT` | 召唤实例唯一单调递增 ID |
| `character_id` | `INTEGER NOT NULL` | 触发召唤的角色 ID |
| `npc_id` | `TEXT NOT NULL` | 来自 `summon_npc_items.tsv` 的 NPC 模板 ID |
| `item_id` | `TEXT NOT NULL` | 消耗的召唤道具 ID |
| `day_key` | `TEXT NOT NULL` | 召唤日期键（`YYYY-MM-DD`） |
| `daily_seq` | `INTEGER NOT NULL` | 当日第 N 次召唤序号 |
| `revive_limit` | `INTEGER NOT NULL` | 本次召唤关联的复活次数上限 |
| `summoned_at` | `INTEGER NOT NULL` | 召唤时间戳（Epoch ms） |

### 2.3 场景模块对接要求
后续场景/房间 PR 承接以下职责：
1. **消费与防重**：场景服务在事务提交后（或通过 `PostCommitSync` / 房间事件回调）按 `p12_npc_summon_instance.id` 消费新召唤记录；如需持久化消费态，应通过独立消费位点表或增量列（如 `spawned_at` / `consumed`）保证同一实例仅实例化一次，重启不重复刷怪。
2. **实体构造与广播**：根据 `npc_id` 从静态表解析 NPC 数值（复用 `NpcVitalSync` / `NpcVitalDao`）并分配房间内唯一 `NpcSerial`，通过 `NpcSpawnCodec.encode(...)` 构造 `OP_CREATE_NPC (0x6D54)` 帧下发给召唤者及同场景可见会话。
3. **门禁一致性**：仅在合法城镇/指定召唤房间内实例化；若提交后玩家已离开有效场景，不得伪造跨场景刷怪或吞掉异常，应记录告警并标记实例为未生效或按后续策略处理。

---

## 3. 边界与回滚声明
- 本契约文档对应的两部分生产接线均在独立跨模块 PR 中实施与验收。
- 当前 PR 不修改 `StageGradedRewardExp`、`StageGradedRewardStore`、`StageWaveRuntime`、`StageServiceNpcSync`、`EconomyPacketRouter`、`PetAndServantLifecycleService` 与 `MailService`。
