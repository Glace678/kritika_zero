/* 【模块职责】回归验证 0xB95D 能力装配账本的解锁校验、分槽位持久化、回滚与原生信封路径。
 * 【上游入口与下游输出】在隔离临时 SQLite 库调用 P12WaveRouter 派发 0x3BAC/0xB95D 并解码 0xACDA 回包。
 * 【线程模型与不变量】单测独立临时库与批引擎，结束后清理临时文件；绝不访问已有角色库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l025.L025ParallelMazeRuntime;
import org.jfzr.expansion.l025.L025ParallelMazeStore;
import org.jfzr.game.GameContext;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.progression.social.AbilityLedger.EquippedAbility;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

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
  private final Path dbPath;
  private final P12WaveStateDao dao;
  private final Session alice = actor(101, FIRST_ACCOUNT, "Alice");

  private AbilityEquipLedgerRegression(Database db, Path dbPath) throws Exception {
    this.db = db;
    this.dbPath = dbPath;
    db.applySchema();
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO account(id,login) VALUES(4294967353,'Alice'),(4294967371,'Bob')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
              + "(101,4294967353,0,'Wind',47),(102,4294967371,0,'Snow',33),"
              + "(103,4294967353,1,'Gale',50),(104,4294967353,2,'MazeE2E',70)");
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

  @SuppressWarnings("unchecked")
  private void verifyMazeSettlementToRoleSaveProjectionEndToEnd() throws Exception {
    Session mazeHero = actor(104, FIRST_ACCOUNT, "Alice");
    P12WaveRouter.flushBatchEngine(db);

    StageReferences.Maze maze = buildSampleMazeForEndToEnd();
    ParallelMazeRules.Route route = buildSampleRouteForEndToEnd(maze);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    long startNs = 1_000_000_000L;
    long clearNs = startNs + 60_000_000_000L;
    runtime.bindRoute("e2e-maze-run-1", route, startNs);
    runtime.advanceSector("e2e-maze-run-1", 100, new SplittableRandom(17L));

    try (Connection conn = db.open()) {
      L025ParallelMazeRuntime.SettlementResult first =
          runtime.settleRunAtomic(conn, 104, "e2e-maze-run-1", true, clearNs);
      check(!first.duplicateReplay() && first.abilityPointGranted() == 50, "e2e maze grant=50");
      check(AbilityLedger.loadPoolPoints(conn, 104) == 50, "e2e loadPoolPoints expected 50");

      L025ParallelMazeRuntime.SettlementResult replay =
          runtime.settleRunAtomic(conn, 104, "e2e-maze-run-1", true, clearNs);
      check(replay.duplicateReplay() && replay.abilityPointGranted() == 0, "e2e replay idempotent");
      check(AbilityLedger.loadPoolPoints(conn, 104) == 50, "e2e replay must not add pool points");

      runtime.bindRoute("e2e-maze-run-rollback", route, startNs);
      runtime.advanceSector("e2e-maze-run-rollback", 100, new SplittableRandom(19L));
      conn.setAutoCommit(false);
      try {
        L025ParallelMazeRuntime.SettlementResult pending =
            runtime.settleRunAtomic(conn, 104, "e2e-maze-run-rollback", true, clearNs);
        check(pending.abilityPointGranted() == 50, "e2e rollback grant=50 inside txn");
        check(AbilityLedger.loadPoolPoints(conn, 104) == 100, "e2e uncommitted pool expected 100");
      } finally {
        conn.rollback();
        conn.setAutoCommit(true);
      }
      check(AbilityLedger.loadPoolPoints(conn, 104) == 50, "e2e rollback must restore pool=50");
      check(
          L025ParallelMazeStore.findRunSettlement(conn, 104, "e2e-maze-run-rollback") == null,
          "e2e rollback must remove settlement row");
    }

    // 使用平行迷宫发放的能力点经 0x3BAC 升级并经 0xB95D 装配
    checkUpgradeResult(mazeHero, EFFECT_A, 0, 1, 49);
    checkUpgradeResult(mazeHero, EFFECT_A, 0, 2, 48);
    checkUpgradeResult(mazeHero, EFFECT_B, 0, 1, 47);
    byte[] equipReq = encodeEquipPayload(new int[] {3, 0}, new String[] {EFFECT_B, EFFECT_A});
    List<EquippedAbility> equipped = expectEquipSuccess(mazeHero, equipReq, "e2e maze equip");
    check(
        List.of(new EquippedAbility(0, EFFECT_A, 2), new EquippedAbility(3, EFFECT_B, 1))
            .equals(equipped),
        "e2e equipped slots mismatch: " + equipped);
    P12WaveRouter.flushBatchEngine(db);

    // 经 RoleSaveProjection 生成登录动态快照并走 RoleDynamicNativeCodec 编解码往返
    seedMinimalProjectionTables(db, 104);
    Map<String, Object> dynamic = invokeRoleSaveProjectionDynamic(dbPath, 104);
    List<Map<String, Object>> projectedEquip =
        (List<Map<String, Object>>) dynamic.get("EquipAbilities");
    check(projectedEquip != null && projectedEquip.size() == 2, "projected EquipAbilities size=2");
    check(
        ((Number) projectedEquip.get(0).get("Key")).intValue() == 0
            && ((Number) projectedEquip.get(0).get("Value")).longValue() == 2L,
        "projected slot 0 mismatch: " + projectedEquip.get(0));
    check(
        ((Number) projectedEquip.get(1).get("Key")).intValue() == 3
            && ((Number) projectedEquip.get(1).get("Value")).longValue() == 1L,
        "projected slot 3 mismatch: " + projectedEquip.get(1));
    List<Map<String, Object>> projectedMaze =
        (List<Map<String, Object>>) dynamic.get("ParallelMazeInfos");
    check(projectedMaze != null && projectedMaze.size() == 1, "projected ParallelMazeInfos size=1");

    Map<String, Object> packetMap = new LinkedHashMap<>();
    packetMap.put("AccountId", "Alice");
    packetMap.put("PlayerId", "MazeE2E");
    packetMap.put("DynamicInfo", dynamic);
    byte[] encoded = RoleDynamicNativeCodec.encode(packetMap);
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(encoded);
    Map<String, Object> decodedDynamic = (Map<String, Object>) decoded.values().get("DynamicInfo");
    List<Map<String, Object>> decodedEquip =
        (List<Map<String, Object>>) decodedDynamic.get("EquipAbilities");
    check(decodedEquip != null && decodedEquip.size() == 2, "wire EquipAbilities size=2");
    check(
        ((Number) decodedEquip.get(0).get("Key")).intValue() == 0
            && ((Number) decodedEquip.get(0).get("Value")).longValue() == 2L,
        "wire slot 0 mismatch: " + decodedEquip.get(0));
    check(
        ((Number) decodedEquip.get(1).get("Key")).intValue() == 3
            && ((Number) decodedEquip.get(1).get("Value")).longValue() == 1L,
        "wire slot 3 mismatch: " + decodedEquip.get(1));

    // 无 p12_progression_state / l025 表时 RoleSaveProjection 不抛异常且 EquipAbilities 为空列表
    verifyRoleSaveProjectionWithoutProgressionTables();
  }

  @SuppressWarnings("unchecked")
  private void verifyRoleSaveProjectionWithoutProgressionTables() throws Exception {
    Path emptyDir = Files.createTempDirectory("ability-empty-proj-");
    Path emptyDbPath = emptyDir.resolve("empty-proj.db");
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      emptyDb.applySchema();
      try (Connection conn = emptyDb.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login) VALUES(4294967353,'Alice')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level) "
                + "VALUES(105,4294967353,0,'FreshHero',50)");
      }
      seedMinimalProjectionTables(emptyDb, 105);
      Map<String, Object> dynamic = invokeRoleSaveProjectionDynamic(emptyDbPath, 105);
      List<Map<String, Object>> equip = (List<Map<String, Object>>) dynamic.get("EquipAbilities");
      check(equip != null && equip.isEmpty(), "empty db EquipAbilities must be empty list");
      try (Connection conn = emptyDb.open()) {
        check(
            !TradeModels.tableExists(conn, "l025_parallel_maze_progress")
                && !TradeModels.tableExists(conn, "l025_nightmare_progress"),
            "RoleSaveProjection must not create l025 tables on read-only path");
      }
    } finally {
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(Path.of(emptyDbPath + "-wal"));
      Files.deleteIfExists(Path.of(emptyDbPath + "-shm"));
      Files.deleteIfExists(emptyDir);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> invokeRoleSaveProjectionDynamic(Path targetDbPath, int characterId)
      throws Exception {
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database projDb = new Database(targetDbPath.toString());
        GameContext ctx = ctor.newInstance(config, projDb)) {
      try {
        RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
        var savesField = RoleBusinessFrames.class.getDeclaredField("saves");
        savesField.setAccessible(true);
        Object saves = savesField.get(frames);
        Method dynamicValues =
            saves.getClass().getDeclaredMethod(
                "dynamicValues",
                Connection.class,
                CharacterDao.Character.class,
                String.class,
                Map.class,
                Map.class,
                VipEffectsDao.Active.class);
        dynamicValues.setAccessible(true);
        CharacterDao.Character ch =
            new CharacterDao.Character(
                characterId, FIRST_ACCOUNT, 2, "MazeE2E", 1, 70, 0L, 0L, 0L, new int[0], new int[0]);
        Map<String, Object> metadata =
            Map.of(
                "revive_stone", 0L,
                "revive_stone_daily", 0L,
                "revive_stone_pccafe", 0L,
                "daily_time", "",
                "updated_at", "");
        try (Connection conn = projDb.open()) {
          return (Map<String, Object>)
              dynamicValues.invoke(
                  saves,
                  conn,
                  ch,
                  "WARRIOR",
                  Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
                  metadata,
                  new VipEffectsDao.Active(0, "NONE", false, Map.of()));
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(projDb);
      }
    }
  }

  private static void seedMinimalProjectionTables(Database targetDb, int characterId)
      throws Exception {
    try (Connection conn = targetDb.open();
        Statement st = conn.createStatement()) {
      String[] ddls = {
        "CREATE TABLE IF NOT EXISTS role_protocol_default ("
            + "scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL,"
            + " value TEXT NOT NULL, PRIMARY KEY (scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_protocol_value ("
            + "character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL,"
            + " value_type TEXT NOT NULL, value TEXT NOT NULL,"
            + " PRIMARY KEY (character_id, scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_progression ("
            + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT)",
        "INSERT OR IGNORE INTO character_progression VALUES(" + characterId + ", 10, '')",
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT)",
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId) "
            + "VALUES(1, 'WARRIOR', '1', '')",
        "CREATE TABLE IF NOT EXISTS gameplay_setting ("
            + "setting_key TEXT PRIMARY KEY, setting_value TEXT NOT NULL, note TEXT)",
        "INSERT OR IGNORE INTO gameplay_setting VALUES"
            + "('inventory.default_expand_level','0','test'),"
            + "('fatigue.daily_base','100','test'),"
            + "('fatigue.vip_bonus','0','test'),"
            + "('fatigue.reset_hour','6','test')",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(0, 48, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE IF NOT EXISTS fatigue_rule ("
            + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 100)",
        "INSERT OR IGNORE INTO fatigue_rule VALUES(1, 100)",
        "CREATE TABLE IF NOT EXISTS character_fatigue ("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '',"
            + " base_spent INTEGER NOT NULL DEFAULT 0,"
            + " membership_spent INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "INSERT OR IGNORE INTO character_fatigue(character_id, base_spent, membership_spent) "
            + "VALUES(" + characterId + ", 0, 0)",
        "CREATE TABLE IF NOT EXISTS guild_rule ("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)",
        "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level', '15', 'test'),"
            + "('novice_join_level', '1', 'test')",
        "CREATE TABLE IF NOT EXISTS game_guild ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER, name TEXT,"
            + " master_character_id INTEGER, level INTEGER DEFAULT 1, hidden INTEGER DEFAULT 0,"
            + " novice INTEGER DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member ("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild ("
            + "character_id INTEGER PRIMARY KEY,"
            + " state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),"
            + " updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting ("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL)"
      };
      if (!TradeModels.columnExists(conn, "character_progress", "tutorial_end_at")) {
        st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      }
      for (String ddl : ddls) {
        st.execute(ddl);
      }
    }
  }

  private static StageReferences.Maze buildSampleMazeForEndToEnd() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 2), 101));
    ParallelMazeRules.Points elitePts = new ParallelMazeRules.Points("Bundle_E", "Item_Maze_Pt_40", 40);
    Map<String, ParallelMazeRules.Rank> ranks = Map.of(
        "ELITE",
        new ParallelMazeRules.Rank(
            "ELITE", 20, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_E", elitePts, Map.of()));
    ParallelMazeRules rules =
        new ParallelMazeRules(
            levels,
            kinds,
            ranks,
            new ParallelMazeRules.Range(20, 20),
            new ParallelMazeRules.Range(1, 2),
            5.0,
            List.of("BUFF_ATK_UP", "BUFF_CRIT_UP"),
            0.5,
            1,
            1,
            50,
            20,
            500);
    StageReferences.Branch branch =
        new StageReferences.Branch("MazeCandidate_E2E", "BossSector", List.of("Sector_1"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_E2E", 600, 100, List.of(branch), Set.of(1), rules);
  }

  private static ParallelMazeRules.Route buildSampleRouteForEndToEnd(StageReferences.Maze maze) {
    StageGraph.Sector s1 =
        new StageGraph.Sector("Sector_1", "MapA", false, 0.0, null, Map.of(), List.of(), Map.of(), null);
    StageGraph.Sector boss =
        new StageGraph.Sector("BossSector", "MapA", true, 0.0, null, Map.of(), List.of(), Map.of(), null);
    return new ParallelMazeRules.Route(maze, 1, "MazeCandidate_E2E", List.of(s1), boss);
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
    verifyMazeSettlementToRoleSaveProjectionEndToEnd();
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
        new AbilityEquipLedgerRegression(db, dbPath).run();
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
