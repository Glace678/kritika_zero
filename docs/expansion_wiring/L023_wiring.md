# L023 风格评分加固内核接线说明

## 1. 默认委托关系

- `L023AuthoritativeStyleTracker` 默认委托 `org.jfzr.expansion.l023.L023HardenedStyleEvaluator` 执行核心风格评分演算、单调时钟衰减与受击 fail-closed 扣分。
- 本模块严格遵守 200 路硬文件锁，不修改存量 `org.jfzr.feature.zenith.StyleDirectorEngine` 与 `org.jfzr.feature.zenith.LoopG13ZenithEndgameRegression`。

## 2. 权威输入与核心契约

| 入口方法 | 参数与约束 | 输出不变量 |
| --- | --- | --- |
| `initialState()` | 无参 | 返回 `score=0.0`、`rank=D`、`lastValidHitNanos=0L`、`hasValidHit=false` 的初始状态 |
| `recordHit(current, skillId, category, nowNanos)` | `category` 非空；`nowNanos` 必须取自服务端 `System.nanoTime()`，严禁采信客户端时间戳 | 仅当单调时钟合法时推进宽限锚点并记录滑窗（容量 `10`）；同技能连续复读按 `0.5^(streak-1)` 衰减并在第 6 次起严格归 `0.0`；时钟倒退/溢出时记录 `ClockRiskSignal` 且不刷新宽限期 |
| `applyDecay(current, nowNanos)` | `nowNanos` 取自服务端单调纳秒时钟 | `elapsedMs <= 1500ms` 保持分数；超过 `1500ms` 按 `12.0/s` 衰减并安全钳制至 `0.0/D`（清零滑窗）；时钟倒退/溢出触发风控信号并执行 fail-closed 衰减，杜绝冻结宽限期 |
| `applyDamagePenalty(current, penaltyPoints[, nowNanos])` | 遇 `NaN`、`±Infinity` 或 `<= 0.0` 触发 fail-closed | 清零 `noDamageBonus`，按 `DEFAULT_HEAVY_DAMAGE_PENALTY (30.0)` 扣分并保证非 `D` 评级立即跌落至少 1~2 个段位，严禁静默免扣 |
| `StyleState.toStyleReport()` | 无参 | 输出全有限且钳制于 `[0.0, 100.0]` 的 `StyleDirectorEngine.StyleReport` 兼容视图 |

## 3. 动作分类与防宏规则

- `ActionCategory` 覆盖：`BASIC`、`SKILL`、`AIRBORNE_CHASE`、`SUPER_ARMOR_BREAK`、`PERFECT_EVADE`、`PERFECT_PARRY`、`EX_SKILL`。
- 单技能复读或仅 1 个进攻技能配防御宏（滑窗样本 `>= 3` 且不同进攻技能 `<= 1`）时，抑制连携加成、无伤加成累计与高评级刷分。
- 交替衔接普攻、技能、浮空追击、破霸、闪避/招架与 EX 技时，触发香农熵增益、连携加成与无伤加成，沿原版 `D -> C -> B -> A -> S -> SS -> SSS` 曲线平滑晋升。

## 4. 验证入口

- 红队边界与数学回归测试：`org.jfzr.expansion.L023StyleMathAndClockRedTeamTest`
- 存量基线回归测试：`org.jfzr.feature.zenith.LoopG13ZenithEndgameRegression`

---

<!-- Merged from PR #866 -->

# L023 服务端权威华丽度实时导演与通关结算桥接 — 最小化总路由接线清单

> **并发隔离声明**：本 PR 严格遵循 200 路全并发零冲突硬文件锁约束，所有业务与测试代码均位于独占目录
> `server-source/src/main/java/org/jfzr/expansion/l023/` 与
> `server-source/src/test/java/org/jfzr/expansion/L023StyleDirectorLifecycleTest.java`，
> **未修改任何存量共享 `.java` 或 Astra 禁区文件**。本文档供次日统一合入总路由时一键接线使用。

---

## 1. 最小化 2 行总路由接线点

### 接线点 A：战斗命中与受击热路径（`StageProjectileContact.java`）

目标位置：`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java` 的 `finishProjectileContact(...)`（约 `L664` 与 `L670`）：

```java
// 1) 在 StageCombatCoordinator.recordPlayerHit(room, now); 下方插入 1 行：
org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordSessionHit(
    clientSession, skill, authoritativeDamage, airborne, toughnessBroken, counter, back, false, now);

// 2) 在 StageCombatCoordinator.recordPlayerDamaged(room); 下方插入 1 行：
org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordSessionDamaged(
    clientSession, hpBefore > 0.0 ? Math.max(0.0, hpBefore - remainingHealth) : 30.0, now);
```

- **EX 技与精准闪避/招架扩展钩子**：在 `0xA99E (OP_USE_SKILL)` 消耗 EX 槽分支将 `exSkill` 置为 `true`，或在闪避/招架校验通过处调用：
  ```java
  org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().recordEvent(
      session.characterId(), session.dungeonRunId(), session.villageEntry(),
      L023AuthoritativeStyleTracker.StyleEventType.PERFECT_EVADE, skillCode, now);
  ```

### 接线点 B：通关结算权威评级仲裁（`StageSettlementSync.java`）

目标位置：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java` 的 `open(Session session)`（约 `L56-L58`）：

```java
// 替换 String rank = displayRank(prior, metrics); 为以下 2 行权威仲裁调用：
var l023Verdict = org.jfzr.expansion.l023.L023StyleSettlementBridge.shared()
    .arbitrate(session, metrics, System.nanoTime());
String rank = prior != null ? prior.rank() : (l023Verdict.validRun() ? l023Verdict.wireGrade() : displayRank(null, metrics));
```

- **线协议兼容性保证**：`l023Verdict.authoritativeRank()` 与 `economyTier()` 保留完整 `D → SSS` 服务端权威评级（可用于日志、称号与经济层），而 `l023Verdict.wireGrade()` 自动将 `SSS` 映射为原版线协议支持的 `"SS"`，确保 `StageSettlementCodec` 与 `StageSettlementDao` 翻牌/奖励表零破坏。
- **幂等防重入**：同一 `(characterId, runId)` 重复触发 `arbitrate(...)` 时直接返回冻结裁决（`duplicateSettlement == true`），不重复发放无伤加成或受清图后衰减影响。

### 可选接线点 C：退图 / 跨图 / 掉线一键清零（`StageLifecycleRouter.java`）

在离开副本、返回主城（`OP_RETURN_VILLAGE`）或角色切换清理路径调用：

```java
org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.shared().resetSession(session);
org.jfzr.expansion.l023.L023StyleSettlementBridge.shared().clearCharacterVerdicts(session.characterId());
```

> 即使未接入点 C，`L023AuthoritativeStyleTracker` 在同一角色进入新 `runId` 时也会自动驱逐旧 `runId` 状态，且容器上限锁定 `4096` 条 LRU，确保不会跨本残留 `SSS` 或发生内存泄漏。

---

## 2. 调用参数与边界兜底契约

| 参数 / 边界场景 | 行为契约 |
| :--- | :--- |
| `runId == null` 或空白 | 拒绝写入并保守返回 `StyleRank.D / 0.0`（`validRun == false`） |
| `villageEntry == true`（城镇会话） | 拒绝写入并保守返回 `StyleRank.D / 0.0`，不记录主城动作 |
| `characterId <= 0` | 拒绝写入并保守返回 `StyleRank.D / 0.0` |
| `authoritativeDamage <= 0` 或 `NaN` | 忽略无效命中，不增加连击与华丽度 |
| 同一 `runId` 重复结算 | 返回首次冻结的 `SettlementVerdict`，标记 `duplicateSettlement = true` |
| 中途掉线重连 / 切换副本 | `resetSession` 一键清零；新 `runId` 自动覆盖驱逐旧局，拒绝继承上局 `SSS` |

---

## 3. 一键回滚开关（零代码热回退）

通过 JVM 启动参数控制全模块开关：

```bash
# 默认启用（缺省值 true）
-Djfzr.expansion.l023.enabled=true

# 紧急回滚：关闭华丽度追踪，结算桥自动退回 RunMetrics 原生评级路径
-Djfzr.expansion.l023.enabled=false
```

---

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l023-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L023StyleDirectorLifecycleTest.java
java -Xmx256m \
  -cp "/tmp/l023-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L023StyleDirectorLifecycleTest
```
