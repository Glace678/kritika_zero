/* 【模块职责】回归验证 0xB95D 能力装配账本的解锁校验、分槽位持久化、回滚与原生信封路径。
 * 【上游入口与下游输出】在隔离临时 SQLite 库调用 P12WaveRouter 派发 0x3BAC/0xB95D 并解码 0xACDA 回包。
 * 【线程模型与不变量】单测独立临时库与批引擎，结束后清理临时文件；绝不访问已有角色库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.progression.social.AbilityLedger.EquippedAbility;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AbilityEquipLedgerRegression {
  private static final long FIRST_ACCOUNT = 4294967353L;
  private static final long SECOND_ACCOUNT = 4294967371L;
  private static final int OP_UPGRADE = P12ProgressionMiscService.OP_UPGRADE_ABILITY;
  private static final int OP_EQUIP = P12ProgressionMiscService.OP_EQUIP_ABILITIES;
  private static final int S2C_EQUIP = 0xACDA;
  private static final int EQUIP_ARRAY_TAG = OpcodeHash.hash16("EquipAbilityInfos");
  private static final String EFFECT_A = "DoubleSlash_Increase_Skill_Damage";
  private static final String EFFECT_B = "Whirlwind_Cooldown_Reduction";
  private static final String EFFECT_C = "Meteor_Crit_Chance";
  private static final String EFFECT_D = "Gale_Attack_Speed";
  private static final String EFFECT_LOCKED = "Locked_Unowned_Ability";
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final Session alice = actor(101, FIRST_ACCOUNT, "Alice");

  private AbilityEquipLedgerRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO account(id,login) VALUES(4294967353,'Alice'),(4294967371,'Bob')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
              + "(101,4294967353,0,'Wind',47),(102,4294967371,0,'Snow',33),"
              + "(103,4294967353,1,'Gale',50)");
    }
    dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("ability-equip-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 800);
    return session;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private String scalar(String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery(sql)) {
      check(row.next(), "query returned no row: " + sql);
      return row.getString(1);
    }
  }

  private byte[] dispatchEquipRaw(Session session, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, P12WaveRouter.batchEngineFor(db), session, new Packet(OP_EQUIP, body), emitted::add);
    check(handled, "0xB95D route not handled");
    check(emitted.size() == 1, "expected 1 S2C packet for 0xB95D, got " + emitted.size());
    Packet reply = emitted.getFirst();
    check(reply.opcode() == S2C_EQUIP, "expected S2C 0xACDA, got 0x" + Integer.toHexString(reply.opcode()));
    return reply.body();
  }

  private void expectEquipRejected(Session session, byte[] body, String context) {
    byte[] replyBody = dispatchEquipRaw(session, body);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_EQUIP), replyBody);
    check(((Number) decoded.get("Result")).intValue() == 1, context + ": expected Result=1");
    check(((Number) decoded.get("EquipAbilityInfos")).longValue() == 0L, context + ": expected empty array");
  }

  private List<EquippedAbility> expectEquipSuccess(Session session, byte[] body, String context) {
    byte[] replyBody = dispatchEquipRaw(session, body);
    SocialBody reader = new SocialBody(new Packet(S2C_EQUIP, replyBody));
    check(reader.number() == 0, context + ": expected Result=0");
    check(reader.u16() == EQUIP_ARRAY_TAG, context + ": EquipAbilityInfos tag mismatch");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, context + ": array type tag mismatch");
    int count = reader.number();
    List<EquippedAbility> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(index), context + ": item tag mismatch at " + index);
      check(
          reader.u16() == AbilityLedger.EQUIP_ABILITY_INFO_TYPE_TAG,
          context + ": item type tag mismatch at " + index);
      int slotIndex = reader.number();
      String effectId = reader.id();
      int level = reader.number();
      items.add(new EquippedAbility(slotIndex, effectId, level));
    }
    reader.done();
    return items;
  }

  private static byte[] encodeEquipPayload(int[] slots, String[] effects) {
    PacketWriter writer = new PacketWriter().u32(slots.length);
    for (int index = 0; index < slots.length; index++) {
      writer.u32(slots[index]).bytes(RoleListBuilder.wstr(effects[index]));
    }
    return writer.toByteArray();
  }

  private void upgradeAbility(String effectId, int points) {
    dao.upsertProgressionState(101, "ability_points", effectId, points);
    for (int step = 0; step < points; step++) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled = P12WaveRouter.dispatch(
          db, alice, new Packet(OP_UPGRADE, RoleListBuilder.wstr(effectId)), emitted::add);
      check(handled && emitted.size() == 1, "upgrade failed for " + effectId);
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(OP_UPGRADE), emitted.getFirst().body());
      check(((Number) decoded.get("Result")).intValue() == 0, "upgrade rejected for " + effectId);
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = (checksum << 1 ^ polynomial) & 65535;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private void verifyLockedAbilityRejected() throws Exception {
    byte[] req = encodeEquipPayload(new int[] {0}, new String[] {EFFECT_A});
    expectEquipRejected(alice, req, "unlocked prerequisite");
    check(AbilityLedger.loadEquipped(dao, 101).isEmpty(), "expected no equipped slots");
    check(
        "0".equals(scalar(
            "SELECT count(*) FROM p12_progression_state WHERE character_id=101 "
                + "AND (state_key LIKE 'ability\\_equip\\_slot:%' ESCAPE '\\' OR state_key='actor_op_b95d')")),
        "locked equip must not write slot or actor_op_b95d");
  }

  private void verifyUpgradeAndEquip() throws Exception {
    upgradeAbility(EFFECT_A, 2);
    upgradeAbility(EFFECT_B, 1);
    byte[] req = encodeEquipPayload(new int[] {1, 0}, new String[] {EFFECT_B, EFFECT_A});
    List<EquippedAbility> replyItems = expectEquipSuccess(alice, req, "valid two-slot equip");
    List<EquippedAbility> expected = List.of(
        new EquippedAbility(0, EFFECT_A, 2),
        new EquippedAbility(1, EFFECT_B, 1));
    check(expected.equals(replyItems), "reply items mismatch: " + replyItems);
    check(expected.equals(AbilityLedger.loadEquipped(dao, 101)), "loadEquipped mismatch");
    check(
        "0".equals(scalar(
            "SELECT count(*) FROM p12_progression_state WHERE character_id=101 AND state_key='actor_op_b95d'")),
        "actor_op_b95d must remain absent");
  }

  private void verifyReplaceAndUnequip() throws Exception {
    byte[] singleReq = encodeEquipPayload(new int[] {0}, new String[] {EFFECT_B});
    List<EquippedAbility> singleReply = expectEquipSuccess(alice, singleReq, "replace to single slot");
    List<EquippedAbility> expectedSingle = List.of(new EquippedAbility(0, EFFECT_B, 1));
    check(expectedSingle.equals(singleReply), "single slot reply mismatch");
    check(expectedSingle.equals(AbilityLedger.loadEquipped(dao, 101)), "old slot 1 not cleared");
    check(
        "1".equals(scalar(
            "SELECT count(*) FROM p12_progression_state WHERE character_id=101 "
                + "AND state_key LIKE 'ability\\_equip\\_slot:%' ESCAPE '\\'")),
        "expected exactly 1 persisted slot row");

    byte[] clearReq = new PacketWriter().u32(0).toByteArray();
    byte[] clearBody = dispatchEquipRaw(alice, clearReq);
    Map<String, Object> decodedEmpty =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_EQUIP), clearBody);
    check(((Number) decodedEmpty.get("Result")).intValue() == 0, "empty unequip Result=0");
    check(((Number) decodedEmpty.get("EquipAbilityInfos")).longValue() == 0L, "empty unequip array=0");
    check(AbilityLedger.loadEquipped(dao, 101).isEmpty(), "expected empty slots after unequip");
  }

  private void verifyInvalidInputsRejected() {
    byte[] baselineReq = encodeEquipPayload(new int[] {0}, new String[] {EFFECT_A});
    expectEquipSuccess(alice, baselineReq, "seed baseline slot");
    List<EquippedAbility> baseline = List.of(new EquippedAbility(0, EFFECT_A, 2));

    expectEquipRejected(alice, EMPTY, "empty packet");
    byte[] trailing = Arrays.copyOf(baselineReq, baselineReq.length + 1);
    expectEquipRejected(alice, trailing, "trailing byte");
    expectEquipRejected(
        alice,
        encodeEquipPayload(new int[] {0, 0}, new String[] {EFFECT_A, EFFECT_B}),
        "duplicate slotIndex");
    expectEquipRejected(
        alice,
        encodeEquipPayload(new int[] {0, 1}, new String[] {EFFECT_A, EFFECT_A}),
        "duplicate effectId");
    expectEquipRejected(
        alice,
        encodeEquipPayload(new int[] {-1}, new String[] {EFFECT_A}),
        "negative slotIndex");
    expectEquipRejected(
        alice,
        encodeEquipPayload(new int[] {AbilityLedger.MAX_EQUIP_SLOTS}, new String[] {EFFECT_A}),
        "overflow slotIndex");
    expectEquipRejected(
        alice,
        new PacketWriter().u32(AbilityLedger.MAX_EQUIP_SLOTS + 1).toByteArray(),
        "overflow count");
    expectEquipRejected(
        alice,
        encodeEquipPayload(new int[] {0}, new String[] {" "}),
        "blank effectId");

    check(baseline.equals(AbilityLedger.loadEquipped(dao, 101)), "invalid inputs mutated slots");
  }

  private void verifyCrossAccountAndAtomicRollback() {
    List<EquippedAbility> before = AbilityLedger.loadEquipped(dao, 101);
    Session intruder = actor(101, SECOND_ACCOUNT, "Bob");
    expectEquipRejected(
        intruder,
        encodeEquipPayload(new int[] {0}, new String[] {EFFECT_B}),
        "cross-account equip");
    check(before.equals(AbilityLedger.loadEquipped(dao, 101)), "cross-account mutated slots");

    byte[] partialLocked = encodeEquipPayload(new int[] {0, 1}, new String[] {EFFECT_B, EFFECT_LOCKED});
    expectEquipRejected(alice, partialLocked, "partial locked atomic rollback");
    check(before.equals(AbilityLedger.loadEquipped(dao, 101)), "partial locked cleared or mutated slots");
  }

  private void verifyNativeEnvelopePath() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = new Session("native-envelope-101", channel, null);
      online.characterId(101);
      online.accountId(FIRST_ACCOUNT);
      online.account("Alice");
      online.playerSerial(901);

      byte[] rawPayload = encodeEquipPayload(new int[] {2, 0}, new String[] {EFFECT_B, EFFECT_A});
      expectEquipRejected(online, rawPayload, "channel session rejects raw body without envelope");

      byte[] wrapped = wrapNativeEnvelope(OP_EQUIP, rawPayload, 1);
      List<EquippedAbility> replyItems = expectEquipSuccess(online, wrapped, "native envelope equip");
      List<EquippedAbility> expected = List.of(
          new EquippedAbility(0, EFFECT_A, 2),
          new EquippedAbility(2, EFFECT_B, 1));
      check(expected.equals(replyItems), "native envelope reply mismatch");
      check(expected.equals(AbilityLedger.loadEquipped(dao, 101)), "native envelope db mismatch");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void verifyPoolGrantMultiEffectAndProjection() throws Exception {
    Session bob = actor(102, SECOND_ACCOUNT, "Bob");
    int afterFirst = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 102, 3, 5, "maze_clear_1"));
    check(afterFirst == 3, "initial pool grant expected 3, got " + afterFirst);

    int afterDup = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 102, 3, 5, "maze_clear_1"));
    check(afterDup == 3, "duplicate claimKey must be idempotent, got " + afterDup);

    int afterCap = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 102, 10, 5, "maze_clear_2"));
    check(afterCap == 5, "pool grant must respect maxPointsCap=5, got " + afterCap);
    try (Connection conn = db.open()) {
      check(AbilityLedger.loadPoolPoints(conn, 102) == 5, "loadPoolPoints expected 5 after cap");
      check(AbilityLedger.loadPoolPoints(null, 102) == 0, "loadPoolPoints(null) expected 0");
      check(AbilityLedger.loadPoolPoints(conn, 0) == 0, "loadPoolPoints(0) expected 0");
      check(AbilityLedger.loadPoolPoints(conn, -1) == 0, "loadPoolPoints(-1) expected 0");
    }
    try (Connection emptyConn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      check(
          AbilityLedger.loadPoolPoints(emptyConn, 102) == 0,
          "loadPoolPoints without p12_progression_state table expected 0");
    }

    checkUpgradeResult(bob, EFFECT_C, 0, 1, 4);
    checkUpgradeResult(bob, EFFECT_C, 0, 2, 3);
    checkUpgradeResult(bob, EFFECT_D, 0, 1, 2);
    try (Connection conn = db.open()) {
      check(AbilityLedger.loadPoolPoints(conn, 102) == 2, "loadPoolPoints expected 2 after spend");
    }

    int afterSpentCap = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 102, 2, 5, "maze_clear_3"));
    check(afterSpentCap == 2, "cap must include spent levels (2 pool + 3 spent = 5)");

    byte[] equipReq = encodeEquipPayload(new int[] {0, 1}, new String[] {EFFECT_C, EFFECT_D});
    List<EquippedAbility> equipped = expectEquipSuccess(bob, equipReq, "multi-effect pool equip");
    List<EquippedAbility> expected = List.of(
        new EquippedAbility(0, EFFECT_C, 2),
        new EquippedAbility(1, EFFECT_D, 1));
    check(expected.equals(equipped), "multi-effect equip mismatch: " + equipped);

    try (Connection conn = db.open()) {
      List<Map<String, Object>> dynEntries = AbilityLedger.loadEquippedDynamicEntries(conn, 102);
      check(dynEntries.size() == 2, "dynamic equip entries size=2");
      check(Integer.valueOf(0).equals(dynEntries.get(0).get("Key"))
          && Long.valueOf(2L).equals(dynEntries.get(0).get("Value")), "slot 0 dynamic entry");
      check(Integer.valueOf(1).equals(dynEntries.get(1).get("Key"))
          && Long.valueOf(1L).equals(dynEntries.get(1).get("Value")), "slot 1 dynamic entry");
    }
  }

  private void verifyAbilityLevelCapAndCatalog() throws Exception {
    Session bob = actor(102, SECOND_ACCOUNT, "Bob");
    dao.upsertProgressionState(102, "ability:" + EFFECT_D, EFFECT_D,
        AbilityLedger.DEFAULT_MAX_ABILITY_LEVEL);
    int pointsBeforeDefaultCap = dao.loadProgressionLevel(102, AbilityLedger.POINTS_POOL_KEY, -1);
    checkUpgradeRejected(bob, EFFECT_D, "default max level cap");
    check(dao.loadProgressionLevel(102, AbilityLedger.POINTS_POOL_KEY, -1) == pointsBeforeDefaultCap,
        "default cap rejection must not deduct points");
    check(dao.loadProgressionLevel(102, "ability:" + EFFECT_D, -1)
        == AbilityLedger.DEFAULT_MAX_ABILITY_LEVEL, "default cap rejection must not change level");

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE AbilityInfo(Id TEXT PRIMARY KEY, MaxLevel INTEGER)");
      st.execute("INSERT INTO AbilityInfo(Id, MaxLevel) VALUES('" + EFFECT_C + "', 2)");
    }
    int pointsBeforeStaticCap = dao.loadProgressionLevel(102, AbilityLedger.POINTS_POOL_KEY, -1);
    checkUpgradeRejected(bob, EFFECT_C, "static AbilityInfo max level cap");
    check(dao.loadProgressionLevel(102, AbilityLedger.POINTS_POOL_KEY, -1) == pointsBeforeStaticCap,
        "static cap rejection must not deduct points");
    check(dao.loadProgressionLevel(102, "ability:" + EFFECT_C, -1) == 2,
        "static cap rejection must not change level");

    checkUpgradeRejected(bob, "Unknown_Catalog_Effect", "unknown catalog effect");
    check(dao.loadProgressionLevel(102, AbilityLedger.POINTS_POOL_KEY, -1) == pointsBeforeStaticCap,
        "unknown effect rejection must not deduct points");
  }

  private void checkUpgradeResult(
      Session session, String effectId, int expectedResult, int expectedLevel, int expectedPoints) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(OP_UPGRADE, RoleListBuilder.wstr(effectId)), emitted::add);
    check(handled && emitted.size() == 1, "upgrade dispatch failed for " + effectId);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(OP_UPGRADE), emitted.getFirst().body());
    check(((Number) decoded.get("Result")).intValue() == expectedResult, "upgrade Result mismatch");
    check(((Number) decoded.get("Level")).intValue() == expectedLevel, "upgrade Level mismatch");
    check(((Number) decoded.get("AbilityPoint")).intValue() == expectedPoints, "upgrade Points mismatch");
  }

  private void checkUpgradeRejected(Session session, String effectId, String context) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(OP_UPGRADE, RoleListBuilder.wstr(effectId)), emitted::add);
    check(handled && emitted.size() == 1, context + ": dispatch failed");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(OP_UPGRADE), emitted.getFirst().body());
    check(((Number) decoded.get("Result")).intValue() == 1, context + ": expected Result=1");
  }

  private void verifyUpgradeSyncsEquippedSlotAndSoftDelete() throws Exception {
    Session gale = actor(103, FIRST_ACCOUNT, "Alice");
    int granted = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 103, 3, 10, "sync_seed_1"));
    check(granted == 3, "gale pool grant expected 3, got " + granted);
    try (Connection conn = db.open()) {
      check(AbilityLedger.loadPoolPoints(conn, 103) == 3, "gale loadPoolPoints expected 3");
    }

    checkUpgradeResult(gale, EFFECT_A, 0, 1, 2);
    byte[] equipReq = encodeEquipPayload(new int[] {0}, new String[] {EFFECT_A});
    List<EquippedAbility> initialEquipped = expectEquipSuccess(gale, equipReq, "gale initial equip");
    check(
        List.of(new EquippedAbility(0, EFFECT_A, 1)).equals(initialEquipped),
        "gale initial equip expected level 1");

    // Upgrade equipped ability without re-sending 0xB95D: slot row and loadEquipped must sync to 2.
    checkUpgradeResult(gale, EFFECT_A, 0, 2, 1);
    check(
        List.of(new EquippedAbility(0, EFFECT_A, 2)).equals(AbilityLedger.loadEquipped(dao, 103)),
        "upgrade must sync loadEquipped level to 2 without re-equip");
    check(
        "2".equals(scalar(
            "SELECT level_value FROM p12_progression_state "
                + "WHERE character_id=103 AND state_key='ability_equip_slot:0'")),
        "upgrade must update ability_equip_slot:0.level_value to 2 in DB");
    try (Connection conn = db.open()) {
      check(AbilityLedger.loadPoolPoints(conn, 103) == 1, "gale loadPoolPoints expected 1");
    }

    // Historical stale slot row: ability:<effectId>=3 while ability_equip_slot:0=1; plus dirty <=0 slot.
    dao.upsertProgressionState(103, "ability:" + EFFECT_A, EFFECT_A, 3);
    dao.upsertProgressionState(103, "ability_equip_slot:0", EFFECT_A, 1);
    dao.upsertProgressionState(103, "ability_equip_slot:1", EFFECT_LOCKED, 0);
    check(
        List.of(new EquippedAbility(0, EFFECT_A, 3)).equals(AbilityLedger.loadEquipped(dao, 103)),
        "readEquippedSlots must prefer authoritative ability:<effectId> level 3 and filter <=0");

    // Soft-deleted character must be rejected on both 0x3BAC and 0xB95D with zero DB mutations.
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=103");
    }
    List<EquippedAbility> slotsBeforeDelete = AbilityLedger.loadEquipped(dao, 103);
    int levelBeforeDelete = dao.loadProgressionLevel(103, "ability:" + EFFECT_A, -1);
    int pointsBeforeDelete;
    try (Connection conn = db.open()) {
      pointsBeforeDelete = AbilityLedger.loadPoolPoints(conn, 103);
    }
    checkUpgradeRejected(gale, EFFECT_A, "soft-deleted character 0x3BAC");
    expectEquipRejected(
        gale,
        new PacketWriter().u32(0).toByteArray(),
        "soft-deleted character 0xB95D");
    try (Connection conn = db.open()) {
      check(
          AbilityLedger.loadPoolPoints(conn, 103) == pointsBeforeDelete,
          "soft-deleted 0x3BAC must not mutate points");
    }
    check(
        dao.loadProgressionLevel(103, "ability:" + EFFECT_A, -1) == levelBeforeDelete,
        "soft-deleted 0x3BAC must not mutate ability level");
    check(
        slotsBeforeDelete.equals(AbilityLedger.loadEquipped(dao, 103)),
        "soft-deleted 0xB95D must not mutate equipped slots");
  }

  private void run() throws Exception {
    verifyLockedAbilityRejected();
    verifyUpgradeAndEquip();
    verifyReplaceAndUnequip();
    verifyInvalidInputsRejected();
    verifyCrossAccountAndAtomicRollback();
    verifyNativeEnvelopePath();
    verifyPoolGrantMultiEffectAndProjection();
    verifyUpgradeSyncsEquippedSlotAndSoftDelete();
    verifyAbilityLevelCapAndCatalog();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "batch engine reported SQL errors");
    check("ok".equals(scalar("PRAGMA quick_check")), "SQLite quick_check failed");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path temporary = Files.createTempDirectory("ability-equip-ledger-");
    Path dbPath = temporary.resolve("synthetic.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new AbilityEquipLedgerRegression(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(temporary);
    }
  }
}
