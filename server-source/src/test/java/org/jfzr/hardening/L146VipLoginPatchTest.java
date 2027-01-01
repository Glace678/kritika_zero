// 【模块职责】回归验证 VipLoginPatch 动态东八区到期时间、库内到期解析回退、全六档位映射及二进制帧改写。
// 【上游入口与下游输出】直接调用 VipLoginPatch 公开/包内方法，隔离临时 SQLite 库验证 FeatureDb.Vip 读取。
// 【线程模型与不变量】临时切换 JVM 默认时区后在 finally 中严格恢复；不触碰真实存档，断言失败即抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 VIP 档位表、到期格式或帧结构后，须同步更新本用例并重新运行。

package org.jfzr.hardening;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.TimeZone;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.VipLoginPatch;

public final class L146VipLoginPatchTest {
  private static final int TAG = 378705198;
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter ISO_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
  private static final String HARDCODED_EXPIRED = "2026-11-01T00:00:00";

  public static void main(String[] args) throws Exception {
    verifyBoostExpireAcrossTimezones();
    verifyResolveBoostExpireAndDbFallback();
    verifyStepNameAllSixTiers();
    verifyPatchBinaryFrameAndRemovedOverload();
    System.out.println("L146VipLoginPatchTest PASS");
  }

  private static void verifyBoostExpireAcrossTimezones() {
    TimeZone original = TimeZone.getDefault();
    try {
      for (String tzId : new String[] {"UTC", "America/Los_Angeles"}) {
        TimeZone.setDefault(TimeZone.getTimeZone(tzId));
        LocalDateTime shanghaiNow = ZonedDateTime.now(SHANGHAI).toLocalDateTime();
        String expire = VipLoginPatch.boostExpire();
        require(expire != null && !expire.isBlank(), tzId + " boostExpire must not be blank");
        require(
            !HARDCODED_EXPIRED.equals(expire),
            tzId + " boostExpire must not return hardcoded expired date");
        LocalDateTime parsed = LocalDateTime.parse(expire, ISO_SEC);
        require(
            expire.equals(parsed.format(ISO_SEC)),
            tzId + " boostExpire must match yyyy-MM-dd'T'HH:mm:ss, got " + expire);
        require(
            parsed.isAfter(shanghaiNow),
            tzId + " boostExpire " + parsed + " must be strictly after Asia/Shanghai " + shanghaiNow);
      }
    } finally {
      TimeZone.setDefault(original);
    }
  }

  private static void verifyResolveBoostExpireAndDbFallback() throws Exception {
    Method resolve =
        VipLoginPatch.class.getDeclaredMethod("resolveBoostExpire", String.class);
    resolve.setAccessible(true);

    require(
        "2028-05-01T12:30:45".equals(resolve.invoke(null, "2028-05-01 12:30:45")),
        "space-separated membershipExpire should normalize to ISO_SEC");
    require(
        "2028-06-15T08:00:00".equals(resolve.invoke(null, "2028-06-15T08:00:00")),
        "ISO membershipExpire should preserve value");
    require(
        "2028-07-20T09:15:00".equals(resolve.invoke(null, "2028-07-20 09:15")),
        "minute-precision membershipExpire should normalize seconds to :00");
    require(
        "2028-08-01T00:00:00".equals(resolve.invoke(null, "2028-08-01")),
        "date-only membershipExpire should normalize to start of day");

    for (String bad : new String[] {null, "", "   ", "not-a-timestamp", "2028-99-99T00:00:00"}) {
      String fallback = (String) resolve.invoke(null, bad);
      assertValidFutureShanghaiExpire(fallback, "resolveBoostExpire(" + bad + ")");
    }

    Path tempDir = Files.createTempDirectory("l146-vip-login-patch-");
    try (Database db = new Database(tempDir.resolve("vip.db").toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      FeatureDb featureDb = new FeatureDb(db);
      Method dbBoostExpire =
          VipLoginPatch.class.getDeclaredMethod("boostExpire", FeatureDb.class, FeatureDb.Vip.class);
      dbBoostExpire.setAccessible(true);

      FeatureDb.Vip validVip = new FeatureDb.Vip(1L, 1200L, 4, "", "2029-01-02 03:04:05");
      String fromDb = (String) dbBoostExpire.invoke(null, featureDb, validVip);
      require(
          "2029-01-02T03:04:05".equals(fromDb),
          "boostExpire(featureDb, vip) should prefer valid membershipExpire, got " + fromDb);

      FeatureDb.Vip blankVip = new FeatureDb.Vip(1L, 1200L, 4, "", "   ");
      String blankFallback = (String) dbBoostExpire.invoke(null, featureDb, blankVip);
      assertValidFutureShanghaiExpire(blankFallback, "boostExpire(featureDb, blankVip)");

      FeatureDb.Vip malformedVip = new FeatureDb.Vip(1L, 1200L, 4, "", "corrupt-date");
      String malformedFallback = (String) dbBoostExpire.invoke(null, featureDb, malformedVip);
      assertValidFutureShanghaiExpire(malformedFallback, "boostExpire(featureDb, malformedVip)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyStepNameAllSixTiers() {
    String[] expected = {
      "BRONZE", "BRONZE", "SILVER", "GOLD", "DIAMOND", "MASTER", "BARON", "BARON"
    };
    for (int i = 0; i < expected.length; i++) {
      String actual = VipLoginPatch.stepName(i);
      require(
          expected[i].equals(actual),
          "stepName(" + i + ") expected " + expected[i] + ", got " + actual);
    }
  }

  private static void verifyPatchBinaryFrameAndRemovedOverload() {
    byte[] prefix = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55};
    byte[] suffix = new byte[] {0x7A, 0x7B, 0x7C, 0x7D, 0x7E, 0x7F};
    byte[] frame =
        buildFrame(prefix, 10L, 5L, "2026-01-01T00:00:00", "2026-01-01T00:00:00", "BRONZE", suffix);

    byte[] patched5 =
        VipLoginPatch.patch(frame, 600L, 100L, "GOLD", "2027-01-01T09:00:00");
    require(patched5 != null, "5-arg patch must succeed on valid TAG frame");
    assertPatchedFrame(
        patched5, prefix, 600L, 100L, "2026-01-01T00:00:00", "2027-01-01T09:00:00", "GOLD", suffix);

    byte[] patched6 =
        VipLoginPatch.patch(
            frame, 2200L, 0L, "BARON", "2027-01-01T09:30:00", "2027-02-01T09:30:00");
    require(patched6 != null, "6-arg patch must succeed on valid TAG frame");
    assertPatchedFrame(
        patched6,
        prefix,
        2200L,
        0L,
        "2027-02-01T09:30:00",
        "2027-01-01T09:30:00",
        "BARON",
        suffix);

    byte[] noTag = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
    require(
        VipLoginPatch.patch(noTag, 1L, 0L, "BRONZE", "2027-01-01T00:00:00") == null,
        "frame without TAG must return null");

    for (Method m : VipLoginPatch.class.getDeclaredMethods()) {
      if ("patch".equals(m.getName())) {
        require(
            m.getParameterCount() == 5 || m.getParameterCount() == 6,
            "unexpected patch overload arity: " + m.getParameterCount());
      }
    }
  }

  private static void assertValidFutureShanghaiExpire(String value, String label) {
    LocalDateTime shanghaiNow = ZonedDateTime.now(SHANGHAI).toLocalDateTime();
    require(value != null && !value.isBlank(), label + " must not be blank");
    require(!HARDCODED_EXPIRED.equals(value), label + " must not return hardcoded expired date");
    LocalDateTime parsed = LocalDateTime.parse(value, ISO_SEC);
    require(
        parsed.isAfter(shanghaiNow),
        label + " expected future Asia/Shanghai timestamp, got " + value);
  }

  private static byte[] buildFrame(
      byte[] prefix,
      long point,
      long oldPoint,
      String expire,
      String now,
      String step,
      byte[] suffix) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(prefix, 0, prefix.length);
    writeU32(out, TAG);
    writeU32(out, point);
    writeU32(out, oldPoint);
    writeWstr(out, expire);
    writeWstr(out, now);
    writeWstr(out, step);
    out.write(suffix, 0, suffix.length);
    return out.toByteArray();
  }

  private static void assertPatchedFrame(
      byte[] actual,
      byte[] expectedPrefix,
      long expectedPoint,
      long expectedOldPoint,
      String expectedExpire,
      String expectedNow,
      String expectedStep,
      byte[] expectedSuffix) {
    int pos = expectedPrefix.length;
    require(
        Arrays.equals(Arrays.copyOfRange(actual, 0, pos), expectedPrefix),
        "prefix bytes must be preserved");
    require(readU32(actual, pos) == TAG, "TAG must be preserved");
    pos += 4;
    require(readU32(actual, pos) == expectedPoint, "point mismatch");
    pos += 4;
    require(readU32(actual, pos) == expectedOldPoint, "oldPoint mismatch");
    pos += 4;

    String[] strings = new String[3];
    for (int i = 0; i < 3; i++) {
      int len = (actual[pos] & 0xFF) | ((actual[pos + 1] & 0xFF) << 8);
      strings[i] =
          new String(actual, pos + 2, len * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
      pos += 2 + len * 2;
    }
    require(expectedExpire.equals(strings[0]), "expire mismatch: " + strings[0]);
    require(expectedNow.equals(strings[1]), "now mismatch: " + strings[1]);
    require(expectedStep.equals(strings[2]), "step mismatch: " + strings[2]);
    require(
        Arrays.equals(Arrays.copyOfRange(actual, pos, actual.length), expectedSuffix),
        "suffix bytes must be preserved");
  }

  private static long readU32(byte[] data, int offset) {
    return (data[offset] & 0xFFL)
        | ((data[offset + 1] & 0xFFL) << 8)
        | ((data[offset + 2] & 0xFFL) << 16)
        | ((data[offset + 3] & 0xFFL) << 24);
  }

  private static void writeU32(ByteArrayOutputStream out, long value) {
    out.write((int) (value & 0xFFL));
    out.write((int) ((value >>> 8) & 0xFFL));
    out.write((int) ((value >>> 16) & 0xFFL));
    out.write((int) ((value >>> 24) & 0xFFL));
  }

  private static void writeWstr(ByteArrayOutputStream out, String text) {
    int len = text.length() + 1;
    out.write(len & 0xFF);
    out.write((len >>> 8) & 0xFF);
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      out.write(c & 0xFF);
      out.write((c >>> 8) & 0xFF);
    }
    out.write(0);
    out.write(0);
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
