package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Targeted SEC-01 regression covering:
 * - CASE 4A: IPv6 ban canonicalization (login activeBan + online kickMatching + legacy rows)
 * - CASE 4B: Risk violationWindow reset on unban (single light signal stays PASS)
 * - CASE 4C: Active ban deduplication across repeated enforceDecision calls
 */
public final class FairPlaySec01Repro {
  private static int assertions;

  private FairPlaySec01Repro() {}

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private static EmbeddedChannel channelWithRemote(SocketAddress remote) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("fairplay-sec01-repro-");
    Path dbPath = dir.resolve("sec01.db");
    try (Database db = new Database(dbPath.toString())) {
      verifyCase4aIpv6BanAndKick(db);
      verifyCase4cActiveBanDedup(db);
      verifyCase4bRiskWindowResetOnUnban(db);
    }
    System.out.println("FairPlaySec01Repro PASS assertions=" + assertions);
  }

  private static void verifyCase4aIpv6BanAndKick(Database db) throws Exception {
    long banId;
    try (var conn = db.open()) {
      banId = FairPlayBanStore.ban(conn, "IP", "2001:db8::1", 3600, "ipv6_sec01", "gm");
      var stored =
          AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banId);
      check(
          !stored.isEmpty()
              && "2001:db8:0:0:0:0:0:1".equals(stored.getFirst().get("target_value")),
          "IPv6 stored in canonical expanded form");
      // Direct-insert legacy compressed IPv6 row
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
              + " VALUES(?,0,'IP','2001:db8::2','legacy_compressed_ipv6','gm',1)",
          AdminSupport.now());
    }

    Map<String, Object> hitExpanded =
        FairPlayBanStore.activeBan(db, "", 0L, "2001:db8:0:0:0:0:0:1");
    Map<String, Object> hitBracketZone =
        FairPlayBanStore.activeBan(db, "", 0L, "[2001:0DB8::0001%eth0]");
    check(
        hitExpanded != null && ((Number) hitExpanded.get("id")).longValue() == banId,
        "2001:db8::1 ban hits expanded 2001:db8:0:0:0:0:0:1");
    check(
        hitBracketZone != null && ((Number) hitBracketZone.get("id")).longValue() == banId,
        "2001:db8::1 ban hits bracketed/zoned/uppercase IPv6");
    check(
        FairPlayBanStore.activeBan(db, "", 0L, "2001:db8:0:0:0:0:0:2") != null,
        "legacy compressed IPv6 row hits expanded query");

    // Malformed IPv6 inputs must not throw or trigger DNS
    check(
        ":::".equals(FairPlayBanStore.normalizeIp(":::"))
            && "2001:db8::1::2".equals(FairPlayBanStore.normalizeIp("2001:db8::1::2"))
            && "bad:host.invalid".equals(FairPlayBanStore.normalizeIp("bad:host.invalid")),
        "malformed colon literals fall back safely without DNS");

    // Online kickMatching against Netty expanded Inet6Address
    SessionManager sm = new SessionManager();
    InetAddress v6Addr = InetAddress.getByName("2001:db8::1");
    check(
        "2001:db8:0:0:0:0:0:1".equals(v6Addr.getHostAddress()),
        "JDK InetAddress.getHostAddress produces expanded IPv6");
    EmbeddedChannel ch = channelWithRemote(new InetSocketAddress(v6Addr, 41234));
    try {
      Session session = new Session("sec01-v6", ch, Stage.GAME);
      sm.add(session);
      int kicked = FairPlayBanStore.kickMatching(sm, "IP", "2001:db8::1");
      check(
          kicked == 1 && session.isRevoked() && !ch.isOpen(),
          "kickMatching(2001:db8::1) kicks session with expanded IPv6 remoteAddress");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyCase4cActiveBanDedup(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    var policy = FairPlayEnforcementEngine.Policy.standard();
    var engine = new FairPlayEnforcementEngine(policy);
    var soft = new Signal(Signal.Kind.DAMAGE, 10, 1100, 1000, false);
    long nowMs = System.currentTimeMillis();
    FairPlayEnforcementEngine.Decision q1 = null;
    for (int i = 0; i < 6; i++) {
      q1 = engine.assessMonotonic(701L, nowMs + i * 1_000L, soft);
    }
    check(q1 != null && q1.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE, "reaches QUARANTINE");
    var q2 = engine.assessMonotonic(701L, nowMs + 7_000L, soft);
    var q3 = engine.assessMonotonic(701L, nowMs + 8_000L, soft);

    long id1 = FairPlayBanStore.enforceDecision(db, sm, q1, "dedup_user", "10.0.0.1", true);
    long id2 = FairPlayBanStore.enforceDecision(db, sm, q2, "dedup_user", "10.0.0.1", true);
    long id3 = FairPlayBanStore.enforceDecision(db, sm, q3, "dedup_user", "10.0.0.1", true);
    check(id1 > 0 && id1 == id2 && id2 == id3, "3 enforceDecision calls reuse single banId");

    try (var conn = db.open()) {
      long activeCount =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='dedup_user'");
      check(activeCount == 1, "only 1 active ban row retained for dedup_user");

      // Upgrade to permanent (expires_at=0) and verify subsequent temporary ban does not shorten it
      long permId = FairPlayBanStore.ban(conn, "ACCOUNT", "dedup_user", 0, "perm_upgrade", "gm");
      long tempId = FairPlayBanStore.ban(conn, "ACCOUNT", "dedup_user", 60, "short_temp", "gm");
      check(permId == id1 && tempId == id1, "permanent and temporary updates reuse same banId");
      long expiresAt =
          AdminSupport.scalar(conn, "SELECT expires_at FROM p9_fairplay_bans WHERE id=?", id1);
      check(expiresAt == 0L, "permanent ban expires_at=0 not shortened by temporary ban");
    }
  }

  private static void verifyCase4bRiskWindowResetOnUnban(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    var policy = FairPlayEnforcementEngine.Policy.standard();
    long nowMs = System.currentTimeMillis();
    var light = new Signal(Signal.Kind.DAMAGE, 10, 1100, 1000, false);

    FairPlayEnforcementEngine.Decision last = null;
    for (int i = 0; i < 6; i++) {
      var engine = FairPlayRiskRegistry.engineFor(db, "unban_victim", 801L, policy);
      last = engine.assessMonotonic(801L, nowMs + i * 1_000L, light);
    }
    check(
        last != null && last.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
        "6 violations trigger QUARANTINE");
    long banId =
        FairPlayBanStore.enforceDecision(db, sm, last, "unban_victim", "10.0.0.2", true);
    check(banId > 0 && FairPlayBanStore.isBanned(db, "unban_victim", 801L, ""), "victim banned");

    try (var conn = db.open()) {
      check(FairPlayBanStore.unban(conn, banId, "admin"), "unban succeeds");
    }
    check(!FairPlayBanStore.isBanned(db, "unban_victim", 801L, ""), "victim no longer banned");

    // Single light signal (weight=10) after unban must NOT immediately return to QUARANTINE
    var afterUnban =
        FairPlayRiskRegistry.engineFor(db, "unban_victim", 801L, policy)
            .assessMonotonic(801L, nowMs + 10_000L, light);
    check(
        afterUnban.grade() == FairPlayEnforcementEngine.Grade.PASS,
        "post-unban light signal (weight=10) stays PASS, got " + afterUnban.grade());
  }
}
