// 【模块职责】验证 L014TitleSyncCoordinator 与 L014TitleMetaGuard 的全量属性契约、Connection/:memory: 复用、精确防抖与安全上限对齐。
// 【上游入口与下游输出】独立运行于 :memory: 与临时 SQLite 库，验证提前 1 秒探针、时钟回拨、有界 LRU、外层 WriteTxn 与饱和上限。
// 【线程模型与不变量】单线程隔离内存库与临时目录，不触碰生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.expansion.l014.L014TitleMetaGuard;
import org.jfzr.expansion.l014.L014TitleSyncCoordinator;
import org.jfzr.feature.TitleLifecycle;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RolePartialNativeCodec;

public final class L014TitleSyncAndMetaGuardTest {
  private static final long BASE_NOW = 1_760_000_000L;

  private static final String XML_TIMED_3600_SEC =
      "<item><PeriodOption><Seconds value=\"3600\"/>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"40\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"50\"/></item>"
          + "</Status></item>";

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -999L;
    }
  }

  private static void seedSchemaOnConnection(Connection conn) throws Exception {
    exec(
        conn,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account TEXT, name TEXT, delete_at TEXT)");
    exec(
        conn,
        "INSERT INTO game_character(id, account, name, delete_at) VALUES(1, 'acc1', 'Hero', NULL)");
    exec(
        conn,
        "CREATE TABLE quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    exec(
        conn,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        conn,
        "CREATE TABLE p4_selected_title("
            + "character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
            + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
            + "PRIMARY KEY(character_id, slot),"
            + "UNIQUE(character_id, oid))");
    QuestAuxiliaryDao.ensureExtSchema(conn);
  }

  private static void equipTimedTitleOnConnection(
      Connection conn, long characterId, String titleId, long baseNow) throws Exception {
    try (var defPs =
            conn.prepareStatement(
                "INSERT INTO quest_title_definition(title_id, definition_xml) VALUES(?,?)");
        var ownPs =
            conn.prepareStatement(
                "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
                    + " VALUES(?, ?, 'Q_L014')",
                Statement.RETURN_GENERATED_KEYS);
        var selPs =
            conn.prepareStatement(
                "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(?, 0, ?)")) {
      defPs.setString(1, titleId);
      defPs.setString(2, XML_TIMED_3600_SEC);
      defPs.executeUpdate();
      ownPs.setLong(1, characterId);
      ownPs.setString(2, titleId);
      ownPs.executeUpdate();
      long oid;
      try (var keys = ownPs.getGeneratedKeys()) {
        check(keys.next(), "应生成角色称号 oid");
        oid = keys.getLong(1);
      }
      L014TitleMetaGuard.saveTitleMeta(conn, characterId, titleId, XML_TIMED_3600_SEC, baseNow);
      selPs.setLong(1, characterId);
      selPs.setLong(2, oid);
      selPs.executeUpdate();
    }
  }

  private static void testPreExpiryProbeDoesNotBlockExpiryAndNoPartialStatusBundle()
      throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      seedSchemaOnConnection(conn);
      equipTimedTitleOnConnection(conn, 1L, "Title_3600Sec", BASE_NOW);

      L014TitleSyncCoordinator coordinator = new L014TitleSyncCoordinator();
      long expireNow = BASE_NOW + 3600L;

      // 1. Probe 1 second before expiry: no change.
      var preProbe = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow - 1L);
      check(!preProbe.throttled(), "到期前 1 秒首次探针不应被节流");
      check(preProbe.prunedTitleIds().isEmpty(), "到期前 1 秒不应卸载未过期称号");
      check(!preProbe.requiresFullStatusPublish(), "无裁剪时不应要求发布全量属性");

      // 2. Duplicate probe within the same second (<1s): throttled.
      var sameSecSpam = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow - 1L);
      check(sameSecSpam.throttled(), "同秒高频空刷必须被 1 秒窗口节流");

      // 3. Exact expiry 1 second later: MUST NOT be blocked by the pre-expiry probe!
      var expiryResult = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow);
      check(!expiryResult.throttled(), "到期前 1 秒空探针绝不能阻塞 1 秒后真正到期时的 0x9484 裁剪");
      check(
          expiryResult.prunedTitleIds().equals(List.of("Title_3600Sec")),
          "到期瞬间必须立即裁剪 Title_3600Sec");
      check(
          expiryResult.requiresFullStatusPublish(),
          "裁剪后必须返回 requiresFullStatusPublish=true 交由会话层下发全量属性");
      check(
          expiryResult.activeBonuses().isEmpty(),
          "最后一个佩戴称号过期后 activeBonuses 应为空 Map");
      check(
          expiryResult.packets().size() == 1
              && expiryResult.packets().get(0).opcode()
                  == L014TitleSyncCoordinator.OPCODE_SELECTED_TITLES,
          "即使最后一个称号过期也绝不构造空/残缺 0x221A StatusBundle，仅返回 8002 帧");
      for (Packet pkt : expiryResult.packets()) {
        check(
            pkt.opcode() != L014TitleSyncCoordinator.OPCODE_STATUS_BUNDLE,
            "禁止在 Database/Connection 重载中构造 0x221A 残缺属性包");
      }
      var decoded8002 =
          RolePartialNativeCodec.decode(8002, expiryResult.packets().get(0).body());
      check(decoded8002.opcode() == 8002, ":memory: 连接生成的 8002 帧必须合法可解码");
      check(
          queryLong(conn, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 0L,
          ":memory: 连接上过期槽位必须已直接删除");

      // 4. Within 5s after a real prune: throttled.
      var postPruneSpam = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow + 2L);
      check(postPruneSpam.throttled(), "真实裁剪后 5 秒防抖窗口内重复 0x9484 必须被节流");
    }
    System.out.println("PASS 提前 1 秒探针不阻塞到期裁剪 + :memory: 直连 + 不构造残缺 0x221A");
  }

  private static void testOuterWriteTxnReuseAndRollbackSafety(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("outer-write-txn.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      try (Connection conn = db.open()) {
        seedSchemaOnConnection(conn);
        equipTimedTitleOnConnection(conn, 1L, "Title_3600Sec", BASE_NOW);
      }

      L014TitleSyncCoordinator coordinator = new L014TitleSyncCoordinator();
      long expireNow = BASE_NOW + 3600L;

      // 1. Call inside an outer WriteTxn that rolls back: 0 SQLITE_BUSY, delete rolls back, throttle clears.
      try (Connection conn = db.open();
          var txn = new WriteTxn(conn)) {
        var result = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow);
        check(!result.throttled(), "外层 WriteTxn 内调用不应被节流");
        check(result.prunedTitleIds().equals(List.of("Title_3600Sec")), "外层 WriteTxn 内应正常裁剪");
        check(
            queryLong(conn, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 0L,
            "事务内应可见裁剪结果");
        txn.rollback();
      }
      try (Connection conn = db.open()) {
        check(
            queryLong(conn, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 1L,
            "外层 WriteTxn 回滚后 SAVEPOINT 内的删除必须同步回滚");
      }

      // 2. Retry inside a committed outer WriteTxn: throttle was cleared on rollback, commit persists.
      try (Connection conn = db.open();
          var txn = new WriteTxn(conn)) {
        var result = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow);
        check(!result.throttled(), "外层事务回滚后节流应已重置，重试不应被误拦");
        check(result.prunedTitleIds().equals(List.of("Title_3600Sec")), "提交事务内必须成功裁剪");
        txn.commit();
      }
      try (Connection conn = db.open()) {
        check(
            queryLong(conn, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 0L,
            "外层 WriteTxn 提交后裁剪结果必须持久化");
      }

      // 3. Database overload also returns only 8002 + requiresFullStatusPublish=true.
      try (Connection conn = db.open()) {
        equipTimedTitleOnConnection(conn, 1L, "Title_3600Sec_B", BASE_NOW);
      }
      coordinator.clearThrottle(1L);
      var dbResult = coordinator.handleTitleExpired0x9484(db, 1L, expireNow);
      check(!dbResult.throttled(), "Database 重载清空节流后应执行");
      check(dbResult.prunedTitleIds().equals(List.of("Title_3600Sec_B")), "Database 重载应裁剪过期称号");
      check(dbResult.requiresFullStatusPublish(), "Database 重载必须返回 requiresFullStatusPublish=true");
      check(
          dbResult.packets().size() == 1
              && dbResult.packets().get(0).opcode()
                  == L014TitleSyncCoordinator.OPCODE_SELECTED_TITLES,
          "Database 重载禁止构造 0x221A 残缺属性包");
    }
    System.out.println("PASS 外层 WriteTxn 复用与回滚一致 + Database 重载契约验证通过");
  }

  private static void testClockRollbackAndBoundedLruEviction() throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      seedSchemaOnConnection(conn);
      L014TitleSyncCoordinator coordinator = new L014TitleSyncCoordinator(5L, 4);

      // Clock rollback test: empty probe at t=2000, then rollback to t=1500.
      var first = coordinator.handleTitleExpired0x9484(conn, 1L, 2000L);
      check(!first.throttled(), "首次空探针不节流");
      var rolledBack = coordinator.handleTitleExpired0x9484(conn, 1L, 1500L);
      check(!rolledBack.throttled(), "时钟回拨 (nowSec < last) 时绝不能卡死节流");
      var sameRolledBackSec = coordinator.handleTitleExpired0x9484(conn, 1L, 1500L);
      check(sameRolledBackSec.throttled(), "时钟回拨重置后同秒重刷仍应正常节流");

      // Bounded LRU test: insert 10 distinct characters into capacity-4 coordinator.
      for (long charId = 10L; charId < 20L; charId++) {
        coordinator.handleTitleExpired0x9484(conn, charId, 3000L);
        check(
            coordinator.throttleEntryCount() <= 4,
            "防抖表条目数不得超过 LRU 上限 4，实际=" + coordinator.throttleEntryCount());
      }
      check(coordinator.throttleEntryCount() == 4, "防抖表应精确维持在上限 4 条");
      // Character 10 was evicted; calling at same timestamp 3000L should not be throttled.
      var evictedChar = coordinator.handleTitleExpired0x9484(conn, 10L, 3000L);
      check(!evictedChar.throttled(), "被 LRU 淘汰的角色不应继续被旧记录节流");
    }
    System.out.println("PASS 时钟回拨自动恢复 + 有界 LRU 淘汰上限验证通过");
  }

  private static void testTitleMetaGuardMaxSafeExpiryAlignment() throws Exception {
    long maxSafe = TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC;
    check(maxSafe == Long.MAX_VALUE / 1000L, "契约校验: MAX_SAFE_EXPIRES_AT_SEC == Long.MAX_VALUE / 1000L");

    // 1. Huge <Seconds> -> addClamped saturates at MAX_SAFE_EXPIRES_AT_SEC.
    String xmlHugeSeconds =
        "<item><PeriodOption><Seconds value=\"" + Long.MAX_VALUE + "\"/></PeriodOption></item>";
    long secExpiry = L014TitleMetaGuard.parsePeriodExpiry(xmlHugeSeconds, BASE_NOW);
    check(secExpiry == maxSafe, "超大 Seconds 饱和值必须严格等于 MAX_SAFE_EXPIRES_AT_SEC，实际=" + secExpiry);

    // 2. Huge <Days> -> days * 86400 saturation at MAX_SAFE_EXPIRES_AT_SEC.
    String xmlHugeDays =
        "<item><PeriodOption><Days value=\"" + Long.MAX_VALUE + "\"/></PeriodOption></item>";
    long daysExpiry = L014TitleMetaGuard.parsePeriodExpiry(xmlHugeDays, BASE_NOW);
    check(daysExpiry == maxSafe, "超大 Days 饱和值必须严格等于 MAX_SAFE_EXPIRES_AT_SEC，实际=" + daysExpiry);

    // 3. Huge fixed epoch text -> parseNumericPeriodText clamps to MAX_SAFE_EXPIRES_AT_SEC.
    String xmlHugeEpochText =
        "<item><PeriodOption value=\"" + Long.MAX_VALUE + "\"/></item>";
    long epochExpiry = L014TitleMetaGuard.parsePeriodExpiry(xmlHugeEpochText, BASE_NOW);
    check(
        epochExpiry == maxSafe,
        "超大时间戳文本饱和值必须严格等于 MAX_SAFE_EXPIRES_AT_SEC，实际=" + epochExpiry);

    // 4. Huge nowEpochSec + small delta -> addClamped clamps to MAX_SAFE_EXPIRES_AT_SEC.
    String xmlSmallSec = "<item><PeriodOption><Seconds value=\"60\"/></PeriodOption></item>";
    long nearCapExpiry = L014TitleMetaGuard.parsePeriodExpiry(xmlSmallSec, Long.MAX_VALUE);
    check(
        nearCapExpiry == maxSafe,
        "超大 nowEpochSec 叠加饱和值必须严格等于 MAX_SAFE_EXPIRES_AT_SEC，实际=" + nearCapExpiry);

    // 5. Millisecond conversion safety check (no signed long overflow).
    long millis = Math.multiplyExact(secExpiry, 1000L);
    check(millis > 0L, "饱和秒数换算为毫秒不得溢出: " + millis);

    // 6. upsertTitleMeta clamps Long.MAX_VALUE to MAX_SAFE_EXPIRES_AT_SEC in SQLite.
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      L014TitleMetaGuard.upsertTitleMeta(conn, 1L, "Title_Cap", List.of("EVT_A"), Long.MAX_VALUE);
      long stored =
          queryLong(
              conn,
              "SELECT expires_at FROM character_quest_title_meta WHERE character_id=1 AND title_id='Title_Cap'");
      check(
          stored == maxSafe,
          "upsertTitleMeta 写入数据库的饱和值必须严格等于 MAX_SAFE_EXPIRES_AT_SEC，实际=" + stored);
    }
    System.out.println("PASS L014TitleMetaGuard 全路径饱和上限严格对齐 TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-title-sync-meta-guard-");
    try {
      testPreExpiryProbeDoesNotBlockExpiryAndNoPartialStatusBundle();
      testOuterWriteTxnReuseAndRollbackSafety(tempDir);
      testClockRollbackAndBoundedLruEviction();
      testTitleMetaGuardMaxSafeExpiryAlignment();
      System.out.println("ALL L014 TITLE SYNC AND META GUARD TESTS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
