/* 【模块职责】验证既有游戏平衡配置、装备被动与首次目录迁移。
 * 【上游入口与下游输出】只在专用静态夹具和新建测试库运行；分别输出公式/分类或事务结果。
 * 【线程模型与不变量】普通迁移必须整体提交，重启不清除后来的点券。
 * 【安全修改指南】不要把隔离静态库和人工角色换成线上存档。 */
package org.jfzr.balance;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.game.PlayerStatusCalculator;

/**
 * Automated verification for Phase 4 Track 3 balance profile, Track 2 toughness wiring, and Track 4
 * collection passives & solo endgame policy against real SDB + isolated DB.
 */
public final class Phase4BalanceAndFeatureChecks {
  private static void require(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void npcSnapshot(String[] args) throws Exception {
    var tables = FormulaTables.load(Path.of(args[1]));
    var ids = Files.readAllLines(Path.of(args[3]), StandardCharsets.UTF_8);
    try (var database = Database.readOnlySnapshot(Path.of(args[2]), SoloBalance.VANILLA);
        var output = Files.newBufferedWriter(Path.of(args[4]), StandardCharsets.UTF_8,
            java.nio.file.StandardOpenOption.CREATE_NEW)) {
      for (int level : new int[] {1, 35, 70}) {
        for (boolean forced : new boolean[] {false, true}) {
          for (String difficulty : java.util.List.of("NORMAL", "HERO")) {
            var resolver = new NpcCombatStatsResolver(database, tables, level, difficulty, forced);
            for (String id : ids) {
              var found = resolver.get(id);
              require(found == resolver.get(id), "room memoization");
              output.write(level + "\t" + forced + "\t" + difficulty + "\t" + id);
              if (found.isPresent()) {
                var stats = found.get();
                output.write("\t" + stats.maxHp() + "\t" + stats.actor().level() + "\t" + stats.actor().rank());
                for (var entry : new java.util.TreeMap<>(stats.actor().stats()).entrySet()) {
                  require(Double.isFinite(entry.getValue()), "nonfinite original combat statistic");
                  output.write("\t" + entry.getKey() + "=" + Double.toHexString(entry.getValue()));
                }
              }
              output.newLine();
            }
          }
        }
      }
    }
  }


  private static void verifyCashMigration(String mode, Path seed, String resources) throws Exception {
    String expected = "c7acb6dca5224f5e98199eb63b692ec092a4dd9acee5b074dd39b5445f187b0a";
    require(expected.equals(org.jfzr.world.quest.QuestXmlCorpus.digest(seed)), "expected zero-player fixture");
    Path work = Files.createTempDirectory("p22-first-cash-migration-");
    Path copy = Files.copy(seed, work.resolve("test.db"));
    try (var database = new Database(copy.toString())) {
      String blocked = switch (mode) {
        case "archive" -> "INSERT ON cash_point_reset";
        case "clear" -> "UPDATE OF cash_point ON account";
        case "marker" -> "INSERT ON feature_state WHEN NEW.k='cash_reset_v1'";
        default -> throw new IllegalArgumentException("unknown isolated cash migration case");
      };
      try (var db = database.open(); var sql = db.createStatement()) {
        require(one(sql, "SELECT count(*) FROM account") == 0, "fixture contains an account");
        sql.executeUpdate("INSERT INTO account(id,login,password_hash,cash_point)"
            + " VALUES(71,'synthetic-cash-migration','unused',100)");
        sql.executeUpdate("DELETE FROM feature_state WHERE k='cash_reset_v1'");
        sql.execute("CREATE TRIGGER ignore_once BEFORE " + blocked + " BEGIN SELECT RAISE(IGNORE); END");
      }
      boolean refused = rejectedCashMigration(database, resources);
      try (var db = database.open(); var sql = db.createStatement()) {
        String state = migrationState(sql);
        System.out.println("cash migration " + mode + ": refused=" + refused + " " + state);
        require(refused && state.equals("100/0/0"), "partially committed first cash migration");
        sql.execute("DROP TRIGGER ignore_once");
      }
      FeatureSchema.apply(database, resources);
      try (var db = database.open(); var sql = db.createStatement()) {
        require(migrationState(sql).equals("0/100/1"), "normal retry did not archive and clear once");
        sql.executeUpdate("UPDATE account SET cash_point=19 WHERE id=71");
      }
      FeatureSchema.apply(database, resources);
      try (var db = database.open(); var sql = db.createStatement()) {
        require(migrationState(sql).equals("19/100/1"), "restart cleared a subsequent credit");
      }
      System.out.println("PASS full migration rollback, normal archive 100, "
          + "subsequent credit 19 survives restart");
    } finally {
      for (var name : java.util.List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db")) {
        Files.deleteIfExists(work.resolve(name));
      }
      Files.delete(work);
    }
  }

  private static boolean rejectedCashMigration(Database database, String resources) {
    try {
      FeatureSchema.apply(database, resources);
      return false;
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof java.sql.SQLException cause
          && cause.getMessage().contains("cash-point")) {
        return true;
      }
      throw failure;
    }
  }

  private static String migrationState(java.sql.Statement query) throws java.sql.SQLException {
    return one(query, "SELECT cash_point FROM account WHERE id=71") + "/"
        + one(query, "SELECT coalesce(sum(old_point),0) FROM cash_point_reset WHERE account_id=71") + "/"
        + one(query, "SELECT count(*) FROM feature_state WHERE k='cash_reset_v1' AND v='done'");
  }

  private static long one(java.sql.Statement query, String sql) throws java.sql.SQLException {
    try (var result = query.executeQuery(sql)) {
      require(result.next(), "no migration observation row");
      return result.getLong(1);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 4 && "--cash-migration".equals(args[0])) {
      verifyCashMigration(args[1], Path.of(args[2]), args[3]);
      return;
    }
    if (args.length == 5 && "--npc-snapshot".equals(args[0])) {
      npcSnapshot(args);
      return;
    }
    if (args.length < 3) {
      throw new IllegalArgumentException(
          "Usage: Phase4BalanceAndFeatureChecks <resourceRoot> <isolatedDb> <scratchDir>");
    }
    Path resourceRoot = Path.of(args[0]).toAbsolutePath().normalize();
    Path dbPath = Path.of(args[1]).toAbsolutePath().normalize();
    Path scratch = Path.of(args[2]).toAbsolutePath().normalize();
    Files.createDirectories(scratch);

    FormulaTables tables = FormulaTables.load(resourceRoot);
    SingleplayerBalanceProfile vanilla = SingleplayerBalanceProfile.VANILLA;
    SingleplayerBalanceProfile p4 = SingleplayerBalanceProfile.DEFAULT_PHASE4;

    double highArmor = verifyRatingCurves(tables, vanilla, p4);

    // 3. DamageFormulaEngine vanilla vs Phase 4 comparison
    var attacker =
        new DamageFormulaEngine.Actor(
            75,
            true,
            "PLAYER",
            Map.of(
                "AttackPower",
                10000.0,
                "HitRating",
                500.0,
                "CriticalRating",
                100000.0,
                "CriticalDamageRate",
                4.0,
                "BackAtkDmgRate",
                2.2));
    var defender = new DamageFormulaEngine.Actor(75, false, "BOSS", Map.of("Armor", highArmor));
    var atk = new DamageFormulaEngine.Attack(1.0, true, false);
    long vDmg =
        new DamageFormulaEngine(tables, vanilla).roll(attacker, defender, atk, 0.5, 0.0).amount();
    long p4Dmg =
        new DamageFormulaEngine(tables, p4).roll(attacker, defender, atk, 0.5, 0.0).amount();
    require(p4Dmg > 0 && vDmg > 0, "Non-positive damage");

    verifyProfileReload(scratch, p4, vanilla);

    // 5. Track 4 CollectionPassiveService + SoloEndgamePolicy against real SDB & isolated DB
    var colCatalog = CollectionPassiveService.catalog(resourceRoot.toString());
    require(
        colCatalog.size() >= 100,
        "Expected >=100 real collection entries, found " + colCatalog.size());
    var endgameCatalog = SoloEndgamePolicy.catalog(resourceRoot.toString());
    require(
        endgameCatalog.raidRegions() >= 5 && endgameCatalog.parallelMazeCandidates() >= 20,
        "Expected real Raid/Maze SDB catalog, got " + endgameCatalog);

    verifyIsolatedDatabase(resourceRoot, dbPath, tables, vanilla, p4, colCatalog);

    System.out.printf(
        "PASS phase4_balance_and_features=true collections=%d raid_regions=%d maze_candidates=%d "
            + "p4_dmg=%d vanilla_dmg=%d%n",
        colCatalog.size(),
        endgameCatalog.raidRegions(),
        endgameCatalog.parallelMazeCandidates(),
        p4Dmg,
        vDmg);
  }

  private static double verifyRatingCurves(
      FormulaTables tables, SingleplayerBalanceProfile vanilla, SingleplayerBalanceProfile p4) {
    // 1. Armor curve: Lv<15 stays native, Lv>=15 uses smooth d=min(0.85,
    // armor/(armor+1.25*K(level)))
    double basis75 = tables.armorBasis(75);
    double highArmor = basis75 * 100.0;
    double nativeRed75 = tables.rating("Armor", highArmor, 75);
    double p4Red75 = p4.armorReduction(75, highArmor, basis75, nativeRed75);
    require(
        Math.abs(p4Red75 - 0.85) < 1e-9,
        "Expected 0.85 armor reduction cap at extreme armor, got " + p4Red75);
    double midArmor = basis75 * 1.25;
    double p4Mid = p4.armorReduction(75, midArmor, basis75, nativeRed75);
    require(Math.abs(p4Mid - 0.50) < 1e-9, "Expected exact 0.50 at armor=1.25*K, got " + p4Mid);
    double lv10Native = tables.rating("Armor", 500, 10);
    require(
        Math.abs(p4.armorReduction(10, 500, tables.armorBasis(10), lv10Native) - lv10Native)
            < 1e-12,
        "Lv<15 must stay native");

    // 2. Crit soft-cap & Back-Attack clamp
    require(Math.abs(p4.effectiveCriticalRate(2.2) - 2.2) < 1e-12, "Crit below knee changed");
    require(Math.abs(p4.effectiveCriticalRate(3.0) - 2.4) < 1e-12, "Crit soft-cap tail mismatch");
    require(Math.abs(p4.effectiveCriticalRate(10.0) - 2.8) < 1e-12, "Crit hard-cap mismatch");
    require(Math.abs(p4.effectiveBackAttackRate(2.5) - 1.75) < 1e-12, "Back-attack cap mismatch");
    require(
        Math.abs(vanilla.effectiveCriticalRate(5.0) - 5.0) < 1e-12,
        "Vanilla crit must not be capped");
    return highArmor;
  }

  private static void verifyIsolatedDatabase(
      Path resourceRoot,
      Path dbPath,
      FormulaTables tables,
      SingleplayerBalanceProfile vanilla,
      SingleplayerBalanceProfile p4,
      Map<String, CollectionPassiveService.Entry> colCatalog)
      throws Exception {
    try (Database db =
        new Database(dbPath.toString(), SoloBalance.from(new java.util.Properties()))) {
      FeatureSchema.apply(db, resourceRoot.toString());
      // Find an existing character in isolated DB
      long charId = -1, accId = -1;
      int charLv = 1;
      String charCls = "WARRIOR";
      try (Connection connection = db.open();
          var rs =
              connection
                  .createStatement()
                  .executeQuery(
                      "SELECT ch.id, ch.account_id, ch.level, COALESCE(ci.Id,'WARRIOR') FROM game_character ch "
                          + "LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id "
                          + "ORDER BY ch.id LIMIT 1")) {
        if (rs.next()) {
          charId = rs.getLong(1);
          accId = rs.getLong(2);
          charLv = Math.max(1, rs.getInt(3));
          charCls = rs.getString(4);
        }
      }
      require(charId > 0 && accId > 0, "Expected at least one character in isolated DB");

      verifyCollectionUnlock(db, resourceRoot, colCatalog, charId, accId, charLv, charCls);

      verifySoloRaid(db, resourceRoot, charId);

      verifyNpcScaling(db, tables, vanilla, p4);
    }
  }

  private static void verifyProfileReload(
      Path scratch, SingleplayerBalanceProfile p4, SingleplayerBalanceProfile vanilla)
      throws Exception {
    // 4. Hot-reload profile file + invalid file rejection
    Path profFile = scratch.resolve("p4-balance.properties");
    Files.writeString(
        profFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.80
        singleplayer.rebalance.phase4.toughness.vulnerable-multiplier=1.22
        """,
        StandardCharsets.UTF_8);
    System.setProperty("singleplayer.rebalance.phase4.profile.file", profFile.toString());
    try {
      SoloBalance solo = SoloBalance.from(new java.util.Properties());
      SingleplayerBalanceProfile loaded = SingleplayerBalanceProfile.resolve(solo);
      require(
          loaded.active() && Math.abs(loaded.armorReductionCap() - 0.80) < 1e-9,
          "Hot profile did not load");
      // Track 2 ToughnessEngine policy wiring check!
      ToughnessEngine.Policy tp = ToughnessEngine.Policy.fromProfile(loaded);
      require(
          Math.abs(tp.vulnerableMultiplier() - 1.22) < 1e-9,
          "Toughness policy did not consume Track 3 profile");
      // Vanilla must disable Phase 4 regardless of profile file
      require(
          !SingleplayerBalanceProfile.resolve(SoloBalance.VANILLA).active(),
          "Vanilla must disable Phase 4");
      // Auto-gold +-20%
      require(
          p4.autoGold(1000, 0.0) == 800
              && p4.autoGold(1000, 1.0) == 1200
              && vanilla.autoGold(1000, 0.0) == 1000,
          "Auto-gold variance mismatch");
    } finally {
      System.clearProperty("singleplayer.rebalance.phase4.profile.file");
    }
  }

  private static void verifyCollectionUnlock(
      Database db,
      Path resourceRoot,
      Map<String, CollectionPassiveService.Entry> colCatalog,
      long charId,
      long accId,
      int charLv,
      String charCls)
      throws Exception {
    // A first-unlock test must choose an obtainable pet that this fixture account does not own.
    var alreadyOwned = Set.copyOf(CollectionPassiveService.unlockedForCharacter(db, charId));
    CollectionPassiveService.Entry petEntry = colCatalog.values().stream()
        .filter(entry -> entry.category() == CollectionPassiveService.Category.PET)
        .filter(entry -> entry.registrations().isEmpty() && !entry.rewardStatus().isEmpty())
        .filter(entry -> !alreadyOwned.contains(entry.category().name() + ":" + entry.id()))
        .min(java.util.Comparator.comparing(CollectionPassiveService.Entry::id))
        .orElseThrow(() -> new AssertionError("No unowned, directly unlockable PET in fixture"));
    var eqDao = new org.jfzr.data.dao.EquipmentDao(db, resourceRoot.toString());
    var snap = eqDao.snapshot(charId);
    PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
    Map<String, Double> beforeStats = calc.calculate(charCls, charLv, snap).values();
    require(
        CollectionPassiveService.unlock(
            db, resourceRoot.toString(), accId, petEntry.category(), petEntry.id()),
        "First collection unlock should return true");
    require(
        !CollectionPassiveService.unlock(
            db, resourceRoot.toString(), accId, petEntry.category(), petEntry.id()),
        "Duplicate collection unlock must be idempotent");
    Map<String, Double> bonus =
        CollectionPassiveService.bonuses(db, resourceRoot.toString(), charId);
    require(!bonus.isEmpty(), "Unlocked collection bonus empty");
    Map<String, Double> afterStats = calc.calculate(charCls, charLv, snap).values();
    String statKey = petEntry.rewardStatus().keySet().iterator().next();
    double expectedDelta = petEntry.rewardStatus().get(statKey);
    double actualDelta =
        afterStats.getOrDefault(statKey, 0.0) - beforeStats.getOrDefault(statKey, 0.0);
    require(
        actualDelta >= expectedDelta - 1e-6,
        "PlayerStatusCalculator did not reflect collection bonus for "
            + statKey
            + ": delta="
            + actualDelta
            + " expected="
            + expectedDelta);
  }

  private static void verifySoloRaid(Database db, Path resourceRoot, long charId) throws Exception {
    // Solo endgame policy verification
    var raidDecision =
        SoloEndgamePolicy.evaluateEntry(
            db, resourceRoot.toString(), charId, SoloEndgamePolicy.Mode.RAID, "RgRd01");
    require(
        raidDecision.allowed() && Math.abs(raidDecision.hpScale() - 0.57) < 1e-9,
        "Solo Raid entry should be authorized with Hero solo HP scaling: " + raidDecision);
    int c1 =
        SoloEndgamePolicy.recordCompletion(
            db, charId, SoloEndgamePolicy.Mode.RAID, "RgRd01", "run-001");
    int c2 =
        SoloEndgamePolicy.recordCompletion(
            db, charId, SoloEndgamePolicy.Mode.RAID, "RgRd01", "run-001");
    require(c1 == 1 && c2 == 1, "Solo endgame completion must be idempotent per runId");
    verifySoloRaidReadFailure(resourceRoot, charId);
  }

  private static void verifySoloRaidReadFailure(Path resourceRoot, long charId) throws Exception {
    Path tempDir = Files.createTempDirectory("solo-endgame-sql-error-");
    Path brokenDbPath = tempDir.resolve("missing-progress.db");
    String period = SoloEndgamePolicy.currentPeriod(SoloEndgamePolicy.Mode.RAID);
    try (Database brokenDb =
        new Database(brokenDbPath.toString(), SoloBalance.from(new java.util.Properties()))) {
      try (Connection conn = brokenDb.open();
          var st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p4_daily_evidence("
                + "owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))");
        try (var ps =
            conn.prepareStatement(
                "INSERT INTO p4_daily_evidence(owner, event_id) VALUES(?, ?)")) {
          ps.setLong(1, charId);
          ps.setString(2, "endgame:RAID:RgRd01:run-001");
          ps.executeUpdate();
        }
      }
      requireIllegalStateWithSqlCause(
          () ->
              SoloEndgamePolicy.usedRuns(
                  brokenDb, charId, SoloEndgamePolicy.Mode.RAID, "RgRd01", period),
          "usedRuns must throw IllegalStateException when p4_solo_endgame_progress is missing");
      requireIllegalStateWithSqlCause(
          () ->
              SoloEndgamePolicy.evaluateEntry(
                  brokenDb, resourceRoot.toString(), charId, SoloEndgamePolicy.Mode.RAID, "RgRd01"),
          "evaluateEntry must throw IllegalStateException on SQL read failure");
      requireIllegalStateWithSqlCause(
          () ->
              SoloEndgamePolicy.recordCompletion(
                  brokenDb, charId, SoloEndgamePolicy.Mode.RAID, "RgRd01", "run-001"),
          "idempotent recordCompletion must throw IllegalStateException on SQL read failure");
    } finally {
      for (String name :
          java.util.List.of(
              "missing-progress.db-wal", "missing-progress.db-shm",
              "missing-progress.db-journal", "missing-progress.db")) {
        Files.deleteIfExists(tempDir.resolve(name));
      }
      Files.deleteIfExists(tempDir);
    }
  }

  private static void requireIllegalStateWithSqlCause(Runnable action, String message) {
    try {
      action.run();
      throw new AssertionError(message);
    } catch (IllegalStateException expected) {
      require(
          expected.getCause() instanceof SQLException,
          message + " (expected SQLException cause, got " + expected.getCause() + ")");
    }
  }

  private static void verifyNpcScaling(
      Database db,
      FormulaTables tables,
      SingleplayerBalanceProfile vanilla,
      SingleplayerBalanceProfile p4)
      throws Exception {
    // NpcCombatStatsResolver Phase 4 difficulty scaling check
    var vRes = new NpcCombatStatsResolver(db, tables, 70, "HERO", false, vanilla);
    var p4Res = new NpcCombatStatsResolver(db, tables, 70, "HERO", false, p4);
    String sampleNpc = null;
    try (Connection currentConnection = db.open();
        var rs =
            currentConnection
                .createStatement()
                .executeQuery(
                    "SELECT Id FROM Npc WHERE COALESCE(_parent_type,'')='' AND COALESCE(RaceId,'')<>'Destructibleobject' LIMIT 1")) {
      if (rs.next()) {
        sampleNpc = rs.getString(1);
      }
    }
    require(sampleNpc != null, "Missing sample NPC");
    var vs = vRes.get(sampleNpc).orElseThrow();
    var ps = p4Res.get(sampleNpc).orElseThrow();
    require(
        ps.maxHp() <= vs.maxHp()
            && ps.actor().stats().get("AttackPower") < vs.actor().stats().get("AttackPower"),
        "Phase 4 Hero scaling should reduce solo NPC HP & ATK");
  }
}
