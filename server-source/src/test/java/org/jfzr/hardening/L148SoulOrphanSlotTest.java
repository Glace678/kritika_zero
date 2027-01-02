/* 【模块职责】回归验证灵魂背包孤儿槽位映射（已删除或已穿戴灵魂）在 listSlots 只读过滤与 syncMissingSlotsInTxn 原子清理中的一致性。
 * 【上游入口与下游输出】通过 Phase9WireSoulInventory 公开入口驱动 SQLite 实库，核对 listSlots、storeSoulAtSlot、moveOrSwapSlot 与 p9_soul_slot 实态。
 * 【线程模型与不变量】每次运行独占临时 SQLite 目录并在 finally 彻底清理，不污染仓库；listSlots 保持只读，写事务先清理孤儿再分配空槽。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SoulInventorySlotSupport 后须先构建 server.jar 并以 java -ea 运行本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireSoulInventory;

public final class L148SoulOrphanSlotTest {
  private static int assertions;

  private L148SoulOrphanSlotTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-l148-soul-orphan-");
    try (Database db = new Database(tmpDir.resolve("soul_orphan.db").toString())) {
      seedSchema(db);
      verifyDeletedSoulOrphanCleanupAndReuse(db);
      verifyEquippedSoulPreservedDuringOrphanCleanup(db);
      verifyFullCapacityBoundaryOrphanReclaim(db);
      verifyCrossOwnerIsolation(db);
      System.out.println("{\"l148SoulOrphanSlotAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148SoulOrphanSlotTest failed: " + label);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO SoulInfo VALUES ('Soul_Fire','MIDDLE'),('Soul_Ice','RARE')");
  }

  private static void verifyDeletedSoulOrphanCleanupAndReuse(Database db) throws Exception {
    long owner = 1001L;
    long oid0 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 1, true, 0);
    long oid1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Ice", 2, true, 1);

    // 模拟外部或历史路径直接删除 p9_souls 行，留下指向 oid0 的孤儿 p9_soul_slot 记录
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner + " AND oid=" + oid0);

    // 1. listSlots 严格只读：不返回幽灵槽 0，也不在只读路径偷偷删除 p9_soul_slot 行
    Map<Integer, Long> listed = Phase9WireSoulInventory.listSlots(db, owner);
    check(!listed.containsKey(0), "listSlots 不应返回已删除灵魂的幽灵槽位 0");
    check(Long.valueOf(oid1).equals(listed.get(1)) && listed.size() == 1,
        "listSlots 仅返回有效未穿戴槽位 1");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + owner + " AND slot_index=0")
            == 1,
        "listSlots 必须保持只读，不在查询期间直接写库");

    // 2. storeSoulAtSlot 触发 syncMissingSlotsInTxn 首步清理孤儿并复用槽 0
    long oid2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 3, true, 0);
    Map<Integer, Long> afterStore = Phase9WireSoulInventory.listSlots(db, owner);
    check(Long.valueOf(oid2).equals(afterStore.get(0)), "storeSoulAtSlot 成功复用原孤儿槽位 0");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + owner + " AND oid=" + oid0)
            == 0,
        "原孤儿 oid0 已从 p9_soul_slot 清理");

    // 3. 再次制造槽 0 孤儿，验证 moveOrSwapSlot 可将槽 1 的灵魂正常移入槽 0
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner + " AND oid=" + oid2);
    check(!Phase9WireSoulInventory.listSlots(db, owner).containsKey(0),
        "再次制造孤儿后 listSlots 立即隐藏幽灵槽 0");
    Phase9WireSoulInventory.moveOrSwapSlot(db, owner, 1, 0);
    Map<Integer, Long> afterMove = Phase9WireSoulInventory.listSlots(db, owner);
    check(Long.valueOf(oid1).equals(afterMove.get(0)) && !afterMove.containsKey(1),
        "moveOrSwapSlot 成功清理孤儿并将槽 1 移入槽 0");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + owner) == 1,
        "moveOrSwapSlot 后 p9_soul_slot 与有效未穿戴 p9_souls 保持 1:1");
  }

  private static void verifyEquippedSoulPreservedDuringOrphanCleanup(Database db) throws Exception {
    long owner = 1002L;
    long oid0 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 1, true, 0);
    long oid1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Ice", 1, true, 1);

    // 穿戴 oid0（equipped=1），保留其在 p9_soul_slot 的槽位映射（兼容 L011SoulSlotStore 既有契约）
    Phase9WireSoulInventory.equipSoul(db, owner, oid0);
    // 删除 oid1 制造槽 1 孤儿
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner + " AND oid=" + oid1);

    Map<Integer, Long> listed = Phase9WireSoulInventory.listSlots(db, owner);
    check(listed.size() == 1 && Long.valueOf(oid0).equals(listed.get(0)) && !listed.containsKey(1),
        "listSlots 保留已穿戴灵魂槽 0，同时隐藏已删除灵魂的幽灵槽 1");

    // 复用槽 1 写入新灵魂时，清理槽 1 孤儿且不影响已穿戴灵魂槽 0
    long oid2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 0, false, 1);
    Map<Integer, Long> afterStore = Phase9WireSoulInventory.listSlots(db, owner);
    check(afterStore.size() == 2 && Long.valueOf(oid0).equals(afterStore.get(0))
            && Long.valueOf(oid2).equals(afterStore.get(1)),
        "清理孤儿槽 1 并复用写入时，已穿戴灵魂槽 0 保持稳定");
  }

  private static void verifyFullCapacityBoundaryOrphanReclaim(Database db) throws Exception {
    long owner = 1003L;
    long firstOid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 0, false, 0);
    for (int slot = 1; slot < Phase9WireSoulInventory.MAX_SOUL_CAPACITY; slot++) {
      Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Fire", 0, false, slot);
    }
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + owner) == 256,
        "满包边界前置：256 槽全满");

    // 删除槽 0 对应 p9_souls 行制造孤儿，同时直接插入 1 个未映射的有效未穿戴灵魂（总有效灵魂仍为 256）
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner + " AND oid=" + firstOid);
    execSql(
        db,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES ("
            + owner
            + ",'Soul_Ice',1,0,5)");
    long untrackedOid =
        scalar(db, "SELECT max(oid) FROM p9_souls WHERE owner=" + owner + " AND kind='Soul_Ice'");

    // listSlots 过滤槽 0 孤儿并将未映射灵魂投影到槽 0
    Map<Integer, Long> projected = Phase9WireSoulInventory.listSlots(db, owner);
    check(projected.size() == 256 && Long.valueOf(untrackedOid).equals(projected.get(0)),
        "满槽边界下 listSlots 过滤孤儿槽 0 并投影新灵魂到槽 0");

    // 写事务 moveOrSwapSlot(0, 1) 先清理槽 0 孤儿再补录 untrackedOid 到槽 0，不误判满包，随后成功互换 0 与 1
    long slot1Before = projected.get(1);
    Phase9WireSoulInventory.moveOrSwapSlot(db, owner, 0, 1);
    Map<Integer, Long> afterSwap = Phase9WireSoulInventory.listSlots(db, owner);
    check(afterSwap.size() == 256
            && Long.valueOf(slot1Before).equals(afterSwap.get(0))
            && Long.valueOf(untrackedOid).equals(afterSwap.get(1)),
        "满槽边界下 syncMissingSlotsInTxn 先清理孤儿再补录，不误判满包且互换成功");
  }

  private static void verifyCrossOwnerIsolation(Database db) throws Exception {
    long ownerA = 1004L;
    long ownerB = 1005L;
    long a0 = Phase9WireSoulInventory.storeSoulAtSlot(db, ownerA, "Soul_Fire", 0, false, 0);
    long b0 = Phase9WireSoulInventory.storeSoulAtSlot(db, ownerB, "Soul_Ice", 0, false, 0);

    // 仅给 ownerB 制造孤儿，ownerA 执行写操作不应影响 ownerB 的表记录
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + ownerB + " AND oid=" + b0);
    Phase9WireSoulInventory.moveOrSwapSlot(db, ownerA, 0, 1);
    check(Long.valueOf(a0).equals(Phase9WireSoulInventory.listSlots(db, ownerA).get(1)),
        "无孤儿角色正常移动槽位成功");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + ownerB + " AND slot_index=0")
            == 1,
        "ownerA 的孤儿清理严格按 owner 隔离，不误删 ownerB 记录");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing scalar result for: " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响测试结果
        }
      });
    }
  }
}
