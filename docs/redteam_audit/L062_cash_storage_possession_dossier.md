# L062 红队审计卷宗：商城保存箱领取（0xB9DC）持有上限绕过与 1 行接线补丁报告

- **审计基线提交**：`c76e293b7c4418ee9f28afb345869eede2877633`
- **零冲突防御胶囊**：`server-source/src/main/java/org/jfzr/redteam/guards/L062_CashStoragePossessionGuard.java`
- **隔离 SQLite 实弹回归套件**：`server-source/src/test/java/org/jfzr/redteam/fuzz/L062_CashStoragePossessionFuzzTest.java`
- **合规参考实现**：`server-source/src/main/java/org/jfzr/data/dao/RewardInventory.java:69-73, 185-219`

## 1. 漏洞根因与 `0xB9DC` 完整调用链

### 1.1 完整协议调用链

1. `FeatureStorageRequests.onClaim`（`server-source/src/main/java/org/jfzr/feature/FeatureStorageRequests.java:39-61`）
   - 解析客户端 `OP_MOVE_TO_INVENTORY`（`0xB9DC` / `47580`）报文中的 `(orderId, category)`。
   - 调用 `service.claimWithChanges(accountId, characterId, orderId, category)`，并经 `claimWireCode` 将 `"INVENTORY_FULL"` 映射为协议错误码 `1`。
2. `FeatureService.claimWithChanges`（`server-source/src/main/java/org/jfzr/feature/FeatureService.java:70-111`）
   - 调用 `this.db.claimToInventory(characterId, orderId, category)`，将底层转移结果封装为 `ClaimResult`。
3. `InventoryStorageStore.transferCashStorage`（`server-source/src/main/java/org/jfzr/feature/InventoryStorageStore.java:248-284`）
   - 在写事务 `WriteTxn` 内校验订单状态为 `STORED`、页签匹配、未过期且 `quantity > 0` 后，调用 `CashStorageStacks.transferStorageStacksWithSerials(...)`。
   - 当 `transferStorageStacksWithSerials` 返回 `null` 时，立即执行 `tx.rollback()` 并返回 `new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of())`，保持 `character_cash_storage.status = 'STORED'` 不变。
4. `CashStorageStacks.transferStorageStacksWithSerials`（`server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java:185-200`）
   - 调用 `InventoryBagStore.itemForCredit(connection, identifier)` 读取目标页签与堆叠上限，随后直接执行 `mergeCashStorageStacks` 合堆与 `insertRemainingCashStorage` 分配新槽。
5. `InventoryBagStore.itemForCredit`（`server-source/src/main/java/org/jfzr/feature/InventoryBagStore.java:109-125`）
   - 仅执行 `SELECT m.tab_value, i.MaxStackCount FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab WHERE i.row_id=? AND m.code<>'PENDING'`，**完全漏读 `ItemInfo.MaxPossessionLimit`**。

### 1.2 与合规发奖路径对比

- **合规路径（`RewardInventory.giveWithOutcome`）**：在 `RewardInventory.java:69-73` 先读取 `ItemInfo.MaxPossessionLimit`，当 `maxPossession > 0` 时调用 `RewardInventory.totalCount(connection, owner, item)` 汇总 `character_inventory`（含已装备项 `equipped=1`）与个人仓库 `p8_bank_item`（`category=0`），通过 `Math.addExact(totalCount, quantity) > maxPossession` 强制拦截并抛出 `RewardInventory.Full`。
- **绕过路径（`0xB9DC` 保存箱领取）**：既未读取 `MaxPossessionLimit`，也未调用 `RewardInventory.totalCount`，导致限持道具（例如上限 `5`）与唯一装备（例如已穿戴戒指上限 `1`）均可通过商城保存箱超额领入背包。

## 2. 独立 SQLite 复现步骤与基线实证

### 2.1 编译与运行命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l062_test_classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" -d /tmp/l062_test_classes \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L062_CashStoragePossessionFuzzTest.java
java -cp "/tmp/l062_test_classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.redteam.fuzz.L062_CashStoragePossessionFuzzTest
```

### 2.2 隔离 SQLite 实弹对照结论

在主干基线 `c76e293b` 的隔离临时 SQLite 库中，`L062_CashStoragePossessionFuzzTest` 覆盖并验证了以下 8 类场景：

1. **正常限内领取与 100% 判定一致**：`MaxPossessionLimit=5`、背包持有 `2` 时，`+3` 放行至 `5`；再次 `+1` 时 `L062_CashStoragePossessionGuard` 返回 `false`，`RewardInventory.give` 抛出 `RewardInventory.Full`。
2. **达上限部分堆叠合堆拦截**：`MaxStackCount=10`、`MaxPossessionLimit=5` 且背包已有 `5` 时，即使单格尚未满堆，守卫仍拦截 `+1`/`+3` 合堆。
3. **已穿戴唯一装备拦截**：`MaxPossessionLimit=1` 且 `character_inventory` 中已穿戴 `1` 件（`equipped=1, slot_index=-1`）时，守卫与 `RewardInventory.give` 均拒绝继续入包。
4. **个人仓库存量计入与非个人仓隔离**：背包 `2` + 个人仓 `p8_bank_item(category=0)` `3` = `5` 时拦截 `+1`；`category=1` 不计入个人仓，与 `RewardInventory.totalCount` 100% 一致。
5. **整数与 64 位叠加溢出拦截**：`owned=1, quantity=Integer.MAX_VALUE` 与 `owned=Long.MAX_VALUE, quantity=1` 均通过 `Math.addExact` 捕获并 fail-closed 返回 `false`，防止符号回绕。
6. **零/负数量与非法入参拦截**：`quantity <= 0`（含 `0`, `-1`, `Integer.MIN_VALUE`）、`characterId <= 0`、空白 `itemId` 返回 `false`；`connection == null` 抛出 `IllegalArgumentException`。
7. **极简旧表安全降级**：在缺少 `ItemInfo.MaxPossessionLimit` 列或缺少 `p8_bank_item` 表的精简回归库（如 `CashStorageStacksMergeRegression` 夹具）中，自动通过 `sqlite_master` 与 `PRAGMA table_info(ItemInfo)` 降级为不设限/仅统计背包，不抛出 SQL 异常。
8. **未接线主干基线回归断言**：同条件下 `FeatureService.claimWithChanges` 尚未接线前将上限 `5` 道具超额领至 `8`、已穿戴上限 `1` 戒指超额领至 `3`，而守卫与 `RewardInventory.give` 均已精准拦截。

## 3. 防御胶囊契约（`L062_CashStoragePossessionGuard`）

- `readMaxPossessionLimit(Connection connection, long itemRowId)`：检测 `ItemInfo` 表与 `MaxPossessionLimit` 列是否存在；不存在或无记录时安全返回 `0`，否则返回 `Math.max(0, MaxPossessionLimit)`。
- `isWithinPossessionLimit(Connection connection, long characterId, long itemRowId, String itemId, int quantity)`：
  - 复用调用方现有 `Connection`（无额外连接、无事务提交、不触发 `SQLITE_BUSY`）。
  - `quantity <= 0`、`characterId <= 0` 或 `itemId` 为空时直接返回 `false`。
  - `maxPossessionLimit <= 0` 时返回 `true`，100% 保留无限持常规道具原有合堆与领取语义。
  - `maxPossessionLimit > 0` 时调用 `RewardInventory.totalCount(connection, characterId, itemId)` 并经 `Math.addExact(owned, (long) quantity) <= maxPossessionLimit` 校验，捕获 `ArithmeticException` 视作超限返回 `false`。

## 4. 统一集成窗口 1 行接线补丁

> 说明：本批次严格遵守零冲突独占路径约束，未修改任何存量 `src/main/`、`src/test/` 文件。统一集成窗口内按以下 1 行补丁即可完成闭环。

### 目标文件：`server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java:L185-L200`

1. 文件头部导入：
   ```java
   import org.jfzr.redteam.guards.L062_CashStoragePossessionGuard;
   ```
2. 在 `transferStorageStacksWithSerials` 第 192 行（`var grants = new ArrayList<StorageGrant>();` 写入前）插入以下 1 行守卫：
   ```java
   if (!L062_CashStoragePossessionGuard.isWithinPossessionLimit(connection, claimToInventoryId, identifier, text, number)) { return null; }
   ```

### 接线后事务回滚与协议回包闭环

- 当守卫返回 `false` 时，`transferStorageStacksWithSerials` 在未执行任何 `UPDATE`/`INSERT` 前直接返回 `null`。
- 上游 `InventoryStorageStore.transferCashStorage`（`InventoryStorageStore.java:L273-L276`）命中 `if (grants == null)`，执行 `tx.rollback()` 并返回 `new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of())`。
- `character_cash_storage.status` 保持 `'STORED'`，玩家清理背包/个人仓腾出限持额度后可正常重试领取；协议层 `FeatureStorageRequests.claimWireCode` 返回原版 `1`（`INVENTORY_FULL`），不改变任何协议结构或错误码。
