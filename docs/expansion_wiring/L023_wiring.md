# L023 统一权威华丽度导演管道与门面接线说明

> **并发隔离声明**：本模块严格遵守 200 路全并发零冲突硬文件锁，所有生产与测试代码均位于独占目录
> `server-source/src/main/java/org/jfzr/expansion/l023/` 与
> `server-source/src/test/java/org/jfzr/expansion/L023*Test.java`，
> **未修改任何存量共享 `.java` 或 Astra 禁区文件**。本文档供总路由一键挂载使用。

---

## 1. 单一权威管道与唯一标尺

`org.jfzr.expansion.l023` 内部已收敛为单一权威状态机与统一门面 `L023StyleDirectorFacade`：

- **唯一标尺**：全局唯一采用 `StyleDirectorEngine.StyleRank`（`D / C / B / A / S / SS / SSS`）、分数范围 `[0.0, 100.0]`、宽限期 `DECAY_GRACE_MS = 1500L` 与衰减速率 `DECAY_POINTS_PER_SEC = 12.0`。已彻底移除 `L023StyleAntiCheatGuard` 旧私有的 `0..1400+` 分制与重复枚举。
- **单一执行链路**：
  ```text
  L023StyleDirectorFacade (统一入口门面)
    ├── L023AuthoritativeStyleTracker (按 characterId+runId 隔离的运行态容器)
    │     └── L023StyleRunState
    │           ├── 1) L023StyleHitGate (存活/无敌/真实正伤/单调时钟/冷却/去重四重门禁)
    │           └── 2) L023HardenedStyleEvaluator (唯一评分演算、防宏指数衰减、受击 fail-closed 与单调时钟衰减)
    ├── L023StyleAntiCheatGuard (共享同一 Tracker，读取前强制衰减、假连击/SSS 背离与 FairPlay 风控桥接)
    └── L023StyleSettlementBridge (共享同一 Tracker，幂等冻结通关裁决与 SSS→SS 线协议兼容映射)
  ```
- **五个标准动作**：
  1. 命中记录：`recordHit(...)` / `recordSessionHit(...)` / `recordEvent(...)`
  2. 受击扣分：`recordDamaged(...)` / `recordSessionDamaged(...)`（遇 `NaN`/`±Infinity`/`<= 0` 执行 fail-closed 扣分并永久清除无伤标记）
  3. 空闲/查询快照：`snapshot(...)`（读取前强制执行单调时钟衰减，禁止时钟倒拨冻结宽限）
  4. 客户端结算对账与权威仲裁：`reconcileClientReport(...)` / `arbitrateSettlement(...)` / `reconcileAndArbitrate(...)`
  5. 副本退图/失败/跨图清零：`resetRun(...)` / `clearCharacter(...)` / `resetSession(...)`（同步清零 Tracker、AntiCheatGuard 与 SettlementBridge 冻结裁决）

---

## 2. 最小化总路由接线点

### 接线点 A：战斗命中与受击热路径（`StageProjectileContact.java`）

目标位置：`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java` 的 `finishProjectileContact(...)`（约 `L653-L671`）：

```java
// 1) 玩家命中怪物（通过四重门禁 + 加固评分内核）：
var l023Attempt = new org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt(
    attackerSerial, targetSerial, hpBeforeMonster, remainingHealth < 0.0,
    clientSession.isTrialMentor(targetSerial), authoritativeDamage,
    skillId, skillCooldownMs, now / 1_000_000L, castId, hitSegment, basicAttack);
org.jfzr.expansion.l023.L023StyleDirectorFacade.shared()
    .recordHit(clientSession.characterId(), clientSession.dungeonRunId(), l023Attempt, now / 1_000_000L);

// 2) 玩家受击扣分（fail-closed 扣分并清除无伤）：
org.jfzr.expansion.l023.L023StyleDirectorFacade.shared()
    .recordSessionDamaged(clientSession, hpBefore > 0.0 ? Math.max(0.0, hpBefore - remainingHealth) : 30.0, now);
```

### 接线点 B：客户端上报假连击/SSS 对账与副本失败清零（`P12CombatReports.java`）

目标位置：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java`（`OP_HIT_EVENT_OPT` / `OP_UPDATE_DPS` / `OP_DAMAGE` / `OP_STAGE_FAIL`）：

```java
// 客户端上报对账（读取前强制衰减，服务端权威值覆盖客户端自报）：
var reconciled = org.jfzr.expansion.l023.L023StyleDirectorFacade.shared()
    .reconcileClientReport(session.characterId(), session.dungeonRunId(), claimedCombo, claimedRank, clientTimestampMs, nowMs);
state.authoritativeStyleRank = reconciled.authoritative().peakRank();

// 副本失败（OP_STAGE_FAIL）一键清零：
org.jfzr.expansion.l023.L023StyleDirectorFacade.shared()
    .resetRun(session.characterId(), session.dungeonRunId());
```

### 接线点 C：通关结算权威评级仲裁（`StageSettlementSync.java`）

目标位置：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java` 的 `open(Session session)`（约 `L56-L58`）：

```java
var l023Verdict = org.jfzr.expansion.l023.L023StyleDirectorFacade.shared()
    .arbitrateSettlement(session, metrics, System.nanoTime());
String rank = prior != null ? prior.rank() : (l023Verdict.validRun() ? l023Verdict.wireGrade() : displayRank(null, metrics));
```

- `l023Verdict.authoritativeRank()` 与 `economyTier()` 保留完整 `D → SSS` 服务端权威评级；`wireGrade()` 自动将 `SSS` 映射为 `"SS"` 保持线协议兼容。

### 接线点 D：退图 / 跨图 / 切角色一键清零（`StageRoom.java` / `StageLifecycleRouter.java`）

```java
org.jfzr.expansion.l023.L023StyleDirectorFacade.shared().resetSession(session);
```

### 接线点 E：风控信号上报桥接（`FairPlayReportBridge.java`）

构造自定义 `L023StyleDirectorFacade` 时传入 `RiskAuditRecord` 回调，或复用 `L023StyleAntiCheatGuard.fairPlayEngineSink(engine, decisions::add)`，回调异常时自动降级写入内存审计账本，不阻塞主战斗线程。

---

## 3. 一键回滚开关（零代码热回退）

```bash
# 默认启用（缺省值 true）
-Djfzr.expansion.l023.enabled=true

# 紧急回滚：关闭 L023 追踪，结算桥自动退回 RunMetrics 原生评级路径
-Djfzr.expansion.l023.enabled=false
```

---

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l023-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L023StyleMathAndClockRedTeamTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023StyleDirectorLifecycleTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023StyleRedTeamDefenseTest.java \
  server-source/src/test/java/org/jfzr/expansion/L023UnifiedPipelineEndToEndRedTeamTest.java

for cls in \
  org.jfzr.expansion.L023StyleMathAndClockRedTeamTest \
  org.jfzr.expansion.L023StyleDirectorLifecycleTest \
  org.jfzr.expansion.L023StyleRedTeamDefenseTest \
  org.jfzr.expansion.L023UnifiedPipelineEndToEndRedTeamTest; do
  LC_ALL=C.UTF-8 java -ea -Xmx256m \
    -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" \
    "$cls"
done
```
