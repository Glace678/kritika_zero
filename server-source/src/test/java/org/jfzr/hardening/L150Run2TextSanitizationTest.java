// 【模块职责】回归验证团本(RaidInstanceService)、组队(PartyModels)与外观预设(CharacterAppearanceService)统一接入 TextSanitizer 与严格 UTF-16LE 解码。
// 【上游入口与下游输出】独立创建临时 SQLite 数据库驱动三处业务入口与线缆解码；输出断言计数，不触碰真实存档。
// 【线程模型与不变量】主线程同步执行并清理临时目录；确保 NUL/BiDi/C1/零宽/孤立代理/超字节负载 100% 被拒且正常多语言文本零误杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更团本、组队或外观预设文本校验后同步运行本套件与 L150StringSanitizationTest。
package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.party.PartyModels;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidWire;
import org.jfzr.util.TextSanitizer;

public final class L150Run2TextSanitizationTest {
  private static int passed;

  private L150Run2TextSanitizationTest() {}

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

  private static byte[] encodeWString(String text) {
    PacketWriter w = new PacketWriter();
    w.u16(text.length() + 1);
    w.bytes(text.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
    return w.toByteArray();
  }

  private static byte[] encodeRawWString(int codeUnits, byte[] utf16Payload) {
    PacketWriter w = new PacketWriter();
    w.u16(codeUnits);
    w.bytes(utf16Payload);
    return w.toByteArray();
  }

  private static byte[] encodeEditRaidBody(String title, boolean isRecruit) {
    PacketWriter w = new PacketWriter();
    w.u16(title.length() + 1);
    for (int i = 0; i < title.length(); i++) {
      w.u16(title.charAt(i));
    }
    w.u16(0);
    w.u8(isRecruit ? 1 : 0);
    return w.toByteArray();
  }

  private static void testStrictUtf16LeDecoder() {
    String multilingual = "团本组队 Hello こんにちは 안녕하세요 \uD83D\uDE00";
    byte[] validBytes = multilingual.getBytes(StandardCharsets.UTF_16LE);
    check(
        multilingual.equals(TextSanitizer.decodeStrictUtf16Le(validBytes, 0, validBytes.length)),
        "decodeStrictUtf16Le 应准确解码多语言与合法代理对");
    check(
        "".equals(TextSanitizer.decodeStrictUtf16Le(new byte[0], 0, 0)),
        "decodeStrictUtf16Le 应放行空字节区间");

    byte[] loneHigh = new byte[] {0x00, (byte) 0xD8};
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(loneHigh, 0, loneHigh.length),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 必须拒绝孤立高代理 0xD800");

    byte[] loneLow = new byte[] {0x00, (byte) 0xDC};
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(loneLow, 0, loneLow.length),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 必须拒绝孤立低代理 0xDC00");

    byte[] embeddedNul = new byte[] {'A', 0x00, 0x00, 0x00, 'B', 0x00};
    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(embeddedNul, 0, embeddedNul.length),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 必须拒绝内嵌 NUL");

    rejects(
        () -> TextSanitizer.decodeStrictUtf16Le(new byte[] {0x41, 0x00, 0x42}, 0, 3),
        IllegalArgumentException.class,
        "decodeStrictUtf16Le 必须拒绝奇数字节长度");
  }

  private static void testRaidWireAndService(Path tmpDir) throws Exception {
    // 1. RaidWire.readWideStringSafe 严格解码测试
    String validWire = "团本房间 Raid-01 タイトル 레이드";
    check(
        validWire.equals(RaidWire.readWideStringSafe(new PacketReader(encodeWString(validWire)))),
        "RaidWire.readWideStringSafe 应放行合法多语言宽字符串");

    byte[] loneHighWire = encodeRawWString(2, new byte[] {0x00, (byte) 0xD8, 0x00, 0x00});
    check(
        RaidWire.readWideStringSafe(new PacketReader(loneHighWire)) == null,
        "RaidWire.readWideStringSafe 必须对孤立高代理 0xD800 返回 null 而非 U+FFFD");

    byte[] loneLowWire = encodeRawWString(2, new byte[] {0x00, (byte) 0xDC, 0x00, 0x00});
    check(
        RaidWire.readWideStringSafe(new PacketReader(loneLowWire)) == null,
        "RaidWire.readWideStringSafe 必须对孤立低代理 0xDC00 返回 null");

    byte[] embeddedNulWire =
        encodeRawWString(4, new byte[] {'A', 0x00, 0x00, 0x00, 'B', 0x00, 0x00, 0x00});
    check(
        RaidWire.readWideStringSafe(new PacketReader(embeddedNulWire)) == null,
        "RaidWire.readWideStringSafe 必须拒绝内嵌 NUL");

    // 2. RaidInstanceService.createRaidWithPolicy / handleEditRaid / handleEditRaidOpcode
    Path dbPath = tmpDir.resolve("l150-run2-raid.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'raidlead','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(10,1,0,'RaidLeader',1,70,5000)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);

      List<String> badRaidTitles =
          List.of(
              "A".repeat(65),
              "R".repeat(131) + "\u202E\0",
              "\uD83D\uDE00".repeat(49), // 49 * 4 = 196B > 192B
              "\0LeadingNul",
              "Bad\0Title",
              "Spoof\u202ERLO",
              "C1\u0085Ctrl",
              "Zero\u200BWidth",
              "Alm\u061CChar",
              "Bom\uFEFFChar",
              "Line\u2028Sep",
              "Para\u2029Sep",
              "NonChar\uFFFF",
              "Iso\uD800High",
              "Iso\uDC00Low",
              "Ctrl\nBreak");

      for (String bad : badRaidTitles) {
        RaidActionResult res =
            RaidInstanceService.createRaidWithPolicy(
                dao, 10, 1L, "RaidLeader", bad, "RaidRegionA", 2, true, EntryPolicy.LEGACY);
        check(!res.success(), "createRaidWithPolicy 必须拒绝非法标题: len=" + bad.length());
      }

      // 合法 64 汉字边界标题 (64 code points, 192 UTF-8 bytes) 应成功建房
      String boundaryCjkTitle = "团本".repeat(32);
      RaidActionResult created =
          RaidInstanceService.createRaidWithPolicy(
              dao, 10, 1L, "RaidLeader", boundaryCjkTitle, "RaidRegionA", 2, true, EntryPolicy.LEGACY);
      check(created.success() && created.raidSerial() > 0, "createRaidWithPolicy 应放行 64 汉字边界标题");

      Method handleEditRaid =
          RaidInstanceService.class.getDeclaredMethod(
              "handleEditRaid", P12WaveStateDao.class, int.class, byte[].class, Map.class);
      handleEditRaid.setAccessible(true);

      Method handleEditRaidOpcode =
          RaidInstanceService.class.getDeclaredMethod(
              "handleEditRaidOpcode", P12WaveStateDao.class, int.class, byte[].class, Map.class);
      handleEditRaidOpcode.setAccessible(true);

      for (String bad : badRaidTitles) {
        Map<String, Object> ov1 = new HashMap<>();
        handleEditRaid.invoke(null, dao, 10, encodeEditRaidBody(bad, true), ov1);
        check(Integer.valueOf(1).equals(ov1.get("Result")), "handleEditRaid 必须拒绝非法标题");

        Map<String, Object> ov2 = new HashMap<>();
        handleEditRaidOpcode.invoke(null, dao, 10, encodeEditRaidBody(bad, true), ov2);
        check(Integer.valueOf(1).equals(ov2.get("Result")), "handleEditRaidOpcode 必须拒绝非法标题");
      }

      // 线缆孤立代理对 0xD800 在 edit 入口被严格拒绝
      PacketWriter badSurrogateEdit = new PacketWriter();
      badSurrogateEdit.u16(2);
      badSurrogateEdit.bytes(new byte[] {0x00, (byte) 0xD8, 0x00, 0x00});
      badSurrogateEdit.u8(1);
      byte[] badSurrogateBody = badSurrogateEdit.toByteArray();

      Map<String, Object> ovSurr1 = new HashMap<>();
      handleEditRaid.invoke(null, dao, 10, badSurrogateBody, ovSurr1);
      check(Integer.valueOf(1).equals(ovSurr1.get("Result")), "handleEditRaid 必须拒绝孤立代理对");

      Map<String, Object> ovSurr2 = new HashMap<>();
      handleEditRaidOpcode.invoke(null, dao, 10, badSurrogateBody, ovSurr2);
      check(Integer.valueOf(1).equals(ovSurr2.get("Result")), "handleEditRaidOpcode 必须拒绝孤立代理对");

      // 合法改名通过
      String editedTitle1 = "深渊讨伐隊 Alpha-01";
      Map<String, Object> ok1 = new HashMap<>();
      handleEditRaid.invoke(null, dao, 10, encodeEditRaidBody(editedTitle1, true), ok1);
      check(
          Integer.valueOf(0).equals(ok1.get("Result")) && editedTitle1.equals(ok1.get("Title")),
          "handleEditRaid 应放行合法多语言标题");

      String editedTitle2 = "讨伐小队 タイトル 레이드 #2";
      Map<String, Object> ok2 = new HashMap<>();
      handleEditRaidOpcode.invoke(null, dao, 10, encodeEditRaidBody(editedTitle2, false), ok2);
      check(
          Integer.valueOf(0).equals(ok2.get("Result")) && editedTitle2.equals(ok2.get("Title")),
          "handleEditRaidOpcode 应放行合法多语言标题");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testPartyModels() {
    // 1. containsForbiddenControlChar 覆盖 C1 / 零宽 / U+061C / U+FEFF / 行段分隔 / 非字符 / 孤立代理
    List<String> forbidden =
        List.of(
            "C1\u0080",
            "C1\u0085",
            "C1\u009F",
            "ZWSP\u200B",
            "ZWNJ\u200C",
            "ZWJ\u200D",
            "ALM\u061C",
            "BOM\uFEFF",
            "LS\u2028",
            "PS\u2029",
            "NONCHAR\uFDD0",
            "NONCHAR\uFFFF",
            "NUL\0",
            "RLO\u202E",
            "HIGH\uD800",
            "LOW\uDC00");
    for (String bad : forbidden) {
      check(
          PartyModels.containsForbiddenControlChar(bad),
          "PartyModels.containsForbiddenControlChar 必须拦截: " + bad.length());
      check(
          !PartyModels.isValidPartyText(bad, PartyModels.MAX_TITLE_LENGTH),
          "PartyModels.isValidPartyText 必须拦截非法字符");
      check(
          !PartyModels.isValidPartyInfo(bad, "TownA", "", 1),
          "PartyModels.isValidPartyInfo 必须拦截非法标题");
    }

    // 超 UTF-8 字节上限（码点数在 64/32 以内但字节数超标）
    check(
        !PartyModels.isValidPartyText("\uD83D\uDE00".repeat(49), PartyModels.MAX_TITLE_LENGTH),
        "PartyModels.isValidPartyText 必须拦截超过 192 UTF-8 字节的标题");
    check(
        !PartyModels.isValidPartyInfo("正常队伍", "TownA", "\uD83D\uDE00".repeat(25), 1),
        "PartyModels.isValidPartyInfo 必须拦截超过 96 UTF-8 字节的密码");

    // 正常多语言、边界 64 汉字与 null 保持兼容
    check(!PartyModels.containsForbiddenControlChar(null), "containsForbiddenControlChar(null) 应为 false");
    check(PartyModels.isValidPartyText(null, PartyModels.MAX_TITLE_LENGTH), "isValidPartyText(null) 应为 true");
    check(
        PartyModels.isValidPartyInfo("队伍".repeat(32), "城镇Town 1", "Pass_123", 0),
        "PartyModels.isValidPartyInfo 应放行合法多语言与 64 汉字边界");

    // 2. PartyModels.readWString 严格 UTF-16LE 解码
    String valid = "组队大厅 Party タイトル 파티 \uD83D\uDE00";
    check(
        valid.equals(PartyModels.readWString(new PacketReader(encodeWString(valid)))),
        "PartyModels.readWString 应放行合法多语言宽字符串");

    byte[] loneHigh = encodeRawWString(2, new byte[] {0x00, (byte) 0xD8, 0x00, 0x00});
    rejects(
        () -> PartyModels.readWString(new PacketReader(loneHigh)),
        IllegalArgumentException.class,
        "PartyModels.readWString 必须拒绝孤立高代理 0xD800");

    byte[] loneLow = encodeRawWString(2, new byte[] {0x00, (byte) 0xDC, 0x00, 0x00});
    rejects(
        () -> PartyModels.readWString(new PacketReader(loneLow)),
        IllegalArgumentException.class,
        "PartyModels.readWString 必须拒绝孤立低代理 0xDC00");

    byte[] embeddedNul =
        encodeRawWString(4, new byte[] {'P', 0x00, 0x00, 0x00, 'Q', 0x00, 0x00, 0x00});
    rejects(
        () -> PartyModels.readWString(new PacketReader(embeddedNul)),
        IllegalArgumentException.class,
        "PartyModels.readWString 必须拒绝内嵌 NUL");
  }

  private static void testCharacterAppearancePresetName(Path tmpDir) throws Exception {
    Method normalize =
        CharacterAppearanceService.class.getDeclaredMethod("normalizePresetName", String.class);
    normalize.setAccessible(true);

    List<String> badNames =
        List.of(
            "",
            "   ",
            "\0Preset",
            "Preset\0Name",
            "Preset\u202EName",
            "Preset\uD800Name",
            "Preset\uDC00Name",
            "Preset\u0085Name",
            "Preset\u200BName",
            "Preset\u061CName",
            "Preset\uFEFFName",
            "Preset\u2028Name",
            "Preset\uFFFFName",
            "Preset\nName",
            "A".repeat(33),
            "\uD83D\uDE00".repeat(25)); // 25 * 4 = 100B > 96B

    for (String bad : badNames) {
      rejects(
          () -> normalize.invoke(null, bad),
          IllegalArgumentException.class,
          "normalizePresetName 必须拒绝非法预设名: len=" + bad.length());
    }

    check(
        "外观预设 Hero 01".equals(normalize.invoke(null, "  外观预设 Hero 01  ")),
        "normalizePresetName 应保留合法中英文名称并裁剪首尾空格");
    String boundary32Cjk = "外观预设".repeat(8);
    check(
        boundary32Cjk.equals(normalize.invoke(null, boundary32Cjk)),
        "normalizePresetName 应放行 32 汉字边界预设名 (96 UTF-8 bytes)");

    // 端到端通过 savePreset 验证数据库不会写入非法名称，且合法名称可落库
    Path dbPath = tmpDir.resolve("l150-run2-appearance.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'appacc','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(20,1,0,'StyleHero',1,50,1000)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,"
                + "EquipInfo_PetInfoId TEXT,EquipInfo_EquipPart TEXT,"
                + "EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,"
                + "EquipInfo_Status_value TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
                + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,"
                + "item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,item_id TEXT,tab INTEGER,"
                + "equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
                + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL,instance INTEGER NOT NULL,visible INTEGER NOT NULL DEFAULT 1,"
                + "PRIMARY KEY(character_id,tab,slot))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL,channel INTEGER NOT NULL,"
                + "color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL,"
                + "tab INTEGER NOT NULL,slot INTEGER NOT NULL,visible INTEGER NOT NULL,"
                + "PRIMARY KEY(character_id,tab,slot))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL,"
                + "selector INTEGER NOT NULL,hidden INTEGER NOT NULL,"
                + "PRIMARY KEY(character_id,selector))");
      }
      CharacterAppearanceService svc = new CharacterAppearanceService();
      rejects(
          () -> svc.savePreset(db, 20L, 0, "Bad\u202E\0Preset"),
          IllegalArgumentException.class,
          "savePreset 必须拒绝 RLO+NUL 预设名");

      var saved = svc.savePreset(db, 20L, 0, "夏日时装 Summer-01");
      check("夏日时装 Summer-01".equals(saved.name()), "savePreset 应正常保存合法中英文预设名");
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
    Path tmpDir = Files.createTempDirectory("l150-run2-text-sanitization-");
    try {
      testStrictUtf16LeDecoder();
      testRaidWireAndService(tmpDir);
      testPartyModels();
      testCharacterAppearancePresetName(tmpDir);
      System.out.println("PASS: L150Run2TextSanitizationTest assertions=" + passed);
    } finally {
      deleteTree(tmpDir);
    }
  }
}
