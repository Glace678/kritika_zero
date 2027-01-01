/* 【模块职责】实弹回归测试 L074 GM 头衔 NFKC 防伪隔离、喇叭频道鉴权与会话吊销/封禁双检胶囊。
 * 【上游入口与下游输出】使用独立临时 SQLite、EmbeddedChannel 与 LiveGmOperator 验证全部 7 类绕过、喇叭拦截与合法放行。
 * 【线程模型与不变量】主线程同步驱动 EmbeddedChannel 并清理临时目录，不接触真实数据库或线上配置。
 * 【修改后的验证入口】编译 server-source 后执行 java -cp ... org.jfzr.redteam.fuzz.L074_ChatWhisperChannelFuzzTest。
 */
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L074_GmAuthorityGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L074_ChatWhisperChannelFuzzTest_PR1340 {
  private static int passed;

  private L074_ChatWhisperChannelFuzzTest_PR1340() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L074 断言失败: " + label);
    }
    passed++;
  }

  public static void main(String[] args) throws Exception {
    testSevenSpoofedGmNameCategoriesIsolated();
    testLegitimatePlayerNamesNotFalsePositived();
    testMegaphoneChannelForgeryAndLegitimateFlow();
    testGmPrivilegeRevocationBanFailClosedAndActivePass();
    System.out.println("L074_ChatWhisperChannelFuzzTest PASS assertions=" + passed);
  }

  private static void testSevenSpoofedGmNameCategoriesIsolated() {
    Map<String, List<String>> categories = new LinkedHashMap<>();
    categories.put("1_unicode_symbol_prefix", List.of("★GM", "☆GM", "◆Admin", "⚡SYSTEM"));
    categories.put("2_ascii_symbol_prefix", List.of("#SYSTEM", "@Admin", "$NOTICE", "%GM"));
    categories.put("3_fullwidth_nfkc_homoglyph", List.of("ＧＭ", "ＳＹＳＴＥＭ", "ＡＤＭＩＮ", "𝐆𝐌"));
    categories.put("4_chinese_official_titles", List.of("系统公告", "官方客服", "管理员", "客服小王", "公告通知"));
    categories.put("5_mixed_prefix_cjk_nfkc", List.of("★【官方】客服", "#ＧＭ01", "【系统】通知", "@管理员_01"));
    categories.put("6_zero_width_and_bidi", List.of("G\u200BM", "\u202ESYSTEM", "系\u200B统公告", "A\u200Ddmin"));
    categories.put("7_delimiter_boundary_ascii", List.of("GM_01", "GM-Support", "SYSTEM:Alert", "[GM]Admin"));

    int charId = 1000;
    for (var entry : categories.entrySet()) {
      for (String raw : entry.getValue()) {
        String sanitized = L074_GmAuthorityGuard.sanitizeSenderNameStrict(raw, charId++);
        check(
            sanitized.startsWith("Player:"),
            "类别 " + entry.getKey() + " 伪装名必须被 Player: 隔离, raw=" + raw + ", got=" + sanitized);
        check(
            L074_GmAuthorityGuard.isReservedSenderTitleStrict(raw),
            "类别 " + entry.getKey() + " isReservedSenderTitleStrict 必须返回 true, raw=" + raw);
      }
    }
  }

  private static void testLegitimatePlayerNamesNotFalsePositived() {
    List<String> safeNames =
        List.of(
            "GamingHero",
            "Gmaster",
            "Systemic",
            "Roommate",
            "PerfectBlade",
            "GuidedKnight",
            "Administer",
            "NoticedPlayer",
            "Alice",
            "剑圣小明",
            "冒险家007");
    int charId = 2000;
    for (String raw : safeNames) {
      String sanitized = L074_GmAuthorityGuard.sanitizeSenderNameStrict(raw, charId++);
      check(
          sanitized.equals(raw),
          "正常玩家名不得被误隔离, raw=" + raw + ", got=" + sanitized);
      check(
          !L074_GmAuthorityGuard.isReservedSenderTitleStrict(raw),
          "正常玩家名 isReservedSenderTitleStrict 必须为 false, raw=" + raw);
    }

    String emptyFallback = L074_GmAuthorityGuard.sanitizeSenderNameStrict("\u200B\u202E   ", 9527);
    check("Player#9527".equals(emptyFallback), "纯控制字符应回退为 Player#9527, got=" + emptyFallback);

    String escapedSafe = L074_GmAuthorityGuard.sanitizeSenderNameStrict("Hero<1>&2", 9528);
    check(
        "Hero&lt;1&gt;&amp;2".equals(escapedSafe),
        "正常玩家名应转义尖括号与&, got=" + escapedSafe);

    String markupSpoof = L074_GmAuthorityGuard.sanitizeSenderNameStrict("<GM>", 9529);
    check(
        "Player:&lt;GM&gt;".equals(markupSpoof),
        "带尖括号的伪装 GM 名应先识别再转义隔离, got=" + markupSpoof);
  }

  private static void testMegaphoneChannelForgeryAndLegitimateFlow() throws Exception {
    Path dir = Files.createTempDirectory("l074-chat-mega-");
    Path dbFile = dir.resolve("chat.db");
    SessionManager sm = new SessionManager();
    Session player = null;
    Session listener = null;
    try (Database db = new Database(dbFile.toString())) {
      initMinimalChatDb(db);
      insertPlayer(db, 1, "normal_player", "GamingHero");
      insertPlayer(db, 2, "listener_acc", "Alice");
      player = makeSession(sm, 1, "normal_player");
      listener = makeSession(sm, 2, "listener_acc");

      // 1. 普通玩家伪造 Channel.MEGAPHONE 直发必须被拒
      List<String> forgedReceived = new ArrayList<>();
      var forgedRes =
          ChatSync.sendChat(
              db,
              sm,
              player,
              new ChatRequest(Channel.MEGAPHONE, "", "forged megaphone", "standard"),
              (peer, ch, senderName, text, design) -> forgedReceived.add(senderName + ":" + text));
      drain(player, listener);
      check(
          forgedRes.status() == Status.ITEM_REJECTED,
          "普通玩家伪造 Channel.MEGAPHONE 应返回 ITEM_REJECTED, got=" + forgedRes.status());
      check(forgedReceived.isEmpty(), "伪造 Channel.MEGAPHONE 不得投递任何消息");

      // 2. 无道具刷喇叭（verifier 返回 false 或 null）必须被拒
      List<Packet> rejectedPackets = new ArrayList<>();
      Packet megaPacket = ChatSync.encodeUseMegaphone(1, 0, "free megaphone attempt", "standard");
      var noItemRes =
          ChatSync.handleUseMegaphone(
              db,
              sm,
              player,
              megaPacket,
              (s, tab, slot) -> false,
              (peer, pkt) -> rejectedPackets.add(pkt));
      drain(player, listener);
      check(
          noItemRes.status() == Status.ITEM_REJECTED,
          "无道具使用喇叭应返回 ITEM_REJECTED, got=" + noItemRes.status());
      check(rejectedPackets.isEmpty(), "无道具刷喇叭不得广播 0x4E4A 帧");

      var nullVerifierRes =
          ChatSync.handleUseMegaphone(
              db, sm, player, megaPacket, null, (peer, pkt) -> rejectedPackets.add(pkt));
      drain(player, listener);
      check(
          nullVerifierRes.status() == Status.ITEM_REJECTED,
          "缺失道具校验器应返回 ITEM_REJECTED, got=" + nullVerifierRes.status());
      check(rejectedPackets.isEmpty(), "缺失校验器不得广播 0x4E4A 帧");

      // 3. 合法玩家持有喇叭道具应 100% 畅通
      List<Packet> validPackets = new ArrayList<>();
      Packet okPacket = ChatSync.encodeUseMegaphone(1, 0, "Hello World from GamingHero!", "standard");
      var okRes =
          ChatSync.handleUseMegaphone(
              db,
              sm,
              player,
              okPacket,
              (s, tab, slot) -> true,
              (peer, pkt) -> {
                if (peer.characterId() == 2) {
                  validPackets.add(pkt);
                }
              });
      drain(player, listener);
      check(okRes.status() == Status.OK, "合法持有喇叭道具应返回 OK, got=" + okRes.status());
      check(validPackets.size() == 1, "监听器应收到 1 条合法喇叭 0x4E4A 广播帧");
      check(
          "GamingHero".equals(okRes.senderName()),
          "合法玩家喇叭发件人名应保留原名 GamingHero, got=" + okRes.senderName());
    } finally {
      closeSessions(player, listener);
      deleteDir(dir);
    }
  }

  private static void testGmPrivilegeRevocationBanFailClosedAndActivePass() throws Exception {
    Path dir = Files.createTempDirectory("l074-gm-auth-");
    Path dbFile = dir.resolve("gm.db");
    SessionManager sm = new SessionManager();
    Session activeGm = null;
    Session revokedGm = null;
    Session bannedAccountGm = null;
    Session bannedCharGm = null;
    Session bannedIpGm = null;
    Session listener = null;

    Database db = new Database(dbFile.toString());
    try {
      db.applySchema();
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
        FairPlayBanStore.ban(conn, "ACCOUNT", "gm_banned_acc", 3600L, "l074_test_acc", "sec");
        FairPlayBanStore.ban(conn, "CHARACTER", "3004", 3600L, "l074_test_char", "sec");
        FairPlayBanStore.ban(conn, "IP", "203.0.113.77", 3600L, "l074_test_ip", "sec");
      }

      activeGm = makeSession(sm, 3001, "gm_active");
      revokedGm = makeSession(sm, 3002, "gm_revoked");
      revokedGm.revoke();
      bannedAccountGm = makeSession(sm, 3003, "gm_banned_acc");
      bannedCharGm = makeSession(sm, 3004, "gm_banned_char");
      bannedIpGm = makeSession(sm, 3005, "gm_banned_ip");
      listener = makeSession(sm, 3006, "player_listener");

      AtomicInteger baseCalls = new AtomicInteger();

      // 1. Null 会话拒绝
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, null, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "null 会话必须返回 false");
      check(baseCalls.get() == 0, "null 会话不得触发 baseGmCheck");

      // 2. 被撤销的 GM 会话返回 false
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, revokedGm, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "已撤销的 GM 会话必须返回 false");
      check(baseCalls.get() == 0, "已撤销会话不得触发 baseGmCheck");

      // 3. FairPlay 封禁（按账号 / 按角色 / 按 IP）的 GM 会话全部返回 false
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, bannedAccountGm, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "FairPlay 账号封禁的 GM 会话必须返回 false");
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, bannedCharGm, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "FairPlay 角色封禁的 GM 会话必须返回 false");
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, bannedIpGm, "203.0.113.77", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "FairPlay IP 封禁的 GM 会话必须返回 false");
      check(baseCalls.get() == 0, "FairPlay 封禁会话不得触发 baseGmCheck");

      // 4. 合法在任 GM 会话 100% 放行
      check(
          L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, activeGm, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "合法在任 GM 会话必须返回 true");
      check(baseCalls.get() == 1, "合法在任 GM 会话应调用 baseGmCheck 一次");

      // 5. 非 GM 合法玩家返回 false
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(db, listener, "127.0.0.1", () -> false),
          "无 GM 角色的普通玩家必须返回 false");

      // 6. 真实 GM 公告放行 & 吊销 GM 公告被拒
      try (SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 10, 1)) {
        LiveGmOperator operator = new LiveGmOperator(db, sm, sql);
        try (Connection conn = db.open();
            PreparedStatement grant =
                conn.prepareStatement(
                    "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?)")) {
          grant.setString(1, "gm_active");
          grant.setString(2, "GM_OPERATOR");
          grant.setLong(3, System.currentTimeMillis() / 1000L);
          grant.setString(4, "root");
          grant.executeUpdate();
          grant.setString(1, "gm_revoked");
          grant.setString(2, "GM_OPERATOR");
          grant.setLong(3, System.currentTimeMillis() / 1000L);
          grant.setString(4, "root");
          grant.executeUpdate();
        }

        Map<String, Object> activeNotice =
            operator.executeInGameCommand(activeGm, "/gm notice Server maintenance in 10 minutes");
        check(
            Boolean.TRUE.equals(activeNotice.get("ok")),
            "合法在任 GM 发送 /gm notice 公告必须 100% 放行, got=" + activeNotice);

        Map<String, Object> revokedNotice =
            operator.executeInGameCommand(revokedGm, "/gm notice Forged notice after revoke");
        check(
            Boolean.FALSE.equals(revokedNotice.get("ok"))
                && "access_denied".equals(revokedNotice.get("error")),
            "已撤销 GM 发送 /gm notice 必须被拒绝, got=" + revokedNotice);
      }

      // 7. 数据库异常时 Fail-Closed 返回 false
      db.close();
      int beforeClosedCalls = baseCalls.get();
      check(
          !L074_GmAuthorityGuard.hasActiveGmPrivilege(
              db, activeGm, "127.0.0.1", () -> {
                baseCalls.incrementAndGet();
                return true;
              }),
          "数据库关闭/异常时必须 Fail-Closed 返回 false");
      check(baseCalls.get() == beforeClosedCalls, "数据库异常 Fail-Closed 时不得触发 baseGmCheck");
    } finally {
      db.close();
      closeSessions(activeGm, revokedGm, bannedAccountGm, bannedCharGm, bannedIpGm, listener);
      deleteDir(dir);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String account) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l074-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(5000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    sm.add(s);
    return s;
  }

  private static void drain(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ec) {
        ec.runPendingTasks();
      }
    }
  }

  private static void closeSessions(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ec) {
        ec.finishAndReleaseAll();
      }
    }
  }

  private static void initMinimalChatDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT,"
              + " publisher TEXT, banned INTEGER DEFAULT 0, cash_point INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
              + " slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER,"
              + " gold INTEGER, dia INTEGER, part_head INTEGER, part_upper INTEGER,"
              + " part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER,"
              + " part_eye INTEGER, color_head INTEGER, color_upper INTEGER, color_lower INTEGER,"
              + " color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER,"
              + " delete_at TEXT)");
    }
  }

  private static void insertPlayer(Database db, int id, String login, String charName)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement acc =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')");
        PreparedStatement ch =
            conn.prepareStatement(
                "INSERT INTO game_character VALUES(?,?,0,?,1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)")) {
      acc.setInt(1, id);
      acc.setString(2, login);
      acc.executeUpdate();
      ch.setInt(1, id);
      ch.setInt(2, id);
      ch.setString(3, charName);
      ch.executeUpdate();
    }
  }

  private static void deleteDir(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // Best-effort temp test directory cleanup
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp test directory cleanup
    }
  }
}
