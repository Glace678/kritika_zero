# L021 服务端单调时钟竞速引擎与超时 0xDF84 强关守卫接线指南

本目录属于 L021 独占扩展包，遵循零冲突写锁：核心逻辑与 5 项 S2C 编解码全部收口在 `org.jfzr.expansion.l021`，合并主干时只需在副本生命周期的 3 个入口各挂载 2 行接线代码即可启用。

## 1. 副本开图（Stage Entry / Dungeon Start）

在玩家进入限时竞速副本并分配 `dungeonRunId` 后初始化控制器并开表（自动下发 `0xE25C StartGuildTimeRecord` 与首帧 `0x2EB7 OnSpecialTimeAttackChange`）：

```java
var timeAttack = new AuthoritativeTimeAttackController(stageId, runId, timeAttackSeconds, pkt -> context.sendPacket(session, pkt));
timeAttack.start();
```

## 2. 定时 Tick 与 DPS 推帧（Stage Tick / Combat Loop）

在副本房间定时驱动（如 100ms~500ms tick）及伤害统计变更时推进单调时钟状态机（关键节点自动下发 `0x2EB7`、DPS 变更下发 `0x4719`，越过 `deadlineNanos` 瞬间原子置 `closedByTimeout = true` 并仅发 1 次 `0xDF84 PopStageClose`）：

```java
timeAttack.tick();
timeAttack.recordDps(currentStageDps);
```

## 3. 结算前门控（Pre-Settlement Guard in `StageSettlementSync.open`）

在 `StageSettlementSync.open(session)` 执行 `prepareAtomicOpen(...)` 之前调用强校验；即使定时器尚未触发，只要 `System.nanoTime() - deadlineNanos >= 0`，立即补发一次 `0xDF84` 并硬拒绝迟到通关结算（忽略一切客户端时钟与停表篡改）：

```java
if (!timeAttack.canAcceptClear()) { return; }
timeAttack.completeClear();
```

（若调用方希望通过异常中断结算事务，也可直接调用 `timeAttack.assertClearAllowed();`。）

## 4. 协议与时钟不变量

- **单调时钟权威**：所有倒计时节点、超时关图与迟到通关拦截均严格以 `System.nanoTime()`（支持测试注入 `LongSupplier`）为准，不读取任何客户端上传时间，也不使用 `System.currentTimeMillis()` 判超时。
- **S2C 协议对齐 `p12_s2c_catalog.tsv`**：
  - `0x2EB7` (`11959`) `OnSpecialTimeAttackChange`
  - `0xE25C` (`57948`) `StartGuildTimeRecord` (`EMPTY`)
  - `0xF51E` (`62750`) `ResetGuildTimeRecord` (`EMPTY`)
  - `0xDF84` (`57220`) `PopStageClose`
  - `0x4719` (`18201`) `DpsStageInfosChange`
