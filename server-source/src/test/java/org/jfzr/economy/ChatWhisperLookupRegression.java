/* 【模块职责】回归验证私聊目标解析的 O(1) 按名查库、在线会话匹配、软删过滤、屏蔽与 10 vs 200 在线耗时解耦。
 * 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 ChatSync.sendChat 与 ChatAudience.collectWhisper。
 * 【线程模型与不变量】主线程同步推进 EmbeddedChannel 任务并清理全部通道与临时目录，不接触真实数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保全部功能与 O(1) 缩放断言通过。
 */
package org.jfzr.economy;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ChatWhisperLookupRegression {
  private static int assertions;

  private ChatWhisperLookupRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("chat-whisper-lookup-");
    try {
      testOnlineOfflineSelfBlockedAndEdges(tempDir);
      testSoftDeletedAndRenamedTargets(tempDir);
      testIndexPlanAndScaling10Vs200Online(tempDir);
      System.out.println("PASS: ChatWhisperLookupRegression (assertions=" + assertions + ")");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void testOnlineOfflineSelfBlockedAndEdges(Path tempDir) throws Exception {
    try (Database db = openInitializedDb(tempDir.resolve("core.db"))) {
      seedAccountAndChar(db, 1, "acc_alice", 101, "Alice", null);
      seedAccountAndChar(db, 2, "acc_bob", 102, "Bob", null);
      seedAccountAndChar(db, 3, "acc_carol", 103, "Carol", null);
      seedAccountAndChar(db, 4, "acc_dave", 104, "Dave", null);

      SessionManager sm = new SessionManager();
      Session alice = makeSession(sm, 101, "acc_alice", Stage.GAME);
      Session bob = makeSession(sm, 102, "acc_bob", Stage.GAME);
      Session carol = makeSession(sm, 103, "acc_carol", Stage.GAME);
      Session daveLobby = makeSession(sm, 104, "acc_dave", Stage.GATEWAY);
      try {
        Map<Integer, List<String>> inbox = new HashMap<>();
        ChatSync.ChannelDelivery sink = captureSink(inbox);

        // 1. Online whisper delivery (with surrounding whitespace stripped)
        var ok = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "  Bob  ", "hello bob", ""), sink);
        drain(alice, bob, carol);
        check(ok.status() == Status.OK && ok.delivered() == 2, "online whisper delivered=2");
        check(inbox.getOrDefault(101, List.of()).size() == 1, "sender echo received once");
        check(inbox.getOrDefault(102, List.of()).size() == 1, "target received once");
        check(!inbox.containsKey(103), "bystander must not receive whisper");

        // 2. Non-existent target & non-GAME target return TARGET_OFFLINE
        inbox.clear();
        var missing = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "NoSuchRole", "hi", ""), sink);
        check(missing.status() == Status.TARGET_OFFLINE && missing.delivered() == 0, "missing target offline");
        var lobby = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "Dave", "hi", ""), sink);
        check(lobby.status() == Status.TARGET_OFFLINE && lobby.delivered() == 0, "non-GAME target offline");

        // 3. Self-whisper does not duplicate echo
        inbox.clear();
        var self = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "Alice", "note to self", ""), sink);
        drain(alice);
        check(self.status() == Status.OK && self.delivered() == 1, "self whisper delivered=1");
        check(inbox.getOrDefault(101, List.of()).size() == 1, "self whisper no duplicate echo");

        // 4. Blocked by target returns BLOCKED
        inbox.clear();
        insertBlock(db, 102, "Alice");
        var blocked = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "Bob", "blocked msg", ""), sink);
        drain(alice, bob);
        check(blocked.status() == Status.BLOCKED && blocked.delivered() == 0, "blocked whisper rejected");
        check(inbox.isEmpty(), "blocked whisper delivers nothing");

        // 5. Null db and blank targetName safely return TARGET_OFFLINE without NPE
        List<Session> out = new ArrayList<>();
        check(ChatAudience.collectWhisper(null, sm, alice, 101, "Bob", out) == Status.TARGET_OFFLINE, "null db safe");
        check(ChatAudience.collectWhisper(db, sm, alice, 101, null, out) == Status.TARGET_OFFLINE, "null name safe");
        check(ChatAudience.collectWhisper(db, sm, alice, 101, "   ", out) == Status.TARGET_OFFLINE, "blank name safe");
        check(out.isEmpty(), "failed lookups must not add recipients");
      } finally {
        closeSessions(alice, bob, carol, daveLobby);
      }
    }
  }

  private static void testSoftDeletedAndRenamedTargets(Path tempDir) throws Exception {
    try (Database db = openInitializedDb(tempDir.resolve("softdelete.db"))) {
      seedAccountAndChar(db, 1, "acc_sender", 201, "Sender", null);
      seedAccountAndChar(db, 2, "acc_old", 202, "GhostHero", "2026-01-01T00:00:00");
      seedAccountAndChar(db, 3, "acc_reuse_old", 203, "ReusedName", "2026-01-01T00:00:00");
      seedAccountAndChar(db, 4, "acc_reuse_new", 204, "ReusedName", null);

      SessionManager sm = new SessionManager();
      Session sender = makeSession(sm, 201, "acc_sender", Stage.GAME);
      Session ghostSession = makeSession(sm, 202, "acc_old", Stage.GAME);
      Session oldReuseSession = makeSession(sm, 203, "acc_reuse_old", Stage.GAME);
      Session activeReuseSession = makeSession(sm, 204, "acc_reuse_new", Stage.GAME);
      try {
        Map<Integer, List<String>> inbox = new HashMap<>();
        ChatSync.ChannelDelivery sink = captureSink(inbox);

        // Soft-deleted character must be ignored even if a stale session exists
        var ghost = ChatSync.sendChat(db, sm, sender, new ChatRequest(Channel.WHISPER, "GhostHero", "boo", ""), sink);
        check(ghost.status() == Status.TARGET_OFFLINE, "soft-deleted target filtered out");

        // Reused name must route strictly to the active character (204), not the deleted one (203)
        var reused = ChatSync.sendChat(db, sm, sender, new ChatRequest(Channel.WHISPER, "ReusedName", "real", ""), sink);
        drain(sender, oldReuseSession, activeReuseSession);
        check(reused.status() == Status.OK && reused.delivered() == 2, "active reused name delivered");
        check(inbox.containsKey(204) && !inbox.containsKey(203), "routed to active id=204 not deleted id=203");

        // Renamed character: old name offline, new name routes to live session
        renameCharacter(db, 204, "RenamedHero");
        inbox.clear();
        var oldName = ChatSync.sendChat(db, sm, sender, new ChatRequest(Channel.WHISPER, "ReusedName", "old", ""), sink);
        check(oldName.status() == Status.TARGET_OFFLINE, "old name returns TARGET_OFFLINE after rename");
        var newName = ChatSync.sendChat(db, sm, sender, new ChatRequest(Channel.WHISPER, "RenamedHero", "new", ""), sink);
        drain(sender, activeReuseSession);
        check(newName.status() == Status.OK && inbox.containsKey(204), "new name delivers to live session");
      } finally {
        closeSessions(sender, ghostSession, oldReuseSession, activeReuseSession);
      }
    }
  }

  private static void testIndexPlanAndScaling10Vs200Online(Path tempDir) throws Exception {
    try (Database db = openInitializedDb(tempDir.resolve("scale.db"))) {
      seedBulkCharacters(db, 200);
      verifyIndexUsedByQueryPlan(db);

      double ms10 = measureMissingWhisperAvgMs(db, 10, 40);
      double ms200 = measureMissingWhisperAvgMs(db, 200, 40);
      double ratio = ms200 / Math.max(ms10, 0.001);
      System.out.printf(
          "  [bench] whisper missing target: 10 online=%.3f ms/call, 200 online=%.3f ms/call, ratio=%.2fx%n",
          ms10, ms200, ratio);
      check(ratio < 3.0, "O(1) lookup must not scale linearly with online count, ratio=" + ratio);
      check(ms200 < 10.0, "200-online missing whisper must stay well under 10ms/call, got " + ms200);
    }
  }

  private static void verifyIndexUsedByQueryPlan(Database db) throws Exception {
    String explain =
        "EXPLAIN QUERY PLAN SELECT id FROM game_character WHERE name = ? AND delete_at IS NULL LIMIT 1";
    StringBuilder plan = new StringBuilder();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(explain)) {
      ps.setString(1, "Player_1");
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString("detail")).append("; ");
        }
      }
    }
    check(
        plan.toString().contains("idx_character_active_name"),
        "expected partial index idx_character_active_name in plan: " + plan);
  }

  private static double measureMissingWhisperAvgMs(Database db, int onlineCount, int iterations) {
    SessionManager sm = new SessionManager();
    List<Session> sessions = new ArrayList<>(onlineCount);
    for (int i = 1; i <= onlineCount; i++) {
      sessions.add(makeSession(sm, i, "acc_" + i, Stage.GAME));
    }
    Session sender = sessions.get(0);
    try {
      List<Session> out = new ArrayList<>();
      for (int w = 0; w < 10; w++) {
        out.clear();
        Status st = ChatAudience.collectWhisper(db, sm, sender, 1, "MissingWarm_" + w, out);
        check(st == Status.TARGET_OFFLINE, "warmup missing target must be TARGET_OFFLINE");
      }
      long start = System.nanoTime();
      for (int i = 0; i < iterations; i++) {
        out.clear();
        Status st = ChatAudience.collectWhisper(db, sm, sender, 1, "MissingTarget_" + i, out);
        check(st == Status.TARGET_OFFLINE && out.isEmpty(), "missing target must be TARGET_OFFLINE");
      }
      long elapsedNanos = System.nanoTime() - start;
      return (elapsedNanos / 1_000_000.0) / iterations;
    } finally {
      closeSessions(sessions.toArray(Session[]::new));
    }
  }

  private static Database openInitializedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation("
              + "character_id INTEGER NOT NULL, target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
    }
    return db;
  }

  private static void seedAccountAndChar(
      Database db, long accId, String login, int charId, String name, String deleteAt)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement acc =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')");
        PreparedStatement ch =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,delete_at) VALUES(?,?,0,?,?)")) {
      acc.setLong(1, accId);
      acc.setString(2, login);
      acc.executeUpdate();
      ch.setInt(1, charId);
      ch.setLong(2, accId);
      ch.setString(3, name);
      ch.setString(4, deleteAt);
      ch.executeUpdate();
    }
  }

  private static void seedBulkCharacters(Database db, int count) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement();
        PreparedStatement acc =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')");
        PreparedStatement ch =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name) VALUES(?,?,0,?)")) {
      tx.execute("BEGIN");
      for (int i = 1; i <= count; i++) {
        acc.setInt(1, i);
        acc.setString(2, "acc_" + i);
        acc.executeUpdate();
        ch.setInt(1, i);
        ch.setInt(2, i);
        ch.setString(3, "Player_" + i);
        ch.executeUpdate();
      }
      tx.execute("COMMIT");
    }
  }

  private static void insertBlock(Database db, int blockerId, String targetName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
                    + "VALUES(?,?,'BLOCKED','',1)")) {
      ps.setInt(1, blockerId);
      ps.setString(2, targetName);
      ps.executeUpdate();
    }
  }

  private static void renameCharacter(Database db, int charId, String newName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET name = ? WHERE id = ?")) {
      ps.setString(1, newName);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String account, Stage stage) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("w-" + charId, channel, stage);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(1000 + charId);
    session.villageEntry(true);
    session.currentStage("TownA");
    session.combatSector("S1");
    sm.add(session);
    return session;
  }

  private static ChatSync.ChannelDelivery captureSink(Map<Integer, List<String>> inbox) {
    return (peer, ch, sender, txt, design) ->
        inbox.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(ch + ":" + sender + ":" + txt);
  }

  private static void drain(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).runPendingTasks();
    }
  }

  private static void closeSessions(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("ChatWhisperLookupRegression failed: " + label);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
