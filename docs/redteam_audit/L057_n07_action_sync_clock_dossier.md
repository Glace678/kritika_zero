# L057 红队审计附录（n07）：0x66DC 动作同步双时钟域隔离守卫与次日接线方案

## 1. 审计摘要

| 字段 | 内容 |
| --- | --- |
| 编号 | L057-n07 |
| 风险类型 | 双时钟域错配引发合法动作误杀 + 强执拉回包时间戳污染 |
| 影响目标 | `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L672-L744`（以及既有未接线胶囊 `L057_VillagePoseAuthorityGuard.java:L275-L278`） |
| 守卫胶囊 | `server-source/src/main/java/org/jfzr/redteam/guards/L057_ActionSyncClockGuard.java` |
| 实弹回归与模糊测试 | `server-source/src/test/java/org/jfzr/redteam/fuzz/L057_ActionSyncClockFuzzTest.java` |
| 隔离策略 | 严格遵守 L057 200 路全并发零冲突写锁，仅新增 3 个独占文件，零修改存量 `src/main/`、`src/test/` 及既有文档 |

---

## 2. 缺陷根因分析

在 `Glace678/kritika_zero` HEAD `c76e293b7` 中，AOI 移动上行包含三个不同语义的报文，但 `GameHandler.checkAndDispatchAoiMovement`（`GameHandler.java:L672-L744`）将两个不兼容的时钟域混入了同一条 `MovementConsistencyValidator` 毫秒时间轴：

1. **`OP_POSITION_SYNC (0xA8B2)`**：`decoded.timeStamp()` 为 `uint32` 单调毫秒值，`GameHandler.java:L693` 经 `Integer.toUnsignedLong(decoded.timeStamp())` 传入 `FairPlayReportBridge.checkPosition`。
2. **`OP_ACTION_SYNC (0x66DC)`**：协议层 `ConditionalMovementMessages.java:L94-L106` 与 AOI 解码层 `VillageMotionFields.java:L320-L341`（`requireFiniteTimeBits`）明确证实 `clientTime` 是 **IEEE-754 单精度浮点秒级时间戳的 32 位位模式**（如 `10.0f` 对应 `0x41200000 = 1,092,616,192`）。但 `GameHandler.java:L701` 直接对其调用 `Integer.toUnsignedLong(decoded.clientTime())` 并传入期望毫秒的 `FairPlayReportBridge.checkPosition`（`FairPlayReportBridge.java:L551-L612`）。
3. **既有未接线胶囊复制了同款错配**：`server-source/src/main/java/org/jfzr/redteam/guards/L057_VillagePoseAuthorityGuard.java:L275-L278` 在 `decodeAoiMovement` 中同样使用 `Integer.toUnsignedLong(a.clientTime())`。
4. **强执模式拉回包时间戳污染**：当 `FairPlayReportBridge.enforceReportsEnabled()` 为 `true` 时，`GameHandler.java:L730-L731` 直接将 `clientTs`（对于 `0x66DC` 实为浮点位模式）写入 `VillagePositionStream.encodePositionSync(..., (int) Math.max(0L, clientTs))` 拉回包的 `timeStamp` 字段。

### 实弹复现现象（`L057NewLeadsRepro`）

- 合法交错序列 `0xA8B2(10000ms) -> 0x66DC(10.0f) -> 0xA8B2(10050ms)`：`0x66DC` 将 `state.lastClientMs` 推高至 `1,092,616,192`，随后的合法 `0xA8B2(10050ms)` 立即触发 `CLOCK(weight=65, observed=-1.092606142E9)`。
- 纯 `0x66DC` 合法间隔 6.1 秒（`10.0f -> 16.1f`）：位模式从 `0x41200000` 跳变到 `0x4180CCCD`（差值 `6,343,885`），远超 `MovementConsistencyValidator` 的 6 秒窗口 `2.0 * dt + 500ms`，触发 `CLOCK(weight=100, observed=1039.64, allowed=2.0, hard=true)`。

---

## 3. 双时钟域隔离守卫契约（`L057_ActionSyncClockGuard`）

### 3.1 显式时钟域与不可变判定结果

- `ClockDomain` 枚举：
  - `POSITION_MS_U32`：`OP_POSITION_SYNC (0xA8B2)`，`uint32` 毫秒域；
  - `ACTION_SEC_F32`：`OP_ACTION_SYNC (0x66DC)`，`float32` 秒域；
  - `DIRECTION_NO_CLOCK`：`OP_DIRECTION_SYNC (0x1379)`，无时钟方向包。
- `ClockCheckResult(boolean dispatched, ClockDomain domain, Signal actionClockSignal, Signal positionSignal, long pullbackTimestampMs)`：显式分离动作时钟信号与位置校验信号，彻底消除 `0x66DC` 与 `0x1379` 语义混淆。

### 3.2 分类校验与分发流程

1. **`0xA8B2` (`POSITION_MS_U32`)**：
   - 调用 `VillagePositionStream.decodePositionSync(body)` 并校验 `serial`；
   - 以 `long posTsMs = Integer.toUnsignedLong(decoded.timeStamp())` 调用 `FairPlayReportBridge.checkPosition(db, session, pos, posTsMs)`；
   - 仅当 `positionSignal.allowedEvent()` 为 `true` 时更新会话的 `lastPositionTsMs`；
   - 放行后依次执行 `villagePositions.onMovementUplink(session, packet)` 与 `P12CombatReports.recordVerifiedPositionSync(session, pos, posTsMs)`。
2. **`0x66DC` (`ACTION_SEC_F32`)**：
   - 调用 `VillagePositionStream.decodeActionSync(body)` 并校验 `serial`；
   - 使用 `Float.intBitsToFloat(decoded.clientTime())` 解码为单精度浮点秒数 `clientTimeSec`；
   - 拒绝非有限值（线协议层触发 `Nonfinite` 契约）、负值（`< 0.0f`）或超大秒值（`> 1.0e12f`，防止转 `long` 毫秒溢出），直接拦截并返回违规信号；
   - 合法范围内按 `Math.round((double) clientTimeSec * 1000.0)` 转换为动作域毫秒，在 `WeakHashMap<Session, ActionClockState>` 隔离且按 `(characterId, villageEntry, currentStage, combatSector, stageRoom)` 自动重置上下文的独立状态机中校验：
     - 容忍 `<= 150ms` 短乱序（窗口上限 6 次）；
     - 拦截 `> 1000ms` 大回退，返回 `CLOCK(weight=65)`；
     - 6 秒滑动窗口推进超过 `2.0 * dt + 500ms` 返回 `CLOCK(weight=100, hard=true)`；
   - 动作时钟域通过后，再调用 `FairPlayReportBridge.checkPosition(db, session, pos, -1L)` 复用坐标边界、速度、飞行与地形校验而不污染 `FairPlayReportBridge` 的 `state.lastClientMs`；
   - 强执模式（`FairPlayReportBridge.enforceReportsEnabled() == true`）下触发拉回时，严格使用该会话已记录的合法 `lastPositionTsMs`（无记录时安全回退为 `0`），绝不写入浮点位模式。
3. **`0x1379` (`DIRECTION_NO_CLOCK`)**：
   - 调用 `VillagePositionStream.decodeDirectionSync(body)` 并校验 `serial`；
   - 以 `ClockDomain.DIRECTION_NO_CLOCK` 标记并调用 `FairPlayReportBridge.checkPosition(db, session, pos, -1L)`，保持既有行为不变。
4. **线协议 `Nonfinite` 异常**：
   - 捕获含 `"Nonfinite"` 的 `IllegalArgumentException` 时，沿用 `GameHandler.java:L711-L716` 契约调用 `FairPlayReportBridge.checkPosition(db, session, new float[] {Float.NaN, Float.NaN, Float.NaN}, -1L)` 并返回 `false`。

### 3.3 边界与协同说明

- **单精度浮点长时精度退化**：客户端长时运行后 `float32` 秒数（如 `100000.0f`）最低有效位约 `7.8ms`，守卫在独立动作域保留 `150ms` 短乱序容差与 `500ms` 窗口余量，足以吸收量化误差。
- **与未来 `n06` 静态冻结检测协同**：`0x66DC` 复检位置时传入 `-1L`，当前 `MovementConsistencyValidator.clock()` 不会误判冻结；后续若在 `FairPlayReportBridge` 接入 `L057_ClockSpeedhackGuard` 的静态冻结检测，接线时须按 `ClockDomain` 仅对 `POSITION_MS_U32` 推进毫秒时钟冻结计时器。
- **会话内存回收**：状态表采用 `WeakHashMap<Session, ActionClockState>` 并提供 `clearState(Session)` 显式清理入口。

---

## 4. 次日解除写锁后的 1 行接线补丁

次日解除 L057 零冲突写锁后，将 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L672-L744` 的 `checkAndDispatchAoiMovement` 方法体直接替换为单行委托：

```java
// server-source/src/main/java/org/jfzr/handler/GameHandler.java:L672-L744
public static boolean checkAndDispatchAoiMovement(
    org.jfzr.data.Database db,
    Session session,
    Packet packet,
    VillagePositionStream villagePositions,
    java.util.function.BiConsumer<Session, Packet> pullbackSender) {
  return org.jfzr.redteam.guards.L057_ActionSyncClockGuard.checkAndDispatchAoiMovement(
      db, session, packet, villagePositions, pullbackSender);
}
```

> **同步接线提示**：若后续启用既有未接线守卫胶囊 `server-source/src/main/java/org/jfzr/redteam/guards/L057_VillagePoseAuthorityGuard.java:L275-L278`，也必须同步将其中 `OP_ACTION_SYNC` 的 `Integer.toUnsignedLong(a.clientTime())` 替换为 `L057_ActionSyncClockGuard` 的双时钟域解析逻辑，避免重新引入 `float32` 位模式混用。

---

## 5. 实弹验证记录

1. **全量编译**：
   - 命令：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
   - 结果：退出码 `0`，`BUILD OK: 1850 sources, 5601 classes`，生成 `server-source/build/server.jar`。
2. **新建回归与模糊测试（默认模式 & 强执模式）**：
   - 默认模式：`java -cp ... org.jfzr.redteam.fuzz.L057_ActionSyncClockFuzzTest` -> 退出码 `0`，输出 `PASS: L057_ActionSyncClockFuzzTest`。
   - 强执模式：`java -Djfzr.p9.enforceReports=true -cp ... org.jfzr.redteam.fuzz.L057_ActionSyncClockFuzzTest` -> 退出码 `0`，输出 `PASS: L057_ActionSyncClockFuzzTest`。
   - 覆盖 7 组确定性用例：交错发包零误杀、纯 `0x66DC` 6.1s 零告警、恶意变速 `CLOCK(100, hard=true)` 与大回退 `CLOCK(65)`、异常浮点（`-1.0f` / `1e20f` / `NaN` / `+Infinity`）安全拦截、`0x1379` 域隔离、强执拉回包时间戳保护（先前 `0xA8B2` 毫秒值与无记录回退 `0`）、换角/切图上下文自动重置与 200 轮混合模糊序列（0% 误杀 + 100% 恶意检出）。
3. **相邻回归验证**：
   - 命令：`java -cp ... org.jfzr.redteam.fuzz.MovementTeleportFuzzTest`
   - 结果：退出码 `0`，输出 `PASS: MovementTeleportFuzzTest (T06 + bounds + fuzz)`，无回归失败。
