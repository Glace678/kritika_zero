// 【模块职责】验证 L007 活跃对局回退查询、旧局惰性回收、无活跃局 departed=false 与巡检踢人语义保留的回归测试。
// 【上游入口与下游输出】独立 Java 主入口运行；使用临时 SQLite 与 PartyRuntimeService 覆盖连续多局与踢人巡检路径。
// 【线程模型与不变量】每次运行使用独立临时库并固定时间戳，结束时清理 TRACKED_MATCHES 与广播回调。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L007EscapeLedgerStore 或 L007PartySyncLifecycleGuard 后必须复跑本测试。
package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007EscapePenaltyLedger;
import org.jfzr.expansion.l007.L007PartySyncLifecycleGuard;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L007PartySyncFallbackAndCleanupTest {
  private static int passed;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l007-fallback-test-");
    Path dbPath = tempDir.resolve("l007_fallback.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharacters(db);
      testStaleHintFallbackToLatestActiveMatch(dao);
      testConsecutiveMatchesSecondEscapeAndLazyCleanup(dao);
      testNoActiveMatchReturnsDepartedFalse(dao);
      testReconcileCleanupAndKickSemantics(dao);
      System.out.println("L007PartySyncFallbackAndCleanupTest PASS (" + passed + " checks)");
    } finally {
      L007PartySyncLifecycleGuard.clearTrackedMatches();
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.resetClock();
      deleteTree(tempDir);
    }
  }

  private static void testStaleHintFallbackToLatestActiveMatch(P12WaveStateDao dao) {
    long tBase = Instant.parse("2026-06-16T04:00:00Z").toEpochMilli();
    long match1 = startTwoPlayerMatch(dao, 501, "P501", 502, "P502", 1, tBase);
    markMatchEnded(dao, match1, tBase + 30_000L);

    long match2 = startTwoPlayerMatch(dao, 501, "P501", 502, "P502", 1, tBase + 60_000L);
    check(match2 > match1, "second match has higher matchId");
    var act501 = PartyMiniGameService.performAction(dao, match2, 501, 5, tBase + 62_000L);
    check(act501.deltaScore() > 0, "501 scored in match2");

    // Pass ended match1 as stale hint -> must fall back to latest active match2
    long tEscape = tBase + 75_000L;
    var res = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, match1, 502, L007EscapePenaltyLedger.REASON_PARTY_LEAVE, false, tEscape, null);
    check(res.escaped() && res.matchId() == match2, "stale hint fell back to active match2");
    check(res.dailyConsumedCount() == 1, "502 daily escape count incremented");
    check(L007EscapePenaltyLedger.isInEscapeCooldown(dao, 502, tEscape + 10_000L),
        "502 placed in 60s escape cooldown");
    long expectedFloor = L007EscapePenaltyLedger.FLOOR_PARTICIPATION_BASE_GOLD + act501.totalScore();
    check(res.floorSettled() && res.survivorCharId() == 501
            && res.survivorRewardGold() == expectedFloor,
        "2-player survivor 501 received floor settlement on fallback");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + match2)),
        "match2 cleanly ended after escape");
  }

  private static void testConsecutiveMatchesSecondEscapeAndLazyCleanup(P12WaveStateDao dao) {
    L007PartySyncLifecycleGuard.clearTrackedMatches();
    SessionManager sessions = new SessionManager();
    PartyRuntimeService partyService = newPartyService(sessions);
    Session s601 = makeSession(sessions, 601, "Lead601", 6010);
    Session s602 = makeSession(sessions, 602, "Mate602", 6020);
    partyService.createParty(s601, "Team600", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(s601, "Mate602");
    partyService.respondInvite(s602, 0);

    long tBase = Instant.parse("2026-06-17T04:00:00Z").toEpochMilli();
    var entry1 = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 601, 2);
    check(entry1.entered(), "party entered match1");
    long match1 = entry1.matchId();
    readyAndStart(dao, match1, List.of(601, 602), 601, tBase);
    markMatchEnded(dao, match1, tBase + 40_000L);
    check(L007PartySyncLifecycleGuard.isMatchTracked(match1), "match1 tracked before next entry");

    var entry2 = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 601, 2);
    check(entry2.entered() && entry2.matchId() > match1, "party entered match2");
    long match2 = entry2.matchId();
    check(!L007PartySyncLifecycleGuard.isMatchTracked(match1),
        "ended match1 pruned automatically on enterPartyLobby");
    check(L007PartySyncLifecycleGuard.isMatchTracked(match2), "active match2 tracked");

    // Also simulate stale match1 re-present alongside active match2 to verify max-matchId + prune
    L007PartySyncLifecycleGuard.bindMatchParty(match1, entry1.partySerial(), Set.of(601, 602));
    readyAndStart(dao, match2, List.of(601, 602), 601, tBase + 60_000L);
    var act601 = PartyMiniGameService.performAction(dao, match2, 601, 4, tBase + 62_000L);
    check(act601.deltaScore() > 0, "601 acted in match2");

    partyService.leave(s602);
    var dep = L007PartySyncLifecycleGuard.onPartyMemberLeft(
        dao, null, partyService, 602, false, tBase + 75_000L);
    check(dep.departed() && dep.matchId() == match2, "second match departure hit match2");
    check(dep.escapeResolution().escaped() && dep.escapeResolution().floorSettled(),
        "second match escape recorded and survivor floor settled");
    check(dep.escapeResolution().survivorCharId() == 601, "survivor is 601");
    check(!L007PartySyncLifecycleGuard.isMatchTracked(match1), "ended match1 reclaimed");
    check(!L007PartySyncLifecycleGuard.isMatchTracked(match2), "ended match2 reclaimed");
    check(L007PartySyncLifecycleGuard.trackedMatchCount() == 0, "tracked map empty after match2 end");
  }

  private static void testNoActiveMatchReturnsDepartedFalse(P12WaveStateDao dao) {
    L007PartySyncLifecycleGuard.clearTrackedMatches();
    SessionManager sessions = new SessionManager();
    PartyRuntimeService partyService = newPartyService(sessions);
    Session s701 = makeSession(sessions, 701, "Lead701", 7010);
    Session s702 = makeSession(sessions, 702, "Mate702", 7020);
    partyService.createParty(s701, "Team700", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(s701, "Mate702");
    partyService.respondInvite(s702, 0);

    long tBase = Instant.parse("2026-06-18T04:00:00Z").toEpochMilli();
    var entry = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 701, 1);
    long endedMatch = entry.matchId();
    readyAndStart(dao, endedMatch, List.of(701, 702), 701, tBase);
    markMatchEnded(dao, endedMatch, tBase + 25_000L);

    partyService.leave(s702);
    var dep = L007PartySyncLifecycleGuard.onPartyMemberLeft(
        dao, null, partyService, 702, false, tBase + 30_000L);
    check(!dep.departed() && dep.matchId() == 0L,
        "leaving after match ENDED returns departed=false and matchId=0");
    check(!dep.escapeResolution().escaped(), "no escape recorded for ended match");
    check(!L007PartySyncLifecycleGuard.isMatchTracked(endedMatch),
        "ended match reclaimed during onPartyMemberLeft");

    var untracked = L007PartySyncLifecycleGuard.onPartyMemberLeft(
        dao, null, partyService, 799, false, tBase + 31_000L);
    check(!untracked.departed() && untracked.matchId() == 0L,
        "character not in any match returns departed=false and matchId=0");
  }

  private static void testReconcileCleanupAndKickSemantics(P12WaveStateDao dao) {
    L007PartySyncLifecycleGuard.clearTrackedMatches();
    SessionManager sessions = new SessionManager();
    PartyRuntimeService partyService = newPartyService(sessions);
    Session s801 = makeSession(sessions, 801, "Lead801", 8010);
    Session s802 = makeSession(sessions, 802, "Mem802", 8020);
    Session s803 = makeSession(sessions, 803, "Mem803", 8030);
    partyService.createParty(s801, "Team800", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(s801, "Mem802");
    partyService.respondInvite(s802, 0);
    partyService.invite(s801, "Mem803");
    partyService.respondInvite(s803, 0);

    long tBase = Instant.parse("2026-06-19T04:00:00Z").toEpochMilli();
    long oldEnded = startTwoPlayerMatch(dao, 804, "Old804", 805, "Old805", 1, tBase - 60_000L);
    markMatchEnded(dao, oldEnded, tBase - 10_000L);

    var entry = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 801, 1);
    long matchId = entry.matchId();
    // Re-bind ended old match to prove reconcileActiveMatches also prunes ENDED entries
    L007PartySyncLifecycleGuard.bindMatchParty(oldEnded, 999, Set.of(804, 805));
    List<Integer> opcodes = new CopyOnWriteArrayList<>();
    PartyMiniGameService.setPacketSender((session, pkt) -> opcodes.add(pkt.opcode()));
    PartyMiniGameBroadcaster.register(matchId, 801, s801);
    PartyMiniGameBroadcaster.register(matchId, 802, s802);
    PartyMiniGameBroadcaster.register(matchId, 803, s803);
    readyAndStart(dao, matchId, List.of(801, 802, 803), 801, tBase);

    verifyKickReconcilePaths(dao, partyService, s801, matchId, oldEnded, opcodes, tBase);
    testPlainReconcileDefaultsToPartyLeave(dao, tBase + 50_000L);
  }

  private static void verifyKickReconcilePaths(
      P12WaveStateDao dao,
      PartyRuntimeService partyService,
      Session leader,
      long matchId,
      long oldEnded,
      List<Integer> opcodes,
      long tBase) {
    // Path A: markPartyMemberKicked + 4-arg reconcileActiveMatches preserves PARTY_KICK & 0x623D
    partyService.kick(leader, "Mem803");
    L007PartySyncLifecycleGuard.markPartyMemberKicked(803);
    var resA = L007PartySyncLifecycleGuard.reconcileActiveMatches(
        dao, null, partyService, tBase + 15_000L);
    check(!L007PartySyncLifecycleGuard.isMatchTracked(oldEnded),
        "reconcileActiveMatches pruned ended old match");
    check(resA.size() == 1 && resA.getFirst().characterId() == 803 && resA.getFirst().kicked(),
        "marked kick preserved kicked=true in 4-arg reconcileActiveMatches");
    check(opcodes.contains(PartyMiniGameBroadcaster.S2C_KICK),
        "0x623D kick opcode emitted for marked kick");
    check(L007EscapePenaltyLedger.REASON_PARTY_KICK.equals(queryStr(dao,
            "SELECT reason FROM l007_pmg_escape_ledger WHERE match_id=" + matchId + " AND character_id=803")),
        "escape ledger persisted PARTY_KICK for 803");

    // Path B: 5-arg reconcileActiveMatches with explicit kickedCharacterIds preserves PARTY_KICK
    opcodes.clear();
    partyService.kick(leader, "Mem802");
    var resB = L007PartySyncLifecycleGuard.reconcileActiveMatches(
        dao, null, partyService, Set.of(802), tBase + 20_000L);
    check(resB.size() == 1 && resB.getFirst().characterId() == 802 && resB.getFirst().kicked(),
        "explicit kicked set preserved kicked=true in 5-arg reconcileActiveMatches");
    check(opcodes.contains(PartyMiniGameBroadcaster.S2C_KICK),
        "0x623D kick opcode emitted for 5-arg explicit kick");
    check(L007EscapePenaltyLedger.REASON_PARTY_KICK.equals(queryStr(dao,
            "SELECT reason FROM l007_pmg_escape_ledger WHERE match_id=" + matchId + " AND character_id=802")),
        "escape ledger persisted PARTY_KICK for 802");
    check(L007PartySyncLifecycleGuard.trackedMatchCount() == 0,
        "all ended matches cleared from TRACKED_MATCHES");
  }

  private static void testPlainReconcileDefaultsToPartyLeave(P12WaveStateDao dao, long tBase) {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService partyService = newPartyService(sessions);
    Session s804 = makeSession(sessions, 804, "Lead804", 8040);
    Session s805 = makeSession(sessions, 805, "Mate805", 8050);
    partyService.createParty(s804, "Team804", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(s804, "Mate805");
    partyService.respondInvite(s805, 0);

    var entry = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 804, 1);
    long matchId = entry.matchId();
    List<Integer> opcodes = new CopyOnWriteArrayList<>();
    PartyMiniGameService.setPacketSender((session, pkt) -> opcodes.add(pkt.opcode()));
    PartyMiniGameBroadcaster.register(matchId, 804, s804);
    PartyMiniGameBroadcaster.register(matchId, 805, s805);
    readyAndStart(dao, matchId, List.of(804, 805), 804, tBase);

    partyService.leave(s805);
    var res = L007PartySyncLifecycleGuard.reconcileActiveMatches(
        dao, null, partyService, tBase + 15_000L);
    check(res.size() == 1 && res.getFirst().characterId() == 805 && !res.getFirst().kicked(),
        "plain reconcile without kick mark defaults to kicked=false");
    check(!opcodes.contains(PartyMiniGameBroadcaster.S2C_KICK),
        "plain leave does not emit 0x623D kick opcode");
    check(L007EscapePenaltyLedger.REASON_PARTY_LEAVE.equals(queryStr(dao,
            "SELECT reason FROM l007_pmg_escape_ledger WHERE match_id=" + matchId + " AND character_id=805")),
        "plain reconcile recorded PARTY_LEAVE");
    check(L007PartySyncLifecycleGuard.trackedMatchCount() == 0,
        "tracked map empty after plain reconcile ends 2-player match");
  }

  private static long startTwoPlayerMatch(
      P12WaveStateDao dao, int p1, String n1, int p2, String n2, int modeType, long startedAt) {
    long matchId = PartyMiniGameService.autoMatch(dao, p1, n1, modeType);
    check(PartyMiniGameService.autoMatch(dao, p2, n2, modeType) == matchId, "paired two players");
    readyAndStart(dao, matchId, List.of(p1, p2), p1, startedAt);
    return matchId;
  }

  private static void readyAndStart(
      P12WaveStateDao dao, long matchId, List<Integer> players, int hostId, long startedAt) {
    for (int pid : players) {
      check(PartyMiniGameService.setReady(dao, matchId, pid, true), "ready " + pid);
    }
    check(PartyMiniGameService.startMatch(dao, matchId, hostId, startedAt), "match started");
  }

  private static void markMatchEnded(P12WaveStateDao dao, long matchId, long endedAt) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='ENDED', ended_at=? WHERE match_id=?")) {
        ps.setLong(1, endedAt);
        ps.setLong(2, matchId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static PartyRuntimeService newPartyService(SessionManager sessions) {
    return new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {});
  }

  private static Session makeSession(SessionManager manager, int charId, String name, int serial) {
    Session session = new Session("s-" + charId, new EmbeddedChannel(), Stage.GAME);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(serial);
    manager.add(session);
    return session;
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open()) {
      int[] ids = {501, 502, 601, 602, 701, 702, 799, 801, 802, 803, 804, 805};
      for (int id : ids) {
        long accountId = 20_000L + id;
        try (PreparedStatement acc = conn.prepareStatement(
            "INSERT OR IGNORE INTO account(id, login) VALUES(?,?)")) {
          acc.setLong(1, accountId);
          acc.setString(2, "acct_" + id);
          acc.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, gold, dia) "
                + "VALUES(?,?,0,?,1,0,0)")) {
          ps.setInt(1, id);
          ps.setLong(2, accountId);
          ps.setString(3, "Hero_" + id);
          ps.executeUpdate();
        }
      }
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(false, conn -> {
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getString(1) : "";
      }
    });
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAILED: " + message);
    }
    passed++;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory
    }
  }
}
