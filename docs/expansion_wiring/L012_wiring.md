# L012 扩展挂载说明：单卡分解保底守卫与并发升星防护

## 1. 模块定位与问题背景
- **新增隔离包**：`org.jfzr.expansion.l012`
  - `server-source/src/main/java/org/jfzr/expansion/l012/L012CardDisassembleGuard.java`
  - `server-source/src/main/java/org/jfzr/expansion/l012/L012CardProtocolRouter.java`
- **根因**：存量 `Phase9WireCardCollection.spendDuplicateCards()` 对未装配卡牌放行 `count >= n` 并在归零后执行 `DELETE FROM account_login_card`，与批量分解 `0xF3B8`（始终保留 `count = 1` 底卡）语义冲突，导致：
  1. `INV-06`：已升星（如 `level=3, win_count=12`）未装配单卡执行 `0x9510(n=1)` 时被静默删行，星级与战绩清零；
  2. 并发竞态：`0x544F`（升星）与 `0x9510`（单卡分解）并发时可能双成功并将刚升星的底卡删除。
- **不变量**：
  - 无论目标卡是否装配进卡组，`0x9510` 统一强制 `count > requestedCount`（至少保留 `count = 1` 图鉴底卡），彻底移除归零 `DELETE` 分支；
  - `0x9510`、`0xF3B8`、`0x544F` 全部纳入 `WriteTxn(BEGIN IMMEDIATE)` 写事务串行执行原子扣卡、升星、加分与摘要刷新；
  - 本次交付严禁修改任何存量共享 `.java` 文件或 Astra 禁区文件，保持 `LoopG07CollectionSoulRegression` 186 项存量断言全绿。

## 2. 路由委托挂载点登记

| 协议码 | 协议名称 | 原实现位置 | L012 委托目标 | 核心守卫规则 |
| :--- | :--- | :--- | :--- | :--- |
| `0x9510` | `DisassembleCard` | `Phase9WireCardCollection.spendDuplicateCards` | `L012CardProtocolRouter.dispatchInTxn` -> `L012CardDisassembleGuard.disassembleCardInTxn` | 强制 `count > n`，保留 `count >= 1` 底卡，严禁 `DELETE` |
| `0xF3B8` | `DisassembleAllCard` | `Phase9WireCardCollection.collectOrConfirmCards` | `L012CardProtocolRouter.dispatchInTxn` -> `L012CardDisassembleGuard.disassembleAllByGradeInTxn` | 仅扣减同品质 `count > 1` 副本至 `count = 1`，空批拒单 |
| `0x544F` | `CardLevelUp` | `Phase9WireCardCollection.spendDuplicateCards` | `L012CardProtocolRouter.dispatchInTxn` -> `L012CardDisassembleGuard.upgradeCardStarInTxn` | 强制 `count > n`、`level < 15`、`level + 1 = n`，与 `0x9510` 共用 `BEGIN IMMEDIATE` 写锁 |

## 3. 次日集成：2 行注册代码

在次日集成阶段，于 `server-source/src/main/java/org/jfzr/feature/Phase9WireCardCollection.java` 的 `cards(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)` 方法入口（`int op = request.shape().opcode();` 之后）插入以下 **2 行注册代码**：

```java
if (org.jfzr.expansion.l012.L012CardProtocolRouter.supports(op)) {
  return org.jfzr.expansion.l012.L012CardProtocolRouter.dispatchInTxn(connection, ctx.owner, acct, request, ctx.game.root);
}
```

> 说明：`Phase9Expansion.execute()` 进入 `collection()` 前已由 `game.write(...)` 开启 `WriteTxn(BEGIN IMMEDIATE)` 写事务，`dispatchInTxn(...)` 直接复用该事务连接，保证 `0x9510` / `0xF3B8` / `0x544F` 零嵌套事务冲突且回滚原子性一致。如外部调用方未处于写事务内，可直接调用 `L012CardProtocolRouter.dispatch(db, ownerCharacterId, request, resourceRoot)`。

## 4. 回退步骤

1. 从 `Phase9WireCardCollection.cards()` 中删除上述 2 行 `L012CardProtocolRouter` 委托代码；
2. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 构建服务端 JAR；
3. 本模块不新增数据库表、不改表结构、不改协议线格式，回退无任何数据迁移成本。

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L012DisassembleConcurrencyTest.java \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L012DisassembleConcurrencyTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  LoopG07CollectionSoulRegression
```

---

<!-- Merged from PR #959 -->

# L012 扩展挂载指引：多预设卡组、协同被动引擎与 0x034B 拥有权白名单守卫

本模块位于 `org.jfzr.expansion.l012`，严格遵守 200 路零冲突写锁，不修改存量 `CardDeckSupport.java`、`CardSelection.java`、`CollectionPassiveService.java`、`Database.java` 或任何 `data/*Migration.java`。

## 1. 卡组预设与协同被动挂载（2 行接入）

在卡组入槽 / 卸槽 / 切换预设路由（如 `Phase9WireCardCollection`）中，将原单预设调用替换为 `L012CardDeckPresetService`：

```java
// 1) 入槽 / 卸槽按 presetIndex 写入 l012_card_deck_preset_slot，自动校验四重零信任并镜像 p9_card_deck_slot/summary
L012CardDeckPresetService.equipSlot(db, acct, presetIndex, slotIndex, cardId, resourceRoot, nowSec);
// 2) 切换激活预设时原子校验目标预设全部卡牌、镜像 p9_card_deck_slot 并按 Cards.xml 刷新协同被动缓存
L012CardDeckPresetService.switchActivePreset(db, acct, targetPresetIndex, resourceRoot, nowSec);
```

## 2. 协同被动只读查询挂载（1 行接入）

若界面或战力预览需单独获取当前激活卡组的单卡加成与同系列协同词条明细：

```java
L012CardSynergyCalculator.SynergyResult synergy = L012CardDeckPresetService.evaluateActiveSynergy(db, acct, resourceRoot);
```

## 3. 自动对战 `0x034B` 选牌拥有权守卫挂载（2 行接入）

在 `org.jfzr.pvp.arena.autobattle.CardSelection#select` 校验 `eligible(id)` 之后、写入 `p14_auto_card` 之前接入拥有权与白名单守卫：

```java
// 1) 传入当前事务连接与玩家 accountId，仅在 add==true 时强制校验 RandomCardInfo 白名单与 account_login_card.count>0
L012AutoBattleOwnershipGuard.verifySelectionAllowed(connection, player.account(), id, add);
// 2) 若在锁定整副卡组 (finish) 前做全量复核，可批量校验全部已选 cardId
L012AutoBattleOwnershipGuard.verifyOwnedCards(connection, player.account(), selectedCardIds);
```

## 4. 零数据损回滚指引

- 撤销上述 2 行挂载后，系统即刻恢复至原单预设 `CardDeckSupport` 与原 `CardSelection` 路径。
- `L012CardDeckPresetService` 每次变更激活预设均在同一 `WriteTxn` 内同步镜像至 `p9_card_deck_slot` 与 `p9_card_deck_summary`，回滚后存量表数据完全一致且可读，无需数据迁移；`l012_card_deck_*` 扩展表可保留或按需 `DROP TABLE`。
