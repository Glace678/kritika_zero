// 【模块职责】验证 L015 多槽位变身外观服务、过期道具阻断、图鉴解锁与 0xE093 编解码、真实冷却及到期清理。
// 【上下游】直接调用 org.jfzr.expansion.l015.* 与隔离临时 SQLite 库；不依赖或修改生产存档。
// 【线程模型与不变量】每次运行使用独立临时目录 SQLite 库，断言覆盖全部验收标准且退出码为 0。
// 【验证入口】编译 server-source 后运行 java -cp ... org.jfzr.expansion.L015AppearanceCollectionTest。

package org.jfzr.expansion;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator_PR1028;
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler;
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler.DispatchResult;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.AppearanceSlot;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.SyncSnapshot;
import org.jfzr.expansion.l015.L015AppearanceSyncCodec;
import org.jfzr.expansion.l015.L015AppearanceSyncCodec.DecodedSyncCollection;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;

public final class L015AppearanceCollectionTest {
  private static final long BASE_NOW = 1_750_000_000L;
  private static int assertions;

  private L015AppearanceCollectionTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l015-appearance-test-");
    try (Database db = openTestDb(tempDir)) {
      seedBaseFixtures(db);
      testMultiSlotIsolationAndValidation(db);
      testExpiredTransformItemBlocked(db);
      testTemporaryTransformItemUsesItemInfo(db);
      testUseItemUnlocksCollectionAndSyncsE093(db);
      testActivationCooldownAndExpiryCleanup(db);
      testLegacySelectionReadOnlyMigration(db);
      testWornVisualExpiryFilter(db);
      testSyncOnLoginSilently(db, tempDir);
      testWiringHostSymbolContracts();
    } finally {
      deleteRecursively(tempDir);
    }
    System.out.println("L015AppearanceCollectionTest PASS (" + assertions + " assertions)");
  }

  private static void testMultiSlotIsolationAndValidation(Database db) throws Exception {
    long owner = 101L;
    DispatchResult regNormal =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_Hero_01", 0, 0, BASE_NOW);
    check(regNormal.accepted() && regNormal.status() == 0, "register (0,0) accepted");

    DispatchResult regVehicle =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Vehicle_HoverBike_01", 1, 1, BASE_NOW);
    check(regVehicle.accepted() && regVehicle.status() == 0, "register (1,1) accepted");

    DispatchResult regSecondSlot =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_Hero_02", 0, 2, BASE_NOW);
    check(regSecondSlot.accepted() && regSecondSlot.status() == 0, "register (0,2) accepted");

    try (Connection conn = db.open()) {
      List<AppearanceSlot> slots =
          L015AppearanceCollectionStore.listValidSlots(conn, owner, BASE_NOW);
      check(slots.size() == 3, "all 3 slots persisted independently without overwrite");
      check(
          L015AppearanceCollectionStore.findSlot(conn, owner, 0, 0, BASE_NOW)
              .map(AppearanceSlot::appearanceId)
              .orElse("")
              .equals("Transform_Hero_01"),
          "slot (0,0) intact");
      check(
          L015AppearanceCollectionStore.findSlot(conn, owner, 1, 1, BASE_NOW)
              .map(AppearanceSlot::appearanceId)
              .orElse("")
              .equals("Vehicle_HoverBike_01"),
          "slot (1,1) intact");
    }

    DispatchResult badType63 =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_Hero_01", 63, 0, BASE_NOW);
    check(!badType63.accepted() && badType63.status() == 1, "register_type=63 rejected");

    DispatchResult badTypeNeg =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_Hero_01", -1, 0, BASE_NOW);
    check(!badTypeNeg.accepted() && badTypeNeg.status() == 1, "register_type=-1 rejected");

    DispatchResult badSlot =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_Hero_01", 0, 8, BASE_NOW);
    check(!badSlot.accepted() && badSlot.status() == 1, "slot_index=8 rejected");

    DispatchResult crossClass =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_ROGUE_Shadow", 0, 3, BASE_NOW);
    check(!crossClass.accepted() && crossClass.status() == 1, "cross-class appearance rejected");

    DispatchResult crossGender =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Transform_FEMALE_Idol", 0, 4, BASE_NOW);
    check(!crossGender.accepted() && crossGender.status() == 1, "cross-gender appearance rejected");

    check(
        scalar(db, "SELECT count(*) FROM l015_appearance_slots WHERE owner=?", owner) == 3L,
        "rejected calls wrote zero rows");
  }

  private static void testExpiredTransformItemBlocked(Database db) throws Exception {
    long owner = 101L;
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(5001,?,10,10,9001,'Consumable_Transform_Expired',3,0,'2020-01-01 00:00:00',1)",
        owner);

    DispatchResult tempRes =
        L015AppearanceCollectionHandler.handleRegisterByUseItem(db, owner, 10, 0, 5, BASE_NOW);
    check(!tempRes.accepted() && tempRes.status() == 1, "0x31E4 rejects expired *Transform* item");

    DispatchResult unlockRes =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 10, BASE_NOW);
    check(!unlockRes.accepted() && unlockRes.status() == 1, "0x9631 rejects expired *Transform* item");
    check(!unlockRes.syncRequired() && unlockRes.syncPacket() == null, "rejected 0x9631 emits no 0xE093");

    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=5001") == 3L,
        "expired item stack_count remains unchanged");
  }

  private static void testTemporaryTransformItemUsesItemInfo(Database db) throws Exception {
    long owner = 101L;
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(5002,?,11,11,9002,'Consumable_Transform_TempBox',2,0,'2099-01-01 00:00:00',1)",
        owner);

    DispatchResult res =
        L015AppearanceCollectionHandler.handleRegisterByUseItem(db, owner, 11, 0, 5, BASE_NOW);
    check(res.accepted() && res.status() == 0, "0x31E4 accepts unexpired temp transform item");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=5002") == 1L,
        "0x31E4 decremented stack_count by 1");

    try (Connection conn = db.open()) {
      AppearanceSlot slot =
          L015AppearanceCollectionStore.findSlot(conn, owner, 0, 5, BASE_NOW).orElseThrow();
      check(
          "Transform_Knight_Temp".equals(slot.appearanceId()),
          "0x31E4 resolved real appearanceId from ItemInfo");
      check(
          slot.expiresAt() == BASE_NOW + 1800L,
          "0x31E4 resolved real 1800s duration from ItemInfo instead of hardcoded 3600s");
    }

    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(5003,?,12,12,9003,'Consumable_Transform_NoDuration',1,0,'',1)",
        owner);
    DispatchResult fallbackRes =
        L015AppearanceCollectionHandler.handleRegisterByUseItem(db, owner, 12, 0, 6, BASE_NOW);
    check(fallbackRes.accepted(), "0x31E4 fallback duration accepted");
    try (Connection conn = db.open()) {
      AppearanceSlot slot =
          L015AppearanceCollectionStore.findSlot(conn, owner, 0, 6, BASE_NOW).orElseThrow();
      check(
          slot.expiresAt() == BASE_NOW + L015AppearanceCollectionStore.DEFAULT_TEMP_DURATION_SECONDS,
          "missing duration falls back to explicit default, never Long.MAX_VALUE");
    }
  }

  private static void testUseItemUnlocksCollectionAndSyncsE093(Database db) throws Exception {
    long owner = 101L;
    long accountId = 1001L;
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(5004,?,13,13,9004,'Consumable_Transform_UnlockDragon',2,0,'2099-06-01 00:00:00',1)",
        owner);

    DispatchResult res =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 13, BASE_NOW);
    check(res.accepted() && res.status() == 0, "0x9631 accepted unexpired unlock item");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=5004") == 1L,
        "0x9631 decremented stack_count by 1");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection "
                    + "WHERE account_id=? AND category='TRANSFORM' AND collection_id='Transform_DragonLord'",
                accountId)
            == 1L,
        "0x9631 wrote TRANSFORM collection record to p4_account_collection");
    check(res.syncRequired() && res.syncPacket() != null, "0x9631 produced 0xE093 sync packet");
    check(
        res.syncPacket().opcode() == L015AppearanceSyncCodec.OP_SYNC_COLLECTION_INFO,
        "sync packet opcode is 0xE093");

    check(
        L015AppearanceSyncCodec.TAG_TRANSFORM_COLLECTION == 1133,
        "TransformCollection field tag matches p12_s2c_catalog.tsv (1133)");
    check(
        L015AppearanceSyncCodec.TAG_VEHICLE_COLLECTION == 33869,
        "VehicleCollection field tag matches p12_s2c_catalog.tsv (33869)");

    DecodedSyncCollection decoded =
        L015AppearanceSyncCodec.decodeSyncCollectionPacket(res.syncPacket());
    check(
        decoded.transformCollection().contains("Transform_DragonLord"),
        "0xE093 decoded TransformCollection contains newly unlocked Transform_DragonLord");
    check(
        decoded.vehicleCollection().contains("Vehicle_HoverBike_01"),
        "0xE093 decoded VehicleCollection contains owned vehicle");
  }

  private static void testActivationCooldownAndExpiryCleanup(Database db) throws Exception {
    long owner = 101L;
    int actorSerial = 7788;
    DispatchResult firstAct =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, 0, 5, actorSerial, BASE_NOW, 30L);
    check(firstAct.accepted() && firstAct.status() == 0, "first 0xE292 activation accepted");
    check(firstAct.aoiBroadcastPacket() != null, "0xE292 produced AOI refresh payload");

    ParsedChangeReply okReply = parseChangeReply(firstAct.reply());
    check(okReply.result() == 0L && okReply.active() == 1, "0x7E74 result=0 active=1");
    check("Transform_Knight_Temp".equals(okReply.appearanceId()), "0x7E74 id matches slot");
    check(okReply.expireMicros() > 0L, "0x7E74 ExpireTime > 0");
    check(okReply.cooldownMicros() > 0L, "0x7E74 CoolDownEndTime > 0 (not hardcoded 0)");

    DispatchResult inCooldown =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 0, 0, 5, actorSerial, BASE_NOW + 5L, 30L);
    check(!inCooldown.accepted() && inCooldown.status() == 1, "0xE292 rejected during cooldown");

    DispatchResult switchAfterCd =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, 1, 1, actorSerial, BASE_NOW + 31L, 30L);
    check(switchAfterCd.accepted(), "0xE292 allowed after cooldown elapsed");
    check(
        scalar(db, "SELECT count(*) FROM l015_appearance_slots WHERE owner=? AND active=1", owner)
            == 1L,
        "at most 1 active slot per owner after exclusive activation");

    exec(
        db,
        "UPDATE l015_appearance_slots SET expires_at=? WHERE owner=? AND register_type=0 AND slot_index=5",
        BASE_NOW - 10L,
        owner);
    int purged =
        L015AppearanceCollectionHandler.purgeExpiredOnLifecycle(db, owner, BASE_NOW + 100L);
    check(purged >= 1, "purgeExpiredOnLifecycle deleted expired temp slot");

    DispatchResult expiredAttempt =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, 0, 5, actorSerial, BASE_NOW + 101L, 30L);
    check(!expiredAttempt.accepted() && expiredAttempt.status() == 1, "expired slot activation rejected");
    ParsedChangeReply failReply = parseChangeReply(expiredAttempt.reply());
    check(
        failReply.result() == 1L
            && failReply.appearanceId().isEmpty()
            && failReply.expireMicros() == 0L
            && failReply.cooldownMicros() == 0L,
        "failed 0xE292 reply does not leak expired appearance id or timestamps");

    SyncSnapshot loginSnap =
        L015AppearanceCollectionHandler.loadLoginSyncSnapshot(db, owner, BASE_NOW + 102L);
    Map<String, Object> dynamicSlot = L015AppearanceSyncCodec.toDynamicSlotMap(loginSnap);
    check(
        "Vehicle_HoverBike_01".equals(dynamicSlot.get("Id")),
        "login dynamic slot projection reflects remaining active appearance");

    exec(
        db,
        "UPDATE l015_appearance_slots SET expires_at=? WHERE owner=? AND register_type=0 AND slot_index=6",
        BASE_NOW - 5L,
        owner);
    DispatchResult checkExp =
        L015AppearanceCollectionHandler.handleCheckExpired(db, owner, actorSerial, BASE_NOW + 103L);
    check(
        checkExp.accepted()
            && checkExp.reply().opcode() == L015AppearanceSyncCodec.OP_REPLY_CHECK_EXPIRED
            && checkExp.reply().body().length == 1
            && checkExp.reply().body()[0] == 1,
        "0x70F6 purged expired slot and replied Delete=1");
    check(checkExp.aoiBroadcastPacket() != null, "0x70F6 produced AOI reset payload on purge");
  }

  private static void testLegacySelectionReadOnlyMigration(Database db) throws Exception {
    long legacyOwner = 202L;
    exec(
        db,
        "INSERT INTO p9_selection(owner,kind,id,active,expires) VALUES(?,0,'Transform_LegacyHero',1,?)",
        legacyOwner,
        BASE_NOW + 7200L);

    int purged =
        L015AppearanceCollectionHandler.purgeExpiredOnLifecycle(db, legacyOwner, BASE_NOW);
    check(purged == 0, "unexpired legacy slot not purged");

    try (Connection conn = db.open()) {
      AppearanceSlot migrated =
          L015AppearanceCollectionStore.findSlot(conn, legacyOwner, 0, 0, BASE_NOW).orElseThrow();
      check(
          "Transform_LegacyHero".equals(migrated.appearanceId()) && migrated.active(),
          "legacy p9_selection safely projected into l015_appearance_slots");
    }
    check(
        scalar(db, "SELECT count(*) FROM p9_selection WHERE owner=?", legacyOwner) == 1L,
        "legacy p9_selection left untouched (read-only migration)");
  }

  private static void testWornVisualExpiryFilter(Database db) throws Exception {
    long owner = 101L;
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(6001,?,0,0,9101,'Avatar_Expired_Hat',1,1,'2020-01-01 00:00:00',2)",
        owner);
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(6002,?,1,1,9102,'Avatar_Valid_Coat',1,1,'2099-01-01 00:00:00',2)",
        owner);

    List<Phase3Gear.Worn> input =
        List.of(
            new Phase3Gear.Worn(2, 0, 6001L, 1L, "Avatar_Expired_Hat", "HIGH", 100f, 9101L, 0, true, "", "", "", ""),
            new Phase3Gear.Worn(2, 1, 6002L, 2L, "Avatar_Valid_Coat", "HIGH", 100f, 9102L, 0, true, "", "", "", ""));
    List<Phase3Gear.Worn> filtered =
        L015AppearanceCollectionHandler.filterActiveWornVisuals(db, owner, input, BASE_NOW);
    check(
        filtered.size() == 1 && "Avatar_Valid_Coat".equals(filtered.getFirst().id()),
        "expired p3_worn visual filtered out while valid item kept");
  }

  private static void testSyncOnLoginSilently(Database db, Path tempDir) throws Exception {
    long activeOwner = 101L;
    int actorSerial = 7788;
    List<Packet> activeBundle =
        L015AppearanceCollectionHandler.syncOnLoginSilently(
            db, activeOwner, actorSerial, BASE_NOW + 120L);
    check(activeBundle.size() == 2, "active owner login sync returns 0xE093 + 0x7E74");
    check(
        activeBundle.get(0).opcode() == L015AppearanceSyncCodec.OP_SYNC_COLLECTION_INFO,
        "first login sync packet is 0xE093");
    check(
        activeBundle.get(1).opcode() == L015AppearanceSyncCodec.OP_REPLY_CHANGE_APPEARANCE,
        "second login sync packet is 0x7E74");
    ParsedChangeReply activeReply = parseChangeReply(activeBundle.get(1));
    check(
        activeReply.result() == 0L
            && activeReply.active() == 1
            && "Vehicle_HoverBike_01".equals(activeReply.appearanceId()),
        "0x7E74 in login sync bundle matches active appearance");

    exec(db, "INSERT INTO account(id,login) VALUES(1003,'fresh_player')");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,gender) VALUES(303,1003,'FreshHero',1,1)");
    List<Packet> freshBundle =
        L015AppearanceCollectionHandler.syncOnLoginSilently(db, 303L, 8899, BASE_NOW + 120L);
    check(freshBundle.size() == 1, "first-login empty owner returns only 0xE093");
    DecodedSyncCollection emptyDecoded =
        L015AppearanceSyncCodec.decodeSyncCollectionPacket(freshBundle.getFirst());
    check(
        emptyDecoded.transformCollection().isEmpty() && emptyDecoded.vehicleCollection().isEmpty(),
        "first-login 0xE093 carries empty collections");

    check(
        L015AppearanceCollectionHandler.syncOnLoginSilently(null, activeOwner, actorSerial, BASE_NOW)
            .isEmpty(),
        "null Database degrades safely to empty list");
    check(
        L015AppearanceCollectionHandler.syncOnLoginSilently(db, 0L, actorSerial, BASE_NOW).isEmpty(),
        "invalid characterId degrades safely to empty list");

    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database brokenDb =
        new Database(tempDir.resolve("broken_l015.db").toString(), SoloBalance.from(props))) {
      List<Packet> degraded =
          L015AppearanceCollectionHandler.syncOnLoginSilently(
              brokenDb, activeOwner, actorSerial, BASE_NOW);
      check(degraded.isEmpty(), "SQLException on missing schema degrades safely to empty list");
    }
  }

  private static void testWiringHostSymbolContracts() throws Exception {
    Method silentSync =
        L015AppearanceCollectionHandler.class.getMethod(
            "syncOnLoginSilently", Database.class, long.class, int.class, long.class);
    check(
        silentSync.getExceptionTypes().length == 0,
        "syncOnLoginSilently declares zero checked exceptions");

    Method gameNow = Phase9Endgame.class.getDeclaredMethod("now");
    check(gameNow.getReturnType() == long.class, "Phase9Endgame.now() returns long epoch seconds");

    Class<?> quickSlotClass = Class.forName("org.jfzr.feature.P12TownAvatarQuickSlotService");
    Method handleEquip =
        quickSlotClass.getDeclaredMethod(
            "handleEquipAvatarQuickSlot",
            P12WaveStateDao.class,
            int.class,
            Session.class,
            Packet.class,
            Map.class);
    check(
        handleEquip.getParameterCount() == 5,
        "P12TownAvatarQuickSlotService.handleEquipAvatarQuickSlot has exact 5-param host signature");
    check(
        P12StockSaveBridge.WEAR_SYNC_KEY != null && !P12StockSaveBridge.WEAR_SYNC_KEY.isBlank(),
        "P12StockSaveBridge.WEAR_SYNC_KEY exists");

    Method onQuickSlot =
        L015AppearanceBroadcastCoordinator_PR1028.class.getMethod(
            "onQuickSlotEquipped", GameContext.class, SpatialAoiGrid.Scenes.class, Session.class);
    Method broadcastEquip =
        L015AppearanceBroadcastCoordinator_PR1028.class.getMethod(
            "broadcastEquipment", GameContext.class, SpatialAoiGrid.Scenes.class, Session.class);
    check(
        onQuickSlot != null && broadcastEquip != null,
        "L015AppearanceBroadcastCoordinator_PR1028 exposes quick-slot & equipment broadcast hooks");
  }

  private record ParsedChangeReply(
      long result,
      long changeType,
      int active,
      long targetSerial,
      String appearanceId,
      long expireMicros,
      long cooldownMicros) {}

  private static ParsedChangeReply parseChangeReply(Packet packet) {
    check(packet.opcode() == L015AppearanceSyncCodec.OP_REPLY_CHANGE_APPEARANCE, "opcode 0x7E74");
    PacketReader r = new PacketReader(packet.body());
    long result = r.u32();
    long changeType = r.u32();
    int active = r.u8();
    long targetSerial = r.u32();
    String id = QuestCodec.readString(r);
    check(r.u16() == OpcodeHash.hash16("ExpireTime"), "ExpireTime tag");
    check(r.u16() == OpcodeHash.hash16("Apple::DateTime"), "ExpireTime type tag");
    long expireMicros = r.u64();
    check(r.u16() == OpcodeHash.hash16("CoolDownEndTime"), "CoolDownEndTime tag");
    check(r.u16() == OpcodeHash.hash16("Apple::DateTime"), "CoolDownEndTime type tag");
    long cooldownMicros = r.u64();
    check(r.remaining() == 0, "0x7E74 exact payload length");
    return new ParsedChangeReply(
        result, changeType, active, targetSerial, id, expireMicros, cooldownMicros);
  }

  private static Database openTestDb(Path dir) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dir.resolve("l015_test.db").toString(), SoloBalance.from(props));
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT,"
              + " class_id INTEGER NOT NULL, gender INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseClass TEXT, EquipCategories TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipCategory TEXT,"
              + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p4_account_collection("
              + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL,"
              + " unlocked_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute(
          "CREATE TABLE p14_permanent_vehicle("
              + "account_id INTEGER NOT NULL, vehicle_id TEXT NOT NULL, source_uid INTEGER NOT NULL,"
              + " PRIMARY KEY(account_id, vehicle_id))");
      st.execute(
          "CREATE TABLE p9_selection("
              + "owner INTEGER PRIMARY KEY, kind INTEGER, id TEXT, active INTEGER, expires INTEGER)");
    }
    return db;
  }

  private static void seedBaseFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login) VALUES(1001,'tester1'),(1002,'tester2')");
    exec(
        db,
        "INSERT INTO ClassInfo(row_id,ClassType,Id,BaseClass,EquipCategories) VALUES"
            + "(1,1,'WARRIOR','WARRIOR','SWORD|WARRIOR_AVATAR'),"
            + "(2,2,'ROGUE','ROGUE','DAGGER|ROGUE_AVATAR')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,gender) VALUES"
            + "(101,1001,'WarriorHero',1,1),"
            + "(202,1002,'LegacyHero',1,1)");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES"
            + "(1001,'TRANSFORM','Transform_Hero_01'),"
            + "(1001,'TRANSFORM','Transform_Hero_02'),"
            + "(1001,'TRANSFORM','Transform_ROGUE_Shadow'),"
            + "(1001,'TRANSFORM','Transform_FEMALE_Idol')");
    exec(
        db,
        "INSERT INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES"
            + "(1001,'Vehicle_HoverBike_01',7001)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,EquipInfo_EquipCategory,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(1,'Consumable_Transform_TempBox','','TransformId','Transform_Knight_Temp'),"
            + "(2,'Consumable_Transform_TempBox','','DurationSec','1800'),"
            + "(3,'Consumable_Transform_UnlockDragon','','TransformId','Transform_DragonLord'),"
            + "(4,'Transform_ROGUE_Shadow','','LimitClass','ROGUE'),"
            + "(5,'Transform_FEMALE_Idol','','LimitGender','FEMALE')");
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "scalar result present");
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L015 test assertion failed: " + label);
    }
    assertions++;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
