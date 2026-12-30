# L010 每日待办扩展接线说明（`org.jfzr.expansion.l010`）

## 1. 模块清单（零冲突文件锁范围）
- `server-source/src/main/java/org/jfzr/expansion/l010/L010DailyTodoConfig.java`：有界加载 `Common/Database/DailyTodo/DailyTodoSupportInfo.xml` 的 `MaxUserResetCount`、金币/重置券扣费与每日槽位配置，缺表时安全降级为拒绝重置。
- `server-source/src/main/java/org/jfzr/expansion/l010/L010DailyTodoWireCodec.java`：实现 S2C `0x0E58 (ActiveDailyTodoChanged)` 原生编解码器（对齐 `p12_s2c_catalog.tsv:L245`：`PlayerId|wstring;ChangeConditions|array|12906|14652`）及 `0x8671`、`0x0069` 辅助编码。
- `server-source/src/main/java/org/jfzr/expansion/l010/L010DailyTodoStore.java`：事务内 SQLite 读写辅助（操作既有 `p4_daily_mission`、`p4_daily_counter`、`p4_daily_evidence` 与 `game_character`，零新增迁移）。
- `server-source/src/main/java/org/jfzr/expansion/l010/L010DailyTodoPool.java`：规则资格判定、进度匹配与基于 `(owner, period, resetIndex)` 的确定性候选池重抽算法。
- `server-source/src/main/java/org/jfzr/expansion/l010/L010DailyTodoResetService.java`：原子扣费重抽、`0xD3DA` 双向通道强过滤批量领奖与统一 `0x0E58` 推送。

## 2. 协议与路由挂载点（集成阶段接线）
在集成路由（如 `P4FeatureRouter` / `DailyMissionSync`）中挂载以下入口：

| 方向 | Opcode | 原生消息名 | 挂载调用 | 下发包序列 |
| --- | --- | --- | --- | --- |
| C2S | `0x4719` | `RequestResetDailyTodo` | `l010Service.tryHandle(ctx, session, packet)` | `0x8671` -> `0x0069` -> `0x0E58`（成功时） |
| C2S | `0xD3DA` | `RequestDailyTodoComplete` | `l010Service.tryHandle(ctx, session, packet)` | 奖励包 -> `0x5584` -> `0x0069` -> `0x0E58` |

> 说明：`L010DailyTodoResetService` 的 `0xD3DA` 处理在单写事务与单次 `DailyGrants.businessDay` 快照内执行，严格强制 `missionType == 1` 仅允许 `ONCE`、`missionType == 2` 严禁 `ONCE`。

## 3. 强化 / 继承与副本进度事件生产者钩子
无需修改存量强化模块即可按需接入进度上报，在强化/继承结算成功且拥有服务端权威事件 ID（`eventId`）后调用：

```java
// 1) 尝试强化成功后（对应 DailyTodoInfo.xml 的 AttemptEnhanceCount）：
l010Service.recordProgressAndPush(
    gameContext,
    clientSession,
    characterId,
    "enhance:" + enhanceReceiptId,
    DailyMissionRules.Event.ATTEMPT_ENHANCE,
    "*");

// 2) 强化继承成功后（对应 DailyTodoInfo.xml 的 InheritEnhanceCount）：
l010Service.recordProgressAndPush(
    gameContext,
    clientSession,
    characterId,
    "inherit:" + inheritReceiptId,
    DailyMissionRules.Event.INHERIT_ENHANCE,
    "*");

// 3) 副本通关结算成功后（对应 StageClearCount）：
l010Service.recordProgressAndPush(
    gameContext,
    clientSession,
    characterId,
    "clear:" + dungeonRunId,
    DailyMissionRules.Event.STAGE_CLEAR,
    stageId);
```

## 4. 回滚路径
- 移除路由层与强化/副本生产者对 `L010DailyTodoResetService` 的调用行即可完全恢复旧链路。
- 本扩展完全复用既有 `p4_daily_mission`、`p4_daily_counter`、`p4_daily_evidence` 表结构，不产生任何不可逆数据库迁移。
