# L021 Boss 阶段原子锁血状态机接入指南

## 1. 模块位置与隔离说明
- 状态机：`server-source/src/main/java/org/jfzr/expansion/l021/BossPhaseStateMachine.java`
- 7 项 S2C 推帧编解码器：`server-source/src/main/java/org/jfzr/expansion/l021/StageDynamicEventPushCodec.java`
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java`

本扩展遵循 200 路并发零冲突写锁，不直接修改 `StageProjectileContact.java`、`StageTargetDamage.java`、`ToughnessEngine.java` 或 `DamageFormulaEngine`。在主干合流窗口期按以下两处 2 行注册代码接入即可。

## 2. 伤害结算前注册（截断溢出伤害 + 原子无敌锁血）

在 `StageProjectileContact.finishProjectileContact(...)` 调用 `StageTargetDamage.damageTarget(...)` 之前（`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java` 第 653 行前），为 Boss 目标插入以下 2 行注册代码：

```java
var phaseDecision = room.bossPhaseMachine.evaluateIncomingDamage(targetSerial, room.roster.monsterHp(targetSerial), room.roster.monsterMaxHp(targetSerial), authoritativeDamage, now);
phaseDecision.frames().forEach(frame -> sendPacket.accept(frame.opcode(), frame.body()));
```

随后若 `phaseDecision.outcome() == BossPhaseStateMachine.Outcome.IGNORED` 直接 `return false;`，否则将 `authoritativeDamage` 替换为 `phaseDecision.appliedDamage()` 再传入 `StageTargetDamage.damageTarget(...)`。

### 行为不变量
1. 跨过 `70% / 40% / 15%` 任意未触发阈值时，先原子置 `invincibleUntilNanos` 与 `triggeredPhaseMask`，再将扣血截断为 `currentHp - thresholdHp`，并按 `[0x79D9, 0x7E6B, 0x3105, 0x6009]` 顺序推帧。
2. 同包多段连发命中中，触发阈值的首段即完成切无敌，后续段全部命中无敌门控返回 `IGNORED`（`appliedDamage = 0.0`）并下发 `0x79D9`。
3. 即使 Boss 回血或重放旧命中包，`currentPhaseIndex` 与 `triggeredPhaseMask` 单调递增、永不回退。

## 3. 韧性破防边缘注册（破防窗口易伤 + 推帧）

在 `StageProjectileContact.emitToughnessEdgeAndCleanup(...)` 检测到韧性从未破防切换为破防（`toughnessBefore != null && !toughnessBefore.broken() && toughnessAfter != null && toughnessAfter.broken()`）的边缘处，插入以下 2 行注册代码：

```java
var breakDecision = room.bossPhaseMachine.onToughnessBroken(npcSerial, Math.max(1L, toughnessAfter.breakUntilNanos() - now), now);
breakDecision.frames().forEach(frame -> sendPacket.accept(frame.opcode(), frame.body()));
```

该边缘将同步推送 `0x7E42 ChangeBuffDuration` 与 `0x3105 UpdateRaidStageState`，并保持阶段位图与阶段索引单调不变。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l021_tc server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l021_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L021BossPhaseLockTest
```
