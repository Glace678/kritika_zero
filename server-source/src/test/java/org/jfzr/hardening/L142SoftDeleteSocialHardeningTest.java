/* 【模块职责】回归验证 FriendLedger 软删除过滤契约（POC 1A 挚友死锁、POC 1B 跨账号同名误删、POC 1C 幽灵拉黑锁）。
 * 【上游入口与下游输出】创建隔离临时 SQLite WAL 库，经 P12WaveRouter 驱动 FriendRequests 与 FriendLedger，核验二进制应答与账本状态。
 * 【线程模型与不变量】单线程隔离执行，不触碰生产库；保留 removeBestFriendAnyStatus 与重复拉黑幂等契约，断言失败抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FriendLedger 软删除过滤或黑名单/挚友清理逻辑后运行本类 main。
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
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendLedger;

public final class L142SoftDeleteSocialHardeningTest {
  private static final long ACCT_ALICE = 4294967401L;
  private static final long ACCT_BOB = 4294967402L;
  private static final long ACCT_CASEY = 4294967403L;
  private static final long ACCT_CHARLIE = 4294967404L;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;

  private L142SoftDeleteSocialHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES "
          + "(" + ACCT_ALICE + ",'Alice'),"
          + "(" + ACCT_BOB + ",'Bob'),"
          + "(" + ACCT_CASEY + ",'Casey'),"
          + "(" + ACCT_CHARLIE + ",'Charlie')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES "
          + "(201," + ACCT_ALICE + ",0,'AliceOld',50,1000),"
          + "(202," + ACCT_ALICE + ",1,'AliceNew',40,1000),"
          + "(203," + ACCT_BOB + ",0,'BobAlive',45,1000),"
          + "(204," + ACCT_BOB + ",1,'SharedName',30,1000),"
          + "(205," + ACCT_CASEY + ",0,'CaseyMain',42,1000),"
          + "(206," + ACCT_BOB + ",2,'BobBackup',38,1000)");
    }
  }

  private static Session actor(int charId, long accountId, String login) {
    Session session = new Session("l142-soft-del-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(charId + 3000);
    return session;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private long scalarLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询未返回任何行: " + sql);
      return rs.getLong(1);
    }
  }

  private void exec(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private boolean sendAndDecodeAccepted(Session session, int opcode, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "预期 1 条应答包: 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.getFirst().body());
    Object result = decoded.get("Result");
    return result instanceof Boolean flag ? flag : ((Number) result).intValue() == 0;
  }

  private void expectResult(Session session, int opcode, byte[] body, boolean expected, String label) {
    boolean accepted = sendAndDecodeAccepted(session, opcode, body);
    check(accepted == expected, label + " (0x" + Integer.toHexString(opcode) + ") 期望=" + expected);
  }

  private static byte[] wide(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static byte[] friendPair(String targetName, String requesterName) {
    return new PacketWriter().bytes(wide(targetName)).bytes(wide(requesterName)).toByteArray();
  }

  private static byte[] friendResp(int type, String targetName, String requesterName) {
    return new PacketWriter().u32(type).bytes(wide(targetName)).bytes(wide(requesterName)).toByteArray();
  }

  private static byte[] bestTarget(String login, long accountId) {
    return new PacketWriter().bytes(wide(login)).u64(accountId).toByteArray();
  }

  private static byte[] bestResp(int acceptType, long accountId, String login) {
    return new PacketWriter().u32(acceptType).u64(accountId).bytes(wide(login)).toByteArray();
  }

  private void testPoc1aSoftDeletedBestFriendRebindAndOrphanCleanup() throws Exception {
    Session aliceOld = actor(201, ACCT_ALICE, "Alice");
    Session aliceNew = actor(202, ACCT_ALICE, "Alice");
    Session bobAlive = actor(203, ACCT_BOB, "Bob");
    Session caseyMain = actor(205, ACCT_CASEY, "Casey");

    // 1. AliceOld 与 Bob 建立挚友关系
    expectResult(aliceOld, P12FriendMentorService.OP_ADD_BEST_FRIEND,
        bestTarget("Bob", ACCT_BOB), true, "POC 1A: AliceOld 发起挚友申请");
    expectResult(bobAlive, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        bestResp(2, ACCT_ALICE, "Alice"), true, "POC 1A: Bob 接受挚友申请");
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation WHERE character_id=201") == 1L,
        "POC 1A: AliceOld 挚友记录未写入");

    // 2. 软删除挚友发起角色 AliceOld
    exec("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=201");

    // 3. 同账号新角色 AliceNew 向 Casey 重新发起并完成挚友绑定，不再被旧角色占死挚友位
    expectResult(aliceNew, P12FriendMentorService.OP_ADD_BEST_FRIEND,
        bestTarget("Casey", ACCT_CASEY), true, "POC 1A: 软删旧角后新角重新发起挚友");
    expectResult(caseyMain, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        bestResp(2, ACCT_ALICE, "Alice"), true, "POC 1A: Casey 接受新角挚友申请");

    // 4. 校验已软删除旧角色 201 遗留的孤儿 p12_best_friend_relation 行已被自动清理
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation WHERE character_id=201") == 0L,
        "POC 1A: 旧角色遗留的 p12_best_friend_relation 孤儿行未被清理");
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation WHERE character_id=202 AND target_login='Casey'")
        == 1L, "POC 1A: 新角色挚友行未正确落地");

    // 清理本场景挚友状态，同时验证 removeBestFriendAnyStatus 正常解除
    expectResult(aliceNew, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true,
        "POC 1A: 解除新挚友关系");
    expectResult(bobAlive, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true,
        "POC 1A: Bob 解除旧单边挚友关系");
  }

  private void testPoc1bBlockDoesNotDeleteReusedNameThirdPartyFriend() throws Exception {
    Session aliceNew = actor(202, ACCT_ALICE, "Alice");
    Session bobAlive = actor(203, ACCT_BOB, "Bob");

    // 1. Bob 软删除旧角色 SharedName(204)，无辜第三方账号 Charlie 创建同名存活角色 SharedName(207)
    exec("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=204");
    exec("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) "
        + "VALUES (207," + ACCT_CHARLIE + ",0,'SharedName',35,1000)");
    Session charlieReused = actor(207, ACCT_CHARLIE, "Charlie");

    // 2. AliceNew 分别与 BobAlive、Charlie(SharedName) 互加好友
    expectResult(aliceNew, P12SocialService.OP_ADD_FRIEND,
        friendPair("BobAlive", "AliceNew"), true, "POC 1B: AliceNew 申请加 BobAlive");
    expectResult(bobAlive, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "AliceNew", "BobAlive"), true, "POC 1B: BobAlive 同意好友");
    expectResult(aliceNew, P12SocialService.OP_ADD_FRIEND,
        friendPair("SharedName", "AliceNew"), true, "POC 1B: AliceNew 申请加第三方 SharedName");
    expectResult(charlieReused, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "AliceNew", "SharedName"), true, "POC 1B: 第三方 SharedName 同意好友");

    // 3. AliceNew 拉黑 BobAlive（同时验证重复拉黑幂等）
    expectResult(aliceNew, P12SocialService.OP_ADD_BLOCKING, wide("BobAlive"), true,
        "POC 1B: AliceNew 拉黑 BobAlive");
    expectResult(aliceNew, P12SocialService.OP_ADD_BLOCKING, wide("BobAlive"), true,
        "POC 1B: 重复拉黑 BobAlive 保持幂等");

    // 4. AliceNew 与 BobAlive 的双向好友必须被清除
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=202 AND target_name='BobAlive' AND relation_type='FRIEND'") == 0L,
        "POC 1B: AliceNew->BobAlive 好友记录未被清除");
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=203 AND target_name='AliceNew' AND relation_type='FRIEND'") == 0L,
        "POC 1B: BobAlive->AliceNew 好友记录未被清除");

    // 5. 无辜第三方 Charlie(SharedName) 的双向好友关系必须零误删
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=202 AND target_name='SharedName' AND relation_type='FRIEND'") == 1L,
        "POC 1B: AliceNew->第三方 SharedName 好友记录被误删");
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=207 AND target_name='AliceNew' AND relation_type='FRIEND'") == 1L,
        "POC 1B: 第三方 SharedName->AliceNew 好友记录被误删");

    // 清理本场景拉黑
    expectResult(aliceNew, P12FriendMentorService.OP_DELETE_BLOCKING, wide("BobAlive"), true,
        "POC 1B: 解除对 BobAlive 的拉黑");
  }

  private void testPoc1cSoftDeletedBlockDoesNotCreateGhostLock() throws Exception {
    // 1. 恢复 AliceOld(201) 执行拉黑 BobAlive(203)，随后软删除 AliceOld(201)
    exec("UPDATE game_character SET delete_at=NULL WHERE id=201");
    Session aliceOld = actor(201, ACCT_ALICE, "Alice");
    Session aliceNew = actor(202, ACCT_ALICE, "Alice");
    Session bobAlive = actor(203, ACCT_BOB, "Bob");
    Session bobBackup = actor(206, ACCT_BOB, "Bob");

    expectResult(aliceOld, P12SocialService.OP_ADD_BLOCKING, wide("BobAlive"), true,
        "POC 1C: AliceOld 拉黑 BobAlive");
    try (Connection conn = db.open()) {
      check(FriendLedger.isAccountBlockedBy(conn, ACCT_ALICE, ACCT_BOB),
          "POC 1C: 存活角色拉黑期间应返回 blocked=true");
    }
    exec("UPDATE game_character SET delete_at='2026-01-02T00:00:00Z' WHERE id=201");

    // 2. blocker 已软删：账号级拉黑判定应为 false，AliceNew 可正常与 BobAlive 互加好友
    try (Connection conn = db.open()) {
      check(!FriendLedger.isAccountBlockedBy(conn, ACCT_ALICE, ACCT_BOB),
          "POC 1C: 已软删 blocker 仍触发幽灵拉黑锁");
      check(!FriendLedger.isBlockedBetweenAccounts(conn, ACCT_ALICE, ACCT_BOB),
          "POC 1C: 已软删 blocker 导致双向拉黑误判");
    }
    expectResult(aliceNew, P12SocialService.OP_ADD_FRIEND,
        friendPair("BobAlive", "AliceNew"), true, "POC 1C: blocker 软删后存活新角可正常申请好友");
    expectResult(bobAlive, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "AliceNew", "BobAlive"), true, "POC 1C: BobAlive 可正常同意好友申请");

    // 3. blocked 软删子场景：AliceNew 拉黑 BobAlive，随后软删除 BobAlive，Bob 存活角色 BobBackup 不受幽灵锁阻断
    expectResult(aliceNew, P12SocialService.OP_ADD_BLOCKING, wide("BobAlive"), true,
        "POC 1C(blocked): AliceNew 拉黑 BobAlive");
    exec("UPDATE game_character SET delete_at='2026-01-03T00:00:00Z' WHERE id=203");
    try (Connection conn = db.open()) {
      check(!FriendLedger.isAccountBlockedBy(conn, ACCT_ALICE, ACCT_BOB),
          "POC 1C(blocked): 已软删 blocked 仍触发幽灵拉黑锁");
      check(!FriendLedger.isBlockedBetweenAccounts(conn, ACCT_ALICE, ACCT_BOB),
          "POC 1C(blocked): 已软删 blocked 导致双向拉黑误判");
    }
    expectResult(aliceNew, P12SocialService.OP_ADD_FRIEND,
        friendPair("BobBackup", "AliceNew"), true, "POC 1C(blocked): blocked 软删后可与同账号存活角加好友");
    expectResult(bobBackup, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "AliceNew", "BobBackup"), true, "POC 1C(blocked): BobBackup 同意好友申请");
  }

  private void run() throws Exception {
    testPoc1aSoftDeletedBestFriendRebindAndOrphanCleanup();
    testPoc1bBlockDoesNotDeleteReusedNameThirdPartyFriend();
    testPoc1cSoftDeletedBlockDoesNotCreateGhostLock();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "批写引擎存在未预期 SQL 错误");
    System.out.println("{\"test\":\"L142SoftDeleteSocialHardeningTest\",\"assertions\":"
        + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l142-soft-delete-social-");
    Path dbPath = dir.resolve("hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142SoftDeleteSocialHardeningTest(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
