// 【模块职责】对抗验证 L150 Run3 方案一：TextSanitizer 严格 UTF-16LE 解码与四处非 Astra 文本入口统一拦截。
// 【上游入口与下游输出】独立创建临时 SQLite 验证 PvP 建房/改名、师徒公告、0xC85B 快捷菜单与举报/兑换提交；不触碰真实存档。
// 【线程模型与不变量】主线程同步执行并清理临时目录；确保 NUL、BiDi、零宽、行段分隔符、非字符、孤立代理对与超限 UTF-8 100% 拦截或清洗。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更四处文本入口或 TextSanitizer 辅助方法后同步运行本套件与既有 5 套 L150 测试。
package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.ContractAndLuckyService;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.TextSanitizer;

public final class L150Run3TextSanitizationTest {
  private static int passed;

  private L150Run3TextSanitizationTest() {}

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Throwable;
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static void rejects(ThrowingOp op, Class<? extends Throwable> expected, String label) {
    try {
      op.run();
    } catch (Throwable ex) {
      Throwable actual = ex instanceof InvocationTargetException ite ? ite.getTargetException() : ex;
      if (expected.isInstance(actual)) {
        passed++;
        return;
      }
      throw new AssertionError(
          "期望抛出 " + expected.getSimpleName() + " (" + label + ")，实际为: " + actual, actual);
    }
    throw new AssertionError("期望拒绝但被放行: " + label);
  }

  private static void testTextSanitizerNewHelpers() {
    String multilingual = "你好 Hello こんにちは 안녕 \uD83D\uDE00";
    byte[] validUtf16 = multilingual.getBytes(StandardCharsets.UTF_16LE);
    check(
        multilingual.equals(TextSanitizer.decodeStrictUtf16Le(validUtf16, 0, validUtf16.length)),
        "decodeStrictUtf16Le 应无损解码合法多语言与 Emoji");
    check("".equals(TextSanitizer.decodeStrictUtf16Le(new byte[0], 0, 0)), "空切片应返回空串");

    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(null, 0, 0),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 拒绝 null");
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(new byte[] {0x41, 0x00, 0x42}, 0, 3),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 拒绝奇数长度");
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(new byte[] {0x00, (byte) 0xD8}, 0, 2),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 拒绝孤立高代理 0xD800");
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(new byte[] {0x00, (byte) 0xDC}, 0, 2),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 拒绝孤立低代理 0xDC00");
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(new byte[] {'A', 0, 0, 0, 'B', 0}, 0, 6),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 拒绝内嵌 NUL");

    String boundary = "A".repeat(127) + "\uD83D\uDE00";
    String kept = TextSanitizer.truncateByCodePoints(boundary, 128, 384);
    check(boundary.equals(kept) && !TextSanitizer.hasDisallowedCodePoint(kept),
        "truncateByCodePoints(128, 384) 应完整保留第 128 个码点 Emoji");
    String cutByCp = TextSanitizer.truncateByCodePoints(boundary, 127, 384);
    check("A".repeat(127).equals(cutByCp), "truncateByCodePoints(127, 384) 应在代理对之前截断");
    String cutByBytes = TextSanitizer.truncateByCodePoints(boundary, 128, 128);
    check("A".repeat(127).equals(cutByBytes), "truncateByCodePoints 按 UTF-8 字节截断不得切裂代理对");
  }

  private static byte[] rawWstr(String value) {
    PacketWriter w = new PacketWriter();
    w.u16(value.length() + 1);
    for (int i = 0; i < value.length(); i++) {
      w.u16(value.charAt(i));
    }
    w.u16(0);
    return w.toByteArray();
  }

  private static byte[] buildCreateRoomBody(String roomName, String password, String mapId) {
    PacketWriter w = new PacketWriter();
    w.bytes(rawWstr(roomName));
    w.bytes(rawWstr(password));
    w.u8(password.isEmpty() ? 0 : 1);
    w.bytes(rawWstr("1V1"));
    w.bytes(rawWstr(mapId));
    w.u32(3);
    w.u32(2);
    w.u8(0);
    return w.toByteArray();
  }

  private static byte[] buildChangeRoomInfoBody(String mapId, String roomName, String password) {
    PacketWriter w = new PacketWriter();
    w.u32(1);
    w.bytes(rawWstr(mapId));
    w.u32(5);
    w.bytes(rawWstr(roomName));
    w.bytes(rawWstr(password));
    w.u8(password.isEmpty() ? 0 : 1);
    return w.toByteArray();
  }

  private static void testPvpPacketHandlerAndMatchService(Path tmpDir) throws Exception {
    // 1. 直接验证 BodyCursor.nextWstr 不切裂代理对且拒绝非法 UTF-16LE
    Class<?> cursorClass = Class.forName("org.jfzr.pvp.PvpPacketHandler$BodyCursor");
    Constructor<?> cursorCtor = cursorClass.getDeclaredConstructor(byte[].class);
    cursorCtor.setAccessible(true);
    Method nextWstr = cursorClass.getDeclaredMethod("nextWstr");
    nextWstr.setAccessible(true);

    String boundary = "A".repeat(127) + "\uD83D\uDE00";
    Object cursor = cursorCtor.newInstance((Object) RoleListBuilder.wstr(boundary));
    String decoded = (String) nextWstr.invoke(cursor);
    check(boundary.equals(decoded), "BodyCursor.nextWstr 应完整解码 A*127+Emoji 不产生孤立代理 U+D83D");
    check(!TextSanitizer.hasDisallowedCodePoint(decoded), "BodyCursor.nextWstr 输出不得含孤立代理对");

    String overBoundary = "A".repeat(128) + "\uD83D\uDE00";
    Object cursorOver = cursorCtor.newInstance((Object) RoleListBuilder.wstr(overBoundary));
    String decodedOver = (String) nextWstr.invoke(cursorOver);
    check("A".repeat(128).equals(decodedOver), "BodyCursor.nextWstr 超过 128 码点时应整码点截断");

    byte[] rawIsolatedSurrogate = new byte[] {0x02, 0x00, 0x00, (byte) 0xD8, 0x00, 0x00};
    rejects(
        () -> nextWstr.invoke(cursorCtor.newInstance((Object) rawIsolatedSurrogate)),
        IllegalArgumentException.class,
        "BodyCursor.nextWstr 拒绝孤立高代理字节 0x00 0xD8");

    byte[] rawEmbeddedNul = new byte[] {0x04, 0x00, 'A', 0, 0, 0, 'B', 0, 0, 0};
    rejects(
        () -> nextWstr.invoke(cursorCtor.newInstance((Object) rawEmbeddedNul)),
        IllegalArgumentException.class,
        "BodyCursor.nextWstr 拒绝内嵌 NUL");

    // 2. 验证 PvpMatchService.createRoom 与 PvpPacketHandler.handle (OP_CREATE_ROOM/OP_TRIAL/OP_CHANGE_ROOM_INFO)
    Path dbPath = tmpDir.resolve("l150-run3-pvp.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      List<String> badTexts =
          List.of(
              "Bad\0Room",
              "User\u202EAdmin",
              "Zero\u200BWidth",
              "Line\u2028Sep",
              "Para\u2029Sep",
              "NonChar\uFFFF",
              "Iso\uD800High",
              "\uD83D\uDE00".repeat(100)); // 400B > 384B
      for (String bad : badTexts) {
        check(
            PvpMatchService.createRoom(dao, 9001, "Host9001", bad, "1V1", "Arena01", 2, 3, false)
                == 0,
            "PvpMatchService.createRoom 必须拒绝非法 roomName: len=" + bad.length());
        check(
            PvpMatchService.createRoom(dao, 9001, "Host9001", "ValidRoom", "1V1", bad, 2, 3, false)
                == 0,
            "PvpMatchService.createRoom 必须拒绝非法 mapId: len=" + bad.length());
      }

      int validRoom =
          PvpMatchService.createRoom(dao, 9001, "Host9001", "决斗房 Arena 剣士 검사", "1V1", "Arena01", 2, 3, false);
      check(validRoom > 0, "PvpMatchService.createRoom 应放行合法多语言房间名与地图名");

      Class<?> handlerClass = Class.forName("org.jfzr.pvp.PvpPacketHandler");
      Method handle =
          handlerClass.getDeclaredMethod(
              "handle", P12WaveStateDao.class, int.class, Session.class, Packet.class, Map.class);
      handle.setAccessible(true);

      EmbeddedChannel channel = new EmbeddedChannel();
      Session session = new Session("l150-run3-pvp-sess", channel, Stage.GAME);
      session.account("PvpHost9002");
      try {
        // OP_CREATE_ROOM 拒绝恶意 roomName / password / mapId
        for (String bad : List.of("Bad\0", "Bad\u202E", "Bad\uFFFF", "Bad\uD800")) {
          Map<String, Object> ov = new LinkedHashMap<>();
          handle.invoke(
              null,
              dao,
              9002,
              session,
              new Packet(PvpMatchService.OP_CREATE_ROOM, buildCreateRoomBody(bad, "", "Arena01")),
              ov);
          check("FAIL".equals(ov.get("Result")), "OP_CREATE_ROOM 必须拒绝非法 roomName");

          Map<String, Object> ovTrial = new LinkedHashMap<>();
          handle.invoke(
              null,
              dao,
              9002,
              session,
              new Packet(PvpMatchService.OP_TRIAL, buildCreateRoomBody("OkRoom", bad, "Arena01")),
              ovTrial);
          check(Integer.valueOf(1).equals(ovTrial.get("Result")), "OP_TRIAL 必须拒绝非法 password");
        }

        // OP_CREATE_ROOM 放行合法多语言房名
        Map<String, Object> okCreate = new LinkedHashMap<>();
        handle.invoke(
            null,
            dao,
            9002,
            session,
            new Packet(
                PvpMatchService.OP_CREATE_ROOM,
                buildCreateRoomBody("竞技场Room", "pass123", "Arena01")),
            okCreate);
        check("SUCCESS".equals(okCreate.get("Result")), "OP_CREATE_ROOM 应放行合法建房请求");

        // OP_CHANGE_ROOM_INFO 拒绝恶意改名/改密码/改地图
        for (String bad : List.of("Bad\0", "Bad\u202E", "Bad\uFFFF", "Bad\uD800")) {
          Map<String, Object> ovChange = new LinkedHashMap<>();
          handle.invoke(
              null,
              dao,
              9002,
              session,
              new Packet(
                  PvpMatchService.OP_CHANGE_ROOM_INFO,
                  buildChangeRoomInfoBody("Arena01", bad, "")),
              ovChange);
          check(
              Integer.valueOf(1).equals(ovChange.get("Result")),
              "OP_CHANGE_ROOM_INFO 必须拒绝非法 roomName");
        }

        Map<String, Object> okChange = new LinkedHashMap<>();
        handle.invoke(
            null,
            dao,
            9002,
            session,
            new Packet(
                PvpMatchService.OP_CHANGE_ROOM_INFO,
                buildChangeRoomInfoBody("Arena02", "新房间名New", "pw")),
            okChange);
        check(
            Integer.valueOf(0).equals(okChange.get("Result")),
            "OP_CHANGE_ROOM_INFO 应放行合法多语言改名");
      } finally {
        channel.finishAndReleaseAll();
      }
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testFriendMentorService(Path tmpDir) throws Exception {
    Method validateText =
        P12FriendMentorService.class.getDeclaredMethod(
            "validateText", String.class, int.class, boolean.class, String.class);
    validateText.setAccessible(true);

    List<String> badMentorTexts =
        List.of(
            "Bad\0Text",
            "User\u202EAdmin",
            "Zero\u200BWidth",
            "Line\u2028Sep",
            "Para\u2029Sep",
            "NonChar\uFFFF",
            "Iso\uD800High");
    String oversizedTitle = "\uD83D\uDE00".repeat(80); // 320B > 300B
    String oversizedMessage = "\uD83D\uDE00".repeat(400); // 1600B > 1500B
    String oversizedBoardContent = "\uD83D\uDE00".repeat(800); // 3200B > 3000B
    for (String bad : badMentorTexts) {
      rejects(
          () ->
              validateText.invoke(
                  null, bad, P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH, true, "bad_title"),
          BusinessRejectionException.class,
          "P12FriendMentorService.validateText 必须拒绝非法文本");
    }
    rejects(
        () ->
            validateText.invoke(
                null,
                oversizedTitle,
                P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH,
                true,
                "bad_title"),
        BusinessRejectionException.class,
        "P12FriendMentorService.validateText 必须拒绝超 UTF-8 字节上限文本");
    check(
        "师徒招募 Mentor 募集 멘토"
            .equals(
                validateText.invoke(
                    null,
                    "师徒招募 Mentor 募集 멘토",
                    P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH,
                    true,
                    "ok_title")),
        "P12FriendMentorService.validateText 应放行合法多语言文本");

    Path dbPath = tmpDir.resolve("l150-run3-mentor.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'mentor1','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(101,1,0,'MasterMentor',1,70,5000)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);

      for (String bad : badMentorTexts) {
        rejects(
            () -> P12FriendMentorService.registerMentor(dao, 101L, "MasterMentor", 1, bad, "Hello"),
            BusinessRejectionException.class,
            "registerMentor 必须拒绝非法 title");
        rejects(
            () ->
                P12FriendMentorService.registerMentor(
                    dao, 101L, "MasterMentor", 1, "ValidTitle", bad),
            BusinessRejectionException.class,
            "registerMentor 必须拒绝非法 message");
        rejects(
            () -> P12FriendMentorService.postBoard(dao, 101L, 0L, bad, "ValidContent"),
            BusinessRejectionException.class,
            "postBoard 必须拒绝非法 title");
        rejects(
            () -> P12FriendMentorService.postBoard(dao, 101L, 0L, "ValidTitle", bad),
            BusinessRejectionException.class,
            "postBoard 必须拒绝非法 content");
      }

      rejects(
          () ->
              P12FriendMentorService.registerMentor(
                  dao, 101L, "MasterMentor", 1, oversizedTitle, "Hello"),
          BusinessRejectionException.class,
          "registerMentor 必须拒绝超 UTF-8 字节上限的 title");
      rejects(
          () ->
              P12FriendMentorService.registerMentor(
                  dao, 101L, "MasterMentor", 1, "ValidTitle", oversizedMessage),
          BusinessRejectionException.class,
          "registerMentor 必须拒绝超 UTF-8 字节上限的 message");
      rejects(
          () -> P12FriendMentorService.postBoard(dao, 101L, 0L, oversizedTitle, "ValidContent"),
          BusinessRejectionException.class,
          "postBoard 必须拒绝超 UTF-8 字节上限的 title");
      rejects(
          () -> P12FriendMentorService.postBoard(dao, 101L, 0L, "ValidTitle", oversizedBoardContent),
          BusinessRejectionException.class,
          "postBoard 必须拒绝超过 UTF-8 字节上限的 content");

      long regId =
          P12FriendMentorService.registerMentor(dao, 101L, "MasterMentor", 1, "带新师父", "欢迎徒弟加入");
      check(regId > 0, "registerMentor 应放行合法多语言登记");

      long postId = P12FriendMentorService.postBoard(dao, 101L, 0L, "公告标题", "正常多语言公告内容");
      check(postId > 0, "postBoard 应放行合法多语言主贴");

      long replyId = P12FriendMentorService.postBoard(dao, 101L, postId, "", "合法回复内容");
      check(replyId > 0, "postBoard 应放行合法回复（允许空标题）");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testEventSessionCustomCutMenu(Path tmpDir) throws Exception {
    Method decodeStrict =
        P12EventSessionService.class.getDeclaredMethod("decodeStrictWideString", byte[].class);
    decodeStrict.setAccessible(true);
    Method saveMenu =
        P12EventSessionService.class.getDeclaredMethod(
            "saveCustomCutMenu", P12WaveStateDao.class, int.class, Packet.class);
    saveMenu.setAccessible(true);

    String validMenu = "Slot1=疾风斩;Slot2=SkillB";
    check(
        validMenu.equals(decodeStrict.invoke(null, (Object) RoleListBuilder.wstr(validMenu))),
        "decodeStrictWideString 应解码合法多语言快捷菜单");
    check(
        "".equals(decodeStrict.invoke(null, (Object) RoleListBuilder.wstr(""))),
        "decodeStrictWideString 应允许合法空菜单清空");

    byte[] isolatedSurrogate = new byte[] {0x02, 0x00, 0x00, (byte) 0xD8, 0x00, 0x00};
    byte[] embeddedNul = new byte[] {0x04, 0x00, 'A', 0, 0, 0, 'B', 0, 0, 0};
    byte[] oddLength = new byte[] {0x02, 0x00, 'A', 0, 0};
    byte[] trailingBytes = new byte[] {0x02, 0x00, 'A', 0, 0, 0, 0, 0};
    byte[] bidiRlo = RoleListBuilder.wstr("Slot1=\u202EAttack");
    byte[] zeroWidth = RoleListBuilder.wstr("Slot1=\u200BAttack");
    byte[] nonChar = RoleListBuilder.wstr("Slot1=\uFFFFAttack");

    List<byte[]> badPayloads =
        List.of(isolatedSurrogate, embeddedNul, oddLength, trailingBytes, bidiRlo, zeroWidth, nonChar);
    for (byte[] bad : badPayloads) {
      check(
          decodeStrict.invoke(null, (Object) bad) == null,
          "decodeStrictWideString 必须拒绝恶意 0xC85B 载荷: bytes=" + bad.length);
    }

    Path dbPath = tmpDir.resolve("l150-run3-menu.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      saveMenu.invoke(
          null,
          dao,
          301,
          new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, RoleListBuilder.wstr(validMenu)));
      check(
          validMenu.equals(P12EventSessionService.loadCustomCutMenu(dao, 301)),
          "saveCustomCutMenu 应保存合法菜单");

      for (byte[] bad : badPayloads) {
        saveMenu.invoke(
            null, dao, 301, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, bad));
      }
      check(
          validMenu.equals(P12EventSessionService.loadCustomCutMenu(dao, 301)),
          "saveCustomCutMenu 拒绝恶意载荷时不得覆盖已有合法菜单");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testPlayerSubmissionStore(Path tmpDir) throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.feature.PlayerSubmissionStore");
    Method normalizeField = storeClass.getDeclaredMethod("normalizeField", String.class);
    normalizeField.setAccessible(true);
    Method boundedReason = storeClass.getDeclaredMethod("boundedReason", String.class);
    boundedReason.setAccessible(true);

    // normalizeField 清洗孤立代理、NUL、BiDi、行段分隔符与非字符，并强制 UTF-8 字节上限
    check(
        "CleanTarget".equals(normalizeField.invoke(null, "Clean\0\u202E\uD800\u2028\u2029\uFFFFTarget")),
        "normalizeField 必须彻底剥离 NUL/BiDi/孤立代理/行段分隔符/非字符");
    check(
        "".equals(normalizeField.invoke(null, "\0\u202E\uD800\uFFFF")),
        "normalizeField 对纯非法字符应返回空串");
    check(
        "".equals(normalizeField.invoke(null, "\uD83D\uDE00".repeat(50))),
        "normalizeField 必须拦截超过 192 UTF-8 字节的字段");

    // boundedReason 拒绝非法码点，并对合法超长多字节文本安全按码点截断
    for (String bad : List.of("bad\0reason", "bad\u202Ereason", "bad\uD800reason", "bad\uFFFFreason")) {
      rejects(
          () -> boundedReason.invoke(null, bad),
          IllegalArgumentException.class,
          "boundedReason 必须拒绝含非法码点的举报原因");
    }
    String longEmoji = "\uD83D\uDE00".repeat(500);
    String bounded = (String) boundedReason.invoke(null, longEmoji);
    check(
        !TextSanitizer.hasDisallowedCodePoint(bounded, true)
            && TextSanitizer.utf8Length(bounded) <= 512 * 3,
        "boundedReason 对合法超长 Emoji 应按码点与 UTF-8 字节安全截断且不切裂代理对");

    Path dbPath = tmpDir.resolve("l150-run3-submission.db");
    long now = 1_700_000_100L;
    try (Database db = new Database(dbPath.toString())) {
      List<String> badReasons =
          List.of(
              "spam\0hidden",
              "spam\u202Eoverride",
              "spam\u200Bzw",
              "spam\u2028ls",
              "spam\uD800surrogate",
              "spam\uFFFFnonchar");
      long reporter = 5001L;
      for (int i = 0; i < badReasons.size(); i++) {
        ActionResult res =
            ContractAndLuckyService.submitUserReport(
                db, reporter + i, "Target" + i, 1, badReasons.get(i), now + i);
        check(
            !res.accepted() && "invalid_report".equals(res.reason()),
            "submitUserReport 必须拒绝恶意举报原因 #" + i);
        check(
            ContractAndLuckyService.listReports(db, reporter + i).isEmpty(),
            "被拒绝的恶意举报不得落库 #" + i);
      }

      ActionResult badTargetOnly =
          ContractAndLuckyService.submitUserReport(
              db, 5099L, "\0\u202E\uD800\uFFFF", 1, "valid reason", now);
      check(
          !badTargetOnly.accepted() && "invalid_report".equals(badTargetOnly.reason()),
          "纯非法字符 target 必须返回 invalid_report");

      ActionResult okReport =
          ContractAndLuckyService.submitUserReport(
              db, 5100L, "NormalBot", 1, "第一行举报\n第二行详情\t日本語 한국어", now);
      check(okReport.accepted(), "submitUserReport 应放行合法多行多语言举报");
      check(
          ContractAndLuckyService.listReports(db, 5100L).size() == 1,
          "合法多行多语言举报应成功落库");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l150-run3-text-sanitization-");
    try {
      testTextSanitizerNewHelpers();
      testPvpPacketHandlerAndMatchService(tmpDir);
      testFriendMentorService(tmpDir);
      testEventSessionCustomCutMenu(tmpDir);
      testPlayerSubmissionStore(tmpDir);
      System.out.println("PASS: L150Run3TextSanitizationTest assertions=" + passed);
    } finally {
      deleteTree(tmpDir);
    }
  }
}
