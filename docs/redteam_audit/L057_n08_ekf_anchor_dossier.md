# L057 红队审计与接线档案（N08）：EKF 遥测锚点隔离与算术异常即时重同步

## 1. 审计摘要

| 字段 | 内容 |
| --- | --- |
| 编号 | L057-N08 |
| 缺陷类别 | 遥测状态机污染 / EKF 锚点未隔离 + `ArithmeticException` 后粘性误报 |
| 影响目标 | `server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java`（`checkPosition` L588-L597、`samplePositionTelemetry` L1480-L1522） |
| 守卫胶囊 | `server-source/src/main/java/org/jfzr/redteam/guards/L057_EkfAnchorIsolationGuard.java` |
| 实弹回归与模糊测试 | `server-source/src/test/java/org/jfzr/redteam/fuzz/L057_EkfAnchorIsolationFuzzTest.java` |
| 并发隔离策略 | 严格遵守 L057 200 路全并发零冲突写锁，仅新增 3 个独占路径，零改动存量业务与测试文件 |

---

## 2. 根因代码定位

在 `Glace678/kritika_zero` 提交 `c76e293b7` 中，存在两处联动缺陷导致单帧极端有限被拒坐标引发后续连续合法步行逐帧粘性 `DISCONTINUITY(85)` 误报：

### 2.1 缺陷一：被拒原始坐标 `vec` 直接送入 `samplePositionTelemetry` 初始化/更新 EKF（`FairPlayReportBridge.java:L588-L597`）

```java
// FairPlayReportBridge.java:L588-L597（存量缺陷路径）
} else {
  state.highRisk = true;
}
if (telemetrySamplingEnabled() || state.highRisk) {
  Signal telemetrySignal = samplePositionTelemetry(session, state, vec, nowMs);
  if (!telemetrySignal.allowedEvent() && signal.allowedEvent()) {
    signal = telemetrySignal;
    state.highRisk = true;
  }
}
```

- 生产默认配置下 `telemetrySamplingEnabled()` 为 `false`（`FairPlayReportBridge.java:L252-L255`），正常移动时 `state.telemetry` 为 `null`。
- 当单帧极端有限非法坐标（如 `(1e10f, 0, 0)`）被 `validator.observe` 拒收为 `GEOMETRY(85)` 后，第 589 行置 `state.highRisk = true`，第 592 行直接将被拒原始坐标 `vec`（而非已授权基线 `prevAccepted`）传入 `samplePositionTelemetry`。
- `samplePositionTelemetry` 在 `state.telemetry == null` 时调用 `startNewTelemetryEpoch`（L1541-L1547）或 `resyncTelemetryState`（L1555-L1559），直接将 `MotionFilter` 锚点钉在缩放后的被拒位置 `(1e8, 0, 0)`，违背 `MotionFilter.java:L1,L12` 仅消费已授权运动样本的不变量。

### 2.2 缺陷二：`samplePositionTelemetry` 捕获 `ArithmeticException` 后未重同步 EKF 锚点（`FairPlayReportBridge.java:L1516-L1521`）

```java
// FairPlayReportBridge.java:L1516-L1521（存量缺陷路径）
} catch (ArithmeticException ex) {
  double intervalSec = Math.max(0.016, (eventNanos - state.telemetryLastEventNanos) * 1e-9);
  state.telemetryLastEventNanos = Math.max(state.telemetryLastEventNanos, eventNanos);
  state.telemetryLastReceiptNanos = Math.max(state.telemetryLastReceiptNanos, receiptNanos);
  recordExtremeMotion(state, intervalSec, 0.0, 0.0, ex);
  return recordTelemetryArithmeticAnomaly(state, ex);
}
```

- 后续 50ms 间隔的合法步行 `(1, 0, 0)` 至 `(4, 0, 0)` 进入 `MotionFilter.observe`（`MotionFilter.java:L186-L200`）时，由于 EKF 锚点仍停留在 `(1e8, 0, 0)`，后验速度超过 `MAX_POSTERIOR_SPEED`（`1e6`）抛出 `ArithmeticException("Rejected unstable EKF velocity")` 且不提交状态更新。
- 与独立遥测入口 `recordTelemetrySample`（`L1070-L1075` 调用 `handleExtremeMotionException`，`L1741-L1757` 执行 `recordExtremeMotionTail` + `resetMotionEpoch` + `resetTelemetryClock`）不同，`samplePositionTelemetry` 仅推进时间戳并返回 `DISCONTINUITY(85)`，未重同步 EKF 锚点；只要玩家持续移动（间隔未超过 1.9 秒静默重锚阈值 `L1502-L1505`），后续每一帧合法步行都将持续触发粘性 `DISCONTINUITY(85)` 误报。

---

## 3. 守卫胶囊不变量契约

`server-source/src/main/java/org/jfzr/redteam/guards/L057_EkfAnchorIsolationGuard.java` 为无跨会话共享可变状态的 `public final` 工具类，确立两项不变量：

1. **不变量 1（被拒坐标隔离与预锚决策）**
   - 入口：`decideTelemetryInput(boolean signalAllowed, boolean telemetryActive, boolean streamInitialized, Vec rawPos, Vec prevAccepted, double positionScale)`
   - 契约：
     - `telemetryActive == false` 或 `positionScale` 非有限/非正时返回 `SKIP`；
     - 仅当 `telemetryActive && signalAllowed` 且 `rawPos` 缩放后全有限时返回 `OBSERVE_ACCEPTED(rawPos.scale(positionScale))`；
     - 当 `signalAllowed == false` 时严禁返回 `OBSERVE_ACCEPTED` 或引用 `rawPos`；仅在 `telemetryActive && !streamInitialized` 且 `prevAccepted` 非空且缩放后全有限时返回 `INIT_ANCHOR_ONLY(prevAccepted.scale(positionScale))`，否则返回 `SKIP`（覆盖 `prevAccepted == null` 首帧即被拒与已初始化流后的普通被拒帧）。
2. **不变量 2（算术异常即时重同步与 `HORIZON` 边界防护）**
   - 入口：`resyncAnchorAfterArithmeticException(ObservationStream stream, Vec lastAcceptedScaledPos, long eventNanos, LongConsumer resetClockCursor)`
   - 契约：
     - 校验 `stream != null` 且 `lastAcceptedScaledPos` 非空且全有限，否则返回 `SKIPPED_INVALID_INPUT`；
     - 保留原极端运动统计与 `Signal(Kind.DISCONTINUITY, weight=85, ...)` 上报契约；
     - 若 `stream.monitor().observations() >= SequentialMonitor.HORIZON`，返回 `REQUIRES_NEW_EPOCH`（携带 `reviewFlagged` 与 `safeEpochNanos`），由调用方先归档并重建新 epoch，避免突破 `HORIZON` 抛 `IllegalStateException`；
     - 否则立即执行 `stream.recordExtremeMotionTail()`、`stream.resetMotionEpoch(lastAcceptedScaledPos, Vec.ZERO, safeEpochNanos)` 并通过 `resetClockCursor.accept(safeEpochNanos)` 对齐 `telemetrySeq` 与事件/接收时间戳游标，返回 `RESYNCED`。
3. **孤立演练状态机**：内置 `GuardedTelemetrySession`（无跨会话共享状态），完整封装两项不变量、1.9s 停顿静默重锚与 `HORIZON` 归档重建闭环，供单测与次日接线验证复用。

---

## 4. 次日解除零冲突锁后的两处精确 1 行接线方案

解除零冲突锁后，仅需在 `server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java` 两处接入守卫胶囊，不改动任何协议包结构、数据库模式或对外公共方法签名：

### 4.1 接线点 A：`FairPlayReportBridge.checkPosition`（`L591-L597`）

将无条件传入 `vec` 替换为按 `L057_EkfAnchorIsolationGuard.decideTelemetryInput(...)` 分发（仅 `OBSERVE_ACCEPTED` 观测当前坐标，`INIT_ANCHOR_ONLY` 仅以 `prevAccepted` 初始化/预锚，`SKIP` 跳过）：

```java
// 替换前（FairPlayReportBridge.java:L591-L597）：
// if (telemetrySamplingEnabled() || state.highRisk) {
//   Signal telemetrySignal = samplePositionTelemetry(session, state, vec, nowMs);
//   if (!telemetrySignal.allowedEvent() && signal.allowedEvent()) {
//     signal = telemetrySignal;
//     state.highRisk = true;
//   }
// }

// 替换后（接入不变量 1 决策分发）：
var telemetryDecision =
    org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.decideTelemetryInput(
        signal.allowedEvent(), telemetrySamplingEnabled() || state.highRisk, state.telemetry != null, vec, prevAccepted, TELEMETRY_POSITION_SCALE);
if (telemetryDecision.action() == org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.TelemetryAction.INIT_ANCHOR_ONLY) {
  startNewTelemetryEpoch(state, telemetryDecision.scaledPos(), Math.max(1L, nowMs) * 1_000_000L);
} else if (telemetryDecision.action() == org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.TelemetryAction.OBSERVE_ACCEPTED) {
  Signal telemetrySignal = samplePositionTelemetry(session, state, vec, prevAccepted, nowMs);
  if (!telemetrySignal.allowedEvent() && signal.allowedEvent()) {
    signal = telemetrySignal;
    state.highRisk = true;
  }
}
```

### 4.2 接线点 B：`FairPlayReportBridge.samplePositionTelemetry`（`L1516-L1521`）

在 `catch (ArithmeticException ex)` 中补齐与 `recordTelemetrySample`（`L1070-L1075` -> `handleExtremeMotionException`，`L1741-L1757`）对称的锚点重同步，使用最后合法缩放坐标 `safeAnchorScaledPos`（`prevAccepted != null ? prevAccepted.scale(TELEMETRY_POSITION_SCALE) : Vec.ZERO`）：

```java
// 替换前（FairPlayReportBridge.java:L1516-L1521）：
// } catch (ArithmeticException ex) {
//   double intervalSec = Math.max(0.016, (eventNanos - state.telemetryLastEventNanos) * 1e-9);
//   state.telemetryLastEventNanos = Math.max(state.telemetryLastEventNanos, eventNanos);
//   state.telemetryLastReceiptNanos = Math.max(state.telemetryLastReceiptNanos, receiptNanos);
//   recordExtremeMotion(state, intervalSec, 0.0, 0.0, ex);
//   return recordTelemetryArithmeticAnomaly(state, ex);
// }

// 替换后（接入不变量 2 即时重同步，兼容 HORIZON 边界）：
} catch (ArithmeticException ex) {
  double intervalSec = Math.max(0.016, (eventNanos - state.telemetryLastEventNanos) * 1e-9);
  recordExtremeMotion(state, intervalSec, 0.0, 0.0, ex);
  Vec safeAnchorScaledPos = prevAccepted != null ? prevAccepted.scale(TELEMETRY_POSITION_SCALE) : Vec.ZERO;
  var resync = org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.resyncAnchorAfterArithmeticException(
      state.telemetry, safeAnchorScaledPos, eventNanos, epoch -> resetTelemetryCursor(state, epoch));
  if (resync.status() == org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.ResyncStatus.REQUIRES_NEW_EPOCH) {
    archiveIfReviewed(state);
    startNewTelemetryEpoch(state, safeAnchorScaledPos, resync.epochNanos());
    org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.resyncAnchorAfterArithmeticException(
        state.telemetry, safeAnchorScaledPos, resync.epochNanos(), epoch -> resetTelemetryCursor(state, epoch));
  }
  return recordTelemetryArithmeticAnomaly(state, ex);
}
```

### 4.3 保留不变的既有行为与回滚方式

- **本轮零冲突锁内**：直接删除本批新增的 3 个独占文件即可零副作用回滚。
- **次日接线后保持不变的行为**：
  1. 被拒坐标仍正常返回 `validator.observe` 原始信号（如 `GEOMETRY(85)`、`TELEPORT`、`FLIGHT`）并置 `state.highRisk = true` 及调用 `recordSignal`；
  2. 全局遥测开启（`telemetrySamplingEnabled() == true`）的合法移动采样与 `HORIZON` 归档流程不变；
  3. 超过 1.9 秒停顿的静默重锚路径（`L1502-L1505`）不变；
  4. `ArithmeticException` 当帧仍递增 `telemetryAnomalyCount`、记录极端运动尾事件并返回 `DISCONTINUITY(85)`，不吞错也不伪造 `Signal.OK`。

---

## 5. 实弹验证命令与结果

### 5.1 全量编译打包

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

实测输出（退出码 `0`）：

```text
BUILD OK: 1850 sources, 5604 classes
/app/kritika_zero/server-source/build/server.jar
```

### 5.2 独立实弹回归与模糊测试

```bash
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l057-n08-test-classes \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L057_EkfAnchorIsolationFuzzTest.java

java -cp "/tmp/l057-n08-test-classes:server-source/build/classes:app/lib/*" \
  org.jfzr.redteam.fuzz.L057_EkfAnchorIsolationFuzzTest
```

实测输出（退出码 `0`）：

```text
WARN  [main] o.j.f.FairPlayReportBridge - [fairplay] extreme motion rejected by EKF (count=1): Rejected unstable EKF velocity
WARN  [main] o.j.f.FairPlayReportBridge - [fairplay] position telemetry filter anomaly escalated to DISCONTINUITY (count=1): Rejected unstable EKF velocity
WARN  [main] o.j.f.FairPlayReportBridge - [fairplay] position telemetry filter anomaly escalated to DISCONTINUITY (count=2): Rejected unstable EKF velocity
WARN  [main] o.j.f.FairPlayReportBridge - [fairplay] position telemetry filter anomaly escalated to DISCONTINUITY (count=3): Rejected unstable EKF velocity
WARN  [main] o.j.f.FairPlayReportBridge - [fairplay] position telemetry filter anomaly escalated to DISCONTINUITY (count=4): Rejected unstable EKF velocity
PASS [S1]: Baseline reproduced 4/4 sticky DISCONTINUITY(85) after (1e10f,0,0)
PASS [S2]: Invariant 1 isolated (1e10,0,0) and kept 4/4 walk frames Signal.OK
PASS [S3]: Normal reject zero-pollution, null-baseline & NaN/Inf guards verified
PASS [S4]: Invariant 2 ArithmeticException resync & HORIZON boundary verified
PASS [S5]: 200-round fuzz verified (rejected=73, walk=79, pause=23, anomalyRecovered=25)
PASS: L057_EkfAnchorIsolationFuzzTest (all 5 scenarios verified)
```

| 场景 | 验收结论 | 覆盖重点 |
| --- | --- | --- |
| S1 存量缺陷基线复现 | PASS | 默认 `telemetrySampling=false` 下 `(1e10f,0,0)` 返回 `GEOMETRY(85)`，随后 4 帧 50ms 合法步行均复现粘性 `DISCONTINUITY(85)` |
| S2 不变量 1 隔离验证 | PASS | `(1e10f,0,0)` 仅触发 `INIT_ANCHOR_ONLY` 并以 `prevAccepted=(0,0,0)` 锚定，后续 4 帧合法步行全部 `Signal.OK`、创新量有限、异常计数为 0 |
| S3 普通被拒零污染与边界 | PASS | 已建流后普通瞬移被拒返回 `SKIP` 且 EKF 位置/速度零拉偏；`prevAccepted == null` 首帧被拒返回 `SKIP`；`NaN`/`Infinity` 与溢出缩放均安全拦截 |
| S4 不变量 2 异常重同步与 HORIZON | PASS | 授权流内触发 `ArithmeticException` 当帧如实上报 `DISCONTINUITY(85)` 并重同步游标，随后 50ms 步行立即恢复 `Signal.OK`；`HORIZON` 满载返回 `REQUIRES_NEW_EPOCH` 不抛 `IllegalStateException` |
| S5 200 轮确定性混合模糊 | PASS | 固定种子混合极端被拒、普通超速被拒、停顿 > 1.9s 与异常恢复（73 拒收 / 79 步行 / 23 停顿 / 25 异常恢复），零污染且 100% 恢复 |
