# L003 接线说明：转职单事务不兼容装备/时装原子卸回背包

## 1. 模块定位与文件边界

- 新增业务实现：`server-source/src/main/java/org/jfzr/expansion/l003/L003EquipmentCompatibilityService.java`
- 新增业务异常：`server-source/src/main/java/org/jfzr/expansion/l003/InsufficientInventorySpaceException.java`
- 新增回归测试：`server-source/src/test/java/org/jfzr/expansion/L003EquipmentRollbackTest.java`
- 零存量共享 `.java` 改动，不触碰 Astra 禁区。

## 2. 转职主事务接线方式

在转职编排层开启的同一 `WriteTxn` 内，与扣减转职券、更新 `game_character.class_id` 顺序执行：

```java
try (Connection conn = db.open();
    WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
  // 1. 扣减转职券（校验归属与数量）
  // 2. 更新 game_character.class_id = targetClassId
  // 3. 同事务扫描 character_equipment + p3_worn 并原子卸回对应背包页签
  var unequipResult =
      L003EquipmentCompatibilityService.unequipIncompatibleInTxn(conn, characterId, targetClassId);
  tx.commit();
  // 4. 提交成功后刷新客户端装备快照、背包页签与 Wardrobe 属性面板
} catch (InsufficientInventorySpaceException full) {
  // WriteTxn.close() 自动执行 ROLLBACK，转职券/职业/装备/时装全部回滚
  // 向客户端返回背包空间不足错误码（full.errorCode() == "INVENTORY_FULL"），可附带 full.bagTabCode()
}
```

## 3. 核心契约与不变量

1. **职业白名单权威来源**：按目标职业 `targetClassId` 查询 `ClassInfo.EquipCategories`（`|` 分隔），`ItemInfo.EquipInfo_EquipCategory` 为空/空白的通用件保持穿戴，非空且不在白名单的条目纳入待卸清单。
2. **双表联扫与目标页签映射**：
   - `character_equipment`：经 `equipment_slot_map.inventory_tab`（缺省 `EQUIPMENT_TAB`）+ `inventory_tab_map(scope='ROLE')` 映射目标页签。
   - `p3_worn`：按 `tab == 3 ? PET_TAB(scope='PET') : AVATAR_TAB(scope='AVATAR')` 经 `inventory_tab_map` 映射目标页签。
3. **先全量预检、再逐件落库**：
   - 对每个目标页签调用 `InventoryCapacityDao.capacity(conn, characterId, bagTab)` 获取权威容量上限 `cap`。
   - 扫描 `character_inventory` 中 `equipped=0 AND slot_index>=0` 的已占槽位，按升序计算 `[0, cap)` 空闲槽位列表。
   - 任一页签 `freeSlots.size() < pendingItems.size()` 立即抛出 `InsufficientInventorySpaceException`，触发整笔 `WriteTxn` 回滚，绝不产生半提交。
4. **严格合法槽位键与副表零损伤**：
   - 逐件 `DELETE` `character_equipment` / `p3_worn`（断言 `executeUpdate() == 1`）并 `UPDATE character_inventory SET equipped=0, tab=?, slot_index=?, slot_key=SlotKey.of(slotIndex)`（断言 `executeUpdate() == 1`，绝不落库 `slot_index=-1`）。
   - 不修改或删除 `equipment_instance_status`、`equipment_instance_socket`、`equipment_instance_enchant`、`p3_dye` 等实例副表，确保强化/镶嵌/附魔/染色 100% 保留。
   - 严禁逐件调用自带独立事务的 `EquipmentActionDao.change()` 或 `Phase3Gear.change()`。

## 4. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l003-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l003-tc \
  server-source/src/test/java/org/jfzr/expansion/L003EquipmentRollbackTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l003-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L003EquipmentRollbackTest
```
