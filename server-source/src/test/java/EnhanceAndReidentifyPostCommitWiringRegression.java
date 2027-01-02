/* 【模块职责】端到端回归验证 EnhanceSync CAS 冲突隔离、SQLite 异常非吞错与 L081_PostCommitSyncGuard 生产接线。
 * 【上游入口与下游输出】通过临时 SQLite 与 EmbeddedChannel 驱动 EnhanceSync.handle 与 EconomyPacketRouter.tryHandle。
 * 【线程模型与不变量】仅操作临时目录与内存通道，使用 SQLite 触发器确定性复现 CAS 与提交后并发移包/换装。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EnhanceSync 或 EconomyPacketRouter 提交/回包路径后运行本测试。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EnhanceAndReidentifyPostCommitWiringRegression {
  private static final int OP_ENHANCE_REQ = 0xE61E;
  private static final int OP_ENHANCE_RES = 0x18AE;
  private static final int OP_NOTICE = 3695;
  private static final int OP_BAG_SLOT = 60812;
  private static final int OP_EQUIP_DELTA = 0x4BE3;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int OP_REIDENTIFY_RES = 0x3234;

  private static final int[] CRC_TABLE = crcTable();

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l081-wiring-reg-");
    try {
      testEnhanceCasConflictUnlocksUiWithoutThrowing(tempDir);
      testEnhanceSqlExceptionUnlocksUiAndPropagates(tempDir);
      testEnhancePostCommitBagMoveDegradesAndEmitsMandatoryPackets(tempDir);
      testEnhancePostCommitWornUnequipDegradesAndEmitsMandatoryPackets(tempDir);
      testReidentifyImmediateAndStagedPostCommitMoveKeepsResultZero(tempDir);
      System.out.println("ALL ENHANCE CAS & L081 POST-COMMIT WIRING REGRESSION TESTS PASSED (5/5)");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testEnhanceCasConflictUnlocksUiWithoutThrowing(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("enhance-cas.db");
    try (Database db = openSoloDb(dbPath)) {
      seedEnhanceDb(db, 5);
      // RAISE(IGNORE) causes UPDATE character_inventory to return 0 affected rows -> CAS IllegalStateException.
      exec(
          db,
          "CREATE TRIGGER sim_enhance_cas BEFORE UPDATE OF enhance_level ON character_inventory "
              + "BEGIN SELECT RAISE(IGNORE); END;");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db, Path.of("resource-minimal").toAbsolutePath())) {
        Session session = onlineSession(ch);
        Packet req = buildEnhancePacket(0, 1, 1, 4, EnhanceService.MATERIAL, false);
        boolean handled = EnhanceSync.handle(ctx, session, req);
        check(handled, "EnhanceSync.handle must return true on CAS conflict without throwing");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "CAS conflict must emit 0x18AE unlock frame");
        Packet res = firstOpcode(pkts, OP_ENHANCE_RES);
        check(readEnhanceResultCode(res) == 1L, "CAS conflict 0x18AE must have Result=1");
        check(countOpcode(pkts, OP_NOTICE) == 1, "CAS conflict must emit Chinese notice");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 5000000L,
            "CAS conflict must roll back gold");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 20L,
            "CAS conflict must roll back enhance stone");
        check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11") == 5L,
            "CAS conflict must not mutate enhance_level");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [1/5]: Enhance CAS IllegalStateException unlocks UI (0x18AE Result=1) without throwing");
  }

  private static void testEnhanceSqlExceptionUnlocksUiAndPropagates(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("enhance-sql-fail.db");
    try (Database db = openSoloDb(dbPath)) {
      seedEnhanceDb(db, 0);
      exec(
          db,
          "CREATE TRIGGER sim_sql_abort BEFORE UPDATE OF enhance_level ON character_inventory "
              + "BEGIN SELECT RAISE(ABORT, 'simulated disk I/O error'); END;");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db, Path.of("resource-minimal").toAbsolutePath())) {
        Session session = onlineSession(ch);
        Packet req = buildEnhancePacket(0, 1, 1, 4, EnhanceService.MATERIAL, false);
        boolean caughtSqlWrapped = false;
        try {
          EnhanceSync.handle(ctx, session, req);
        } catch (IllegalStateException ex) {
          caughtSqlWrapped = ex.getCause() instanceof SQLException;
        }
        check(caughtSqlWrapped, "genuine SQLException must not be swallowed");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "SQLException must still emit 0x18AE unlock frame");
        check(readEnhanceResultCode(firstOpcode(pkts, OP_ENHANCE_RES)) == 1L,
            "SQLException unlock frame must carry Result=1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/5]: Enhance genuine SQLException unlocks UI and propagates without swallowing");
  }

  private static void testEnhancePostCommitBagMoveDegradesAndEmitsMandatoryPackets(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("enhance-bag-move.db");
    try (Database db = openSoloDb(dbPath)) {
      seedEnhanceDb(db, 0);
      exec(
          db,
          "CREATE TRIGGER sim_bag_move AFTER UPDATE OF enhance_level ON character_inventory "
              + "WHEN NEW.id = 11 BEGIN "
              + "UPDATE character_inventory SET equipped = 1 WHERE id = 11; END;");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db, Path.of("resource-minimal").toAbsolutePath())) {
        Session session = onlineSession(ch);
        Packet req = buildEnhancePacket(0, 1, 1, 4, EnhanceService.MATERIAL, false);
        boolean handled = EnhanceSync.handle(ctx, session, req);
        check(handled, "EnhanceSync.handle must succeed without throwing when bag target moved");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_BAG_SLOT) == 1,
            "stale equipment 60812 skipped; stone 60812 still emitted");
        check(countOpcode(pkts, OP_GOLD_SYNC) == 1, "gold sync (9317) must be emitted");
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "0x18AE result must be emitted");
        Packet res = firstOpcode(pkts, OP_ENHANCE_RES);
        check(readEnhanceResultCode(res) == 0L && readEnhanceResultLevel(res) == 1L,
            "0x18AE must carry real committed Result=0 and level=+1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [3/5]: Enhance post-commit bag move degrades 60812 and delivers stone + gold + 0x18AE");
  }

  private static void testEnhancePostCommitWornUnequipDegradesAndEmitsMandatoryPackets(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("enhance-worn-unequip.db");
    try (Database db = openSoloDb(dbPath)) {
      seedEnhanceDb(db, 0);
      exec(
          db,
          "CREATE TRIGGER sim_worn_unequip AFTER UPDATE OF enhance_level ON character_inventory "
              + "WHEN NEW.id = 10 BEGIN "
              + "DELETE FROM character_equipment WHERE character_id = 1 AND slot = 'MAIN_WEAPON'; "
              + "END;");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db, Path.of("resource-minimal").toAbsolutePath())) {
        Session session = onlineSession(ch);
        Packet req = buildEnhancePacket(0, 0, 1, 4, EnhanceService.MATERIAL, true);
        boolean handled = EnhanceSync.handle(ctx, session, req);
        check(handled, "EnhanceSync.handle must succeed without throwing when worn target unequipped");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_EQUIP_DELTA) == 0, "stale 0x4BE3 must be skipped on worn unequip");
        check(countOpcode(pkts, OP_BAG_SLOT) == 1, "consumed stone 60812 must still be emitted");
        check(countOpcode(pkts, OP_GOLD_SYNC) == 1, "gold sync (9317) must be emitted");
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "0x18AE result must be emitted");
        Packet res = firstOpcode(pkts, OP_ENHANCE_RES);
        check(readEnhanceResultCode(res) == 0L && readEnhanceResultLevel(res) == 1L,
            "0x18AE must carry real committed Result=0 and level=+1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/5]: Enhance post-commit worn unequip degrades 0x4BE3 and delivers stone + gold + 0x18AE");
  }

  private static void testReidentifyImmediateAndStagedPostCommitMoveKeepsResultZero(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("reidentify-move.db");
    Path resDir = seedReidentifyResources(tempDir.resolve("reid-res"));
    try (Database db = openSoloDb(dbPath)) {
      seedReidentifyDb(db);
      exec(
          db,
          "CREATE TRIGGER sim_reid_move AFTER UPDATE OF option_choice ON character_inventory "
              + "WHEN NEW.id = 5101 BEGIN DELETE FROM character_inventory WHERE id = 5101; END;");
      exec(
          db,
          "CREATE TRIGGER sim_staged_move AFTER INSERT ON pending_reidentify_options "
              + "WHEN NEW.instance_id IN (5102, 5108) BEGIN "
              + "DELETE FROM character_inventory WHERE id = NEW.instance_id; END;");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db, resDir)) {
        Session session = onlineSession(ch);

        // 5a: 0xDAFF immediate reidentify (no modifiers) -> item 5101 deleted on commit
        Packet immediateReq =
            nativePacket(0xDAFF, buildReidentifyPayload("Reidentify_All_01", "", 0L, 0, "", List.of()));
        check(EconomyPacketRouter.tryHandle(ctx, session, immediateReq), "0xDAFF immediate handled");
        List<Packet> pkts1 = drainPackets(ch);
        check(countOpcode(pkts1, OP_BAG_SLOT) == 1, "immediate reidentify emits consumed scroll 60812");
        check(countOpcode(pkts1, OP_GOLD_SYNC) == 1, "immediate reidentify emits gold 9317");
        check(countOpcode(pkts1, OP_REIDENTIFY_RES) == 1, "immediate reidentify emits 0x3234");
        check(new PacketReader(firstOpcode(pkts1, OP_REIDENTIFY_RES).body()).u32() == 0L,
            "immediate reidentify must emit Result=0, never false Result=1");

        // 5b: 0xDAFF staged reidentify (with protector) -> item 5102 deleted on commit
        Packet stagedDaff =
            nativePacket(
                0xDAFF,
                buildReidentifyPayload(
                    "Reidentify_All_01", "Reidentify_Protect_01", 0L, 1, "", List.of()));
        check(EconomyPacketRouter.tryHandle(ctx, session, stagedDaff), "0xDAFF staged handled");
        List<Packet> pkts2 = drainPackets(ch);
        check(countOpcode(pkts2, OP_BAG_SLOT) >= 1, "staged 0xDAFF emits consumed scrolls 60812");
        check(countOpcode(pkts2, OP_GOLD_SYNC) == 1, "staged 0xDAFF emits gold 9317");
        check(countOpcode(pkts2, OP_REIDENTIFY_RES) == 1, "staged 0xDAFF emits 0x3234");
        check(new PacketReader(firstOpcode(pkts2, OP_REIDENTIFY_RES).body()).u32() == 0L,
            "staged 0xDAFF must emit Result=0, never false Result=1");

        // Clear pending record before next staged request on item 5108
        exec(db, "DELETE FROM pending_reidentify_options WHERE character_id = 1");

        // 5c: 0xD73C all-in-one staged reidentify -> item 5108 deleted on commit
        Packet stagedD73c =
            nativePacket(
                0xD73C,
                buildReidentifyPayload(
                    "Reidentify_All_01", "Reidentify_Protect_01", 0L, 2, "", List.of()));
        check(EconomyPacketRouter.tryHandle(ctx, session, stagedD73c), "0xD73C staged handled");
        List<Packet> pkts3 = drainPackets(ch);
        check(countOpcode(pkts3, OP_BAG_SLOT) >= 1, "staged 0xD73C emits consumed scrolls 60812");
        check(countOpcode(pkts3, OP_GOLD_SYNC) == 1, "staged 0xD73C emits gold 9317");
        int opAllInOne = P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE;
        check(countOpcode(pkts3, opAllInOne) == 1, "staged 0xD73C emits OP_REIDENTIFY_ALL_IN_ONE");
        check(new PacketReader(firstOpcode(pkts3, opAllInOne).body()).u32() == 0L,
            "staged 0xD73C must emit Result=0, never false Result=1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/5]: Reidentify immediate (0xDAFF) and staged (0xDAFF/0xD73C) post-commit move keep Result=0");
  }

  private static Packet buildEnhancePacket(
      int tab, int slot, int materialTab, int stoneSlot, String material, boolean worn) {
    byte[] body =
        new PacketWriter()
            .u32(tab)
            .u32(slot)
            .u16(OpcodeHash.hash16("RuneIndexes"))
            .u16(52878)
            .u32(0)
            .u32(stoneSlot)
            .u32(materialTab)
            .u32(worn ? 1 : 0)
            .u8(0)
            .bytes(RoleListBuilder.wstr(material))
            .u8(worn ? 1 : 0)
            .toByteArray();
    return new Packet(OP_ENHANCE_REQ, body);
  }

  private static byte[] buildReidentifyPayload(
      String itemId,
      String protectorId,
      long tab,
      int slot,
      String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(itemId))
            .bytes(RoleListBuilder.wstr(protectorId))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(evalId))
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static long readEnhanceResultCode(Packet pkt) {
    return new PacketReader(pkt.body()).u32();
  }

  private static long readEnhanceResultLevel(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    r.u32(); // result
    r.u16(); // RewardItems tag
    r.u16(); // 14652
    r.u32(); // 0
    r.u16(); // BlockExpiration tag
    r.u16(); // 30425
    r.u64(); // 0
    r.u32(); // losses
    return r.u32(); // level
  }

  private static Database openSoloDb(Path dbPath) {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedEnhanceDb(Database db, int initialEnh) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT, BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, EnhanceInfo_Enable TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INT, grade TEXT, attack_power REAL, src_file TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT DEFAULT '')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INT, slot_index INT, enabled INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_equipment(character_id INT, slot TEXT, equip_id INT, instance_id INT, PRIMARY KEY(character_id, slot))");
    exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1,'WARRIOR',1,'AttackPower')");
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,1)");
    exec(db, "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(101, 'TestUser', 'hash')");
    exec(db, "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 101, 0, 'HeroOne', 1, 70, 5000000)");
    exec(db, "INSERT OR REPLACE INTO ItemInfo VALUES"
        + "(1,'Sword_Online','EQUIPMENT_TAB',1,0,'LEGENDARY',100.0,'MAIN_WEAPON','70','true','','AttackPower','1000',''),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','','','','')");
    exec(db, "INSERT OR REPLACE INTO item_detail VALUES(1,'Sword_Online',70,'LEGENDARY',1000.0,'')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,8001,0,'Sword_Online',1,'LEGENDARY',100.0,1,1,0," + initialEnh + "),"
        + "(11,1,1,1,8002,0,'Sword_Online',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4,8005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0)");
    exec(db, "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES(1, 'MAIN_WEAPON', 1, 10)");
  }

  private static void seedReidentifyDb(Database db) throws Exception {
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db);
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT, BaseStatusId TEXT)");
    exec(db, "DROP TABLE IF EXISTS ItemInfo");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
            + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
            + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
            + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
            + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
            + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
            + "EquipInfo_BaseStatusId TEXT DEFAULT '', Disassemblable TEXT DEFAULT 'true')");
    exec(db, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INT, grade TEXT, attack_power REAL, src_file TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT NOT NULL DEFAULT '')");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT DEFAULT '')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INT, slot_index INT, enabled INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_equipment(character_id INT, slot TEXT, equip_id INT, instance_id INT, PRIMARY KEY(character_id, slot))");
    exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1,'WARRIOR',1,'AttackPower')");
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,1)");
    exec(db, "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(101, 'TestUser', 'hash')");
    exec(db, "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 101, 0, 'HeroOne', 1, 70, 5000000)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,EquipInfo_EquipPart,ItemLevel,"
            + "EquipInfo_MaxDurability,EquipInfo_Identified,EquipInfo_Status_key,"
            + "EquipInfo_Status_value,EquipInfo_SpecificIdentifyTableId,UsableInfo_UseEffect,"
            + "UsableInfo_Params_key,UsableInfo_Params_value,UsableInfo_TargetLimitGrade,"
            + "UsableInfo_TargetLimitItemLevel,UsableInfo_LimitLevel,Grade,MaxStackCount,"
            + "MaxPossessionLimit,src_file,EquipInfo_BaseStatusId) VALUES"
            + "(100,'Test_Rare_Weapon','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
            + "(101,'Reidentify_All_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
            + "(102,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
    exec(db, "INSERT OR REPLACE INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file) VALUES(100,'Test_Rare_Weapon',60,'RARE',1000.0,'')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
        + "(5101,1,0,0,9001,0,'Test_Rare_Weapon',100,'RARE',100.0,1,0,0,0,'p3:SDB-identify'),"
        + "(5102,1,1,1,9002,0,'Test_Rare_Weapon',100,'RARE',100.0,1,0,0,0,'p3:SDB-identify'),"
        + "(5108,1,2,2,9008,0,'Test_Rare_Weapon',100,'RARE',100.0,1,0,0,0,'p3:SDB-identify'),"
        + "(5103,1,0,0,9003,0,'Reidentify_All_01',101,'RARE',0.0,20,0,1,0,''),"
        + "(5104,1,1,1,9004,0,'Reidentify_Protect_01',102,'RARE',0.0,20,0,1,0,'')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
            + "character_id INTEGER NOT NULL,"
            + "instance_id INTEGER NOT NULL,"
            + "candidate_options_json TEXT NOT NULL,"
            + "baseline_options_json TEXT NOT NULL DEFAULT '',"
            + "locked_indices_json TEXT NOT NULL,"
            + "protector_item_id TEXT NOT NULL DEFAULT '',"
            + "evaluation_item_id TEXT NOT NULL DEFAULT '',"
            + "catalyst_item_id TEXT NOT NULL DEFAULT '',"
            + "created_at_ms INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id, instance_id))");
    exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES"
        + "(5101,'STATUS','AttackPower',10.0,'p3:SDB-identify'),(5101,'STATUS','MaxHp',50.0,'p3:SDB-identify'),"
        + "(5102,'STATUS','AttackPower',10.0,'p3:SDB-identify'),(5102,'STATUS','MaxHp',50.0,'p3:SDB-identify'),"
        + "(5108,'STATUS','AttackPower',10.0,'p3:SDB-identify'),(5108,'STATUS','MaxHp',50.0,'p3:SDB-identify')");
  }

  private static Path seedReidentifyResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"MaxHp\"/>"
            + "<ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses>"
            + "</item></OptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static Session onlineSession(EmbeddedChannel ch) {
    Session s = new Session("l081-wiring-test", ch, Stage.GAME);
    s.account("TestUser");
    s.accountId(101L);
    s.characterId(1);
    s.playerSerial(501);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static GameContext openGameContext(Path dbFile, Database db, Path resourceRoot)
      throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResAlt = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      restoreProp("jfzr.resourceRoot", prevResAlt);
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static Packet firstOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
  }

  private static int[] crcTable() {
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
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }
}
