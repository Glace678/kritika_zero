# L023 服务端权威华丽度实时导演、结算仲裁与 FairPlay 风控总路由接线清单

> **基线对齐声明**：本清单精确对齐当前主干 `c76e293b7`，已消除多 PR 拼接残留的双轨单例冲突、过期行号、`exHit=false` 硬编码、不存在的 `state` 字段赋值以及对 `FairPlayReportBridge` 私有方法的非法跨包调用。
> **并发隔离声明**：L023 所有业务与测试代码均位于独占路径 `server-source/src/main/java/org/jfzr/expansion/l023/` 与 `server-source/src/test/java/org/jfzr/expansion/L023*.java`，**零修改存量共享 `.java` 或 Astra 禁区文件**。

---

## 1. 模块组成与单一门面拓扑

| 类名（`org.jfzr.expansion.l023`） | 单一入口 / 角色 | 职责说明 |
| :--- | :--- | :--- |
| `L023AuthoritativeStyleTracker` | `L023AuthoritativeStyleTracker.shared()` | 按 `(characterId, runId)` 隔离的服务端权威华丽度实时状态机（4096 LRU），只读复用 `StyleDirectorEngine` |
| `L023StyleSettlementBridge` | `L023StyleSettlementBridge.shared()` | 通关结算权威评级仲裁与线协议映射（`SSS -> "SS"`），按 `(characterId, runId)` 幂等冻结不可变 `SettlementVerdict` |
| `L023FairPlayRiskSink` | `L023FairPlayRiskSink.shared()` / `sharedGuard(db)` | 基于 `FairPlayRiskRegistry` 公开 API（`engineFor` / `persist`）的风控落盘适配器；数据库为空或只读时优雅降级为内存账本与结构化日志 |
| `L023StyleAntiCheatGuard` | 通过 `L023FairPlayRiskSink.sharedGuard(db)` 统一持有 | 四重命中门禁（`L023StyleHitGate`）、假连击/SSS 背离检测与客户端时钟异常审计 |
| `L023HardenedStyleEvaluator` | 无状态纯数学求值器（可独立调用） | 有界滑窗（容量 `10`）、指数复读归零、单调时钟衰减与受击 fail-closed 扣分核 |

---

## 2. 存量挂载锚点与精确 2 行注册代码

### 接线点 A：战斗命中与受击热路径（`StageProjectileContact.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java:L694,L717,L727`
  - `L694`：`finishProjectileContact(...)` 签名已直接提供 `boolean exHit` 参数，必须透传真实 `exHit`（禁止硬编码 `false`）。
  - `L717`：`StageCombatCoordinator.recordPlayerHit(room, now);` 下方插入 2 行：
    ```java
    org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordSessionHit(
        clientSession, skill, authoritativeDamage, airborne, toughnessBroken, counter, back, exHit, now);
    ```
  - `L727`：`StageCombatCoordinator.recordPlayerDamaged(room);` 下方插入 2 行：
    ```java
    org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordSessionDamaged(
        clientSession, hpBefore > 0.0 ? Math.max(0.0, hpBefore - remainingHealth) : 30.0, now);
    ```
- **精准闪避 / 招架扩展钩子**（可选，在闪避/招架校验通过处调用）：
  ```java
  org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordEvent(
      session.characterId(), session.dungeonRunId(), session.villageEntry(),
      org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType.PERFECT_EVADE, skillCode, now);
  ```

---

### 接线点 B：通关结算权威评级仲裁（`StageSettlementSync.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L55-L58`（`open(Session session)` 结算组装点，替换 `L57` 的 `String rank = displayRank(prior, metrics);`）：
  ```java
  var l023Verdict = org.jfzr.expansion.l023.L023StyleSettlementBridge.shared().arbitrate(session, metrics, System.nanoTime());
  String rank = prior != null ? prior.rank() : (l023Verdict.validRun() ? l023Verdict.wireGrade() : displayRank(null, metrics));
  ```
- **零侵入契约**：
  - 不向 `ActorReportState` 或 `Session` 新增字段，直接使用 `L023StyleSettlementBridge.SettlementVerdict` 不可变结果驱动 `rank` 下发至 `prepareAtomicOpen(...)`（`L58`）与 `publishClear(...)`（`L71`）。
  - `l023Verdict.authoritativeRank()` 与 `l023Verdict.economyTier()` 保留完整 `D -> SSS` 服务端权威评级；`l023Verdict.wireGrade()` 自动将 `SSS` 映射为 `"SS"` 以保持 `StageSettlementCodec` / `StageSettlementDao` 线协议兼容。
  - 同一 `(characterId, runId)` 重复触发 `arbitrate(...)` 时返回冻结裁决（`duplicateSettlement == true`），杜绝重复加分或清图后衰减污染。

---

### 接线点 C：客户端战斗上报假连击/时钟背离校验与失败清零（`P12CombatReports.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java:L387,L436,L447,L828`
  - `L387`（`OP_HIT_EVENT_OPT`）、`L447`（`OP_UPDATE_DPS`）、`L828`（`OP_DAMAGE`）上报背离核验（精确 2 行，仅做权威审计与风控上报，不写入不存在的 `state` 字段）：
    ```java
    var l023Guard = org.jfzr.expansion.l023.L023FairPlayRiskSink.sharedGuard(db);
    l023Guard.reconcileClientReport(session.characterId(), session.dungeonRunId(), claimedCombo, claimedRank, clientTimestampMs, System.currentTimeMillis());
    ```
  - `L436`（`OP_STAGE_FAIL`）副本失败即时清零（精确 2 行）：
    ```java
    org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().resetRun(session.characterId(), session.dungeonRunId());
    org.jfzr.expansion.l023.L023FairPlayRiskSink.sharedGuard(db).onStageLeaveOrTransfer(session.characterId(), session.dungeonRunId());
    ```

---

### 接线点 D：跨图、退图与切角色强清零（`StageRoom.java`）

- **真实锚点**：`server-source/src/main/java/org/jfzr/session/StageRoom.java:L177`（`retireWavesOnOwner()`，内部委托 `L182` `retireDeparting()`）：
  ```java
  org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().resetSession(owner);
  org.jfzr.expansion.l023.L023FairPlayRiskSink.sharedGuard().onStageLeaveOrTransfer(owner.characterId());
  ```
- **可选补充**（`StageLifecycleRouter.java` 返回主城或切换角色清理结算缓存时）：
  ```java
  org.jfzr.expansion.l023.L023StyleSettlementBridge.shared().clearCharacterVerdicts(session.characterId());
  ```

---

### 接线点 E：FairPlay 风控公开 API 落盘适配（`L023FairPlayRiskSink.java`）

- **公开 API 约束**：
  - `FairPlayReportBridge.java:L1292`（`recordSignal`）与 `FairPlayReportBridge.java:L1398`（`recordReadOnlyRiskSignal`）均为 `private static`，严禁跨包调用。
  - `L023FairPlayRiskSink` 严格基于 `FairPlayRiskRegistry.java:L78`（`public static engineFor(Database, String, long, Policy)`）与 `FairPlayRiskRegistry.java:L263`（`public static persist(Database, String, long, FairPlayEnforcementEngine)`）将 `L023StyleAntiCheatGuard.RiskAuditRecord` 落盘至 `p9_fairplay_risk_state`。
  - 如需在协议上行入口附加只读阶段/频控观察，可调用公开入口 `FairPlayReportBridge.java:L712`（`public static checkProtocolMessage(...)`）。
- **显式按会话 / 按库装配示例**（2 行）：
  ```java
  var l023Sink = org.jfzr.expansion.l023.L023FairPlayRiskSink.forDatabase(db, ignoredCharId -> session.account());
  var l023Guard = new org.jfzr.expansion.l023.L023StyleAntiCheatGuard(l023Sink);
  ```
- **降级契约**：当 `db == null`、只读快照（`db.isReadOnlySnapshot()`）或数据库异常/未初始化时，`L023FairPlayRiskSink` 优雅降级为内存计数（`degradedCount()`）+ 有界内存审计账本（`degradedRecords()`，上限 `512`）+ 结构化告警日志，绝不抛出未捕获异常阻断战斗热路径。

---

## 3. 边界兜底与一键回滚开关

| 参数 / 边界场景 | 行为契约 |
| :--- | :--- |
| `runId == null` 或空白 | 拒绝写入并保守返回 `StyleRank.D / 0.0`（`validRun == false`） |
| `villageEntry == true`（城镇会话） | 拒绝写入并保守返回 `StyleRank.D / 0.0`，不记录主城动作 |
| `characterId <= 0` | 拒绝写入并保守返回 `StyleRank.D / 0.0`；风控适配器安全回退 `owner=1L` |
| `authoritativeDamage <= 0` 或 `NaN` | 忽略无效命中，不增加连击与华丽度 |
| 同一 `runId` 重复结算 | 返回首次冻结的 `SettlementVerdict`，标记 `duplicateSettlement = true` |
| `db == null` 或风控表不可写 | `L023FairPlayRiskSink` 降级记录内存账本与结构化日志，零异常阻断 |

JVM 一键热回滚开关：

```bash
# 默认启用（缺省值 true）
-Djfzr.expansion.l023.enabled=true

# 紧急回滚：关闭华丽度追踪，结算桥自动退回 RunMetrics 原生评级路径
-Djfzr.expansion.l023.enabled=false
```

---

## 4. 构建与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l023-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L023WiringContractTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023StyleDirectorLifecycleTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023StyleMathAndClockRedTeamTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023StyleRedTeamDefenseTest.java

java -Xmx256m -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" org.jfzr.expansion.L023WiringContractTest
java -Xmx256m -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" org.jfzr.expansion.L023StyleDirectorLifecycleTest
java -Xmx256m -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" org.jfzr.expansion.L023StyleMathAndClockRedTeamTest
java -Xmx256m -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" org.jfzr.expansion.L023StyleRedTeamDefenseTest
```
