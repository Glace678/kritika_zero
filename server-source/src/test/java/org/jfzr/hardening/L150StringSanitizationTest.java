// 【模块职责】对抗验证统一 TextSanitizer 及 6 类非 Astra 文本入口的 NUL、孤立代理对、BiDi、非字符与 UTF-8 字节硬限长防护。
// 【上游入口与下游输出】独立创建临时 SQLite 与 EmbeddedChannel 驱动全部入口；输出断言统计，不触碰真实存档。
// 【线程模型与不变量】主线程同步执行并清理临时目录与属性；确保恶意负载 100% 被拒或安全清洗，正常多语言文本零误杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增文本入口时同步补充本套件的恶意与多语言正反用例。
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
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.ChatSync;
import org.jfzr.feature.AchievementAndPetitionService;
import org.jfzr.feature.AchievementAndPetitionService.PetitionTicket;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.SocialBody;
import org.jfzr.util.TextSanitizer;

public final class L150StringSanitizationTest {
  private static int passed;

  private L150StringSanitizationTest() {}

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

  private static void testTextSanitizerCore() {
    check(TextSanitizer.isDisallowedCodePoint(0), "NUL 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x07), "BEL 控制符必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x202E), "BiDi RLO (U+202E) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x2066), "BiDi LRI (U+2066) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x200E), "LRM (U+200E) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0xD800), "孤立高代理 (0xD800) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0xDC00), "孤立低代理 (0xDC00) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x2028), "行分隔符 (U+2028) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x2029), "段分隔符 (U+2029) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0xFFFF), "非字符 (U+FFFF) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0xFDD0), "非字符 (U+FDD0) 必须被禁止");
    check(TextSanitizer.isDisallowedCodePoint(0x1FFFE), "辅助平面非字符 (U+1FFFE) 必须被禁止");

    check(!TextSanitizer.isDisallowedCodePoint('\n', true), "多行模式应允许 LF");
    check(!TextSanitizer.isDisallowedCodePoint('\r', true), "多行模式应允许 CR");
    check(!TextSanitizer.isDisallowedCodePoint('\t', true), "多行模式应允许 TAB");
    check(TextSanitizer.isDisallowedCodePoint('\0', true), "多行模式仍须禁止 NUL");
    check(TextSanitizer.isDisallowedCodePoint(0x202E, true), "多行模式仍须禁止 BiDi RLO");

    String multilingual = "你好世界 Hello こんにちは 안녕하세요 \uD83D\uDE00";
    check(
        TextSanitizer.utf8Length(multilingual)
            == multilingual.getBytes(StandardCharsets.UTF_8).length,
        "utf8Length 必须与 UTF-8 真实字节长度一致");
    check(
        multilingual.equals(TextSanitizer.validateText(multilingual, 64, 128)),
        "正常中英日韩与 Emoji 文本应通过 validateText");
    rejects(
        () -> TextSanitizer.validateText("一二三四", 10, 9),
        IllegalArgumentException.class,
        "超出 UTF-8 字节上限应拒绝");
  }

  private static void testChatMessagePolicy() throws Exception {
    String normal = "你好世界 Hello こんにちは 안녕하세요";
    check(normal.equals(ChatSync.plain(normal)), "ChatSync.plain 应放行正常多语言文本");

    rejects(() -> ChatSync.plain("bad\0msg"), IllegalArgumentException.class, "plain 拦截 NUL");
    rejects(
        () -> ChatSync.plain("bad\uD800msg"), IllegalArgumentException.class, "plain 拦截孤立高代理");
    rejects(
        () -> ChatSync.plain("bad\uDC00msg"), IllegalArgumentException.class, "plain 拦截孤立低代理");
    rejects(
        () -> ChatSync.plain("User\u202EAdmin"), IllegalArgumentException.class, "plain 拦截 BiDi RLO");
    rejects(
        () -> ChatSync.plain("bad\uFFFFmsg"), IllegalArgumentException.class, "plain 拦截 U+FFFF 非字符");
    rejects(
        () -> ChatSync.plain("&".repeat(120)),
        IllegalArgumentException.class,
        "plain 拦截 120 个 & 转义后 600B 膨胀");

    Class<?> policyClass = Class.forName("org.jfzr.economy.ChatMessagePolicy");
    Method sanitizeSender =
        policyClass.getDeclaredMethod("sanitizeSenderName", String.class, int.class);
    sanitizeSender.setAccessible(true);

    String hugeSender = "A".repeat(50_000);
    String sanitizedHuge = (String) sanitizeSender.invoke(null, hugeSender, 101);
    check(
        sanitizedHuge.codePointCount(0, sanitizedHuge.length()) <= 32
            && TextSanitizer.utf8Length(sanitizedHuge) <= 128
            && !sanitizedHuge.isEmpty(),
        "50,000 字符发送者名必须被安全截断至上限内且非空");

    String ampSender = "&".repeat(32);
    String sanitizedAmp = (String) sanitizeSender.invoke(null, ampSender, 102);
    check(
        sanitizedAmp.codePointCount(0, sanitizedAmp.length()) <= 32
            && TextSanitizer.utf8Length(sanitizedAmp) <= 128
            && !sanitizedAmp.isEmpty(),
        "32 个 & 发送者名转义后不得膨胀至 160B 且不得为空");

    String nonCharSender = "Hero\uFFFF\u202E\0\uD800Name";
    String sanitizedMixed = (String) sanitizeSender.invoke(null, nonCharSender, 103);
    check("HeroName".equals(sanitizedMixed), "发送者名中的非字符/BiDi/NUL/孤立代理应全部剥离");

    String onlyNonChars = "\uFFFF\uFDD0\u202E\0";
    String fallback = (String) sanitizeSender.invoke(null, onlyNonChars, 104);
    check("Player#104".equals(fallback), "纯非法字符发送者名必须安全回落至 Player#104");
  }

  private static byte[] buildRawMegaphone(int count, byte[] utf16Payload) {
    PacketWriter w = new PacketWriter();
    w.u32(1);
    w.u16(0);
    w.u16(count);
    w.bytes(utf16Payload);
    return w.toByteArray();
  }

  private static void testChatSyncReadWString() {
    Packet validPkt = ChatSync.encodeUseMegaphone(1, 0, "你好 Hello こんにちは 안녕", "standard");
    ChatSync.MegaphoneRequest ok = ChatSync.decodeUseMegaphone(validPkt.body());
    check("你好 Hello こんにちは 안녕".equals(ok.message()), "readWString 应正常解码合法多语言宽字符串");

    // 1. count = 65535 (131 KB) 必须在分配前拦截
    PacketWriter hugeHeader = new PacketWriter();
    hugeHeader.u32(1);
    hugeHeader.u16(0);
    hugeHeader.u16(65535);
    hugeHeader.bytes(new byte[16]);
    rejects(
        () -> ChatSync.decodeUseMegaphone(hugeHeader.toByteArray()),
        IllegalArgumentException.class,
        "readWString 拦截超大 count (65535)");

    // 2. 内嵌 NUL: 'A' '\0' 'B' '\0' (count = 4)
    byte[] embeddedNul = new byte[] {'A', 0, 0, 0, 'B', 0, 0, 0};
    rejects(
        () -> ChatSync.decodeUseMegaphone(buildRawMegaphone(4, embeddedNul)),
        IllegalArgumentException.class,
        "readWString 拦截内嵌 NUL");

    // 3. 孤立高代理 0xD800 + '\0' (count = 2)
    byte[] isolatedHigh = new byte[] {0x00, (byte) 0xD8, 0x00, 0x00};
    rejects(
        () -> ChatSync.decodeUseMegaphone(buildRawMegaphone(2, isolatedHigh)),
        IllegalArgumentException.class,
        "readWString 拦截孤立高代理 0xD800");

    // 4. 孤立低代理 0xDC00 + '\0' (count = 2)
    byte[] isolatedLow = new byte[] {0x00, (byte) 0xDC, 0x00, 0x00};
    rejects(
        () -> ChatSync.decodeUseMegaphone(buildRawMegaphone(2, isolatedLow)),
        IllegalArgumentException.class,
        "readWString 拦截孤立低代理 0xDC00");
  }

  private static Packet wstringPacket(String value) {
    PacketWriter w = new PacketWriter();
    w.u16(value.length() + 1);
    w.bytes(value.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
    return new Packet(0x1000, w.toByteArray());
  }

  private static void testSocialBody() {
    String normalId = "剑魔_Hero_剣士_검사";
    check(normalId.equals(new SocialBody(wstringPacket(normalId)).id()), "SocialBody.id 应放行正常多语言标识");

    rejects(
        () -> new SocialBody(wstringPacket("User\u202EAdmin")).id(),
        BusinessRejectionException.class,
        "SocialBody.id 拦截 BiDi RLO");
    rejects(
        () -> new SocialBody(wstringPacket("Bad\uFFFFId")).id(),
        BusinessRejectionException.class,
        "SocialBody.id 拦截 U+FFFF 非字符");
    rejects(
        () -> new SocialBody(wstringPacket("A".repeat(2000))).id(),
        BusinessRejectionException.class,
        "SocialBody.id 拦截 2000 字符超长标识");
    rejects(
        () -> new SocialBody(wstringPacket("A".repeat(65))).id(),
        BusinessRejectionException.class,
        "SocialBody.id 拦截超过 64 码点标识");

    // 孤立高代理在 UTF-16LE 线缆上
    PacketWriter badSurrogate = new PacketWriter();
    badSurrogate.u16(2);
    badSurrogate.bytes(new byte[] {0x00, (byte) 0xD8, 0x00, 0x00});
    rejects(
        () -> new SocialBody(new Packet(0x1000, badSurrogate.toByteArray())).id(),
        BusinessRejectionException.class,
        "SocialBody.id 拦截孤立高代理");

    rejects(
        () -> SocialBody.sanitizeMemo("Memo\uFFFFBad"),
        BusinessRejectionException.class,
        "SocialBody.sanitizeMemo 拦截 U+FFFF 非字符");
  }

  private static void testPetitionEntries(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("l150-petition.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'gm',''),(2,'p2','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(1,1,0,'GmChar',1,70,5000),(2,2,0,'PlayerTwo',1,20,1000)");
      }

      // 正常多语言 + 多行工单应通过
      PetitionTicket ok =
          AchievementAndPetitionService.submitPetition(
              db, 2L, "工单标题 Title タイトル 제목", "第一行\n第二行\r\n\t日本語 한국어", 1);
      check(ok.id() > 0, "submitPetition 应放行正常多语言与多行正文");

      // submitPetition 恶意负载拦截
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Bad\u202ETitle", "ok", 1),
          IllegalArgumentException.class,
          "submitPetition 标题拦截 BiDi RLO");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Bad\uD800Title", "ok", 1),
          IllegalArgumentException.class,
          "submitPetition 标题拦截孤立高代理");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Bad\uFFFFTitle", "ok", 1),
          IllegalArgumentException.class,
          "submitPetition 标题拦截 U+FFFF");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Bad\nTitle", "ok", 1),
          IllegalArgumentException.class,
          "submitPetition 标题拦截换行控制符");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "\uD83D\uDE00".repeat(100), "ok", 1),
          IllegalArgumentException.class,
          "submitPetition 标题拦截超长多字节 UTF-8 (400B > 360B)");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Title", "Body\u202ERLO", 1),
          IllegalArgumentException.class,
          "submitPetition 正文拦截 BiDi RLO");
      rejects(
          () -> AchievementAndPetitionService.submitPetition(db, 2L, "Title", "Body\uFFFFEnd", 1),
          IllegalArgumentException.class,
          "submitPetition 正文拦截 U+FFFF");

      // closePetition 恶意负载拦截（含首尾 NUL/BiDi/孤立代理/非字符/超长 UTF-8）
      rejects(
          () -> AchievementAndPetitionService.closePetition(db, 1L, ok.id(), "\0Fix", true),
          IllegalArgumentException.class,
          "closePetition 拦截前导 NUL（不可被 trim 静默吞掉）");
      rejects(
          () -> AchievementAndPetitionService.closePetition(db, 1L, ok.id(), "Fix\u202E", true),
          IllegalArgumentException.class,
          "closePetition 拦截 BiDi RLO");
      rejects(
          () -> AchievementAndPetitionService.closePetition(db, 1L, ok.id(), "Fix\uD800", true),
          IllegalArgumentException.class,
          "closePetition 拦截孤立代理");
      rejects(
          () -> AchievementAndPetitionService.closePetition(db, 1L, ok.id(), "Fix\uFFFF", true),
          IllegalArgumentException.class,
          "closePetition 拦截 U+FFFF");
      rejects(
          () ->
              AchievementAndPetitionService.closePetition(
                  db, 1L, ok.id(), "\uD83D\uDE00".repeat(400), true),
          IllegalArgumentException.class,
          "closePetition 拦截超长多字节 UTF-8 (1600B > 1500B)");

      PetitionTicket closed =
          AchievementAndPetitionService.closePetition(db, 1L, ok.id(), "已处理\nDone 完了 완료", true);
      check("CLOSED".equals(closed.status()), "closePetition 应放行正常多语言多行结单说明");

      // Phase9WireTown.petition (0xC50F)
      Phase9Wire.Shape petitionShape =
          Phase9Wire.shapes().stream()
              .filter(s -> s.opcode() == 0xC50F)
              .findFirst()
              .orElseThrow();
      Class<?> expClass = Class.forName("org.jfzr.feature.Phase9Expansion");
      Constructor<?> expCtor = expClass.getDeclaredConstructor(Phase9Endgame.class);
      expCtor.setAccessible(true);
      Phase9Endgame endgame =
          new Phase9Endgame(
              db,
              2L,
              tmpDir.toString(),
              java.time.Clock.fixed(
                  java.time.Instant.now().plusSeconds(120), java.time.ZoneOffset.UTC));
      Object exp = expCtor.newInstance(endgame);

      Class<?> townClass = Class.forName("org.jfzr.feature.Phase9WireTown");
      Method petitionMethod =
          townClass.getDeclaredMethod("petition", expClass, Connection.class, Phase9Wire.Request.class);
      petitionMethod.setAccessible(true);

      try (Connection conn = db.open()) {
        rejects(
            () ->
                petitionMethod.invoke(
                    null, exp, conn, new Phase9Wire.Request(petitionShape, List.of("Bad\u202E", "Body", 1))),
            IllegalArgumentException.class,
            "Phase9WireTown.petition 标题拦截 BiDi RLO");
        rejects(
            () ->
                petitionMethod.invoke(
                    null, exp, conn, new Phase9Wire.Request(petitionShape, List.of("Title", "Bad\uD800", 1))),
            IllegalArgumentException.class,
            "Phase9WireTown.petition 正文拦截孤立代理");
        rejects(
            () ->
                petitionMethod.invoke(
                    null, exp, conn, new Phase9Wire.Request(petitionShape, List.of("Title", "Bad\uFFFF", 1))),
            IllegalArgumentException.class,
            "Phase9WireTown.petition 正文拦截 U+FFFF");
        rejects(
            () ->
                petitionMethod.invoke(
                    null,
                    exp,
                    conn,
                    new Phase9Wire.Request(petitionShape, List.of("\uD83D\uDE00".repeat(100), "Body", 1))),
            IllegalArgumentException.class,
            "Phase9WireTown.petition 标题拦截超长多字节 UTF-8");

        int inserted =
            (int)
                petitionMethod.invoke(
                    null,
                    exp,
                    conn,
                    new Phase9Wire.Request(petitionShape, List.of("正常标题", "多行正文\n第二行", 1)));
        check(inserted == 1, "Phase9WireTown.petition 应放行合法多行多语言工单");
      }
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testCharacterLifecycle(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("l150-char.db");
    Path emptyRes = tmpDir.resolve("l150-res");
    Files.createDirectories(emptyRes);
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", emptyRes.toString());
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'acc1','')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ClassInfo(ClassType TEXT, Id TEXT, IsCreateableClass TEXT)");
        st.execute("INSERT INTO ClassInfo(ClassType,Id,IsCreateableClass) VALUES('1','WARRIOR','true')");
      }
      ServerConfig cfg = ServerConfig.load();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(cfg, db)) {
        GameHandler game = new GameHandler(ctx);
        EmbeddedChannel channel = new EmbeddedChannel();
        Session session = new Session("l150-char-sess", channel, Stage.GAME);
        session.account("acc1");

        Class<?> lifecycleClass = Class.forName("org.jfzr.handler.CharacterLifecycle");
        Method avail =
            lifecycleClass.getDeclaredMethod(
                "availableCreationSlot",
                GameHandler.class,
                Session.class,
                String.class,
                String.class,
                int.class);
        avail.setAccessible(true);

        try {
          List<String> badNames =
              List.of(
                  "Bad\0Name",
                  "User\u202EAdmin",
                  "Iso\uD800High",
                  "Iso\uDC00Low",
                  "NonChar\uFFFF",
                  "Ctrl\nName",
                  "A".repeat(33),
                  "\uD83D\uDE00".repeat(25)); // 25 * 4 = 100B > 96B
          for (String bad : badNames) {
            int slot = (int) avail.invoke(null, game, session, "acc1", bad, 1);
            check(slot == -1, "availableCreationSlot 必须拒绝非法角色名: " + bad.length());
          }

          int okSlot = (int) avail.invoke(null, game, session, "acc1", "剑魔Hero剣士검사", 1);
          check(okSlot == 0, "availableCreationSlot 应放行合法中英日韩角色名，返回 slot=0");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevRes == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevRes);
      }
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
    Path tmpDir = Files.createTempDirectory("l150-string-sanitization-");
    try {
      testTextSanitizerCore();
      testChatMessagePolicy();
      testChatSyncReadWString();
      testSocialBody();
      testPetitionEntries(tmpDir);
      testCharacterLifecycle(tmpDir);
      System.out.println("PASS: L150StringSanitizationTest assertions=" + passed);
    } finally {
      deleteTree(tmpDir);
    }
  }
}
