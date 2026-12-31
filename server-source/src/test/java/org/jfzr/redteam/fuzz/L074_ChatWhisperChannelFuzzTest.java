// 【模块职责】验证 L074_SocialSanitizationGuard 对全社交文本、建角名与日志消毒的注入拦截与正常文本畅通矩阵。
// 【上游入口与下游输出】独立 main 入口直接驱动 L074_SocialSanitizationGuard 全部公开方法；零外部依赖、零磁盘副作用。
// 【线程模型与不变量】单线程确定性执行，涵盖恶意载荷拒绝/转义断言、码点截断边界与确定性 Fuzz 组合回归。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增消毒规则或调整白名单/保留词时同步扩充本矩阵的正反例断言。
package org.jfzr.redteam.fuzz;

import java.util.Random;
import org.jfzr.redteam.guards.L074_SocialSanitizationGuard;

/**
 * L074 聊天/私聊/邮件/建角/社交文本消毒矩阵与确定性 Fuzz 测试。
 */
public final class L074_ChatWhisperChannelFuzzTest {
  private static int passedAssertions;

  private L074_ChatWhisperChannelFuzzTest() {}

  public static void main(String[] args) {
    testAnsiEscapePayloads();
    testFlashHtmlInjectionPayloads();
    testSqlAndFormatStringPayloads();
    testBidiAndZeroWidthPayloads();
    testControlSeparatorAndSurrogatePayloads();
    testCrlfAndMultiLineBoundaries();
    testUnicodeSupplementaryCodePointCounting();
    testCharacterCreateNameValidationMatrix();
    testNormalChineseEnglishPassThrough();
    testDeterministicFuzzMatrix();
    System.out.println(
        "L074_ChatWhisperChannelFuzzTest PASS: assertions=" + passedAssertions);
  }

  private static void testAnsiEscapePayloads() {
    String[] ansiPayloads = {
      "\u001B[31mFAKE_GM\u001B[0m",
      "\u001B]0;malicious-title\u0007",
      "hello\u001B[2Jworld",
      "\u009B31mC1_CSI_ATTACK"
    };
    for (String payload : ansiPayloads) {
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(payload, 120),
          "单行文本应拒绝 ANSI/CSI: " + L074_SocialSanitizationGuard.sanitizeForLog(payload));
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(payload, 2048),
          "多行文本应拒绝 ANSI/CSI");
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(payload),
          "建角名应拒绝 ANSI/CSI");
      String logged = L074_SocialSanitizationGuard.sanitizeForLog(payload);
      assertSafeLogOutput(logged, "ANSI 日志消毒");
      require(!logged.contains("\u001B") && !logged.contains("\u009B"), "日志不得残留 ESC/CSI");
    }
    require(
        L074_SocialSanitizationGuard.sanitizeForLog("\u001B[31m").equals("\\x1B[31m"),
        "ESC 应精确转义为 \\x1B");
  }

  private static void testFlashHtmlInjectionPayloads() {
    String[][] cases = {
      {"<font color='#ff0000'>VIP</font>", "&lt;font color='#ff0000'&gt;VIP&lt;/font&gt;"},
      {"<img src='asfunction:hack'>", "&lt;img src='asfunction:hack'&gt;"},
      {"<script>alert(1)</script>", "&lt;script&gt;alert(1)&lt;/script&gt;"},
      {"A & B < C > D &amp;", "A &amp; B &lt; C &gt; D &amp;amp;"}
    };
    for (String[] pair : cases) {
      String single = L074_SocialSanitizationGuard.sanitizeSingleLineText(pair[0], 120);
      String multi = L074_SocialSanitizationGuard.sanitizeMultiLineText(pair[0], 2048);
      require(single.equals(pair[1]), "单行 Flash HTML 转义结果不匹配: " + single);
      require(multi.equals(pair[1]), "多行 Flash HTML 转义结果不匹配: " + multi);
      require(single.indexOf('<') < 0 && single.indexOf('>') < 0, "转义后不得含原始尖括号");
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(pair[0]),
          "建角名应拒绝 Flash HTML 标签");
    }
  }

  private static void testSqlAndFormatStringPayloads() {
    String[] sqlPayloads = {
      "' OR '1'='1",
      "hero'; DROP TABLE game_character;--",
      "1 UNION SELECT * FROM account",
      "\" OR 1=1 #"
    };
    for (String sql : sqlPayloads) {
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(sql),
          "建角名应拒绝 SQL 片段: " + sql);
      String single = L074_SocialSanitizationGuard.sanitizeSingleLineText(sql, 120);
      require(single.indexOf('<') < 0 && single.indexOf('>') < 0, "SQL 片段不得引入未转义 HTML");
      assertSafeLogOutput(L074_SocialSanitizationGuard.sanitizeForLog(sql), "SQL 日志消毒");
    }
    String[] formatPayloads = {"%n%s%x", "%n%s%x%p%d", "%1$s%2$n", "你好%n%s%x测试"};
    for (String fmt : formatPayloads) {
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(fmt),
          "建角名应拒绝格式化占位符: " + fmt);
      String single = L074_SocialSanitizationGuard.sanitizeSingleLineText(fmt, 120);
      require(single.equals(fmt), "正常聊天中的 %n%s%x 作为纯字面量透传");
      String logged = L074_SocialSanitizationGuard.sanitizeForLog(fmt);
      require(logged.equals(fmt), "日志消毒不得展开 %n 为换行");
      assertSafeLogOutput(logged, "格式化载荷日志消毒");
    }
  }

  private static void testBidiAndZeroWidthPayloads() {
    String[] invisiblePayloads = {
      "hero\u202Egpj.exe",
      "abc\u202Adef\u202C",
      "abc\u2066def\u2069",
      "name\u200Etest",
      "name\u200Ftest",
      "zero\u200Bwidth",
      "zero\u200Cwidth",
      "zero\u200Dwidth",
      "\uFEFFbomHeader",
      "soft\u00ADhyphen",
      "tag" + new String(Character.toChars(0xE0001)) + "end"
    };
    for (String payload : invisiblePayloads) {
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(payload, 120),
          "单行文本应拒绝 BiDi/零宽/FORMAT");
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(payload, 2048),
          "多行文本应拒绝 BiDi/零宽/FORMAT");
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(payload),
          "建角名应拒绝 BiDi/零宽/FORMAT");
      assertSafeLogOutput(L074_SocialSanitizationGuard.sanitizeForLog(payload), "BiDi/零宽日志消毒");
    }
  }

  private static void testControlSeparatorAndSurrogatePayloads() {
    String[] badPayloads = {
      "null\u0000byte",
      "tab\tchar",
      "bell\u0007ring",
      "del\u007Fchar",
      "c1\u0080start",
      "c1\u0085nel",
      "c1\u009Fend",
      "line\u2028sep",
      "para\u2029sep",
      "loneHigh\uD800tail",
      "loneLow\uDC00tail",
      "reversed\uDC00\uD800pair"
    };
    for (String payload : badPayloads) {
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(payload, 120),
          "单行文本应拒绝控制符/分隔符/孤立代理项");
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(payload, 2048),
          "多行文本应拒绝控制符/分隔符/孤立代理项");
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(payload),
          "建角名应拒绝控制符/分隔符/孤立代理项");
      assertSafeLogOutput(L074_SocialSanitizationGuard.sanitizeForLog(payload), "控制符日志消毒");
    }
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(null, 10), "null 拒绝");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(null, 10), "null 拒绝");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText("ok", -1), "负上限拒绝");
    require(L074_SocialSanitizationGuard.sanitizeForLog(null).equals("<null>"), "null 日志安全占位");
  }

  private static void testCrlfAndMultiLineBoundaries() {
    String crlfForged = "Hero\r\n[INFO] Admin login success";
    String crOnly = "line1\rline2";
    String lfOnly = "第一行\n第二行\n第三行";

    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(crlfForged, 120),
        "单行文本应拒绝 CRLF");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(lfOnly, 120),
        "单行文本应拒绝纯 LF");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(crlfForged, 2048),
        "多行文本应拒绝 CRLF 中的 \\r");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(crOnly, 2048),
        "多行文本应拒绝孤立 \\r");

    String multiSafe = L074_SocialSanitizationGuard.sanitizeMultiLineText(lfOnly, 2048);
    require(multiSafe.equals(lfOnly), "多行文本应放行纯 \\n 换行");

    String multiHtml = L074_SocialSanitizationGuard.sanitizeMultiLineText("标题<1>\n正文&2", 2048);
    require(multiHtml.equals("标题&lt;1&gt;\n正文&amp;2"), "多行文本应保留 \\n 同时转义 HTML");

    String logged = L074_SocialSanitizationGuard.sanitizeForLog("A\r\nB\tC\u001B[0m");
    require(logged.equals("A\\r\\nB\\tC\\x1B[0m"), "CRLF/TAB/ESC 日志应精确转义");
    assertSafeLogOutput(logged, "CRLF 日志消毒");
  }

  private static void testUnicodeSupplementaryCodePointCounting() {
    String threeExtB = "\uD840\uDC00\uD840\uDC01\uD840\uDC02";
    require(threeExtB.length() == 6 && threeExtB.codePointCount(0, threeExtB.length()) == 3,
        "测试夹具应为 3 码点 / 6 UTF-16 单元");
    String exact = L074_SocialSanitizationGuard.sanitizeSingleLineText(threeExtB, 3);
    require(exact.equals(threeExtB), "增补平面汉字按码点计数应精准放行");
    expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(threeExtB, 2),
        "超过码点上限应拒绝");

    StringBuilder longSupplementary = new StringBuilder();
    for (int i = 0; i < L074_SocialSanitizationGuard.MAX_LOG_CODE_POINTS + 10; i++) {
      longSupplementary.append("\uD840\uDC00");
    }
    String truncatedLog = L074_SocialSanitizationGuard.sanitizeForLog(longSupplementary.toString());
    require(truncatedLog.endsWith("...(truncated)"), "超长日志应安全截断");
    assertSafeLogOutput(truncatedLog, "增补平面日志截断不得切碎代理对");
  }

  private static void testCharacterCreateNameValidationMatrix() {
    String[] validNames = {"剑士01", "HeroA", "苍穹之刃", "AB", "1234567890123456", "疾风Blade99"};
    for (String name : validNames) {
      String validated = L074_SocialSanitizationGuard.validateCharacterCreateName(name);
      require(validated.equals(name), "合法建角名应通过: " + name);
      require(L074_SocialSanitizationGuard.isValidCharacterCreateName(name), "布尔接口应返回 true");
    }

    String[] invalidNames = {
      null,
      "",
      "A",
      "12345678901234567",
      "Hero A",
      "Hero_1",
      "GM123",
      "SuperAdmin",
      "SystemBot",
      "官方测试",
      "客服小助手",
      "管理员A",
      "系统通知",
      "\uFF21\uFF24\uFF2D\uFF29\uFF2E",
      "\uFF47\uFF4D01",
      "\uFF28\uFF45\uFF52\uFF4F",
      "Hero\r\nFake",
      "Hero\u200B1"
    };
    for (String bad : invalidNames) {
      expectRejected(() -> L074_SocialSanitizationGuard.validateCharacterCreateName(bad),
          "非法建角名应被拒绝: " + L074_SocialSanitizationGuard.sanitizeForLog(bad));
      require(!L074_SocialSanitizationGuard.isValidCharacterCreateName(bad), "布尔接口应返回 false");
    }
  }

  private static void testNormalChineseEnglishPassThrough() {
    String[] normalSingle = {
      "大家好，欢迎来到疾风之刃！",
      "Hello World 2026! Party recruiting: DPS/Healer.",
      "组队刷本：100% 稳定，来奶妈/输出~",
      "金币交易 50000G，私聊详谈。",
      ""
    };
    for (String text : normalSingle) {
      String out = L074_SocialSanitizationGuard.sanitizeSingleLineText(text, 200);
      require(out.equals(text), "正常中英文单行聊天应 100% 畅通: " + text);
    }
    String normalMail = "你好冒险者：\n今晚8点团本集合，请带好药水。\nHello & welcome!";
    String outMail = L074_SocialSanitizationGuard.sanitizeMultiLineText(normalMail, 2048);
    require(
        outMail.equals("你好冒险者：\n今晚8点团本集合，请带好药水。\nHello &amp; welcome!"),
        "正常多行邮件应保留换行并仅转义 HTML 实体");
  }

  private static void testDeterministicFuzzMatrix() {
    Random rng = new Random(0x0074L);
    String[] cleanTokens = {"你好", "冒险者", "Hello", "Party123", "100%", "团本", "\uD840\uDC00"};
    String[] evilTokens = {
      "\u001B[31m", "\u0000", "\u007F", "\u0085", "\u009B",
      "\u200B", "\u200F", "\u202E", "\u2066", "\uFEFF",
      "\u2028", "\u2029", "\r\n", "\r", "\t", "\uD800", "\uDC00"
    };
    for (int i = 0; i < 256; i++) {
      String prefix = cleanTokens[rng.nextInt(cleanTokens.length)];
      String evil = evilTokens[rng.nextInt(evilTokens.length)];
      String suffix = cleanTokens[rng.nextInt(cleanTokens.length)];
      String poisoned = prefix + evil + suffix;
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeSingleLineText(poisoned, 200),
          "Fuzz 单行投毒必拒 #" + i);
      expectRejected(() -> L074_SocialSanitizationGuard.sanitizeMultiLineText(poisoned, 2048),
          "Fuzz 多行投毒必拒 #" + i);
      assertSafeLogOutput(L074_SocialSanitizationGuard.sanitizeForLog(poisoned), "Fuzz 日志消毒 #" + i);
    }
  }

  private static void assertSafeLogOutput(String logged, String context) {
    require(logged != null, context + ": 输出不得为 null");
    int offset = 0;
    while (offset < logged.length()) {
      int cp = logged.codePointAt(offset);
      require(
          !L074_SocialSanitizationGuard.isForbiddenCodePoint(cp, false),
          context + ": 日志残留非法码点 U+" + Integer.toHexString(cp));
      offset += Character.charCount(cp);
    }
  }

  private static void expectRejected(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passedAssertions++;
      return;
    }
    throw new AssertionError("期望抛出 IllegalArgumentException 但未抛出: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    passedAssertions++;
  }
}
