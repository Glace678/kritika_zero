// 【模块职责】定向验证私聊 N+1 阻塞 DoS 消除与拉黑在线状态侧信道关闭。
// 【上游入口与下游输出】使用独立临时 SQLite 与 EmbeddedChannel 驱动 ChatSync.sendChat(Channel.WHISPER)，校验返回状态、投递数与耗时。
// 【线程模型与不变量】主线程同步推进 EmbeddedChannel 任务并清理所有临时数据库与通道，不触碰真实运行库。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前需先构建 server-source，再编译执行本类并确保断言全绿且 51+ 会话单次查无此人耗时 < 15ms。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ChatWhisperDosAndSideChannelTest {
  private static int passed;

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static Session makeSession(SessionManager sm, int charId, String account) {
    var ch = new EmbeddedChannel();
    var s = new Session("whisper-test-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(5000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    sm.add(s);
    return s;
  }

  private static void drain(List<Session> sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).runPendingTasks();
    }
  }

  private static void closeSessions(List<Session> sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
  }

  private static void initFullDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
              + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
              + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER, delete_at TEXT)");
      st.execute(
          "CREATE UNIQUE INDEX idx_character_active_name ON game_character(name) WHERE delete_at IS NULL");
      st.execute(
          "CREATE TABLE p12_friend_relation(character_id INTEGER NOT NULL, target_name TEXT NOT NULL, relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
    }
  }

  private static void insertAccount(Database db, int accountId, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')")) {
      ps.setInt(1, accountId);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static void insertChar(
      Database db, int charId, int accountId, int slot, String name, String deleteAt)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character VALUES(?,?,?,?,1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, accountId);
      ps.setInt(3, slot);
      ps.setString(4, name);
      ps.setString(5, deleteAt);
      ps.executeUpdate();
    }
  }

  private static void insertBlock(Database db, int blockerCharId, String targetName)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES(?,?,'BLOCKED','',1)")) {
      ps.setInt(1, blockerCharId);
      ps.setString(2, targetName);
      ps.executeUpdate();
    }
  }

  private static void testOfflineAndOnlineBlockSideChannel(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("side-channel.db");
    List<Session> opened = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullDb(db);
      insertAccount(db, 1, "AttackerAcc");
      insertAccount(db, 2, "VictimAcc");
      insertChar(db, 1001, 1, 0, "Attacker", null);
      insertChar(db, 1002, 1, 1, "AttackerAlt", null);
      insertChar(db, 1003, 2, 0, "Victim", null);
      insertChar(db, 1004, 2, 1, "VictimAlt", null);
      insertBlock(db, 1003, "Attacker");

      SessionManager sm = new SessionManager();
      Session attacker = makeSession(sm, 1001, "AttackerAcc");
      Session attackerAlt = makeSession(sm, 1002, "AttackerAcc");
      opened.add(attacker);
      opened.add(attackerAlt);

      Set<Integer> rx = new HashSet<>();
      ChatSync.ChannelDelivery sink = (p, ch, sender, msg, d) -> rx.add(p.characterId());

      // 受害者离线：攻击者主号与小号私聊受害者主号/小号均应稳定返回 BLOCKED 且 delivered == 0
      var offMain =
          ChatSync.sendChat(db, sm, attacker, new ChatRequest(Channel.WHISPER, "Victim", "probe1", ""), sink);
      drain(opened);
      check(
          offMain.status() == Status.BLOCKED && offMain.delivered() == 0 && rx.isEmpty(),
          "受害者离线时被拉黑主号私聊应返回 BLOCKED/0，实际: " + offMain);

      var offAlt =
          ChatSync.sendChat(
              db, sm, attackerAlt, new ChatRequest(Channel.WHISPER, "VictimAlt", "probe2", ""), sink);
      drain(opened);
      check(
          offAlt.status() == Status.BLOCKED && offAlt.delivered() == 0 && rx.isEmpty(),
          "受害者离线时被拉黑小号私聊受害者小号应返回 BLOCKED/0，实际: " + offAlt);

      // 受害者上线：攻击者私聊返回码与离线时完全一致（仍为 BLOCKED），无状态切换侧信道
      Session victim = makeSession(sm, 1003, "VictimAcc");
      opened.add(victim);
      var onMain =
          ChatSync.sendChat(db, sm, attacker, new ChatRequest(Channel.WHISPER, "Victim", "probe3", ""), sink);
      drain(opened);
      check(
          onMain.status() == Status.BLOCKED && onMain.delivered() == 0 && rx.isEmpty(),
          "受害者在线时被拉黑主号私聊应返回 BLOCKED/0，实际: " + onMain);
      check(
          offMain.status() == onMain.status(),
          "离线与在线拉黑返回码必须一致以关闭侧信道");

      // 拉黑方仍可单向私聊被拉黑方并返回 OK（delivered == 2）
      var oneWay =
          ChatSync.sendChat(db, sm, victim, new ChatRequest(Channel.WHISPER, "Attacker", "warning", ""), sink);
      drain(opened);
      check(
          oneWay.status() == Status.OK && oneWay.delivered() == 2 && rx.equals(Set.of(1001, 1003)),
          "拉黑方单向私聊应返回 OK/2，实际: " + oneWay + " rx=" + rx);

      // 解除拉黑后恢复私聊
      rx.clear();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM p12_friend_relation WHERE character_id=1003 AND target_name='Attacker'");
      }
      var resumed =
          ChatSync.sendChat(db, sm, attacker, new ChatRequest(Channel.WHISPER, "Victim", "back", ""), sink);
      drain(opened);
      check(
          resumed.status() == Status.OK && resumed.delivered() == 2 && rx.equals(Set.of(1001, 1003)),
          "解除拉黑后私聊应恢复 OK/2，实际: " + resumed + " rx=" + rx);
    } finally {
      closeSessions(opened);
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testMissingTargetNoNPlusOneDos(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("dos-55-sessions.db");
    List<Session> opened = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullDb(db);
      SessionManager sm = new SessionManager();
      int totalSessions = 55;
      for (int i = 0; i < totalSessions; i++) {
        int charId = 2001 + i;
        String login = "DosAcc" + i;
        insertAccount(db, charId, login);
        insertChar(db, charId, charId, 0, "DosPlayer" + i, null);
        opened.add(makeSession(sm, charId, login));
      }
      Session sender = opened.get(0);
      ChatSync.ChannelDelivery sink = (p, ch, s, msg, d) -> {};

      // 预热 1 次（完成 delete_at 列探测缓存与 SQLite 页缓存）
      var warmup =
          ChatSync.sendChat(
              db, sm, sender, new ChatRequest(Channel.WHISPER, "NoSuchGhostWarmup", "hi", ""), sink);
      check(warmup.status() == Status.TARGET_OFFLINE && warmup.delivered() == 0, "预热查无此人应返回 TARGET_OFFLINE");

      long startNs = System.nanoTime();
      var res =
          ChatSync.sendChat(
              db, sm, sender, new ChatRequest(Channel.WHISPER, "NoSuchGhostTarget", "hi", ""), sink);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
      check(
          res.status() == Status.TARGET_OFFLINE && res.delivered() == 0,
          "55 在线会话查无此人应返回 TARGET_OFFLINE/0，实际: " + res);
      check(
          elapsedMs < 15L,
          "55 在线会话单次不存在目标私聊耗时应 < 15ms（基线 81ms），实际: " + elapsedMs + "ms");
      System.out.println("  [PERF] 55 online sessions missing-target whisper elapsed=" + elapsedMs + "ms");
    } finally {
      closeSessions(opened);
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testMinimalDbWithoutDeleteAtAndFailClosed(Path tmpDir) throws Exception {
    Path minimalPath = tmpDir.resolve("minimal-no-delete-at.db");
    List<Session> opened = new ArrayList<>();
    try (Database db = new Database(minimalPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT)");
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
                + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
                + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER)");
        st.executeUpdate("INSERT INTO account VALUES(301,'MinA','h','t'),(302,'MinB','h','t')");
        st.executeUpdate(
            "INSERT INTO game_character VALUES(3001,301,0,'MinAlice',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
        st.executeUpdate(
            "INSERT INTO game_character VALUES(3002,302,0,'MinBob',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
      }
      SessionManager sm = new SessionManager();
      Session alice = makeSession(sm, 3001, "MinA");
      Session bob = makeSession(sm, 3002, "MinB");
      opened.add(alice);
      opened.add(bob);
      Set<Integer> rx = new HashSet<>();
      var ok =
          ChatSync.sendChat(
              db, sm, alice, new ChatRequest(Channel.WHISPER, "MinBob", "hello", ""),
              (p, ch, s, m, d) -> rx.add(p.characterId()));
      drain(opened);
      check(
          ok.status() == Status.OK && ok.delivered() == 2 && rx.equals(Set.of(3001, 3002)),
          "无 delete_at 极简库私聊应成功，实际: " + ok);

      // 破坏 p12_friend_relation 结构，触发 SQLException 后必须 fail-closed 返回 BLOCKED
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p12_friend_relation(broken_only INTEGER)");
      }
      rx.clear();
      var failClosed =
          ChatSync.sendChat(
              db, sm, alice, new ChatRequest(Channel.WHISPER, "MinBob", "should-fail-closed", ""),
              (p, ch, s, m, d) -> rx.add(p.characterId()));
      drain(opened);
      check(
          failClosed.status() == Status.BLOCKED && failClosed.delivered() == 0 && rx.isEmpty(),
          "p12_friend_relation 损坏时应 fail-closed 返回 BLOCKED/0，实际: " + failClosed);
    } finally {
      closeSessions(opened);
      Files.deleteIfExists(minimalPath);
    }
  }

  private static void testSelfWhisperAndSoftDeletedSameName(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("self-and-soft-delete.db");
    List<Session> opened = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullDb(db);
      insertAccount(db, 401, "SelfAcc");
      insertAccount(db, 402, "OldAcc");
      insertAccount(db, 403, "NewAcc");
      insertChar(db, 4001, 401, 0, "SelfHero", null);
      // 旧角色同名但已软删除，新角色同名且活跃
      insertChar(db, 4002, 402, 0, "Phoenix", "2026-12-01T00:00:00");
      insertChar(db, 4003, 403, 0, "Phoenix", null);

      SessionManager sm = new SessionManager();
      Session self = makeSession(sm, 4001, "SelfAcc");
      Session phoenixNew = makeSession(sm, 4003, "NewAcc");
      opened.add(self);
      opened.add(phoenixNew);

      List<Integer> selfRx = new ArrayList<>();
      var selfRes =
          ChatSync.sendChat(
              db, sm, self, new ChatRequest(Channel.WHISPER, "SelfHero", "note to self", ""),
              (p, ch, s, m, d) -> selfRx.add(p.characterId()));
      drain(opened);
      check(
          selfRes.status() == Status.OK && selfRes.delivered() == 1 && selfRx.equals(List.of(4001)),
          "自私聊应返回 OK 且仅投递 1 次，实际: " + selfRes + " rx=" + selfRx);

      Set<Integer> phoenixRx = new HashSet<>();
      var rebornRes =
          ChatSync.sendChat(
              db, sm, self, new ChatRequest(Channel.WHISPER, "Phoenix", "welcome back", ""),
              (p, ch, s, m, d) -> phoenixRx.add(p.characterId()));
      drain(opened);
      check(
          rebornRes.status() == Status.OK
              && rebornRes.delivered() == 2
              && phoenixRx.equals(Set.of(4001, 4003)),
          "软删除旧角色后同名新活跃角色应正常收到私聊，实际: " + rebornRes + " rx=" + phoenixRx);
    } finally {
      closeSessions(opened);
      Files.deleteIfExists(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("chat-whisper-dos-sidechannel-");
    try {
      testOfflineAndOnlineBlockSideChannel(tmpDir);
      testMissingTargetNoNPlusOneDos(tmpDir);
      testMinimalDbWithoutDeleteAtAndFailClosed(tmpDir);
      testSelfWhisperAndSoftDeletedSameName(tmpDir);
      System.out.println("PASS: ChatWhisperDosAndSideChannelTest assertions=" + passed);
    } finally {
      Files.deleteIfExists(tmpDir);
    }
  }
}
