# L007 竞猜封盘锁与防重放网关接入说明

## 1. 接入目标

将既有竞猜下注（`0x30A2` / `OP_BETTING_REQUEST`）与领奖/流局退款（`0xAB57` / `OP_BETTING_REWARD`）路由切入 `org.jfzr.expansion.l007.L007BettingRiskGateway`，在不改动存量表迁移文件的前提下启用：

1. 事务内（`P12WaveStateDao.runAtomic(true, ...)` 写锁临界区内）毫秒级权威时钟封盘判定（`close_at > 0` 且 `txNow < close_at` 且 `state == 'OPEN'`）。
2. 轮次单向严格状态机：`OPEN -> CLOSED -> SETTLED`（禁止跳过 `CLOSED` 或提前开奖）以及 `OPEN/CLOSED -> VOID`（冻结退款快照）。
3. 会话级 256 位环回滑动窗口 + 持久化 `l007_betting_idempotency(character_id, opcode, round_id, client_nonce)` 双层防重放。

## 2. 2 行路由挂载代码

在 `server-source/src/main/java/org/jfzr/feature/P12EconomyService.java` 的 `handleBettingAndLucky(...)`（约 `L408-L413`）中，将原 `0x30A2` 与 `0xAB57` 分派替换为以下 2 行：

```java
if (opcode == OP_BETTING_REQUEST) { return org.jfzr.expansion.l007.L007BettingRiskGateway.routeBettingRequest(stateDao, characterId, clientSession, packet, overrides); }
if (opcode == OP_BETTING_REWARD) { return org.jfzr.expansion.l007.L007BettingRiskGateway.routeBettingReward(stateDao, characterId, clientSession, packet, overrides); }
```

## 3. 运维/调度侧状态机调用对应关系

| 原入口 | L007 网关入口 | 新增不变量 |
| --- | --- | --- |
| `P12EconomyService.openBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().openBettingRound(...)` | 强制 `closeAt > openAt > 0`，拒绝 `closeAt == 0` |
| `P12EconomyService.closeBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().closeBettingRound(...)` | 仅允许 `OPEN -> CLOSED` |
| `P12EconomyService.settleBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().settleBettingRound(...)` | 仅允许 `state = 'CLOSED' AND close_at <= txNow` |
| 异常流局退款（新增） | `L007BettingRiskGateway.defaultGateway().voidBettingRound(...)` | 仅允许 `OPEN/CLOSED -> VOID`，原子冻结退款池快照 |

## 4. 校验与回滚

- 编译验证：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007`
- 安全回归：运行 `org.jfzr.expansion.l007.L007BettingCloseLockSecurityTest`
- 回滚方式：移除上述 2 行路由挂载即可恢复原 `P12EconomyService` 分派，独立表 `l007_betting_idempotency` 不影响存量表结构。
