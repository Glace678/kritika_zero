# L012 扩展统一挂载指引：单一事务内总路由、三轨账本与待定抽卡闭环

## 1. 模块收口总览与零冲突写锁边界

`org.jfzr.expansion.l012` 已将原五路并行实现收口为单一权威闭环，严格遵守 200 路零冲突写锁（本批次未修改 `Phase9GameplayRouter.java`、`Phase9WireCardCollection.java`、`Phase9Replies.java`、`FeatureCommandRouter.java` 或任何存量共享文件）：

| 核心类 | 权威职责 |
| :--- | :--- |
| `L012CardProtocolRouter` | 承接全部 9 项 `Phase9WireCardCollection` 卡牌操作码的**唯一事务内总路由器**（`0x135B`/`0xB5E2`/`0x9077`/`0x1CDC`/`0x7151`/`0x9510`/`0xF3B8`/`0x544F`/`0x4FBB`）；废弃 `L012CardProtocolRouter_PR994.tryHandle`（恒返回 `false`），严禁前置绕过 `Phase9GameplayRouter` 安全门。 |
| `L012CardDrawStateMachine` | 统一权威待定抽卡与重抽状态机：`0x135B` 强制白名单品级校验、清理过期行并限制活跃待定池上限 `64` 张、逐张独立随机落盘（24h UTC ISO-8601）；`0xB5E2` 兼容 ISO-8601 与 `NULL`、严格同品级隔离（排除当前卡，单卡池拒单不空耗积分）；`0x9077`/`0x1CDC` 校验未过期后原子定卡入库。 |
| `L012AccountPointLedger` | 唯一权威账号级三轨积分账本（`account_login_profile` 的 `card_collection_point` / `card_collection_gold_point` / `card_collection_myth_point`），含幂等 `p9_traits` 历史迁移与全套三轨回包编码器（使用 `L012CardExpirationCodec` 精确微秒编码，彻底停用 `p9_traits` 双写与 `Gold=0, Myth=0` 硬编码）。 |
| `L012CardEconomyGuard` / `L012CardCatalog` | 按品级映射三轨成本与分解收益（支持只读 `Common/Database/Cards.xml` 覆盖）；强制 `INV-06`（`count > n`，绝不归零 `DELETE`）。 |
| `L012CardDisassembleGuard` | 统一 `0x9510`/`0xF3B8`/`0x544F` 底卡保底与并发升星互斥，分解收益按品级写入 `L012AccountPointLedger` 三轨账本并刷新卡组摘要。 |
| `L012CardExpirationCodec` | 统一 `account_login_redraw_card.expiration_time` 的 UTC ISO-8601 读写、过期判定（兼容 `NULL`）与 `Apple::DateTime` 微秒编码。 |
| `L012CardSyncAndCacheHook` | 权威卡牌状态同步操作码集合 `L012_CARD_STATUS_SYNC_OPCODES`（8 项写操作码）与事务提交后被动缓存失效/状态推送钩子（空安全）。 |
| `L012UseCardItemHandler` | `0x4FBB` 背包道具 `expire_time` 过期守卫与 `ItemInfo.UsableInfo_Params_key -> RandomCardInfo.Id` 只读映射（支持事务内 `useCardItemInTxn` 与独立调用）。 |
| `L012CardDeckPresetService` / `L012CardSynergyCalculator` | 多预设卡组管理、四重零信任白名单校验（`INV-07`）与 `Cards.xml` 协同被动计算。 |
| `L012AutoBattleOwnershipGuard` | 自动对战 `0x034B` 选牌拥有权与 `RandomCardInfo` 白名单守卫。 |

---

## 2. 次日总路由挂载清单（无编译冲突，全量受 `Phase9GameplayRouter` 安全门保护）

> **重要安全约束**：所有卡牌请求**必须**经过 `Phase9GameplayRouter.handle(...)`（保留城镇场景、在线角色、撤销会话与 `WearSync.selected` 校验），**严禁**在 `FeatureCommandRouter.endgameRequest` 中前置拦截。

### 2.1 `Phase9WireCardCollection.cards(...)`（2 行事务内总路由挂载）

在 `server-source/src/main/java/org/jfzr/feature/Phase9WireCardCollection.java` 的 `cards(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)` 方法入口（`int op = request.shape().opcode();` 之后）插入以下 **2 行**：

```java
if (org.jfzr.expansion.l012.L012CardProtocolRouter.supports(op)) {
  return org.jfzr.expansion.l012.L012CardProtocolRouter.dispatchInTxn(
      connection, ctx.owner, acct, request, ctx.game.root);
}
```

承接操作码对照：

| 协议码 | 协议名称 | 回包码 | 守卫与账本规则 |
| :--- | :--- | :--- | :--- |
| `0x135B` | `MakeRandomCard` | `0x9888` | 白名单品级校验 + 三轨扣费 + 活跃池上限 64 + 逐张独立 24h UTC ISO 落盘 |
| `0xB5E2` | `RedrawCard` | `0xC5C5` | 校验未过期（ISO/NULL）+ 同品级隔离（排除当前卡，单卡池拒单）+ 三轨扣费 |
| `0x9077` | `DecisionCard` | `0x59CC` | 校验未过期（ISO/NULL）+ 原子转入 `account_login_card` + 刷新摘要 |
| `0x1CDC` | `DecisionAllCard` | `0xEBB3` | 按品级批量校验未过期待定卡 + 原子入库 + 刷新摘要 |
| `0x7151` | `MakeCard` | `0x1DF1` | 按目标卡品级三轨扣费 + 原子入库 |
| `0x9510` | `DisassembleCard` | `0x7D12` | `INV-06` 强制 `count > n`（严禁 `DELETE`）+ 按品级三轨入账 |
| `0xF3B8` | `DisassembleAllCard` | `0x9E36` | 仅扣减同品级 `count > 1` 至 `count = 1` + 按品级三轨入账 |
| `0x544F` | `CardLevelUp` | `0xEFE9` | 强制 `count > n`、`level < 15`、`level + 1 = n`，与 `0x9510` 共用 `BEGIN IMMEDIATE` |
| `0x4FBB` | `UseCardItem` | `0x6FF0` | `expire_time` UTC 过期守卫 + `ItemInfo` 参数映射/白名单回退 + 原子扣耗发卡 |

### 2.2 `Phase9Replies.java`（三轨积分与精确微秒回包挂载）

在 `Phase9Replies.encode(...)` 的卡牌回包分支（`0x544F, 0x1CDC, 0x9077, 0x9510, 0xF3B8, 0x7151, 0x135B, 0x4FBB, 0xB5E2`）中，使用统一回包编码器替代旧 `p9_traits` 与 `rs.getLong(3)` 截断逻辑：

```java
if (org.jfzr.expansion.l012.L012CardProtocolRouter.supports(op)) {
  return phase9Endgame.read(
      connection -> {
        long accountId =
            org.jfzr.expansion.l012.L012AccountPointLedger.resolveAccountId(
                connection, phase9Endgame.who);
        return org.jfzr.expansion.l012.L012CardProtocolRouter.encodeReply(
            connection, accountId, request, status, phase9Endgame.clock);
      });
}
```

### 2.3 `Phase9GameplayRouter.java`（提交后被动缓存失效与 `INV-08` 状态同步）

在 `Phase9GameplayRouter.publishStatusIfNeeded(...)`（或事务提交后的成功路径）中并入 `L012CardSyncAndCacheHook`：

```java
if (outcome.succeeded() && org.jfzr.expansion.l012.L012CardProtocolRouter.supports(inputPacket.opcode())) {
  long accountId = clientSession.accountId();
  org.jfzr.expansion.l012.L012CardSyncAndCacheHook.afterCommit(
      accountId, inputPacket.opcode(), true, ctx, clientSession);
}
```

### 2.4 多预设卡组与自动对战 `0x034B` 挂载

1. 卡组入槽 / 切换预设：
   ```java
   L012CardDeckPresetService.equipSlot(db, acct, presetIndex, slotIndex, cardId, resourceRoot, nowSec);
   L012CardDeckPresetService.switchActivePreset(db, acct, targetPresetIndex, resourceRoot, nowSec);
   ```
2. 协同被动只读查询：
   ```java
   L012CardSynergyCalculator.SynergyResult synergy =
       L012CardDeckPresetService.evaluateActiveSynergy(db, acct, resourceRoot);
   ```
3. 自动对战 `0x034B`（`org.jfzr.pvp.arena.autobattle.CardSelection#select`）：
   ```java
   L012AutoBattleOwnershipGuard.verifySelectionAllowed(connection, player.account(), id, add);
   L012AutoBattleOwnershipGuard.verifyOwnedCards(connection, player.account(), selectedCardIds);
   ```

---

## 3. 回退步骤

1. 删除 `Phase9WireCardCollection.cards()`、`Phase9Replies.encode()`、`Phase9GameplayRouter` 及 `CardSelection#select` 中的挂载行；
2. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`；
3. 数据零损兼容：`account_login_profile` 三轨积分与 `account_login_redraw_card.expiration_time`（UTC ISO-8601）均复用原表字段，与 `LoginBusinessFrames` / `LobbyAccountViews` 原生兼容，回退无需迁移。

---

## 4. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l012_tc
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l012_tc \
  server-source/src/test/java/org/jfzr/expansion/L012EndToEndClosureTest.java \
  server-source/src/test/java/org/jfzr/expansion/L012PendingDrawClosureTest.java \
  server-source/src/test/java/org/jfzr/expansion/L012EconomyAndLedgerTest.java \
  server-source/src/test/java/org/jfzr/expansion/L012DisassembleConcurrencyTest.java \
  server-source/src/test/java/org/jfzr/expansion/L012SyncAndUseCardItemTest.java \
  server-source/src/test/java/org/jfzr/expansion/L012DeckPresetAndSynergyTest.java
for cls in L012EndToEndClosureTest L012PendingDrawClosureTest L012EconomyAndLedgerTest \
           L012DisassembleConcurrencyTest L012SyncAndUseCardItemTest L012DeckPresetAndSynergyTest; do
  LC_ALL=C.UTF-8 java -ea -Xmx512m \
    -cp "/tmp/l012_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
    "org.jfzr.expansion.$cls"
done
```
