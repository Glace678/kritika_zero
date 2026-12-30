# L023 四重命中门禁与假连击背离风控接线清单

本清单定义 `org.jfzr.expansion.l023` 模块向既有战斗、房间生命周期与风控底盘挂载的最小 2 行注册点。按低爆炸半径原则，本次交付保持所有既有核心类零侵入，后续合入主链路时按以下 4 处锚点最小挂载即可。

## 1. 权威命中四重门禁挂载：`StageProjectileContact.java`

- **锚点位置**：`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java:L653-L668`（`finishProjectileContact`，在 `StageTargetDamage.damageTarget(...)` 返回 `remainingHealth >= 0.0` 且确认 `fromPlayer` 之后）。
- **最小 2 行注册**：
  ```java
  var l023Attempt = new L023StyleHitGate.HitAttempt(attackerSerial, targetSerial, hpBeforeMonster, remainingHealth < 0.0, clientSession.isTrialMentor(targetSerial), authoritativeDamage, skillId, skillCooldownMs, now / 1_000_000L, castId, hitSegment, basicAttack);
  l023StyleGuard.recordAuthoritativeHit(clientSession.characterId(), clientSession.dungeonRunId(), l023Attempt, System.currentTimeMillis());
  ```
- **玩家受击同步**（同文件 `L668-L671`）：
  ```java
  l023StyleGuard.recordPlayerDamaged(clientSession.characterId(), clientSession.dungeonRunId());
  ```

## 2. 客户端战斗上报假连击/SSS 背离校验：`P12CombatReports.java`

- **锚点位置**：
  - `server-source/src/main/java/org/jfzr/feature/P12CombatReports.java:L366`（`OP_HIT_EVENT_OPT`）
  - `server-source/src/main/java/org/jfzr/feature/P12CombatReports.java:L418`（`OP_UPDATE_DPS`）
  - `server-source/src/main/java/org/jfzr/feature/P12CombatReports.java:L640-L645`（`OP_DAMAGE`）
- **最小 2 行注册**（对客户端上报宣称的连击/段位执行核验，并强制以服务端权威结算值为准）：
  ```java
  var settlement = l023StyleGuard.reconcileClientReport(session.characterId(), session.dungeonRunId(), claimedCombo, claimedRank, clientTimestampMs, nowMs);
  state.authoritativeStyleRank = settlement.authoritative().peakRank();
  ```
- **副本失败清理**（同文件 `L411-L417` `OP_STAGE_FAIL`）：
  ```java
  l023StyleGuard.onStageLeaveOrTransfer(session.characterId(), session.dungeonRunId());
  ```

## 3. 跨图、退图与切角色强清零：`StageRoom.java`

- **锚点位置**：`server-source/src/main/java/org/jfzr/session/StageRoom.java:L155-L159`（`retireWavesOnOwner()`，以及 `Session` 退图/换房/切角色销毁旧 `StageRoom` 入口）。
- **最小 2 行注册**（弥补 `StageCombatCoordinator.java:L59-L65` `resetSector` 未清零 `maxCombo` 的缺陷，杜绝跨图继承 `SSS`）：
  ```java
  l023StyleGuard.onStageLeaveOrTransfer(owner.characterId(), owner.dungeonRunId());
  ```
  角色切换或断线时调用角色级重载清理全部残留副本会话：
  ```java
  l023StyleGuard.onStageLeaveOrTransfer(owner.characterId());
  ```

## 4. 风控背离信号接入：`FairPlayReportBridge.java`

- **锚点位置**：`server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java:L557-L597`（`recordSignal`）与 `L610-L646`（`recordReadOnlyRiskSignal`）。
- **最小 2 行注册**（复用 `L023StyleAntiCheatGuard.fairPlayEngineSink(...)` 或将 `RiskAuditRecord.signal()` 直接转入只读风险累进管线）：
  ```java
  var l023Guard = new L023StyleAntiCheatGuard(record -> FairPlayReportBridge.recordReadOnlyRiskSignal(db, session, state, record.characterId(), session.account(), record.signal()));
  ```
  离线单测或数据库不可用时可直接注入 `L023StyleAntiCheatGuard.fairPlayEngineSink(engine, decisions::add)`，回调若抛异常将自动降级写入内存审计账本，不阻塞主战斗线程。
