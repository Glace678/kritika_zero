// 【模块职责】以离线样本检查单机经验曲线、装备抽取和存储规则。
// 【上游入口与下游输出】CLI 读静态目录与配置，创建内存 SQLite 台账做独立回滚和保底演算。
// 【线程模型与不变量】试验台账不复用真实存档；配置输入与随机试验记录分离。
// 【安全修改指南（供人类与轻量 AI 阅读）】改变掉落或仓库政策时重跑本 CLI，勿把样本结果当线上概率承诺。

package org.jfzr.balance;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.launcher.ExperiencePolicy;

/**
 * Read-only offline evidence adapter; emits only aggregates. Pity trial transactions live in a
 * separate in-memory SQLite database. Not loaded by the game or registered as a network action.
 */
public final class WorldBalanceAudit {
  private WorldBalanceAudit() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      throw new IllegalArgumentException(
          "WorldBalanceAudit <catalog.db> <actual-config.properties>");
    }

    Properties props = new Properties();
    try (var in = java.nio.file.Files.newInputStream(Path.of(args[1]))) {
      props.load(in);
    }
    WorldTuning worldTuning = WorldTuning.from(props);
    String url =
        "jdbc:sqlite:"
            + Path.of(args[0]).toAbsolutePath().toUri().toASCIIString()
            + "?mode=ro&immutable=1";
    Class.forName("org.sqlite.JDBC");
    try (var cat = DriverManager.getConnection(url);
        var ledger = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (var statement = cat.createStatement()) {
        statement.execute("PRAGMA query_only=ON");
        statement.execute("PRAGMA temp_store=MEMORY");
      }
      SoloProgressionPolicy.init(ledger, true);
      var cls = eligibleClasses(cat);
      int cap = SoloProgressionPolicy.maxLevel(cat), launch = ExperiencePolicy.get(cat);
      if (cls.isEmpty() || cap < 2) {
        throw new IllegalStateException("Missing class or progression catalog");
      }

      var loot = new SoloLootPolicy();
      var random = new Random(0x35dbbdL);
      TrialResults trials = runLootTrials(cat, ledger, worldTuning, cls, cap, loot, random);
      verifyRollback(ledger, worldTuning);
      verifyGuarantees(cat, cls, cap, loot, random, worldTuning);
      int storageCases = auditStorage(cap);
      printLootSummary(trials, storageCases, cap, launch, cls.size(), worldTuning);
      printExperienceCurve(cat, cap, launch, worldTuning);
    }
  }

  private record TrialResults(
      int own,
      int biasedOwn,
      int guarantees,
      int maxDry,
      int high,
      Map<String, Integer> tierCounts,
      int[][] diff) {}

  private static List<Integer> eligibleClasses(Connection cat) throws SQLException {
    var cls = new ArrayList<Integer>();
    try (var currentStatement = cat.createStatement();
        var rows =
            currentStatement.executeQuery(
                "SELECT DISTINCT CAST(ClassType AS INTEGER) FROM ClassInfo WHERE lower(IsCreateableClass) IN ('true','1') ORDER BY 1")) {
      while (rows.next()) {
        cls.add(rows.getInt(1));
      }
    }
    return cls;
  }

  private static TrialResults runLootTrials(
      Connection cat,
      Connection ledger,
      WorldTuning worldTuning,
      List<Integer> cls,
      int cap,
      SoloLootPolicy loot,
      Random random)
      throws Exception {
    int own = 0, biasedOwn = 0, guarantees = 0, maxDry = 0, high = 0;
    var tierCounts = new TreeMap<String, Integer>();
    int[][] diff = new int[4][3];
    int[] streak = new int[cls.size()];
    for (int n = 0; n < 1000; n++) {
      int i = n % cls.size(), level = 1 + (n * 17) % cap, d = (n / cls.size()) % 4;
      int miss = SoloLootPolicy.misses(ledger, 1 + i);
      if (miss != streak[i]) {
        throw new AssertionError("Pity session mismatch");
      }

      var ticket = SoloLootPolicy.ticket(random, worldTuning, d, 0, miss, true);
      var currentGear =
          loot.pick(cat, new SoloLootPolicy.Owner(level, cls.get(i)), level, ticket, random);
      if (currentGear == null || currentGear.level() > level || currentGear.stats().isEmpty()) {
        throw new AssertionError(
            "Missing native template at level " + level + ", class " + cls.get(i));
      }

      if (currentGear.wearable()) {
        own++;
      }

      if (ticket.guaranteed()) {
        guarantees++;
      } else if (currentGear.wearable()) {
        biasedOwn++;
      }

      boolean good = currentGear.wearable() && SoloLootPolicy.premium(currentGear.grade());
      if (ticket.guaranteed() && !good) {
        throw new AssertionError("Invalid guarantee");
      }

      if (good) {
        high++;
      }

      streak[i] = good ? 0 : miss + 1;
      maxDry = Math.max(maxDry, streak[i]);
      if (streak[i] >= worldTuning.pityLimit()) {
        throw new AssertionError("Unbounded dry streak");
      }

      SoloLootPolicy.record(ledger, 1 + i, miss, good, worldTuning.pityLimit());
      tierCounts.merge(currentGear.grade(), 1, Integer::sum);
      diff[d][0]++;
      if (currentGear.wearable()) {
        diff[d][1]++;
      }
      if (good) {
        diff[d][2]++;
      }
    }
    return new TrialResults(own, biasedOwn, guarantees, maxDry, high, tierCounts, diff);
  }

  private static void verifyRollback(Connection ledger, WorldTuning worldTuning)
      throws SQLException {
    // Independent rollback and persistence checks: neither a failed award nor another owner may
    // spend an accrued guarantee.
    int prior = SoloLootPolicy.misses(ledger, 1);
    ledger.setAutoCommit(false);
    SoloLootPolicy.record(ledger, 1, prior, true, worldTuning.pityLimit());
    ledger.rollback();
    ledger.setAutoCommit(true);
    if (SoloLootPolicy.misses(ledger, 1) != prior || SoloLootPolicy.misses(ledger, 100001) != 0) {
      throw new AssertionError("Rollback/isolation");
    }
  }

  private static void verifyGuarantees(
      Connection cat,
      List<Integer> cls,
      int cap,
      SoloLootPolicy loot,
      Random random,
      WorldTuning worldTuning)
      throws SQLException {
    for (var cl : cls) {
      for (int level = 1; level <= cap; level++) {
        var ticket =
            SoloLootPolicy.ticket(random, worldTuning, 0, 0, worldTuning.pityLimit() - 1, true);
        var gear = loot.pick(cat, new SoloLootPolicy.Owner(level, cl), level, ticket, random);
        if (gear == null || !gear.wearable() || !SoloLootPolicy.premium(gear.grade())) {
          throw new AssertionError("Guarantee pool coverage");
        }
      }
    }
  }

  private static int auditStorage(int cap) {
    int[][] storageCases = {
      {1, 35}, {14, 35}, {15, 48}, {34, 48}, {35, 64}, {54, 64}, {55, 80}, {cap, 80}
    };
    for (var row : storageCases) {
      if (SoloCatalogPolicy.storage(35, row[0]) != row[1]
          || SoloCatalogPolicy.storage(100, row[0]) != 100) {
        throw new AssertionError("Storage tier or entitlement regression");
      }
    }
    return storageCases.length;
  }

  private static void printLootSummary(
      TrialResults trials,
      int storageCases,
      int cap,
      int launch,
      int classCount,
      WorldTuning worldTuning) {
    System.out.println("CHECKS\t" + (cap * classCount) + "\t" + storageCases);
    System.out.println(
        "BOSS\t1000\t"
            + trials.own()
            + "\t"
            + trials.biasedOwn()
            + "\t"
            + trials.guarantees()
            + "\t"
            + trials.maxDry()
            + "\t"
            + trials.high()
            + "\t"
            + worldTuning.pityLimit()
            + "\t"
            + worldTuning.smartPercent());
    trials.tierCounts().forEach((mainKey, v) -> System.out.println("GRADE\t" + mainKey + "\t" + v));
    for (int d = 0; d < 4; d++) {
      System.out.println(
          "DIFF\t"
              + d
              + "\t"
              + trials.diff()[d][0]
              + "\t"
              + trials.diff()[d][1]
              + "\t"
              + trials.diff()[d][2]);
    }

    System.out.println(
        "GLOBAL\t"
            + cap
            + "\t"
            + launch
            + "\t"
            + classCount
            + "\t"
            + worldTuning.mainPercent()
            + "\t"
            + worldTuning.sidePercent());
  }

  private static void printExperienceCurve(
      Connection cat, int cap, int launch, WorldTuning worldTuning) throws Exception {
    for (int l = 1; l <= cap; l++) {
      long required = CharacterProgressionDao.required(cat, l);
      var row = new StringBuilder("XP\t").append(l).append('\t').append(required);
      for (int delta = -5; delta <= 3; delta++) {
        int npc = Math.clamp(l + delta, 1, cap);
        long base = npcExperience(cat, npc);
        row.append('\t')
            .append(
                Math.multiplyExact(
                    launch,
                    SoloProgressionPolicy.kill(base, required, l, npc, cap, launch, worldTuning)));
      }
      System.out.println(row);
    }
  }

  private static long npcExperience(Connection cat, int npc) throws SQLException {
    try (var findMonsterExpCurve =
        cat.prepareStatement("SELECT base_exp FROM monster_exp_curve WHERE level=?")) {
      findMonsterExpCurve.setInt(1, npc);
      try (var currentRows = findMonsterExpCurve.executeQuery()) {
        if (!currentRows.next()) {
          throw new SQLException("Missing NPC XP");
        }
        return currentRows.getLong(1);
      }
    }
  }
}
