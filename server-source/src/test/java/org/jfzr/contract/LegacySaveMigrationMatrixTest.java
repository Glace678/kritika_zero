// Two clean starts per historical save. Never use a live player database here.
package org.jfzr.contract;

import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.captureIndexes;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.checkStableIndexes;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.deleteDbFiles;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.hasColumn;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.loadFixtureSql;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.queryLong;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.queryString;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.require;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.seedFixture;
import static org.jfzr.contract.L124LegacySchemaCompatMatrixTest.verifyBagUpgrade;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.MailService;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.pvp.PvpMatchService;

public final class LegacySaveMigrationMatrixTest {
  private static final long MAX_ELAPSED_MS = 20_000L;

  private enum Expectation {
    MISSING_CASH_OPTIONS,
    INCOMPLETE_ITEM_SCHEMA,
    ARCHIVED_CASH,
    LOSSLESS_PASS
  }

  private record FixtureSpec(
      String id,
      String fileName,
      Expectation expectation,
      String sampleLogin,
      long sampleCharId) {}

  private record AssetSnapshot(
      long accounts,
      long characters,
      long totalGold,
      long totalDia,
      long totalExp,
      long totalCashPoint,
      Set<Long> itemSerials,
      Set<String> completedQuests,
      long mailCount,
      long mailGold,
      long guildCount,
      long guildMemberCount,
      long auctionListings,
      long auctionBids) {
    AssetSnapshot withCash(long cash) {
      return new AssetSnapshot(accounts, characters, totalGold, totalDia, totalExp, cash,
          itemSerials, completedQuests, mailCount, mailGold, guildCount, guildMemberCount,
          auctionListings, auctionBids);
    }
  }

  private static final List<FixtureSpec> MATRIX =
      List.of(
          new FixtureSpec("v01", "l124_v01_bare_genesis.sql",
              Expectation.MISSING_CASH_OPTIONS, "v01_genesis_acc", 101L),
          new FixtureSpec("v02", "l124_v02_legacy_inventory_and_equip.sql",
              Expectation.LOSSLESS_PASS, "v02_inv_acc", 201L),
          new FixtureSpec("v03", "l124_v03_legacy_quest_and_slim_iteminfo.sql",
              Expectation.INCOMPLETE_ITEM_SCHEMA, "v03_quest_acc", 301L),
          new FixtureSpec("v04", "l124_v04_legacy_cash_shop_and_vip.sql",
              Expectation.ARCHIVED_CASH, "v04_vip_acc1", 401L),
          new FixtureSpec("v05", "l124_v05_mail_and_guild.sql",
              Expectation.LOSSLESS_PASS, "v05_guild_leader", 501L),
          new FixtureSpec("v06", "l124_v06_auction_and_pvp_legacy_constraints.sql",
              Expectation.LOSSLESS_PASS, "v06_seller", 601L),
          new FixtureSpec("v07", "l124_v07_gameplay_and_returnee.sql",
              Expectation.LOSSLESS_PASS, "v07_returnee_acc", 701L),
          new FixtureSpec("v08", "l124_v08_missing_p8_p9_p12_ext_tables.sql",
              Expectation.LOSSLESS_PASS, "v08_pre_ext_acc", 801L),
          new FixtureSpec("v09", "l124_v09_legacy_nulls_empty_and_old_indexes.sql",
              Expectation.LOSSLESS_PASS, "v09_boundary_acc", 901L),
          new FixtureSpec("v10", "l124_v10_full_veteran_current.sql",
              Expectation.LOSSLESS_PASS, "v10_veteran_alpha", 1001L));

  private LegacySaveMigrationMatrixTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    String resourceRoot = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l124-legacy-compat-");
    int passCount = 0;
    int diagCount = 0;
    try {
      verifyBagUpgrade(workDir, "l124_v02_legacy_inventory_no_tab_pr1528.sql", 26, 0);
      verifyBagUpgrade(workDir, "l124_v10_modern_inventory_with_tab.sql", 4, 2);
      for (FixtureSpec spec : MATRIX) {
        boolean losslessPass = runFixture(workDir, resourceRoot, spec);
        if (losslessPass) {
          passCount++;
        } else {
          diagCount++;
        }
      }
    } finally {
      deleteWorkDir(workDir);
    }
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    require(passCount == 7 && diagCount == 3, "expected 7 lossless saves, 2 missing inputs and 1 cash archive");
    require(
        elapsedMs <= MAX_ELAPSED_MS,
        "matrix runtime exceeded budget: " + elapsedMs + "ms > " + MAX_ELAPSED_MS + "ms");
    System.out.printf(
        "L124_COMPAT_MATRIX_OK: total=%d lossless_pass=%d diag_known=%d elapsed_ms=%d%n",
        MATRIX.size(), passCount, diagCount, elapsedMs);
  }

  private static boolean runFixture(Path workDir, String resourceRoot, FixtureSpec spec)
      throws Exception {
    long t0 = System.nanoTime();
    Path dbFile = workDir.resolve(spec.id() + ".db");
    String sql = loadFixtureSql(spec.fileName());
    try (Database db = new Database(dbFile.toString())) {
      seedFixture(db, sql);
      AssetSnapshot before = captureAssets(db);
      if (spec.expectation() == Expectation.MISSING_CASH_OPTIONS
          || spec.expectation() == Expectation.INCOMPLETE_ITEM_SCHEMA) {
        verifyKnownStartupFailure(db, resourceRoot, spec, before, t0);
        return false;
      }
      runUpgradePass(db, resourceRoot, spec.sampleCharId());
      checkIntegrity(db, spec.id() + "/pass1");
      AssetSnapshot afterPass1 = captureAssets(db);
      checkAssets(db, spec, before, afterPass1);
      checkDaoReads(db, spec, afterPass1);
      Set<String> indexesPass1 = captureIndexes(db);

      runUpgradePass(db, resourceRoot, spec.sampleCharId());
      checkIntegrity(db, spec.id() + "/pass2");
      AssetSnapshot afterPass2 = captureAssets(db);
      require(
          afterPass1.equals(afterPass2),
          spec.id() + " Pass 2 asset drift: pass1=" + afterPass1 + " pass2=" + afterPass2);
      Set<String> indexesPass2 = captureIndexes(db);
      return checkStableUpgrade(db, spec, indexesPass1, indexesPass2, t0);
    } finally {
      deleteDbFiles(dbFile);
    }
  }

  private static void verifyKnownStartupFailure(
      Database db, String resourceRoot, FixtureSpec spec, AssetSnapshot before, long t0)
      throws Exception {
    db.applySchema();
    SoloQuality.activate(db);
    EquipmentMigration.apply(db, resourceRoot);
    applyGameplayBaseDdl(db);
    Throwable caught = null;
    try {
      FeatureSchema.apply(db, resourceRoot);
    } catch (RuntimeException expected) {
      caught = expected;
    }
    require(caught != null, spec.id() + " expected FeatureSchema failure");
    String chain = rootCauseChain(caught);
    if (spec.expectation() == Expectation.MISSING_CASH_OPTIONS) {
      require(
          chain.contains("no such table: CashOptionTable"),
          spec.id() + " expected missing CashOptionTable, got: " + chain);
    } else {
      require(
          chain.contains("no such column"),
          spec.id() + " expected slim ItemInfo missing column, got: " + chain);
    }
    checkIntegrity(db, spec.id() + "/after-rollback");
    AssetSnapshot after = captureAssets(db);
    require(before.equals(after), spec.id() + " failed rollback must preserve assets");
    long ms = (System.nanoTime() - t0) / 1_000_000L;
    System.out.printf(
        "[DIAG-KNOWN] %s (%s) time_ms=%d cause=%s%n", spec.id(), spec.fileName(), ms, chain);
  }

  private static void runUpgradePass(Database db, String resourceRoot, long sampleCharId)
      throws Exception {
    db.applySchema();
    SoloQuality.activate(db);
    EquipmentMigration.apply(db, resourceRoot);
    applyGameplayBaseDdl(db);
    FeatureSchema.apply(db, resourceRoot);
    Phase9Auction.installSchema(db);
    P12ContentCatalogDao.applyContentSchema(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
      PvpMatchService.ensureSchema(conn);
    }
    new BankService(db).initialize(sampleCharId, 0);
  }

  private static void applyGameplayBaseDdl(Database db) throws Exception {
    executeClasspathSql(db, "/gameplay_defaults.sql");
    executeClasspathSql(db, "/quest_auxiliary_defaults.sql");
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0 CHECK(base_spent>=0),"
              + "membership_spent INTEGER NOT NULL DEFAULT 0 CHECK(membership_spent>=0))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
              + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
              + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
              + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
              + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
              + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
              + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
              + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
              + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      stmt.execute("CREATE INDEX IF NOT EXISTS idx_guild_member_guild ON guild_member(guild_id)");
    }
  }

  private static void executeClasspathSql(Database db, String resourcePath) throws Exception {
    try (InputStream in = LegacySaveMigrationMatrixTest.class.getResourceAsStream(resourcePath)) {
      require(in != null, "missing classpath SQL resource: " + resourcePath);
      seedFixture(db, new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static void checkIntegrity(Database db, String tag)
      throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
        require(rs.next() && "ok".equalsIgnoreCase(rs.getString(1)), tag + " integrity_check failed");
      }
      try (ResultSet fk = stmt.executeQuery("PRAGMA foreign_key_check")) {
        if (fk.next()) {
          throw new AssertionError(
              tag + " foreign_key_check violation on table=" + fk.getString(1));
        }
      }
    }
  }

  private static void checkAssets(
      Database db, FixtureSpec spec, AssetSnapshot before, AssetSnapshot after)
      throws SQLException {
    if (spec.expectation() == Expectation.ARCHIVED_CASH) {
      require(before.totalCashPoint() == 12_000L, "v04 before cash_point must be 12000");
      require(after.totalCashPoint() == 0L, "v04 after cash_point must be cleared to 0");
      long archived = queryLong(db, "SELECT COALESCE(SUM(old_point),0) FROM cash_point_reset");
      long archivedRows = queryLong(db, "SELECT COUNT(*) FROM cash_point_reset");
      String marker = queryString(db, "SELECT v FROM feature_state WHERE k='cash_reset_v1'");
      require(archived == 12_000L, "v04 cash_point_reset sum must be 12000, got " + archived);
      require(archivedRows == 2L, "v04 cash_point_reset row count must be 2, got " + archivedRows);
      require("done".equals(marker), "v04 cash_reset_v1 marker must be 'done', got " + marker);
      var normalizedBefore = before.withCash(0);
      require(
          normalizedBefore.equals(after),
          "v04 non-cash assets drifted: before=" + normalizedBefore + " after=" + after);
      return;
    }
    require(
        before.equals(after),
        spec.id() + " asset conservation failed: before=" + before + " after=" + after);
  }

  private static void checkDaoReads(
      Database db, FixtureSpec spec, AssetSnapshot expected) throws Exception {
    CharacterDao charDao = new CharacterDao(db);
    List<CharacterDao.Character> chars = charDao.listByLogin(spec.sampleLogin());
    require(!chars.isEmpty(), spec.id() + " CharacterDao.listByLogin returned empty");

    QuestDao questDao = new QuestDao(db);
    List<String> history = questDao.completedHistory(spec.sampleCharId());
    List<QuestDao.State> active = questDao.statesOf(spec.sampleCharId());
    require(history != null && active != null, spec.id() + " QuestDao returned null");

    MailService mailService = new MailService(db);
    List<MailService.Message> mails = mailService.list(spec.sampleCharId());
    require(mails != null, spec.id() + " MailService.list returned null");
    if (expected.mailCount() > 0 && spec.sampleCharId() == 501L) {
      require(!mails.isEmpty(), spec.id() + " expected non-empty mailbox for sample character");
    }
  }

  private static boolean checkStableUpgrade(
      Database db, FixtureSpec spec, Set<String> pass1, Set<String> pass2, long t0)
      throws SQLException {
    long ms = (System.nanoTime() - t0) / 1_000_000L;
    if (spec.id().equals("v02")) {
      require(pass1.contains("idx_inventory_bag_slots"), "v02 first startup lacks the bag-slot index");
    }
    checkStableIndexes(pass1, pass2, spec.id());

    verifyEraSpecificInvariants(db, spec.id());
    if (spec.expectation() == Expectation.ARCHIVED_CASH) {
      System.out.printf(
          "[DIAG-KNOWN] %s (%s) time_ms=%d cash_point=12000->0 archived=12000 pass2_idempotent=ok%n",
          spec.id(), spec.fileName(), ms);
      return false;
    }
    System.out.printf(
        "[PASS] %s (%s) time_ms=%d indexes=%d%n", spec.id(), spec.fileName(), ms, pass2.size());
    return true;
  }

  private static void verifyEraSpecificInvariants(Database db, String id) throws SQLException {
    if ("v06".equals(id)) {
      String bidsDdl =
          queryString(db, "SELECT sql FROM sqlite_master WHERE type='table' AND name='auction_bids'");
      require(bidsDdl != null && bidsDdl.contains("'EXPIRED'"), "v06 auction_bids CHECK not upgraded");
      require(
          hasColumn(db, "pvp_player_rating", "peak_rating"),
          "v06 pvp_player_rating.peak_rating missing after upgrade");
    } else if ("v08".equals(id)) {
      require(tableExists(db, "p8_bank_account"), "v08 p8_bank_account not created");
      require(tableExists(db, "auction_listings"), "v08 auction_listings not created");
      require(tableExists(db, "p12_content_item_price"), "v08 p12_content_item_price not created");
    } else if ("v09".equals(id)) {
      Set<String> indexes = captureIndexes(db);
      require(indexes.contains("idx_character_active_name"), "v09 idx_character_active_name missing");
      require(indexes.contains("idx_legacy_v09_char_acc"), "v09 legacy char index dropped");
      require(indexes.contains("idx_legacy_v09_inv_char"), "v09 legacy inv index dropped");
    }
  }

  private static AssetSnapshot captureAssets(Database db) throws SQLException {
    long accounts = queryIfTableExists(db, "account", "SELECT COUNT(*) FROM account");
    long characters = queryIfTableExists(db, "game_character", "SELECT COUNT(*) FROM game_character");
    long gold = queryIfTableExists(db, "game_character", "SELECT COALESCE(SUM(gold),0) FROM game_character");
    long dia = queryIfTableExists(db, "game_character", "SELECT COALESCE(SUM(dia),0) FROM game_character");
    long exp = queryIfTableExists(db, "game_character", "SELECT COALESCE(SUM(exp),0) FROM game_character");
    long cash = queryIfTableExists(db, "account", "SELECT COALESCE(SUM(cash_point),0) FROM account");
    Set<Long> serials = queryLongSetIfTableExists(db, "character_inventory", "SELECT item_serial FROM character_inventory");
    Set<String> quests =
        queryStringSetIfTableExists(
            db, "character_quest_history", "SELECT character_id || ':' || quest_id FROM character_quest_history");
    long mails = queryIfTableExists(db, "track2_mail", "SELECT COUNT(*) FROM track2_mail");
    long mailGold = queryIfTableExists(db, "track2_mail", "SELECT COALESCE(SUM(gold),0) FROM track2_mail");
    long guilds = queryIfTableExists(db, "game_guild", "SELECT COUNT(*) FROM game_guild");
    long members = queryIfTableExists(db, "guild_member", "SELECT COUNT(*) FROM guild_member");
    long listings = queryIfTableExists(db, "auction_listings", "SELECT COUNT(*) FROM auction_listings");
    long bids = queryIfTableExists(db, "auction_bids", "SELECT COUNT(*) FROM auction_bids");
    return new AssetSnapshot(
        accounts, characters, gold, dia, exp, cash, serials, quests, mails, mailGold, guilds,
        members, listings, bids);
  }

  private static String resolveResourceRoot(String[] args) {
    if (args.length > 0 && !args[0].isBlank()) {
      return Path.of(args[0]).toAbsolutePath().normalize().toString();
    }
    for (Path candidate : List.of(Path.of("resource-minimal"), Path.of("../resource-minimal"))) {
      if (Files.isDirectory(candidate)) {
        return candidate.toAbsolutePath().normalize().toString();
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize().toString();
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryIfTableExists(Database db, String table, String sql) throws SQLException {
    return tableExists(db, table) ? queryLong(db, sql) : 0L;
  }

  private static Set<Long> queryLongSetIfTableExists(Database db, String table, String sql)
      throws SQLException {
    Set<Long> out = new TreeSet<>();
    if (!tableExists(db, table)) {
      return out;
    }
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        out.add(rs.getLong(1));
      }
    }
    return out;
  }

  private static Set<String> queryStringSetIfTableExists(Database db, String table, String sql)
      throws SQLException {
    Set<String> out = new TreeSet<>();
    if (!tableExists(db, table)) {
      return out;
    }
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        out.add(rs.getString(1));
      }
    }
    return out;
  }

  private static String rootCauseChain(Throwable error) {
    StringBuilder sb = new StringBuilder();
    Throwable cur = error;
    while (cur != null) {
      if (sb.length() > 0) {
        sb.append(" -> ");
      }
      sb.append(cur.getClass().getSimpleName()).append(": ").append(cur.getMessage());
      cur = cur.getCause();
    }
    return sb.toString();
  }

  private static void deleteWorkDir(Path dir) throws Exception {
    try (var stream = Files.list(dir)) {
      for (Path p : stream.toList()) {
        Files.deleteIfExists(p);
      }
    }
    Files.deleteIfExists(dir);
  }

}
