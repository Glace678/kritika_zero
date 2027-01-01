/* 【模块职责】回归验证清除三处假计数后十条角色路由与五条任务辅助路由的正反例契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库直调 P12WaveRouter，核验回包、数据库状态与零假计数。
 * 【线程模型与不变量】独立临时库与批引擎，结束后彻底清理；绝不访问已有角色库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.SocialBody;

public final class ActorMiscRoutesRegression {
  private static final long ACCOUNT_A = 9001L;
  private static final long ACCOUNT_B = 9002L;
  private static final byte[] EMPTY = new byte[0];
  private static final int[] TEN_ACTOR_OPS = {
    P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
    P12ProgressionMiscService.OP_SORT_SELECT_SLOT,
    P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS,
    P12ProgressionMiscService.OP_RECOMMAND_SKILLS,
    P12ProgressionMiscService.OP_REQUEST_LICENSES,
    P12ProgressionMiscService.OP_SUMMON_PRACTICE_NPC,
    P12ProgressionMiscService.OP_UNSUMMON_PRACTICE_NPC,
    P12ProgressionMiscService.OP_CHANGE_OVER_CRITICAL,
    P12ProgressionMiscService.OP_UPDATE_CHAIN_BY_STAGE_CLEAR,
    P12ProgressionMiscService.OP_CHANGE_SICKNESS_RATIO
  };
  private static final int[] FIVE_QUEST_W4_OPS = {7021, 12977, 25773, 37031, 46189};

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;

  private ActorMiscRoutesRegression(Database db) throws Exception {
    this.db = db;
    seedSchemaAndFixtures(db);
  }

  private static void seedSchemaAndFixtures(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(9001,'Alice'),(9002,'Bob')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
              + "(101,9001,0,'Zephyr',1,45),"
              + "(102,9001,2,'Blaze',2,60),"
              + "(103,9001,4,'Aegis',1,30),"
              + "(201,9002,0,'OtherHero',1,50)");
      st.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
              + "(101,'Skill_Slash',5,'learned',1),"
              + "(101,'Skill_Whirl',3,'learned',2),"
              + "(101,'Skill_Passive',2,'learned',NULL)");
      st.execute("CREATE TABLE ClassInfo (row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR','1'),(2,'THIEF','2')");
      st.execute(
          "CREATE TABLE Skill (row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT,"
              + " UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn TEXT)");
      st.execute(
          "INSERT INTO Skill VALUES"
              + "(1,'War_Basic','WARRIOR','','1'),"
              + "(2,'War_Mid','WARRIOR','','20'),"
              + "(3,'War_High','WARRIOR','','70'),"
              + "(4,'Thief_Dash','THIEF','','1')");
      st.execute("CREATE TABLE stage_difficulty_enum (name TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1),('HARD',2),('VERY_HARD',3)");
      st.execute(
          "CREATE TABLE character_stage_license (character_id INTEGER, stage_id TEXT,"
              + " difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT)");
      st.execute(
          "INSERT INTO character_stage_license VALUES"
              + "(101,'Ep01_Stage01','HARD',1001,0,'DEFAULT'),"
              + "(101,'Ep01_Stage02','NORMAL',1002,0,'LEVEL')");
      st.execute("CREATE TABLE character_stage_clear (character_id INTEGER, stage_id TEXT)");
      st.execute("INSERT INTO character_stage_clear VALUES(101,'Ep01_Stage01')");
    }
  }

  private void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private String scalar(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private Session makeSession(int charId, long accountId, String login, EmbeddedChannel channel) {
    Session s = new Session("actor-misc-" + charId + "-" + accountId, channel, null);
    s.accountId(accountId);
    s.account(login);
    if (charId > 0) {
      s.characterId(charId);
      s.playerSerial(charId + 1000);
    }
    return s;
  }

  private List<Packet> dispatch(Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, P12WaveRouter.batchEngineFor(db), session, new Packet(opcode, body), emitted::add);
    check(handled, "route not handled: 0x" + Integer.toHexString(opcode));
    return emitted;
  }

  private void assertZeroFakeCounters(String context) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    String count = scalar(
        "SELECT COUNT(*) FROM p12_progression_state "
            + "WHERE state_key LIKE 'actor_op_%' OR state_key LIKE 'quest_aux_%' OR state_key LIKE 'w4_%'");
    check("0".equals(count), context + ": unexpected fake counter rows=" + count);
  }

  private void verifyEmptyAndQuestRejections() throws Exception {
    Session alice = makeSession(101, ACCOUNT_A, "Alice", null);
    for (int op : TEN_ACTOR_OPS) {
      List<Packet> out = dispatch(alice, op, EMPTY);
      var schema = P12BinaryWireCodec.route(op);
      if (schema.emitsReply()) {
        check(out.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(op));
        if (op != P12ProgressionMiscService.OP_REQUEST_LICENSES) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, out.getFirst().body());
          check(((Number) decoded.get("Result")).intValue() == 1,
              "empty payload must return Result=1 for 0x" + Integer.toHexString(op));
        }
      } else {
        check(out.isEmpty(), "stateful_ack must emit 0 replies for 0x" + Integer.toHexString(op));
      }
    }
    for (int questOp : FIVE_QUEST_W4_OPS) {
      List<Packet> out = dispatch(alice, questOp, EMPTY);
      check(out.isEmpty(), "wave4 QuestSystem must emit 0 replies for " + questOp);
    }
    EmbeddedChannel liveChannel = new EmbeddedChannel();
    try {
      Session liveUnbound = makeSession(101, ACCOUNT_A, "Alice", liveChannel);
      List<Packet> rawEmptyLic = dispatch(
          liveUnbound, P12ProgressionMiscService.OP_REQUEST_LICENSES, EMPTY);
      check(rawEmptyLic.isEmpty(), "live 0xA84E without 3B envelope must suppress unresolved reply");
    } finally {
      liveChannel.finishAndReleaseAll();
    }
    assertZeroFakeCounters("empty and quest rejections");
  }

  private void verifySwapAndSortSelectSlots() throws Exception {
    EmbeddedChannel live = new EmbeddedChannel();
    try {
      Session preChar = makeSession(0, ACCOUNT_A, "Alice", live);
      check(preChar.characterId() <= 0, "pre-character session must have characterId <= 0");

      // Valid swap slot 0 (Zephyr) <-> slot 2 (Blaze) via native 3B envelope
      byte[] swapPayload = new PacketWriter().u32(0).u32(2).toByteArray();
      byte[] swapNative = wrapNative(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, swapPayload);
      List<Packet> swapReply = dispatch(preChar, P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, swapNative);
      check(swapReply.size() == 1, "swap must emit 1 reply");
      List<String> afterSwap = decodeSelectSlotNames(swapReply.getFirst().body());
      check(List.of("Blaze@0", "Zephyr@2", "Aegis@4").equals(afterSwap),
          "unexpected slots after swap: " + afterSwap);
      check("0".equals(scalar("SELECT slot_index FROM game_character WHERE id=102")), "Blaze moved to 0");
      check("2".equals(scalar("SELECT slot_index FROM game_character WHERE id=101")), "Zephyr moved to 2");

      // Out-of-bounds slot rejected (unexpanded Alice cannot swap into slot 8 or slot 9)
      byte[] oobSwap8 = wrapNative(
          P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
          new PacketWriter().u32(0).u32(8).toByteArray());
      List<Packet> oobReply8 = dispatch(preChar, P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, oobSwap8);
      Map<String, Object> oobDecoded8 = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT),
          oobReply8.getFirst().body());
      check(((Number) oobDecoded8.get("Result")).intValue() == 1,
          "unexpanded account swap into slot 8 must return Result=1");

      byte[] oobSwap = wrapNative(
          P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
          new PacketWriter().u32(0).u32(9).toByteArray());
      List<Packet> oobReply = dispatch(preChar, P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, oobSwap);
      Map<String, Object> oobDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT),
          oobReply.getFirst().body());
      check(((Number) oobDecoded.get("Result")).intValue() == 1, "out-of-bounds swap must return Result=1");

      // Cross-account / empty slots rejected for Bob (Bob only has slot 0; swapping 1 and 2 fails)
      Session bobPreChar = makeSession(0, ACCOUNT_B, "Bob", null);
      List<Packet> bobFail = dispatch(
          bobPreChar,
          P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
          new PacketWriter().u32(1).u32(2).toByteArray());
      Map<String, Object> bobDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT),
          bobFail.getFirst().body());
      check(((Number) bobDecoded.get("Result")).intValue() == 1, "empty-slot swap must return Result=1");

      // Sort Alice's characters by level DESC (Blaze 60 -> 0, Zephyr 45 -> 1, Aegis 30 -> 2)
      byte[] sortNative = wrapNative(
          P12ProgressionMiscService.OP_SORT_SELECT_SLOT,
          new PacketWriter().u32(ActorSelectSlotService.SORT_BY_LEVEL_DESC).toByteArray());
      List<Packet> sortReply = dispatch(preChar, P12ProgressionMiscService.OP_SORT_SELECT_SLOT, sortNative);
      check(sortReply.size() == 1, "sort must emit 1 reply");
      List<String> afterSort = decodeSelectSlotNames(sortReply.getFirst().body());
      check(List.of("Blaze@0", "Zephyr@1", "Aegis@2").equals(afterSort),
          "unexpected slots after sort: " + afterSort);
      check("0".equals(scalar("SELECT slot_index FROM game_character WHERE id=201")),
          "Bob's character slot must remain untouched");
    } finally {
      live.finishAndReleaseAll();
    }
    assertZeroFakeCounters("swap and sort");
  }

  private void verifyReadOnlyQueryRoutes() throws Exception {
    Session alice = makeSession(101, ACCOUNT_A, "Alice", null);
    Session spoofed = makeSession(101, ACCOUNT_B, "Bob", null);

    // 0xA84E RequestLicenses matches StageLicenseCodec.licenses byte-for-byte
    List<Packet> licReply = dispatch(alice, P12ProgressionMiscService.OP_REQUEST_LICENSES, EMPTY);
    check(licReply.size() == 1, "0xA84E must emit 1 reply");
    List<StageLicenseDao.License> expectedLicenses = List.of(
        new StageLicenseDao.License("Ep01_Stage01", "HARD", 2, 1001L, 0),
        new StageLicenseDao.License("Ep01_Stage02", "NORMAL", 1, 1002L, 0));
    byte[] expectedBytes = StageLicenseCodec.licenses(expectedLicenses);
    check(Arrays.equals(expectedBytes, licReply.getFirst().body()),
        "0xA84E wire bytes must match StageLicenseCodec.licenses");

    // 0x4009 OldSkillsAndQuickSlots
    byte[] tab0 = new PacketWriter().u32(0).toByteArray();
    List<Packet> oldSkillsReply = dispatch(
        alice, P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS, tab0);
    check(oldSkillsReply.size() == 1, "0x4009 must emit 1 reply");
    verifyOldSkillsWire(oldSkillsReply.getFirst().body());
    // Cross-account rejected
    List<Packet> spoofOldSkills = dispatch(
        spoofed, P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS, tab0);
    Map<String, Object> spoofDecoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS),
        spoofOldSkills.getFirst().body());
    check(((Number) spoofDecoded.get("Result")).intValue() == 1, "cross-account 0x4009 must be rejected");

    // 0x837F RecommandSkills: Alice is WARRIOR Lv.45 -> War_Basic (Lv.1), War_Mid (Lv.20), NOT War_High (Lv.70)
    List<Packet> recReply = dispatch(
        alice, P12ProgressionMiscService.OP_RECOMMAND_SKILLS, new PacketWriter().u32(1).toByteArray());
    check(recReply.size() == 1, "0x837F must emit 1 reply");
    List<String> recSkills = decodeStringArrayReply(recReply.getFirst().body(), "RecommandSkillList");
    check(List.of("War_Basic", "War_Mid").equals(recSkills),
        "unexpected recommended skills: " + recSkills);
    // Wrong classType rejected
    List<Packet> badClass = dispatch(
        alice, P12ProgressionMiscService.OP_RECOMMAND_SKILLS, new PacketWriter().u32(2).toByteArray());
    Map<String, Object> badClassDecoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12ProgressionMiscService.OP_RECOMMAND_SKILLS),
        badClass.getFirst().body());
    check(((Number) badClassDecoded.get("Result")).intValue() == 1, "mismatched classType must be rejected");
    assertZeroFakeCounters("read-only queries");
  }

  private void verifyDualTabOldSkillsIsolation() throws Exception {
    Session alice = makeSession(101, ACCOUNT_A, "Alice", null);
    var dao = new org.jfzr.data.dao.P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          P12ProgressionMiscService.grantExtendSkillTab(conn, 101, System.currentTimeMillis());
          return null;
        });

    // 切至页签 1，配置独立技能集 B 与快捷栏 B
    dispatch(alice, P12ProgressionMiscService.OP_CHANGE_SKILL_TAB,
        new PacketWriter().u16(1).toByteArray());
    dao.flush();
    dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM character_skill WHERE character_id=101");
            st.execute(
                "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
                    + "(101,'Skill_Arena_Dash',9,'learned',3),"
                    + "(101,'Skill_Arena_Burst',6,'learned',1)");
          }
          return null;
        });

    // 切回页签 0 -> 停留在页签 0 时，0x4009(0) 返回配置 A，0x4009(1) 返回配置 B
    dispatch(alice, P12ProgressionMiscService.OP_CHANGE_SKILL_TAB,
        new PacketWriter().u16(0).toByteArray());
    dao.flush();

    List<Packet> tab0Reply = dispatch(
        alice, P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS,
        new PacketWriter().u32(0).toByteArray());
    check(tab0Reply.size() == 1, "0x4009(tab=0) must emit 1 reply");
    Map<String, Integer> tab0Skills = decodeOldSkillsMap(tab0Reply.getFirst().body(), 2);
    check(tab0Skills.equals(Map.of("Skill_Slash", 5, "Skill_Whirl", 3, "Skill_Passive", 2)),
        "0x4009(tab=0) must return config A, got " + tab0Skills);

    List<Packet> tab1Reply = dispatch(
        alice, P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS,
        new PacketWriter().u32(1).toByteArray());
    check(tab1Reply.size() == 1, "0x4009(tab=1) must emit 1 reply");
    Map<String, Integer> tab1Skills = decodeOldSkillsMap(tab1Reply.getFirst().body(), 2);
    check(tab1Skills.equals(Map.of("Skill_Arena_Burst", 6, "Skill_Arena_Dash", 9)),
        "0x4009(tab=1) must return config B, got " + tab1Skills);
    assertZeroFakeCounters("dual-tab 0x4009 isolation");
  }

  private Map<String, Integer> decodeOldSkillsMap(byte[] body, int expectedSlots) {
    SocialBody r = new SocialBody(new Packet(0, body));
    check(r.number() == 0, "OldSkillsAndQuickSlots Result must be 0");
    check(r.u16() == OpcodeHash.hash16("OldSkills"), "OldSkills tag mismatch");
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "OldSkills array type mismatch");
    int skillCount = r.number();
    Map<String, Integer> skills = new java.util.LinkedHashMap<>();
    for (int i = 0; i < skillCount; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i), "OldSkills item tag mismatch");
      check(r.u16() == ActorQueryRoutesService.SKILL_LEVEL_DATA_TYPE16, "SkillLevelData type mismatch");
      skills.put(r.id(), r.positive());
    }
    check(r.u16() == OpcodeHash.hash16("OldSkillQuickSlots"), "OldSkillQuickSlots tag mismatch");
    check(r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "OldSkillQuickSlots map type mismatch");
    int slotCount = r.number();
    check(slotCount == expectedSlots, "expected " + expectedSlots + " quick slots, got " + slotCount);
    for (int i = 0; i < slotCount; i++) {
      check(r.positive() > 0, "quick slot key must be positive");
      r.id();
    }
    r.done();
    return skills;
  }

  private void verifyPracticeAndCombatRoutes() throws Exception {
    Session alice = makeSession(101, ACCOUNT_A, "Alice", null);
    bindCombatPlayer(alice);

    // Non-practice stage rejects SummonPracticeNpc
    alice.currentStage("Ep01_Stage01");
    alice.villageEntry(false);
    byte[] summonDummy = RoleListBuilder.wstr("Dummy_Training01");
    List<Packet> rejectedSummon = dispatch(
        alice, P12ProgressionMiscService.OP_SUMMON_PRACTICE_NPC, summonDummy);
    Map<String, Object> rejDec = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SUMMON_PRACTICE_NPC),
        rejectedSummon.getFirst().body());
    check(((Number) rejDec.get("Result")).intValue() == 1, "non-practice stage must reject summon");

    // Practice stage allows summon up to cap and unsummon clears
    alice.currentStage("RgEvent_Training02");
    List<Packet> okSummon = dispatch(
        alice, P12ProgressionMiscService.OP_SUMMON_PRACTICE_NPC, summonDummy);
    Map<String, Object> okDec = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SUMMON_PRACTICE_NPC),
        okSummon.getFirst().body());
    check(((Number) okDec.get("Result")).intValue() == 0, "practice stage summon must return Result=0");
    check(ActorPracticeAndCombatService.activePracticeNpcCount(alice.stageRoom()) == 1,
        "practice dummy count must be 1");
    dispatch(alice, P12ProgressionMiscService.OP_UNSUMMON_PRACTICE_NPC,
        new PacketWriter().u32(0).toByteArray());
    check(ActorPracticeAndCombatService.activePracticeNpcCount(alice.stageRoom()) == 0,
        "practice dummy count must be 0 after unsummon all");

    // ChangeOverCritical (0x315E) & ChangeSicknessRatio (0x8A7B)
    dispatch(alice, P12ProgressionMiscService.OP_CHANGE_OVER_CRITICAL,
        new PacketWriter().u8(1).toByteArray());
    check(ActorPracticeAndCombatService.currentCombatFlags(alice.stageRoom()).overCritical,
        "overCritical flag must be updated");
    dispatch(alice, P12ProgressionMiscService.OP_CHANGE_SICKNESS_RATIO,
        new PacketWriter().f32(0.75f).toByteArray());
    check(Math.abs(ActorPracticeAndCombatService.currentCombatFlags(alice.stageRoom()).sicknessRatio - 0.75f) < 1e-6f,
        "sicknessRatio must be 0.75f");
    // Out-of-bounds sickness ratio (1.5f) rejected without mutating state
    dispatch(alice, P12ProgressionMiscService.OP_CHANGE_SICKNESS_RATIO,
        new PacketWriter().f32(1.5f).toByteArray());
    check(Math.abs(ActorPracticeAndCombatService.currentCombatFlags(alice.stageRoom()).sicknessRatio - 0.75f) < 1e-6f,
        "out-of-bounds sicknessRatio must not overwrite state");

    // UpdateChainByStageClear (0x7A82): uncleared stage rejected, cleared stage accepted
    alice.currentStage("Ep99_Uncleared");
    dispatch(alice, P12ProgressionMiscService.OP_UPDATE_CHAIN_BY_STAGE_CLEAR,
        new PacketWriter().u32(3).toByteArray());
    check(ActorPracticeAndCombatService.currentCombatFlags(alice.stageRoom()).stageClearChain == 0,
        "uncleared stage must not update chain");
    alice.currentStage("Ep01_Stage01");
    dispatch(alice, P12ProgressionMiscService.OP_UPDATE_CHAIN_BY_STAGE_CLEAR,
        new PacketWriter().u32(3).toByteArray());
    check(ActorPracticeAndCombatService.currentCombatFlags(alice.stageRoom()).stageClearChain == 3,
        "cleared stage must update chain to 3");
    assertZeroFakeCounters("practice and combat routes");
  }

  private void bindCombatPlayer(Session session) throws Exception {
    var field = session.stageRoom().combat().getClass().getDeclaredField("playerSerial");
    field.setAccessible(true);
    field.setInt(session.stageRoom().combat(), session.playerSerial());
  }

  private List<String> decodeSelectSlotNames(byte[] body) {
    SocialBody r = new SocialBody(new Packet(0, body));
    check(r.number() == 0, "SelectSlotList reply Result must be 0");
    check(r.u16() == OpcodeHash.hash16("SelectSlotList"), "SelectSlotList tag mismatch");
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "SelectSlotList array type mismatch");
    int count = r.number();
    List<String> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i), "SelectSlot item tag mismatch");
      check(r.u16() == ActorSelectSlotService.SELECT_SLOT_INFO_TYPE16, "SelectSlot item type mismatch");
      int slot = r.number();
      r.oid();
      String name = r.id();
      out.add(name + "@" + slot);
    }
    r.done();
    return out;
  }

  private void verifyOldSkillsWire(byte[] body) {
    SocialBody r = new SocialBody(new Packet(0, body));
    check(r.number() == 0, "OldSkillsAndQuickSlots Result must be 0");
    check(r.u16() == OpcodeHash.hash16("OldSkills"), "OldSkills tag mismatch");
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "OldSkills array type mismatch");
    int skillCount = r.number();
    check(skillCount == 3, "expected 3 old skills, got " + skillCount);
    for (int i = 0; i < skillCount; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i), "OldSkills item tag mismatch");
      check(r.u16() == ActorQueryRoutesService.SKILL_LEVEL_DATA_TYPE16, "SkillLevelData type mismatch");
      r.id();
      check(r.positive() > 0, "skill level must be positive");
    }
    check(r.u16() == OpcodeHash.hash16("OldSkillQuickSlots"), "OldSkillQuickSlots tag mismatch");
    check(r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "OldSkillQuickSlots map type mismatch");
    int slotCount = r.number();
    check(slotCount == 2, "expected 2 quick slots, got " + slotCount);
    for (int i = 0; i < slotCount; i++) {
      check(r.positive() > 0, "quick slot key must be positive");
      r.id();
    }
    r.done();
  }

  private List<String> decodeStringArrayReply(byte[] body, String fieldName) {
    SocialBody r = new SocialBody(new Packet(0, body));
    check(r.number() == 0, fieldName + " Result must be 0");
    check(r.u16() == OpcodeHash.hash16(fieldName), fieldName + " tag mismatch");
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, fieldName + " array type mismatch");
    int count = r.number();
    List<String> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(r.id());
    }
    r.done();
    return out;
  }

  private static byte[] wrapNative(int opcode, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    framed[payload.length] = 0;
    int checksum = computeNativeChecksum(opcode, framed);
    framed[payload.length + 1] = (byte) ((checksum >>> 8) & 0xFF);
    framed[payload.length + 2] = (byte) (checksum & 0xFF);
    return framed;
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = crcStep(table, crcStep(table, crcStep(table, crcStep(table,
        crcStep(table, crcStep(table, 0, total), total >>> 8), stream), stream >>> 8), opcode),
        opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = crcStep(table, value, body[i]);
    }
    return value;
  }

  private static int crcStep(int[] table, int value, int input) {
    return ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ (input & 0xFF)];
  }

  private static GameContext openTestContext(ServerConfig config, Database database) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, database);
  }

  private static void bootstrapGatewayTables(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(9001,'Alice'),(9002,'Bob')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
              + "(101,9001,0,'Zephyr',1,45),"
              + "(102,9001,2,'Blaze',2,60),"
              + "(103,9001,4,'Aegis',1,30),"
              + "(201,9002,0,'OtherHero',1,50)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(ClassType, Id, DefaultStage) VALUES ('1','WARRIOR','FixtureStage')");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT, DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village','FixtureVillage')");
      st.execute("CREATE TABLE IF NOT EXISTS class_skill(class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    }
  }

  private List<Packet> drainOutbound(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int offset = 0;
          while (offset < raw.length) {
            var verdict = FrameCodec.validate(raw, offset, raw.length - offset);
            check(verdict.ok(), "valid outbound gateway frame");
            int end = offset + verdict.header().totalLength();
            byte[] body = Arrays.copyOfRange(raw, offset + FrameCodec.HEADER_LEN, end);
            packets.add(new Packet(verdict.header().opcode(), body));
            offset = end;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private String scalarOn(Database targetDb, String sql) throws Exception {
    try (Connection conn = targetDb.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private void verifyGatewayPreCharacterSelectSlots() throws Exception {
    Path gwDir = Files.createTempDirectory("jfzr-actor-gw-reg-");
    Path gwDbPath = gwDir.resolve("actor-gw.db");
    System.setProperty("jfzr.db.path", gwDbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database gwDb = new Database(gwDbPath.toString(), config.soloBalance())) {
      bootstrapGatewayTables(gwDb);
      try (GameContext ctx = openTestContext(config, gwDb)) {
        GameHandler handler = new GameHandler(ctx);
        EmbeddedChannel authCh = new EmbeddedChannel();
        EmbeddedChannel unauthCh = new EmbeddedChannel();
        try {
          Session preChar = new Session("gw-pre-char-auth", authCh, Stage.GAME);
          preChar.account("Alice");
          preChar.accountId(ACCOUNT_A);
          preChar.characterId(0);
          ctx.sessions().add(preChar);
          ctx.sessions().claimAccountOwnership(preChar);

          // 1. Authenticated pre-character 0x3E07 swap via GameHandler -> FeatureCommandRouter.binaryRequest
          byte[] swapNative = wrapNative(
              P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
              new PacketWriter().u32(0).u32(2).toByteArray());
          handler.onPacket(preChar, new Packet(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, swapNative));
          List<Packet> swapReplies = drainOutbound(authCh);
          check(swapReplies.size() == 1, "gateway pre-char 0x3E07 must emit 1 reply");
          check(List.of("Blaze@0", "Zephyr@2", "Aegis@4").equals(decodeSelectSlotNames(swapReplies.getFirst().body())),
              "gateway pre-char 0x3E07 SelectSlotList mismatch");
          check("0".equals(scalarOn(gwDb, "SELECT slot_index FROM game_character WHERE id=102")),
              "gateway 0x3E07 persisted Blaze at slot 0");
          check("2".equals(scalarOn(gwDb, "SELECT slot_index FROM game_character WHERE id=101")),
              "gateway 0x3E07 persisted Zephyr at slot 2");

          // 2. Authenticated pre-character 0xE411 sort via GameHandler -> FeatureCommandRouter.binaryRequest
          byte[] sortNative = wrapNative(
              P12ProgressionMiscService.OP_SORT_SELECT_SLOT,
              new PacketWriter().u32(ActorSelectSlotService.SORT_BY_LEVEL_DESC).toByteArray());
          handler.onPacket(preChar, new Packet(P12ProgressionMiscService.OP_SORT_SELECT_SLOT, sortNative));
          List<Packet> sortReplies = drainOutbound(authCh);
          check(sortReplies.size() == 1, "gateway pre-char 0xE411 must emit 1 reply");
          check(List.of("Blaze@0", "Zephyr@1", "Aegis@2").equals(decodeSelectSlotNames(sortReplies.getFirst().body())),
              "gateway pre-char 0xE411 SelectSlotList mismatch");
          check("1".equals(scalarOn(gwDb, "SELECT slot_index FROM game_character WHERE id=101")),
              "gateway 0xE411 persisted Zephyr at slot 1");
          check("2".equals(scalarOn(gwDb, "SELECT slot_index FROM game_character WHERE id=103")),
              "gateway 0xE411 persisted Aegis at slot 2");

          // 3. Non-whitelisted binary opcode remains blocked pre-character by GameHandler.dispatchTarget
          handler.onPacket(preChar, new Packet(
              P12ProgressionMiscService.OP_OLD_SKILLS_AND_QUICK_SLOTS,
              new PacketWriter().u32(0).toByteArray()));
          check(drainOutbound(authCh).isEmpty(), "non-whitelisted binary opcode must remain blocked pre-character");

          // 4. Unauthenticated pre-character (accountId == 0, characterId == 0) blocked by FeatureCommandRouter.binaryRequest
          String slotsBeforeUnauth = scalarOn(gwDb,
              "SELECT group_concat(slot_index, ',') FROM (SELECT slot_index FROM game_character WHERE account_id=9001 ORDER BY id)");
          check("1,0,2".equals(slotsBeforeUnauth), "unexpected pre-unauth slot snapshot: " + slotsBeforeUnauth);
          Session unauth = new Session("gw-pre-char-unauth", unauthCh, Stage.GAME);
          unauth.account("Alice");
          unauth.accountId(0L);
          unauth.characterId(0);
          ctx.sessions().add(unauth);
          ctx.sessions().claimAccountOwnership(unauth);
          handler.onPacket(unauth, new Packet(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT, swapNative));
          handler.onPacket(unauth, new Packet(P12ProgressionMiscService.OP_SORT_SELECT_SLOT, sortNative));
          check(drainOutbound(unauthCh).isEmpty(), "unauthenticated pre-char 0x3E07/0xE411 must emit 0 frames");
          check(slotsBeforeUnauth.equals(scalarOn(gwDb,
              "SELECT group_concat(slot_index, ',') FROM (SELECT slot_index FROM game_character WHERE account_id=9001 ORDER BY id)")),
              "unauthenticated pre-char 0x3E07/0xE411 must not mutate DB");
        } finally {
          authCh.finishAndReleaseAll();
          unauthCh.finishAndReleaseAll();
          P12WaveRouter.shutdownBatchEngine(gwDb);
        }
      }
    } finally {
      Files.deleteIfExists(gwDbPath);
      Files.deleteIfExists(Path.of(gwDbPath + "-wal"));
      Files.deleteIfExists(Path.of(gwDbPath + "-shm"));
      Files.deleteIfExists(gwDir);
    }
  }

  private void verifyExpandedSelectSlots() throws Exception {
    long expandedAccountId = 9003L;
    String expandedLogin = "ExpandedHero";
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(9003,'ExpandedHero')");
      for (int slot = 0; slot < 9; slot++) {
        int id = 301 + slot;
        int level = 10 + slot * 5;
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES("
                + id + ",9003," + slot + ",'ExpChar" + slot + "',1," + level + ")");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement("
              + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, "
              + "quantity INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, product_key))");
      // Grant +2 extra slots -> total 10 slots (0..9)
      st.execute(
          "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity) "
              + "VALUES(301, 'premium_player_slot', 2)");
    }

    var stateDao = new org.jfzr.data.dao.P12WaveStateDao(db, null);

    // 1. Unexpanded Alice (max 8 slots) cannot swap into slot 8
    Session alicePreChar = makeSession(0, ACCOUNT_A, "Alice", null);
    boolean unexpandedRejected = false;
    try {
      ActorSelectSlotService.swap(
          stateDao,
          alicePreChar,
          new Packet(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
              new PacketWriter().u32(0).u32(8).toByteArray()),
          new java.util.LinkedHashMap<>());
    } catch (org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException expected) {
      unexpandedRejected = true;
    }
    check(unexpandedRejected, "unexpanded account swap into slot 8 must be rejected");

    Session preChar = makeSession(0, expandedAccountId, expandedLogin, null);
    // 2. Swapping into purchased expanded slot 9 succeeds (slot 8 <-> slot 9)
    Map<String, Object> swapOverrides = new java.util.LinkedHashMap<>();
    ActorSelectSlotService.swap(
        stateDao,
        preChar,
        new Packet(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
            new PacketWriter().u32(8).u32(9).toByteArray()),
        swapOverrides);
    check(Integer.valueOf(0).equals(swapOverrides.get("Result")),
        "expanded swap 8<->9 must succeed with Result=0");
    check("9".equals(scalar("SELECT slot_index FROM game_character WHERE id=309")),
        "DB must persist ExpChar8 at slot 9");

    // 3. Swapping into unpurchased slot 10 or global OOB slot 16 is rejected
    for (int forbiddenSlot : new int[] {10, CharacterDao.MAX_TOTAL_ROLE_SLOTS}) {
      boolean rejected = false;
      try {
        ActorSelectSlotService.swap(
            stateDao,
            preChar,
            new Packet(P12ProgressionMiscService.OP_SWAP_SELECT_SLOT,
                new PacketWriter().u32(0).u32(forbiddenSlot).toByteArray()),
            new java.util.LinkedHashMap<>());
      } catch (org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "swap into slot " + forbiddenSlot + " beyond entitlement must be rejected");
    }

    // 4. Sorting 9 active characters by level DESC succeeds and places lowest-level char at slot 8
    Map<String, Object> sortOverrides = new java.util.LinkedHashMap<>();
    ActorSelectSlotService.sort(
        stateDao,
        preChar,
        new Packet(P12ProgressionMiscService.OP_SORT_SELECT_SLOT,
            new PacketWriter().u32(ActorSelectSlotService.SORT_BY_LEVEL_DESC).toByteArray()),
        sortOverrides);
    check(Integer.valueOf(0).equals(sortOverrides.get("Result")),
        "expanded sort must succeed with Result=0");
    check("0".equals(scalar("SELECT slot_index FROM game_character WHERE id=309")),
        "highest level char moved to slot 0");
    check("8".equals(scalar("SELECT slot_index FROM game_character WHERE id=301")),
        "lowest level char moved to expanded slot 8");

    // 5. Selecting character in expanded slot 8 via Session.selectCharacter succeeds
    CharacterDao charDao = new CharacterDao(db);
    CharacterDao.Character slot8Char = charDao.findByLoginAndName(expandedLogin, "ExpChar0");
    check(slot8Char != null && slot8Char.slot() == 8, "ExpChar0 must be loaded at slot 8");
    Session selectSession = makeSession(0, expandedAccountId, expandedLogin, null);
    selectSession.selectCharacter(slot8Char);
    check(selectSession.characterId() == slot8Char.id(),
        "Session.selectCharacter must bind expanded slot 8 character");
    assertZeroFakeCounters("expanded select slots");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-actor-misc-reg-");
    Path dbPath = tempDir.resolve("actor-misc.db");
    Database database = new Database(dbPath.toString());
    try {
      ActorMiscRoutesRegression test = new ActorMiscRoutesRegression(database);
      test.verifyEmptyAndQuestRejections();
      test.verifySwapAndSortSelectSlots();
      test.verifyReadOnlyQueryRoutes();
      test.verifyDualTabOldSkillsIsolation();
      test.verifyPracticeAndCombatRoutes();
      test.verifyGatewayPreCharacterSelectSlots();
      test.verifyExpandedSelectSlots();
      System.out.println("{\"actorMiscRoutesAssertions\":" + test.checks.get() + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      database.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
