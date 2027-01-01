// 【模块职责】离线确定性回归测试：验证 L016 4 类彩蛋状态机、5 类 S2C 线格式编解码与 monster_ground_loot 桥接拾取。
// 【上游入口与下游输出】直接通过 java main 运行；零依赖外部 Resource XML 或真实存档，使用临时 SQLite 库验证事务落库与 MonsterLootDao.claim。
// 【线程模型与不变量】单线程确定性断言；每个测试段独立构造临时目录并清理，保证可重复执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L016 协议或账本后运行本类并确认 PASS 退出码 0。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.expansion.l016.L016ChestLootLedger;
import org.jfzr.expansion.l016.L016ExpansionModule;
import org.jfzr.expansion.l016.L016ProtocolCodec;
import org.jfzr.expansion.l016.L016SecretRoomEngine;
import org.jfzr.expansion.l016.L016SecretRoomEngine.EngineResult;
import org.jfzr.expansion.l016.L016SharedRunState;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L016SecretRoomEngineTest {
  private static int assertions = 0;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l016-engine-test-");
    try (Database db = new Database(tempDir.resolve("l016.db").toString())) {
      seedRuntimeTables(db);
      testFacadeRegistration();
      testPressurePlateSecretDoor(db);
      testHiddenStatueAndSecretGate(db);
      testRareIntrusionBroadcastSpawnAndDrop(db);
      testSecretChestLedgerAndGroundLootBridgeClaim(db);
      System.out.println("PASS L016SecretRoomEngineTest assertions=" + assertions);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void testFacadeRegistration() {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> false);
    L016ExpansionModule.register(builder);
    check(L016ExpansionModule.isRegistered(), "L016ExpansionModule must report registered");
  }

  private static void testPressurePlateSecretDoor(Database db) {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(1001, "run-plate-1");
    String runKey = "party-plate-1";

    check(
        engine.runState().plateStatus(
                runKey,
                L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
                L016StageEasterEggCatalog.FIXTURE_PLATE_EVENT_ID)
            == L016SharedRunState.DoorStatus.LOCKED,
        "Pressure plate must start LOCKED");

    EngineResult res =
        engine.onVerifiedPosition(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
            80.0F,
            0.0F,
            120.0F,
            130.0F,
            0.0F,
            130.0F);
    check(res.accepted(), "Stepping onto pressure plate must succeed");
    check(
        engine.runState().plateStatus(
                runKey,
                L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
                L016StageEasterEggCatalog.FIXTURE_PLATE_EVENT_ID)
            == L016SharedRunState.DoorStatus.UNLOCKED,
        "Pressure plate must transition to UNLOCKED");
    check(res.outboundPackets().size() == 2, "Plate unlock must emit 0x7BCD and 0x43D1");

    Packet p7bcd = res.outboundPackets().get(0);
    check(p7bcd.opcode() == L016ProtocolCodec.OP_LOCATION_CONDITION_RESULT, "First packet 0x7BCD");
    var decodedLoc = L016ProtocolCodec.decodeLocationConditionResult(p7bcd.body());
    check(decodedLoc.result() == 0, "0x7BCD Result must be 0");
    check(
        L016StageEasterEggCatalog.FIXTURE_PLATE_EVENT_ID.equals(decodedLoc.eventId()),
        "0x7BCD EventId must match exact UTF-16LE event id");

    Packet p43d1 = res.outboundPackets().get(1);
    check(p43d1.opcode() == L016ProtocolCodec.OP_ENABLE_WARP_GATE, "Second packet 0x43D1");
    check(p43d1.body().length == 4, "0x43D1 payload must be 4 bytes");
    check(
        L016ProtocolCodec.decodeEnableWarpGate(p43d1.body()) == StageCombatState.WARP_GATE_RESULT,
        "0x43D1 must encode Result=0 (WARP_GATE_RESULT), not warpGateId");
    check(
        engine.runState().isGateUnlocked(runKey, L016StageEasterEggCatalog.FIXTURE_DOOR_GATE_ID),
        "SharedRunState must track unlocked door warpGateId on server side");

    EngineResult passThrough =
        engine.onVerifiedPosition(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
            180.0F,
            0.0F,
            140.0F,
            240.0F,
            0.0F,
            140.0F);
    check(passThrough.accepted(), "Player must pass through secret door after blocker removal");
  }

  private static void testHiddenStatueAndSecretGate(Database db) {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(1002, "run-statue-1");
    String runKey = "party-statue-1";

    EngineResult spawn =
        engine.spawnSectorStatues(
            runKey,
            session,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2);
    check(spawn.accepted() && spawn.outboundPackets().size() == 1, "Must spawn 1 hidden statue");
    Packet statuePkt = spawn.outboundPackets().get(0);
    check(statuePkt.opcode() == L016ProtocolCodec.OP_CREATE_NPC, "Statue packet must be 0x6D54");
    var decodedStatue = NpcSpawnCodec.decodeCreateNpc(statuePkt.body()).value();
    check(decodedStatue.flags().stageObject(), "Hidden statue must have IsStageObject=true");
    check(
        decodedStatue.serial() == L016StageEasterEggCatalog.FIXTURE_STATUE_SERIAL,
        "Statue serial must match catalog");

    EngineResult blockedEnter =
        engine.onSectorChangeAttempt(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR);
    check(!blockedEnter.accepted(), "Entering secret sector before statue destruction must fail");

    EngineResult destroyed =
        engine.onStatueDestroyed(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
            L016StageEasterEggCatalog.FIXTURE_STATUE_SERIAL);
    check(destroyed.accepted() && destroyed.outboundPackets().size() == 1, "Statue break emits 0x43D1");
    Packet gatePkt = destroyed.outboundPackets().get(0);
    check(gatePkt.opcode() == L016ProtocolCodec.OP_ENABLE_WARP_GATE, "Gate unlock opcode 0x43D1");
    check(gatePkt.body().length == 4, "Statue 0x43D1 payload must be 4 bytes");
    check(
        L016ProtocolCodec.decodeEnableWarpGate(gatePkt.body()) == StageCombatState.WARP_GATE_RESULT,
        "Statue 0x43D1 must encode Result=0 (WARP_GATE_RESULT), not hiddenWarpGateId");
    check(
        engine.runState().isGateUnlocked(runKey, L016StageEasterEggCatalog.FIXTURE_HIDDEN_WARP_GATE_ID),
        "SharedRunState must track unlocked hiddenWarpGateId on server side");

    EngineResult allowedEnter =
        engine.onSectorChangeAttempt(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR);
    check(allowedEnter.accepted(), "Entering secret sector after statue destruction must succeed");
  }

  private static void testRareIntrusionBroadcastSpawnAndDrop(Database db) {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(1003, "run-intrusion-1");
    String runKey = "party-intrusion-1";

    EngineResult first =
        engine.onIntrusionRequest(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
            L016StageEasterEggCatalog.FIXTURE_INTRUSION_ID);
    check(
        first.accepted() && first.outboundPackets().size() == 3,
        "Intrusion emits 0x31F1(0) + 0x1DFB + 0x6D54");

    Packet p31f1 = first.outboundPackets().get(0);
    check(
        p31f1.opcode() == L016ProtocolCodec.OP_INTRUSION_NPC_POP_RESULT,
        "First packet must be 0x31F1");
    check(p31f1.body().length == 4, "0x31F1 payload must be 4-byte LE i32");
    check(
        L016ProtocolCodec.decodeIntrusionNpcPopResult(p31f1.body()) == 0,
        "0x31F1 accepted result must be 0");

    Packet p1dfb = first.outboundPackets().get(1);
    check(p1dfb.opcode() == L016ProtocolCodec.OP_NOTIFY_INTRUSION, "Second packet must be 0x1DFB");
    check(p1dfb.body().length == 4, "0x1DFB payload must be 4-byte LE i32");
    int expectedHash = L016ProtocolCodec.hashIntrusionId(L016StageEasterEggCatalog.FIXTURE_INTRUSION_ID);
    check(
        L016ProtocolCodec.decodeNotifyIntrusion(p1dfb.body()) == expectedHash,
        "0x1DFB hash must roundtrip");

    Packet p6d54 = first.outboundPackets().get(2);
    check(p6d54.opcode() == L016ProtocolCodec.OP_CREATE_NPC, "Third packet must be 0x6D54");
    var decodedNpc = NpcSpawnCodec.decodeCreateNpc(p6d54.body()).value();
    check(
        decodedNpc.flags().intrusionNpcDropItem(),
        "0x6D54 intrusion NPC must set intrusionNpcDropItem=true");
    int registeredSerial = decodedNpc.serial();
    check(
        session.stageRoom().combat().intrusionNpcs().containsKey(registeredSerial),
        "Active StageRoom combat state must register intrusion NPC serial");
    check(
        L016StageEasterEggCatalog.FIXTURE_INTRUSION_NPC_ID.equals(
            session.stageRoom().combat().intrusionNpcs().get(registeredSerial)),
        "StageCombatState.intrusionNpcs must map registered serial to rule npcId");

    EngineResult replay =
        engine.onIntrusionRequest(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
            L016StageEasterEggCatalog.FIXTURE_INTRUSION_ID);
    check(
        !replay.accepted() && replay.outboundPackets().size() == 1,
        "2nd intrusion trigger rejected with 0x31F1(1)");
    Packet rejectPkt = replay.outboundPackets().get(0);
    check(
        rejectPkt.opcode() == L016ProtocolCodec.OP_INTRUSION_NPC_POP_RESULT,
        "Rejected intrusion reply must be 0x31F1");
    check(
        L016ProtocolCodec.decodeIntrusionNpcPopResult(rejectPkt.body()) == 1,
        "Rejected intrusion 0x31F1 result must be 1");

    EngineResult killed =
        engine.onIntrusionNpcKilled(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
            registeredSerial,
            180.0F,
            0.0F,
            140.0F);
    check(killed.accepted() && killed.outboundPackets().size() == 1, "Intrusion kill emits 0x75A0");
    Packet dropPkt = killed.outboundPackets().get(0);
    check(dropPkt.opcode() == L016ProtocolCodec.OP_GROUND_LOOT_DROP, "Intrusion kill opcode 0x75A0");
    List<GroundLootCodec.Drop> drops = GroundLootCodec.readDrops(dropPkt.body());
    check(drops.size() == 2, "Intrusion kill must produce 2 ground drops");
  }

  private static void testSecretChestLedgerAndGroundLootBridgeClaim(Database db) throws Exception {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(1004, "run-chest-bridge-1");
    session.playerSerial(777);
    String runKey = "party-chest-bridge-1";

    engine.spawnSectorStatues(
        runKey,
        session,
        L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
        L016StageEasterEggCatalog.FIXTURE_SECTOR_2);
    engine.onStatueDestroyed(
        db,
        session,
        runKey,
        L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
        L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
        L016StageEasterEggCatalog.FIXTURE_STATUE_SERIAL);

    EngineResult chestRes =
        engine.onChestOpen(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
            320.0F,
            0.0F,
            150.0F);
    check(chestRes.accepted() && chestRes.outboundPackets().size() == 1, "Chest open emits 0x75A0");
    check(chestRes.persistedDrops().size() == 2, "Chest open must persist 2 drops");

    Packet dropPacket = chestRes.outboundPackets().get(0);
    check(dropPacket.opcode() == L016ProtocolCodec.OP_GROUND_LOOT_DROP, "Chest drop opcode 0x75A0");
    List<GroundLootCodec.Drop> decodedDrops = GroundLootCodec.readDrops(dropPacket.body());
    check(decodedDrops.size() == 2, "GroundLootCodec.readDrops must decode 2 drops with 0 trailing");

    check(
        countRows(db, "SELECT COUNT(*) FROM l016_secret_egg_claims WHERE event_type='SECRET_CHEST'")
            == 1,
        "l016_secret_egg_claims must contain 1 chest claim");
    check(
        countRows(
                db,
                "SELECT COUNT(*) FROM l016_chest_drop_items WHERE target_id='"
                    + L016StageEasterEggCatalog.FIXTURE_CHEST_ID
                    + "'")
            == 2,
        "l016_chest_drop_items must contain 2 drop items");

    MonsterLootDao lootDao = new MonsterLootDao(db);
    int goldSerial = chestRes.persistedDrops().get(0).groundSerial();
    MonsterLootDao.Claim firstClaim =
        lootDao.claim(
            1004L,
            "run-chest-bridge-1",
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            goldSerial);
    check(firstClaim.result() == 0 && !firstClaim.replay(), "First MonsterLootDao.claim succeeds");
    check(firstClaim.afterGold() == firstClaim.beforeGold() + 5000L, "Gold pickup adds 5000 gold");

    MonsterLootDao.Claim secondClaim =
        lootDao.claim(
            1004L,
            "run-chest-bridge-1",
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            goldSerial);
    check(secondClaim.result() == 0 && secondClaim.replay(), "Second MonsterLootDao.claim is replay");
    check(secondClaim.afterGold() == secondClaim.beforeGold(), "Replay claim does not add gold");
  }

  private static Session newSession(int charId, String runId) {
    Session s = new Session("sess-" + charId, null, Stage.GAME);
    s.account("acc-" + charId);
    s.characterId(charId);
    s.dungeonRunId(runId);
    s.playerSerial(charId);
    return s;
  }

  private static void seedRuntimeTables(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS monster_ground_loot("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,"
              + "sector_id TEXT NOT NULL,"
              + "npc_serial INTEGER NOT NULL,"
              + "ordinal INTEGER NOT NULL,"
              + "run_serial INTEGER,"
              + "item_id TEXT NOT NULL,"
              + "quantity INTEGER NOT NULL,"
              + "gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,"
              + "status_xml TEXT NOT NULL,"
              + "x REAL NOT NULL,"
              + "y REAL NOT NULL,"
              + "z REAL NOT NULL,"
              + "npc_rank INTEGER NOT NULL,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'GROUND',"
              + "inventory_id INTEGER,"
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
              + "UNIQUE(character_id,run_id,run_serial))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS monster_ground_status("
              + "loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE,"
              + "status_key TEXT NOT NULL,"
              + "value REAL NOT NULL,"
              + "PRIMARY KEY(loot_id,status_key))");
      st.execute(
          "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, 'l016', 'x')");
      for (int id = 1001; id <= 1004; id++) {
        st.execute(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, gold)"
                + " VALUES(" + id + ", 1, " + (id - 1001) + ", 'Hero" + id + "', 1000)");
      }
    }
  }

  private static long countRows(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    assertions++;
    if (!cond) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }

  private static void deleteRecursive(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
