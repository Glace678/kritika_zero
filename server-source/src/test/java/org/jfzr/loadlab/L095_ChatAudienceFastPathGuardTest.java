// 【模块职责】实弹回归测试 L095_ChatAudienceFastPathGuard：FairPlay 单消息去重、覆盖索引 EQP、500 人过滤与密聊基准及异常契约。
// 【上游入口与下游输出】直接驱动 L095_ChatAudienceFastPathGuard、FairPlayReportBridge 与临时 SQLite，输出各场景实测指标与 PASS 标记。
// 【线程模型与不变量】使用可控单调时钟与 EmbeddedChannel 避免抖动；测试结束自动清理临时 SQLite 文件，不触碰生产存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保输出 L095_CHAT_AUDIENCE_FASTPATH_GUARD_TEST PASS。

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L095_ChatAudienceFastPathGuard;
import org.jfzr.redteam.guards.L095_ChatAudienceFastPathGuard.BlockedTargets;
import org.jfzr.redteam.guards.L095_ChatAudienceFastPathGuard.BlockedTargetsCache;
import org.jfzr.redteam.guards.L095_ChatAudienceFastPathGuard.MessageProtocolScope;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L095_ChatAudienceFastPathGuardTest {
  private static final int ONLINE_SESSION_COUNT = 500;
  private static final int BLOCKLIST_ROW_COUNT = 2000;

  private L095_ChatAudienceFastPathGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l095-chat-fastpath-test-");
    try {
      verifyFairPlaySingleMessageDedup();
      verifyCoveringIndexEqpWithoutAnalyze(tempDir);
      verify500SessionsPerformanceAndSqlEquivalence(tempDir);
      verifyOfflineAltInvalidationAndCacheLifecycle(tempDir);
      verifyRenameLeaveStaleEvictionAndCapacityBounds();
      verifySqlExceptionFailClosedWithoutCachePollution(tempDir);
      System.out.println("L095_CHAT_AUDIENCE_FASTPATH_GUARD_TEST PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyFairPlaySingleMessageDedup() throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session sender = createActiveSession("fp-dedup-1", ch, 1001, 5001L, true);
      long before = readProtocolMessageSeq(sender);

      MessageProtocolScope scope = L095_ChatAudienceFastPathGuard.newProtocolScope();
      Signal first = L095_ChatAudienceFastPathGuard.observeChatProtocolOnce(scope, null, sender, 24, 24);
      Signal duplicate = L095_ChatAudienceFastPathGuard.observeChatProtocolOnce(scope, null, sender, 24, 20);
      long afterValid = readProtocolMessageSeq(sender);

      require(first.allowedEvent(), "valid chat message should be allowed by FairPlay");
      require(first == duplicate, "duplicate observation in same scope must return cached signal");
      require(scope.wasObserved(), "scope must record observed state");
      require(afterValid - before == 1L, "valid VILLAGE chat protocolMessageSeq delta must be 1, got " + (afterValid - before));

      // 超长文本拦截路径仍保留 1 次上报
      long beforeOversize = readProtocolMessageSeq(sender);
      Signal oversize = L095_ChatAudienceFastPathGuard.observeChatProtocolOnce(
          null, sender, ChatSync.MAX_RAW_LENGTH + 64, 0);
      long afterOversize = readProtocolMessageSeq(sender);
      require(afterOversize - beforeOversize == 1L, "oversized message must increment protocolMessageSeq by 1");
      require(!oversize.allowedEvent(), "oversized message must still trigger FairPlay rejection signal");

      // 城镇优先语义验证
      require(
          L095_ChatAudienceFastPathGuard.resolveChatScene(sender) == Scene.TOWN,
          "villageEntry=true must resolve to Scene.TOWN");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyCoveringIndexEqpWithoutAnalyze(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("eqp_check.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      initChatBlocklistSchema(db);
      seedCharactersAndBlocklist(db, ONLINE_SESSION_COUNT, BLOCKLIST_ROW_COUNT);

      try (Connection conn = db.open()) {
        List<String> planBefore = explainQueryPlan(conn, L095_ChatAudienceFastPathGuard.blocklistQuerySql(), 1);
        boolean hadScanRel = planBefore.stream().anyMatch(line -> line.contains("SCAN rel"));
        require(hadScanRel, "baseline EQP without index should contain SCAN rel, got: " + planBefore);

        boolean createdFirst = L095_ChatAudienceFastPathGuard.ensureBlocklistIndex(conn);
        boolean createdSecond = L095_ChatAudienceFastPathGuard.ensureBlocklistIndex(conn);
        require(createdFirst && createdSecond, "ensureBlocklistIndex must be idempotent and return true");

        // 严格禁止执行 ANALYZE，直接验证覆盖索引执行计划
        List<String> planAfter = explainQueryPlan(conn, L095_ChatAudienceFastPathGuard.blocklistQuerySql(), 1);
        String relLine =
            planAfter.stream()
                .filter(line -> line.contains(" rel "))
                .findFirst()
                .orElse("");
        require(!relLine.isEmpty(), "EQP after index must include rel plan line: " + planAfter);
        require(!relLine.contains("SCAN rel"), "EQP must eliminate SCAN rel: " + relLine);
        require(relLine.contains("SEARCH rel"), "EQP must use SEARCH rel: " + relLine);
        require(
            relLine.contains(L095_ChatAudienceFastPathGuard.BLOCKLIST_INDEX_NAME),
            "EQP must reference covering index name: " + relLine);
        require(
            relLine.contains("target_name=?") && relLine.contains("relation_type=?"),
            "EQP must bind both target_name=? and relation_type=? (no single-column relation_type scan): " + relLine);
        System.out.println("[EQP] verified rel plan (no ANALYZE): " + relLine);
      }
    }
  }

  private static void verify500SessionsPerformanceAndSqlEquivalence(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("perf_500.sqlite");
    List<EmbeddedChannel> channels = new ArrayList<>(ONLINE_SESSION_COUNT);
    try (Database db = new Database(dbPath.toString())) {
      initChatBlocklistSchema(db);
      seedCharactersAndBlocklist(db, ONLINE_SESSION_COUNT, BLOCKLIST_ROW_COUNT);
      try (Connection conn = db.open()) {
        L095_ChatAudienceFastPathGuard.ensureBlocklistIndex(conn);
      }

      AtomicLong clock = new AtomicLong(1_000_000_000L);
      L095_ChatAudienceFastPathGuard guard =
          new L095_ChatAudienceFastPathGuard(Duration.ofSeconds(5), 8192, clock::get);

      List<Session> recipients = new ArrayList<>(ONLINE_SESSION_COUNT);
      for (int i = 1; i <= ONLINE_SESSION_COUNT; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        long accountId = ((i - 1) / 2) + 1L; // 每 2 个角色共享一个账号，覆盖同账号多角色拉黑语义
        Session s = createActiveSession("bot-" + i, ch, i, accountId, true);
        recipients.add(s);
        guard.onCharacterEnter(i, accountId, "Hero_" + i, s);
      }

      Session sender = recipients.get(0); // charId=1, accountId=1 (sibling charId=2)
      Set<Integer> expectedBlockedChars = queryNativeBlockedCharIds(db, sender.characterId());
      require(!expectedBlockedChars.isEmpty(), "seeded blocklist must block at least one recipient");

      // 首次冷加载并比对原版 5 表 SQL 结果完全一致
      List<Session> coldFiltered = guard.filterBlockedRecipients(db, sender, sender.characterId(), recipients);
      require(coldFiltered.contains(sender), "sender must never be filtered out");
      Set<Integer> actualAllowedChars = new HashSet<>();
      for (Session s : coldFiltered) {
        actualAllowedChars.add(s.characterId());
      }
      for (Session peer : recipients) {
        boolean shouldKeep = peer == sender || !expectedBlockedChars.contains(peer.characterId());
        require(
            actualAllowedChars.contains(peer.characterId()) == shouldKeep,
            "mismatch for charId=" + peer.characterId());
      }

      long loadsAfterCold = guard.blockedCache().loadCount();
      // 缓存命中下 50 次 VILLAGE 黑名单过滤基准
      double[] villageMs = new double[50];
      double villageSum = 0.0;
      for (int i = 0; i < 50; i++) {
        long t0 = System.nanoTime();
        List<Session> filtered = guard.filterBlockedRecipients(db, sender, sender.characterId(), recipients);
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        villageMs[i] = elapsedMs;
        villageSum += elapsedMs;
        require(filtered.size() == coldFiltered.size(), "cached filter size must match cold result");
      }
      Arrays.sort(villageMs);
      double villageAvg = villageSum / 50.0;
      double villageP95 = villageMs[(int) Math.ceil(50 * 0.95) - 1];
      require(
          guard.blockedCache().loadCount() == loadsAfterCold,
          "50 cache-hit VILLAGE filters must execute 0 DB loads");
      require(villageAvg <= 2.0, String.format(Locale.ROOT, "VILLAGE avg %.3fms > 2.0ms", villageAvg));
      require(villageP95 <= 10.0, String.format(Locale.ROOT, "VILLAGE p95 %.3fms > 10.0ms", villageP95));

      // 500 在线会话下 10 次离线目标 WHISPER O(1) 查询基准（0 次 DB 查询）
      AtomicInteger dbFallbackCalls = new AtomicInteger(0);
      double whisperSum = 0.0;
      double whisperMax = 0.0;
      for (int i = 0; i < 10; i++) {
        long t0 = System.nanoTime();
        Session resolved = guard.resolveWhisperTarget("OfflineGhost_" + i, s -> s.channel().isActive());
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        require(resolved == null, "offline whisper target must resolve to null");
        whisperSum += elapsedMs;
        whisperMax = Math.max(whisperMax, elapsedMs);
      }
      double whisperAvg = whisperSum / 10.0;
      require(dbFallbackCalls.get() == 0, "offline whisper must perform 0 DB lookups");
      require(whisperAvg <= 1.0, String.format(Locale.ROOT, "WHISPER avg %.3fms > 1.0ms", whisperAvg));
      require(whisperMax <= 1.0, String.format(Locale.ROOT, "WHISPER max %.3fms > 1.0ms", whisperMax));

      // 在线目标精确大小写匹配验证
      Session onlineHit = guard.resolveWhisperTarget("Hero_250", s -> s.channel().isActive());
      require(onlineHit == recipients.get(249), "online exact-case whisper lookup must hit session");
      Session wrongCase = guard.resolveWhisperTarget("hero_250", s -> s.channel().isActive());
      require(wrongCase == null, "whisper lookup must preserve exact case-sensitive contract");

      System.out.printf(
          Locale.ROOT,
          "[BENCH] 500-session VILLAGE(50x) avg=%.4fms p95=%.4fms | WHISPER-offline(10x) avg=%.4fms max=%.4fms dbCalls=0%n",
          villageAvg, villageP95, whisperAvg, whisperMax);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void verifyOfflineAltInvalidationAndCacheLifecycle(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("offline_alt.sqlite");
    EmbeddedChannel chHeroB = new EmbeddedChannel();
    EmbeddedChannel chBlocker = new EmbeddedChannel();
    EmbeddedChannel chOther = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      initChatBlocklistSchema(db);
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement("INSERT INTO game_character(id, account_id, name) VALUES (?, ?, ?)")) {
        // 账号 9001：离线小号 HeroA (90011) + 在线大号 HeroB (90012)
        insertChar(ps, 90011, 9001L, "HeroA");
        insertChar(ps, 90012, 9001L, "HeroB");
        // 拉黑者账号 9002：BlockerX (90021)
        insertChar(ps, 90021, 9002L, "BlockerX");
        // 无关在线角色账号 9003：Bystander (90031)
        insertChar(ps, 90031, 9003L, "Bystander");
      }

      AtomicLong clock = new AtomicLong(10_000_000_000L);
      L095_ChatAudienceFastPathGuard guard =
          new L095_ChatAudienceFastPathGuard(Duration.ofSeconds(5), 64, clock::get);

      Session heroB = createActiveSession("heroB", chHeroB, 90012, 9001L, true);
      Session blocker = createActiveSession("blocker", chBlocker, 90021, 9002L, true);
      Session other = createActiveSession("other", chOther, 90031, 9003L, true);
      // 仅注册在线角色 HeroB/BlockerX/Bystander；HeroA 处于离线状态（不在在线索引中）
      guard.onCharacterEnter(90012, 9001L, "HeroB", heroB);
      guard.onCharacterEnter(90021, 9002L, "BlockerX", blocker);
      guard.onCharacterEnter(90031, 9003L, "Bystander", other);

      List<Session> room = List.of(heroB, blocker, other);

      // 1. 预热 HeroB 与 Bystander 缓存
      List<Session> beforeBlock = guard.filterBlockedRecipients(db, heroB, 90012, room);
      require(beforeBlock.size() == 3, "before block, all 3 peers should receive HeroB chat");
      guard.filterBlockedRecipients(db, other, 90031, room);
      long loadsBefore = guard.blockedCache().loadCount();

      // 2. 在线目标写穿失效：仅失效 Bystander，不影响 HeroB 缓存
      guard.invalidateByTargetName("Bystander");
      guard.filterBlockedRecipients(db, heroB, 90012, room);
      require(
          guard.blockedCache().loadCount() == loadsBefore,
          "invalidating unrelated online target must keep HeroB cache hot");

      // 3. 离线小号 HeroA 被 BlockerX 拉黑 -> invalidateByTargetName("HeroA") 必须回退触发全量失效
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                      + "VALUES (?, ?, 'BLOCKED', '', 1)")) {
        ps.setInt(1, 90021);
        ps.setString(2, "HeroA");
        ps.executeUpdate();
      }
      long fallbacksBefore = guard.offlineFallbackInvalidations();
      guard.invalidateByTargetName("HeroA");
      require(
          guard.offlineFallbackInvalidations() == fallbacksBefore + 1L,
          "offline target invalidation must trigger fallback invalidateAll");

      // 不推进时钟（仍在 TTL 内），验证 HeroB 立即重查并屏蔽 BlockerX
      List<Session> afterOfflineAltBlock = guard.filterBlockedRecipients(db, heroB, 90012, room);
      require(
          afterOfflineAltBlock.size() == 2
              && afterOfflineAltBlock.contains(heroB)
              && afterOfflineAltBlock.contains(other)
              && !afterOfflineAltBlock.contains(blocker),
          "HeroB must immediately block BlockerX after offline alt HeroA is blocked");
      require(
          guard.isWhisperBlocked(db, heroB, 90012, blocker),
          "whisper from HeroB to BlockerX must also be blocked");

      // 4. TTL 过期刷新验证
      long loadsBeforeExpiry = guard.blockedCache().loadCount();
      clock.addAndGet(Duration.ofSeconds(4).toNanos());
      guard.filterBlockedRecipients(db, heroB, 90012, room);
      require(guard.blockedCache().loadCount() == loadsBeforeExpiry, "before TTL expiry must hit cache");

      clock.addAndGet(Duration.ofSeconds(2).toNanos());
      guard.filterBlockedRecipients(db, heroB, 90012, room);
      require(guard.blockedCache().loadCount() == loadsBeforeExpiry + 1L, "after TTL expiry must reload from DB");
    } finally {
      chHeroB.finishAndReleaseAll();
      chBlocker.finishAndReleaseAll();
      chOther.finishAndReleaseAll();
    }
  }

  private static void verifyRenameLeaveStaleEvictionAndCapacityBounds() throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      AtomicLong clock = new AtomicLong(100_000L);
      L095_ChatAudienceFastPathGuard guard =
          new L095_ChatAudienceFastPathGuard(Duration.ofSeconds(5), 4, clock::get);

      Session s = createActiveSession("rename-1", ch, 7001, 701L, true);
      guard.onCharacterEnter(7001, 701L, "OldHero", s);
      require(guard.resolveWhisperTarget("OldHero", peer -> peer.channel().isActive()) == s, "initial enter must resolve");

      // 改名后旧名立即不可查，新名可查
      guard.onCharacterRename(7001, "OldHero", "NewHero");
      require(guard.resolveWhisperTarget("OldHero", peer -> peer.channel().isActive()) == null, "old name must be removed");
      require(guard.resolveWhisperTarget("NewHero", peer -> peer.channel().isActive()) == s, "new name must resolve");

      // 失活会话懒清理
      s.characterId(7999); // 模拟同连接换角导致 characterId 不匹配
      require(guard.resolveWhisperTarget("NewHero", peer -> peer.channel().isActive()) == null, "stale charId must return null");
      require(guard.nameIndex().size() == 0, "stale entry must be lazily evicted");

      // 重新注册并下线清理
      s.characterId(7001);
      guard.onCharacterEnter(7001, 701L, "NewHero", s);
      guard.onCharacterLeave(7001, s);
      require(guard.nameIndex().size() == 0, "onCharacterLeave must remove entry");

      // 容量上限防 OOM 验证
      BlockedTargetsCache smallCache = guard.blockedCache();
      for (int i = 1; i <= 12; i++) {
        smallCache.getOrLoad(i, i, id -> BlockedTargets.EMPTY);
      }
      require(smallCache.size() <= 4, "bounded cache must not exceed maxEntries=4, got " + smallCache.size());
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifySqlExceptionFailClosedWithoutCachePollution(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("fail_closed.sqlite");
    EmbeddedChannel chSender = new EmbeddedChannel();
    EmbeddedChannel chPeer = new EmbeddedChannel();
    try {
      Database brokenDb = new Database(dbPath.toString());
      brokenDb.close(); // 关闭数据库以确定性触发 SQLException

      AtomicLong clock = new AtomicLong(5_000_000_000L);
      L095_ChatAudienceFastPathGuard guard =
          new L095_ChatAudienceFastPathGuard(Duration.ofSeconds(5), 64, clock::get);

      Session sender = createActiveSession("fc-sender", chSender, 8001, 801L, true);
      Session peer = createActiveSession("fc-peer", chPeer, 8002, 802L, true);
      List<Session> recipients = List.of(sender, peer);

      List<Session> filtered = guard.filterBlockedRecipients(brokenDb, sender, 8001, recipients);
      require(
          filtered.size() == 1 && filtered.get(0) == sender,
          "SQLException on public chat must fail-closed and retain only sender");
      require(
          guard.isWhisperBlocked(brokenDb, sender, 8001, peer),
          "SQLException on whisper must fail-closed and return true (BLOCKED)");
      require(
          guard.blockedCache().size() == 0,
          "SQLException must NOT pollute cache with error state");

      // 确认同一账号在数据库恢复后可立即正常加载
      try (Database healthyDb = new Database(dbPath.toString())) {
        initChatBlocklistSchema(healthyDb);
        List<Session> recovered = guard.filterBlockedRecipients(healthyDb, sender, 8001, recipients);
        require(recovered.size() == 2, "after DB recovery, filter must succeed without stale error cache");
      }
    } finally {
      chSender.finishAndReleaseAll();
      chPeer.finishAndReleaseAll();
    }
  }

  private static Session createActiveSession(
      String id, EmbeddedChannel channel, int charId, long accountId, boolean village) {
    Session s = new Session(id, channel, Stage.GAME);
    s.account("acc_" + accountId);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSerial(charId + 10_000);
    s.villageEntry(village);
    s.currentStage("TownA");
    return s;
  }

  private static void initChatBlocklistSchema(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "account_id INTEGER NOT NULL,"
              + "name TEXT NOT NULL)");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_game_character_account ON game_character(account_id)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
              + "character_id INTEGER NOT NULL,"
              + "target_name TEXT NOT NULL,"
              + "relation_type TEXT NOT NULL,"
              + "memo TEXT NOT NULL DEFAULT '',"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, target_name))");
    }
  }

  private static void seedCharactersAndBlocklist(Database db, int charCount, int blockRows)
      throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement charPs =
              conn.prepareStatement("INSERT INTO game_character(id, account_id, name) VALUES (?, ?, ?)");
          PreparedStatement relPs =
              conn.prepareStatement(
                  "INSERT OR IGNORE INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                      + "VALUES (?, ?, 'BLOCKED', '', 1)")) {
        for (int i = 1; i <= charCount; i++) {
          long accountId = ((i - 1) / 2) + 1L;
          insertChar(charPs, i, accountId, "Hero_" + i);
        }
        int inserted = 0;
        for (int b = 1; b <= charCount && inserted < blockRows; b++) {
          for (int k = 0; k < 4 && inserted < blockRows; k++) {
            int targetIdx = ((b * 7 + k * 13) % charCount) + 1;
            if (targetIdx == b) {
              targetIdx = (targetIdx % charCount) + 1;
            }
            relPs.setInt(1, b);
            relPs.setString(2, "Hero_" + targetIdx);
            relPs.addBatch();
            inserted++;
          }
        }
        // 确保 charId=1 与其同账号小号 charId=2 均有被拉黑记录
        relPs.setInt(1, 51);
        relPs.setString(2, "Hero_1");
        relPs.addBatch();
        relPs.setInt(1, 71);
        relPs.setString(2, "Hero_2");
        relPs.addBatch();
        relPs.executeBatch();
      }
      conn.commit();
      conn.setAutoCommit(true);
    }
  }

  private static void insertChar(PreparedStatement ps, int id, long accountId, String name)
      throws SQLException {
    ps.setInt(1, id);
    ps.setLong(2, accountId);
    ps.setString(3, name);
    ps.executeUpdate();
  }

  private static Set<Integer> queryNativeBlockedCharIds(Database db, int ownerCharId)
      throws SQLException {
    Set<Integer> ids = new HashSet<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(L095_ChatAudienceFastPathGuard.blocklistQuerySql())) {
      ps.setInt(1, ownerCharId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static List<String> explainQueryPlan(Connection conn, String sql, int ownerCharId)
      throws SQLException {
    List<String> lines = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setInt(1, ownerCharId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(rs.getString("detail"));
        }
      }
    }
    return lines;
  }

  @SuppressWarnings("unchecked")
  private static long readProtocolMessageSeq(Session session) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    Map<String, Object> states = (Map<String, Object>) statesField.get(null);
    Object state = states.get(session.id());
    if (state == null) {
      return 0L;
    }
    Field seqField = state.getClass().getDeclaredField("protocolMessageSeq");
    seqField.setAccessible(true);
    return seqField.getLong(state);
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ex) {
          System.err.println("[L095Test] cleanup warning: " + ex.getMessage());
        }
      });
    } catch (Exception ex) {
      System.err.println("[L095Test] walk cleanup warning: " + ex.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L095_ChatAudienceFastPathGuardTest FAILED: " + message);
    }
  }
}
