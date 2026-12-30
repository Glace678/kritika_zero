# L014 宠物探险单账本原子结算器挂载指南

## 1. 背景与根因（Probe 4）

- **缺陷路径**：`Phase9PetExpeditionLedger.java:235-242`（`grantCatalogReward`）在同一笔目录奖励发放中先调用 `game.credit(...)` 写入 `p9_goods`，紧接着调用 `HomesteadInventoryBridge.grantItem(...)` 写入 `character_inventory`。
- **重登翻倍**：角色重登时，`Phase9GameplayRouter.java:109` 触发 `Phase9Offline.touchAndSettleOnSessionActive` -> `redeemLegacyGoods`（`Phase9Offline.java:183-264`），自动将 `p9_goods` 中所有非 `P9_` 条目再次通过 `RewardInventory.give` 发入 `character_inventory`，导致 Probe 4 中 5 个物品重登后稳定翻倍为 10 个。
- **非法枚举风险**：存量 `settleSlotRewards` 仅判断 `claimMode != 0`，负数或越界 `claimMode`（如 `-1`/`99`）会落入特殊奖励分支并尝试扣除特殊领奖券。

## 2. 本次交付模块（零冲突新增）

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetExploreRewardSettler.java`
  - `grantCatalogReward(Connection, long, StockPetExpeditions.Reward)`：优先检测 `character_inventory`、`ItemInfo`、`inventory_tab_map` 是否就绪；就绪时**仅调用** `RewardInventory.give` 直接入包，**严禁再写 `p9_goods`**；仅当极简测试库缺失背包/物品表时回退写 `p9_goods`。
  - `validateClaimMode(int claimMode)`：严格校验 `claimMode ∈ {0, 1}`，拒绝 `-1`、`99` 等非法值。
  - `settleSlot(Database, StockPetExpeditions.Catalog, long, long, int, int)`：在单次 `WriteTxn.withFiveSecondWait` 事务内原子完成探险槽位核销、特殊券扣除与奖励入包；满包抛出 `RewardInventory.Full` 时整体回滚，不扣槽位、不扣券、不发部分奖励。
- `server-source/src/test/java/org/jfzr/expansion/L014PetExploreNoDoubleGrantTest.java`
  - 完整覆盖 Probe 4 重登不翻倍、`claimMode=-1/99` 拒绝、满包原子回滚与清包重试、历史 `p9_goods` 兼容兑现及极简库回退。

## 3. 次日挂载代码（2 行委托）

在 `server-source/src/main/java/org/jfzr/feature/Phase9PetExpeditionLedger.java` 中导入：

```java
import org.jfzr.expansion.l014.L014PetExploreRewardSettler;
```

将 `grantCatalogReward`（原 `235-242` 行）替换为以下 2 行委托实现：

```java
  private static Phase9ResponseData.RewardItem grantCatalogReward(
      Connection connection, Phase9Endgame game, long owner, StockPetExpeditions.Reward reward)
      throws Exception {
    var granted = L014PetExploreRewardSettler.grantCatalogReward(connection, owner, reward);
    return new Phase9ResponseData.RewardItem(granted.itemId(), granted.quantity(), 0L, "");
  }
```

> 可选同步加固：在 `settleSlotRewards` 入口增加 `L014PetExploreRewardSettler.validateClaimMode(claimMode);`（若协议层仍使用 `CLAIM_MODE_SPECIAL = 2`，需先在路由层归一化为 `0/1` 后再传入）。

## 4. 历史数据与回滚说明

- **历史老数据兼容**：本模块不修改 `Phase9Offline.java`，历史已写入 `p9_goods` 的非 `P9_` 老数据在重登时仍可由 `Phase9Offline.touchAndSettleOnSessionActive` 正常兑现入包。
- **快速回滚**：挂载后若需回退，仅撤销上述 2 行委托即可，无任何数据库 Schema 变更。

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014-tc \
  server-source/src/test/java/org/jfzr/expansion/L014PetExploreNoDoubleGrantTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l014-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L014PetExploreNoDoubleGrantTest
```
