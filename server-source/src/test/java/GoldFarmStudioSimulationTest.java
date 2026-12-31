import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.Config;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.ConnectDecision;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.Permit;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard.TrafficDecision;

/**
 * L091 adversarial simulation: 50 same-exit studio bots (with ::ffff: IPv4-mapped IPv6 variants
 * and sub-threshold 195 pps aggregate flood) vs. 10 normal independent players + 4-player NAT
 * household baseline.
 */
public final class GoldFarmStudioSimulationTest {
  private static int assertions;

  private static void check(boolean pass, String label) {
    if (!pass) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifyIpNormalization();
    verifyStudioVsNormalSimulation();
    verifyDeviceChurnBpsAndIdempotentRelease();
    System.out.println("GoldFarmStudioSimulationTest PASS: " + assertions + " assertions");
  }

  private static void verifyIpNormalization() {
    String[] studioVariants = {
      "203.0.113.50",
      " 203.0.113.50 ",
      "[203.0.113.50]",
      "::ffff:203.0.113.50",
      "::FFFF:203.0.113.50",
      "[::ffff:203.0.113.50]",
      "[::ffff:203.0.113.50]%eth0",
      "[::ffff:203.0.113.50%eth0]",
      "0:0:0:0:0:ffff:203.0.113.50",
      "0000:0000:0000:0000:0000:ffff:203.0.113.50",
      "::ffff:cb00:7132",
      "::FFFF:CB00:7132",
      "0:0:0:0:0:ffff:cb00:7132",
      "[::ffff:cb00:7132]%0"
    };
    for (String variant : studioVariants) {
      String normalized = L091_SourceQuotaAndFloodGuard.normalizeIp(variant);
      check("203.0.113.50".equals(normalized), "normalize " + variant + " -> " + normalized);
    }

    check(
        "2001:db8::ff00:42:8329"
            .equals(L091_SourceQuotaAndFloodGuard.normalizeIp("2001:0db8:0000:0000:0000:ff00:0042:8329")),
        "RFC 5952 compression");
    check(
        "2001:db8:0:1:1:1:1:1"
            .equals(L091_SourceQuotaAndFloodGuard.normalizeIp("2001:0db8:0000:0001:0001:0001:0001:0001")),
        "RFC 5952 single zero not compressed");
    check(
        "::1".equals(L091_SourceQuotaAndFloodGuard.normalizeIp("0:0:0:0:0:0:0:1")),
        "RFC 5952 loopback");
    check(
        "203.0.113.50"
            .equals(
                L091_SourceQuotaAndFloodGuard.extractRemoteIp(
                    new InetSocketAddress("::ffff:203.0.113.50", 9000))),
        "extractRemoteIp InetSocketAddress");
  }

  private static void verifyStudioVsNormalSimulation() throws Exception {
    Path tmpDir = Files.createTempDirectory("l091-studio-sim-");
    Path dbPath = tmpDir.resolve("fairplay.sqlite");
    AtomicLong nowMs = new AtomicLong(1_760_000_000_000L);
    AtomicLong nowNanos = new AtomicLong(10_000_000_000L);

    try (Database db = new Database(dbPath.toString())) {
      var policy = FairPlayEnforcementEngine.Policy.standard();
      var guard =
          new L091_SourceQuotaAndFloodGuard(
              Config.defaults(), db, policy, nowMs::get, nowNanos::get);

      // 1. 10 normal independent players (10-40 pps)
      List<Permit> normalPermits = new ArrayList<>();
      int normalBlocked = 0;
      for (int i = 1; i <= 10; i++) {
        String ip = "198.51.100." + (10 + i);
        String account = "normal_player_" + i;
        ConnectDecision cd = guard.tryAcquire(ip, "dev-normal-" + i, account, 1000L + i);
        if (!cd.allowed()) {
          normalBlocked++;
        } else {
          normalPermits.add(cd.permit());
        }
      }
      check(normalBlocked == 0, "10 normal players 0 connect blocks");

      // 2. 4-player household sharing one NAT IP (25 pps each = 100 pps aggregate)
      List<Permit> homePermits = new ArrayList<>();
      String homeIp = "198.51.100.99";
      for (int i = 1; i <= 4; i++) {
        ConnectDecision cd = guard.tryAcquire(homeIp, "dev-home-" + i, "home_player_" + i, 2000L + i);
        check(cd.allowed(), "household player " + i + " allowed");
        homePermits.add(cd.permit());
      }
      check(guard.activeForIp(homeIp) == 4, "household active connections = 4");

      // Simulate 3 seconds of normal + household gameplay traffic
      int normalTrafficBlocked = 0;
      for (int sec = 0; sec < 3; sec++) {
        for (int i = 1; i <= 10; i++) {
          String ip = "198.51.100." + (10 + i);
          int pps = 10 + (i * 3); // 13..40 pps
          TrafficDecision td = guard.tryConsumeInbound(ip, pps, pps * 128, "normal_player_" + i, 1000L + i);
          if (!td.allowed()) {
            normalTrafficBlocked++;
          }
        }
        for (int i = 1; i <= 4; i++) {
          TrafficDecision td = guard.tryConsumeInbound(homeIp, 25, 25 * 128, "home_player_" + i, 2000L + i);
          if (!td.allowed()) {
            normalTrafficBlocked++;
          }
        }
        nowMs.addAndGet(1_000L);
        nowNanos.addAndGet(1_000_000_000L);
      }
      check(normalTrafficBlocked == 0, "normal + household 0 traffic blocks");
      check(FairPlayRiskRegistry.size(db) == 0, "0 risk entries for normal + household players");

      // 3. 50 studio bots sharing exit IP 203.0.113.50 with IPv4 + ::ffff: dotted + ::ffff: hex variants
      String[] botAddressTemplates = {
        "203.0.113.50",
        "::ffff:203.0.113.50",
        "::FFFF:203.0.113.50",
        "[::ffff:203.0.113.50]%eth0",
        "::ffff:cb00:7132",
        "0:0:0:0:0:ffff:cb00:7132"
      };
      List<Permit> botPermits = new ArrayList<>();
      List<String> connectedBotAccounts = new ArrayList<>();
      int botsConnected = 0;
      int botsRejectedAtConnect = 0;

      for (int i = 0; i < 50; i++) {
        String rawIp = i < 20 ? "203.0.113.50" : botAddressTemplates[1 + (i % (botAddressTemplates.length - 1))];
        String account = "studio_bot_" + i;
        String device = "studio-vm-" + i;
        ConnectDecision cd = guard.tryAcquire(rawIp, device, account, 5000L + i);
        check("203.0.113.50".equals(cd.normalizedIp()), "bot " + i + " normalized to 203.0.113.50");
        if (cd.allowed()) {
          botsConnected++;
          botPermits.add(cd.permit());
          connectedBotAccounts.add(account);
        } else {
          botsRejectedAtConnect++;
        }
      }

      check(botsConnected == 6, "only 6 studio bots connected (got " + botsConnected + ")");
      check(botsRejectedAtConnect == 44, "44/50 studio bots rejected at connect");
      check(guard.activeForIp("::ffff:203.0.113.50") == 6, "dual-stack view sees same 6 active connections");
      check(guard.activeForIp("::ffff:cb00:7132") == 6, "hex-mapped view sees same 6 active connections");

      // 4. Connected 6 bots attempt sub-threshold 195 pps each (1,170 pps aggregate > 400 pps cap)
      int botFramesAllowed = 0;
      int botFramesThrottled = 0;
      for (int round = 0; round < 195; round++) {
        for (int b = 0; b < connectedBotAccounts.size(); b++) {
          String rawIp = b % 2 == 0 ? "203.0.113.50" : "::ffff:203.0.113.50";
          String account = connectedBotAccounts.get(b);
          TrafficDecision td = guard.tryConsumeInbound(rawIp, 1, 96, account, 5000L + b);
          if (td.allowed()) {
            botFramesAllowed++;
          } else {
            botFramesThrottled++;
          }
        }
      }

      check(botFramesAllowed == 400, "aggregate token bucket capped flood at 400 frames (got " + botFramesAllowed + ")");
      check(botFramesThrottled == (6 * 195 - 400), "remaining 770 flood frames throttled");

      // 5. Verify FairPlayRiskRegistry + FairPlayBanStore linkage
      // Expected risk entries: 1 source entry ("ip:203.0.113.50") + 50 individual bot entries = 51
      int riskEntries = FairPlayRiskRegistry.size(db);
      check(riskEntries == 51, "all 50 studio bots + source IP flagged in FairPlayRiskRegistry (got " + riskEntries + ")");
      for (int i = 0; i < 50; i++) {
        var engine = FairPlayRiskRegistry.engineFor(db, "studio_bot_" + i, 5000L + i, policy);
        var probe = engine.assessMonotonic(5000L + i, nowMs.get(), Signal.OK);
        check(probe.score() > 0.0, "studio_bot_" + i + " has non-zero FairPlay risk score");
      }

      check(
          FairPlayBanStore.isBanned(db, null, 0L, "203.0.113.50"),
          "studio IPv4 banned in FairPlayBanStore");
      check(
          FairPlayBanStore.isBanned(db, null, 0L, "::ffff:203.0.113.50"),
          "studio ::ffff: mapped IPv6 banned in FairPlayBanStore");

      // 6. Verify 0 false bans for all 10 normal players and 4 household players
      for (int i = 1; i <= 10; i++) {
        check(
            !FairPlayBanStore.isBanned(db, "normal_player_" + i, 1000L + i, "198.51.100." + (10 + i)),
            "normal_player_" + i + " not banned");
      }
      for (int i = 1; i <= 4; i++) {
        check(
            !FairPlayBanStore.isBanned(db, "home_player_" + i, 2000L + i, homeIp),
            "home_player_" + i + " not banned");
      }

      System.out.printf(
          "L091 SIM SUMMARY: studio_bots=50 connected=%d rejected_connect=%d flood_allowed=%d/1170 "
              + "flood_throttled=%d risk_flagged=50/50 (100%%) ip_banned=%s | "
              + "normal_10_blocked=0 household_4_blocked=0 false_bans=0%n",
          botsConnected,
          botsRejectedAtConnect,
          botFramesAllowed,
          botFramesThrottled,
          FairPlayBanStore.isBanned(db, null, 0L, "203.0.113.50"));

      normalPermits.forEach(Permit::release);
      homePermits.forEach(Permit::release);
      botPermits.forEach(Permit::release);
      check(guard.activeForIp("203.0.113.50") == 0, "all studio permits released cleanly");
      check(guard.activeForIp(homeIp) == 0, "all household permits released cleanly");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void verifyDeviceChurnBpsAndIdempotentRelease() {
    AtomicLong nowMs = new AtomicLong(1_760_000_000_000L);
    AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
    Config cfg = new Config(6, 2, 4, 400, 1024, 5, 600L, false, 64);
    var guard =
        new L091_SourceQuotaAndFloodGuard(
            cfg, null, FairPlayEnforcementEngine.Policy.standard(), nowMs::get, nowNanos::get);

    // Device fingerprint cap (max 2)
    ConnectDecision d1 = guard.tryAcquire("198.51.100.200", "SHARED-HWID-01", "a1", 1);
    ConnectDecision d2 = guard.tryAcquire("198.51.100.201", "shared-hwid-01", "a2", 2);
    ConnectDecision d3 = guard.tryAcquire("198.51.100.202", "shared-hwid-01", "a3", 3);
    check(d1.allowed() && d2.allowed(), "first 2 connections for device allowed");
    check(!d3.allowed() && "per_device_limit".equals(d3.reason()), "3rd connection for device rejected");
    check(guard.activeForDevice("shared-hwid-01") == 2, "device active count = 2");

    // Idempotent release must not underflow
    d1.permit().release();
    d1.permit().release();
    check(guard.activeForDevice("shared-hwid-01") == 1, "idempotent release decrements once");
    d2.permit().release();
    check(guard.activeForDevice("shared-hwid-01") == 0, "device count returns to 0");

    // Churn limit (max 4 connects per minute per IP)
    String churnIp = "198.51.100.210";
    for (int i = 0; i < 4; i++) {
      ConnectDecision c = guard.tryAcquire(churnIp, "churn-dev-" + i, "c" + i, 10 + i);
      check(c.allowed(), "churn attempt " + i + " allowed");
      c.permit().release();
    }
    ConnectDecision c5 = guard.tryAcquire(churnIp, "churn-dev-4", "c4", 14);
    check(!c5.allowed() && "ip_churn_limit".equals(c5.reason()), "5th connect within 60s blocked by churn limit");

    // Advance 61s -> churn window expires
    nowMs.addAndGet(61_000L);
    ConnectDecision cAfter = guard.tryAcquire(churnIp, "churn-dev-5", "c5", 15);
    check(cAfter.allowed(), "connect allowed after 60s churn window expires");
    cAfter.permit().release();

    // Aggregate BPS limit (1024 B/s)
    TrafficDecision b1 = guard.tryConsumeInbound("198.51.100.220", 1, 700, "b1", 20);
    TrafficDecision b2 = guard.tryConsumeInbound("::ffff:198.51.100.220", 1, 500, "b2", 21);
    check(b1.allowed(), "first 700B allowed");
    check(!b2.allowed() && "agg_bps_limit".equals(b2.reason()), "cumulative 1200B > 1024B/s blocked across ::ffff:");
  }
}
