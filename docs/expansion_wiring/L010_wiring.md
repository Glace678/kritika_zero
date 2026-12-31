# L010 单调时钟 0x28CC 在线计费与防变速齿轮引擎挂载说明

## 1. 模块定位与零冲突文件锁边界

- 实现类：`org.jfzr.expansion.l010.L010ConnectionTimeService`
- 独立持久化表：`l010_connection_time_ledger (character_id, business_day_cst, daily_seconds, total_seconds, last_save_epoch_ms, PRIMARY KEY (character_id, business_day_cst))`
- 零冲突文件锁：本模块不修改 `GatewayBusinessRequests.java`、`ClientUplinkTable.java`、`P12OnTimeAndPeriodEventService.java` 或 `DailyTimer.java`；保持 `0x28CC (10444)` 官方不回包语义（`disposition = 0`）。
- 日切口径：只读对齐 `DailyGrants.businessDay(Instant)`（06:00 CST 日切），跨日自动切分新行，`daily_seconds` 从 0 重新累计且单日封顶 `86400` 秒，`total_seconds` 跨日连续延续。

## 2. 服务端挂载点

| 生命周期 / 协议事件 | 建议挂载位置 | 调用方法 | 说明 |
| --- | --- | --- | --- |
| 角色进入会话（登录/选角完成） | 会话激活入口（`GameContext` / `Session` 登录完成回调） | `l010ConnectionTimeService.onSessionLogin(characterId)` | 初始化该角色当前会话单调水位（`lastAckNano = nanoTime()`, `carryNanos = 0`, `businessDayCst`），确保离线时段不计入在线时长。 |
| 收到 C2S `0x28CC (10444)` `EventSystem::RequestConnectionTimeSave` | 网关/游戏服上行分派（原 `GatewayBusinessRequests` `case 10444` 旁路或游戏服 `ClientUplinkTable` 处理器） | `l010ConnectionTimeService.handleConnectionTimeSave(characterId, packet)` | 以服务端单调时钟计算真实流逝秒数并钳制客户端增量 `acceptedSec = min(max(0, clientDelta), serverElapsedSec)`，仅按已消费秒数推进水位；**不向客户端回包**（`noReply == true`）。 |
| 会话断开 / 角色登出 | 会话关闭清理回调（`channelInactive` / 登出路径） | `l010ConnectionTimeService.onSessionDisconnect(characterId)` | 先按纯服务端单调时钟结算最后一段在线增量并落盘，再移除内存水位；重连后从已落盘秒数平滑续计，不回退、不倍增。 |
| 角色动态属性回填 / 在线奖励门槛校验 | 角色动态包构建（`RoleProtocolDefaults` / `RoleDynamicNativeCodec` 中的 `DailyPlayingSecondsInKeepConnectionEvent` 与 `StackPlayingSecondsInKeepConnectionEvent`）或活动领奖校验 | `l010ConnectionTimeService.queryDailyOnlineSeconds(characterId)` 与 `l010ConnectionTimeService.queryTotalOnlineSeconds(characterId)` | 纯只读查询当日在线秒数与历史总在线秒数，不触发建表写操作，兼容只读快照库。 |

## 3. 构造与生命周期建议

```java
// 生产环境：默认使用 System::nanoTime 与 Clock.systemUTC()
L010ConnectionTimeService connectionTimeService = new L010ConnectionTimeService(database);
connectionTimeService.ensureSchema(); // 可在启动阶段幂等建表，写路径亦会自动幂等兜底
```

## 4. 防作弊不变量

1. **单调时钟权威**：流逝时长仅由 `System.nanoTime()` 差值与亚秒余数 `carryNanos` 计算，系统墙钟前后跳变不影响计费增量。
2. **变速齿轮钳制**：无论客户端虚报多大增量，单次入账严格不超过服务端单调流逝秒数。
3. **亚秒余数无损推进**：高频亚秒发包保留 `carryNanos`，既不因向上取整膨胀，也不因截断吞秒。
4. **溢出与日上限防护**：所有累加使用 `Math.addExact`，单日严格封顶 `86400` 秒。

---

<!-- Merged from PR #964 -->

# L010 Period Event Reward Hardening — Expansion Wiring Guide

## Overview
`org.jfzr.expansion.l010` provides a self-contained, zero-conflict hardening layer for `EventSystem::RequestPeriodEventsReward` that closes all three baseline gaps without modifying locked P12/P4 core files:

1. **Dual-Opcode & Dual-Format Compatibility (`L010EventWireCodec`)**:
   - Accepts both `0x40B8` (`opcodes.csv:L429` authoritative hash) and `0x566E` (legacy `P12OnTimeAndPeriodEventService` opcode).
   - Decodes both native bounded `EventIds` arrays (`tag=34494`, `type=14652`, `<= 64` items, optional trailing `u32` tier) and legacy single `wstring` (+ optional `u32` tier).
   - Encodes S2C `SendEventsRewardFailed (0x2DA1 / 11681)` strictly matching `p12_s2c_catalog.tsv:L272` (`EventIds|array|34494|14652`).
2. **In-Transaction Window Check & Dual-Scope Deduplication (`L010PeriodEventRewardService` + `L010PeriodEventLedger`)**:
   - Every event claim executes inside `P12WaveStateDao.runAtomic(true, ...)` and calls `P12EventConfigStore.isEventActiveInTx(conn, eventKey, P12EventConfigStore.monotonicNowMillis(clock.millis()))`.
   - Independent ledger table `l010_period_event_claim(scope_key, event_key, reward_tier, business_day_cst, claimed_at, PRIMARY KEY (scope_key, event_key, reward_tier, business_day_cst))` enforces `ACC:<accountId>` (account-wide) or `CHR:<characterId>` (character-scoped) deduplication based on `l010_period_event_scope`.
   - Reward amounts/items are read strictly from `p12_event_reward_config` with zero hardcoded values.
3. **Strict Stock Readiness Pre-Check & Full Rollback**:
   - Verifies `P12StockSaveBridge.isEnabled()`, stock `game_character` row/wallet readiness, and all 5 stock inventory tables prior to committing any claim row.
   - Any missing table, disabled bridge, wallet overflow, or `RewardInventory.Full` throws `BusinessRejectionException`, rolling back the entire transaction (0 dangling claim rows, 0 swallowed rewards).
4. **Unified `0x2DA1` Failure Push**:
   - Every rejection branch appends `SendEventsRewardFailed (0x2DA1)` to `WorldBossQueries.PUSH_PACKETS_KEY` (P12 channel) or sends directly via `GameContext.sendPacket` / `Consumer<Packet>` (P4 channel).

## Wiring Integration Points

### 1. P12 Wave Router / Event Session Integration
When integrating into `P12EventSessionService` or `P12WaveRouter`:
```java
if (L010PeriodEventRewardService.supports(opcode)) {
  return L010PeriodEventRewardService.defaultInstance()
      .handle(stateDao, characterId, accountId, opcode, packet, overrides);
}
```
- `P12WaveRouter.emitPushPackets` automatically flushes `overrides.get(WorldBossQueries.PUSH_PACKETS_KEY)` to `replySink`.
- `P12StockSaveBridge.STOCK_GOLD_SYNC_KEY` and `P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY` are populated in `overrides` whenever rewards succeed.

### 2. P4 Direct Session Handler Integration
When integrating into a P4 handler with `GameContext` and `Session`:
```java
if (L010PeriodEventRewardService.supports(packet.opcode())) {
  L010PeriodEventRewardService.defaultInstance()
      .handleP4(gameContext, session, stateDao, packet);
  return;
}
```
- Failed event IDs are pushed directly via `gameContext.sendPacket(session, failedPushPacket)`.

### 3. Configuring Account-Level vs Character-Level Period Events
```java
L010PeriodEventRewardService.configureEventScope(
    stateDao, "EVENT_KEY_ACCOUNT_WIDE", L010PeriodEventRewardService.ClaimScope.ACCOUNT);
```
Events without an explicit row in `l010_period_event_scope` default to `ClaimScope.CHARACTER` (`CHR:<characterId>`).

## Verification
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l010-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L010PeriodEventRewardTest.java
java -ea -cp "/tmp/l010-test-classes:server-source/build/classes:server-source/src/main/resources:app/lib/*" \
  org.jfzr.expansion.L010PeriodEventRewardTest
```

---

<!-- Merged from PR #972 -->

# L010 扩展模块次日一键挂载清单（0x4719 路由与同号方向隔离）

## 1. 背景与根因摘要

- `server-source/src/main/resources/opcodes.csv:L474-L475` 证实 `0x4719` 同时对应：
  - **S2C**: `Apple::Protocol::FromServer::ActorSystem::DpsStageInfosChange`（`p12_s2c_catalog.tsv:L72`，线格式 `StageId|wstring;DpsPoint|u64`，当前源码 0 处发送）
  - **C2S**: `Apple::Protocol::ToServer::DailyTodoSystem::RequestResetDailyTodo`（空载荷）
- 全表不存在 `0x27E2`。存量 `P4FeatureRouter.java:L37-L38` 与 `DailyMissionSync.java:L209,L229` 误绑幽灵号 `0x27E2`，导致真实客户端发送的 C2S `0x4719` 落入 `unregistered` 通道被丢弃。
- 本次变更在独占包 `org.jfzr.expansion.l010` 下实现完整 `0x4719` 上行闭环，零修改任何存量共享文件。

## 2. 次日一键挂载步骤

### 2.1 在 `P4FeatureRouter.register` 末尾挂载 L010 路由器

在 `server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java` 中导入 `org.jfzr.expansion.l010.L010ExpansionRouter`，并在 `register(RequestGroup.Registrar target)` 方法末尾追加 **1 行注册代码**：

```java
target.bind("progression.daily.l010", Scope.SOLO, guarded(L010ExpansionRouter::tryHandle), L010ExpansionRouter.p4Opcodes());
```

### 2.2 替换幽灵号 `0x27E2` 的核对要点

1. **`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java:L37-L38`**
   - 将 `progression.daily` 的绑定列表从 `0xff4c, 0xd3da, 0x1537, 0x27e2` 精简为 `0xff4c, 0xd3da, 0x1537`，避免继续暴露不存在的幽灵号 `0x27e2`。
   - 保持既有 `0xFF4C`（接受一次性任务）、`0xD3DA`（领取任务/日宝箱）、`0x1537`（领取周奖励）行为完全不变。
2. **`server-source/src/main/java/org/jfzr/feature/DailyMissionSync.java:L209,L229-L233`**
   - 同步移除 `tryHandle` 中的 `0x27e2` 判定与分支（以及不再被引用的私有 `handleResetDailyTodo`），由 `L010ExpansionRouter` + `L010DailyTodoResetHandler` 独占承接 `0x4719`。
3. **`server-source/src/test/java/org/jfzr/handler/ZenithDispatchRegression.java:L34`**
   - 将冻结的 `SOLO` 集合中的 `0x27e2` 替换为 `0x4719`，确保 65536 全空间分派断言与真实路由表一致。
4. **C2S / S2C 同号方向隔离核对**
   - 确认 `0x4719` **仅**出现在 C2S 上行路由器 `L010ExpansionRouter` 中。
   - 确认 `server-source/src/main/resources/native_scalar_schema.tsv` 与任何 S2C 解码器中均未错误注册 `0x4719`，保证未来若启用 S2C `ActorSystem::DpsStageInfosChange (0x4719)` 出站推送时与 C2S 上行通道零串台。

## 3. 挂载后验证清单

挂载完成后按顺序执行以下构建与回归命令：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

编译并运行核心分派与日常任务回归（确保 classpath 包含 `server-source/build/classes` 及 `app/lib/*`）：

- `org.jfzr.handler.ZenithDispatchRegression`
- `org.jfzr.expansion.L010DailyTodoResetTest`
- `org.jfzr.feature.DailyWeeklyMissionRewardsRegression`
- `org.jfzr.feature.DailyTimerResetPushRegression`

## 4. 回滚方案

- 若挂载后需要立即回滚，仅需删除 `P4FeatureRouter.register` 中新增的 1 行 `progression.daily.l010` 绑定（并恢复 `0x27e2` 或移除独占目录 `server-source/src/main/java/org/jfzr/expansion/l010/`）。
- 本扩展模块不引入任何新数据库表或结构变更，回滚零数据副作用。

---

<!-- Merged from PR #1011 -->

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
