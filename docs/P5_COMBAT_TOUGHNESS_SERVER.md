# 五期 S07：服务端多段韧性衰减、防无限硬直锁死与狂暴恢复技术报告

**报告日期**：2026-12-09  
**负责模块**：`kritika_zero`（`org.jfzr.combat.p5.*`、`P5CombatToughnessTest`、`p5_combat_feel_e2e.py`）  
**关联客户端报告**：`kritika123/docs/P5_ACTION_COMBAT_FEEL.md`

## 一、设计目标与无冲突集成契约

1. **零侵入包隔离**：全部新增服务端逻辑独立封装于 `org.jfzr.combat.p5` 包内，不直接改动既有 `ToughnessEngine.java`、`CombatFeedbackSync.java` 或 `StageCombatState.java`。
2. **一行代码对接阶段 2 主干**：`MultiStageToughnessController` 直接实现 `org.jfzr.protocol.combatstate.ToughnessHook` 接口。阶段 2 主代理仅需在房间战斗初始化时调用：
   ```java
   stageCombatState.registerToughnessHook(new MultiStageToughnessController());
   ```
   即可自动接管刷怪多段韧性注册（`onNpcRegistered`）、分段破防易伤倍率放大（`adjustToughnessMultiplier`）、权威受击削韧与硬直递减（`onHitAccepted`）、领主转阶段重置（`onBossPhaseTransition`）以及扇区切换清理（`onSectorReset`）。
3. **只读数据库与零拷贝纪律**：`P5ReadOnlySdbBridge` 强制以 `jdbc:sqlite:file:/var/tmp/kritika_work/runtime/jfzr.db?mode=ro`（`SQLITE_OPEN_READONLY`）访问权威 SDB 表，绝不触发 WAL 写事务或复制 866 MiB 库文件。

## 二、核心模块架构（`org.jfzr.combat.p5`）

### 2.1 `ToughnessTierPolicy`：多段韧性槽与品阶分层策略

对照原版 `ToughnessGaugeInfo.xml` 四阶护盾图标阈值（木 `2500` / 铁 `5000` / 银 `10000` / 金 `1000000`）与 `NpcGaugeUnitValueByLevelInfo.xml`（149 级单位曲线），按怪物权威品阶建立分段破防门控策略：

| 敌人品阶 | 韧性分段数 | 各段槽占比 | 分段破防易伤倍率 | 分段虚弱窗口 | 段间恢复霸体保护 | 连续硬直上限 (次数 / 累计时长) | 狂暴削韧减免 / 攻速增益 |
|---|---:|---|---|---|---:|---|---:|
| `NORMAL` | 1 段 | `100%` | `1.15x` | `1.8s` | `0.40s` | `18 次 / 5400ms`（$\gamma=0.92$） | `0.85x / 1.10x` |
| `ELITE / NAMED` | 2 段 | `45% / 55%` | `1.20x -> 1.38x` | `2.2s -> 4.0s` | `0.65s` | `12 次 / 4200ms`（$\gamma=0.88$） | `0.78x / 1.15x` |
| `BOSS` | 3 段 | `30% / 35% / 35%` | `1.18x -> 1.32x -> 1.55x` | `2.5s -> 3.5s -> 5.5s` | `0.90s` | `8 次 / 3200ms`（$\gamma=0.84$） | `0.70x / 1.22x` |

### 2.2 `MultiStageToughnessController`：多段门控削韧与原生协议同步

- **分段门控防秒跨段（Stage-Gate Overflow Clamping）**：单次高倍率爆发伤害击穿当前第 $s$ 段韧性槽时，严格在当前段归零处截断并触发第 $s$ 段破防虚弱窗口，防止单包跨段跳过中间破防反馈；窗口到期后自动推进至第 $s+1$ 段并赋予短暂段间转换霸体保护（`stageTransitionImmunityNanos`）。
- **终段大破防（Final Groggy Collapse）与狂暴恢复**：Boss 第 3 段韧性击穿后进入 `5.5s` 的 `1.55x` 终段大虚弱窗口（`finalStageGroggy = true`）；恢复时回满全部三段韧性并联动 `BossStunlockGuard.triggerBerserkRecovery` 开启 `8.0s` 狂暴强化期。
- **1:1 原生削韧公式对齐**：`computeNativeLoss` 完整还原原版 `VerifyHit.lua :: OnProjectileHitTarget` 的元素倍率（`TG_ElementalDmgRate_*`）、物理属性倍率（`TG_PhysicalDmgRate_*`）、固定韧性护甲减免（`TG_SetArmor` 下限 `0.1`）、微伤忽略阈值（`TG_SetIgnoreLessDmg`）、单次削韧上限（`TG_SetMaxDmg`）、破霸体乘区（`TG_SuperArmorCrashRate`）及背击忽略标记（`TG_IgnoreBackAtkDmg`），并通过 `HitFeedbackValidator` 基于 `(castId, segment, actorSerial)` 幂等去重。
- **原生状态帧零改动复用**：`MultiStageSnapshot.toEngineSnapshot()` 与 `drainWireFrames()` 直接复用既有 `CombatFeedbackSync.frames(...)` 下发原生 `8730`（双精度数值状态包：`MaxToughnessGauge`、`CurrentToughnessGauge`）与 `27309`（布尔状态包：`UseThoughnessGauge`、`IsOnToughnessGauge`、`SuperArmor`、`AiAttackedBySuperArmorCrash`）。

### 2.3 `BossStunlockGuard`：防无限硬直锁死与狂暴恢复守卫

- **指数硬直递减（Diminishing Hitstun Decay）**：在破防受击连段窗口（连击间隔 `< stunlockChainResetGapNanos`）内，第 $k$ 次命中的有效受击硬直按 $H_{\text{eff}}(k) = H_{\text{req}} \cdot \gamma^{k-1}$ 衰减；未破防霸体期间硬直恒为 `0ms`。
- **Anti-Infinite-Stunlock 强制霸体脱困**：一旦连续受击次数超过 `maxConsecutiveStunHits`、衰减后硬直低于 `minEffectiveHitstunMillis` 或累计硬直时间超过 `maxCumulativeStunMillis`，立即触发强制霸体脱困（`stunlockEscapeTriggered = true`，有效硬直归零并授予 `2.5s~3.5s` `stunlockEscapeImmunityNanos` 免硬直保护）。
- **狂暴恢复（Berserk Recovery）**：当领主在单阶段内累计触发脱困达到 `stunlockEscapesBeforeBerserk`（Boss 为 2 次）或从终段大破防恢复时，进入狂暴态（`berserkActive = true`），获得 `0.70x` 削韧抗性加固与 `1.22x` 动作速度倍率；领主转阶段（`onPhaseTransition`）或超时脱战时原子清零累计硬直债务。

## 三、实跑验证结果

由 `P5CombatToughnessTest` 与 `server-source/tools/p5_combat_feel_e2e.py` 在 `JDK 25`（`-Xmx768m`）+ `/usr/bin/lua5.1` 下实跑全绿：

| 验证维度 | 实测指标 | 结果 |
|---|---|---|
| `P5CombatToughnessTest` Java 单元与集成断言 | 覆盖三段破防门控、重复接触令牌拦截、硬直指数衰减、防无限连脱困、二次脱困狂暴、`ToughnessHook` 全生命周期与 `8730/27309` 编解码往返 | **70 / 70 通过** |
| 只读 SDB + XML 权威资产桥接 | `NpcGaugeUnitValueByLevelInfo.xml` 149 级单位、`ToughnessGaugeInfo.xml` 4 档阈值、`ActionNamed_Chrok`（`MaxToughnessGauge=3000`, `TG_Off_ResetTime=15`） | **通过（`jfzr.db` 零写入零拷贝）** |
| Java <-> `/usr/bin/lua5.1` 原版 `VerifyHit.lua` 对照 | 240 组跨元素/物理属性/护甲/忽略阈值/上限/破霸体削韧向量逐项误差 `< 1e-8` | **240 / 240 通过** |
| 跨仓 `kritika123` 60/144/240Hz 状态机联动核验 | 32 职业 3,130 条动作分类 + Lua 5.1 四大行为套件（子帧顿帧偏差 `0.0ms`、零死锁） | **通过** |
| 构建目录清理与磁盘纪律 | `/var/tmp/kritika_work/build_S07` 测试后由 `pathlib` 立即清除 | **`build_dir_cleaned = true`** |

## 四、复现命令

```bash
flock /var/tmp/kritika_work/.heavy.lock \
  python3 /var/tmp/kritika_work/repos/kritika_zero/server-source/tools/p5_combat_feel_e2e.py \
  --build-dir /var/tmp/kritika_work/build_S07 \
  --db /var/tmp/kritika_work/runtime/jfzr.db \
  --resource-root /var/tmp/kritika_work/runtime/Resource \
  --lua /usr/bin/lua5.1
```
