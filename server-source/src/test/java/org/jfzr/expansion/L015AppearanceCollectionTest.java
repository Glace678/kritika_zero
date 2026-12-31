// 【模块职责】验证 L015 多槽位变身外观服务、过期道具阻断、图鉴解锁与 0xE093 编解码、真实冷却及到期清理。
// 【上下游】直接调用 org.jfzr.expansion.l015.* 与隔离临时 SQLite 库；不依赖或修改生产存档。
// 【线程模型与不变量】每次运行使用独立临时目录 SQLite 库，断言覆盖全部验收标准且退出码为 0。
// 【验证入口】编译 server-source 后运行 java -cp ... org.jfzr.expansion.L015AppearanceCollectionTest。

package org.jfzr.expansion;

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
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler;
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler.DispatchResult;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.AppearanceSlot;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.SyncSnapshot;
import org.jfzr.expansion.l015.L015AppearanceSyncCodec;
import org.jfzr.expansion.l015.L015AppearanceSyncCodec.DecodedSyncCollection;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.QuestCodec;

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
      testVehicleUnlockRegisterAndDispatch31E4(db);
      testCooldownSurvivesTempSlotExpiry(db);
      testInjectedClockExpiryBoundary(db);
      testMissingExpireTimeColumnCompatibility(tempDir);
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

  private static void testVehicleUnlockRegisterAndDispatch31E4(Database db) throws Exception {
    long owner = 303L;
    long accountId = 1003L;
    exec(db, "INSERT INTO account(id,login) VALUES(1003,'vehicle_tester')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,gender) VALUES(303,1003,'BikeRider',1,1)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,EquipInfo_EquipCategory,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(10,'Item_Vehicle_Bike02','','AppearanceId','Veh_Bike01'),"
            + "(11,'Item_Vehicle_Bike02','','RegisterType','1'),"
            + "(12,'Item_Vehicle_TempMoto','','AppearanceId','Veh_TempMoto01'),"
            + "(13,'Item_Vehicle_TempMoto','','RegisterType','1'),"
            + "(14,'Item_Vehicle_TempMoto','','DurationSec','5')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(7001,?,20,20,9201,'Item_Vehicle_Bike02',1,0,'2099-01-01 00:00:00',1),"
            + "(7002,?,21,21,9202,'Potion_HP_Small',2,0,'',1),"
            + "(7003,?,22,22,9203,'Item_Vehicle_TempMoto',1,0,'',1)",
        owner,
        owner,
        owner);

    DispatchResult nonAppearance =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 21, BASE_NOW);
    check(!nonAppearance.accepted() && nonAppearance.status() == 1, "non-appearance item rejected");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=7002") == 2L,
        "non-appearance item stack untouched");

    DispatchResult unlockVehicle =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 20, BASE_NOW);
    check(
        unlockVehicle.accepted() && unlockVehicle.status() == 0,
        "PROBE2_USE_ITEM_WITHOUT_TRANSFORM_IN_NAME_ACCEPTED=true");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection "
                    + "WHERE account_id=? AND category='VEHICLE' AND collection_id='Veh_Bike01'",
                accountId)
            == 1L,
        "vehicle unlock wrote VEHICLE category to p4_account_collection");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection "
                    + "WHERE account_id=? AND category='TRANSFORM' AND collection_id='Veh_Bike01'",
                accountId)
            == 0L,
        "vehicle unlock did not pollute TRANSFORM category");

    SyncSnapshot snap =
        L015AppearanceCollectionHandler.loadLoginSyncSnapshot(db, owner, BASE_NOW);
    check(
        List.of("Veh_Bike01").equals(snap.vehicleCollection()),
        "PROBE2_SYNC_VEHICLES=[Veh_Bike01]");

    Packet syncPkt = L015AppearanceCollectionHandler.encodeSyncPacket(db, owner, BASE_NOW);
    DecodedSyncCollection decoded = L015AppearanceSyncCodec.decodeSyncCollectionPacket(syncPkt);
    check(
        List.of("Veh_Bike01").equals(decoded.vehicleCollection()),
        "encodeSyncPacket 0xE093 contains Veh_Bike01");

    DispatchResult regVehicle =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, owner, "Veh_Bike01", L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, 0, BASE_NOW);
    check(
        regVehicle.accepted() && regVehicle.status() == 0,
        "PROBE2_REGISTER_VEHICLE_AFTER_UNLOCK_ACCEPTED=true");

    Phase9Wire.Shape shape31E4 =
        new Phase9Wire.Shape(0x31E4, "Collection", "RegisterAppearanceChangeSlotByUseItem", "I", 0xE5EA);
    Phase9Wire.Request req31E4 = new Phase9Wire.Request(shape31E4, List.of(22, 2));
    DispatchResult res31E4 =
        L015AppearanceCollectionHandler.dispatch(db, owner, 8899, req31E4, BASE_NOW);
    check(res31E4.accepted() && res31E4.status() == 0, "0x31E4 dispatch accepted vehicle temp item");
    try (Connection conn = db.open()) {
      AppearanceSlot tempSlot =
          L015AppearanceCollectionStore.findSlot(
                  conn, owner, L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, 2, BASE_NOW)
              .orElseThrow();
      check(
          "Veh_TempMoto01".equals(tempSlot.appearanceId())
              && tempSlot.expiresAt() == BASE_NOW + 5L,
          "0x31E4 dispatch decoded slotIndex=2 and used resolved VEHICLE registerType");
    }
  }

  private static void testCooldownSurvivesTempSlotExpiry(Database db) throws Exception {
    long owner = 303L;
    int actorSerial = 8899;
    DispatchResult activateTemp =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, 2, actorSerial, BASE_NOW, 30L);
    check(activateTemp.accepted() && activateTemp.status() == 0, "5s temp vehicle slot activated");
    check(
        scalar(db, "SELECT cooldown_end_at FROM l015_appearance_cooldowns WHERE owner=?", owner)
            == BASE_NOW + 30L,
        "independent cooldown persisted in l015_appearance_cooldowns");

    int purged = L015AppearanceCollectionHandler.purgeExpiredOnLifecycle(db, owner, BASE_NOW + 6L);
    check(purged == 1, "5s temp slot purged at +6s");
    check(
        scalar(db, "SELECT cooldown_end_at FROM l015_appearance_cooldowns WHERE owner=?", owner)
            == BASE_NOW + 30L,
        "l015_appearance_cooldowns retained after temp slot purge");

    DispatchResult bypassAttempt =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, 0, actorSerial, BASE_NOW + 6L, 30L);
    check(
        !bypassAttempt.accepted() && bypassAttempt.status() == 1,
        "PROBE2B_COOLDOWN_BYPASSED_AFTER_TEMP_EXPIRY=false");

    DispatchResult afterCooldown =
        L015AppearanceCollectionHandler.handleChangeAppearance(
            db, owner, 1, L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, 0, actorSerial, BASE_NOW + 31L, 30L);
    check(afterCooldown.accepted() && afterCooldown.status() == 0, "switch allowed after 30s cooldown");
  }

  private static void testInjectedClockExpiryBoundary(Database db) throws Exception {
    long owner = 303L;
    String exactBaseNowUtc =
        java.time.LocalDateTime.ofEpochSecond(BASE_NOW, 0, java.time.ZoneOffset.UTC)
            .toString()
            .replace('T', ' ');
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,EquipInfo_EquipCategory,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(15,'Item_Vehicle_Boundary','','AppearanceId','Veh_Boundary01'),"
            + "(16,'Item_Vehicle_Boundary','','RegisterType','1')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(7010,?,25,25,9210,'Item_Vehicle_Boundary',1,0,?,1)",
        owner,
        exactBaseNowUtc);

    DispatchResult atExactExpiry =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 25, BASE_NOW);
    check(!atExactExpiry.accepted() && atExactExpiry.status() == 1, "item expired at exact nowEpochSec rejected");
    DispatchResult afterExpiry =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 25, BASE_NOW + 1L);
    check(!afterExpiry.accepted() && afterExpiry.status() == 1, "item expired after nowEpochSec rejected");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=7010") == 1L,
        "rejected boundary checks preserved stack_count");

    DispatchResult beforeExpiry =
        L015AppearanceCollectionHandler.handleUseAppearanceItem(db, owner, 25, BASE_NOW - 1L);
    check(beforeExpiry.accepted() && beforeExpiry.status() == 0, "item accepted 1s before injected expiry");
  }

  private static void testMissingExpireTimeColumnCompatibility(Path tempDir) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db =
        new Database(tempDir.resolve("l015_no_expire_col.db").toString(), SoloBalance.from(props))) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
        st.execute(
            "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
                + " item_id TEXT NOT NULL, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
        st.execute(
            "CREATE TABLE p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL,"
                + " collection_id TEXT NOT NULL, PRIMARY KEY(account_id, category, collection_id))");
      }
      exec(db, "INSERT INTO game_character(id,account_id) VALUES(404,1004)");
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
              + "(1,'Item_Vehicle_NoCol','AppearanceId','Veh_NoCol01'),"
              + "(2,'Item_Vehicle_NoCol','RegisterType','1')");
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_index,item_id,stack_count,equipped)"
              + " VALUES(404,3,'Item_Vehicle_NoCol',1,0)");

      DispatchResult res =
          L015AppearanceCollectionHandler.handleUseAppearanceItem(db, 404L, 3, BASE_NOW);
      check(res.accepted() && res.status() == 0, "works when character_inventory lacks expire_time column");
    }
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
