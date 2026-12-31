// 【模块职责】回归验证聊天边界发送者名净化、系统保留称谓防伪隔离与非预期运行时异常受控降级（INV-12）。
// 【上游入口与下游输出】使用独立临时 SQLite 与 EmbeddedChannel 驱动 ChatSync.sendChat、handleUseMegaphone 与斜杠内置回复，校验 0x4E4A 线缆与 chat_audit_log。
// 【线程模型与不变量】主线程同步推进 EmbeddedChannel 任务并清理临时目录与全局 PartyMemberResolver，不接触真实数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持每个对抗场景同时覆盖 GLOBAL、0x4E4A 线缆回读与审计表落库断言。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ChatSenderSanitizationRegression {
  private static int passed;

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static Session makeSession(SessionManager sm, int charId, String account) {
    var ch = new EmbeddedChannel();
    var s = new Session("chat-sec-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    sm.add(s);
    return s;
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

  private static void initMinimalChatDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT, banned INTEGER DEFAULT 0, cash_point INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
              + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
              + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER, delete_at TEXT DEFAULT NULL)");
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

  private static String readWString(PacketReader r) {
    int count = r.u16();
    byte[] raw = r.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static String decodeBroadcastPlayerId(Packet pkt) {
    check(pkt.opcode() == ChatSync.OP_BROADCAST_TO_WORLD, "喇叭广播帧 opcode 应为 0x4E4A");
    PacketReader r = new PacketReader(pkt.body());
    readWString(r); // channelName
    return readWString(r); // playerId
  }

  private static boolean hasUnsafeChars(String value) {
    if (value == null || value.contains("<") || value.contains(">")) {
      return true;
    }
    return value
        .codePoints()
        .anyMatch(
            cp ->
                Character.isISOControl(cp)
                    || Character.getType(cp) == Character.FORMAT
                    || Character.getType(cp) == Character.SURROGATE
                    || cp == 0x2028
                    || cp == 0x2029
                    || cp == 0x034F
                    || cp == 0x115F
                    || cp == 0x1160
                    || cp == 0x17B4
                    || cp == 0x17B5
                    || (cp >= 0x180B && cp <= 0x180D)
                    || cp == 0x180F
                    || cp == 0x2800
                    || cp == 0x3164
                    || (cp >= 0xFE00 && cp <= 0xFE0F)
                    || cp == 0xFFA0
                    || (cp >= 0xE0100 && cp <= 0xE01EF));
  }

  private static void testReservedTitlesIsolated(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    insertPlayer(db, 1, "listener_acc", "Bob");
    Session listener = makeSession(sm, 1, "listener_acc");

    List<String> reservedNames =
        List.of(
            "SYSTEM",
            "system",
            "GUIDE",
            "PERF",
            "ROOM",
            "[GM]Admin",
            "【GM】",
            "SYSTEM:",
            "\u202ESYSTEM",
            "SYS\u200BTEM",
            "\uFF27\uFF2D", // 全角 ＧＭ
            "\uFF33\uFF39\uFF33\uFF34\uFF25\uFF2D", // 全角 ＳＹＳＴＥＭ
            "G\u034FM", // 嵌入 CGJ U+034F
            "S\u034Fystem", // 嵌入 CGJ U+034F
            "\u2605GM", // ★GM
            "[\u2605GM]", // [★GM]
            "\u3014GM\u3015", // 〔GM〕
            "@Admin",
            "\u3000GM", // 全角空格前缀
            "G\u041C", // 西里尔同形字 М (U+041C)
            "G\u039C"); // 希腊同形字 Μ (U+039C)
    Set<String> bareTitles = Set.of("system", "guide", "perf", "room", "gm", "admin", "notice");

    int nextId = 10;
    try {
      for (String rawName : reservedNames) {
        int id = nextId++;
        String login = "res_acc_" + id;
        insertPlayer(db, id, login, rawName);
        Session attacker = makeSession(sm, id, login);
        try {
          List<String> receivedSenders = new ArrayList<>();
          ChatSync.ChannelDelivery sink =
              (peer, ch, senderName, text, design) -> {
                if (peer.characterId() == 1) {
                  receivedSenders.add(senderName);
                }
              };
          var globalRes =
              ChatSync.sendChat(
                  db, sm, attacker, new ChatRequest(Channel.GLOBAL, "", "hello global", ""), sink);
          drain(attacker, listener);
          check(globalRes.status() == Status.OK, "保留名 GLOBAL 发言应返回 OK: " + rawName);
          check(receivedSenders.size() == 1, "接收者应收到 1 条 GLOBAL 消息: " + rawName);
          String globalSender = receivedSenders.get(0);
          check(globalSender.startsWith("Player:"), "GLOBAL 发送者名应加防伪前缀: " + globalSender);
          check(
              !bareTitles.contains(globalSender.toLowerCase(Locale.ROOT)),
              "GLOBAL 发送者名不得等于裸系统称谓: " + globalSender);
          check(!hasUnsafeChars(globalSender), "GLOBAL 发送者名不得含不安全字符: " + globalSender);

          var globalAudit = ChatSync.recentHistory(db, Channel.GLOBAL, 1);
          check(
              !globalAudit.isEmpty() && globalSender.equals(globalAudit.get(0).senderName()),
              "GLOBAL 审计表应记录防伪改写后的发送者名: " + globalSender);

          List<Packet> megaPackets = new ArrayList<>();
          Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, "hello mega", "standard");
          var megaRes =
              ChatSync.handleUseMegaphone(
                  db,
                  sm,
                  attacker,
                  megaPkt,
                  (s, t, sl) -> true,
                  (peer, pkt) -> {
                    if (peer.characterId() == 1) {
                      megaPackets.add(pkt);
                    }
                  });
          drain(attacker, listener);
          check(megaRes.status() == Status.OK, "保留名喇叭广播应返回 OK: " + rawName);
          check(megaPackets.size() == 1, "接收者应收到 1 条 0x4E4A 帧: " + rawName);
          String wirePlayerId = decodeBroadcastPlayerId(megaPackets.get(0));
          check(wirePlayerId.equals(globalSender), "0x4E4A PlayerId 应与 GLOBAL 防伪名一致: " + wirePlayerId);
          check(wirePlayerId.startsWith("Player:"), "0x4E4A PlayerId 应加防伪前缀: " + wirePlayerId);
          check(
              !bareTitles.contains(wirePlayerId.toLowerCase(Locale.ROOT)),
              "0x4E4A PlayerId 不得等于裸系统称谓: " + wirePlayerId);

          var megaAudit = ChatSync.recentHistory(db, Channel.MEGAPHONE, 1);
          check(
              !megaAudit.isEmpty() && wirePlayerId.equals(megaAudit.get(0).senderName()),
              "喇叭审计表应记录防伪改写后的发送者名: " + wirePlayerId);
        } finally {
          sm.remove(attacker);
          closeSessions(attacker);
        }
      }
    } finally {
      closeSessions(listener);
    }
  }

  private static void testMalformedNamesSanitizedWithoutCrash(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    Session listener = makeSession(sm, 1, "listener_acc");

    String longWithEmoji = "a".repeat(31) + "\uD83D\uDE00tail";
    String expectedEmojiTruncated = "a".repeat(31) + "\uD83D\uDE00";
    String longAfter32 = "b".repeat(32) + "\uD83D\uDE00";
    String expectedAfter32 = "b".repeat(32);

    record Case(String rawName, String expectedSender) {}
    List<Case> cases =
        List.of(
            new Case("Bad\u202EName", "BadName"),
            new Case("Zero\u200BWidth", "ZeroWidth"),
            new Case("Ctrl\nName", "CtrlName"),
            new Case("<b>Tag</b>", "&lt;b&gt;Tag&lt;/b&gt;"),
            new Case("\u202E\u200B", null), // 动态断言 Player#<id>
            new Case("\u3164\u034F", null), // 纯不可见填充与 CGJ 回退 Player#<id>
            new Case("\u2800\uFE0F\uFFA0", null), // 盲文空白/变体选择符/半角填充回退 Player#<id>
            new Case("\u2605\u2605\u2605", "\u2605\u2605\u2605"), // 纯符号不误判为保留词
            new Case("Line\u2028Sep\u2029End", "LineSepEnd"),
            new Case(longWithEmoji, expectedEmojiTruncated),
            new Case(longAfter32, expectedAfter32));

    int nextId = 50;
    try {
      for (Case tc : cases) {
        int id = nextId++;
        String login = "bad_acc_" + id;
        String expected = tc.expectedSender() == null ? ("Player#" + id) : tc.expectedSender();
        insertPlayer(db, id, login, tc.rawName());
        Session sender = makeSession(sm, id, login);
        try {
          List<String> globalSenders = new ArrayList<>();
          var globalRes =
              ChatSync.sendChat(
                  db,
                  sm,
                  sender,
                  new ChatRequest(Channel.GLOBAL, "", "sanitized global", ""),
                  (peer, ch, senderName, text, design) -> {
                    if (peer.characterId() == 1) {
                      globalSenders.add(senderName);
                    }
                  });
          drain(sender, listener);
          check(globalRes.status() == Status.OK, "畸形名 GLOBAL 发言不得抛错且应返回 OK: id=" + id);
          check(globalSenders.size() == 1, "接收者应收到 1 条 GLOBAL 消息: id=" + id);
          String actualGlobal = globalSenders.get(0);
          check(expected.equals(actualGlobal), "GLOBAL 发送者名净化不符: expected=" + expected + ", got=" + actualGlobal);
          check(!hasUnsafeChars(actualGlobal), "GLOBAL 净化结果不得含非法字符: " + actualGlobal);

          List<Packet> megaPackets = new ArrayList<>();
          Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, "sanitized mega", "standard");
          var megaRes =
              ChatSync.handleUseMegaphone(
                  db,
                  sm,
                  sender,
                  megaPkt,
                  (s, t, sl) -> true,
                  (peer, pkt) -> {
                    if (peer.characterId() == 1) {
                      megaPackets.add(pkt);
                    }
                  });
          drain(sender, listener);
          check(megaRes.status() == Status.OK, "畸形名喇叭发言不得抛错且应返回 OK: id=" + id);
          check(megaPackets.size() == 1, "接收者应收到 1 条 0x4E4A 帧: id=" + id);
          String wirePlayerId = decodeBroadcastPlayerId(megaPackets.get(0));
          check(expected.equals(wirePlayerId), "0x4E4A PlayerId 净化不符: expected=" + expected + ", got=" + wirePlayerId);
          check(!hasUnsafeChars(wirePlayerId), "0x4E4A PlayerId 不得含非法字符: " + wirePlayerId);

          var megaAudit = ChatSync.recentHistory(db, Channel.MEGAPHONE, 1);
          check(
              !megaAudit.isEmpty() && expected.equals(megaAudit.get(0).senderName()),
              "审计表应记录净化后发送者名: " + expected);
        } finally {
          sm.remove(sender);
          closeSessions(sender);
        }
      }
    } finally {
      closeSessions(listener);
    }

    // 直接验证 ChatMessagePolicy.sanitizeSenderName 对孤立代理对与 null 的无异常净化（规避 SQLite UTF-8 写入替换孤立代理对）
    var policyClass = Class.forName("org.jfzr.economy.ChatMessagePolicy");
    var sanitizeMethod = policyClass.getDeclaredMethod("sanitizeSenderName", String.class, int.class);
    sanitizeMethod.setAccessible(true);
    check("IsoName".equals(sanitizeMethod.invoke(null, "Iso\uD83DName", 55)), "孤立高代理对必须被剥离");
    check("LowName".equals(sanitizeMethod.invoke(null, "Low\uDE00Name", 56)), "孤立低代理对必须被剥离");
    check("Player#57".equals(sanitizeMethod.invoke(null, "\uD83D\uD83D", 57)), "纯孤立代理对必须降级为 Player#57");
    check("Player#58".equals(sanitizeMethod.invoke(null, null, 58)), "null 发送者名必须降级为 Player#58");
  }

  private static void testRuntimeExceptionIsolationAndVerifierContract(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    insertPlayer(db, 100, "alice_acc", "Alice");
    Session alice = makeSession(sm, 100, "alice_acc");
    Session listener = makeSession(sm, 1, "listener_acc");

    int auditBefore = ChatSync.recentHistory(db, Channel.PARTY, 50).size();
    List<String> delivered = new ArrayList<>();
    ChatSync.setPartyResolver(
        charId -> {
          throw new IllegalStateException("simulated party resolver fault");
        });
    try {
      var res =
          ChatSync.sendChat(
              db,
              sm,
              alice,
              new ChatRequest(Channel.PARTY, "", "party fault test", ""),
              (peer, ch, senderName, text, design) -> delivered.add(senderName + ":" + text));
      drain(alice, listener);
      check(res.status() == Status.INVALID_SENDER, "route 非预期异常应降级返回 INVALID_SENDER, got=" + res.status());
      check(res.delivered() == 0 && delivered.isEmpty(), "route 非预期异常必须零投递");
      int auditAfter = ChatSync.recentHistory(db, Channel.PARTY, 50).size();
      check(auditAfter == auditBefore, "route 非预期异常必须零脏审计写入");
    } finally {
      ChatSync.setPartyResolver(null);
    }

    // 确认 handleUseMegaphone 中 verifier.consume 异常仍按既定契约释放配额并向上传播
    Packet validPkt = ChatSync.encodeUseMegaphone(1, 0, "verifier fault check", "standard");
    boolean propagated = false;
    try {
      ChatSync.handleUseMegaphone(
          db,
          sm,
          alice,
          validPkt,
          (s, t, sl) -> {
            throw new IllegalStateException("simulated consume failure");
          },
          (p, pk) -> {});
    } catch (IllegalStateException expected) {
      propagated = true;
    }
    check(propagated, "handleUseMegaphone 不得吞掉 verifier.consume 的 RuntimeException");
    var after1 = ChatSync.handleUseMegaphone(db, sm, alice, validPkt, (s, t, sl) -> true, (p, pk) -> {});
    var after2 = ChatSync.handleUseMegaphone(db, sm, alice, validPkt, (s, t, sl) -> true, (p, pk) -> {});
    drain(alice, listener);
    check(after1.status() == Status.OK && after2.status() == Status.OK, "verifier 异常后应释放配额供后续 2 次合法喇叭使用");

    closeSessions(alice, listener);
  }

  private static void testNormalNamesAndBuiltinSlashReplies(Path tmpDir) throws Exception {
    Path emptyRes = tmpDir.resolve("slash-res");
    Path slashDbPath = tmpDir.resolve("slash-check.db");
    Files.createDirectories(emptyRes);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", emptyRes.toString());
    try (Database slashDb = new Database(slashDbPath.toString())) {
      slashDb.applySchema();
      ServerConfig cfg = ServerConfig.load();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(cfg, slashDb)) {
        try (Connection conn = slashDb.open();
            Statement st = conn.createStatement()) {
          st.executeUpdate(
              "INSERT INTO account(id,login,password_hash,publisher) VALUES"
                  + "(1,'Alice','h','t'),(2,'Bob','h','t'),(3,'Perfect','h','t'),(4,'Roommate','h','t'),(5,'CnHero','h','t')");
          st.executeUpdate(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
                  + "(1,1,0,'Alice',1,20),(2,2,0,'Bob',1,20),(3,3,0,'Perfect',1,20),(4,4,0,'Roommate',1,20),(5,5,0,'剑魔\uD83D\uDE00',1,20)");
        }
        Session alice = makeSession(ctx.sessions(), 1, "Alice");
        Session bob = makeSession(ctx.sessions(), 2, "Bob");
        Session perfect = makeSession(ctx.sessions(), 3, "Perfect");
        Session roommate = makeSession(ctx.sessions(), 4, "Roommate");
        Session cnHero = makeSession(ctx.sessions(), 5, "CnHero");
        try {
          Map<Integer, List<String>> inbox = new HashMap<>();
          ChatSync.ChannelDelivery sink =
              (peer, ch, senderName, text, design) ->
                  inbox
                      .computeIfAbsent(peer.characterId(), k -> new ArrayList<>())
                      .add(senderName + ":" + text);

          for (Session s : List.of(alice, perfect, roommate, cnHero)) {
            var res =
                ChatSync.sendChat(ctx, s, new ChatRequest(Channel.GLOBAL, "", "hi", ""), sink);
            check(res.status() == Status.OK, "正常角色 GLOBAL 发言应成功: " + s.account());
          }
          drain(alice, bob, perfect, roommate, cnHero);
          List<String> bobMsgs = inbox.getOrDefault(2, List.of());
          check(bobMsgs.contains("Alice:hi"), "Alice 角色名应原样显示");
          check(bobMsgs.contains("Perfect:hi"), "Perfect 不应被误判为 PERF 保留词");
          check(bobMsgs.contains("Roommate:hi"), "Roommate 不应被误判为 ROOM 保留词");
          check(bobMsgs.contains("剑魔\uD83D\uDE00:hi"), "中文与合法 emoji 角色名应原样显示");

          inbox.clear();
          var perfRes = ChatSync.dispatchSlashCommand(ctx, alice, "/perf", sink);
          var roomRes = ChatSync.dispatchSlashCommand(ctx, bob, "/room", sink);
          drain(alice, bob);
          check(
              perfRes.status() == Status.OK && "SYSTEM".equals(perfRes.senderName()),
              "/perf 内置回复应保持 SYSTEM 身份");
          check(
              inbox.getOrDefault(1, List.of()).stream().anyMatch(m -> m.startsWith("PERF:")),
              "/perf 投递发送者名应保持 PERF");
          check(
              roomRes.status() == Status.OK && "SYSTEM".equals(roomRes.senderName()),
              "/room 内置回复应保持 SYSTEM 身份");
          check(
              inbox.getOrDefault(2, List.of()).stream().anyMatch(m -> m.startsWith("ROOM:")),
              "/room 投递发送者名应保持 ROOM");
        } finally {
          closeSessions(alice, bob, perfect, roommate, cnHero);
        }
      }
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(slashDbPath);
      Files.deleteIfExists(emptyRes);
    }
  }

  private static void testInvisibleAndFullwidthProfanityGuard(Database db) throws Exception {
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 100, "alice_acc");
    Session listener = makeSession(sm, 1, "listener_acc");
    try {
      // 1. 含不可见绕过符的文本在 ChatSync.plain、GLOBAL 与喇叭入口必须被拒且零消费、零审计
      List<String> invisiblePayloads =
          List.of(
              "spam\u034Fword",
              "spam\u3164word",
              "spam\uFE0Fword",
              "hello\u2800world",
              "hello\uFFA0world",
              "hello\uDB40\uDD00world"); // U+E0100
      int globalAuditBefore = ChatSync.recentHistory(db, Channel.GLOBAL, 100).size();
      int megaAuditBefore = ChatSync.recentHistory(db, Channel.MEGAPHONE, 100).size();
      int[] consumeCount = {0};
      for (String payload : invisiblePayloads) {
        boolean plainRejected = false;
        try {
          ChatSync.plain(payload);
        } catch (IllegalArgumentException expected) {
          plainRejected = true;
        }
        check(plainRejected, "ChatSync.plain 必须拒绝不可见绕过符: " + payload);

        var chatRes =
            ChatSync.sendChat(
                db, sm, alice, new ChatRequest(Channel.GLOBAL, "", payload, ""), (p, c, s, t, d) -> {});
        check(
            chatRes.status() == Status.INVALID_TEXT && chatRes.delivered() == 0,
            "GLOBAL 必须拒绝不可见绕过符并返回 INVALID_TEXT");

        Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, payload, "standard");
        var megaRes =
            ChatSync.handleUseMegaphone(
                db,
                sm,
                alice,
                megaPkt,
                (s, t, sl) -> {
                  consumeCount[0]++;
                  return true;
                },
                (p, pk) -> {});
        check(
            megaRes.status() == Status.INVALID_TEXT && megaRes.delivered() == 0,
            "喇叭消息含不可见绕过符必须返回 INVALID_TEXT");
      }
      // 喇叭样式含不可见绕过符同样在扣费前拦截
      for (String badDesign : List.of("standard\u034F", "standard\u3164", "standard\uFE0F")) {
        Packet badDesignPkt = ChatSync.encodeUseMegaphone(1, 0, "ok msg", badDesign);
        var badRes =
            ChatSync.handleUseMegaphone(
                db,
                sm,
                alice,
                badDesignPkt,
                (s, t, sl) -> {
                  consumeCount[0]++;
                  return true;
                },
                (p, pk) -> {});
        check(
            badRes.status() == Status.INVALID_TEXT && badRes.delivered() == 0,
            "喇叭样式含不可见绕过符必须返回 INVALID_TEXT");
      }
      drain(alice, listener);
      check(consumeCount[0] == 0, "不可见绕过符被拒时不得消耗喇叭道具");
      check(
          ChatSync.recentHistory(db, Channel.GLOBAL, 100).size() == globalAuditBefore,
          "不可见绕过符被拒时不得写入 GLOBAL 审计");
      check(
          ChatSync.recentHistory(db, Channel.MEGAPHONE, 100).size() == megaAuditBefore,
          "不可见绕过符被拒时不得写入喇叭审计");

      // 2. 全角敏感词必须经 NFKC 遮蔽为 ***，同时保持土耳其点号 I 与合法 emoji 契约
      check(
          "***".equals(ChatSync.plain("\uFF53\uFF50\uFF41\uFF4D\uFF57\uFF4F\uFF52\uFF44")),
          "全角 ｓｐａｍｗｏｒｄ 必须被遮蔽为 ***");
      check(
          "hi ***!".equals(ChatSync.plain("hi \uFF33\uFF30\uFF21\uFF2D\uFF37\uFF2F\uFF32\uFF24!")),
          "全角大写 ＳＰＡＭＷＯＲＤ 必须被遮蔽且保留前后文本");
      check(
          "\u0130***".equals(ChatSync.plain("\u0130spamword")),
          "土耳其大写带点 I 前缀敏感词契约不得回归");
      check(
          "\u0130***\uD83D\uDE00".equals(ChatSync.plain("\u0130spamword\uD83D\uDE00")),
          "土耳其大写带点 I 加 emoji 敏感词遮蔽不得破坏代理对");
      check(
          "******".equals(ChatSync.plain("spamwordcheatgold")),
          "相邻敏感词应各自遮蔽");

      ChatSync.setProfanityTerms(Set.of("a+b", "[vip]", "fispam"));
      try {
        check(
            "*** and ***".equals(ChatSync.plain("A+B and [VIP]")),
            "正则元字符敏感词应按字面匹配遮蔽");
        check(
            "***".equals(ChatSync.plain("\uFB01spam")),
            "多字符合字 NFKC 展开后命中敏感词应安全回写且不越界");
      } finally {
        ChatSync.setProfanityTerms(Set.of("spamword", "cheatgold", "hacktool"));
      }
    } finally {
      closeSessions(alice, listener);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("chat-sender-sanitization-");
    Path dbPath = tmpDir.resolve("chat-sec.db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalChatDb(db);
      testReservedTitlesIsolated(db);
      testMalformedNamesSanitizedWithoutCrash(db);
      testRuntimeExceptionIsolationAndVerifierContract(db);
      testInvisibleAndFullwidthProfanityGuard(db);
      testNormalNamesAndBuiltinSlashReplies(tmpDir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
    System.out.println("PASS: ChatSenderSanitizationRegression assertions=" + passed);
  }
}
