// 【模块职责】实弹复现 L064 V2A 跨洗练存档回滚与 V2B 孤儿队列死锁，并隔离验证 L064_PendingReidentifyGuard 防御胶囊。
// 【上游入口与下游输出】驱动 EconomyPacketRouter、RepairAndOptionService 与 L064_PendingReidentifyGuard，核对 SQLite pending_reidentify_options 与词条状态。
// 【线程模型与不变量】全程使用临时目录独立 SQLite 与临时 XML，不触碰生产库或既有源码文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更防御胶囊或待确认逻辑后使用 java -ea org.jfzr.redteam.fuzz.L064_EnhanceEnchantFuzzTest 全量执行。

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L064_PendingReidentifyGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L064_EnhanceEnchantFuzzTest {
  private static final int[] CRC_TABLE = buildCrcTable();

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l064-pending-guard-fuzz-");
    Path resDir = seedResources(tmpDir.resolve("res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try {
      verifyV2aLiveExploitBaseline(tmpDir.resolve("v2a_baseline.db"));
      verifyV2aGuardInvalidationInTx(tmpDir.resolve("v2a_guard.db"), resDir);
      verifyV2bLiveOrphanDeadlockBaseline(tmpDir.resolve("v2b_baseline.db"), resDir);
      verifyV2bGuardPrunes5110AndUnblocks5101Confirm(tmpDir.resolve("v2b_confirm.db"), resDir);
      verifyV2bGuardPrunesOrphansAndUnblocks5101Cancel(tmpDir.resolve("v2b_cancel.db"), resDir);
      verifyV2bGuardEdgeCasesAndRollbackDurability(tmpDir.resolve("v2b_edge.db"), resDir);
      System.out.println("ALL L064 V2A/V2B EXPLOIT & GUARD CAPSULE TESTS PASSED (6/6)!");
    } finally {
      restoreResourceRoot(prevRoot);
    }
  }

  /** V2A live exploit proof: 0xD73C snapshot survives 0xCA0C reroll and 0x9F4C rolls it back. */
  private static void verifyV2aLiveExploitBaseline(Path dbPath) throws Exception {
    initSeededDb(dbPath);
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        stageViaD73c(ctx, session, channel, 0);
        check(pendingCount(db, 101L, 5101L) == 1, "0xD73C stages pending snapshot for 5101");

        // 0xCA0C single-line reroll uses Normal catalyst at consume slot 1 -> rolls NormalOpt=12.0.
        var ca0c = dispatchAndDrain(ctx, session, channel, buildCa0cPacket(1, 0));
        check(findOpcode(ca0c, 0x3234) || !ca0c.isEmpty(), "0xCA0C completes reroll on 5101");
        String afterCa0c = queryStats(db, 5101L);
        check(afterCa0c.contains("NormalOpt=12.0"), "0xCA0C replaced stats: " + afterCa0c);
        check(pendingCount(db, 101L, 5101L) == 1, "V2A repro: 0xCA0C leaked stale pending row");

        // Exploit: 0x9F4C confirm=true overwrites new 0xCA0C stats with stale 0xD73C snapshot.
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        String rolledBack = queryStats(db, 5101L);
        check(
            rolledBack.contains("CriticalDamage=88.0") && !rolledBack.contains("NormalOpt=12.0"),
            "V2A repro: 0x9F4C rolled back 0xCA0C stats to stale snapshot: " + rolledBack);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [1/6]: V2A baseline live exploit (0xD73C -> 0xCA0C -> 0x9F4C rollback)");
  }

  /** V2A guard capsule: invalidatePendingInTx atomically clears snapshot inside same tx. */
  private static void verifyV2aGuardInvalidationInTx(Path dbPath, Path resDir) throws Exception {
    initSeededDb(dbPath);
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        stageViaD73c(ctx, session, channel, 0);
        check(pendingCount(db, 101L, 5101L) == 1, "staged snapshot exists before guard test");

        // Rollback atomicity: invalidation inside rolled-back tx must NOT drop pending row.
        verifyInvalidateRollbackPreservesRow(db, 101L, 5101L);

        // Simulated 0xCA0C write tx with 1-line guard call in same SQLite transaction.
        simulateGuardedRerollTx(db, 101L, 5101L, "NormalOpt", 12.0);
        check(pendingCount(db, 101L, 5101L) == 0, "guard cleared pending row in same tx");

        // Subsequent 0x9F4C confirm=true cannot restore stale snapshot.
        var service = new RepairAndOptionService(db, resDir);
        var confirmResult = service.confirmPendingReidentify(101L, null, true);
        check(confirmResult == null, "confirmPendingReidentify returns null after invalidation");
        String finalStats = queryStats(db, 5101L);
        check(
            finalStats.equals("NormalOpt=12.0;"),
            "stale snapshot blocked from overwriting new reroll stats: " + finalStats);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/6]: V2A L064_PendingReidentifyGuard.invalidatePendingInTx verified");
  }

  /** V2B live exploit proof: deleting queue-head 5110 deadlocks confirm/cancel for 5101. */
  private static void verifyV2bLiveOrphanDeadlockBaseline(Path dbPath, Path resDir)
      throws Exception {
    initSeededDb(dbPath);
    stageTwoPendingAndDelete5110(dbPath);
    try (Database db = openDb(dbPath)) {
      var service = new RepairAndOptionService(db, resDir);
      expectIllegalArg(
          () -> service.confirmPendingReidentify(101L, null, true),
          "Not owned equipment",
          "V2B repro: confirm=true deadlocks on orphan 5110");
      expectIllegalArg(
          () -> service.confirmPendingReidentify(101L, null, false),
          "Not owned equipment",
          "V2B repro: confirm=false deadlocks on orphan 5110");
      check(pendingCount(db, 101L, 5110L) == 1, "V2B repro: orphan 5110 still stuck after rollback");
      check(pendingCount(db, 101L, 5101L) == 1, "V2B repro: valid 5101 remains blocked behind 5110");
    }
    System.out.println("PASS [3/6]: V2B baseline orphan queue-head deadlock (5110 blocks 5101)");
  }

  /** V2B guard capsule (confirm path): pruning deleted 5110 unblocks confirm=true on 5101. */
  private static void verifyV2bGuardPrunes5110AndUnblocks5101Confirm(Path dbPath, Path resDir)
      throws Exception {
    initSeededDb(dbPath);
    stageTwoPendingAndDelete5110(dbPath);
    try (Database db = openDb(dbPath)) {
      try (Connection conn = db.open()) {
        var selected = L064_PendingReidentifyGuard.pruneOrphanPendingAndSelectLatest(conn, 101L, null);
        check(selected != null && selected.instanceId() == 5101L, "guard selects valid 5101");
        check(selected.candidateOptions().containsKey("CriticalDamage"), "candidate options decoded");
      }
      check(pendingCount(db, 101L, 5110L) == 0, "orphan 5110 automatically deleted");
      check(pendingCount(db, 101L, 5101L) == 1, "valid 5101 preserved for confirm");

      var service = new RepairAndOptionService(db, resDir);
      var confirmed = service.confirmPendingReidentify(101L, null, true);
      check(confirmed != null && confirmed.instance() == 5101L && confirmed.confirmed(),
          "confirmPendingReidentify(confirm=true) succeeds on 5101");
      check(pendingCount(db, 101L, 5101L) == 0, "5101 pending row cleared after confirm");
      String stats = queryStats(db, 5101L);
      check(stats.contains("CriticalDamage=88.0"), "5101 applied candidate options: " + stats);
    }
    System.out.println("PASS [4/6]: V2B guard prunes deleted 5110 and unblocks 5101 confirm=true");
  }

  /** V2B guard capsule (cancel path): prunes deleted 5110 + transferred 5111, unblocks 5101 cancel. */
  private static void verifyV2bGuardPrunesOrphansAndUnblocks5101Cancel(Path dbPath, Path resDir)
      throws Exception {
    initSeededDb(dbPath);
    stageTwoPendingAndDelete5110(dbPath);
    try (Database db = openDb(dbPath)) {
      // Also insert a transferred equipment 5111 (owned by character 102) with a newer pending row.
      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(102,10,1,'OtherHero',1,60,1000)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,"
          + "item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
          + "VALUES(5111,102,0,95111,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify')");
      exec(db, "INSERT INTO pending_reidentify_options VALUES("
          + "101,5111,'{\"AttackPower\":99.0}','[]','','','Reidentify_AllGood_01',9999999999999)");

      int pruned = L064_PendingReidentifyGuard.pruneOrphanPendingStandalone(db, 101L);
      check(pruned == 2, "standalone prune removed both deleted 5110 and transferred 5111: " + pruned);
      check(pendingCount(db, 101L, 5110L) == 0 && pendingCount(db, 101L, 5111L) == 0,
          "both orphan rows removed");

      var service = new RepairAndOptionService(db, resDir);
      var cancelled = service.confirmPendingReidentify(101L, null, false);
      check(cancelled != null && cancelled.instance() == 5101L && !cancelled.confirmed(),
          "confirmPendingReidentify(confirm=false) succeeds on 5101");
      check(pendingCount(db, 101L, 5101L) == 0, "5101 pending row cleared after cancel");
      check(queryStats(db, 5101L).equals("AttackPower=123.5;CriticalRating=45.0;"),
          "5101 cancel preserved original stats");
    }
    System.out.println("PASS [5/6]: V2B guard prunes deleted+transferred orphans and unblocks 5101 cancel");
  }

  /** Verifies pre-step durability across downstream rollback, explicit instanceId, and empty queue. */
  private static void verifyV2bGuardEdgeCasesAndRollbackDurability(Path dbPath, Path resDir)
      throws Exception {
    initSeededDb(dbPath);
    stageTwoPendingAndDelete5110(dbPath);
    try (Database db = openDb(dbPath)) {
      // Standalone prune commits before a simulated downstream business rollback.
      int pruned = L064_PendingReidentifyGuard.pruneOrphanPendingStandalone(db, 101L);
      check(pruned == 1, "standalone pre-step pruned orphan 5110");
      try (Connection conn = db.open();
          Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        tx.execute("ROLLBACK");
      }
      check(pendingCount(db, 101L, 5110L) == 0, "orphan deletion survives downstream tx rollback");

      // Explicit optionalInstanceId lookup for existing 5101 succeeds, missing 5110 returns null.
      try (Connection conn = db.open()) {
        var hit = L064_PendingReidentifyGuard.pruneOrphanPendingAndSelectLatest(conn, 101L, 5101L);
        check(hit != null && hit.instanceId() == 5101L, "explicit instanceId 5101 selected");
        var miss = L064_PendingReidentifyGuard.pruneOrphanPendingAndSelectLatest(conn, 101L, 5110L);
        check(miss == null, "deleted explicit instanceId 5110 returns null");
      }

      // Delete 5101 too -> queue becomes completely empty and returns null cleanly.
      exec(db, "DELETE FROM character_inventory WHERE id=5101");
      try (Connection conn = db.open()) {
        var empty = L064_PendingReidentifyGuard.pruneOrphanPendingAndSelectLatest(conn, 101L, null);
        check(empty == null, "all-orphan queue prunes cleanly and returns null");
      }
      check(pendingCount(db, 101L, 5101L) == 0, "last orphan 5101 deleted");
    }
    System.out.println("PASS [6/6]: V2B rollback durability, explicit instanceId, and empty-queue edges");
  }

  private static void stageTwoPendingAndDelete5110(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        stageViaD73c(ctx, session, channel, 0);
        // Ensure 5110 has strictly greater created_at_ms so it sits at queue head.
        exec(db, "UPDATE pending_reidentify_options SET created_at_ms=1000 WHERE instance_id=5101");
        stageViaD73c(ctx, session, channel, 1);
        exec(db, "UPDATE pending_reidentify_options SET created_at_ms=2000 WHERE instance_id=5110");
        check(pendingCount(db, 101L, 5101L) == 1 && pendingCount(db, 101L, 5110L) == 1,
            "both 5101 and 5110 staged in pending_reidentify_options");
        // Simulate disassemble/sell of queue-head equipment 5110.
        exec(db, "DELETE FROM character_inventory WHERE id=5110");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyInvalidateRollbackPreservesRow(
      Database db, long charId, long instanceId) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      int deleted = L064_PendingReidentifyGuard.invalidatePendingInTx(conn, charId, instanceId);
      check(deleted == 1, "invalidatePendingInTx reports 1 deleted row inside tx");
      tx.execute("ROLLBACK");
    }
    check(pendingCount(db, charId, instanceId) == 1, "rollback restores pending row atomically");
  }

  private static void simulateGuardedRerollTx(
      Database db, long charId, long instanceId, String statKey, double statVal) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try (PreparedStatement del = conn.prepareStatement(
              "DELETE FROM equipment_instance_status WHERE instance_id=? AND source='p3:SDB-identify'");
          PreparedStatement ins = conn.prepareStatement(
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
                  + "VALUES(?,'STATUS',?,?,'p3:SDB-identify')")) {
        del.setLong(1, instanceId);
        del.executeUpdate();
        ins.setLong(1, instanceId);
        ins.setString(2, statKey);
        ins.setDouble(3, statVal);
        ins.executeUpdate();
      }
      int removed = L064_PendingReidentifyGuard.invalidatePendingInTx(conn, charId, instanceId);
      check(removed == 1, "guarded reroll tx deleted 1 stale pending row");
      int second = L064_PendingReidentifyGuard.invalidatePendingInTx(conn, charId, instanceId);
      check(second == 0, "second invalidatePendingInTx in same tx is idempotent");
      tx.execute("COMMIT");
    }
  }

  private static void stageViaD73c(
      GameContext ctx, Session session, EmbeddedChannel channel, int equipSlot) {
    var payload = buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, equipSlot, "");
    var replies = dispatchAndDrain(ctx, session, channel, nativePacket(0xD73C, payload));
    check(findReidentifyResult(replies) == 0, "0xD73C succeeded for equipSlot=" + equipSlot);
  }

  private static Packet buildCa0cPacket(int useSlot, int targetSlot) {
    byte[] payload = new PacketWriter().u32(useSlot).u32(targetSlot).toByteArray();
    return nativePacket(0xCA0C, payload);
  }

  private static byte[] buildReidentifyPayload(
      String itemId, String protectorId, long tab, int slot, String evalId) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(itemId))
        .bytes(RoleListBuilder.wstr(protectorId))
        .u32(tab)
        .u16(slot)
        .bytes(RoleListBuilder.wstr(evalId))
        .fieldTag("ChangeOptions")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0)
        .toByteArray();
  }

  private static void initSeededDb(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      db.applySchema();
      EquipmentMigration.apply(db);
      seedDb(db);
    }
  }

  private static Database openDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static GameContext newContext(Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("l064-fuzz", channel, Stage.GAME);
    session.account("l064_tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    check(EconomyPacketRouter.tryHandle(ctx, session, uplink),
        "EconomyPacketRouter handled 0x" + Integer.toHexString(uplink.opcode()));
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int findReidentifyResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == 0x3234) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static boolean findOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static long pendingCount(Database db, long charId, long instanceId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM pending_reidentify_options WHERE character_id=? AND instance_id=?")) {
      ps.setLong(1, charId);
      ps.setLong(2, instanceId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT status_key, value FROM equipment_instance_status "
                + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectIllegalArg(ThrowingWork work, String expectedSubstring, String label)
      throws Exception {
    try {
      work.run();
    } catch (IllegalArgumentException ex) {
      check(ex.getMessage() != null && ex.getMessage().contains(expectedSubstring),
          label + " unexpected message: " + ex.getMessage());
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  @FunctionalInterface
  private interface ThrowingWork {
    void run() throws Exception;
  }

  private static void check(boolean condition, String msg) {
    assert condition : msg;
    if (!condition) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void restoreResourceRoot(String prevRoot) {
    if (prevRoot == null) {
      System.clearProperty("jfzr.resourceRoot");
    } else {
      System.setProperty("jfzr.resourceRoot", prevRoot);
    }
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'l064_tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(101,10,0,'ReidHero',1,60,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
              + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
              + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
              + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
              + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(106,'Reidentify_Normal_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5101,101,0,95101,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5110,101,1,95110,101,'Weapon_Reid_01',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5102,101,0,95102,102,'Reidentify_AllGood_01',1,0,10,0,0,'RARE',0,''),"
              + "(5106,101,1,95106,106,'Reidentify_Normal_01',1,1,10,0,0,'RARE',0,'')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify'),"
              + "(5110,'STATUS','AttackPower',200.0,'p3:SDB-identify'),"
              + "(5110,'STATUS','CriticalRating',50.0,'p3:SDB-identify')");
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses>"
            + "</item></OptionDetails>"
            + "<GoodOptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"CriticalDamage\"/>"
            + "<ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"),
        "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream),
        stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }
}
