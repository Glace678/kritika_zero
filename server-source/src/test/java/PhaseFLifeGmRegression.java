// 【模块职责】回归验证 Phase F 生活玩法、师徒、成就/工单、载具校验与 GM 在线公告//gm 指令。
// 【上游入口与下游输出】在独立临时 SQLite 库运行，验证 Fishing、Plant、Pet、Vehicle、Mentor、Achievement、Petition、GM。
// 【线程模型与不变量】严禁触碰 ser/data/jfzr.db；每次运行使用独立临时目录并在结束清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增断言保持失败可定位，不吞异常。

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.*;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PhaseFLifeGmRegression {
  private static int passed;

  private static final class TestClock extends Clock {
    long sec = 1_730_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void rejects(ThrowingOp op, String label) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException | P12WaveStateDao.BusinessRejectionException ex) {
      passed++;
      return;
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void seed(Path dir, Database db) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        """
        <allm><Objects>
          <item><Id value="Plant_Low_Herb"/><Grade value="LOW"/></item>
          <item><Id value="Plant_Rare_Orchid"/><Grade value="RARE"/></item>
          <item><Id value="Plant_Drogon_Egg"/></item>
        </Objects></allm>""");
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'gm_user',''),(2,'player_two','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(1,1,0,'MentorOne',1,70,5000),(2,2,0,'PupilTwo',2,20,2000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id,category,collection_id,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES(1,'PET','Pet_Alpha')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_permanent_vehicle("
              + "account_id INTEGER NOT NULL,vehicle_id TEXT NOT NULL,source_uid INTEGER NOT NULL UNIQUE,"
              + "PRIMARY KEY(account_id,vehicle_id))");
      st.execute("INSERT INTO p14_permanent_vehicle VALUES(1,'Vehicle_SportCar',99001)");
    }
  }

  private static void testPhase9Life(Path dir, Database db) throws Exception {
    System.clearProperty("jfzr.p9.endgame");
    check(Phase9GameplayRouter.isEnabled(), "Phase9 default-enabled");
    System.setProperty("jfzr.p9.endgame", "false");
    check(!Phase9GameplayRouter.isEnabled(), "Phase9 explicit opt-out");
    System.clearProperty("jfzr.p9.endgame");

    Phase9Endgame nullClockGame = new Phase9Endgame(db, 1, dir.toString(), null);
    check(nullClockGame.clock() != null, "Pet/Phase9 non-null default clock");

    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    Path nav = dir.resolve("water_zones_nav.json");
    Files.writeString(
        nav,
        """
        {"version":1,"zones":[{"map":"town","polygon":[[0,0],[10,0],[10,10],[0,10]],
        "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.4,0.5,0.6,0.5]}]}""");
    ServerPhysicsWorld world =
        new ServerPhysicsWorld(true, List.of(), WaterZoneInteractionService.load(nav), true, e -> {});
    world.observe(7, "town", new Vec(3, 1, 3), 1L);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      int consumeTab = org.jfzr.util.InventoryTabIndex.of("CONSUME_TAB");
      st.executeUpdate(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
              + " VALUES(1,1,0,9001,0,'Consume_Fishing_Bait_01',0,'LOW',100,3,0,"
              + consumeTab
              + ")");
    }
    game.prepareWithAutoBait(world, 7, 2L);
    clock.sec += 5;
    Packet fishReq = requestPacket(0x1893, new byte[0]);
    Packet reply = Phase9GameplayRouter.dispatch(game, fishReq, world, 7, 5_000_000_000L);
    check(
        reply.opcode() == 0x92AD
            && reply.body()[0] == 0
            && Phase9BinaryVerifier.verify(0x1893, reply.body()),
        "0x92AD valid");
    var caught = game.lastFishCatch();
    check(caught != null && !caught.itemId().isBlank() && caught.gold() > 0, "real fish item caught");
    check(game.count(caught.itemId()) == 0, "fish item not double-written to p9_goods");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id=?", caught.itemId()) == 1,
        "fish item in character_inventory");
    PacketReader fishReader = new PacketReader(reply.body());
    check(fishReader.u32() == 0, "0x92AD result=0");
    check(fishReader.u32() >= 0, "0x92AD feverPoint");
    check(caught.itemId().equals(QuestCodec.readString(fishReader)), "0x92AD carries reward item id");
    check(fishReader.u8() == 0, "0x92AD inventory not full");
    float waitingSec = Float.intBitsToFloat((int) fishReader.u32());
    check(Float.isFinite(waitingSec) && waitingSec >= 0.0f && fishReader.remaining() == 0, "0x92AD waitingSeconds f32");

    long goldStart = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    game.sow("Plant_Low_Herb", 0);
    game.sow("Plant_Rare_Orchid", 1);
    game.sow("Plant_Drogon_Egg", 2);
    check(game.activeGardenSlots().size() == 3, "multi-slot planting (3 slots)");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldStart - (10 + 35 + 20), "grade seed costs");
    rejects(() -> game.harvest(1), "rare plant not mature at t=0");
    clock.sec += 121;
    game.harvest(0);
    rejects(() -> game.harvest(1), "rare plant still growing at 121s");
    check(
        game.count("Plant_Harvest_Plant_Low_Herb") == 0,
        "low harvest item not double-written to p9_goods");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                    + " WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")
            == 1,
        "low harvest item persisted once in character_inventory");
    Phase9Offline.SessionActiveSummary relog = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(relog.redeemedGoodsCount() == 0, "homestead rewards trigger 0 legacy redemptions on reconnect");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                    + " WHERE character_id=1 AND item_id=?",
                caught.itemId())
            == 1,
        "fish item remains 1 after reconnect");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                    + " WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")
            == 1,
        "harvest item remains 1 after reconnect");
    clock.sec += 500;
    game.harvest(1);
    game.harvest(2);
    check(game.activeGardenSlots().isEmpty(), "all garden slots harvested");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldStart - 65 + 20 + 70 + 35, "grade harvest gold");
    game.explore(1, 0);
    clock.sec += 601;
    check(game.returnPet(0) == 1, "pet expedition completes with injected clock");
  }

  private static void testVehicle(Database db) {
    int ownedHash = (int) OpcodeHash.hash("Vehicle_SportCar");
    int fakeHash = (int) OpcodeHash.hash("Vehicle_Unowned_Jet");
    var denied = VehicleValidationService.validateAndBuild(db, 1, 77, fakeHash);
    check(!denied.allowed() && denied.result() == VehicleValidationService.RESULT_NOT_OWNED, "reject unowned vehicle");
    var allowed = VehicleValidationService.validateAndBuild(db, 1, 77, ownedHash);
    check(allowed.allowed() && allowed.replyPacket().opcode() == 0x1089, "allow owned vehicle");
    var dismount = VehicleValidationService.validateAndBuild(db, 1, 77, 0);
    check(dismount.allowed() && dismount.vehicleHash() == 0, "allow dismount");
    var otherChar = VehicleValidationService.validateAndBuild(db, 2, 88, ownedHash);
    check(!otherChar.allowed(), "reject other account vehicle");
  }

  private static void testMentor(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(5,'mentor_five','')");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(5,5,0,'MentorFive',1,70,5000)");
    }
    rejects(() -> P12FriendMentorService.registerMentor(dao, 2, "player_two", 2, "Helper", "Hi"),
        "low-level character rejected as mentor");
    long r1 = P12FriendMentorService.registerMentor(dao, 1, "gm_user", 1, "Pro", "Carry");
    long r2 = P12FriendMentorService.registerMentor(dao, 5, "mentor_five", 2, "Helper", "Hi");
    check(r1 > 0 && r2 > 0, "mentor registrations persisted");
    var page1 =
        P12FriendMentorService.listIds(
            dao, "SELECT id FROM p12_mentor_registration WHERE active=1 ORDER BY id DESC", 1, 1);
    check(page1.items().size() == 1 && page1.totalCount() == 2 && page1.totalPages() == 2, "real mentor pagination");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
          + "VALUES(3,1,1,'SameAccAlt',1,50,100,NULL),(4,2,1,'DeletedPupil',2,20,100,'2026-01-01')");
    }
    rejects(() -> P12FriendMentorService.applyMentor(dao, -1, 1, 2), "negative registId rejected");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r1, 1, 3), "same-account mentor apply rejected");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r1, 1, 4), "soft-deleted apprentice rejected");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r1, 999, 2), "missing mentor rejected");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r2, 1, 2), "mismatched registId rejected");
    P12FriendMentorService.breakOrDeleteMentor(dao, 5, true);
    rejects(() -> P12FriendMentorService.applyMentor(dao, 0, 5, 2), "inactive mentor registration rejected");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(1,'PupilTwo','BLOCKED','',1)");
    }
    try {
      P12FriendMentorService.applyMentor(dao, r1, 1, 2);
      throw new AssertionError("Expected blocked_by_mentor rejection");
    } catch (P12WaveStateDao.BusinessRejectionException ex) {
      check("blocked_by_mentor".equals(ex.getMessage()), "mentor blocklist rejection reason");
    }
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=3");
      st.executeUpdate(
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(3,'DeletedPupil','BLOCKED','',1)");
      st.executeUpdate(
          "DELETE FROM p12_friend_relation WHERE character_id=1 AND target_name='PupilTwo' AND relation_type='BLOCKED'");
    }
    try {
      P12FriendMentorService.applyMentor(dao, r1, 1, 2);
      throw new AssertionError("Expected blocked_by_mentor rejection with soft-deleted blocker/blocked");
    } catch (P12WaveStateDao.BusinessRejectionException ex) {
      check("blocked_by_mentor".equals(ex.getMessage()), "soft-deleted mentor blocklist rejection reason");
    }
    check(scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding") == 0, "blocked mentor apply inserts no binding");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM p12_friend_relation WHERE character_id=3 AND target_name='DeletedPupil' AND relation_type='BLOCKED'");
      st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=3");
    }
    long applyId = P12FriendMentorService.applyMentor(dao, r1, 1, 2);
    check(P12FriendMentorService.replyMentor(dao, 1, applyId, true), "mentor accept binding");
    long mentorGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long pupilGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long mentorEssenceBefore = mentorEssence(db, 1);
    long pupilEssenceBefore = mentorEssence(db, 2);
    var m1 = P12FriendMentorService.recordMilestone(dao, applyId, 60);
    check(m1.milestonePoints() == 60 && !P12FriendMentorService.claimGraduation(dao, applyId), "cannot graduate early");
    P12FriendMentorService.recordMilestone(dao, applyId, 40);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET level=60 WHERE id=2");
    }
    requireMentorGoldRoom(db, dao, applyId, mentorGoldBefore, pupilGoldBefore);
    check(P12FriendMentorService.claimGraduation(dao, applyId), "graduate once milestone reached");
    check(!P12FriendMentorService.claimGraduation(dao, applyId), "cannot double-claim graduation");
    check(mentorEssence(db, 1) == mentorEssenceBefore + P12FriendMentorService.GRADUATION_ESSENCE
        && mentorEssence(db, 2) == pupilEssenceBefore + P12FriendMentorService.GRADUATION_ESSENCE,
        "essence exactly once for both players");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == mentorGoldBefore + P12FriendMentorService.GRADUATION_GOLD, "mentor reward gold");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == pupilGoldBefore + P12FriendMentorService.GRADUATION_GOLD, "apprentice reward gold");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES"
          + "(203,'m_203',''),(204,'m_204',''),(205,'p_205',''),(206,'p_206',''),(207,'p_207',''),(208,'p_208','')");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
          + "(201,1,2,'SameAcctAlt',1,20,1000),"
          + "(202,2,2,'PupilAlt',2,20,1000),"
          + "(203,203,0,'Mentor203',1,70,5000),"
          + "(204,204,0,'Mentor204',1,70,5000),"
          + "(205,205,0,'Pupil205',2,20,1000),"
          + "(206,206,0,'Pupil206',2,20,1000),"
          + "(207,207,0,'Pupil207',2,20,1000),"
          + "(208,208,0,'Pupil208',2,20,1000)");
    }
    rejects(() -> P12FriendMentorService.applyMentor(dao, r1, 1, 201), "same account alt cannot bind");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r1, 1, 2), "graduated pair cannot re-apply");
    rejects(() -> P12FriendMentorService.applyMentor(dao, r2, 2, 1), "graduated pair cannot reverse re-apply");

    long r203 = P12FriendMentorService.registerMentor(dao, 203, "Mentor203", 1, "M203", "Help");
    long r204 = P12FriendMentorService.registerMentor(dao, 204, "Mentor204", 1, "M204", "Help");
    long a1 = P12FriendMentorService.applyMentor(dao, r203, 203, 202);
    long a2 = P12FriendMentorService.applyMentor(dao, r204, 204, 202);
    check(P12FriendMentorService.replyMentor(dao, 203, a1, true), "apprentice first active mentor accepted");
    check(!P12FriendMentorService.replyMentor(dao, 204, a2, true), "apprentice second active mentor rejected");

    long mb1 = P12FriendMentorService.applyMentor(dao, r204, 204, 205);
    long mb2 = P12FriendMentorService.applyMentor(dao, r204, 204, 206);
    long mb3 = P12FriendMentorService.applyMentor(dao, r204, 204, 207);
    long mb4 = P12FriendMentorService.applyMentor(dao, r204, 204, 208);
    check(P12FriendMentorService.replyMentor(dao, 204, mb1, true), "mentor active apprentice 1");
    check(P12FriendMentorService.replyMentor(dao, 204, mb2, true), "mentor active apprentice 2");
    check(P12FriendMentorService.replyMentor(dao, 204, mb3, true), "mentor active apprentice 3");
    check(!P12FriendMentorService.replyMentor(dao, 204, mb4, true), "mentor 4th active apprentice rejected");
    P12FriendMentorService.breakOrDeleteMentor(dao, 205, false);
    rejects(() -> P12FriendMentorService.replyMentor(dao, 204, mb4, true),
        "unbind cooldown blocks immediate 4th apprentice accept");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE p12_mentor_cooldown SET cooldown_until=0 WHERE character_id IN (204,205)");
    }
    check(P12FriendMentorService.replyMentor(dao, 204, mb4, true),
        "mentor 4th apprentice accepted after BROKEN and cooldown expiry");
  }

  private static void requireMentorGoldRoom(
      Database db, P12WaveStateDao dao, long binding, long mentorGold, long pupilGold) throws Exception {
    long mentorEssenceBefore = mentorEssence(db, 1);
    long pupilEssenceBefore = mentorEssence(db, 2);
    try (var conn = db.open(); var update = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=2")) {
      update.setLong(1, Integer.MAX_VALUE - P12FriendMentorService.GRADUATION_GOLD + 1);
      check(update.executeUpdate() == 1, "set only the fixture pupil at its gold limit");
    }
    try {
      P12FriendMentorService.claimGraduation(dao, binding);
      throw new AssertionError("graduation accepted an incomplete recipient credit");
    } catch (P12WaveStateDao.BusinessRejectionException unavailable) {
      check("graduation_gold_unavailable".equals(unavailable.getMessage()), "recipient gold-room rejection");
    }
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == mentorGold, "mentor credit rolled back");
    var retained = P12FriendMentorService.listBindings(dao, 1).getFirst();
    check("ACTIVE".equals(retained.status()) && !retained.graduated(), "graduation remains claimable");
    check(mentorEssence(db, 1) == mentorEssenceBefore && mentorEssence(db, 2) == pupilEssenceBefore,
        "neither recipient retains partial essence");
    try (var conn = db.open(); var update = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=2")) {
      update.setLong(1, pupilGold);
      check(update.executeUpdate() == 1, "restore fixture pupil gold for normal retry");
    }
  }

  private static long mentorEssence(Database db, long owner) throws Exception {
    if (scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_goods'") == 0) {
      return 0;
    }
    return scalar(db, "SELECT n FROM p9_goods WHERE owner=? AND item='P9_Essence'", owner);
  }

  private static void testAchievementsAndPetition(Database db) throws Exception {
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    var p1 = AchievementAndPetitionService.recordProgress(db, 2, "ACH_ANGLER_10", 4);
    check(!p1.completed() && !AchievementAndPetitionService.claimReward(db, 2, "ACH_ANGLER_10"), "incomplete achievement rejected");
    var p2 = AchievementAndPetitionService.recordProgress(db, 2, "ACH_ANGLER_10", 10);
    check(p2.completed() && p2.progress() == 10, "achievement clamped at target");
    testAchievementGoldRollback(db, goldBefore);
    check(AchievementAndPetitionService.claimReward(db, 2, "ACH_ANGLER_10"), "claim completed achievement");
    check(!AchievementAndPetitionService.claimReward(db, 2, "ACH_ANGLER_10"), "cannot double-claim achievement");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBefore + 3000L, "achievement gold granted");
    check(scalar(db, "SELECT claimed FROM p12_achievement_progress WHERE character_id=2 AND achievement_id='ACH_ANGLER_10'") == 1,
        "claimed flag persisted after retry");

    var t1 = AchievementAndPetitionService.submitPetition(db, 2, "Bug report", "Door stuck", 3);
    check(t1.id() > 0 && "OPEN".equals(t1.status()), "petition submit");
    check(AchievementAndPetitionService.listPetitions(db, 2, false).size() == 1, "petition list");
    rejects(() -> AchievementAndPetitionService.getPetitionStatus(db, 1, t1.id(), false), "non-owner denied");
    var statusGm = AchievementAndPetitionService.getPetitionStatus(db, 1, t1.id(), true);
    check(statusGm.id() == t1.id(), "gm status lookup allowed");
    var closed = AchievementAndPetitionService.closePetition(db, 1, t1.id(), "Fixed", true);
    check("CLOSED".equals(closed.status()) && "Fixed".equals(closed.resolution()), "petition closed");
    check(AchievementAndPetitionService.listPetitions(db, 2, false).isEmpty(), "closed hidden when includeClosed=false");
  }

  private static void testAchievementGoldRollback(Database db, long goldBefore) throws Exception {
    long essenceBefore = mentorEssence(db, 2);
    try (var conn = db.open(); var ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=2")) {
      ps.setLong(1, Integer.MAX_VALUE);
      check(ps.executeUpdate() == 1, "set character gold to cap");
    }
    check(!AchievementAndPetitionService.claimReward(db, 2, "ACH_ANGLER_10"), "gold-capped achievement claim rejected");
    check(scalar(db, "SELECT claimed FROM p12_achievement_progress WHERE character_id=2 AND achievement_id='ACH_ANGLER_10'") == 0,
        "gold-capped claim rolled back claimed flag");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == Integer.MAX_VALUE, "gold-capped balance unchanged");
    check(mentorEssence(db, 2) == essenceBefore, "gold-capped claim did not grant item reward");
    try (var conn = db.open(); var ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=2")) {
      ps.setLong(1, goldBefore);
      check(ps.executeUpdate() == 1, "restore character gold below cap");
    }
    rejects(
        () -> AchievementAndPetitionService.recordProgress(db, 999999L, "ACH_FIRST_FISH", 1),
        "missing character progress rejected");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_achievement_progress WHERE character_id=999999") == 0,
        "missing character wrote no progress row");
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "INSERT INTO p12_achievement_progress(character_id,achievement_id,progress,claimed,updated_at) "
                    + "VALUES(999999,'ACH_FIRST_FISH',1,0,1)")) {
      check(ps.executeUpdate() == 1, "seed legacy orphan progress row for missing character");
    }
    check(!AchievementAndPetitionService.claimReward(db, 999999L, "ACH_FIRST_FISH"), "missing character claim rejected");
    check(scalar(db, "SELECT claimed FROM p12_achievement_progress WHERE character_id=999999 AND achievement_id='ACH_FIRST_FISH'") == 0,
        "missing character claim rolled back claimed flag");
    check(scalar(db, "SELECT COUNT(*) FROM p9_goods WHERE owner=999999") == 0, "missing character got no item reward");
  }

  private static void testLiveGm(Database db) throws Exception {
    SessionManager sessions = new SessionManager();
    Session gmSession = new Session("s-gm", null, Stage.GAME);
    gmSession.account("gm_user");
    gmSession.characterId(1);
    Session normalSession = new Session("s-player", null, Stage.GAME);
    normalSession.account("player_two");
    normalSession.characterId(2);
    sessions.add(gmSession);
    sessions.add(normalSession);

    List<Packet> delivered = new CopyOnWriteArrayList<>();
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 8, 3)) {
      LiveGmOperator gm = new LiveGmOperator(db, sessions, engine);
      try {
        gm.setNoticeBroadcaster((sess, pkt) -> delivered.add(pkt));
        LiveGmOperator.grantGmRole(db, "gm_user", "GM_OPERATOR", "bootstrap");

        var denied = gm.executeInGameCommand(normalSession, "/gm notice hack");
        check(Boolean.FALSE.equals(denied.get("ok")) && "access_denied".equals(denied.get("error")),
            "non-GM /gm denied");
        check(delivered.isEmpty(), "denied /gm delivers zero packets");

        var noticeRes = gm.executeInGameCommand(gmSession, "/gm notice Server restart in 5m");
        check(Boolean.TRUE.equals(noticeRes.get("ok")), "authorized /gm notice ok");
        check(((Number) noticeRes.get("delivered")).intValue() == 2 && delivered.size() == 2,
            "notice delivered to both online sessions");
        check(delivered.getFirst().opcode() == P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE,
            "0x2DBC WorldNoticeByUser packet emitted");

        var statusRes = gm.executeInGameCommand(gmSession, "/gm status");
        check(Boolean.TRUE.equals(statusRes.get("ok")) && ((Number) statusRes.get("online")).intValue() == 2,
            "/gm status ok");
        var reloadRes = gm.executeInGameCommand(gmSession, "/gm reload");
        check(Boolean.TRUE.equals(reloadRes.get("ok")), "/gm reload ok");
        var kickRes = gm.executeInGameCommand(gmSession, "/gm kick CHARACTER 2");
        check(Boolean.TRUE.equals(kickRes.get("ok")), "/gm kick ok");
        check(scalar(db, "SELECT count(*) FROM p9_admin_audit_log WHERE action='gm_denied'") == 1,
            "denied /gm audited");
        check(scalar(db, "SELECT count(*) FROM p9_admin_audit_log WHERE action='broadcast'") == 1,
            "broadcast audited");

        // Word-boundary check: /gmfoo and /gmstatus are not GM commands and write zero audit rows
        long auditBeforePrefix = scalar(db, "SELECT count(*) FROM p9_admin_audit_log");
        var gmFoo = gm.executeInGameCommand(normalSession, "/gmfoo");
        var gmStatusMerged = gm.executeInGameCommand(normalSession, "/gmstatus");
        check(Boolean.FALSE.equals(gmFoo.get("ok")) && "not_gm_command".equals(gmFoo.get("error")),
            "/gmfoo rejected as not_gm_command");
        check(Boolean.FALSE.equals(gmStatusMerged.get("ok"))
                && "not_gm_command".equals(gmStatusMerged.get("error")),
            "/gmstatus rejected as not_gm_command");
        check(scalar(db, "SELECT count(*) FROM p9_admin_audit_log") == auditBeforePrefix,
            "/gmfoo and /gmstatus write zero audit rows");

        // Revoked GM session must be denied even with GM_OPERATOR role
        gmSession.revoke();
        var revokedRes = gm.executeInGameCommand(gmSession, "/gm status");
        check(Boolean.FALSE.equals(revokedRes.get("ok"))
                && "access_denied".equals(revokedRes.get("error")),
            "revoked GM session denied");

        // Banned GM account with a fresh unrevoked session must be denied; unban restores access
        Session freshGmSession = new Session("s-gm-fresh", null, Stage.GAME);
        freshGmSession.account("gm_user");
        freshGmSession.characterId(1);
        long banId;
        try (Connection conn = db.open()) {
          banId = FairPlayBanStore.ban(conn, "ACCOUNT", "gm_user", 3600, "test_gm_ban", "admin");
        }
        var bannedGmRes = gm.executeInGameCommand(freshGmSession, "/gm status");
        check(Boolean.FALSE.equals(bannedGmRes.get("ok"))
                && "access_denied".equals(bannedGmRes.get("error")),
            "banned GM account denied even with fresh session");
        try (Connection conn = db.open()) {
          check(FairPlayBanStore.unban(conn, banId, "admin"), "unban GM account");
        }
        var restoredGmRes = gm.executeInGameCommand(freshGmSession, "/gm status");
        check(Boolean.TRUE.equals(restoredGmRes.get("ok")), "unbanned GM account restored");

        // Flood throttle check: 205 consecutive denied attempts add <= 3 gm_denied rows
        long deniedBeforeFlood =
            scalar(db, "SELECT count(*) FROM p9_admin_audit_log WHERE action='gm_denied'");
        Session floodSession = new Session("s-flood", null, Stage.GAME);
        floodSession.account("flood_attacker");
        floodSession.characterId(999);
        for (int i = 0; i < 205; i++) {
          var floodRes = gm.executeInGameCommand(floodSession, "/gm notice spam");
          check(Boolean.FALSE.equals(floodRes.get("ok"))
                  && "access_denied".equals(floodRes.get("error")),
              "flood attempt " + i + " denied");
        }
        long deniedAdded =
            scalar(db, "SELECT count(*) FROM p9_admin_audit_log WHERE action='gm_denied'")
                - deniedBeforeFlood;
        check(deniedAdded >= 1 && deniedAdded <= 3,
            "205 flood attempts throttled to <= 3 audit rows, got=" + deniedAdded);
        boolean broadcastStillVisible =
            gm.recentAudit().stream().anyMatch(row -> "broadcast".equals(row.get("event")));
        check(broadcastStillVisible, "real broadcast audit remains visible in recentAudit()");
        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "audit SHA-256 chain intact");
        }
      } finally {
        gm.close();
      }
    }
  }

  private static Packet requestPacket(int op, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter().u16(FrameCodec.HEADER_LEN + body.length).u16(FrameCodec.HASH_NETSTREAM).u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(op, body);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  private static void testSavedGameplayRates(Database db) throws Exception {
    try (var writer = new SqliteWriteBatchEngine(db, 5, 1)) {
      var first = new LiveGmOperator(db, new SessionManager(), writer);
      first.close();
      try (var connection = db.open(); var insert = connection.prepareStatement(
          "INSERT INTO p9_server_live_config(key,value,updated_at,updated_by) VALUES(?,?,0,'fixture')")) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("retired_local_slider", "old label");
        settings.put("experience", 2.5);
        settings.put("gold", -2.0);
        settings.put("water", 1.0);
        for (var setting : settings.entrySet()) {
          insert.setString(1, setting.getKey());
          insert.setObject(2, setting.getValue());
          insert.executeUpdate();
        }
      }
      var restored = new LiveGmOperator(db, new SessionManager(), writer);
      try {
        if (org.jfzr.admin.ServerTuning.factor(db, "experience") != 2.5
            || org.jfzr.admin.ServerTuning.factor(db, "gold") != 1.0
            || org.jfzr.admin.ServerTuning.factor(db, "water") != 1.0) {
          throw new AssertionError("Saved gameplay rates were not independently restored");
        }
      } finally {
        restored.close();
      }
    }
    System.out.println("Saved gameplay rates PASS: retired key ignored, valid rate loaded, invalid rate not applied");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("phase-f-gm-");
    Path dbFile = dir.resolve("phasef.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      if (args.length == 1 && args[0].equals("--saved-gameplay-rates")) {
        testSavedGameplayRates(db);
        return;
      }
      seed(dir, db);
      if (args.length == 1 && args[0].equals("--mentor")) {
        testMentor(db);
        System.out.println("Mentor graduation and wallet rollback PASS assertions=" + passed);
        return;
      }
      if (args.length == 1 && args[0].equals("--achievement")) {
        testAchievementsAndPetition(db);
        System.out.println("Achievement gold rollback and petition PASS assertions=" + passed);
        return;
      }
      testPhase9Life(dir, db);
      testVehicle(db);
      testMentor(db);
      testAchievementsAndPetition(db);
      testLiveGm(db);
      System.out.println("PhaseFLifeGmRegression PASS assertions=" + passed);
    } finally {
      deleteTree(dir);
    }
  }
}
