// 【模块职责】验证 GuideShareCode 规范 Base64url 编解码安全边界与 BuildGuideConsole 命令入口契约。
// 【上下游】覆盖空输入、非规范填充/尾位篡改、解压炸弹、预设字典、截断/尾字节走私、非法 UTF-8 及前导空白命令。
// 【不变量】单进程隔离临时 SQLite 目录，不触碰线上数据库或原版资产，所有非法输入统一抛 IllegalArgumentException。
// 【修改指南】编译后运行 org.jfzr.zenith.L031GuideSecurityRegressionTest 验证。
package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import org.jfzr.feature.zenith.CommunityBuildGuideService;
import org.jfzr.feature.zenith.guides.BuildGuideConsole;
import org.jfzr.feature.zenith.guides.GuideShareCode;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L031GuideSecurityRegressionTest_PR844 {
  private static final String B64URL =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static IllegalArgumentException expectIllegalArgument(
      ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return expected;
    } catch (Throwable other) {
      throw new AssertionError(
          "FAIL (" + msg + "): expected IllegalArgumentException, got " + other, other);
    }
    throw new AssertionError("FAIL (" + msg + "): expected IllegalArgumentException but succeeded");
  }

  public static void main(String[] args) throws Exception {
    verifyValidRoundTrips();
    verifyNullHeaderAndBounds();
    verifyCanonicalBase64Validation();
    verifyCompressionAndUtf8Attacks();
    verifyBuildGuideConsoleBoundaries();
    System.out.println("L031_GUIDE_SECURITY_REGRESSION_PASSED");
  }

  private static void verifyValidRoundTrips() throws Exception {
    boolean sawMod0 = false;
    boolean sawMod2 = false;
    boolean sawMod3 = false;
    for (int i = 0; i < 32; i++) {
      String sample = guideJson("WARRIOR", "常规攻略#" + i + "-".repeat(i));
      String code = GuideShareCode.encode(sample);
      check(code.startsWith("KRB1-"), "encoded share code must start with KRB1-");
      String payload = code.substring(5);
      check(!payload.contains("="), "encoded share code must not contain padding");
      check(GuideShareCode.decode(code).equals(sample), "valid share code must roundtrip");
      int mod = payload.length() % 4;
      if (mod == 0) {
        sawMod0 = true;
      } else if (mod == 2) {
        sawMod2 = true;
      } else if (mod == 3) {
        sawMod3 = true;
      }
    }
    check(sawMod0 && sawMod2 && sawMod3, "roundtrip samples must cover len%4 in {0,2,3}");
  }

  private static void verifyNullHeaderAndBounds() throws Exception {
    IllegalArgumentException nullEncode =
        expectIllegalArgument(() -> GuideShareCode.encode(null), "encode(null)");
    check("guide input required".equals(nullEncode.getMessage()), "encode(null) message");

    expectIllegalArgument(() -> GuideShareCode.decode(null), "decode(null)");
    expectIllegalArgument(() -> GuideShareCode.decode(""), "decode empty");
    expectIllegalArgument(() -> GuideShareCode.decode("KRB1-"), "decode empty payload");
    expectIllegalArgument(() -> GuideShareCode.decode("KRB1-A"), "decode len%4==1 (1)");
    expectIllegalArgument(() -> GuideShareCode.decode("KRB1-AAAAA"), "decode len%4==1 (5)");

    String valid = GuideShareCode.encode(guideJson("WARRIOR", "Header Test"));
    expectIllegalArgument(
        () -> GuideShareCode.decode("KRB2-" + valid.substring(5)), "wrong magic/version KRB2-");
    expectIllegalArgument(
        () -> GuideShareCode.decode("KRB1-" + "A".repeat(23996)), "overlong code (>24000)");
  }

  private static void verifyCanonicalBase64Validation() throws Exception {
    String mod2Code = findPayloadWithMod(2);
    String mod3Code = findPayloadWithMod(3);

    // Padded Base64url must be rejected
    expectIllegalArgument(
        () -> GuideShareCode.decode(mod2Code + "=="), "Base64url with == padding");
    expectIllegalArgument(
        () -> GuideShareCode.decode(mod3Code + "="), "Base64url with = padding");

    // Whitespace and standard Base64 chars must be rejected
    expectIllegalArgument(
        () -> GuideShareCode.decode(mod2Code + " "), "trailing whitespace in payload");
    expectIllegalArgument(
        () -> GuideShareCode.decode("KRB1- " + mod2Code.substring(5)), "leading whitespace");
    expectIllegalArgument(
        () -> GuideShareCode.decode("KRB1-AB+C"), "non-url-safe '+' character");
    expectIllegalArgument(
        () -> GuideShareCode.decode("KRB1-AB/C"), "non-url-safe '/' character");

    // Non-zero unused trailing bits in final character must be rejected
    assertTrailingBitTamperRejected(mod2Code, "len%4==2 trailing bit tamper");
    assertTrailingBitTamperRejected(mod3Code, "len%4==3 trailing bit tamper");
  }

  private static void assertTrailingBitTamperRejected(String validCode, String label) {
    String payload = validCode.substring(5);
    int lastIdx = B64URL.indexOf(payload.charAt(payload.length() - 1));
    check(lastIdx >= 0, "valid base64url char");
    char mutatedChar = B64URL.charAt(lastIdx ^ 1);
    String mutatedPayload = payload.substring(0, payload.length() - 1) + mutatedChar;
    // Standard JDK decoder would accept the mutated payload; GuideShareCode must reject it
    byte[] rawDecoded = Base64.getUrlDecoder().decode(mutatedPayload);
    check(rawDecoded.length > 0, "mutated payload decodes in lenient JDK decoder");
    expectIllegalArgument(() -> GuideShareCode.decode("KRB1-" + mutatedPayload), label);
  }

  private static void verifyCompressionAndUtf8Attacks() throws Exception {
    // 1 MiB zero-byte decompression bomb
    byte[] oneMiB = new byte[1024 * 1024];
    String bombCode = wrapRawZlib(zlibCompress(oneMiB));
    check(bombCode.length() <= 24000, "1 MiB zero bomb fits under 24000 char input limit");
    expectIllegalArgument(() -> GuideShareCode.decode(bombCode), "1 MiB zero decompression bomb");

    // FDICT=1 preset dictionary zlib header: CMF=0x78, FLG=0xBB (bit 5 set, (0x78*256+0xBB)%31==0)
    byte[] fdictStream = new byte[] {0x78, (byte) 0xBB, 0x00, 0x00, 0x00, 0x01, 0x03, 0x00};
    expectIllegalArgument(
        () -> GuideShareCode.decode(wrapRawZlib(fdictStream)), "FDICT=1 preset dictionary");

    // Truncated zlib stream
    byte[] validCompressed = zlibCompress(guideJson("WARRIOR", "Truncate").getBytes(StandardCharsets.UTF_8));
    byte[] truncated = Arrays.copyOf(validCompressed, validCompressed.length - 4);
    expectIllegalArgument(
        () -> GuideShareCode.decode(wrapRawZlib(truncated)), "truncated zlib stream");

    // Trailing byte smuggling after valid zlib stream
    byte[] smuggled = Arrays.copyOf(validCompressed, validCompressed.length + 2);
    smuggled[validCompressed.length] = 0x41;
    smuggled[validCompressed.length + 1] = 0x42;
    expectIllegalArgument(
        () -> GuideShareCode.decode(wrapRawZlib(smuggled)), "trailing byte smuggling");

    // Valid zlib stream containing invalid UTF-8 bytes must throw IllegalArgumentException
    byte[] invalidUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xC3, 0x28};
    IllegalArgumentException utf8Err =
        expectIllegalArgument(
            () -> GuideShareCode.decode(wrapRawZlib(zlibCompress(invalidUtf8))),
            "valid zlib with invalid UTF-8");
    check("invalid guide UTF-8".equals(utf8Err.getMessage()), "UTF-8 error message");
  }

  private static void verifyBuildGuideConsoleBoundaries() throws Exception {
    Path tempDir = Files.createTempDirectory("l031_guide_sec_");
    try {
      Path catalogPath = tempDir.resolve("catalog.sqlite");
      String sha = createMiniBuildCatalog(catalogPath);
      Path shelfPath = tempDir.resolve("shelf.sqlite");
      try (var catalog = new StockBuildCatalog(catalogPath, sha);
          var shelf = new CommunityBuildGuideService(catalog, shelfPath)) {
        var console = new BuildGuideConsole(shelf, "WARRIOR");

        IllegalArgumentException nullCmd =
            expectIllegalArgument(() -> console.command(null), "BuildGuideConsole.command(null)");
        check("command too long".equals(nullCmd.getMessage()), "null command error message");

        IllegalArgumentException leadingCoach =
            expectIllegalArgument(
                () -> console.command("   /coach DoubleSlash 1 70 70 1000 0.2 1.5 15 500 8"),
                "leading whitespace /coach routes to coach branch");
        check(
            "supply verified ordinary formula resources for /coach"
                .equals(leadingCoach.getMessage()),
            "leading whitespace /coach must not be misrouted to /build");

        Object listResult = console.command("   /build list  ");
        check(listResult instanceof List<?> list && list.size() == 1, "trimmed /build list works");

        byte[] badUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE};
        String badUtf8Code = wrapRawZlib(zlibCompress(badUtf8));
        expectIllegalArgument(
            () -> console.command("/build import " + badUtf8Code),
            "/build import invalid UTF-8 throws IllegalArgumentException");
      }
    } finally {
      deleteTree(tempDir);
    }
  }

  private static String findPayloadWithMod(int targetMod) throws IOException {
    for (int i = 0; i < 64; i++) {
      String code = GuideShareCode.encode(guideJson("WARRIOR", "Mod-" + targetMod + "-" + "x".repeat(i)));
      if (code.substring(5).length() % 4 == targetMod) {
        return code;
      }
    }
    throw new AssertionError("Could not find sample payload with len % 4 == " + targetMod);
  }

  private static byte[] zlibCompress(byte[] data) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var deflater = new DeflaterOutputStream(out)) {
      deflater.write(data);
    }
    return out.toByteArray();
  }

  private static String wrapRawZlib(byte[] compressed) {
    return "KRB1-" + Base64.getUrlEncoder().withoutPadding().encodeToString(compressed);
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
      st.execute(
          "CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Default_Equip_SWORD','WEAPON','SWORD',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
      st.execute(
          "INSERT INTO preset VALUES('WARRIOR','"
              + guideJson("WARRIOR", "Stock Reference")
              + "')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String guideJson(String role, String title) {
    return "[1,\""
        + role
        + "\",\""
        + title
        + "\",["
        + "[15,[[\"DoubleSlash\",1]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[50,[[\"DoubleSlash\",2]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[70,[[\"DoubleSlash\",3]],[\"Default_Equip_SWORD\"],[],[]]"
        + "]]";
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
