/* 【模块职责】L028 红队回归测试：验证小号助战数据库权威战力加成、内存等级上限校验与 AI 战术帧边界不变量。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时隔离 SQLite 库，退出码 0 代表全部红队断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不修改线上 jfzr.db 或原版 Resource 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 AltSquadCompanionService 战力加成或 evaluateTick 逻辑后须重跑本测试。
 */

package org.jfzr.zenith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.feature.zenith.AltSquadCompanionService;
import org.jfzr.feature.zenith.AltSquadCompanionService.ActionDecision;
import org.jfzr.feature.zenith.AltSquadCompanionService.CompanionCommand;
import org.jfzr.feature.zenith.AltSquadCompanionService.CompanionMember;
import org.jfzr.feature.zenith.AltSquadCompanionService.SquadStatBonus;
import org.jfzr.feature.zenith.AltSquadCompanionService.TacticalRole;

public final class L028StatAndAiBoundsTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l028_stat_ai_bounds_");
    try {
      var svc = new AltSquadCompanionService();
      verifyDbAuthoritativeBonusRefresh(tempDir, svc);
      verifyFairPlayBanZeroBonusAndLoadSquadRejection(tempDir, svc);
      verifyDbAuthoritativeCharacterBanAndReadOnly(tempDir, svc);
      verifyMemoryBonusOverCapAndNullRoleFiltering(svc);
      verifyEvaluateTickBoundsAndInvariants(svc);
      System.out.println("L028_STAT_AND_AI_BOUNDS_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyDbAuthoritativeBonusRefresh(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path dbFile = dir.resolve("l028_db_auth.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE account ("
          + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("INSERT INTO account VALUES (10, 'player10', 0), (20, 'foreign20', 0)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'Leader', 70, 1, NULL),"
          + "(102, 10, 'AltNear', 70, 2, NULL),"
          + "(103, 10, 'AltGuard', 68, 3, NULL),"
          + "(104, 10, 'AltSupport', 65, 4, NULL),"
          + "(201, 20, 'ForeignHero', 70, 1, NULL)");

      List<TacticalRole> roles = List.of(
          TacticalRole.ROLE_ATTACKER_NEAR,
          TacticalRole.ROLE_DEFENDER_NEAR,
          TacticalRole.ROLE_SUPPORTER);
      svc.saveSquad(conn, 10L, 101L, List.of(102L, 103L, 104L), roles);

      SquadStatBonus full = svc.computeSquadBonus(conn, 10L, 101L);
      check(full.activeCompanions() == 3 && full.distinctRoles() == 3
          && full.attackBonusRate() > 0.05 && full.defenseBonusRate() > 0.05
          && full.critRateBonus() > 0.0 && full.maxHpBonusRate() > 0.05,
          "Full DB squad bonus expected 3 active companions, got " + full);

      // Soft-delete one companion -> bonus immediately drops to 2 active companions
      st.execute("UPDATE game_character SET delete_at = '2026-12-30T00:00:00Z' WHERE id = 104");
      SquadStatBonus afterSoftDel = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterSoftDel.activeCompanions() == 2 && afterSoftDel.distinctRoles() == 2
          && afterSoftDel.attackBonusRate() < full.attackBonusRate()
          && afterSoftDel.defenseBonusRate() < full.defenseBonusRate(),
          "Soft-deleted companion must be excluded immediately, got " + afterSoftDel);

      // Hard-delete another companion -> bonus immediately drops to 1 active companion
      st.execute("DELETE FROM game_character WHERE id = 103");
      SquadStatBonus afterHardDel = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterHardDel.activeCompanions() == 1 && afterHardDel.distinctRoles() == 1
          && afterHardDel.defenseBonusRate() == 0.0 && afterHardDel.attackBonusRate() > 0.0,
          "Hard-deleted companion must be excluded immediately, got " + afterHardDel);

      // Downgrade remaining companion level 70 -> 10 -> attack/crit bonus immediately drops
      st.execute("UPDATE game_character SET level = 10 WHERE id = 102");
      SquadStatBonus afterDowngrade = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterDowngrade.activeCompanions() == 1
          && afterDowngrade.attackBonusRate() < afterHardDel.attackBonusRate()
          && afterDowngrade.critRateBonus() < afterHardDel.critRateBonus(),
          "Level downgrade must immediately reduce DB bonus, got " + afterDowngrade);

      // Ban account -> DB bonus immediately drops to zero while loadSquad strictly rejects
      st.execute("UPDATE account SET banned = 1 WHERE id = 10");
      SquadStatBonus afterBan = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterBan.activeCompanions() == 0 && afterBan.distinctRoles() == 0
          && afterBan.attackBonusRate() == 0.0 && afterBan.defenseBonusRate() == 0.0
          && afterBan.critRateBonus() == 0.0 && afterBan.maxHpBonusRate() == 0.0,
          "Banned account must immediately yield zero bonus, got " + afterBan);
      checkThrows(IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "Banned account must be rejected by loadSquad");

      // Unban account -> bonus restores
      st.execute("UPDATE account SET banned = 0 WHERE id = 10");
      SquadStatBonus afterUnban = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterUnban.activeCompanions() == 1
          && afterUnban.attackBonusRate() == afterDowngrade.attackBonusRate(),
          "Unbanned account must restore live bonus, got " + afterUnban);

      // Forged over-cap level in DB (level=99999) -> filtered out by MAX_COMPANION_LEVEL
      st.execute("UPDATE game_character SET level = 99999 WHERE id = 102");
      SquadStatBonus afterOverCapDb = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterOverCapDb.activeCompanions() == 0 && afterOverCapDb.attackBonusRate() == 0.0,
          "Over-cap DB level 99999 must not grant bonus, got " + afterOverCapDb);

      // Ownership and parameter checks
      checkThrows(IllegalArgumentException.class,
          () -> svc.computeSquadBonus(null, 10L, 101L),
          "Null connection must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> svc.computeSquadBonus(conn, 20L, 101L),
          "Foreign account must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> svc.computeSquadBonus(conn, 0L, 101L),
          "Non-positive accountId must be rejected");
    }
    System.out.println("[PASS] DB-authoritative computeSquadBonus refresh on delete/downgrade/ban");
  }

  private static void verifyFairPlayBanZeroBonusAndLoadSquadRejection(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path dbFile = dir.resolve("l028_fairplay_bonus.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long nowSec = System.currentTimeMillis() / 1000L;
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE account ("
          + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE p9_fairplay_bans ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL, "
          + "expires_at INTEGER NOT NULL, target_type TEXT NOT NULL, target_value TEXT NOT NULL, "
          + "reason TEXT NOT NULL, actor TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO account VALUES (10, 'fp_hero', 0)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'Leader', 70, 1, NULL),"
          + "(102, 10, 'AltNear', 70, 2, NULL)");

      svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      SquadStatBonus baseline = svc.computeSquadBonus(conn, 10L, 101L);
      check(baseline.activeCompanions() == 1 && baseline.attackBonusRate() > 0.0,
          "Baseline FairPlay test bonus must be positive, got " + baseline);

      // Active FairPlay ACCOUNT ban -> computeSquadBonus returns zero, loadSquad throws
      st.execute("INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
          + "VALUES (" + nowSec + ", 0, 'ACCOUNT', '10', 'cheat', 'gm', 1)");
      SquadStatBonus acctBannedBonus = svc.computeSquadBonus(conn, 10L, 101L);
      check(acctBannedBonus.activeCompanions() == 0 && acctBannedBonus.distinctRoles() == 0
          && acctBannedBonus.attackBonusRate() == 0.0 && acctBannedBonus.defenseBonusRate() == 0.0
          && acctBannedBonus.critRateBonus() == 0.0 && acctBannedBonus.maxHpBonusRate() == 0.0,
          "FairPlay ACCOUNT ban must yield zero bonus, got " + acctBannedBonus);
      checkThrows(IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "FairPlay ACCOUNT ban must be rejected by loadSquad");

      // Deactivate ACCOUNT ban -> bonus & loadSquad immediately restore
      st.execute("UPDATE p9_fairplay_bans SET active = 0 WHERE target_type = 'ACCOUNT' AND target_value = '10'");
      SquadStatBonus afterAcctRevoke = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterAcctRevoke.equals(baseline) && svc.loadSquad(conn, 10L, 101L).size() == 1,
          "Revoked FairPlay ACCOUNT ban must restore bonus and loadSquad, got " + afterAcctRevoke);

      // Active FairPlay CHARACTER ban on leader -> computeSquadBonus returns zero, loadSquad throws
      st.execute("INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
          + "VALUES (" + nowSec + ", " + (nowSec + 3600) + ", 'CHARACTER', '101', 'leader_ban', 'gm', 1)");
      SquadStatBonus leaderBannedBonus = svc.computeSquadBonus(conn, 10L, 101L);
      check(leaderBannedBonus.activeCompanions() == 0 && leaderBannedBonus.attackBonusRate() == 0.0,
          "FairPlay leader CHARACTER ban must yield zero bonus, got " + leaderBannedBonus);
      checkThrows(IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "FairPlay leader CHARACTER ban must be rejected by loadSquad");

      // Expire leader ban -> bonus & loadSquad restore
      st.execute("UPDATE p9_fairplay_bans SET expires_at = " + (nowSec - 60)
          + " WHERE target_type = 'CHARACTER' AND target_value = '101'");
      SquadStatBonus afterLeaderExpire = svc.computeSquadBonus(conn, 10L, 101L);
      check(afterLeaderExpire.equals(baseline) && svc.loadSquad(conn, 10L, 101L).size() == 1,
          "Expired FairPlay leader ban must restore bonus and loadSquad, got " + afterLeaderExpire);
    }
    System.out.println("[PASS] FairPlay ACCOUNT/CHARACTER ban zero-bonus vs loadSquad rejection contract");
  }

  private static void verifyDbAuthoritativeCharacterBanAndReadOnly(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path dbFile = dir.resolve("l028_char_ban.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT, "
          + "banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'Leader', 70, 1, NULL, 0),"
          + "(102, 10, 'AltOk', 70, 2, NULL, 0),"
          + "(103, 10, 'AltBanned', 70, 3, NULL, 0)");
      svc.saveSquad(conn, 10L, 101L, List.of(102L, 103L),
          List.of(TacticalRole.ROLE_ATTACKER_NEAR, TacticalRole.ROLE_DEFENDER_NEAR));
      st.execute("UPDATE game_character SET banned = 1 WHERE id = 103");
    }

    List<String> executedSql = new ArrayList<>();
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      SquadStatBonus roBonus = svc.computeSquadBonus(roConn, 10L, 101L);
      check(roBonus.activeCompanions() == 1 && roBonus.distinctRoles() == 1
          && roBonus.defenseBonusRate() == 0.0 && roBonus.attackBonusRate() > 0.0,
          "Read-only DB bonus must exclude banned character 103, got " + roBonus);
    }

    Path emptyDb = dir.resolve("l028_empty_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + emptyDb.toAbsolutePath())) {
      check(!init.isClosed(), "Empty DB created");
    }
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + emptyDb.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      SquadStatBonus emptyBonus = svc.computeSquadBonus(roConn, 10L, 101L);
      check(emptyBonus.activeCompanions() == 0 && emptyBonus.attackBonusRate() == 0.0,
          "Read-only empty DB bonus must be zero, got " + emptyBonus);
    }

    check(!executedSql.isEmpty(), "Expected SELECT SQL on read-only path");
    for (String sql : executedSql) {
      String trimmed = sql.stripLeading().toUpperCase(Locale.ROOT);
      check(trimmed.startsWith("SELECT "), "Read-only computeSquadBonus executed non-SELECT SQL: " + sql);
    }
    System.out.println("[PASS] Character-level ban filtering & read-only zero-DDL/PRAGMA contract");
  }

  private static void verifyMemoryBonusOverCapAndNullRoleFiltering(AltSquadCompanionService svc) {
    // Forged level 99999 and 71 must be filtered out, never clamped to level 70
    List<CompanionMember> forged = List.of(
        new CompanionMember(10L, "Forged99999", 99999, 1, TacticalRole.ROLE_ATTACKER_NEAR),
        new CompanionMember(11L, "Forged71", AltSquadCompanionService.MAX_COMPANION_LEVEL + 1, 2,
            TacticalRole.ROLE_DEFENDER_NEAR),
        new CompanionMember(12L, "NullRole", 70, 3, null));
    SquadStatBonus forgedBonus = svc.computeSquadBonus(forged);
    check(forgedBonus.activeCompanions() == 0 && forgedBonus.distinctRoles() == 0
        && forgedBonus.attackBonusRate() == 0.0 && forgedBonus.defenseBonusRate() == 0.0
        && forgedBonus.critRateBonus() == 0.0 && forgedBonus.maxHpBonusRate() == 0.0,
        "Forged over-cap levels and null role must yield zero bonus, got " + forgedBonus);

    // Invalid entries before valid entries must not poison seen set or consume slots
    List<CompanionMember> mixed = new ArrayList<>();
    mixed.add(null);
    mixed.add(new CompanionMember(10L, "ForgedSameId", 99999, 1, TacticalRole.ROLE_ATTACKER_NEAR));
    mixed.add(new CompanionMember(11L, "NullRoleSameId", 70, 2, null));
    mixed.add(new CompanionMember(10L, "Valid10", 70, 1, TacticalRole.ROLE_ATTACKER_NEAR));
    mixed.add(new CompanionMember(11L, "Valid11", 70, 2, TacticalRole.ROLE_DEFENDER_NEAR));
    mixed.add(new CompanionMember(12L, "Valid12", 1, 3, TacticalRole.ROLE_SUPPORTER));
    mixed.add(new CompanionMember(13L, "ValidFourth", 70, 4, TacticalRole.ROLE_ATTACKER_FAR));
    SquadStatBonus mixedBonus = svc.computeSquadBonus(mixed);
    check(mixedBonus.activeCompanions() == 3 && mixedBonus.distinctRoles() == 3,
        "Invalid entries must not consume slots or block later valid same-id entries, got " + mixedBonus);
    System.out.println("[PASS] Memory computeSquadBonus over-cap & null-role filtering");
  }

  private static void verifyEvaluateTickBoundsAndInvariants(AltSquadCompanionService svc) {
    var rule = new SoloRaidDirector.Rule("RgRd01", 1, 4, 300);

    // Null and empty squad
    check(svc.evaluateTick(null, rule, false, true, 4, false, 0.90).isEmpty(),
        "evaluateTick(null) must return empty list");
    check(svc.evaluateTick(List.of(), rule, false, true, 4, false, 0.90).isEmpty(),
        "evaluateTick(empty) must return empty list");

    // 6 duplicate copies of the same alt -> deduplicated to 1 command
    CompanionMember dup = new CompanionMember(201L, "DupAlt", 70, 1, TacticalRole.ROLE_ATTACKER_NEAR);
    List<CompanionMember> sixDups = List.of(dup, dup, dup, dup, dup, dup);
    List<CompanionCommand> dupCmds = svc.evaluateTick(sixDups, rule, false, false, 4, false, 0.90);
    check(dupCmds.size() == 1 && dupCmds.get(0).characterId() == 201L
        && dupCmds.get(0).decision() == ActionDecision.BASIC_COMBO,
        "6 duplicate alts must deduplicate to 1 command, got " + dupCmds);

    // 5 distinct valid alts -> capped to MAX_COMPANIONS (3)
    List<CompanionMember> fiveValid = List.of(
        new CompanionMember(1L, "A", 70, 1, TacticalRole.ROLE_ATTACKER_NEAR),
        new CompanionMember(2L, "B", 70, 2, TacticalRole.ROLE_DEFENDER_NEAR),
        new CompanionMember(3L, "C", 70, 3, TacticalRole.ROLE_SUPPORTER),
        new CompanionMember(4L, "D", 70, 4, TacticalRole.ROLE_ATTACKER_FAR),
        new CompanionMember(5L, "E", 70, 1, TacticalRole.ROLE_ATTACKER_NEAR));
    List<CompanionCommand> cappedCmds = svc.evaluateTick(fiveValid, rule, false, true, 4, false, 0.90);
    check(cappedCmds.size() == AltSquadCompanionService.MAX_COMPANIONS
        && cappedCmds.stream().allMatch(c -> c.decision() == ActionDecision.STEP_RAID_PLATE),
        "5 valid alts must cap to 3 STEP_RAID_PLATE commands, got " + cappedCmds);

    // Mixed invalid entries (null, <=0 id, <=0 level, >70 level, null role) must be filtered
    List<CompanionMember> dirty = new ArrayList<>();
    dirty.add(null);
    dirty.add(new CompanionMember(0L, "ZeroId", 70, 1, TacticalRole.ROLE_SUPPORTER));
    dirty.add(new CompanionMember(10L, "ZeroLv", 0, 1, TacticalRole.ROLE_SUPPORTER));
    dirty.add(new CompanionMember(11L, "OverCap", 99999, 1, TacticalRole.ROLE_SUPPORTER));
    dirty.add(new CompanionMember(12L, "NullRole", 70, 1, null));
    dirty.add(new CompanionMember(13L, "ValidSup", 65, 4, TacticalRole.ROLE_SUPPORTER));
    List<CompanionCommand> cleanCmds = svc.evaluateTick(dirty, rule, false, false, 4, true, 0.90);
    check(cleanCmds.size() == 1 && cleanCmds.get(0).characterId() == 13L
        && cleanCmds.get(0).decision() == ActionDecision.SYNERGY_BURST,
        "Dirty squad must filter invalid entries and emit only valid command, got " + cleanCmds);

    // requiredPlates <= 0 with playerOnRaidPlate=true must not throw IllegalArgumentException
    List<CompanionMember> trio = fiveValid.subList(0, 3);
    List<CompanionCommand> zeroPlates = svc.evaluateTick(trio, rule, false, true, 0, false, 0.90);
    check(zeroPlates.size() == 3
        && zeroPlates.stream().allMatch(c -> c.decision() == ActionDecision.BASIC_COMBO),
        "requiredPlates=0 must not throw and must fall back to BASIC_COMBO, got " + zeroPlates);
    List<CompanionCommand> negPlates = svc.evaluateTick(trio, rule, false, true, -3, true, 0.90);
    check(negPlates.size() == 3
        && negPlates.stream().allMatch(c -> c.decision() == ActionDecision.SYNERGY_BURST),
        "requiredPlates=-3 must not throw and must fall back to SYNERGY_BURST, got " + negPlates);

    // Non-finite leaderHpRatio (NaN, +Inf, -Inf) treated as 1.0 (no false GUARD_AND_HEAL)
    for (double badHp : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.5}) {
      List<CompanionCommand> cmds = svc.evaluateTick(trio, rule, false, false, 0, false, badHp);
      check(cmds.size() == 3
          && cmds.stream().noneMatch(c -> c.decision() == ActionDecision.GUARD_AND_HEAL),
          "leaderHpRatio=" + badHp + " must not trigger GUARD_AND_HEAL, got " + cmds);
    }

    // Negative finite leaderHpRatio clamped to 0.0 -> triggers GUARD_AND_HEAL for Defender & Supporter
    List<CompanionCommand> lowHpCmds = svc.evaluateTick(trio, rule, false, false, 0, false, -0.5);
    check(lowHpCmds.size() == 3
        && lowHpCmds.get(0).decision() == ActionDecision.BASIC_COMBO
        && lowHpCmds.get(1).decision() == ActionDecision.GUARD_AND_HEAL
        && lowHpCmds.get(2).decision() == ActionDecision.GUARD_AND_HEAL,
        "Negative finite leaderHpRatio must clamp to 0.0 and trigger GUARD_AND_HEAL, got " + lowHpCmds);

    System.out.println("[PASS] evaluateTick null/dedup/cap/requiredPlates<=0/leaderHpRatio bounds");
  }

  private static Connection spyReadOnlyConnection(Connection delegate, List<String> sqlLog) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())
              && args != null && args.length > 0 && args[0] instanceof String s) {
            sqlLog.add(s);
          } else if ("createStatement".equals(method.getName())) {
            throw new AssertionError("Read-only path must not call createStatement()");
          }
          return method.invoke(delegate, args);
        });
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
