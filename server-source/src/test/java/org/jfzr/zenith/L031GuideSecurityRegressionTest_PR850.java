/* 【模块职责】L031 攻略标题安全回归测试：验证 8 类恶意标题强拒绝、合法标题兼容、历史库防穿透与聊天清洗。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时隔离 SQLite 库，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不修改线上数据库或原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增危险字符或协议拦截规则时在此补齐正反例回归。
 */
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.zenith.CommunityBuildGuideService;
import org.jfzr.feature.zenith.guides.CharacterBuildGuides;
import org.jfzr.feature.zenith.guides.GuideShareCode;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L031GuideSecurityRegressionTest_PR850 {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsIae(ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          msg + " must include non-blank reason");
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          "FAIL (" + msg + "): expected IllegalArgumentException, got " + other, other);
    }
    throw new AssertionError("FAIL (" + msg + "): expected IllegalArgumentException but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l031_guide_sec_");
    try {
      Path catalogPath = tempDir.resolve("catalog.sqlite");
      String sha = createMiniBuildCatalog(catalogPath);
      Path shelfPath = tempDir.resolve("shelf.sqlite");
      try (var catalog = new StockBuildCatalog(catalogPath, sha);
          var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
        verifyMaliciousTitlesRejected(svc);
        verifyLegitimateTitlesAccepted(svc);
      }
      verifyLegacyRowRejectedOnRead(catalogPath, sha, shelfPath);
      verifyChatLineSanitization();
      System.out.println("L031_GUIDE_SECURITY_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyMaliciousTitlesRejected(CommunityBuildGuideService svc)
      throws Exception {
    List<String> payloads = List.of(
        "<script>alert(1)</script>",
        "<img src=x onerror=alert(1)>",
        "<svg onload=alert(1)>",
        "<a href=\"asfunction:foo\">click</a>",
        "asfunction:evilCall",
        "JavaScript:alert(1)",
        "vbscript:msgbox(1)",
        "data:text/html,hi",
        "<font color=\"#ff0000\">red</font>",
        "Line\u2028Break",
        "Para\u2029Break",
        "A" + "\u0301".repeat(47),
        "a\u0301\u0301b\u0301\u0301c\u0301\u0301d\u0301\u0301e\u0301",
        "\u3164",
        "A\u3164B",
        "\u2800",
        "A\u2800B",
        "A\uFFA0B",
        "A\u00A0B",
        "A\u3000B",
        " Alpha Build ",
        "Alpha \"Quoted\"",
        "Alpha 'Single'",
        "Alpha & Beta",
        "A\uE000B",
        "A\u0378B");
    for (String bad : payloads) {
      String json = guideJson("WARRIOR", bad);
      checkThrowsIae(() -> svc.save("WARRIOR", json), "save rejected for title: " + bad);
      String code = GuideShareCode.encode(json);
      checkThrowsIae(() -> svc.importCode("WARRIOR", code), "importCode rejected: " + bad);
    }
    for (String surrogateTitle : List.of("Bad\uD800Title", "Bad\uDC00Title")) {
      String json = guideJson("WARRIOR", surrogateTitle);
      checkThrowsIae(() -> svc.save("WARRIOR", json), "save rejected for literal lone surrogate");
    }
    for (String escaped : List.of("Bad\\uD800Title", "Bad\\uDC00Title")) {
      String escapedJson = guideJson("WARRIOR", "PLACEHOLDER").replace("PLACEHOLDER", escaped);
      checkThrowsIae(() -> svc.save("WARRIOR", escapedJson), "save rejected for JSON " + escaped);
      String escapedCode = GuideShareCode.encode(escapedJson);
      checkThrowsIae(
          () -> svc.importCode("WARRIOR", escapedCode), "importCode rejected for JSON " + escaped);
    }
    System.out.println("[PASS] All malicious title payloads rejected on save & importCode");
  }

  private static void verifyLegitimateTitlesAccepted(CommunityBuildGuideService svc)
      throws Exception {
    check("stock".equals(svc.ensureReference("WARRIOR")), "stock reference card accepted");
    check(
        "原表三阶段参考".equals(svc.read("WARRIOR", "stock").title()),
        "stock reference title preserved");
    List<String> validTitles = List.of(
        "地面配装练习",
        "Alpha Build",
        "PvE-2026 技能配装 (V1.2)",
        "Cafe\u0301 Build");
    for (String title : validTitles) {
      String json = guideJson("WARRIOR", title);
      String id = svc.save("WARRIOR", json);
      String exported = svc.export("WARRIOR", id);
      String reimported = svc.importCode("WARRIOR", exported);
      check(id.equals(reimported), "roundtrip ID stable for title: " + title);
      var doc = svc.read("WARRIOR", id);
      check(title.equals(doc.title()), "title preserved verbatim: " + title);
      check(json.equals(doc.canonical()), "canonical JSON unchanged for title: " + title);
    }
    System.out.println("[PASS] Legitimate Chinese/English/numeric/accented titles accepted");
  }

  private static void verifyLegacyRowRejectedOnRead(
      Path catalogPath, String sha, Path shelfPath) throws Exception {
    String legacyJson = guideJson("WARRIOR", "<script>alert(1)</script>");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + shelfPath.toAbsolutePath());
        var ps =
            conn.prepareStatement(
                "INSERT INTO p18_community_builds(role,id,title,card,created) VALUES(?,?,?,?,1)")) {
      ps.setString(1, "WARRIOR");
      ps.setString(2, "legacy_xss");
      ps.setString(3, "<script>alert(1)</script>");
      ps.setString(4, legacyJson);
      ps.executeUpdate();
    }
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      checkThrowsIae(
          () -> svc.read("WARRIOR", "legacy_xss"),
          "legacy malicious DB record must be rejected on read");
    }
    System.out.println("[PASS] Legacy malicious DB record rejected on read");
  }

  private static void verifyChatLineSanitization() {
    String dirty = "A\u0007\n\u200B\u202E\u2028\u2029\uD800<script>alert(1)</script>";
    String clean = CharacterBuildGuides.chatLine(dirty);
    check(
        "A &lt;script&gt;alert(1)&lt;/script&gt;".equals(clean),
        "chatLine must strip control/format/LS/PS/surrogate and escape < >: got " + clean);
    check(
        "WARRIOR · 地面配装练习".equals(CharacterBuildGuides.chatLine("WARRIOR · 地面配装练习")),
        "chatLine must preserve normal Chinese/English output");
    String longText = "a".repeat(130);
    String truncated = CharacterBuildGuides.chatLine(longText);
    check(
        truncated.codePointCount(0, truncated.length()) == 115 && truncated.endsWith("…"),
        "chatLine must preserve 115 code point truncation");
    System.out.println("[PASS] CharacterBuildGuides.chatLine defense-in-depth verified");
  }

  private static String createMiniBuildCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute("INSERT INTO skill VALUES('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('DoubleSlash','s1','WARRIOR')");
      st.execute("CREATE TABLE prerequisite(id TEXT,src TEXT,prior TEXT,rank INTEGER)");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Default_Equip_SWORD','WEAPON','SWORD',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
      st.execute(
          "INSERT INTO preset VALUES('WARRIOR','" + guideJson("WARRIOR", "原表三阶段参考") + "')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String guideJson(String role, String title) {
    List<Object> stages = List.of(
        List.of(15, List.of(List.of("DoubleSlash", 1)), List.of("Default_Equip_SWORD"), List.of(), List.of()),
        List.of(50, List.of(List.of("DoubleSlash", 2)), List.of("Default_Equip_SWORD"), List.of(), List.of()),
        List.of(70, List.of(List.of("DoubleSlash", 3)), List.of("Default_Equip_SWORD"), List.of(), List.of()));
    return AdminSupport.json(List.of(1, role, title, stages));
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
