// 【模块职责】在独立内存 SQLite 里核对正常关卡奖励的提交、重复回执和存储故障回滚。
// 【上游入口与下游输出】直接走 StageClearRewards 的生产事务；不连接游戏或访问任何正式角色。
// 【线程模型与不变量】同一连接顺序执行；只有真实提交的奖励才可留下对应账本。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要为通过回归而更改关卡底值，或把假的经验库做成默认后备。
package org.jfzr.handler;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.jfzr.balance.StageLedger;

public final class StageClearRewardsRegression {
  private static final byte[] CLEAR = new byte[4];

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].startsWith("final-")) {
      var rules = org.jfzr.feature.DailyMissionRules.load(java.nio.file.Path.of(args[1]));
      var nativeRule = rules.rules().values().stream()
          .filter(r -> r.event() == org.jfzr.feature.DailyMissionRules.Event.STAGE_CLEAR)
          .findFirst().orElseThrow();
      exerciseDaily(rules, nativeRule, "registered XML", args[0].substring(6));
      return;
    }
    if (args.length == 1 && args[0].startsWith("postings-")) {
      checkPostings(args[0].substring("postings-".length()));
      return;
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("PRAGMA foreign_keys=ON");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      sql.execute("INSERT INTO game_character VALUES (7,100)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'training',0,7)");
      installLicenseSchema(db);
      var first = StageClearRewards.commit(db, 7, "run1", "training", "NORMAL", 2, CLEAR);
      if (!first.committed() || first.goldBefore() != 100 || first.goldAfter() != 107) {
        throw new AssertionError("Normal stage clear did not award seven gold");
      }
      var twice = StageClearRewards.commit(db, 7, "run1", "training", "NORMAL", 2, CLEAR);
      if (!twice.alreadyCleared() || twice.committed()) {
        throw new AssertionError("Repeated clear wrote another award");
      }
      retryTransientLicense(db);
      retryMissingReceipt(db);
      sql.execute("UPDATE StageInfo SET ClearExp=8");
      assertMissingXpRollsBack(db);
      if (scalar(db, "SELECT gold FROM game_character WHERE id=7") != 121
          || scalar(db, "SELECT count(*) FROM stage_clear_commit") != 3) {
        throw new AssertionError("A failed settlement left gold or a partial receipt");
      }
    }
    verifyAuthorityGate();
    verifyModeIsolationDeathAndStageFailGate();
    verifyG12ModeIsolationAndClearedSectors();
    verifyServerAuthoritativeClearTime();
    verifyServerAuthoritativeClearTimeEdgeCases();
    if (args.length == 1) {
      dailySettlement(java.nio.file.Path.of(args[0]).toRealPath());
    }
    crossPathIdempotency();
    verifyGoldCapBoundary();
    verifyJournalFailureRollback();
    verifyConcurrentClearSubmissions();
    System.out.println("PASS: credit, duplicate, XP rollback, missing receipt, failed license retry,"
        + " unified ledger, 32-bit gold cap, journal rollback, concurrency and monotonic clear time; each award once");
  }

  private static void checkPostings(String mode) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
      sql.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','2'),('progression.experience_multiplier','2')");
      sql.execute("CREATE TABLE character_exp_curve(level INT,required_exp INT)");
      sql.execute("INSERT INTO character_exp_curve VALUES(1,120),(2,80)");
      sql.execute("CREATE TABLE awarded(run TEXT PRIMARY KEY)");
      commitLedger(db, "setup");
      if (!mode.equals("ordinary")) {
        checkMissingPosting(db, mode);
      }
      commitLedger(db, "reward");
      long sum = scalar(db, "SELECT sum(amount) FROM p3_stage_posting WHERE run_id='reward'");
      long gold = scalar(db, "SELECT after_value FROM p3_stage_ledger WHERE run_id='reward' AND asset='GOLD'");
      long cap = scalar(db, "SELECT cap_delta FROM p3_stage_ledger WHERE run_id='reward' AND asset='XP'");
      if (!ledgerFrame(db).equals("1/4/8") || gold != 122 || cap != -7 || sum != 0) {
        throw new AssertionError("Wrong successful per-asset posting, XP cap or final gold");
      }
      System.out.println("PASS postings " + mode + " 1/4/8 gold=122 xp-cap=-7 sum=0");
    }
  }

  private static void checkMissingPosting(Connection db, String mode) throws Exception {
    String condition = switch (mode) {
      case "ledger" -> "p3_stage_ledger WHEN NEW.asset='GOLD'";
      case "player" -> "p3_stage_posting WHEN NEW.asset='GOLD' AND NEW.account='PLAYER'";
      case "world" -> "p3_stage_posting WHEN NEW.asset='GOLD' AND NEW.account='WORLD'";
      default -> throw new IllegalArgumentException(mode);
    };
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER skip BEFORE INSERT ON " + condition + " BEGIN SELECT RAISE(IGNORE); END");
      boolean rejected = false;
      try {
        commitLedger(db, "reward");
      } catch (SQLException failure) {
        rejected = failure.getMessage().contains("Missing settlement");
      }
      String snapshot = ledgerFrame(db);
      System.out.printf("observation %s rejected=%s receipt/ledger/postings=%s%n", mode, rejected, snapshot);
      if (!rejected || !snapshot.equals("0/0/0")) {
        throw new AssertionError("Normal transaction committed an incomplete settlement");
      }
      sql.execute("DROP TRIGGER skip");
    }
  }

  private static String ledgerFrame(Connection db) throws SQLException {
    return scalar(db, "SELECT count(*) FROM awarded WHERE run='reward'") + "/"
        + scalar(db, "SELECT count(*) FROM p3_stage_ledger WHERE run_id='reward'") + "/"
        + scalar(db, "SELECT count(*) FROM p3_stage_posting WHERE run_id='reward'");
  }

  private static void commitLedger(Connection db, String run) throws Exception {
    db.setAutoCommit(false);
    try (var receipt = db.prepareStatement("INSERT INTO awarded VALUES(?)")) {
      receipt.setString(1, run);
      receipt.executeUpdate();
      var before = new StageLedger.Wallet(100, 20, 30, 195);
      var after = new StageLedger.Wallet(122, 22, 31, 200);
      var nativeValue = new StageLedger.Native(3, 9, 5, 12);
      StageLedger.write(db, 7, run, before, after, nativeValue, 8, 2, 2, 1, 2);
      db.commit();
    } catch (Exception failure) {
      org.jfzr.data.dao.TransactionRollback.connection(db, failure);
      throw failure;
    } finally {
      db.setAutoCommit(true);
    }
  }

  private static void assertMissingXpRollsBack(Connection db) throws Exception {
    try {
      // This temporary DB intentionally has no progression table. Gold must not outlive that failure.
      StageClearRewards.commit(db, 7, "run2", "training", "NORMAL", 2, CLEAR);
      throw new AssertionError("Unavailable XP storage produced a success");
    } catch (SQLException expected) {
      if (expected.getMessage() == null || expected.getMessage().isBlank()) {
        throw new AssertionError("Storage cause missing", expected);
      }
    }
  }

  private static void dailySettlement(java.nio.file.Path resources) throws Exception {
    var original = org.jfzr.feature.DailyMissionRules.load(resources);
    org.jfzr.feature.DailyMissionDayBoundaryRegression.verify(original);
    var nativeRule = original.rules().values().stream()
        .filter(r -> r.event() == org.jfzr.feature.DailyMissionRules.Event.STAGE_CLEAR)
        .findFirst().orElseThrow(() -> new AssertionError("No supported original stage-clear rule"));
    exerciseDaily(original, nativeRule, "registered XML", null);
    var home = java.nio.file.Files.createTempDirectory("stage-clear-test-period-");
    var dir = home.resolve("Common/Database/DailyTodo");
    java.nio.file.Files.createDirectories(dir);
    try {
      String fixture = """
          <allm><DailyTodoInfo><item><Id value="Synthetic_Day_Clear"/><MissionType value="REPEAT"/>
          <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
          <ExcludeCondition><Enable value="false"/></ExcludeCondition>
          <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
          <StageConditions><item><key value="fixture_clear"/><value><ClearCount value="1"/></value></item>
          </StageConditions></CompleteCondition><CompleteReward><Gold value="1"/></CompleteReward>
          </item></DailyTodoInfo></allm>
          """;
      java.nio.file.Files.writeString(dir.resolve("DailyTodoInfo.xml"), fixture);
      java.nio.file.Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
      var day = org.jfzr.feature.DailyMissionRules.load(home);
      var rule = day.rules().get("Synthetic_Day_Clear");
      if (rule == null || rule.period() != org.jfzr.feature.DailyMissionRules.Period.DAY) {
        throw new AssertionError("Explicit synthetic DAY oracle was not loaded");
      }
      exerciseDaily(day, rule, "synthetic DAY, not commercial XML", null);
    } finally {
      for (var name : java.util.List.of("DailyTodoInfo.xml", "DailyTodoInfo_CN.xml")) {
        java.nio.file.Files.deleteIfExists(dir.resolve(name));
      }
      for (var folder : java.util.List.of(dir, dir.getParent(), dir.getParent().getParent(), home)) {
        java.nio.file.Files.deleteIfExists(folder);
      }
    }
  }

  private static void exerciseDaily(org.jfzr.feature.DailyMissionRules rules,
      org.jfzr.feature.DailyMissionRules.Rule rule, String source, String selectedFault) throws Exception {
    boolean once = rule.period() == org.jfzr.feature.DailyMissionRules.Period.ONCE;
    String period = once ? "ONCE" : "2026-01-01";
    String stage = rule.targets().containsKey("*") ? "fixture_clear" : rule.targets().keySet().iterator().next();
    var home = java.nio.file.Files.createTempDirectory("stage-clear-daily-");
    var file = home.resolve("fixture.sqlite");
    var rulesOn = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (var db = new org.jfzr.data.Database(file.toString(), rulesOn)) {
      var early = dailyService(db, rules, "2026-01-01T08:00:00Z");
      var later = dailyService(db, rules, "2026-01-02T08:00:00Z");
      try (var connection = db.open(); var sql = connection.createStatement()) {
        installDailyFixture(connection, stage, rule.id(), once);
        sql.execute("CREATE TRIGGER block_daily BEFORE INSERT ON p4_daily_counter"
            + " BEGIN SELECT RAISE(ABORT,'temporary daily storage failure'); END");
        assertCounterFailure(connection, stage, early);
        expectTotals(connection, 100, 0);
        if (scalar(connection, "SELECT count(*) FROM character_stage_clear") != 0
            || scalar(connection, "SELECT count(*) FROM p4_daily_evidence") != 0) {
          throw new AssertionError("Failed daily record leaked a license or a consumed event");
        }
        sql.execute("DROP TRIGGER block_daily");
        verifyFinalClearFaults(connection, stage, early, selectedFault);
        var good = StageClearRewards.commit(connection, 7, "daily_retry", stage, "NORMAL", 2, CLEAR, early);
        if (!good.committed()) {
          throw new AssertionError("The actual daily retry was not committed");
        }
      }
      try (var reopened = db.open()) {
        var repeat = StageClearRewards.commit(reopened, 7, "daily_retry", stage, "NORMAL", 2, CLEAR, later);
        if (!repeat.alreadyCleared()
            || scalar(reopened, "SELECT sum(count) FROM p4_daily_counter WHERE period='" + period + "'") != 1
            || scalar(reopened, "SELECT count(*) FROM p4_daily_counter WHERE period='2026-01-02'") != 0
            || scalar(reopened, "SELECT count(*) FROM p4_daily_evidence") != 1
            || scalar(reopened, "SELECT count(*) FROM character_stage_clear") != 1) {
          throw new AssertionError("Duplicate clear changed the source-day progress, license or evidence");
        }
        expectTotals(reopened, 107, 1);
      }
      System.out.println("PASS: " + source + " stage-clear rule=" + rule.id()
          + " SQLite write retry gave one reward and one source-day counter; next-day repeat gave zero");
    } finally {
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        java.nio.file.Files.deleteIfExists(home.resolve("fixture.sqlite" + suffix));
      }
      java.nio.file.Files.deleteIfExists(home);
    }
  }

  private static void verifyFinalClearFaults(Connection db, String stage,
      org.jfzr.feature.DailyMissionService daily, String selected) throws Exception {
    var modes = selected == null
        ? java.util.List.of("receipt-deleted", "receipt-rewritten", "gold-rewritten", "daily-removes-receipt")
        : java.util.List.of(selected);
    for (String mode : modes) {
      verifyFinalClearFault(db, stage, daily, mode);
    }
  }

  private static void verifyFinalClearFault(Connection db, String stage,
      org.jfzr.feature.DailyMissionService daily, String mode) throws Exception {
    String trigger = switch (mode) {
      case "receipt-deleted" -> "AFTER INSERT ON stage_clear_commit"
          + " BEGIN DELETE FROM stage_clear_commit WHERE character_id=7 AND run_id=NEW.run_id; END";
      case "receipt-rewritten" -> "AFTER INSERT ON stage_clear_commit"
          + " BEGIN UPDATE stage_clear_commit SET clear_gold=900 WHERE character_id=7 AND run_id=NEW.run_id; END";
      case "gold-rewritten" -> "AFTER UPDATE OF gold ON game_character WHEN NEW.id=7"
          + " BEGIN UPDATE game_character SET gold=777 WHERE id=7; END";
      case "daily-removes-receipt" -> "AFTER INSERT ON p4_daily_evidence"
          + " BEGIN DELETE FROM stage_clear_commit WHERE character_id=7 AND run_id='daily_retry'; END";
      default -> throw new IllegalArgumentException(mode);
    };
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER final_clear_fault " + trigger);
      expectFinalClearFailure(db, stage, daily, mode);
      expectTotals(db, 100, 0);
      if (scalar(db, "SELECT count(*) FROM character_stage_clear") != 0
          || scalar(db, "SELECT count(*) FROM character_stage_license WHERE difficulty='HARD'") != 0
          || scalar(db, "SELECT count(*) FROM p4_daily_evidence") != 0
          || scalar(db, "SELECT count(*) FROM p4_daily_counter") != 0) {
        throw new AssertionError("Final storage fault left a permit, progress or event");
      }
      sql.execute("DROP TRIGGER final_clear_fault");
      System.out.println("FINAL_CLEAR_FAULT " + mode + " gold/receipt/permit/daily rollback");
    }
  }

  private static void expectFinalClearFailure(Connection db, String stage,
      org.jfzr.feature.DailyMissionService daily, String mode) throws Exception {
    try {
      StageClearRewards.commit(db, 7, "daily_retry", stage, "NORMAL", 2, CLEAR, daily);
      throw new AssertionError("A final stage-clear write reported success: " + mode);
    } catch (SQLException expected) {
      if (!expected.getMessage().contains("Stage-clear")) {
        throw expected;
      }
    }
  }

  private static void assertCounterFailure(Connection connection, String stage,
      org.jfzr.feature.DailyMissionService early) throws Exception {
    try {
      StageClearRewards.commit(connection, 7, "daily_retry", stage, "NORMAL", 2, CLEAR, early);
      throw new AssertionError("A failed daily write reported a successful clear");
    } catch (SQLException expected) {
      if (!expected.getMessage().contains("temporary daily storage failure")) {
        throw expected;
      }
    }
  }

  private static org.jfzr.feature.DailyMissionService dailyService(org.jfzr.data.Database db,
      org.jfzr.feature.DailyMissionRules rules, String instant) {
    return new org.jfzr.feature.DailyMissionService(db, rules,
        java.time.Clock.fixed(java.time.Instant.parse(instant), java.time.ZoneOffset.UTC));
  }

  private static void installDailyFixture(Connection db, String stage, String mission, boolean once)
      throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)");
      sql.execute("INSERT INTO game_character VALUES(7,100)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClearExp INTEGER,ClearGold INTEGER)");
      installLicenseSchema(db);
      sql.execute("CREATE TABLE p4_daily_mission(owner INTEGER,mission TEXT,period TEXT,claimed_at INTEGER,"
          + "PRIMARY KEY(owner,mission,period))");
      sql.execute("CREATE TABLE p4_daily_counter(owner INTEGER,mission TEXT,period TEXT,target TEXT,count INTEGER,"
          + "PRIMARY KEY(owner,mission,period,target))");
      sql.execute("CREATE TABLE p4_daily_evidence(owner INTEGER,event_id TEXT,PRIMARY KEY(owner,event_id))");
    }
    try (var stageRow = db.prepareStatement("INSERT INTO StageInfo VALUES(4,?,0,7)");
        var rank = db.prepareStatement("INSERT INTO stage_difficulty_rule VALUES(?,?)");
        var license = db.prepareStatement("INSERT INTO character_stage_license VALUES(7,?,'NORMAL',99,0,'test')");
        var row = db.prepareStatement("INSERT INTO p4_daily_mission VALUES(7,?,?,NULL)")) {
      stageRow.setString(1, stage);
      stageRow.executeUpdate();
      for (String difficulty : java.util.List.of("NORMAL", "HARD")) {
        rank.setString(1, stage);
        rank.setString(2, difficulty);
        rank.executeUpdate();
      }
      license.setString(1, stage);
      license.executeUpdate();
      for (String day : once ? java.util.List.of("ONCE") : java.util.List.of("2026-01-01", "2026-01-02")) {
        row.setString(1, mission);
        row.setString(2, day);
        row.executeUpdate();
      }
    }
  }

  private static void installLicenseSchema(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
      sql.execute("CREATE TABLE stage_difficulty_rule(stage_id TEXT,difficulty TEXT)");
      sql.execute("CREATE TABLE character_stage_clear(character_id INTEGER,run_id TEXT,stage_id TEXT,"
          + "difficulty TEXT,next_difficulty TEXT,PRIMARY KEY(character_id,run_id))");
      sql.execute("CREATE TABLE character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT,"
          + "oid INTEGER UNIQUE,license_type INTEGER,source TEXT,PRIMARY KEY(character_id,stage_id,difficulty))");
      sql.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1),('HARD',2)");
      sql.execute("INSERT INTO StageInfo VALUES(2,'retry-stage',0,7)");
      sql.execute("INSERT INTO stage_difficulty_rule VALUES('retry-stage','NORMAL'),('retry-stage','HARD')");
      sql.execute("INSERT INTO character_stage_license VALUES(7,'retry-stage','NORMAL',1,0,'test-origin')");
    }
  }

  private static void retryTransientLicense(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER block_license BEFORE INSERT ON character_stage_clear"
          + " BEGIN SELECT RAISE(ABORT,'temporary fixture write refusal'); END");
      expectStorageFailure(db, "retry-license", "retry-stage");
      expectTotals(db, 107, 1);
      sql.execute("DROP TRIGGER block_license");
      sql.execute("CREATE TRIGGER skip_grant BEFORE INSERT ON character_stage_license"
          + " WHEN NEW.difficulty='HARD' BEGIN SELECT RAISE(IGNORE); END");
      expectStorageFailure(db, "retry-license", "retry-stage");
      expectTotals(db, 107, 1);
      if (scalar(db, "SELECT count(*) FROM character_stage_clear") != 0) {
        throw new AssertionError("Skipped actual license left its companion success row");
      }
      sql.execute("DROP TRIGGER skip_grant");
    }
    var recovered = StageClearRewards.commit(db, 7, "retry-license", "retry-stage", "NORMAL", 2, CLEAR);
    var duplicate = StageClearRewards.commit(db, 7, "retry-license", "retry-stage", "NORMAL", 2, CLEAR);
    if (!recovered.committed() || !duplicate.alreadyCleared()
        || scalar(db, "SELECT count(*) FROM character_stage_clear WHERE run_id='retry-license'") != 1
        || scalar(db, "SELECT count(*) FROM character_stage_license WHERE difficulty='HARD'") != 1) {
      throw new AssertionError("Normal retry did not commit the original license exactly once");
    }
    expectTotals(db, 114, 2);
  }

  private static void retryMissingReceipt(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER skip_receipt BEFORE INSERT ON stage_clear_commit"
          + " WHEN NEW.run_id='receipt-retry' BEGIN SELECT RAISE(IGNORE); END");
      expectStorageFailure(db, "receipt-retry", "training");
      expectTotals(db, 114, 2);
      sql.execute("DROP TRIGGER skip_receipt");
    }
    StageClearRewards.commit(db, 7, "receipt-retry", "training", "NORMAL", 2, CLEAR);
    StageClearRewards.commit(db, 7, "receipt-retry", "training", "NORMAL", 2, CLEAR);
    expectTotals(db, 121, 3);
  }

  private static void expectStorageFailure(Connection db, String run, String stage) throws Exception {
    try {
      StageClearRewards.commit(db, 7, run, stage, "NORMAL", 2, CLEAR);
    } catch (SQLException expected) {
      if (expected.getMessage() == null || expected.getMessage().isBlank()) {
        throw new AssertionError("Storage failure lost its cause", expected);
      }
      return;
    }
    throw new AssertionError("A real SQLite refusal was reported as a committed clear: " + run);
  }

  private static void expectTotals(Connection db, long gold, long receipts) throws SQLException {
    if (scalar(db, "SELECT gold FROM game_character WHERE id=7") != gold
        || scalar(db, "SELECT count(*) FROM stage_clear_commit") != receipts) {
      throw new AssertionError("A failed or repeated clear incorrectly changed gold or receipt count");
    }
  }

  private static void crossPathIdempotency() throws Exception {
    crossPathSuite(org.jfzr.balance.SoloBalance.VANILLA, false);
    crossPathSuite(new org.jfzr.balance.SoloBalance(true, 12, 8, 12, 2, 12, 300), true);
  }

  private static void crossPathSuite(org.jfzr.balance.SoloBalance solo, boolean soloEnabled) throws Exception {
    var home = java.nio.file.Files.createTempDirectory("stage-clear-cross-path-");
    var file = home.resolve("fixture.sqlite");
    long firstSoloGold = soloEnabled ? 96L : 0L;
    long repeatSoloGold = soloEnabled ? 48L : 0L;
    try (var db = new org.jfzr.data.Database(file.toString(), solo)) {
      var cards = new org.jfzr.data.dao.StageSettlementDao(db, new java.util.Random(42));
      try (var conn = db.open()) {
        installCrossPathFixture(conn);
        long gold = 1000L;
        verifyCardOnlyRun(conn, cards, "run-card-only-no-table", gold, 10L, 0L, firstSoloGold);
        gold += 145L + firstSoloGold;
        verifyClearThenCard(conn, cards, "run-clear-then-card", gold, 70L, 1L, repeatSoloGold);
        gold += 145L + repeatSoloGold;
        verifyCardThenClear(conn, cards, "run-card-then-clear", gold, 130L, 2L, repeatSoloGold);
        gold += 145L + repeatSoloGold;
        verifyCardOnlyRun(conn, cards, "run-card-only-with-table", gold, 190L, 3L, repeatSoloGold);
      }
    } finally {
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        java.nio.file.Files.deleteIfExists(home.resolve("fixture.sqlite" + suffix));
      }
      java.nio.file.Files.deleteIfExists(home);
    }
  }

  private static void verifyCardOnlyRun(Connection conn, org.jfzr.data.dao.StageSettlementDao cards,
      String run, long goldBefore, long xpBefore, long gemsBefore, long soloGold) throws Exception {
    cards.prepare(7, run, "StCross", "HARD", "SS", 2);
    var claim = cards.claim(7, run, 0);
    if (!claim.ok() || claim.replay()) {
      throw new AssertionError("Card-only claim failed: " + run);
    }
    assertCrossPathState(conn, run, goldBefore + 145L + soloGold, xpBefore + 60L, gemsBefore + 1L,
        100L, 20L, 40L, 20L);
    assertUnifiedJournal(conn, run, 0L, 145L + soloGold);
  }

  private static void verifyClearThenCard(Connection conn, org.jfzr.data.dao.StageSettlementDao cards,
      String run, long goldBefore, long xpBefore, long gemsBefore, long soloGold) throws Exception {
    var first = StageClearRewards.commit(conn, 7, run, "StCross", "HARD", 12, CLEAR);
    if (!first.committed() || first.goldAfter() != goldBefore + 120L || first.expGranted() != 60L) {
      throw new AssertionError("0x3BBF clear commit did not grant single net gold/xp");
    }
    assertUnifiedJournal(conn, run, 120L, 0L);
    cards.prepare(7, run, "StCross", "HARD", "SS", 2);
    var claim = cards.claim(7, run, 0);
    if (!claim.ok() || claim.replay()) {
      throw new AssertionError("0x1B1D claim after 0x3BBF failed");
    }
    assertCrossPathState(conn, run, goldBefore + 145L + soloGold, xpBefore + 60L, gemsBefore + 1L,
        0L, 0L, 0L, 0L);
    assertUnifiedJournal(conn, run, 120L, 25L + soloGold);
    var clearReplay = StageClearRewards.commit(conn, 7, run, "StCross", "HARD", 12, CLEAR);
    var cardReplay = cards.claim(7, run, 0);
    if (!clearReplay.alreadyCleared() || clearReplay.committed() || !cardReplay.ok() || !cardReplay.replay()) {
      throw new AssertionError("Replay after 0x3BBF->0x1B1D was not idempotent");
    }
    assertCrossPathState(conn, run, goldBefore + 145L + soloGold, xpBefore + 60L, gemsBefore + 1L,
        0L, 0L, 0L, 0L);
    assertUnifiedJournal(conn, run, 120L, 25L + soloGold);
  }

  private static void verifyCardThenClear(Connection conn, org.jfzr.data.dao.StageSettlementDao cards,
      String run, long goldBefore, long xpBefore, long gemsBefore, long soloGold) throws Exception {
    cards.prepare(7, run, "StCross", "HARD", "SS", 2);
    var claim = cards.claim(7, run, 0);
    if (!claim.ok() || claim.replay()) {
      throw new AssertionError("0x1B1D claim before 0x3BBF failed");
    }
    var clear = StageClearRewards.commit(conn, 7, run, "StCross", "HARD", 12, CLEAR);
    if (!clear.committed() || clear.goldAfter() != goldBefore + 145L + soloGold || clear.expGranted() != 0L) {
      throw new AssertionError("0x3BBF after 0x1B1D double-granted rewards");
    }
    if (scalar(conn, "SELECT clear_gold FROM stage_clear_commit WHERE character_id=7 AND run_id='" + run + "'") != 0L
        || scalar(conn, "SELECT clear_exp FROM stage_clear_commit WHERE character_id=7 AND run_id='" + run + "'") != 0L) {
      throw new AssertionError("stage_clear_commit after 0x1B1D must record zero clear_gold and clear_exp");
    }
    assertCrossPathState(conn, run, goldBefore + 145L + soloGold, xpBefore + 60L, gemsBefore + 1L,
        100L, 20L, 40L, 20L);
    assertUnifiedJournal(conn, run, 0L, 145L + soloGold);
    var cardReplay = cards.claim(7, run, 0);
    var clearReplay = StageClearRewards.commit(conn, 7, run, "StCross", "HARD", 12, CLEAR);
    if (!cardReplay.ok() || !cardReplay.replay() || !clearReplay.alreadyCleared() || clearReplay.committed()) {
      throw new AssertionError("Replay after 0x1B1D->0x3BBF was not idempotent");
    }
    assertCrossPathState(conn, run, goldBefore + 145L + soloGold, xpBefore + 60L, gemsBefore + 1L,
        100L, 20L, 40L, 20L);
    assertUnifiedJournal(conn, run, 0L, 145L + soloGold);
  }

  private static void assertUnifiedJournal(Connection conn, String run, long expectedClearGold,
      long expectedCardGold) throws SQLException {
    assertJournalLeg(conn, "stage:clear-gold:7:" + run, 0x3BBF, expectedClearGold);
    assertJournalLeg(conn, "stage:ordinary-gold:7:" + run, 0x1B1D, expectedCardGold);
  }

  private static void assertJournalLeg(Connection conn, String key, int opcode, long expectedGold)
      throws SQLException {
    long txCount = scalar(conn, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key='" + key + "'");
    if (expectedGold == 0L) {
      if (txCount != 0L) {
        throw new AssertionError("Unexpected ledger tx for zero-gold leg: " + key);
      }
      return;
    }
    if (txCount != 1L) {
      throw new AssertionError("Expected one ledger tx for " + key + " got " + txCount);
    }
    long rows = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal j"
        + " JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key='" + key
        + "' AND j.reason_opcode=" + opcode
        + " AND j.source_account='system:stage_clear' AND j.sink_account='character:7' AND j.asset_type='GOLD'");
    long sum = scalar(conn, "SELECT COALESCE(SUM(j.delta_amount),0) FROM economy_double_entry_journal j"
        + " JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key='" + key + "'");
    long credit = scalar(conn, "SELECT COALESCE(SUM(j.delta_amount),0) FROM economy_double_entry_journal j"
        + " JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key='" + key + "' AND j.side=1");
    if (rows != 2L || sum != 0L || credit != expectedGold) {
      throw new AssertionError("Unbalanced or wrong unified ledger leg " + key
          + " rows=" + rows + " sum=" + sum + " credit=" + credit + " expected=" + expectedGold);
    }
  }

  private static void assertCrossPathState(Connection conn, String run, long expectedGold, long expectedXp,
      long expectedGems, long goldBase, long goldDiff, long xpBase, long xpDiff) throws SQLException {
    if (scalar(conn, "SELECT gold FROM game_character WHERE id=7") != expectedGold
        || scalar(conn, "SELECT exp FROM game_character WHERE id=7") != expectedXp
        || scalar(conn, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=7 AND item_id='TestGem'") != expectedGems) {
      throw new AssertionError("Unexpected gold/xp/item state for " + run);
    }
    if (scalar(conn, "SELECT stage_base FROM p3_stage_ledger WHERE character_id=7 AND run_id='" + run + "' AND asset='GOLD'") != goldBase
        || scalar(conn, "SELECT difficulty_delta FROM p3_stage_ledger WHERE character_id=7 AND run_id='" + run + "' AND asset='GOLD'") != goldDiff
        || scalar(conn, "SELECT stage_base FROM p3_stage_ledger WHERE character_id=7 AND run_id='" + run + "' AND asset='XP'") != xpBase
        || scalar(conn, "SELECT difficulty_delta FROM p3_stage_ledger WHERE character_id=7 AND run_id='" + run + "' AND asset='XP'") != xpDiff
        || scalar(conn, "SELECT SUM(amount) FROM p3_stage_posting WHERE character_id=7 AND run_id='" + run + "'") != 0L) {
      throw new AssertionError("Unexpected ledger or non-zero posting balance for " + run);
    }
    if (scalar(conn, "SELECT COUNT(*) FROM character_exp_event WHERE character_id=7 AND event_key='stage:clear:" + run + "' AND source='STAGE_CLEAR'") != 1L
        || scalar(conn, "SELECT COUNT(*) FROM character_exp_event WHERE character_id=7 AND event_key LIKE '%" + run + "'") != 1L) {
      throw new AssertionError("Expected exactly one unified stage:clear XP event for " + run);
    }
  }

  private static void installCrossPathFixture(Connection conn) throws SQLException {
    try (var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)");
      sql.execute("INSERT INTO account VALUES(1,0,0)");
      sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,membership_expire TEXT)");
      sql.execute("INSERT INTO account_vip VALUES(1,'2099-01-01 00:00:00')");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
          + "level INTEGER,exp INTEGER,gold INTEGER,updated_at TEXT,delete_at TEXT)");
      sql.execute("INSERT INTO game_character VALUES(7,1,1,1,10,1000,CURRENT_TIMESTAMP,NULL)");
      sql.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER,updated_at TEXT)");
      sql.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY,required_exp INTEGER)");
      sql.execute("INSERT INTO character_exp_curve VALUES(1,1000),(2,1000),(3,1000),(4,1000),(5,1000)");
      sql.execute("CREATE TABLE character_exp_event(character_id INTEGER,event_key TEXT,amount INTEGER,source TEXT,"
          + "old_level INTEGER,new_level INTEGER,old_exp INTEGER,new_exp INTEGER,old_sp INTEGER,new_sp INTEGER,"
          + "base_amount INTEGER,multiplier INTEGER,PRIMARY KEY(character_id,event_key))");
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
      sql.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','5'),('progression.experience_multiplier','1')");
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1')");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INTEGER)");
      sql.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,"
          + "SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
          + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,Level INTEGER,"
          + "ClearExp INTEGER,ClearGold INTEGER,StageClearRewardRule_Id TEXT,"
          + "StageClearRewardRule_EquipableItemLevelRange TEXT,StageClearRewardRule_VipAdditionalRewardId TEXT)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'StCross','STAGE',10,40,100,'R_GOLD','(10,10)','R_ITEM')");
      sql.execute("CREATE TABLE StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
          + "StageClearBonus_ExpBonusRate TEXT,StageClearBonus_GoldBonusRate TEXT)");
      sql.execute("INSERT INTO StageDifficultySettingInfo VALUES(1,'HARD','0.5','0.2')");
      installCrossPathInventoryAndRules(sql);
      sql.execute("CREATE TABLE stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
      sql.execute("CREATE TABLE stage_difficulty_rule(stage_id TEXT,difficulty TEXT)");
      sql.execute("CREATE TABLE character_stage_clear(character_id INTEGER,run_id TEXT,stage_id TEXT,"
          + "difficulty TEXT,next_difficulty TEXT,PRIMARY KEY(character_id,run_id))");
      sql.execute("CREATE TABLE character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT,"
          + "oid INTEGER UNIQUE,license_type INTEGER,source TEXT,PRIMARY KEY(character_id,stage_id,difficulty))");
      sql.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1),('HARD',2)");
    }
  }

  private static void installCrossPathInventoryAndRules(java.sql.Statement sql) throws SQLException {
    org.jfzr.data.StageSettlementMigration.createSettlementTables(sql);
    sql.execute("INSERT INTO stage_settlement_rule VALUES('R_GOLD','HARD','SS',"
        + "'<item><CategoryDropInfoIds><item value=\"CAT_GOLD\"/></CategoryDropInfoIds>"
        + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
    sql.execute("INSERT INTO stage_settlement_rule VALUES('R_ITEM','HARD','SS',"
        + "'<item><CategoryDropInfoIds><item value=\"CAT_ITEM\"/></CategoryDropInfoIds>"
        + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
    sql.execute("CREATE TABLE monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT)");
    sql.execute("INSERT INTO monster_loot_category VALUES('CAT_GOLD','<item><DropCount value=\"1.0f\"/>"
        + "<DropProbability value=\"100.0f\"/><Gold><AmountRange value=\"(25,25)\"/><DropCount value=\"(1,1)\"/>"
        + "<Probability value=\"100.0\"/></Gold><DropInfos/></item>')");
    sql.execute("INSERT INTO monster_loot_category VALUES('CAT_ITEM','<item><DropCount value=\"1.0f\"/>"
        + "<DropProbability value=\"100.0f\"/><Gold><DropCount value=\"(0,0)\"/><Probability value=\"(0.00)\"/></Gold>"
        + "<DropInfos><item><Id value=\"TestGem\"/><Probability value=\"100.0\"/></item></DropInfos></item>')");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MISC',2,'CHARACTER')");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,Level INTEGER,InventorySize INTEGER,ExtendPrice INTEGER)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INTEGER,"
        + "InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,"
        + "src_file TEXT,StatusCondition_key TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,"
        + "EquipInfo_LimitLevel TEXT)");
    sql.execute("INSERT INTO ItemInfo(row_id,Id,Grade,ItemLevel,InventoryTab,MaxStackCount,"
        + "MaxPossessionLimit,EquipInfo_MaxDurability) VALUES"
        + "(2,'TestGem','HIGH',10,'MISC',99,0,0),(3,'Event_Bind_EnhanceStone','HIGH',1,'MISC',999,0,0)");
    sql.execute("CREATE TABLE class_equip_category(class_type TEXT,category TEXT)");
    sql.execute("CREATE TABLE solo_run_performance(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
        + "kills INTEGER NOT NULL,hits INTEGER NOT NULL,deaths INTEGER NOT NULL,score INTEGER NOT NULL,"
        + "tier TEXT NOT NULL,PRIMARY KEY(character_id,run_id))");
    sql.execute("CREATE TABLE solo_clear_income(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
        + "stage_id TEXT NOT NULL,tier TEXT NOT NULL,first_clear INTEGER NOT NULL,"
        + "gold INTEGER NOT NULL,cash INTEGER NOT NULL,bound INTEGER NOT NULL,PRIMARY KEY(character_id,run_id))");
    sql.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
        + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,"
        + "item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,tab INTEGER,"
        + "option_choice TEXT,enhance_level INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
        + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))");
  }

  private static void verifyGoldCapBoundary() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("PRAGMA foreign_keys=ON");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      sql.execute("INSERT INTO game_character VALUES (7, " + (Integer.MAX_VALUE - 5L) + ")");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'cap-stage',0,10)");
      installLicenseSchema(db);
      try {
        StageClearRewards.commit(db, 7, "cap-overflow", "cap-stage", "NORMAL", 2, CLEAR);
        throw new AssertionError("Gold exceeding Integer.MAX_VALUE must be rejected");
      } catch (IllegalStateException expected) {
        if (expected.getMessage() == null || !expected.getMessage().contains("exceeds native range")) {
          throw new AssertionError("Unexpected overflow message: " + expected.getMessage(), expected);
        }
      }
      if (scalar(db, "SELECT gold FROM game_character WHERE id=7") != Integer.MAX_VALUE - 5L
          || scalar(db, "SELECT count(*) FROM stage_clear_commit") != 0L
          || tableRowCount(db, "economy_ledger_tx") != 0L
          || tableRowCount(db, "economy_double_entry_journal") != 0L) {
        throw new AssertionError("Overflow clear leaked gold, receipt or ledger rows");
      }
      sql.execute("UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 10L) + " WHERE id=7");
      var exact = StageClearRewards.commit(db, 7, "cap-exact", "cap-stage", "NORMAL", 2, CLEAR);
      if (!exact.committed() || exact.goldAfter() != Integer.MAX_VALUE
          || scalar(db, "SELECT gold FROM game_character WHERE id=7") != Integer.MAX_VALUE) {
        throw new AssertionError("Exact Integer.MAX_VALUE boundary clear did not commit");
      }
      assertJournalLeg(db, "stage:clear-gold:7:cap-exact", 0x3BBF, 10L);
    }
  }

  private static void verifyJournalFailureRollback() throws Exception {
    var home = java.nio.file.Files.createTempDirectory("stage-clear-journal-rb-");
    var file = home.resolve("fixture.sqlite");
    try (var db = new org.jfzr.data.Database(file.toString(), org.jfzr.balance.SoloBalance.VANILLA);
        var conn = db.open();
        var sql = conn.createStatement()) {
      installCrossPathFixture(conn);
      sql.execute("INSERT INTO stage_difficulty_rule VALUES('StCross','NORMAL'),('StCross','HARD')");
      sql.execute("INSERT INTO character_stage_license VALUES(7,'StCross','NORMAL',1,0,'test-origin')");
      StageClearRewards.commit(conn, 7, "warmup-0", "StCross", "HARD", 12, CLEAR);
      long goldBefore = scalar(conn, "SELECT gold FROM game_character WHERE id=7");
      long expBefore = scalar(conn, "SELECT exp FROM game_character WHERE id=7");
      long commitsBefore = scalar(conn, "SELECT count(*) FROM stage_clear_commit");
      long clearsBefore = scalar(conn, "SELECT count(*) FROM character_stage_clear");
      long licensesBefore = scalar(conn, "SELECT count(*) FROM character_stage_license");
      long txBefore = scalar(conn, "SELECT count(*) FROM economy_ledger_tx");
      long journalBefore = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");

      sql.execute("CREATE TRIGGER fail_stage_journal BEFORE INSERT ON economy_double_entry_journal"
          + " WHEN NEW.reason_opcode=15295 BEGIN SELECT RAISE(ABORT,'simulated journal failure'); END");
      try {
        StageClearRewards.commit(conn, 7, "journal-fail-1", "StCross", "NORMAL", 12, CLEAR);
        throw new AssertionError("Journal trigger failure was not propagated");
      } catch (SQLException expected) {
        if (expected.getMessage() == null || !expected.getMessage().contains("simulated journal failure")) {
          throw new AssertionError("Unexpected journal failure cause", expected);
        }
      }
      if (scalar(conn, "SELECT gold FROM game_character WHERE id=7") != goldBefore
          || scalar(conn, "SELECT exp FROM game_character WHERE id=7") != expBefore
          || scalar(conn, "SELECT count(*) FROM stage_clear_commit") != commitsBefore
          || scalar(conn, "SELECT count(*) FROM character_stage_clear") != clearsBefore
          || scalar(conn, "SELECT count(*) FROM character_stage_license") != licensesBefore
          || scalar(conn, "SELECT count(*) FROM economy_ledger_tx") != txBefore
          || scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") != journalBefore) {
        throw new AssertionError("Journal failure did not atomically roll back all stage-clear writes");
      }
      sql.execute("DROP TRIGGER fail_stage_journal");
      var recovered = StageClearRewards.commit(conn, 7, "journal-fail-1", "StCross", "NORMAL", 12, CLEAR);
      if (!recovered.committed()
          || scalar(conn, "SELECT gold FROM game_character WHERE id=7") != goldBefore + 100L
          || scalar(conn, "SELECT exp FROM game_character WHERE id=7") != expBefore + 40L
          || scalar(conn, "SELECT count(*) FROM character_stage_license WHERE difficulty='HARD'") != 1L) {
        throw new AssertionError("Retry after removing journal trigger did not commit cleanly");
      }
      assertJournalLeg(conn, "stage:clear-gold:7:journal-fail-1", 0x3BBF, 100L);
    } finally {
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        java.nio.file.Files.deleteIfExists(home.resolve("fixture.sqlite" + suffix));
      }
      java.nio.file.Files.deleteIfExists(home);
    }
  }

  private static void verifyConcurrentClearSubmissions() throws Exception {
    var home = java.nio.file.Files.createTempDirectory("stage-clear-concurrent-");
    var file = home.resolve("fixture.sqlite");
    try (var db = new org.jfzr.data.Database(file.toString(), org.jfzr.balance.SoloBalance.VANILLA)) {
      var cards = new org.jfzr.data.dao.StageSettlementDao(db, new java.util.Random(42));
      try (var setup = db.open()) {
        installCrossPathFixture(setup);
      }
      try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
        var gate1 = new java.util.concurrent.CountDownLatch(1);
        var f1 = pool.submit(() -> {
          gate1.await();
          try (var c = db.open()) {
            return StageClearRewards.commit(c, 7, "race-clear-only", "StCross", "HARD", 12, CLEAR);
          }
        });
        var f2 = pool.submit(() -> {
          gate1.await();
          try (var c = db.open()) {
            return StageClearRewards.commit(c, 7, "race-clear-only", "StCross", "HARD", 12, CLEAR);
          }
        });
        gate1.countDown();
        var r1 = f1.get();
        var r2 = f2.get();
        if ((r1.committed() ? 1 : 0) + (r2.committed() ? 1 : 0) != 1
            || (r1.alreadyCleared() ? 1 : 0) + (r2.alreadyCleared() ? 1 : 0) != 1) {
          throw new AssertionError("Concurrent 0x3BBF did not yield exactly one commit and one replay");
        }
        try (var check = db.open()) {
          if (scalar(check, "SELECT gold FROM game_character WHERE id=7") != 1120L) {
            throw new AssertionError("Concurrent 0x3BBF double-granted gold");
          }
          assertJournalLeg(check, "stage:clear-gold:7:race-clear-only", 0x3BBF, 120L);
        }

        cards.prepare(7, "race-clear-and-card", "StCross", "HARD", "SS", 2);
        var gate2 = new java.util.concurrent.CountDownLatch(1);
        var clearFuture = pool.submit(() -> {
          gate2.await();
          try (var c = db.open()) {
            return StageClearRewards.commit(c, 7, "race-clear-and-card", "StCross", "HARD", 12, CLEAR);
          }
        });
        var cardFuture = pool.submit(() -> {
          gate2.await();
          return cards.claim(7, "race-clear-and-card", 0);
        });
        gate2.countDown();
        var clearRes = clearFuture.get();
        var cardRes = cardFuture.get();
        if (!clearRes.committed() || !cardRes.ok()) {
          throw new AssertionError("Concurrent 0x3BBF + 0x1B1D failed");
        }
        try (var check = db.open()) {
          if (scalar(check, "SELECT gold FROM game_character WHERE id=7") != 1265L) {
            throw new AssertionError("Concurrent 0x3BBF + 0x1B1D granted wrong gold total");
          }
          long totalCredit = scalar(check, "SELECT COALESCE(SUM(j.delta_amount),0) FROM economy_double_entry_journal j"
              + " JOIN economy_ledger_tx t ON t.tx_id=j.tx_id"
              + " WHERE t.request_key IN ('stage:clear-gold:7:race-clear-and-card','stage:ordinary-gold:7:race-clear-and-card')"
              + " AND j.side=1");
          long netSum = scalar(check, "SELECT COALESCE(SUM(j.delta_amount),0) FROM economy_double_entry_journal j"
              + " JOIN economy_ledger_tx t ON t.tx_id=j.tx_id"
              + " WHERE t.request_key IN ('stage:clear-gold:7:race-clear-and-card','stage:ordinary-gold:7:race-clear-and-card')");
          if (totalCredit != 145L || netSum != 0L) {
            throw new AssertionError("Concurrent 0x3BBF + 0x1B1D ledger mismatch credit=" + totalCredit + " net=" + netSum);
          }
        }
      }
    } finally {
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        java.nio.file.Files.deleteIfExists(home.resolve("fixture.sqlite" + suffix));
      }
      java.nio.file.Files.deleteIfExists(home);
    }
  }

  private static long tableRowCount(Connection db, String table) throws SQLException {
    if (scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'") == 0L) {
      return 0L;
    }
    return scalar(db, "SELECT count(*) FROM " + table);
  }

  private static void verifyAuthorityGate() throws Exception {
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    var dir = java.nio.file.Files.createTempDirectory("clear-rewards-stage-");
    try {
      var dbDir = dir.resolve("Common/Database");
      java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
      java.nio.file.Files.writeString(
          dbDir.resolve("Stage/Ep01Stage01.xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"Ep01Stage01\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors>"
              + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/></item>"
              + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector03\"/><SectorPath value=\"/Test/S3\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/></item>"
              + "</Sectors></item></Stage></allm>");
      java.nio.file.Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/Ep01Stage01.xml\"/></StageList></allm>");
      var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
      var session = new org.jfzr.session.Session("clear-gate-test", channel, org.jfzr.session.Stage.GAME);
      session.characterId(1);
      session.playerSerial(1001);
      var combat = session.stageRoom().combat();
      session.currentStage("Ep01Stage01");
      session.combatSector("Sector01");
      session.combatBossSector(false);
      session.dungeonRunId("run-gate-001");
      if (StageClearRewards.hasClearAuthority(session, "Ep01Stage01")) {
        throw new AssertionError("Non-boss sector must be rejected by clear authority gate");
      }
      session.combatSector("Sector03");
      session.combatBossSector(true);
      if (StageClearRewards.hasClearAuthority(session, "Ep01Stage01")) {
        throw new AssertionError("Uncleared boss sector must be rejected by clear authority gate");
      }
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
      combat.setBossSerial(777);
      if (!combat.onMonsterDeath(session, 777) || !combat.settlementDone()) {
        throw new AssertionError("Authoritative boss death did not publish settlementDone");
      }
      session.dungeonRunId(null);
      if (StageClearRewards.hasClearAuthority(session, "Ep01Stage01") || session.dungeonRunId() != null) {
        throw new AssertionError("Null dungeonRunId must be rejected without synthetic fallback");
      }
      session.dungeonRunId("  ");
      if (StageClearRewards.hasClearAuthority(session, "Ep01Stage01") || !"  ".equals(session.dungeonRunId())) {
        throw new AssertionError("Blank dungeonRunId must be rejected without synthetic fallback");
      }
      session.dungeonRunId("run-gate-001");
      if (!StageClearRewards.hasClearAuthority(session, "Ep01Stage01")) {
        throw new AssertionError("Boss-cleared session with valid runId must pass clear authority gate");
      }
    } finally {
      channel.finishAndReleaseAll();
      try (var walk = java.nio.file.Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  private static void verifyServerAuthoritativeClearTime() throws Exception {
    var root = java.nio.file.Files.createTempDirectory("stage-clear-monotonic-");
    var dbPath = root.resolve("fixture.sqlite");
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    org.jfzr.data.Database db = null;
    try {
      db = new org.jfzr.data.Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
      seedAuthoritativeClearDb(db);
      var config = new org.jfzr.config.ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), root.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          org.jfzr.balance.SoloBalance.VANILLA);
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, org.jfzr.data.Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      var handler = new GameHandler(ctx);
      var session = new org.jfzr.session.Session("monotonic-clear-test", channel, org.jfzr.session.Stage.GAME);
      session.account("monoUser");
      session.accountId(1L);
      session.selectCharacter(ctx.characters().findById(7L));
      session.villageEntry(false);
      session.currentStage("MonoStage01");
      session.dungeonDifficulty(1);

      float[] forgedValues = {0.001F, -1.0F, Float.NaN};
      String lastRunId = null;
      float lastCommittedSec = 0.0F;
      for (int i = 0; i < forgedValues.length; i++) {
        String runId = "mono-run-" + i;
        lastRunId = runId;
        prepareClearedBossRun(session, runId, 8000 + i);
        StageLifecycleRouter.recordRunStartNanos(session, runId, System.nanoTime() - 12_500_000_000L);
        // 模拟墙钟回拨（开局墙钟在未来），验证单调时钟不受影响
        session.dungeonRunStartedAtMillis(System.currentTimeMillis() + 60_000L);
        byte[] forgedBody = buildClearBody(forgedValues[i], 0x11223344);
        byte[] beforeSnapshot = forgedBody.clone();
        StageClearRewards.handle(handler, session, new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, forgedBody));
        if (!java.util.Arrays.equals(beforeSnapshot, forgedBody)) {
          throw new AssertionError("StageClearRewards mutated caller packet body in place");
        }
        byte[] ackBody = drainStageClearAck(channel);
        lastCommittedSec = assertAuthoritativeAckAndRow(db, runId, ackBody, 12.0F, 20.0F, 0x11223344);
      }

      // 同一 runId 重复重放 0x3BBF（携带伪造 0.001f）：不得二次入账或改写落库耗时，且回执仍为服务端耗时
      long goldBeforeReplay = queryScalar(db, "SELECT gold FROM game_character WHERE id=7");
      byte[] replayForged = buildClearBody(0.001F, 0x55667788);
      StageClearRewards.handle(handler, session, new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, replayForged));
      byte[] replayAck = drainStageClearAck(channel);
      float replayAckSec = readLittleEndianFloat(replayAck);
      if (!Float.isFinite(replayAckSec) || replayAckSec < 12.0F || replayAckSec > 20.0F) {
        throw new AssertionError("Replay 0x2245 echoed forged or invalid clear time: " + replayAckSec);
      }
      if (queryScalar(db, "SELECT gold FROM game_character WHERE id=7") != goldBeforeReplay
          || queryScalar(db, "SELECT COUNT(*) FROM stage_clear_commit WHERE character_id=7 AND run_id='" + lastRunId + "'") != 1L
          || queryFloat(db, "SELECT clear_time_sec FROM stage_clear_commit WHERE character_id=7 AND run_id='" + lastRunId + "'") != lastCommittedSec) {
        throw new AssertionError("Replay 0x3BBF altered gold or stage_clear_commit row");
      }

      // 跨图/未经过 StageLifecycleRouter 写入单调时钟（runId 不匹配）时，自动降级到 dungeonRunStartedAtMillis 墙钟差值
      String crossRunId = "cross-stage-run";
      prepareClearedBossRun(session, crossRunId, 9001);
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 7_500L);
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(0.001F, 0x22334455)));
      byte[] crossAck = drainStageClearAck(channel);
      assertAuthoritativeAckAndRow(db, crossRunId, crossAck, 7.0F, 15.0F, 0x22334455);

      // 单调时钟与墙钟均未初始化时，回退至安全下限 0.0F，绝不读取客户端伪造浮点
      StageLifecycleRouter.recordRunStartNanos(session, null, 0L);
      session.dungeonRunStartedAtMillis(0L);
      if (StageLifecycleRouter.runStartNanos(session, lastRunId) != null) {
        throw new AssertionError("Clearing runStartNanos must remove previous run entry");
      }
      float fallback = StageClearRewards.resolveAuthoritativeClearTimeSec(session, "uninitialized-run");
      if (fallback != 0.0F) {
        throw new AssertionError("Uninitialized clocks must fall back to 0.0F, got " + fallback);
      }
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        java.nio.file.Files.deleteIfExists(root.resolve("fixture.sqlite" + suffix));
      }
      java.nio.file.Files.deleteIfExists(root);
    }
  }

  private static void seedAuthoritativeClearDb(org.jfzr.data.Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); var s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : java.util.List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER, run_id TEXT, stage_id TEXT, difficulty TEXT, next_difficulty TEXT, PRIMARY KEY(character_id, run_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1)");
      s.execute("INSERT INTO StageInfo VALUES(1,'MonoStage01','STAGE',0,25)");
      s.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'monoUser','x',0,0)");
      s.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(7,1,0,'MonoHero',1,10,0,100)");
    }
  }

  private static void prepareClearedBossRun(org.jfzr.session.Session session, String runId, int bossSerial)
      throws Exception {
    if (session.playerSerial() == 0) {
      session.playerSerial(1007);
    }
    session.dungeonRunId(runId);
    var combat = session.stageRoom().combat();
    combat.resetSectorClear();
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    var dir = java.nio.file.Files.createTempDirectory("clear-mono-stage-");
    try {
      var dbDir = dir.resolve("Common/Database");
      java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
      java.nio.file.Files.writeString(
          dbDir.resolve("Stage/" + session.currentStage() + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + session.currentStage() + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"SectorBoss\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"SectorBoss\"/><SectorPath value=\"/Test/SB\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      java.nio.file.Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + session.currentStage() + ".xml\"/></StageList></allm>");
      var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      try (var walk = java.nio.file.Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
    synchronized (combat) {
      combat.setBossSerial(bossSerial);
      if (!combat.onMonsterDeath(session, bossSerial) || !combat.settlementDone()) {
        throw new AssertionError("Failed to mark boss cleared for " + runId);
      }
    }
  }

  private static byte[] buildClearBody(float clientClearSec, int marker) {
    return java.nio.ByteBuffer.allocate(8)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putFloat(clientClearSec)
        .putInt(marker)
        .array();
  }

  private static float readLittleEndianFloat(byte[] body) {
    return java.nio.ByteBuffer.wrap(body, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat();
  }

  private static byte[] drainStageClearAck(io.netty.channel.embedded.EmbeddedChannel channel) {
    byte[] ackBody = null;
    for (Object raw = channel.readOutbound(); raw != null; raw = channel.readOutbound()) {
      if (raw instanceof io.netty.buffer.ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
            if (opcode == OpcodeCatalog.F_STAGE_CLEAR) {
              ackBody = java.util.Arrays.copyOfRange(bytes, offset + 6, offset + length);
            }
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    if (ackBody == null) {
      throw new AssertionError("Expected 0x2245 F_STAGE_CLEAR acknowledgement packet");
    }
    return ackBody;
  }

  private static float assertAuthoritativeAckAndRow(
      org.jfzr.data.Database db, String runId, byte[] ackBody,
      float minSec, float maxSec, int expectedMarker) throws Exception {
    if (ackBody.length != 8) {
      throw new AssertionError("Unexpected 0x2245 ack length: " + ackBody.length);
    }
    float ackSec = readLittleEndianFloat(ackBody);
    int marker = java.nio.ByteBuffer.wrap(ackBody, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
    if (marker != expectedMarker) {
      throw new AssertionError("0x2245 ack corrupted trailing payload bytes");
    }
    if (!Float.isFinite(ackSec) || ackSec < minSec || ackSec > maxSec) {
      throw new AssertionError("0x2245 ack clearTimeSec out of expected server range ["
          + minSec + "," + maxSec + "]: " + ackSec);
    }
    float dbSec = queryFloat(db, "SELECT clear_time_sec FROM stage_clear_commit WHERE character_id=7 AND run_id='" + runId + "'");
    if (dbSec != ackSec) {
      throw new AssertionError("DB clear_time_sec=" + dbSec + " does not match 0x2245 ack=" + ackSec);
    }
    String expectedHash = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(ackBody), 0, 8);
    String dbHash = queryString(db, "SELECT body_hash FROM stage_clear_commit WHERE character_id=7 AND run_id='" + runId + "'");
    if (!expectedHash.equals(dbHash)) {
      throw new AssertionError("DB body_hash=" + dbHash + " does not match rewritten 0x2245 ack hash=" + expectedHash);
    }
    return dbSec;
  }

  private static long queryScalar(org.jfzr.data.Database db, String query) throws Exception {
    try (Connection c = db.open()) {
      return scalar(c, query);
    }
  }

  private static float queryFloat(org.jfzr.data.Database db, String query) throws Exception {
    try (Connection c = db.open(); var sql = c.createStatement(); var rows = sql.executeQuery(query)) {
      if (!rows.next()) {
        throw new AssertionError("Expected float result for: " + query);
      }
      return rows.getFloat(1);
    }
  }

  private static String queryString(org.jfzr.data.Database db, String query) throws Exception {
    try (Connection c = db.open(); var sql = c.createStatement(); var rows = sql.executeQuery(query)) {
      if (!rows.next()) {
        throw new AssertionError("Expected string result for: " + query);
      }
      return rows.getString(1);
    }
  }

  private static void verifyServerAuthoritativeClearTimeEdgeCases() throws Exception {
    var root = java.nio.file.Files.createTempDirectory("stage-clear-server-time-");
    var resources = root.resolve("res");
    var dbPath = root.resolve("fixture.sqlite");
    java.nio.file.Files.createDirectories(resources);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    org.jfzr.data.Database db = null;
    try {
      db = new org.jfzr.data.Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
      seedClearTimeDb(db);
      var config = new org.jfzr.config.ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resources.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          org.jfzr.balance.SoloBalance.VANILLA);
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, org.jfzr.data.Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      var handler = new GameHandler(ctx);
      var session = new org.jfzr.session.Session("clear-time-test", channel, org.jfzr.session.Stage.GAME);
      session.account("timeUser");
      session.accountId(1L);
      ctx.sessions().claimAccountOwnership(session);
      var role = ctx.characters().findById(7L);
      if (role == null) {
        throw new AssertionError("Seeded clear-time test character missing");
      }
      session.selectCharacter(role);
      session.villageEntry(false);
      session.currentStage("StClock");
      session.dungeonDifficulty(1);
      prepareClearedBossRun(session, "run-forged-fast", 888);
      session.combatSector("Sector02");
      session.combatBossSector(true);

      // 1. Forged 0.001f with trailing bytes must be replaced by server elapsed time (~15s).
      byte[] forgedFast = clearPayload(0.001F, (byte) 0x11, (byte) 0x22, (byte) 0x33, (byte) 0x44);
      byte[] originalCopy = forgedFast.clone();
      session.dungeonRunId("run-forged-fast");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 15_000L);
      byte[] ackFast = dispatchClearAndReadAck(handler, session, channel, forgedFast);
      if (!java.util.Arrays.equals(forgedFast, originalCopy)) {
        throw new AssertionError("Original incoming 0x3BBF payload was mutated in place");
      }
      if (ackFast.length != 8
          || ackFast[4] != 0x11 || ackFast[5] != 0x22 || ackFast[6] != 0x33 || ackFast[7] != 0x44) {
        throw new AssertionError("Trailing bytes of 0x2245 ack were altered");
      }
      assertPersistedAndAckTime(db, "run-forged-fast", ackFast, 14.0F, 30.0F);

      // 2. Abnormal floats (NaN, negative, +Infinity) must all be replaced by server elapsed time (~12s).
      float[] abnormal = new float[] {Float.NaN, -5.0F, Float.POSITIVE_INFINITY};
      for (int i = 0; i < abnormal.length; i++) {
        String runId = "run-forged-abnormal-" + i;
        session.dungeonRunId(runId);
        session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 12_000L);
        byte[] ack = dispatchClearAndReadAck(handler, session, channel, clearPayload(abnormal[i]));
        assertPersistedAndAckTime(db, runId, ack, 11.0F, 25.0F);
      }

      // 3. Uninitialized dungeonRunStartedAtMillis (0L) must produce 0.0f without falling back to client float.
      session.dungeonRunId("run-uninit-clock");
      session.dungeonRunStartedAtMillis(0L);
      byte[] ackUninit = dispatchClearAndReadAck(handler, session, channel, clearPayload(0.001F));
      assertPersistedAndAckTime(db, "run-uninit-clock", ackUninit, 0.0F, 0.0F);

      // 4. Future dungeonRunStartedAtMillis (clock rollback) must clamp to 0.0f without falling back to client float.
      session.dungeonRunId("run-clock-rollback");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() + 10_000L);
      byte[] ackRollback = dispatchClearAndReadAck(handler, session, channel, clearPayload(0.001F));
      assertPersistedAndAckTime(db, "run-clock-rollback", ackRollback, 0.0F, 0.0F);

      // 5. Short body (< 4 bytes) must persist server elapsed time and echo the short body without error.
      byte[] shortBody = new byte[] {0x55, 0x66};
      session.dungeonRunId("run-short-body");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 8_000L);
      byte[] ackShort = dispatchClearAndReadAck(handler, session, channel, shortBody);
      if (!java.util.Arrays.equals(ackShort, shortBody)) {
        throw new AssertionError("Short 0x2245 body was unexpectedly modified");
      }
      assertPersistedTimeAndHash(db, "run-short-body", ackShort, 7.0F, 20.0F);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      try (var walk = java.nio.file.Files.walk(root)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  private static void seedClearTimeDb(org.jfzr.data.Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : java.util.List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        sql.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER, run_id TEXT, stage_id TEXT,"
          + " difficulty TEXT, next_difficulty TEXT, PRIMARY KEY(character_id, run_id))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT,"
          + " oid INTEGER UNIQUE, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1)");
      sql.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StClock','STAGE',0,7)");
      sql.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'timeUser','x',0,0)");
      sql.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(7,1,0,'ClockHero',1,10,0,100)");
      sql.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(7,1,'Ep01Village01')");
    }
  }

  private static byte[] clearPayload(float seconds, byte... tail) {
    byte[] payload = new byte[4 + tail.length];
    java.nio.ByteBuffer.wrap(payload, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(seconds);
    System.arraycopy(tail, 0, payload, 4, tail.length);
    return payload;
  }

  private static byte[] dispatchClearAndReadAck(
      GameHandler handler,
      org.jfzr.session.Session session,
      io.netty.channel.embedded.EmbeddedChannel channel,
      byte[] body) {
    channel.eventLoop().execute(
        () -> StageClearRewards.handle(handler, session, new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, body)));
    channel.runPendingTasks();
    byte[] ackBody = null;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof io.netty.buffer.ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
            if (opcode == OpcodeCatalog.F_STAGE_CLEAR) {
              ackBody = java.util.Arrays.copyOfRange(bytes, offset + 6, offset + length);
            }
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    if (ackBody == null) {
      throw new AssertionError("Expected 0x2245 stage-clear ack packet");
    }
    return ackBody;
  }

  private static void assertPersistedAndAckTime(
      org.jfzr.data.Database db, String runId, byte[] ackBody, float minSec, float maxSec) throws Exception {
    if (ackBody.length < 4) {
      throw new AssertionError("Expected >= 4-byte 0x2245 ack body for " + runId);
    }
    float ackSec = java.nio.ByteBuffer.wrap(ackBody, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat();
    float dbSec = assertPersistedTimeAndHash(db, runId, ackBody, minSec, maxSec);
    if (Float.compare(ackSec, dbSec) != 0) {
      throw new AssertionError("0x2245 ack float " + ackSec + " != persisted clear_time_sec " + dbSec + " for " + runId);
    }
  }

  private static float assertPersistedTimeAndHash(
      org.jfzr.data.Database db, String runId, byte[] ackBody, float minSec, float maxSec) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT clear_time_sec, body_hash FROM stage_clear_commit WHERE character_id=7 AND run_id=?")) {
      ps.setString(1, runId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Missing stage_clear_commit row for " + runId);
        }
        float dbSec = rs.getFloat(1);
        String dbHash = rs.getString(2);
        if (!Float.isFinite(dbSec) || dbSec < minSec || dbSec > maxSec) {
          throw new AssertionError("Unexpected clear_time_sec=" + dbSec + " for " + runId
              + " expected in [" + minSec + ", " + maxSec + "]");
        }
        String expectedHash = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(ackBody), 0, 8);
        if (!expectedHash.equals(dbHash)) {
          throw new AssertionError("body_hash mismatch for " + runId + ": db=" + dbHash + " expected=" + expectedHash);
        }
        return dbSec;
      }
    }
  }

  private static void verifyModeIsolationDeathAndStageFailGate() throws Exception {
    var root = java.nio.file.Files.createTempDirectory("stage-clear-dual-gate-");
    var dbPath = root.resolve("fixture.sqlite");
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    org.jfzr.data.Database db = null;
    org.jfzr.session.Session session = null;
    try {
      db = new org.jfzr.data.Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
      seedAuthoritativeClearDb(db);
      var config = new org.jfzr.config.ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), root.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          org.jfzr.balance.SoloBalance.VANILLA);
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, org.jfzr.data.Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      var handler = new GameHandler(ctx);
      session = new org.jfzr.session.Session("dual-gate-test", channel, org.jfzr.session.Stage.GAME);
      session.account("dualGateUser");
      session.accountId(1L);
      session.selectCharacter(ctx.characters().findById(7L));
      session.villageEntry(false);
      session.dungeonDifficulty(1);

      // 1. ChaosTower_Rank stageId rejected even when bossSector & settlementDone are true
      session.currentStage(org.jfzr.combat.ChaosTower.ID);
      prepareClearedBossRun(session, "run-ct-id", 9101);
      if (StageClearRewards.hasClearAuthority(session, org.jfzr.combat.ChaosTower.ID)) {
        throw new AssertionError("ChaosTower_Rank stageId must be rejected by hasClearAuthority");
      }
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(10.0F, 0x1001)));
      assertNoClearAckOrCommit(channel, db, "ChaosTower_Rank stageId");

      // 2. combat.hasTower() == true rejected even with normal stageId
      session.currentStage("MonoStage01");
      prepareClearedBossRun(session, "run-ct-inst", 9102);
      session.stageRoom().combat().tower(createStubChaosTower());
      if (!session.stageRoom().combat().hasTower()
          || StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("combat.hasTower() == true must be rejected by hasClearAuthority");
      }
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(10.0F, 0x1002)));
      assertNoClearAckOrCommit(channel, db, "combat.hasTower() == true");
      session.stageRoom().combat().tower(null);

      // 3. Authoritative death (!villageEntry && combatPlayerHp() == 0.0) rejected
      prepareClearedBossRun(session, "run-dead", 9103);
      session.combatPlayerHp(0.0);
      if (StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("combatPlayerHp() == 0.0 must be rejected by hasClearAuthority");
      }
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(10.0F, 0x1003)));
      assertNoClearAckOrCommit(channel, db, "dead player");

      // Uninitialized (-1.0) and alive (> 0.0) HP allowed
      session.combatPlayerHp(-1.0);
      if (!StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("Uninitialized combatPlayerHp() == -1.0 must remain allowed");
      }
      session.combatPlayerHp(500.0);
      if (!StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("Alive combatPlayerHp() > 0.0 must remain allowed");
      }

      // 4. Current run OP_STAGE_FAIL rejected; switching to a new dungeonRunId allowed
      prepareClearedBossRun(session, "run-failed-1", 9104);
      org.jfzr.feature.P12CombatReports.handle(
          db, session, new org.jfzr.protocol.Packet(org.jfzr.feature.P12CombatReports.OP_STAGE_FAIL, new byte[0]),
          null, null);
      if (StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("Failed current dungeonRunId must be rejected by hasClearAuthority");
      }
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(10.0F, 0x1004)));
      assertNoClearAckOrCommit(channel, db, "failed current run");

      prepareClearedBossRun(session, "run-fresh-2", 9105);
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5_000L);
      if (!StageClearRewards.hasClearAuthority(session, "MonoStage01")) {
        throw new AssertionError("Fresh dungeonRunId after previous run failure must be allowed");
      }
      StageClearRewards.handle(handler, session,
          new org.jfzr.protocol.Packet(OpcodeCatalog.OP_STAGE_CLEAR, buildClearBody(0.1F, 0x1005)));
      drainStageClearAck(channel);
      if (queryScalar(db, "SELECT COUNT(*) FROM stage_clear_commit WHERE character_id=7 AND run_id='run-fresh-2'") != 1L) {
        throw new AssertionError("Fresh dungeonRunId clear did not commit stage_clear_commit");
      }
    } finally {
      if (session != null) {
        org.jfzr.feature.P12CombatReports.clearState(session);
      }
      if (db != null) {
        org.jfzr.feature.P12WaveRouter.shutdownBatchEngine(db);
      }
      if (ctx != null) {
        ctx.close();
      }
      channel.finishAndReleaseAll();
      if (db != null) {
        db.close();
      }
      try (var walk = java.nio.file.Files.walk(root)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  private static void verifyG12ModeIsolationAndClearedSectors() throws Exception {
    var root = java.nio.file.Files.createTempDirectory("stage-clear-g12-iso-");
    var dbPath = root.resolve("g12.sqlite");
    org.jfzr.data.Database db = null;
    try {
      db = new org.jfzr.data.Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character("
                + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER)");
        st.execute("INSERT INTO game_character VALUES(901,'ChaosHero',2,80),(902,'ArenaHero',3,75),(903,'WaveHero',1,70)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS stage_clear_commit("
                + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
                + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
                + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
                + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "PRIMARY KEY(character_id, run_id))");
        st.execute(
            "INSERT INTO stage_clear_commit "
                + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) VALUES "
                + "(901, 'ct-hero', 'ChaosTower_Rank', 'HERO', 30.0, 500, 300, 'h1'), "
                + "(901, 'ct-uber', 'ChaosTower_Rank', 'UBERHELL', 28.0, 500, 300, 'h2'), "
                + "(902, 'arena-online', 'Arena_Stage01', 'HERO', 40.0, 800, 400, 'h3'), "
                + "(903, 'wave-uber', 'MonsterWave_Stage01', 'UBERHELL', 35.0, 600, 200, 'h4')");
      }
      var dao = new org.jfzr.data.dao.P12WaveStateDao(db, null);

      // 1. ChaosTower_Rank + HERO/UBERHELL: no graded track write, no arena board write, sector count = 1 (not 9/8)
      int syncedCt = org.jfzr.feature.StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 901, null);
      if (syncedCt != 2) {
        throw new AssertionError("Expected 2 synced ChaosTower rows, got " + syncedCt);
      }
      if (org.jfzr.feature.StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 901, null) != 0) {
        throw new AssertionError("Sync cursor did not prevent duplicate ChaosTower scan");
      }
      var ctPage = org.jfzr.feature.StageRankingStore.queryPage(
          dao, org.jfzr.feature.StageRankingStore.BOARD_CHAOS_TOWER, 901, 1, 10);
      if (ctPage.targetEntry() == null || ctPage.targetEntry().clearSectorCount() != 1) {
        throw new AssertionError("ChaosTower_Rank HERO/UBERHELL must record 1 sector, got "
            + (ctPage.targetEntry() == null ? "null" : ctPage.targetEntry().clearSectorCount()));
      }
      if (!org.jfzr.feature.StageRankingStore.loadRankedBoard(
          dao, org.jfzr.feature.StageRankingStore.BOARD_ARENA).isEmpty()) {
        throw new AssertionError("ChaosTower_Rank must not pollute BOARD_ARENA");
      }
      try (var conn = db.open()) {
        if (tableRowCount(conn, "g12_graded_stage_progress") != 0L) {
          throw new AssertionError("ChaosTower_Rank must not write StageGradedRewardStore");
        }
      }

      // 2. Arena_Stage01 with online session clearedSectors uses authoritative sector count (3, not HERO->9)
      var arenaSession = new org.jfzr.session.Session("g12-arena-902", null, org.jfzr.session.Stage.GAME);
      arenaSession.characterId(902);
      arenaSession.clearedSectors().add("Arena_Stage01/Sector01");
      arenaSession.clearedSectors().add("Arena_Stage01/Sector02");
      arenaSession.clearedSectors().add("Arena_Stage01/Sector03");
      arenaSession.clearedSectors().add("OtherStage/Sector01");
      int syncedArena = org.jfzr.feature.StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 902, arenaSession);
      if (syncedArena != 1) {
        throw new AssertionError("Expected 1 synced Arena row, got " + syncedArena);
      }
      var arenaPage = org.jfzr.feature.StageRankingStore.queryPage(
          dao, org.jfzr.feature.StageRankingStore.BOARD_ARENA, 902, 1, 10);
      if (arenaPage.targetEntry() == null || arenaPage.targetEntry().clearSectorCount() != 3) {
        throw new AssertionError("Online Arena session must use authoritative 3 cleared sectors");
      }
      try (var conn = db.open()) {
        long graded = scalar(conn,
            "SELECT cleared_sectors FROM g12_graded_stage_progress WHERE character_id=902 AND stage_id='ARENA_GRADED'");
        if (graded != 3L) {
          throw new AssertionError("Arena graded track expected 3 sectors, got " + graded);
        }
      }

      // 3. MonsterWave_Stage01 + UBERHELL records 1 sector on MONSTER_WAVE and does not touch ARENA_GRADED
      int syncedWave = org.jfzr.feature.StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 903, null);
      if (syncedWave != 1) {
        throw new AssertionError("Expected 1 synced MonsterWave row, got " + syncedWave);
      }
      var wavePage = org.jfzr.feature.StageRankingStore.queryPage(
          dao, org.jfzr.feature.StageRankingStore.BOARD_MONSTER_WAVE, 903, 1, 10);
      if (wavePage.targetEntry() == null || wavePage.targetEntry().clearSectorCount() != 1) {
        throw new AssertionError("MonsterWave UBERHELL must not inflate cleared sectors beyond 1");
      }
      try (var conn = db.open()) {
        long waveArenaGraded = scalar(conn,
            "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=903 AND stage_id='ARENA_GRADED'");
        if (waveArenaGraded != 0L) {
          throw new AssertionError("MonsterWave must not write ARENA_GRADED track");
        }
      }
    } finally {
      if (db != null) {
        org.jfzr.feature.P12WaveRouter.shutdownBatchEngine(db);
        db.close();
      }
      try (var walk = java.nio.file.Files.walk(root)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  private static void assertNoClearAckOrCommit(
      io.netty.channel.embedded.EmbeddedChannel channel, org.jfzr.data.Database db, String label)
      throws Exception {
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof io.netty.buffer.ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
            if (opcode == OpcodeCatalog.F_STAGE_CLEAR) {
              throw new AssertionError(label + ": must not emit 0x2245 ack");
            }
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    try (var conn = db.open()) {
      if (tableRowCount(conn, "stage_clear_commit") != 0L) {
        throw new AssertionError(label + ": must not insert stage_clear_commit");
      }
      if (tableRowCount(conn, "character_stage_clear") != 0L) {
        throw new AssertionError(label + ": must not insert character_stage_clear");
      }
    }
  }

  private static org.jfzr.combat.ChaosTower createStubChaosTower() throws Exception {
    Class<?> roomClass = Class.forName("org.jfzr.combat.ChaosTower$Room");
    var roomCtor = roomClass.getDeclaredConstructors()[0];
    roomCtor.setAccessible(true);
    var source = new org.jfzr.combat.ChaosTower.Source("Ep01Stage01", "Sector01");
    Object room = roomCtor.newInstance(
        source, java.util.List.of(), java.util.List.of(), java.util.List.of(), new float[] {0f, 0f, 0f});
    var floors = java.util.List.of(new org.jfzr.combat.ChaosTower.Floor(1.0, 1.0, 1.0, "Reward01"));
    var plan = new org.jfzr.combat.ChaosTower.Plan(
        1, java.util.List.of(source), java.util.Map.of(1, floors), null, java.util.Map.of());
    var towerCtor = org.jfzr.combat.ChaosTower.class.getDeclaredConstructor(
        java.util.List.class, java.util.List.class, int.class, org.jfzr.combat.ChaosTower.Plan.class);
    towerCtor.setAccessible(true);
    return towerCtor.newInstance(floors, java.util.List.of(room), 1, plan);
  }

  private static long scalar(Connection db, String query) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(query)) {
      if (!rows.next()) {
        throw new AssertionError("Expected a result");
      }
      return rows.getLong(1);
    }
  }
}
