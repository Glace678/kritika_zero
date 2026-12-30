# L003 转职鉴权器接线说明（Wiring Guide）

## 1. 模块边界与文件清单

本任务严格遵守 200 路并发文件锁，仅新增以下文件，未改动任何存量共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l003/L003ErrorCode.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003RejectionException.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003VanillaLineageCatalog.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003ClassLineagePolicy.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003VoucherCatalog.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003ClassChangeAuthenticator.java`
- `server-source/src/test/java/org/jfzr/expansion/L003VoucherAndLineageTest.java`

## 2. 权威鉴权与事务扣券接线

下游转职执行器或协议处理器应在自身的 `WriteTxn` 内直接调用 `L003ClassChangeAuthenticator.authenticateAndConsumeInTx(conn, request)`（或由独立入口调用 `authenticateAndConsume(database, request)`）：

```java
var request = new L003ClassChangeAuthenticator.Request(
    characterId, tab, slotIndex, expectedInventoryRowId, targetClassId);

try (Connection conn = database.open(); WriteTxn tx = new WriteTxn(conn)) {
  var receipt = L003ClassChangeAuthenticator.authenticateAndConsumeInTx(conn, request);
  // 1. 此处已由 L003ClassLineagePolicy 核验：非未一转基础职业、非 5 外传、同 ActionListId、非同职、同阶位（二转/EX 匹配 AwakeningProgressionDao）。
  // 2. 此处已由 L003VoucherCatalog 核验：character_inventory 归属/equipped=0/stack_count>=1/expire_time、ItemInfo 一致、SDB ClassChangeItemInfo 优先或原版 CN_Ticket_ClassChange_* 兜底、等级区间与目标匹配。
  // 3. 此处已在同一 WriteTxn 内调用 InventoryActionDao.consumeInventoryStackInTx(conn, (int) characterId, tab, slotIndex, 1) 完成权威扣券。
  // 4. 下游在此继续执行职业字段切换、技能/SP/快捷栏迁移与审计日志写入，最后统一 tx.commit()。
  tx.commit();
} catch (L003RejectionException rejected) {
  // 返回 rejected.errorCode() 给协议层；WriteTxn 关闭时自动回滚，背包与角色表零脏写。
}
```

## 3. 安全不变量

1. **绝不信任客户端 `itemId`**：`Request` 不接收客户端传入的 `itemId` 字符串，唯一真相来自服务端 `character_inventory` 与 `ItemInfo` 联表查询。
2. **SDB 优先 + 原版白名单兜底（Fail-Closed）**：
   - 若 SQLite 库内存在 `ClassChangeItemInfo` 表，则优先按表内 `VoucherType`（`GROUP` / `TARGET`）、`AllowedClasses`/`TargetClassId`/`ClassGroup`、`MinLevel`/`MaxLevel` 裁决；表中不存在的道具默认拒绝。
   - 若库内尚未导入 `ClassChangeItemInfo` 表，则按原版 `CN_Ticket_ClassChange_*` 规则解析（`AllLevel` 限定 Lv15~75，标准券限定 Lv15+），拒绝宝箱（`CN_Box_*` / `CN_TicketBox_*`）、药水、材料等一切非转职券道具。
3. **100% 忠于原版职业树**：
   - 7 个可转职母系：`WARRIOR`、`THIEF`、`MAGICGUNNER`、`F_SCYTHE_00`（仅开放 `F_SCYTHE_01` 血妖姬 / `F_SCYTHE_03` 魅罗刹，拒绝 `F_SCYTHE_02`）、`F_LOLITA_00`、`MONK`、`F_WARRIOR`。
   - 5 个外传职业（`SIDECHARACTER1`~`SIDECHARACTER5` 及 EX）恒定拒绝。
4. **先鉴权、后扣券**：所有检查通过后才调用 `InventoryActionDao.consumeInventoryStackInTx`，杜绝假道具或非法请求误扣库存。

## 4. 本地验证命令

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py --build-dir /tmp/jfzr-l003-build
javac --release 21 -encoding UTF-8 \
  -cp "/tmp/jfzr-l003-build/server.jar:../app/lib/*" \
  -d /tmp/jfzr-l003-build/test-classes \
  src/test/java/org/jfzr/expansion/L003VoucherAndLineageTest.java
java -Xmx256m \
  -cp "/tmp/jfzr-l003-build/test-classes:/tmp/jfzr-l003-build/server.jar:../app/lib/*" \
  org.jfzr.expansion.L003VoucherAndLineageTest
```
