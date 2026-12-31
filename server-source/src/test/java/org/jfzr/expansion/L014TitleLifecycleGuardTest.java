// 【模块职责】验证 L014TitleMetaGuard 与 L014TitleSyncCoordinator 的 fail-closed 写入守卫、0x23B5 过滤与 0x9484 即时卸载。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，复现 Probe 5 反例并验证防抖与战力刷新。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.expansion.l014.L014TitleMetaGuard;
import org.jfzr.expansion.l014.L014TitleSyncCoordinator;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleSnapshotProjector;
import org.jfzr.protocol.StatusBundleCodec;

public final class L014TitleLifecycleGuardTest {
  private static final long BASE_NOW = 1_760_000_000L;

  private static final String XML_PERM =
      "<item><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"100\"/></item>"
          + "</Status></item>";

  private static final String XML_TIMED_HOURS_12 =
      "<item><PeriodOption><Hours>12</Hours>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"90\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"Strength\"/><value value=\"10\"/></item>"
          + "</Status></item>";

  private static final String XML_TIMED_7_DAYS =
      "<item><PeriodOption><Days value=\"7\"/>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"80\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"20\"/></item>"
          + "</Status></item>";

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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -999L;
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account TEXT, name TEXT, delete_at TEXT)");
    exec(db, "INSERT INTO game_character(id, account, name, delete_at) VALUES(1, 'acc1', 'Hero', NULL)");
    exec(
        db,
        "CREATE TABLE quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        db,
        "CREATE TABLE p4_selected_title("
            + "character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
            + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
            + "PRIMARY KEY(character_id, slot),"
            + "UNIQUE(character_id, oid))");
    exec(
        db,
        "CREATE TABLE TitleSubGroupInfo(row_id INT, Id TEXT, TitleList TEXT, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE TitleGroupInfo(row_id INT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES(1,'SG_1',"
            + "'Title_Perm|Title_Hours12|Title_7Days|Title_3600Sec|Title_Neg1|Title_Expired',"
            + "'Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO TitleGroupInfo VALUES(1,'G_1','SG_1','Title/TitleGroupInfo_CN.xml')");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void insertTitle(Database db, String titleId, String xml) throws Exception {
    try (Connection conn = db.open();
        var defPs =
            conn.prepareStatement(
                "INSERT INTO quest_title_definition(title_id, definition_xml) VALUES(?,?)");
        var ownPs =
            conn.prepareStatement(
                "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
                    + " VALUES(1, ?, 'Q_L014')")) {
      defPs.setString(1, titleId);
      defPs.setString(2, xml);
      defPs.executeUpdate();
      ownPs.setString(1, titleId);
      ownPs.executeUpdate();
    }
  }

  private static void testProbe5NegativeNeverPromotesToPermanent(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("probe5-neg-conflict.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Neg1", XML_PERM);
      insertTitle(db, "Title_Perm", XML_PERM);
      insertTitle(db, "Title_7Days", XML_TIMED_7_DAYS);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Neg1', '', -1)");

      try (Connection conn = db.open()) {
        // Attempt conflict update with permanent (0) and timed (+7d) definitions.
        check(
            L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Neg1", XML_PERM, BASE_NOW),
            "永久定义写入应执行守卫 SQL");
        check(
            queryLong(
                    db,
                    "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_Neg1'")
                == -1L,
            "Probe 5: 已损坏的 expires_at=-1 冲突更新永久定义时绝不能升格为 0");

        check(
            L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Neg1", XML_TIMED_7_DAYS, BASE_NOW),
            "限时定义写入应执行守卫 SQL");
        check(
            queryLong(
                    db,
                    "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_Neg1'")
                == -1L,
            "Probe 5: 已损坏的 expires_at=-1 冲突更新限时定义时仍应保持 fail-closed 负值");

        // Verify valid permanent + valid timed upgrade/extension still work.
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Perm", XML_PERM, BASE_NOW);
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Perm", XML_TIMED_7_DAYS, BASE_NOW);
        check(
            queryLong(
                    db,
                    "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_Perm'")
                == 0L,
            "合法永久称号 0 遇限时定义应保留永久 0");

        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_7Days", XML_TIMED_7_DAYS, BASE_NOW);
        long firstExpiry =
            queryLong(
                db, "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_7Days'");
        check(firstExpiry == BASE_NOW + 7L * 86_400L, "7 天限时称号应写入精确到期时间戳");

        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_7Days", XML_PERM, BASE_NOW);
        check(
            queryLong(
                    db,
                    "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_7Days'")
                == 0L,
            "合法正值限时称号冲突更新为永久 0 时应正常升级为永久");
      }
      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_Neg1", BASE_NOW),
          "expires_at=-1 称号必须保持非活跃态");
    }
    System.out.println("PASS Probe 5: expires_at=-1 绝不升格为永久 0，合法永久/限时冲突行为正常");
  }

  private static void testNonStandardPeriodOptionFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("probe5-hours12.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Hours12", XML_TIMED_HOURS_12);

      long parsed = L014TitleMetaGuard.parsePeriodExpiry(XML_TIMED_HOURS_12, BASE_NOW);
      check(
          parsed == L014TitleMetaGuard.MISSING_TIMED_EXPIRY,
          "<PeriodOption><Hours>12</Hours></PeriodOption> 必须 fail-closed 返回 -1，禁止兜底 +7 天");

      try (Connection conn = db.open()) {
        boolean written =
            L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Hours12", XML_TIMED_HOURS_12, BASE_NOW);
        check(!written, "不可识别的非空 PeriodOption 必须拒写 character_quest_title_meta");
      }
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM character_quest_title_meta WHERE title_id='Title_Hours12'")
              == 0L,
          "拒写后数据库不得残留 +7 天或任何元数据行");
      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_Hours12", BASE_NOW),
          "缺失元数据的 <Hours>12</Hours> 称号必须保持 fail-closed 不可用");
    }
    System.out.println("PASS 非标准 <Hours>12</Hours> 严格 fail-closed 拒写，无 +7 天兜底");
  }

  private static void testUnified0x23B5FiltersExpiredAndEncodesRealExpiry(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("sync-0x23b5.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Perm", XML_PERM);
      insertTitle(db, "Title_3600Sec", XML_TIMED_3600_SEC);
      insertTitle(db, "Title_Expired", XML_TIMED_7_DAYS);
      insertTitle(db, "Title_Hours12", XML_TIMED_HOURS_12);
      insertTitle(db, "Title_Neg1", XML_PERM);

      try (Connection conn = db.open()) {
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Perm", XML_PERM, BASE_NOW);
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_3600Sec", XML_TIMED_3600_SEC, BASE_NOW);
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Hours12", XML_TIMED_HOURS_12, BASE_NOW);
      }
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Expired', '', "
              + (BASE_NOW - 10L)
              + "),(1, 'Title_Neg1', '', -1)");

      List<Packet> packets =
          L014TitleSyncCoordinator.buildActiveTitlePackets(db, 1L, BASE_NOW + 60L);
      check(
          packets.size() == 2,
          "0x23B5 必须过滤已过期/缺元数据/负时间戳称号，仅保留 2 个有效称号，实际=" + packets.size());
      for (Packet pkt : packets) {
        check(pkt.opcode() == L014TitleSyncCoordinator.OPCODE_ACTIVE_TITLE, "包操作码必须为 0x23B5");
      }

      long timedExpiryMicros = extractTrailingExpirationMicros(packets.get(1).body());
      long expectedMicros = RoleSnapshotProjector.appleMicrosFromEpochSec(BASE_NOW + 3600L);
      check(
          timedExpiryMicros == expectedMicros
              && timedExpiryMicros != RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS,
          "限时称号 0x23B5 必须填充真实微秒 ExpirationTime，不得硬编码永久时间");
    }
    System.out.println("PASS 0x23B5 统一同步过滤过期/缺元数据称号并填充真实微秒到期时间");
  }

  private static void testHandle0x9484ImmediateUnequipDebounceAndCombatPower(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("sync-0x9484.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Perm", XML_PERM);
      insertTitle(db, "Title_3600Sec", XML_TIMED_3600_SEC);
      try (Connection conn = db.open()) {
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_Perm", XML_PERM, BASE_NOW);
        L014TitleMetaGuard.saveTitleMeta(conn, 1L, "Title_3600Sec", XML_TIMED_3600_SEC, BASE_NOW);
      }

      TitleSelection.setAt(db, 1L, 0, "Title_Perm", BASE_NOW);
      TitleSelection.setAt(db, 1L, 1, "Title_3600Sec", BASE_NOW);

      Map<String, Double> beforeBonuses = TitleSelection.bonusesAt(db, 1L, BASE_NOW + 100L);
      double powerBefore = PlayerStatusCalculator.zenithPower(beforeBonuses);

      L014TitleSyncCoordinator coordinator = new L014TitleSyncCoordinator();
      long expireNow = BASE_NOW + 3600L;

      // 1. Immediate prune via Connection overload on 0x9484.
      L014TitleSyncCoordinator.ExpireSyncResult firstResult;
      try (Connection conn = db.open()) {
        firstResult = coordinator.handleTitleExpired0x9484(conn, 1L, expireNow);
      }
      check(!firstResult.throttled(), "首次 0x9484 不应被节流");
      check(
          firstResult.prunedTitleIds().equals(List.of("Title_3600Sec")),
          "0x9484 必须即时卸载过期槽位 Title_3600Sec");
      check(firstResult.packets().size() == 2, "0x9484 卸载后必须返回 8002 + 0x221A 两个同步帧");
      check(
          firstResult.packets().get(0).opcode() == L014TitleSyncCoordinator.OPCODE_SELECTED_TITLES,
          "第 1 帧必须为 0x1F42 (8002)");
      check(
          firstResult.packets().get(1).opcode() == L014TitleSyncCoordinator.OPCODE_STATUS_BUNDLE,
          "第 2 帧必须为 0x221A (8730)");

      var decoded8002 =
          RolePartialNativeCodec.decode(8002, firstResult.packets().get(0).body());
      check(decoded8002.opcode() == 8002, "8002 帧必须可被 RolePartialNativeCodec 正确解码");

      var decodedStatus = StatusBundleCodec.parse(firstResult.packets().get(1).body());
      double syncedAp =
          decodedStatus.values().getOrDefault(StatusBundleCodec.statusKey("AttackPower"), 0.0);
      check(Double.compare(syncedAp, 100.0) == 0, "0x221A 刷新后 AttackPower 必须回落至 100.0");

      double powerAfter = PlayerStatusCalculator.zenithPower(firstResult.activeBonuses());
      check(
          Double.compare(powerBefore, 150.0) == 0 && Double.compare(powerAfter, 100.0) == 0,
          "卸载过期称号后战力必须从 150.0 即时下降至 100.0");
      check(
          queryLong(db, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 1L,
          "数据库 p4_selected_title 必须仅剩 1 个未过期槽位");

      // 2. High-frequency forged 0x9484 within 5s debounce window must be throttled.
      L014TitleSyncCoordinator.ExpireSyncResult throttled =
          coordinator.handleTitleExpired0x9484(db, 1L, expireNow + 2L);
      check(
          throttled.throttled() && throttled.packets().isEmpty() && throttled.prunedTitleIds().isEmpty(),
          "5 秒防抖窗口内重复 0x9484 必须被节流且不下发同步帧");

      // 3. After debounce window with no expired slots left, must not trigger refresh storm.
      L014TitleSyncCoordinator.ExpireSyncResult noChange =
          coordinator.handleTitleExpired0x9484(db, 1L, expireNow + 10L);
      check(
          !noChange.throttled() && noChange.prunedTitleIds().isEmpty() && noChange.packets().isEmpty(),
          "无真实过期槽位被卸载时不得下发 8002/0x221A 刷新风暴");
    }
    System.out.println("PASS 0x9484 即时卸载、8002+0x221A 刷新、战力回落及 5 秒防抖全部通过");
  }

  private static long extractTrailingExpirationMicros(byte[] payload) {
    check(payload.length >= 8, "0x23B5 payload length insufficient");
    return new PacketReader(payload, payload.length - 8).u64();
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-title-lifecycle-guard-");
    try {
      testProbe5NegativeNeverPromotesToPermanent(tempDir);
      testNonStandardPeriodOptionFailClosed(tempDir);
      testUnified0x23B5FiltersExpiredAndEncodesRealExpiry(tempDir);
      testHandle0x9484ImmediateUnequipDebounceAndCombatPower(tempDir);
      System.out.println("ALL L014 TITLE LIFECYCLE GUARD TESTS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
