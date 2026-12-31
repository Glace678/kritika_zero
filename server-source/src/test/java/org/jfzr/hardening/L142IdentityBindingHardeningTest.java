/* 【模块职责】回归验证 AbilityLedger 权威身份归属收口与 CommunityIdentity 封禁账号目标过滤。
 * 【上游入口与下游输出】隔离临时 SQLite 库调用 P12WaveRouter 派发能力升级/装配、好友/挚友申请与加点接口。
 * 【线程模型与不变量】单测独立临时库与批引擎，结束后清理临时文件；软删、封禁与错配会话 100% 拦截且无脏写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main，并与 AbilityEquipLedgerRegression 联动验证。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.progression.social.AbilityLedger.EquippedAbility;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class L142IdentityBindingHardeningTest {
  private static final long ALICE_ACCOUNT = 4294967353L;
  private static final long BOB_ACCOUNT = 4294967371L;
  private static final long BANNED_ACCOUNT = 4294967399L;
  private static final int OP_UPGRADE = P12ProgressionMiscService.OP_UPGRADE_ABILITY;
  private static final int OP_EQUIP = P12ProgressionMiscService.OP_EQUIP_ABILITIES;
  private static final int OP_ADD_FRIEND = P12FriendMentorService.OP_ADD_FRIEND;
  private static final int OP_ADD_BEST_FRIEND = P12FriendMentorService.OP_ADD_BEST_FRIEND;
  private static final String EFFECT_A = "DoubleSlash_Increase_Skill_Damage";

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final Session alice = actor(101, ALICE_ACCOUNT, "Alice");
  private final Session bob = actor(102, BOB_ACCOUNT, "Bob");
  private final Session banned = actor(103, BANNED_ACCOUNT, "BannedUser");
  private final Session softDeleted = actor(106, ALICE_ACCOUNT, "Alice");

  private L142IdentityBindingHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO account(id,login,banned) VALUES"
              + "(" + ALICE_ACCOUNT + ",'Alice',0),"
              + "(" + BOB_ACCOUNT + ",'Bob',0),"
              + "(" + BANNED_ACCOUNT + ",'BannedUser',1)");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,level,delete_at) VALUES"
              + "(101," + ALICE_ACCOUNT + ",0,'Wind',47,NULL),"
              + "(102," + BOB_ACCOUNT + ",0,'Snow',33,NULL),"
              + "(103," + BANNED_ACCOUNT + ",0,'Shadow',50,NULL),"
              + "(106," + ALICE_ACCOUNT + ",1,'Ghost',25,'2026-01-01T00:00:00Z')");
    }
    dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("l142-identity-" + characterId + "-" + login, null, null);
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

  private Packet dispatchPacket(Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, P12WaveRouter.batchEngineFor(db), session, new Packet(opcode, body), emitted::add);
    check(handled, "route not handled: 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "expected 1 S2C reply for 0x" + Integer.toHexString(opcode));
    return emitted.getFirst();
  }

  private Map<String, Object> dispatch(Session session, int opcode, byte[] body) {
    Packet reply = dispatchPacket(session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static byte[] encodeEquipSingle(int slotIndex, String effectId) {
    return new PacketWriter()
        .u32(1)
        .u32(slotIndex)
        .bytes(RoleListBuilder.wstr(effectId))
        .toByteArray();
  }

  private static byte[] pair(String first, String second) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(first))
        .bytes(RoleListBuilder.wstr(second))
        .toByteArray();
  }

  private static byte[] bestTarget(String login, long accountId) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(login))
        .u64(accountId)
        .toByteArray();
  }

  private void expectGrantRejected(int characterId, String claimKey, String context) {
    boolean rejected = false;
    try {
      dao.runAtomic(true, conn -> AbilityLedger.grantAbilityPoints(conn, characterId, 3, 10, claimKey));
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, context + ": expected BusinessRejectionException");
  }

  private void verifySoftDeletedCharacterRejected() throws Exception {
    dao.upsertProgressionState(106, AbilityLedger.POINTS_POOL_KEY, AbilityLedger.POINTS_POOL_VALUE, 5);
    dao.upsertProgressionState(106, "ability:" + EFFECT_A, EFFECT_A, 1);

    Map<String, Object> upgradeReply = dispatch(softDeleted, OP_UPGRADE, RoleListBuilder.wstr(EFFECT_A));
    check(((Number) upgradeReply.get("Result")).intValue() == 1, "soft-deleted upgrade must be rejected");
    check(dao.loadProgressionLevel(106, "ability:" + EFFECT_A, -1) == 1, "soft-deleted ability mutated");
    check(dao.loadProgressionLevel(106, AbilityLedger.POINTS_POOL_KEY, -1) == 5, "soft-deleted points mutated");

    Map<String, Object> equipReply = dispatch(softDeleted, OP_EQUIP, encodeEquipSingle(0, EFFECT_A));
    check(((Number) equipReply.get("Result")).intValue() == 1, "soft-deleted equip must be rejected");
    check(AbilityLedger.loadEquipped(dao, 106).isEmpty(), "soft-deleted equip wrote slot");

    expectGrantRejected(106, "soft_del_claim_1", "soft-deleted grantAbilityPoints");
    check(dao.loadProgressionLevel(106, AbilityLedger.POINTS_POOL_KEY, -1) == 5, "soft-deleted grant mutated pool");
    check(
        "0".equals(scalar(
            "SELECT count(*) FROM p12_progression_state WHERE character_id=106 AND state_key='ability_point_claim:soft_del_claim_1'")),
        "soft-deleted grant wrote claim row");
  }

  private void verifyBannedAccountRejected() throws Exception {
    dao.upsertProgressionState(103, AbilityLedger.POINTS_POOL_KEY, AbilityLedger.POINTS_POOL_VALUE, 5);
    dao.upsertProgressionState(103, "ability:" + EFFECT_A, EFFECT_A, 1);

    Map<String, Object> upgradeReply = dispatch(banned, OP_UPGRADE, RoleListBuilder.wstr(EFFECT_A));
    check(((Number) upgradeReply.get("Result")).intValue() == 1, "banned upgrade must be rejected");
    check(dao.loadProgressionLevel(103, "ability:" + EFFECT_A, -1) == 1, "banned ability mutated");
    check(dao.loadProgressionLevel(103, AbilityLedger.POINTS_POOL_KEY, -1) == 5, "banned points mutated");

    Map<String, Object> equipReply = dispatch(banned, OP_EQUIP, encodeEquipSingle(0, EFFECT_A));
    check(((Number) equipReply.get("Result")).intValue() == 1, "banned equip must be rejected");
    check(AbilityLedger.loadEquipped(dao, 103).isEmpty(), "banned equip wrote slot");

    expectGrantRejected(103, "banned_claim_1", "banned grantAbilityPoints");
    check(dao.loadProgressionLevel(103, AbilityLedger.POINTS_POOL_KEY, -1) == 5, "banned grant mutated pool");
    check(
        "0".equals(scalar(
            "SELECT count(*) FROM p12_progression_state WHERE character_id=103 AND state_key='ability_point_claim:banned_claim_1'")),
        "banned grant wrote claim row");
  }

  private void verifyMismatchedSessionIdentityRejected() {
    dao.upsertProgressionState(101, AbilityLedger.POINTS_POOL_KEY, AbilityLedger.POINTS_POOL_VALUE, 5);
    dao.upsertProgressionState(101, "ability:" + EFFECT_A, EFFECT_A, 1);

    Session wrongLogin = actor(101, ALICE_ACCOUNT, "Bob");
    Session blankLogin = actor(101, ALICE_ACCOUNT, "   ");
    Session wrongAccountId = actor(101, BOB_ACCOUNT, "Alice");

    for (Session bad : List.of(wrongLogin, blankLogin, wrongAccountId)) {
      Map<String, Object> up = dispatch(bad, OP_UPGRADE, RoleListBuilder.wstr(EFFECT_A));
      check(((Number) up.get("Result")).intValue() == 1, "mismatched session upgrade must be rejected");
      Map<String, Object> eq = dispatch(bad, OP_EQUIP, encodeEquipSingle(0, EFFECT_A));
      check(((Number) eq.get("Result")).intValue() == 1, "mismatched session equip must be rejected");
    }
    check(dao.loadProgressionLevel(101, "ability:" + EFFECT_A, -1) == 1, "mismatch mutated ability level");
    check(dao.loadProgressionLevel(101, AbilityLedger.POINTS_POOL_KEY, -1) == 5, "mismatch mutated points");
    check(AbilityLedger.loadEquipped(dao, 101).isEmpty(), "mismatch mutated equipped slots");
  }

  private void verifyBannedSocialTargetsFiltered() throws Exception {
    try (Connection conn = db.open()) {
      check(CommunityIdentity.findByCharacterId(conn, 103).isEmpty(), "findByCharacterId must exclude banned");
      check(CommunityIdentity.findByCharacterId(conn, 106).isEmpty(), "findByCharacterId must exclude soft-deleted");
      check(CommunityIdentity.findByCharacterId(conn, 101).isPresent(), "findByCharacterId must include active");
    }

    Map<String, Object> addFriendBanned = dispatch(alice, OP_ADD_FRIEND, pair("Shadow", "Wind"));
    check(((Number) addFriendBanned.get("Result")).intValue() == 1, "friend request to banned target must fail");
    check(dao.loadFriendRelations(101).isEmpty(), "friend request to banned target persisted relation");

    Map<String, Object> addBestBanned =
        dispatch(alice, OP_ADD_BEST_FRIEND, bestTarget("BannedUser", BANNED_ACCOUNT));
    check(((Number) addBestBanned.get("Result")).intValue() == 1, "best-friend request to banned target must fail");
  }

  private void verifyNormalActiveFlowRegression() {
    int granted = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 102, 2, 10, "normal_claim_1"));
    check(granted == 2, "normal grantAbilityPoints expected 2, got " + granted);

    Map<String, Object> up = dispatch(bob, OP_UPGRADE, RoleListBuilder.wstr(EFFECT_A));
    check(((Number) up.get("Result")).intValue() == 0, "normal upgrade must succeed");
    check(((Number) up.get("Level")).intValue() == 1, "normal upgrade level=1");
    check(((Number) up.get("AbilityPoint")).intValue() == 1, "normal upgrade remaining=1");

    List<EquippedAbility> expectedEquip = List.of(new EquippedAbility(0, EFFECT_A, 1));
    Packet equipReply = dispatchPacket(bob, OP_EQUIP, encodeEquipSingle(0, EFFECT_A));
    SocialBody reader = new SocialBody(equipReply);
    check(reader.number() == 0, "normal equip must succeed");
    check(expectedEquip.equals(AbilityLedger.loadEquipped(dao, 102)), "normal equip persisted");

    Map<String, Object> addFriendOk = dispatch(alice, OP_ADD_FRIEND, pair("Snow", "Wind"));
    check(((Number) addFriendOk.get("Result")).intValue() == 0, "normal friend request must succeed");

    Map<String, Object> addBestOk = dispatch(alice, OP_ADD_BEST_FRIEND, bestTarget("Bob", BOB_ACCOUNT));
    check(((Number) addBestOk.get("Result")).intValue() == 0, "normal best-friend request must succeed");
  }

  private void run() throws Exception {
    verifySoftDeletedCharacterRejected();
    verifyBannedAccountRejected();
    verifyMismatchedSessionIdentityRejected();
    verifyBannedSocialTargetsFiltered();
    verifyNormalActiveFlowRegression();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "batch engine reported SQL errors");
    check("ok".equals(scalar("PRAGMA quick_check")), "SQLite quick_check failed");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path temporary = Files.createTempDirectory("l142-identity-binding-");
    Path dbPath = temporary.resolve("synthetic.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142IdentityBindingHardeningTest(db).run();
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
