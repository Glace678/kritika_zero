# L079 红队审计与 1 行接线补丁报告：保存箱合堆绑定态与强化态隔离缺口

## 1. 漏洞摘要与根因定位

- **缺陷位置**：
  - `server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java:L41-L69`（`partialStacks`）
  - `server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java:L71-L121`（`mergeCashStorageStacks`）
  - 上游事务入口：`server-source/src/main/java/org/jfzr/feature/InventoryStorageStore.java:L248-L284`（`transferCashStorage`）
- **根因**：
  `CashStorageStacks.partialStacks` 在筛选背包内可合并的未满堆叠时，仅通过 `hasInventoryColumn(db, "expire_time")` 探测并附加 `AND COALESCE(expire_time,'')=''`，以及硬编码 `AND COALESCE(option_choice,'')=''`，**完全未探测并过滤 `character_inventory.is_bound` 与 `enhance_level`**。
  当角色背包中已存在同 `item_row_id` / `item_id` 的已绑定（`is_bound=1`）或已强化（`enhance_level>0`）未满堆叠时，`mergeCashStorageStacks` 会直接执行 `UPDATE character_inventory SET stack_count=?`，将保存箱领取的未绑定付费商城道具静默并入绑定堆叠，导致付费道具不可逆地转为永久绑定（或污染强化态堆叠）。

---

## 2. 同仓权威契约对比依据

同仓库其他核心物品流转路径均已通过列探测严格执行实例级 `is_bound` 绑定隔离：

| 模块与坐标 | 权威实现方式 | 隔离契约 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/feature/AuctionMarket.java:L35-L36` | `TradeModels.columnExists(connection, "character_inventory", "is_bound")` 动态拼接 `AND COALESCE(v.is_bound, 0) = 0` | 禁止已绑定实例进入拍卖行挂牌，缺列旧库自动跳过 |
| `server-source/src/main/java/org/jfzr/economy/BankItemTransfers.java:L129-L132` | `hasTableColumn(connection, "character_inventory", "is_bound")` 动态读取 `COALESCE(is_bound,0)` | 仓库存取全程保留并隔离实例绑定态，禁止未绑定与已绑定静默混堆 |

---

## 3. 实弹复现与回归验证证据（基线 `c76e293b7`）

在提交 `c76e293b7` 上运行独立临时 SQLite 实弹回归 `org.jfzr.redteam.race.L079_CashStorageMergeGuardTest`：

1. **基线探针（未接线）**：角色 `1001` 背包 0 号槽预置 `MAT_Potion_Red`（`stack_count=5, is_bound=1`），保存箱订单 `9001` 存放 10 个未绑定 `MAT_Potion_Red`。调用 `FeatureDb.claimToInventory(1001, 9001, 1)` 返回 `code=OK`，背包行直接合并为 `[slot=0, count=15, is_bound=1]`，复现 `l079-r3-probes-c76e293b7.log` 结论。
2. **防线回归（4 组核心场景 + 满包回滚边界）**：
   - 场景 (a)：背包 0 号槽为 `is_bound=1` 未满堆叠时，防线跳过 0 号槽，新开 1 号 `is_bound=0` 槽位（`count=10`），0 号槽保持 `count=5, is_bound=1`。
   - 边界 (a2)：背包容量为 1（无空位）且唯一同 `item_id` 槽位为 `is_bound=1` 时，绝不降级合堆，返回 `INVENTORY_FULL` 并完整回滚（保存箱仍为 `STORED`）。
   - 场景 (b)：0 号槽 `is_bound=1` 与 1 号槽 `is_bound=0` 共存时，防线精准命中 1 号未绑定槽位合并（`3 -> 13`），0 号槽不受影响。
   - 场景 (c)：背包存在 `enhance_level>0`、非空 `option_choice`、非空 `expire_time` 槽位时一律排除，仅放行干净未绑定未强化槽位。
   - 场景 (d)：缺失 `is_bound` / `enhance_level` / `expire_time` 列的旧版精简 Schema 下，`buildSafeMergeFilterSql` 返回空串、`findSafePartialStacks` 正常执行，不抛 `SQLITE_ERROR`。

实测命令与输出：

```text
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
BUILD OK: 1850 sources, 5599 classes

LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l079-test-classes:server-source/build/server.jar:app/lib/*" org.jfzr.redteam.race.L079_CashStorageMergeGuardTest
PASS [Probe]: baseline reproduced CASH_STORAGE_BOUND_MERGE code=OK rows=[slot=0,count=15,is_bound=1]
PASS [1/4]: scenario (a) bound slot skipped, new unbound slot 1 opened (count=10, is_bound=0)
PASS [Edge]: full bag with only bound stack rejected with INVENTORY_FULL and rolled back
PASS [2/4]: scenario (b) merged strictly into unbound slot 1 (count=13), bound slot 0 untouched
PASS [3/4]: scenario (c) excluded enhance_level>0, option_choice, expire_time; selected clean slot 3
PASS [4/4]: scenario (d) legacy stripped schema (no is_bound/enhance_level/expire_time) executed cleanly
PASS L079_CashStorageMergeGuardTest (baselineProbe + 4 suites + fullBagRollback verified)
```

---

## 4. 零冲突防线胶囊契约

本批次严格遵守 200 路并发零冲突写锁，不修改任何存量 `src/main/`、`src/test/` 或 Astra 禁区文件，新增 3 个 L079 独占文件：

- **防线胶囊**：`server-source/src/main/java/org/jfzr/redteam/guards/L079_CashStorageMergeGuard.java`
- **实弹单测**：`server-source/src/test/java/org/jfzr/redteam/race/L079_CashStorageMergeGuardTest.java`
- **接线报告**：`docs/redteam_audit/L079_cash_storage_merge_dossier.md`

### 核心 API

1. `L079_CashStorageMergeGuard.buildSafeMergeFilterSql(Connection db)`
   - 单次执行 `PRAGMA table_info(character_inventory)` 探测列存在性，按存在列依次拼接：
     - ` AND COALESCE(is_bound,0)=0`
     - ` AND COALESCE(enhance_level,0)=0`
     - ` AND COALESCE(expire_time,'')=''`
   - 列不存在时自动跳过对应谓词，完全向后兼容旧版精简 Schema。
2. `L079_CashStorageMergeGuard.findSafePartialStacks(Connection db, long characterId, int tab, long itemRow, String itemId, int capacity, int cap)`
   - 直接返回满足绑定态、强化态、词条态与时效态隔离的 `List<PartialStack>`（按 `slot_index` 升序）。

---

## 5. 次日集成窗口 1 行接线补丁

待集成窗口打开后，仅需在 `server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java:L44-L53` 的 `partialStacks` 中接入 1 行调用（将原有 `expireFilter` 替换为 `L079_CashStorageMergeGuard.buildSafeMergeFilterSql(db)`，或在 `expireFilter` 后直接追加）：

```diff
--- a/server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java
+++ b/server-source/src/main/java/org/jfzr/feature/CashStorageStacks.java
@@ -41,15 +41,14 @@ final class CashStorageStacks {
   private static List<PartialStack> partialStacks(
       Connection db, long characterId, int tab, long itemRow, String itemId, int capacity, int cap)
       throws Exception {
-    String expireFilter =
-        hasInventoryColumn(db, "expire_time") ? " AND COALESCE(expire_time,'')=''" : "";
+    String safeFilter = org.jfzr.redteam.guards.L079_CashStorageMergeGuard.buildSafeMergeFilterSql(db);
     String sql = "SELECT id,slot_index,stack_count,"
         + " ((coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295))"
         + " FROM character_inventory WHERE character_id=?"
         + " AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0"
         + " AND slot_index<? AND stack_count>0 AND stack_count<?"
         + " AND COALESCE(option_choice,'')=''"
-        + expireFilter
+        + safeFilter
         + " ORDER BY slot_index";
```

### 接线后行为契约

- 仅收敛 `InventoryStorageStore.transferCashStorage -> CashStorageStacks.mergeCashStorageStacks` 的背包合堆候选筛选范围。
- 完整保持原版背包页签索引、最大堆叠上限 `MaxStackCount`、64 位序列号分配与既有返回码（`OK` / `INVENTORY_FULL` / `NO_ITEM` / `ALREADY_RECEIVE`）不变。
- 当背包无空位且唯一同 `item_id` 未满槽位为 `is_bound=1` 时，`mergeCashStorageStacks` 不合堆、`insertRemainingCashStorage` 返回 `false`、`transferCashStorage` 执行 `tx.rollback()` 并返回 `INVENTORY_FULL`。

---

## 6. 回滚说明

- **接线前（当前 PR）**：删除以下 3 个 L079 独占文件即可完全回滚，无任何存量代码或数据库结构残留：
  1. `server-source/src/main/java/org/jfzr/redteam/guards/L079_CashStorageMergeGuard.java`
  2. `server-source/src/test/java/org/jfzr/redteam/race/L079_CashStorageMergeGuardTest.java`
  3. `docs/redteam_audit/L079_cash_storage_merge_dossier.md`
- **接线后**：仅需撤销 `CashStorageStacks.java:L44-L53` 的 1 行调用替换，恢复原 `expireFilter` 即可瞬时回滚，无数据库 Migration 残留。
