/* 【模块职责】验证 P12TownConvenienceService 与 InventoryActionDao 的阶段 A 门控与阶段 B 原子闭环。
 * 【上游入口与下游输出】独立临时库运行，覆盖 0x2D13、0x5C02、0xD388 的在线拒绝、离线探针、落库、重登复读与回滚。
 * 【线程模型与不变量】每次场景独占临时 SQLite 库与 EmbeddedChannel，结束后关闭批引擎与通道。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整便利服务或库存 DAO 后运行 java -ea org.jfzr.feature.P12TownConvenienceRegression。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12TownConvenienceRegression {
  private static int checks;

  private P12TownConvenienceRegression() {}

  public static void main(String[] args) throws Exception {
    verifyPhaseAOfflineProbeAndOnlineFailClosed();
    verifyPhaseBApplyCashOptionClosedLoop();
    verifyPhaseBCanonicalSdbCashOptionClosedLoop();
    verifyPhaseBUnlockBankExpiredClosedLoop();
    verifyPhaseBShopTeleportVillageClosedLoop();
    System.out.println("PASS P12TownConvenienceRegression checks=" + checks);
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("P12TownConvenienceRegression failed: " + label);
    }
  }

  private static void verifyPhaseAOfflineProbeAndOnlineFailClosed() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-conv-a-");
    Path dbPath = dir.resolve("conv.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      try {
        seedBaseStockSchema(db);
        var dao = new P12WaveStateDao(db);

        // 1. Offline empty-body probe (matches P12AllWavesRegression 482-route contract)
        Session offline = new Session("offline-probe", null, null);
        offline.characterId(1);
        List<Packet> emitted = new ArrayList<>();
        check(
            P12WaveRouter.dispatch(
                db, offline, new Packet(P12InventoryTransformService.OP_UNLOCK_BANK_EXPIRED, new byte[0]),
                emitted::add),
            "offline 0x2D13 handled");
        check(emitted.isEmpty(), "offline 0x2D13 emits nothing");
        check(
            P12WaveRouter.dispatch(
                db, offline, new Packet(P12InventoryTransformService.OP_SHOP_TELEPORT_VILLAGE, new byte[0]),
                emitted::add),
            "offline 0x5C02 handled");
        check(emitted.isEmpty(), "offline 0x5C02 emits nothing");
        check(
            P12WaveRouter.dispatch(
                db, offline, new Packet(P12InventoryTransformService.OP_APPLY_CASH_OPTION, new byte[0]),
                emitted::add),
            "offline 0xD388 handled");
        check(emitted.size() == 1 && emitted.getFirst().opcode() == 0x861D, "offline 0xD388 emits 0x861D");
        Map<String, Object> decodedOffline =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12InventoryTransformService.OP_APPLY_CASH_OPTION),
                emitted.getFirst().body());
        check(Long.valueOf(1L).equals(decodedOffline.get("Result")), "offline 0xD388 Result=1");
        check(Long.valueOf(0L).equals(decodedOffline.get("BlockExpiration")), "offline 0xD388 BlockExpiration=0");

        // 2. Online alive session with non-empty payloads -> fail-closed, zero placeholder writes
        Session online = makeOnlineSession(ch, 1, "Alice");
        byte[] dummyPayload = new PacketWriter().u32(1).u32(2).toByteArray();
        List<Packet> onlineReplies = new ArrayList<>();
        Map<String, Object> bankOverrides = new HashMap<>();
        P12TownConvenienceService.handleUnlockBankExpired(
            dao, 1, online, new Packet(P12InventoryTransformService.OP_UNLOCK_BANK_EXPIRED, dummyPayload),
            bankOverrides);
        check(Integer.valueOf(1).equals(bankOverrides.get("Result")), "online 0x2D13 fail-closed Result=1");

        Map<String, Object> tpOverrides = new HashMap<>();
        P12TownConvenienceService.handleShopTeleportVillage(
            dao, 1, online, new Packet(P12InventoryTransformService.OP_SHOP_TELEPORT_VILLAGE, dummyPayload),
            tpOverrides);
        check(Integer.valueOf(1).equals(tpOverrides.get("Result")), "online 0x5C02 fail-closed Result=1");

        check(
            P12WaveRouter.dispatch(
                db, online, new Packet(P12InventoryTransformService.OP_APPLY_CASH_OPTION, dummyPayload),
                onlineReplies::add),
            "online 0xD388 dispatched");
        check(onlineReplies.size() == 1 && onlineReplies.getFirst().opcode() == 0x861D,
            "online 0xD388 emits single 0x861D");
        Map<String, Object> decodedOnline =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12InventoryTransformService.OP_APPLY_CASH_OPTION),
                onlineReplies.getFirst().body());
        check(Long.valueOf(1L).equals(decodedOnline.get("Result")), "online 0xD388 fail-closed Result=1");
        check(Long.valueOf(0L).equals(decodedOnline.get("BlockExpiration")),
            "online 0xD388 fail-closed BlockExpiration=0");

        P12WaveRouter.flushBatchEngine(db);
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM p12_progression_state WHERE state_key IN "
                        + "('bank_lock_expired_cleared','shop_last_teleport','item_transform_d388')")
                == 0L,
            "no placeholder progression keys written");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 10000L, "gold unchanged");
        check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=1") == 2L,
            "inventory unchanged");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  private static void verifyPhaseBApplyCashOptionClosedLoop() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-conv-b-cash-");
    Path dbPath = dir.resolve("cash.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedBaseStockSchema(db);
      seedCashOptionFixture(db);
      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");

      // 1. Valid apply: stack 2 -> 1, option_choice & equipment_instance_status updated, 0x861D + 60812
      Map<String, Object> overrides = new HashMap<>();
      boolean ok =
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", overrides);
      check(ok, "0xD388 valid apply succeeds");
      check(Integer.valueOf(0).equals(overrides.get("Result")), "0xD388 Result=0");
      check(Long.valueOf(0L).equals(overrides.get("BlockExpiration")), "0xD388 BlockExpiration=0");
      Packet encodedReply =
          P12BinaryWireCodec.encodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_APPLY_CASH_OPTION), overrides);
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_APPLY_CASH_OPTION),
              encodedReply.body());
      check(Long.valueOf(0L).equals(decoded.get("Result")), "0x861D decoded Result=0");

      @SuppressWarnings("unchecked")
      List<P12StockSaveBridge.InventorySlotSync> synced =
          (List<P12StockSaveBridge.InventorySlotSync>)
              overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(synced != null && synced.size() == 2, "0xD388 queues 2 slots for 60812 sync");
      try (var ctx = openGameContext(dbPath, db)) {
        P12StockSyncSender.syncAfterCommit(ctx, online, false, synced);
        List<Packet> frames = drainPackets(ch);
        long sync60812Count = frames.stream().filter(p -> p.opcode() == 60812).count();
        check(sync60812Count == 2L, "0xD388 emits two 60812 inventory sync packets");

        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 1L,
            "cash item stack decremented 2 -> 1");
        check(
            "CashOpt_Atk_100".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=1002")),
            "target option_choice persisted");
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM equipment_instance_status "
                        + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                        + "AND value=100.0 AND source='p12:cash_option'")
                == 1L,
            "equipment_instance_status persisted");
        check(
            queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE reason_opcode=0xD388") == 2L,
            "0xD388 consumption ledger recorded");

        // 2. Negative cases: option mismatch, equip part mismatch, cross-character target -> atomic rollback
        Map<String, Object> badOpt = new HashMap<>();
        check(
            !P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 1002L, "CashOpt_Unknown", badOpt),
            "mismatched CashOption rejected");
        check(Integer.valueOf(1).equals(badOpt.get("Result")), "mismatched CashOption Result=1");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 1L,
            "cash item not deducted on option mismatch");

        Map<String, Object> badPart = new HashMap<>();
        check(
            !P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 1003L, "CashOpt_Atk_100", badPart),
            "mismatched EquipPart rejected");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 1L,
            "cash item not deducted on part mismatch");

        Map<String, Object> crossChar = new HashMap<>();
        check(
            !P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 2001L, "CashOpt_Atk_100", crossChar),
            "cross-character target rejected");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 1L,
            "cash item not deducted on cross-character target");

        // 3. Full stack depletion (1 -> 0) cleans companion tables & deletes row; next call fails
        exec(db, "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER, channel INTEGER, color INTEGER)");
        exec(db, "INSERT INTO p3_dye VALUES(1001, 0, 255)");
        Map<String, Object> deplete = new HashMap<>();
        check(
            P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", deplete),
            "second apply depletes last cash item");
        check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=1001") == 0L,
            "depleted cash item row deleted");
        check(queryLong(db, "SELECT COUNT(*) FROM p3_dye WHERE instance=1001") == 0L,
            "companion aux table cleaned on depletion");
        check(
            !P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", new HashMap<>()),
            "empty cash slot rejected");

        // 3b. Equipped target (equipped=1): refreshes equipmentSnapshot and emits 0x221A (8730)
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS character_equipment("
                + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, "
                + "instance_id INTEGER, source TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, "
                + "PRIMARY KEY(character_id, slot))");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS weapon_display_config("
                + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS DefaultStatusData("
                + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
        exec(
            db,
            "INSERT OR REPLACE INTO DefaultStatusData(row_id,Key,StatusType,Range) "
                + "VALUES(1,'AttackPower','Float',''),(2,'MaxHp','Float',''),(3,'AttackSpeed','Float','')");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS class_actor_status_default("
                + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS vip_effect_status("
                + "status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS vip_level_rule("
                + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS account_vip("
                + "account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
                + "character_id INTEGER, status_key TEXT, value INTEGER)");
        exec(db, "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
        exec(
            db,
            "INSERT INTO stage_combat_power_setting(key,value) VALUES"
                + "('attack_factor','1.0'),('critical_BaseProbability','0.05'),"
                + "('critical_DeltaPerValueDiff','0.01'),('critical_Max','1.0'),"
                + "('critical_Min','0.0'),('percent','100.0'),"
                + "('primary_linear','1.0'),('primary_step','10.0'),('primary_step_bonus','0.0')");
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
                + "level INTEGER, required_rating REAL)");
        exec(db, "INSERT INTO stage_combat_power_critical_requirement(level,required_rating) VALUES(60,100.0)");
        exec(
            db,
            "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) "
                + "VALUES(1004,1,0,2,2,1004,20,'Weapon_01',1,1,''),"
                + "(1006,1,2,1,1,1006,10,'CashTicket_Atk',1,0,'')");
        exec(
            db,
            "INSERT OR REPLACE INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file) "
                + "VALUES(20,'Weapon_01',60,'MIDDLE',0.0,'Item.xml')");
        exec(
            db,
            "INSERT OR REPLACE INTO character_equipment(character_id,slot,equip_id,instance_id,source) "
                + "VALUES(1,'MAIN_WEAPON',20,1004,'TEST')");
        drainPackets(ch);
        Map<String, Object> equipOverrides = new HashMap<>();
        check(
            P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 1, 1004L, "CashOpt_Atk_100", equipOverrides),
            "0xD388 equipped target apply succeeds");
        check(
            Long.valueOf(1004L).equals(equipOverrides.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
            "0xD388 equipped target queues STOCK_EQUIP_STATUS_REFRESH_KEY");
        @SuppressWarnings("unchecked")
        List<P12StockSaveBridge.InventorySlotSync> equipSynced =
            (List<P12StockSaveBridge.InventorySlotSync>)
                equipOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
        check(equipSynced != null && equipSynced.size() == 1,
            "0xD388 equipped target only queues consumed cash slot for 60812");
        P12StockSyncSender.PostCommitSync equipPostSync = new P12StockSyncSender.PostCommitSync();
        equipPostSync.collect(equipOverrides);
        equipPostSync.flush(ctx, online);
        List<Packet> equipFrames = drainPackets(ch);
        check(online.equipmentSnapshot() != null && online.equipmentSnapshot().mainWeapon() != null,
            "0xD388 equipped target refreshes session equipmentSnapshot");
        check(
            Float.valueOf(100.0F).equals(online.equipmentSnapshot().mainWeapon().status().get("AttackPower")),
            "0xD388 equipped snapshot reflects CashOption AttackPower");
        check(
            equipFrames.stream().filter(p -> p.opcode() == 8730).count() == 1L,
            "0xD388 equipped target emits 0x221A (8730) actor status bundle");
        check(
            equipFrames.stream().filter(p -> p.opcode() == 60812).count() == 1L,
            "0xD388 equipped target emits 1 consumed 60812 frame");

        // 4. Missing static table fails closed
        exec(db, "DROP TABLE CashOption");
        exec(db, "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) "
            + "VALUES(1005,1,2,0,0,1005,10,'CashTicket_Atk',1,0,'')");
        check(
            !P12TownConvenienceService.applyCashOption(
                dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", new HashMap<>()),
            "missing CashOption table fails closed");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1005") == 1L,
            "cash item not deducted when CashOption table missing");
      }
    } finally {
      ch.finishAndReleaseAll();
    }

    // Simulated re-login readback on reopened Database
    try (var reopened = new Database(dbPath.toString())) {
      check(
          "CashOpt_Atk_100".equals(queryString(reopened, "SELECT option_choice FROM character_inventory WHERE id=1002")),
          "re-login option_choice consistent");
      check(
          queryLong(
                  reopened,
                  "SELECT COUNT(*) FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND status_key='AttackPower' AND value=100.0")
              == 1L,
          "re-login equipment_instance_status consistent");
    } finally {
      deleteTree(dir);
    }
  }

  /** Verifies real SDB schema: CashOption(row_id,Id) -> CashOptionElement -> IncreaseStatus + CashOptionTable. */
  private static void verifyPhaseBCanonicalSdbCashOptionClosedLoop() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-conv-b-sdb-cash-");
    Path dbPath = dir.resolve("cash-sdb.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedBaseStockSchema(db);
      exec(db, "ALTER TABLE ItemInfo ADD COLUMN Name_cn TEXT DEFAULT ''");
      exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart,Name_cn) VALUES(30,'CN_Avatar_HEAD_A','HEAD','测试头部时装')");
      exec(db,
          "INSERT OR IGNORE INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) "
              + "VALUES(1010,1,0,3,3,1010,30,'CN_Avatar_HEAD_A',1,0,'')");
      exec(db, "CREATE TABLE CashOption(row_id INTEGER PRIMARY KEY, Id TEXT)");
      exec(db,
          "CREATE TABLE CashOptionElement(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
              + "_parent_row_id TEXT, \"Index\" TEXT, Name TEXT, EventOptionIds TEXT)");
      exec(db,
          "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
              + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
      exec(db,
          "CREATE TABLE CashOptionTable(row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "Item_row_id INTEGER, CashOptionId TEXT, CashOption_row_id INTEGER)");
      exec(db, "INSERT INTO CashOption VALUES(5, 'AvatarHEAD_HIGH')");
      exec(db,
          "INSERT INTO CashOptionElement VALUES"
              + "(11,'CashOption','5','0','CashOption.Avatar.HighAvatarHead.name',NULL),"
              + "(12,'CashOption','5','1','CashOption.Avatar.HighAvatarHead.name',NULL)");
      exec(db,
          "INSERT INTO IncreaseStatus VALUES"
              + "(41,'CashOptionElement','11','0','CriticalRating','ADD','60'),"
              + "(42,'CashOptionElement','12','0','EvadeCriticalRating','ADD','60')");
      exec(db, "INSERT INTO CashOptionTable VALUES(1, 'CN_Avatar_HEAD_A', 30, 'AvatarHEAD_HIGH', 5)");

      // RelationBuilder builds v_cash_option_status on real SDB columns
      var report = new RelationBuilder(db).build();
      check(!report.hasFailures(), "RelationBuilder builds v_cash_option_status without failures");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM v_cash_option_status "
                      + "WHERE cash_option_id='AvatarHEAD_HIGH' AND status_key='CriticalRating' AND status_value='60'")
              == 1L,
          "v_cash_option_status projects canonical IncreaseStatus rows");

      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");
      Map<String, Object> res0 = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1010L, "AvatarHEAD_HIGH", res0),
          "canonical SDB CashOption default index 0 succeeds");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM equipment_instance_status "
                      + "WHERE instance_id=1010 AND status_key='CriticalRating' AND value=60.0 "
                      + "AND source='p12:cash_option'")
              == 1L,
          "canonical SDB CashOption persists CriticalRating=60.0");

      Map<String, Object> res1 = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1010L, "AvatarHEAD_HIGH:1", res1),
          "canonical SDB CashOption explicit element index :1 succeeds");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM equipment_instance_status "
                      + "WHERE instance_id=1010 AND status_key='EvadeCriticalRating' AND value=60.0 "
                      + "AND source='p12:cash_option'")
              == 1L,
          "canonical SDB CashOption reroll persists EvadeCriticalRating=60.0");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  private static void verifyPhaseBUnlockBankExpiredClosedLoop() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-conv-b-bank-");
    Path dbPath = dir.resolve("bank.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedBaseStockSchema(db);
      var bank = new BankService(db);
      bank.initialize(1, 0);
      bank.initialize(2, 0);
      // Verify zero-exception compatibility when p12_bank_item_lock table does not yet exist
      check(bank.activeLocks(1, 0).isEmpty(), "activeLocks returns empty when lock table absent");

      try (Connection c = db.open()) {
        InventoryActionDao.ensureBankItemLockSchema(c);
      }
      exec(
          db,
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
              + "VALUES(501,1,0,0,0,20,'Weapon_01',1,0,'MIDDLE',100.0,''),"
              + "(502,1,0,0,1,20,'Weapon_01',1,0,'MIDDLE',100.0,''),"
              + "(503,2,0,0,0,20,'Weapon_01',1,0,'MIDDLE',100.0,'')");
      long futureLockMs = System.currentTimeMillis() + 600_000L;
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(501,1,0,1000)");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(502,1,0," + futureLockMs + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(503,2,0,1000)");

      // Unexpired lock blocks BankService takeItem, moveItem, removeItem
      boolean takeBlocked = false;
      try {
        bank.takeItem(1, 0, 0, 1, 1, 0, 5);
      } catch (IllegalArgumentException expected) {
        takeBlocked = true;
      }
      check(takeBlocked, "unexpired lock blocks BankService.takeItem");
      boolean moveBlocked = false;
      try {
        bank.moveItem(1, 0, 0, 1, 1, 0, 0, 2);
      } catch (IllegalArgumentException expected) {
        moveBlocked = true;
      }
      check(moveBlocked, "unexpired lock blocks BankService.moveItem");
      boolean removeBlocked = false;
      try {
        bank.removeItem(1, 0, 0, 1, 1);
      } catch (IllegalArgumentException expected) {
        removeBlocked = true;
      }
      check(removeBlocked, "unexpired lock blocks BankService.removeItem");
      check(queryLong(db, "SELECT COUNT(*) FROM p8_bank_item WHERE id=502") == 1L,
          "locked bank item untouched after rejected ops");

      // BankSync.initBankResult encodes active unexpired BankItemLockInfo entry
      List<InventoryActionDao.BankItemLock> activeLocks = bank.activeLocks(1, 0);
      check(activeLocks.size() == 1 && activeLocks.getFirst().bankItemId() == 502L,
          "activeLocks returns only unexpired lock for owner+category");
      Packet initPkt = BankSync.initBankResult(0, 0, activeLocks);
      PacketReader lockReader = new PacketReader(initPkt.body());
      check(lockReader.u32() == 0L, "initBankResult result=0");
      check(lockReader.u32() == 0L, "initBankResult category=0");
      check(lockReader.u16() == OpcodeHash.hash16("BankItemLockInfo"), "initBankResult fieldTag");
      check(lockReader.u16() == Phase8EconomyCodec.MAP_TAG, "initBankResult MAP_TAG");
      check(lockReader.u32() == 1L, "initBankResult lock count=1");
      check(lockReader.u32() == 1L, "initBankResult linearSlot=1");
      check(lockReader.u16() == OpcodeHash.hash16("item_second_0"), "initBankResult item_second_0");
      check(lockReader.u16() == Phase8EconomyCodec.DATETIME_TAG, "initBankResult DATETIME_TAG");
      check(lockReader.u64() > 0L, "initBankResult unlock datetime > 0");
      check(lockReader.remaining() == 0, "initBankResult no trailing bytes");

      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");

      // 1. Expired lock succeeds via 0x2D13 and subsequent BankService.takeItem succeeds
      Map<String, Object> okRes = new HashMap<>();
      check(
          P12TownConvenienceService.unlockBankExpired(dao, 1, online, 0, 0, 0, 5000L, okRes),
          "expired bank item unlock succeeds");
      check(Integer.valueOf(0).equals(okRes.get("Result")), "expired unlock Result=0");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=501") == 0L,
          "expired lock row cleared");
      bank.takeItem(1, 0, 0, 0, 1, 0, 5);
      check(queryLong(db, "SELECT COUNT(*) FROM p8_bank_item WHERE id=501") == 0L,
          "unlocked bank item withdrawn successfully");

      // 2. Unexpired lock rejected
      Map<String, Object> earlyRes = new HashMap<>();
      check(
          !P12TownConvenienceService.unlockBankExpired(dao, 1, online, 0, 0, 1, 5000L, earlyRes),
          "unexpired bank item unlock rejected");
      check(Integer.valueOf(1).equals(earlyRes.get("Result")), "unexpired unlock Result=1");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=502") == 1L,
          "unexpired lock row preserved");

      // 3. Cross-character lock cannot be cleared by character 1
      check(
          !P12TownConvenienceService.unlockBankExpired(dao, 1, online, 0, 0, 0, 5000L, new HashMap<>()),
          "already-unlocked slot rejected");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=503") == 1L,
          "other character lock row untouched");

      // 4. BankService.rearrangePage rejects moving an unexpired locked item (slot 0 is empty, 502 is at slot 1)
      boolean rearrangeBlocked = false;
      try {
        bank.rearrangePage(1, 0, 0);
      } catch (IllegalArgumentException expected) {
        rearrangeBlocked = true;
      }
      check(rearrangeBlocked, "unexpired lock blocks BankService.rearrangePage");
      check(queryLong(db, "SELECT slot FROM p8_bank_item WHERE id=502") == 1L,
          "locked bank item remains at original slot after rejected rearrange");

      // 5. Cross-category moveToEmptySlot syncs expired p12_bank_item_lock owner_id/category without orphan rows
      bank.initialize(1, 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
              + "VALUES(504,1,0,0,2,20,'Weapon_01',1,0,'MIDDLE',100.0,'')");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(504,1,0,1000)");
      bank.moveItem(1, 0, 0, 2, 1, 1, 0, 0);
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM p12_bank_item_lock "
                      + "WHERE bank_item_id=504 AND owner_id=101 AND category=1")
              == 1L,
          "cross-category move syncs p12_bank_item_lock owner_id and category");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM p12_bank_item_lock "
                      + "WHERE bank_item_id=504 AND (owner_id=1 OR category=0)")
              == 0L,
          "no orphan lock row left under old owner/category");
      Map<String, Object> sharedUnlockRes = new HashMap<>();
      check(
          P12TownConvenienceService.unlockBankExpired(dao, 1, online, 1, 0, 0, 5000L, sharedUnlockRes),
          "synced expired lock in shared bank unlocks cleanly via 0x2D13");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=504") == 0L,
          "synced expired lock row deleted after unlock");
    } finally {
      ch.finishAndReleaseAll();
    }

    // Re-login readback
    try (var reopened = new Database(dbPath.toString())) {
      check(queryLong(reopened, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=501") == 0L,
          "re-login expired lock remains cleared");
      check(queryLong(reopened, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=502") == 1L,
          "re-login unexpired lock remains locked");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyPhaseBShopTeleportVillageClosedLoop() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-conv-b-tp-");
    Path dbPath = dir.resolve("tp.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedBaseStockSchema(db);
      seedShopTeleportFixture(db);
      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");
      online.currentStage("Ep01Village01");
      online.villageASent(true);
      online.villageCSent(true);
      online.identityFrameSent(true);
      online.loadRound(2);
      online.postEnterSent(true);
      online.questNpc(10, "WarpVendor");
      online.questNpc(11, "LockedVendor");
      online.questNpc(12, "NoTargetVendor");
      online.questNpc(13, "ReturnVendor");

      AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(100L));
      long cooldownMs = 1500L;

      try (var ctx = openGameContext(dbPath, db)) {
        // 0. In-transit guard (identityFrameSent=false) rejects without incrementing enter_count
        online.identityFrameSent(false);
        Map<String, Object> transitRes = new HashMap<>();
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("WarpVendor"), clockNanos::get, cooldownMs, transitRes),
            "shop teleport rejected while in transit");
        check(Integer.valueOf(1).equals(transitRes.get("Result")), "in-transit Result=1");
        check(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 1L,
            "enter_count unchanged on in-transit rejection");
        online.identityFrameSent(true);

        // 1. Unlocked village via visible canonical shop NPC succeeds + PostCommitSync triggers TownTravelSync
        var roomBefore = online.stageRoom();
        Map<String, Object> okRes = new HashMap<>();
        check(
            P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("WarpVendor"), clockNanos::get, cooldownMs, okRes),
            "shop teleport to unlocked village succeeds");
        check(Integer.valueOf(0).equals(okRes.get("Result")), "shop teleport Result=0");
        check(
            okRes.get(P12StockSaveBridge.TELEPORT_VILLAGE_SYNC_KEY)
                instanceof P12StockSaveBridge.VillageTravelSync,
            "shop teleport queues TELEPORT_VILLAGE_SYNC_KEY");
        P12StockSyncSender.PostCommitSync postSync = new P12StockSyncSender.PostCommitSync();
        postSync.collect(okRes);
        postSync.flush(ctx, online);
        List<Packet> tpFrames = drainPackets(ch);
        check("Ep02Village01".equals(online.currentStage()), "session currentStage updated to Ep02Village01");
        check(!online.villageASent() && !online.villageCSent() && !online.identityFrameSent()
            && online.loadRound() == 0 && !online.postEnterSent(),
            "village travel state flags reset");
        check(online.stageRoom() != roomBefore, "leaveStageRoom triggered on shop teleport");
        check(tpFrames.stream().filter(p -> p.opcode() == 18557).count() == 1L,
            "shop teleport emits single 0x487D (18557) frame");
        check(
            "Ep02Village01".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
            "character_progress.current_village persisted");
        check(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 2L,
            "enter_count incremented 1 -> 2");

        // 1b. Cooldown guard rejects even after identityFrameSent is restored
        online.identityFrameSent(true);
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500L));
        Map<String, Object> cdRes = new HashMap<>();
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("ReturnVendor"), clockNanos::get, cooldownMs, cdRes),
            "shop teleport rejected during cooldown");
        check(Integer.valueOf(1).equals(cdRes.get("Result")), "cooldown rejection Result=1");
        check(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 2L,
            "enter_count unchanged during cooldown");

        // 1c. Same-village guard rejects after cooldown elapses
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(2000L));
        Map<String, Object> sameRes = new HashMap<>();
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("WarpVendor"), clockNanos::get, cooldownMs, sameRes),
            "shop teleport to current village rejected");
        check(Integer.valueOf(1).equals(sameRes.get("Result")), "same-village rejection Result=1");
        check(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 2L,
            "enter_count unchanged on same-village rejection");

        // 2. Locked village fails closed -> stays in original room, no 0x487D emitted
        var roomAfterSuccess = online.stageRoom();
        Map<String, Object> lockedRes = new HashMap<>();
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("LockedVendor"), clockNanos::get, cooldownMs, lockedRes),
            "shop teleport to locked village rejected");
        check(Integer.valueOf(1).equals(lockedRes.get("Result")), "locked village Result=1");
        P12StockSyncSender.PostCommitSync lockedSync = new P12StockSyncSender.PostCommitSync();
        lockedSync.collect(lockedRes);
        lockedSync.flush(ctx, online);
        check(drainPackets(ch).isEmpty(), "locked village emits no 0x487D");
        check(online.stageRoom() == roomAfterSuccess, "session remains in original room on locked village");
        check("Ep02Village01".equals(online.currentStage()), "session stage unchanged on locked village");

        // 3. Invisible/non-shop NPC fails closed
        Map<String, Object> invRes = new HashMap<>();
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("InvisibleNpc"), clockNanos::get, cooldownMs, invRes),
            "invisible NPC rejected");
        P12StockSyncSender.PostCommitSync invSync = new P12StockSyncSender.PostCommitSync();
        invSync.collect(invRes);
        invSync.flush(ctx, online);
        check(drainPackets(ch).isEmpty(), "invisible NPC emits no 0x487D");
        check(online.stageRoom() == roomAfterSuccess, "session remains in original room on invisible NPC");

        // 4. Shop missing TargetVillage fails closed
        check(
            !P12TownConvenienceService.shopTeleportVillage(
                dao, 1, online, ItemHash.of("NoTargetVendor"), clockNanos::get, cooldownMs, new HashMap<>()),
            "shop without TargetVillage rejected");
        check(
            "Ep02Village01".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
            "current_village unchanged after rejections");
        check(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 2L,
            "enter_count unchanged after all rejections");
      }
    } finally {
      ch.finishAndReleaseAll();
    }

    // Re-login readback
    try (var reopened = new Database(dbPath.toString())) {
      check(
          "Ep02Village01".equals(
              queryString(reopened, "SELECT current_village FROM character_progress WHERE character_id=1")),
          "re-login current_village consistent");
    } finally {
      deleteTree(dir);
    }
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, String account) {
    Session s = new Session("conv-online-" + charId, ch, Stage.GAME);
    s.account(account);
    s.accountId(100L + charId);
    s.characterId(charId);
    s.playerSerial(500 + charId);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static void seedBaseStockSchema(Database db) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, BaseStatusId TEXT DEFAULT 'STR')");
    exec(db, "INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, '1', 'WARRIOR', 'STR')");
    exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(101,'Alice','x'),(102,'Bob','x')");
    exec(db,
        "INSERT OR IGNORE INTO game_character(id,account_id,name,class_id,level,exp,gold,dia,slot_index) "
            + "VALUES(1,101,'Alice',1,60,0,10000,100,0),(2,102,'Bob',1,60,0,10000,100,0)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
            + "InventoryTab TEXT DEFAULT 'NORMAL', BindType TEXT DEFAULT 'NONE', "
            + "ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'MIDDLE', "
            + "EquipInfo_EquipPart TEXT, EquipInfo_MaxDurability REAL DEFAULT 100.0, "
            + "EquipInfo_BaseStatusId TEXT DEFAULT '', "
            + "src_file TEXT DEFAULT 'Item.xml', EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT DEFAULT '', "
            + "item_level INTEGER DEFAULT 60, grade TEXT DEFAULT 'MIDDLE', "
            + "attack_power REAL DEFAULT 0, src_file TEXT DEFAULT 'Item.xml')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    exec(db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT, option_choice TEXT NOT NULL DEFAULT '')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(10,'CashTicket_Atk','')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(20,'Weapon_01','WEAPON')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(21,'Helm_01','HEAD')");
    exec(db,
        "INSERT OR IGNORE INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) "
            + "VALUES(1001,1,2,0,0,1001,10,'CashTicket_Atk',2,0,''),"
            + "(1002,1,0,0,0,1002,20,'Weapon_01',1,0,'')");
  }

  private static void seedCashOptionFixture(Database db) throws Exception {
    exec(db,
        "INSERT OR IGNORE INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,option_choice) "
            + "VALUES(1003,1,0,1,1,21,'Helm_01',1,0,''),"
            + "(2001,2,0,0,0,20,'Weapon_01',1,0,'')");
    exec(db, "CREATE TABLE CashOption(row_id INTEGER PRIMARY KEY, Id TEXT, StatusKey TEXT, StatusValue REAL, EquipPart TEXT)");
    exec(db, "CREATE TABLE CashOptionTable(row_id INTEGER PRIMARY KEY, Id TEXT, Item_row_id INTEGER, CashOptionId TEXT, CashOption_row_id INTEGER)");
    exec(db, "INSERT INTO CashOption VALUES(1, 'CashOpt_Atk_100', 'AttackPower', 100.0, 'WEAPON')");
    exec(db, "INSERT INTO CashOptionTable VALUES(1, 'CashTicket_Atk', 10, 'CashOpt_Atk_100', 1)");
  }

  private static void seedShopTeleportFixture(Database db) throws Exception {
    exec(db, "CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER, ShopType TEXT, Region TEXT, TargetVillage TEXT, ArenaId TEXT, SellItems_Id TEXT, SellItems_row_id INTEGER)");
    exec(db, "CREATE TABLE FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ShopId TEXT, Shop_row_id INTEGER)");
    exec(db, "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS character_stage_license("
            + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, "
            + "oid INTEGER NOT NULL, license_type INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL)");
    exec(db,
        "CREATE VIEW v_shop AS SELECT row_id AS shop_row_id, Id AS shop_id, TargetVillage "
            + "FROM ShopInfo WHERE IsCanonical = 1");
    exec(db, "INSERT INTO ShopInfo VALUES(1,'Shop_Ep02',1,'NORMAL','R1','Ep02Village01','','',NULL)");
    exec(db, "INSERT INTO ShopInfo VALUES(2,'Shop_Ep03',1,'NORMAL','R1','Ep03Village01','','',NULL)");
    exec(db, "INSERT INTO ShopInfo VALUES(3,'Shop_None',1,'NORMAL','R1','','','',NULL)");
    exec(db, "INSERT INTO ShopInfo VALUES(4,'Shop_Ep01',1,'NORMAL','R1','Ep01Village01','','',NULL)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES(1,'WarpVendor','Shop_Ep02',1)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES(2,'LockedVendor','Shop_Ep03',2)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES(3,'NoTargetVendor','Shop_None',3)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES(4,'ReturnVendor','Shop_Ep01',4)");
    exec(db, "INSERT INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','S00')");
    exec(db, "INSERT INTO StageInfo VALUES(2,'Ep02Village01','VILLAGE','S01')");
    exec(db, "INSERT INTO StageInfo VALUES(3,'Ep03Village01','VILLAGE','S02')");
    exec(db, "INSERT INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source) VALUES(1,'Ep01Village01','NORMAL',1,0,'TEST'),(1,'Ep02Village01','NORMAL',1,0,'TEST')");
    exec(db, "INSERT INTO character_progress(character_id,enter_count,current_village,tutorial_done) VALUES(1,1,'Ep01Village01',1)");
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevResource = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    if (prevResource == null) {
      Path localRes = Path.of("resource-minimal");
      Path parentRes = Path.of("../resource-minimal");
      if (Files.isRegularFile(localRes.resolve("Common/Script/Formula/PlayerStatus.lua"))) {
        System.setProperty("jfzr.resource.root", localRes.toAbsolutePath().normalize().toString());
      } else if (Files.isRegularFile(parentRes.resolve("Common/Script/Formula/PlayerStatus.lua"))) {
        System.setProperty("jfzr.resource.root", parentRes.toAbsolutePath().normalize().toString());
      }
    }
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevResource == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevResource);
      }
    }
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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
