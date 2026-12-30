# L019 扩展挂载说明：+15 高强与稀有掉落全服通告门控

## 1. 模块位置

- 生产代码：`server-source/src/main/java/org/jfzr/expansion/l019/EnhanceRareDropBroadcastGate.java`
- 节流组件：`server-source/src/main/java/org/jfzr/expansion/l019/BroadcastRateLimiter.java`
- 单元测试：`server-source/src/test/java/org/jfzr/expansion/L019EnhanceRareDropBroadcastGateTest.java`

本阶段严格遵守 200 路全并发硬文件锁，未修改任何存量共享 `.java` 文件。

## 2. 强化结算挂载点（次日合流 2 行接入）

目标文件：`server-source/src/main/java/org/jfzr/game/EnhanceSync.java`

在 `executeRequest` 方法第 `157` 行 `publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);` 之后新增以下 2 行调用：

```java
      publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);
      org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
          .onEnhanceCommitted(ctx, clientSession, attempt, inv, grades);
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, attempt.changedQuests());
```

### 上下文参数与执行顺序说明

- `ctx` (`GameContext`)：提供数据库连接（读取服务端权威品阶 `EnhanceService.gradeColumnExpr`）、角色 DAO（解析权威角色名）及 `sessions()` / `sendPacket`。
- `clientSession` (`Session`)：当前已认证发起者会话（提供 `characterId()`）。
- `attempt` (`EnhanceService.Attempt`)：已提交的强化事务结果（仅当 `attempt.improved() == true` 且 `attempt.level() >= 15` 才触发数据库品阶查验与令牌桶判断；其余情况零 DB 查询、零副作用立即返回）。
- `inv` (`List<FeatureDb.InvRow>`)：事务提交后的最新背包快照（作为物品 ID 辅助定位）。
- `grades` (`List<String>`)：由 `QuestGradeOrder.forContext(ctx)` 解析的品阶顺序列表；为空时自动回退至严格白名单 `RARE/RARE1/RARE2/EPIC/UNIQUE/LEGEND/MYTH`。
- **事务与异常隔离**：该 2 行调用位于 SQLite 强化事务提交、个人背包与 `0x18AE` 发送之后；`onEnhanceCommitted` 内部捕获所有运行时异常并逐会话隔离发送失败，绝不回滚已提交强化事务或中断后续任务同步。

## 3. 稀有掉落结算预留挂点（1 行接入）

在副本/活动/Boss 稀有掉落完成入包提交并确认服务端权威物品元数据后，直接调用：

```java
org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
    .onRareDropCommitted(ctx, clientSession, itemSerial, itemId, itemName, grade, gold);
```

### 前置条件

1. 必须在掉落入包事务成功提交后调用，禁止在事务回滚前触发。
2. `itemId`、`itemName`、`grade` 必须来自服务端 `ItemInfo` / 结算表权威记录，严禁使用客户端上行字段。
3. 仅命中服务端稀有品阶白名单（默认 `RARE` 及以上，可通过构造参数收紧为 `LEGEND`/`MYTH` 子集）且通过按角色（2 令牌 / 30s）与全服（10 令牌 / 3s）双层令牌桶后，才会向在线 `Stage.GAME` 活跃会话推送 `0x2DBC`（`Type = 2`）与 `0x4E4A` 帧。

## 4. 紧急回滚方式

移除 `EnhanceSync.java:L157` 后新增的 2 行调用（及稀有掉落处的 1 行调用）即可立即恢复基线行为。本扩展不新增数据库表或持久化状态，令牌桶为进程内内存态，无需任何数据库迁移或数据清理。

## 5. 合流后实机冒烟复核项（未证实前提）

- `0x2DBC`（`AnnonceSystem::WorldNoticeByUser`）已严格按 `p12_s2c_catalog.tsv:L99` 填充全部 7 个字段（`Type`、`PlayerID`、`Level`、`TargetItemName`、`ResultItemNames` 空数组、`LinkItemRdbSerial`、`Gold`），并通过 `P12BinaryWireCodec.decodeS2c` 零剩余字节往返验证。
- 实机客户端对 `Type = 1`（强化）与 `Type = 2`（稀有掉落）的横幅模板映射，以及 `0x4E4A` 中 `ChannelName = "WORLD"` 的聊天栏频道渲染样式，需在次日合流后的实机/协议冒烟阶段确认。
