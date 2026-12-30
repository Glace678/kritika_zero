# L010 扩展接线清单：按业务日分片且断线即停的在线活动状态机

本文档记录 `org.jfzr.expansion.l010` 扩展模块的接线挂载点与回归口径对齐说明。
为遵守 200 路零冲突硬文件锁，本提交**未直接修改** `GameHandler.java`、`P12OnTimeAndPeriodEventService.java`、`P12EventSessionService.java` 与 `DailyTimer.java`。

## 1. 新增模块与数据表

- `org.jfzr.expansion.l010.L010OnTimeSessionGuard`
  - 独立状态表：`l010_ontime_daily_state (character_id, event_key, business_day_cst, status, session_token, started_mono_ns, accumulated_seconds, updated_at, PRIMARY KEY (character_id, event_key, business_day_cst))`
  - 规则：只读调用 `DailyGrants.businessDay(Instant)` 对齐 `DailyTimer` 的 `06:00 CST` 业务日边界；单日累计上限钳制在 `86400` 秒；严禁修改 `DailyTimer.java`。
- `org.jfzr.expansion.l010.L010ExpansionRouter`
  - 拦截 9 条 P12 在线/保活/周期/生效活动路由（`0x486D`、`0x78AA`、`0x0ABE`、`0x3243`、`0xD55C`、`0x0AC7`、`0x566E`、`0x58BC`、`0x920A`）。
  - 统一以当日 `business_day_cst` 分片核算在线时长，并通过 `p12_event_period_claim` 主键 `INSERT OR IGNORE` 与 `game_character` CAS / `RewardInventory.give` 在单次 `runAtomic(true)` 事务内原子发奖。

## 2. GameHandler 连接与断线钩子挂载

### 2.1 断线钩子（`GameHandler.java:L705-L724` `cleanupOnlineModesOnDisconnect`）

在 `cleanupOnlineModesOnDisconnect(Session session)` 中追加断线结算暂停钩子：

```java
// 位于 GameHandler.cleanupOnlineModesOnDisconnect(Session session) 中现有 runDisconnectCleanup 列表末尾：
String sessionToken = session.id();
runDisconnectCleanup(
    "l010_ontime",
    characterId,
    () -> org.jfzr.expansion.l010.L010OnTimeSessionGuard.onDisconnect(dao, characterId, sessionToken));
```

说明：
- 断线时按单调时钟（`started_mono_ns`）原子结算当前会话真实在线秒数，并置 `status='PAUSED'`、`session_token=''`、`started_mono_ns=0`。
- 离线空窗期不再产生任何在线时长增量；若断线恰好晚于 `06:00 CST` 日切点，前一日分片累计自动封顶至前一日 `06:00 CST` 边界且不超过 `86400` 秒。

### 2.2 登录 / 选角进入游戏钩子（`GameHandler` 选角进服完成处）

在角色绑定 `session.characterId()` 并进入游戏世界后调用 `onConnect`：

```java
// 位于 GameHandler 选角进服并确认 characterId > 0 后：
P12WaveStateDao l010Dao = new P12WaveStateDao(this.ctx.database(), this.endgameLane);
org.jfzr.expansion.l010.L010OnTimeSessionGuard.onConnect(
    l010Dao, session.characterId(), session.id());
```

说明：
- **正常断线重连**：自动恢复当日 `business_day_cst` 的 `PAUSED` 行至 `ACTIVE`（绑定新 `session_token` 与当前 `started_mono_ns`），从断线前累计秒数平滑续计，不回退也不计入离线时间。
- **服务端异常宕机/重启**：对所有残留旧 `session_token` 的孤儿 `ACTIVE` 行按旧记录 `updated_at` 封顶结算（不计任何停机/离线空窗）并置 `status='PAUSED'`。

## 3. P12 活动路由拦截挂载

### 3.1 `P12EventSessionService.java:L559-L577` `handleEvent`

在 `handleEvent(...)` 委托 `P12OnTimeAndPeriodEventService.handleDefault(...)` 之前插入 `L010ExpansionRouter.tryHandleP12(...)`（将当前 `Session` 或 `(characterId, session.id())` 传入）：

```java
// 位于 P12EventSessionService.handleEvent(...) 中 P12OnTimeAndPeriodEventService.handleDefault 之前：
if (org.jfzr.expansion.l010.L010ExpansionRouter.tryHandleP12(
    stateDao, session, opcode, packet, overrides)) {
  return;
}
```

## 4. 既有回归用例口径对齐提示（重要）

- **受影响用例**：`server-source/src/test/java/org/jfzr/feature/P12LoopC11EventRegression.java:L276-L285`
- **基线旧行为**：该用例在 Day 1 累计 120 秒并领奖后，将时钟直接拨至 `2026-06-02 06:00:01 CST`（次日 0 秒在线），直接请求 `0x0AC7`（`EVT_ONTIME_1` tier 1，`min_online_seconds=120`）并断言 `Result == 0`（复用昨日累计秒数免累计直接领奖）。
- **挂载 L010 后的新口径**：
  - `EVT_PERIOD_1`（`min_online_seconds=0`）跨过 `06:00 CST` 后仍可在次日直接领奖（`Result == 0`）。
  - `EVT_ONTIME_1`（`min_online_seconds=120`）跨过 `06:00 CST` 后切入 `2026-06-02` 新业务日分片，累计秒数归零；**0 秒申请领奖必须被拒绝（`Result == 1`）**，需在次日重新激活并真实在线累计满 120 秒后方可领奖。
- **接线时动作**：在将 `L010ExpansionRouter.tryHandleP12` 正式接入 `P12EventSessionService` 的同一集成提交中，同步将 `P12LoopC11EventRegression.java:L276-L285` 对齐为：① 先断言次日 0 秒请求 `EVT_ONTIME_1` tier 1 返回 `Result == 1`；② 次日重新激活并推进 120 秒在线时长后再断言 `0x0AC7` 返回 `Result == 0`。

## 5. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 编译并运行新增生命周期与并发跨日验收套件：
java -ea -cp "server-source/build/server.jar:server-source/build/test-classes:app/lib/*" \
  org.jfzr.expansion.l010.L010OnTimeLifecycleTest
```
