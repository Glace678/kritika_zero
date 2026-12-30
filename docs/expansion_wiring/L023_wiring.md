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
