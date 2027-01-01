/* 【模块职责】回归验证 L009FriendQuotaAndFrameGuard 的待审配额、软删幽灵排除、TTL 清理、滑动窗口限流、文本/u16 校验与单帧分片逻辑。
 * 【上游入口与下游输出】无 JUnit 依赖，使用临时 SQLite 库直接调用 L009FriendQuotaAndFrameGuard 公开 API 并断言返回与异常。
 * 【线程模型与不变量】单测独立临时数据库并在 finally 中清理，不依赖或修改仓库内持久化数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L009 守护模块任意逻辑后编译并运行本类 main 方法。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l009.L009FriendQuotaAndFrameGuard;
import org.jfzr.protocol.FrameCodec;

public final class L009FriendQuotaAndFrameGuardTest {
  private static int passedChecks;

  private L009FriendQuotaAndFrameGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("l009-friend-guard-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      initMinimalSchema(conn);
      testIncomingQuotaAndGhostExclusion(conn);
      testTtlPurgePreservesMutualFriends(conn);
      testSlidingWindowRateLimiter(conn);
      testRollbackImmunityAndMultiAltSharedAccountRate(conn);
      testBoundedRateLimiterEvictionPreservesActiveAccount();
      testStrictIdentityAndMemoValidation();
      testFrameBudgetSlicingAndLegacy600Memo();
      testSafeWstrU16Boundary();
      System.out.println("L009FriendQuotaAndFrameGuardTest PASS (" + passedChecks + " checks)");
    } finally {
      L009FriendQuotaAndFrameGuard.clearRateLimitStateForTest();
      Files.deleteIfExists(dbPath);
    }
  }

  private static void initMinimalSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE game_character (
            id INTEGER PRIMARY KEY,
            account_id INTEGER NOT NULL,
            name TEXT NOT NULL UNIQUE,
            delete_at INTEGER
          )
          """);
      st.execute(
          """
          CREATE TABLE p12_friend_relation (
            character_id INTEGER NOT NULL,
            target_name TEXT NOT NULL,
            relation_type TEXT NOT NULL,
            memo TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, target_name)
          )
          """);
    }
  }

  private static void testIncomingQuotaAndGhostExclusion(Connection conn) throws Exception {
    insertCharacter(conn, 1, 1001L, "TargetHero", null);
    long now = 1_700_000_000_000L;

    // 1) 插入 5 个已软删幽灵角色的待审申请，不应占用配额
    for (int i = 1; i <= 5; i++) {
      int ghostId = 100 + i;
      insertCharacter(conn, ghostId, 2000L + i, "Ghost_" + i, now - 10_000L);
      insertRelation(conn, ghostId, "TargetHero", "FRIEND", "", now);
    }
    check(
        L009FriendQuotaAndFrameGuard.countIncomingPending(conn, "TargetHero") == 0,
        "软删幽灵申请不应计入接收方待审计数");

    // 2) 插入 49 个正常角色的待审申请 -> 第 50 条前仍允许
    for (int i = 1; i <= 49; i++) {
      int senderId = 200 + i;
      insertCharacter(conn, senderId, 3000L + i, "Sender_" + i, null);
      insertRelation(conn, senderId, "TargetHero", "FRIEND", "", now);
    }
    check(
        L009FriendQuotaAndFrameGuard.countIncomingPending(conn, "TargetHero") == 49,
        "应统计到 49 条活跃待审申请");
    L009FriendQuotaAndFrameGuard.checkIncomingPendingQuota(conn, "TargetHero");

    // 3) 插入第 50 个活跃申请 -> 达到上限 50，第 51 条必须被拦截
    insertCharacter(conn, 250, 3050L, "Sender_50", null);
    insertRelation(conn, 250, "TargetHero", "FRIEND", "", now);
    check(
        L009FriendQuotaAndFrameGuard.countIncomingPending(conn, "TargetHero") == 50,
        "达到 50 条活跃待审申请");
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.checkIncomingPendingQuota(conn, "TargetHero"),
        "recipient_pending_limit_reached",
        "第 51 条待审申请应被拦截");

    // 4) 验证 countActiveByKind 排除软删目标
    insertRelation(conn, 1, "Ghost_1", "FRIEND", "", now);
    insertRelation(conn, 1, "Sender_1", "FRIEND", "", now);
    check(
        L009FriendQuotaAndFrameGuard.countActiveByKind(conn, 1, "FRIEND") == 1,
        "countActiveByKind 应排除已软删目标 Ghost_1");
    // Sender_1 已与 TargetHero 互为好友，因此接收方待审数应从 50 降为 49
    check(
        L009FriendQuotaAndFrameGuard.countIncomingPending(conn, "TargetHero") == 49,
        "互为好友后不再计入待审申请");
  }

  private static void testTtlPurgePreservesMutualFriends(Connection conn) throws Exception {
    long now = 1_800_000_000_000L;
    long ttl = L009FriendQuotaAndFrameGuard.DEFAULT_PENDING_TTL_MILLIS;
    long staleTime = now - ttl - 1_000L;
    long freshTime = now - ttl + 60_000L;

    insertCharacter(conn, 401, 4001L, "AliceTtl", null);
    insertCharacter(conn, 402, 4002L, "BobStale", null);
    insertCharacter(conn, 403, 4003L, "CarolFresh", null);
    insertCharacter(conn, 404, 4004L, "DaveMutual", null);
    insertCharacter(conn, 405, 4005L, "EveBlocked", null);

    // 超过 7 天的陈旧单向待审
    insertRelation(conn, 402, "AliceTtl", "FRIEND", "", staleTime);
    // 未过期的单向待审
    insertRelation(conn, 403, "AliceTtl", "FRIEND", "", freshTime);
    // 超过 7 天但已互为好友的关系（必须保留）
    insertRelation(conn, 404, "AliceTtl", "FRIEND", "", staleTime);
    insertRelation(conn, 401, "DaveMutual", "FRIEND", "", staleTime);
    // 超过 7 天的黑名单关系（必须保留）
    insertRelation(conn, 401, "EveBlocked", "BLOCKED", "", staleTime);

    int purged = L009FriendQuotaAndFrameGuard.purgeExpiredPendingApplies(conn, now, ttl);
    check(purged >= 1, "应清理至少 1 条超过 7 天 TTL 的陈旧待审行");
    check(
        L009FriendQuotaAndFrameGuard.countIncomingPending(conn, "AliceTtl") == 1,
        "仅保留未过期的 CarolFresh 待审申请");
    check(
        L009FriendQuotaAndFrameGuard.countActiveByKind(conn, 401, "FRIEND") == 1,
        "互为好友关系 DaveMutual 不得被 TTL 误删");
    check(
        L009FriendQuotaAndFrameGuard.countActiveByKind(conn, 401, "BLOCKED") == 1,
        "黑名单关系 EveBlocked 不得被 TTL 误删");
  }

  private static void testSlidingWindowRateLimiter(Connection conn) throws Exception {
    L009FriendQuotaAndFrameGuard.clearRateLimitStateForTest();
    insertCharacter(conn, 901, 9001L, "RateMain", null);
    insertCharacter(conn, 902, 9001L, "RateAlt", null);
    insertCharacter(conn, 903, 9002L, "RateDeleted", 1_700_000_000_000L);

    long t0 = 1_900_000_000_000L;
    for (int i = 0; i < 3; i++) {
      L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 901, "Peer_" + i, t0 + i * 100L, 3, 10_000L);
    }
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 901, "Peer_3", t0 + 500L, 3, 10_000L),
        "friend_apply_rate_limited",
        "滑动窗口内超限申请应被限流拦截");

    // 窗口滑过后应恢复允许
    L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 901, "Peer_4", t0 + 11_000L, 3, 10_000L);
    passedChecks++;

    // 不存在或已软删发起角色必须拒绝且走隔离键兜底
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 99999, "Peer_X", t0, 3, 10_000L),
        "sender_character_not_found",
        "不存在的发起角色应被拒绝");
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 903, "Peer_X", t0, 3, 10_000L),
        "sender_character_not_found",
        "已软删的发起角色应被拒绝");
  }

  private static void testRollbackImmunityAndMultiAltSharedAccountRate(Connection conn)
      throws Exception {
    L009FriendQuotaAndFrameGuard.clearRateLimitStateForTest();
    long t0 = 2_000_000_000_000L;
    int maxApplies = 3;
    long windowMs = 60_000L;

    // 模拟 P12WaveStateDao.runAtomic 显式事务回滚：每次调用后 rollback，计数仍 100% 保留
    // 且同账号下角色 901 与小号 902 交替发起申请共享同一账号级窗口上限
    boolean originalAutoCommit = conn.getAutoCommit();
    conn.setAutoCommit(false);
    try {
      L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 901, "Victim_1", t0, maxApplies, windowMs);
      conn.rollback();
      L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 902, "Victim_2", t0 + 100L, maxApplies, windowMs);
      conn.rollback();
      L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(conn, 901, "Victim_3", t0 + 200L, maxApplies, windowMs);
      conn.rollback();

      // 第 maxApplies + 1 次（切换回小号 902）必须触发 friend_apply_rate_limited
      expectBusinessRejection(
          () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(
              conn, 902, "Victim_4", t0 + 300L, maxApplies, windowMs),
          "friend_apply_rate_limited",
          "事务回滚后同账号小号第 maxApplies+1 次申请必须被限流拦截");
      conn.rollback();

      // 直接按 accountId 调用重载方法应共享同一账号级窗口
      expectBusinessRejection(
          () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRateByAccount(
              9001L, "Victim_5", t0 + 400L, maxApplies, windowMs),
          "friend_apply_rate_limited",
          "checkAndRecordApplyRateByAccount 应与按角色调用共享账号级窗口");
    } finally {
      conn.setAutoCommit(originalAutoCommit);
    }
  }

  private static void testBoundedRateLimiterEvictionPreservesActiveAccount() {
    L009FriendQuotaAndFrameGuard.clearRateLimitStateForTest();
    long t0 = 3_000_000_000_000L;
    long activeAccount = 888_888L;

    // 活跃账号先在稍新时间戳打满窗口（2 次上限）
    L009FriendQuotaAndFrameGuard.checkAndRecordApplyRateByAccount(
        activeAccount, "TargetA", t0 + 20_000L, 2, 60_000L);
    L009FriendQuotaAndFrameGuard.checkAndRecordApplyRateByAccount(
        activeAccount, "TargetB", t0 + 20_100L, 2, 60_000L);

    // 灌入 16,500 个更早时间戳的账号撑爆 16,384 上限，触发局部淘汰而非全服 clear()
    for (int i = 0; i < 16_500; i++) {
      long floodAccount = 1_000_000L + i;
      L009FriendQuotaAndFrameGuard.checkAndRecordApplyRateByAccount(
          floodAccount, "TargetFlood", t0 + i, 2, 60_000L);
    }
    check(
        L009FriendQuotaAndFrameGuard.activeRateWindowCountForTest() <= 16_384,
        "限流窗口条目数必须严格 <= 16,384，实际="
            + L009FriendQuotaAndFrameGuard.activeRateWindowCountForTest());
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.checkAndRecordApplyRateByAccount(
            activeAccount, "TargetC", t0 + 21_000L, 2, 60_000L),
        "friend_apply_rate_limited",
        "满容局部淘汰不得清空活跃账号的既有限流计数");
    L009FriendQuotaAndFrameGuard.clearRateLimitStateForTest();
  }

  private static void testStrictIdentityAndMemoValidation() {
    check(
        "合法角色名_01".equals(L009FriendQuotaAndFrameGuard.validateIdentityText("合法角色名_01")),
        "正常角色名应通过校验");
    check(
        "a".repeat(32).equals(L009FriendQuotaAndFrameGuard.validateIdentityText("a".repeat(32))),
        "恰好 32 码元标识应通过校验");

    // 超过 32 码元
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("a".repeat(33)),
        "identity too long",
        "超过 32 码元的标识应被拒绝");
    // 空白填充
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText(" Hero "),
        "missing or padded identity",
        "含首尾空白的标识应被拒绝");
    // 零宽字符 U+200B
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("Hero\u200BName"),
        "invalid identity characters",
        "含零宽字符 U+200B 的标识应被拒绝");
    // 方向控制符 U+202E
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("Hero\u202EName"),
        "invalid identity characters",
        "含方向控制符 U+202E 的标识应被拒绝");
    // 行分隔符 U+2028 与段分隔符 U+2029
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("Hero\u2028Name"),
        "invalid identity characters",
        "含 U+2028 的标识应被拒绝");
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("Hero\u2029Name"),
        "invalid identity characters",
        "含 U+2029 的标识应被拒绝");
    // 孤立代理项
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateIdentityText("Hero\uD800Name"),
        "invalid identity characters",
        "含孤立代理项的标识应被拒绝");

    // 备注字节预算校验：600 码元 = 1,204B 恰好在上限内；601 码元 = 1,206B 超预算
    String memo600 = "&amp;".repeat(120);
    check(memo600.length() == 600, "120 次 &amp; 应为 600 码元");
    L009FriendQuotaAndFrameGuard.validateMemoByteBudget(memo600);
    passedChecks++;
    expectBusinessRejection(
        () -> L009FriendQuotaAndFrameGuard.validateMemoByteBudget(memo600 + "x"),
        "memo_byte_budget_exceeded",
        "超过 1,204B 的备注应被拒绝");
  }

  private static void testFrameBudgetSlicingAndLegacy600Memo() {
    String legacyMemo600 = "&amp;".repeat(120);
    List<String> entries = new ArrayList<>(100);
    for (int i = 0; i < 100; i++) {
      entries.add(legacyMemo600);
    }
    int fixedOverheadPerEntry = 96;
    List<List<String>> slices =
        L009FriendQuotaAndFrameGuard.sliceEntriesWithinFrameBudget(
            entries,
            memo -> fixedOverheadPerEntry + L009FriendQuotaAndFrameGuard.estimateWstrBytes(memo),
            L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES);

    check(slices.size() > 1, "100 条满编 600 码元备注必须拆分为多片");
    int totalCount = 0;
    for (List<String> slice : slices) {
      int sliceBytes = 0;
      for (String memo : slice) {
        sliceBytes += fixedOverheadPerEntry + L009FriendQuotaAndFrameGuard.estimateWstrBytes(memo);
      }
      check(
          sliceBytes <= L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES,
          "单片字节数必须 <= 60,000B，实际=" + sliceBytes);
      check(
          sliceBytes <= L009FriendQuotaAndFrameGuard.MAX_OUTBOUND_FRAME_BYTES,
          "单片字节数必须 <= 65,529B，实际=" + sliceBytes);
      // 真实调用 FrameCodec.packetBuffer 验证不会抛出 Invalid outbound frame
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x1803, new byte[sliceBytes]);
      check(frame.length == sliceBytes + FrameCodec.HEADER_LEN, "FrameCodec 组帧成功且长度一致");
      totalCount += slice.size();
    }
    check(totalCount == 100, "分片前后条目总数必须保持 100");

    // 边界：单条超预算必须抛出可诊断 IllegalArgumentException，防止死循环
    expectIllegalArgument(
        () ->
            L009FriendQuotaAndFrameGuard.sliceEntriesWithinFrameBudget(
                List.of("oversized"), item -> 60_001, 60_000),
        "单条条目超出单帧预算应抛 IllegalArgumentException");
    // 边界：预算参数本身超过 65,529B 必须拒绝
    expectIllegalArgument(
        () ->
            L009FriendQuotaAndFrameGuard.sliceEntriesWithinFrameBudget(
                List.of("a"), item -> 10, 65_530),
        "maxPayloadBytes 超过 65,529B 应抛 IllegalArgumentException");
  }

  private static void testSafeWstrU16Boundary() {
    byte[] normal = L009FriendQuotaAndFrameGuard.encodeSafeWstr("Hi");
    int normalUnits = (normal[0] & 0xFF) | ((normal[1] & 0xFF) << 8);
    check(normalUnits == 3 && normal.length == 8, "Hi 编码长度头应为 3 码元、总长 8B");
    String decoded = new String(normal, 2, 4, StandardCharsets.UTF_16LE);
    check("Hi".equals(decoded), "Hi UTF-16LE 内容应一致");

    // 临界合法值：65,534 字符 + 1 NUL = 65,535 码元
    String maxValid = "a".repeat(65_534);
    byte[] encodedMax = L009FriendQuotaAndFrameGuard.encodeSafeWstr(maxValid);
    int maxUnits = (encodedMax[0] & 0xFF) | ((encodedMax[1] & 0xFF) << 8);
    check(maxUnits == 65_535, "65,534 字符 + NUL 应恰好写入 u16 长度头 65535");

    // 越界值：65,535 字符 + 1 NUL = 65,536 码元，必须抛出 IllegalArgumentException
    String overflow = "a".repeat(65_535);
    expectIllegalArgument(
        () -> L009FriendQuotaAndFrameGuard.encodeSafeWstr(overflow),
        "超过 65,535 码元的字符串应明确抛出 IllegalArgumentException");
  }

  private static void insertCharacter(
      Connection conn, int id, long accountId, String name, Long deleteAt) throws Exception {
    String sql = "INSERT INTO game_character(id, account_id, name, delete_at) VALUES(?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, id);
      ps.setLong(2, accountId);
      ps.setString(3, name);
      if (deleteAt == null) {
        ps.setNull(4, java.sql.Types.INTEGER);
      } else {
        ps.setLong(4, deleteAt);
      }
      ps.executeUpdate();
    }
  }

  private static void insertRelation(
      Connection conn, int charId, String targetName, String kind, String memo, long updatedAt)
      throws Exception {
    String sql =
        "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
            + "VALUES(?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, targetName);
      ps.setString(3, kind);
      ps.setString(4, memo);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(
      ThrowingRunnable action, String expectedMessage, String desc) {
    try {
      action.run();
    } catch (BusinessRejectionException ex) {
      check(
          expectedMessage.equals(ex.getMessage()),
          desc + "（期望原因=" + expectedMessage + "，实际=" + ex.getMessage() + "）");
      return;
    } catch (Exception ex) {
      throw new AssertionError(desc + "（捕获非预期异常: " + ex + "）", ex);
    }
    throw new AssertionError(desc + "（未抛出 BusinessRejectionException）");
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String desc) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      passedChecks++;
      return;
    } catch (Exception ex) {
      throw new AssertionError(desc + "（捕获非预期异常: " + ex + "）", ex);
    }
    throw new AssertionError(desc + "（未抛出 IllegalArgumentException）");
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
    passedChecks++;
  }
}
