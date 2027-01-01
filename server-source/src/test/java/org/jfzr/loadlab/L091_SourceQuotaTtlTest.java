// 【模块职责】L091_SourceQuotaAndFloodGuard 专项回归测试：校验短期 IP 封禁 TTL 过期/人工解封、时钟回拨保护、显式数据库绑定与风控落库闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上验证 L091_SourceQuotaAndFloodGuard 与 FairPlayRiskRegistry、FairPlayBanStore 的端到端持久化契约。
// 【线程模型与不变量】测试独占临时数据库目录并在 finally 中解除 SHARED 绑定与清理文件，不触碰正式存档或存量源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.loadlab.L091_SourceQuotaTtlTest 运行，修改 L091 TTL 或绑定逻辑后必须复测。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.Config;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.ConnectDecision;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.Permit;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.TrafficDecision;

public final class L091_SourceQuotaTtlTest {
  private static int assertions;

  private L091_SourceQuotaTtlTest() {}

  private static void check(boolean pass, String label) {
    assertions++;
    if (!pass) {
      throw new AssertionError("L091_SourceQuotaTtlTest FAILED: " + label);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) {
    try {
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicLong millis;

    MutableClock(long initialMs) {
      this.millis = new AtomicLong(initialMs);
    }

    void advanceMs(long deltaMs) {
      millis.addAndGet(deltaMs);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }

    @Override
    public long millis() {
      return millis.get();
    }
  }

  public static void main(String[] args) throws Exception {
    verifyShortIpBanNaturalExpiryAndManualUnban();
    verifyPeriodicRecheckOnDirectSqlUnbanAndClockRollback();
    verifyForDatabaseAndSharedBindPersistence();
    verifyTenNormalPlayersZeroFalseBan();
    verifyHighFreqConnectAndAggregateFloodEnforcement();
    System.out.println("L091_SourceQuotaTtlTest PASS: " + assertions + " assertions");
  }

  private static void verifyShortIpBanNaturalExpiryAndManualUnban() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-ttl-expiry-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      // 1a. 1-second short-term IP ban -> blocked during TTL, allowed after 1.5s natural expiry
      Config shortBanCfg = new Config(2, 2, 10, 400, 512 * 1024, 3, 1L, true, 64);
      var guard = L091_SourceQuotaAndFloodGuard.forDatabase(shortBanCfg, db);
      String sharedIp = "203.0.113.71";

      ConnectDecision p1 = guard.tryAcquire(sharedIp, "dev-1", "attacker_1", 101L);
      ConnectDecision p2 = guard.tryAcquire(sharedIp, "dev-2", "attacker_2", 102L);
      check(p1.allowed() && p2.allowed(), "initial 2 permits granted");
      // 3 violations trigger 1-second IP ban
      for (int i = 0; i < 3; i++) {
        ConnectDecision denied = guard.tryAcquire(sharedIp, "dev-x-" + i, "attacker_x_" + i, 200L + i);
        check(!denied.allowed() && "per_ip_limit".equals(denied.reason()), "violation " + i + " hits per_ip_limit");
      }
      p1.permit().release();
      p2.permit().release();

      // Within 1s TTL: normal player on same IP must still be blocked
      ConnectDecision blockedDuringTtl = guard.tryAcquire(sharedIp, "dev-normal", "innocent_1", 301L);
      check(!blockedDuringTtl.allowed() && "ip_banned".equals(blockedDuringTtl.reason()),
          "blocked with ip_banned while within 1s TTL");

      // Wait 1.5s for natural expiry
      Thread.sleep(1_500L);
      check(!FairPlayBanStore.isBanned(db, null, 0L, sharedIp), "DB ban expired after 1.5s");
      ConnectDecision allowedAfterExpiry = guard.tryAcquire(sharedIp, "dev-normal", "innocent_1", 301L);
      check(allowedAfterExpiry.allowed() && "ok".equals(allowedAfterExpiry.reason()),
          "normal player allowed immediately after 1.5s TTL expiry");
      allowedAfterExpiry.permit().release();

      // 1b. Manual early unban via FairPlayBanStore.unban(...)
      Config longBanCfg = new Config(2, 2, 10, 400, 512 * 1024, 2, 600L, true, 64);
      var longGuard = L091_SourceQuotaAndFloodGuard.forDatabase(longBanCfg, db);
      String unbanIp = "203.0.113.72";
      ConnectDecision u1 = longGuard.tryAcquire(unbanIp, "u-1", "bad_1", 401L);
      ConnectDecision u2 = longGuard.tryAcquire(unbanIp, "u-2", "bad_2", 402L);
      longGuard.tryAcquire(unbanIp, "u-3", "bad_3", 403L);
      longGuard.tryAcquire(unbanIp, "u-4", "bad_4", 404L);
      u1.permit().release();
      u2.permit().release();

      ConnectDecision beforeUnban = longGuard.tryAcquire(unbanIp, "u-ok", "normal_u", 410L);
      check(!beforeUnban.allowed() && "ip_banned".equals(beforeUnban.reason()), "600s IP ban active before unban");

      long banId = queryLong(db,
          "SELECT id FROM p9_fairplay_bans WHERE active=1 AND target_type='IP' AND target_value=? ORDER BY id DESC LIMIT 1",
          unbanIp);
      check(banId > 0L, "active IP ban row found in p9_fairplay_bans");
      check(FairPlayBanStore.unban(db, banId, "gm-admin"), "manual unban succeeded");

      ConnectDecision afterUnban = longGuard.tryAcquire(unbanIp, "u-ok", "normal_u", 410L);
      check(afterUnban.allowed() && "ok".equals(afterUnban.reason()),
          "normal player allowed immediately after manual FairPlayBanStore.unban");
      afterUnban.permit().release();
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyPeriodicRecheckOnDirectSqlUnbanAndClockRollback() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-recheck-clock-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      // Direct SQL unban (bypassing banEpoch) picked up after 30s recheck interval
      MutableClock clock = new MutableClock(System.currentTimeMillis());
      Config cfg = new Config(2, 2, 10, 400, 512 * 1024, 2, 600L, true, 64);
      var guard = L091_SourceQuotaAndFloodGuard.forDatabase(cfg, db, clock);
      String sqlIp = "203.0.113.73";

      ConnectDecision c1 = guard.tryAcquire(sqlIp, "s-1", "s_bad_1", 501L);
      ConnectDecision c2 = guard.tryAcquire(sqlIp, "s-2", "s_bad_2", 502L);
      guard.tryAcquire(sqlIp, "s-3", "s_bad_3", 503L);
      guard.tryAcquire(sqlIp, "s-4", "s_bad_4", 504L);
      c1.permit().release();
      c2.permit().release();

      exec(db, "UPDATE p9_fairplay_bans SET active=0 WHERE target_type='IP' AND target_value='" + sqlIp + "'");
      clock.advanceMs(10_000L);
      ConnectDecision stillCached = guard.tryAcquire(sqlIp, "s-ok", "s_normal", 510L);
      check(!stillCached.allowed() && "ip_banned".equals(stillCached.reason()),
          "cached ban still short-circuits before 30s recheck interval");

      clock.advanceMs(21_000L);
      ConnectDecision afterRecheck = guard.tryAcquire(sqlIp, "s-ok", "s_normal", 510L);
      check(afterRecheck.allowed() && "ok".equals(afterRecheck.reason()),
          "direct SQL unban observed after 30s periodic recheck");
      afterRecheck.permit().release();

      // Wall-clock rollback protection: neither instant expiry nor permanent lock
      AtomicLong rawMs = new AtomicLong(System.currentTimeMillis());
      AtomicLong nanos = new AtomicLong(10_000_000_000L);
      Config rbCfg = new Config(2, 2, 10, 400, 512 * 1024, 2, 2L, true, 64);
      var rbGuard = new L091_SourceQuotaAndFloodGuard(
          rbCfg, db, FairPlayEnforcementEngine.Policy.standard(), rawMs::get, nanos::get);
      String rbIp = "203.0.113.74";
      ConnectDecision r1 = rbGuard.tryAcquire(rbIp, "rb-1", "rb_1", 601L);
      ConnectDecision r2 = rbGuard.tryAcquire(rbIp, "rb-2", "rb_2", 602L);
      rbGuard.tryAcquire(rbIp, "rb-3", "rb_3", 603L);
      rbGuard.tryAcquire(rbIp, "rb-4", "rb_4", 604L);
      r1.permit().release();
      r2.permit().release();

      // Roll wall clock backwards by 1 hour while monotonic nanos advance 500ms
      rawMs.addAndGet(-3_600_000L);
      nanos.addAndGet(500_000_000L);
      ConnectDecision duringRollback = rbGuard.tryAcquire(rbIp, "rb-ok", "rb_normal", 610L);
      check(!duringRollback.allowed() && "ip_banned".equals(duringRollback.reason()),
          "wall-clock rollback does not cause negative TTL instant expiry");

      // Advance monotonic nanos by 2.0s more (total 2.5s > 2s TTL) while wall clock stays rolled back
      nanos.addAndGet(2_000_000_000L);
      ConnectDecision afterMonotonicExpiry = rbGuard.tryAcquire(rbIp, "rb-ok", "rb_normal", 610L);
      check(afterMonotonicExpiry.allowed() && "ok".equals(afterMonotonicExpiry.reason()),
          "ban expires on monotonic clock despite wall-clock rollback");
      afterMonotonicExpiry.permit().release();
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyForDatabaseAndSharedBindPersistence() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-db-bind-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      // Unbound shared() health check
      L091_SourceQuotaAndFloodGuard.bindDatabase(null);
      var sharedBefore = L091_SourceQuotaAndFloodGuard.shared();
      check(!sharedBefore.isDatabaseBound(), "shared() reports isDatabaseBound=false when unbound");

      // Bind shared() to db
      var sharedBound = L091_SourceQuotaAndFloodGuard.bindDatabase(db);
      check(sharedBound == sharedBefore && sharedBound.isDatabaseBound(),
          "bindDatabase(db) binds SHARED and reports isDatabaseBound=true");

      // forDatabase(db) persistence for connect overflow + aggregate flood
      var guard = L091_SourceQuotaAndFloodGuard.forDatabase(db);
      check(guard.isDatabaseBound(), "forDatabase(db) reports isDatabaseBound=true");

      String abuserIp = "203.0.113.80";
      List<Permit> permits = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        ConnectDecision cd = guard.tryAcquire(abuserIp, "ab-dev-" + i, "abuser_" + i, 700L + i);
        if (cd.allowed()) {
          permits.add(cd.permit());
        } else {
          check(cd.riskDecision() != null, "connect rejection produces non-null riskDecision when DB bound");
        }
      }
      // Trigger aggregate PPS flood on abuserIp
      TrafficDecision flood = guard.tryConsumeInbound(abuserIp, 450, 450 * 64, "abuser_0", 700L);
      check(!flood.allowed() && "agg_pps_limit".equals(flood.reason()), "aggregate PPS flood rejected");
      check(flood.riskDecision() != null, "flood rejection produces non-null riskDecision");

      long riskRows = queryLong(db, "SELECT COUNT(*) FROM p9_fairplay_risk_state");
      long ipRiskRows = queryLong(db,
          "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key=?", "ip:" + abuserIp);
      long activeIpBans = queryLong(db,
          "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1 AND target_type='IP' AND target_value=?",
          abuserIp);
      check(riskRows >= 5L, "p9_fairplay_risk_state persisted offending entries (got " + riskRows + ")");
      check(ipRiskRows == 1L, "p9_fairplay_risk_state contains ip:" + abuserIp);
      check(activeIpBans == 1L, "p9_fairplay_bans persisted active IP ban for " + abuserIp);

      // Account-only ban must NOT poison IP cache for another normal player on the same IP
      String sharedNatIp = "198.51.100.55";
      try (Connection conn = db.open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", "cheater_acc", 600L, "test_account_ban", "gm");
      }
      ConnectDecision cheater = guard.tryAcquire(sharedNatIp, "nat-dev-1", "cheater_acc", 801L);
      check(!cheater.allowed() && "ip_banned".equals(cheater.reason()), "banned account rejected");
      ConnectDecision innocent = guard.tryAcquire(sharedNatIp, "nat-dev-2", "clean_acc", 802L);
      check(innocent.allowed(), "account ban does not poison shared NAT IP for clean player");
      innocent.permit().release();

      permits.forEach(Permit::release);
    } finally {
      L091_SourceQuotaAndFloodGuard.bindDatabase(null);
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyTenNormalPlayersZeroFalseBan() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-normal-baseline-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      MutableClock clock = new MutableClock(1_760_000_000_000L);
      var guard = L091_SourceQuotaAndFloodGuard.forDatabase(Config.defaults(), db, clock);
      String netcafeIp = "198.51.100.88";

      List<Permit> permits = new ArrayList<>();
      int blockedConnects = 0;
      // 6 independent normal players + 4 players sharing a netcafe NAT IP (total 10 players)
      for (int i = 1; i <= 10; i++) {
        String ip = i <= 6 ? ("198.51.100." + (10 + i)) : netcafeIp;
        ConnectDecision cd = guard.tryAcquire(ip, "human-pc-" + i, "human_" + i, 1000L + i);
        if (cd.allowed()) {
          permits.add(cd.permit());
        } else {
          blockedConnects++;
        }
      }
      check(blockedConnects == 0, "10 normal players (incl. 4-player netcafe NAT) 0 connect blocks");

      int blockedTraffic = 0;
      for (int sec = 0; sec < 3; sec++) {
        for (int i = 1; i <= 10; i++) {
          String ip = i <= 6 ? ("198.51.100." + (10 + i)) : netcafeIp;
          int pps = 15 + (i % 4) * 5;
          TrafficDecision td = guard.tryConsumeInbound(ip, pps, pps * 128, "human_" + i, 1000L + i);
          if (!td.allowed()) {
            blockedTraffic++;
          }
        }
        clock.advanceMs(1_000L);
      }
      check(blockedTraffic == 0, "10 normal players 0 traffic blocks across 3s gameplay");
      for (int i = 1; i <= 10; i++) {
        String ip = i <= 6 ? ("198.51.100." + (10 + i)) : netcafeIp;
        check(!FairPlayBanStore.isBanned(db, "human_" + i, 1000L + i, ip),
            "human_" + i + " has 0 false bans");
      }
      permits.forEach(Permit::release);
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyHighFreqConnectAndAggregateFloodEnforcement() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-flood-enforce-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      MutableClock clock = new MutableClock(1_760_000_000_000L);
      Config cfg = new Config(4, 2, 6, 100, 10_000, 3, 120L, true, 128);
      var guard = L091_SourceQuotaAndFloodGuard.forDatabase(cfg, db, clock);

      // High-frequency connect churn (6 allowed/min, next 10 all rejected)
      String churnIp = "203.0.113.91";
      for (int i = 0; i < 6; i++) {
        ConnectDecision ok = guard.tryAcquire(churnIp, "ch-" + i, "churn_" + i, 2000L + i);
        check(ok.allowed(), "initial churn connect " + i + " allowed");
        ok.permit().release();
      }
      int churnRejected = 0;
      for (int i = 6; i < 16; i++) {
        ConnectDecision rej = guard.tryAcquire(churnIp, "ch-" + i, "churn_" + i, 2000L + i);
        if (!rej.allowed() && rej.riskDecision() != null) {
          churnRejected++;
        }
      }
      check(churnRejected == 10, "100% (10/10) excess high-freq connects rejected with riskDecision");
      check(FairPlayBanStore.isBanned(db, null, 0L, churnIp), "churn attacker IP persisted to FairPlayBanStore");

      // Aggregate flood across IPv4 and ::ffff: dual-stack forms
      String floodIpV4 = "203.0.113.92";
      String floodIpV6 = "::ffff:203.0.113.92";
      ConnectDecision f1 = guard.tryAcquire(floodIpV4, "fl-1", "flood_a", 3001L);
      ConnectDecision f2 = guard.tryAcquire(floodIpV6, "fl-2", "flood_b", 3002L);
      check(f1.allowed() && f2.allowed(), "2 flood bots connected");

      int allowedFrames = 0;
      int rejectedFrames = 0;
      for (int i = 0; i < 140; i++) {
        String ip = (i % 2 == 0) ? floodIpV4 : floodIpV6;
        String acc = (i % 2 == 0) ? "flood_a" : "flood_b";
        long cid = (i % 2 == 0) ? 3001L : 3002L;
        TrafficDecision td = guard.tryConsumeInbound(ip, 1, 64, acc, cid);
        if (td.allowed()) {
          allowedFrames++;
        } else if ("agg_pps_limit".equals(td.reason()) && td.riskDecision() != null) {
          rejectedFrames++;
        }
      }
      check(allowedFrames == 100, "aggregate PPS bucket capped at 100 frames (got " + allowedFrames + ")");
      check(rejectedFrames == 40, "100% (40/40) excess flood frames rejected with riskDecision");
      check(FairPlayBanStore.isBanned(db, null, 0L, floodIpV4), "flood IP persisted to FairPlayBanStore");
      long persistedFloodRisk = queryLong(db,
          "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key IN (?,?,?)",
          "ip:" + floodIpV4, "flood_a", "flood_b");
      check(persistedFloodRisk == 3L, "all 3 flood risk keys persisted in p9_fairplay_risk_state");

      f1.permit().release();
      f2.permit().release();
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }
}
