/* 【模块职责】验证 SdbScalarOverrides 浮点位模式解码、字面量解析、导入归一化与 ResultSet 读取的有限值校验。
 * 【上游入口与下游输出】独立 main 入口直接调用 SdbScalarOverrides 与 SdbImporter，仅读写临时 SQLite 库与合成 XML。
 * 【线程模型与不变量】单线程离线回归；所有 NaN/±Infinity 输入必须快速失败，导入失败回滚后连接租约归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增浮点标量覆盖字段时同步补充非有限拦截与合法边界回归用例。
 */
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import org.jfzr.data.Database;

public final class SdbScalarOverridesValidationRegression {
  private static final int[] NON_FINITE_BITS = {
    0x7FC00000, // qNaN
    0x7F800001, // sNaN
    0xFFC00000, // negative NaN
    0x7F800000, // +Infinity
    0xFF800000 // -Infinity
  };

  private static final String[] NON_FINITE_LITERALS = {
    "NaNf", "Infinityf", "-Infinityf", "1e999f", "1e999.0", "1e999", "-1e999f", "-1e999.0",
    "-1e999", "NaN", "Infinity", "-Infinity"
  };

  private SdbScalarOverridesValidationRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("sdb-scalar-finite-");
    verifyNonFiniteBitPatternsRejected();
    verifyNonFiniteLiteralsRejected(workspace.resolve("nonfinite-read.db"));
    verifyEndToEndImportRollback(workspace);
    verifyValidBoundaryValues();
    System.out.println("PASS SdbScalarOverridesValidationRegression");
  }

  private static void verifyNonFiniteBitPatternsRejected() {
    for (int bits : NON_FINITE_BITS) {
      String signedText = Integer.toString(bits);
      String unsignedText = Long.toUnsignedString(Integer.toUnsignedLong(bits));
      String hex = "0x" + Integer.toHexString(bits);

      expectIllegalArgument(() -> SdbScalarOverrides.intBitsToF32(bits), "intBitsToF32 " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeF32FromIntBits(signedText),
          "decodeF32FromIntBits signed " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeF32FromIntBits(unsignedText),
          "decodeF32FromIntBits unsigned " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeSkillOverrideExtra0(bits),
          "decodeSkillOverrideExtra0(int) " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeSkillOverrideExtra0(signedText),
          "decodeSkillOverrideExtra0(String) " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeBloodDeltaValue(bits),
          "decodeBloodDeltaValue(int) " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.decodeBloodDeltaValue(signedText),
          "decodeBloodDeltaValue(String) " + hex);
      expectIllegalArgument(
          () -> SdbImporter.decodeSkillOverrideExtra0(bits),
          "SdbImporter.decodeSkillOverrideExtra0 " + hex);
      expectIllegalArgument(
          () -> SdbImporter.decodeBloodDeltaValue(bits),
          "SdbImporter.decodeBloodDeltaValue " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.normalizeImportedValue("OverrideSkillInfo", "Extra0", signedText),
          "normalizeImportedValue Extra0 signed " + hex);
      expectIllegalArgument(
          () -> SdbScalarOverrides.normalizeImportedValue("OverrideSkillInfo", "Extra0", unsignedText),
          "normalizeImportedValue Extra0 unsigned " + hex);
      expectIllegalArgument(
          () ->
              SdbScalarOverrides.normalizeImportedValue(
                  "SkillBounsEffectInfo", "BloodDeltaValue", signedText),
          "normalizeImportedValue BloodDeltaValue signed " + hex);
      expectIllegalArgument(
          () ->
              SdbScalarOverrides.normalizeImportedValue(
                  "SkillBounsEffectInfo", "BloodDeltaValue", unsignedText),
          "normalizeImportedValue BloodDeltaValue unsigned " + hex);
    }
  }

  private static void verifyNonFiniteLiteralsRejected(Path dbPath) throws Exception {
    for (String literal : NON_FINITE_LITERALS) {
      expectIllegalArgument(
          () -> SdbScalarOverrides.normalizeImportedValue("OverrideSkillInfo", "Extra0", literal),
          "normalizeImportedValue Extra0 literal " + literal);
      expectIllegalArgument(
          () ->
              SdbScalarOverrides.normalizeImportedValue(
                  "SkillBounsEffectInfo", "BloodDeltaValue", literal),
          "normalizeImportedValue BloodDeltaValue literal " + literal);
    }

    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE scalar_probe (Extra0 TEXT, BloodDeltaValue TEXT)");
        try (var insert = conn.prepareStatement("INSERT INTO scalar_probe VALUES (?, ?)")) {
          for (String literal : NON_FINITE_LITERALS) {
            insert.setString(1, literal);
            insert.setString(2, literal);
            insert.addBatch();
          }
          insert.executeBatch();
        }
      }

      try (Connection conn = db.open();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT Extra0, BloodDeltaValue FROM scalar_probe")) {
        int rowsChecked = 0;
        while (rs.next()) {
          String raw = rs.getString(1);
          expectIllegalArgument(
              () -> {
                try {
                  SdbScalarOverrides.readSkillOverrideExtra0(rs, "Extra0");
                } catch (Exception e) {
                  rethrowUnchecked(e);
                }
              },
              "readSkillOverrideExtra0 " + raw);
          expectIllegalArgument(
              () -> {
                try {
                  SdbScalarOverrides.readBloodDeltaValue(rs, "BloodDeltaValue");
                } catch (Exception e) {
                  rethrowUnchecked(e);
                }
              },
              "readBloodDeltaValue " + raw);
          rowsChecked++;
        }
        require(
            rowsChecked == NON_FINITE_LITERALS.length,
            "expected all non-finite rows checked, got " + rowsChecked);
      }
      requireZeroLeases(db, "non-finite ResultSet read");
    }
  }

  private static void verifyEndToEndImportRollback(Path workspace) throws Exception {
    verifySingleXmlRollback(
        workspace.resolve("extra0-nan"),
        "OverrideSkillInfo",
        "<root><item type=\"Apple::Sdb::OverrideSkillInfo\">"
            + "<Extra0 type=\"int\" value=\"2143289344\"/>"
            + "</item></root>");
    verifySingleXmlRollback(
        workspace.resolve("blood-inf"),
        "SkillBounsEffectInfo",
        "<root><item type=\"Apple::Sdb::SkillBounsEffectInfo\">"
            + "<BloodDeltaValue type=\"int\" value=\"2139095040\"/>"
            + "</item></root>");
  }

  private static void verifySingleXmlRollback(Path dir, String tableName, String xml)
      throws Exception {
    Path srcDir = Files.createDirectories(dir.resolve("xml"));
    Files.writeString(srcDir.resolve("bad.xml"), xml);
    Path dbPath = dir.resolve("import.db");

    try (var db = new Database(dbPath.toString())) {
      IllegalStateException caught = null;
      try {
        new SdbImporter(db).importAll(srcDir);
      } catch (IllegalStateException expected) {
        caught = expected;
      }
      require(caught != null, "expected SdbImporter.importAll to fail for " + tableName);
      require(
          caught.getCause() instanceof IllegalArgumentException,
          "expected IllegalArgumentException cause for " + tableName + ", got: " + caught.getCause());
      require(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='"
                      + tableName
                      + "'")
              == 0,
          "rolled-back table leaked into DB: " + tableName);
      require(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='sdb_source_import_state'")
              == 0,
          "rolled-back import state table leaked into DB for " + tableName);
      requireZeroLeases(db, "SdbImporter rollback " + tableName);
    }
  }

  private static void verifyValidBoundaryValues() {
    requireFloatBits(SdbScalarOverrides.decodeSkillOverrideExtra0(1166518272), 4341.0f, "Extra0 4341");
    requireFloatBits(SdbScalarOverrides.decodeBloodDeltaValue(1058642330), 0.6f, "BloodDelta 0.6");
    requireFloatBits(SdbScalarOverrides.intBitsToF32(0), 0.0f, "intBitsToF32 0");
    requireFloatBits(SdbScalarOverrides.intBitsToF32(0x80000000), -0.0f, "intBitsToF32 -0.0f");
    requireFloatBits(
        SdbScalarOverrides.intBitsToF32(Float.floatToRawIntBits(Float.MAX_VALUE)),
        Float.MAX_VALUE,
        "intBitsToF32 Float.MAX_VALUE");
    requireFloatBits(
        SdbScalarOverrides.intBitsToF32(Float.floatToRawIntBits(-Float.MAX_VALUE)),
        -Float.MAX_VALUE,
        "intBitsToF32 -Float.MAX_VALUE");
    requireFloatBits(
        SdbScalarOverrides.intBitsToF32(Float.floatToRawIntBits(Float.MIN_VALUE)),
        Float.MIN_VALUE,
        "intBitsToF32 Float.MIN_VALUE");

    require(
        "10.0"
            .equals(
                SdbScalarOverrides.normalizeImportedValue(
                    "SkillBounsEffectInfo", "BloodDeltaValue", "10")),
        "small XML int 10 should normalize to 10.0");
    require(
        "-0.0"
            .equals(
                SdbScalarOverrides.normalizeImportedValue(
                    "OverrideSkillInfo", "Extra0", Integer.toString(0x80000000))),
        "Extra0 0x80000000 should normalize to -0.0");
    require(
        SdbScalarOverrides.decodeProjectileStatusHashKey(0x7FC00000) == 0x7FC00000L,
        "u32 hash key must remain unaffected by f32 finite guard");
    require(
        SdbScalarOverrides.decodeSkillOverrideExtra1(0x7FC00000) == 0x7FC00000,
        "Extra1 i32 must remain unaffected");
    require(
        SdbScalarOverrides.decodeSkillOverrideExtra2(0x7F800000) == 0x7F800000,
        "Extra2 i32 must remain unaffected");
    verifyNegativeSmallIntValues();
    verifyScientificNotationValues();
  }

  private static void verifyNegativeSmallIntValues() {
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", "-1", "-1.0");
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", "-100", "-100.0");
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", "-1000000", "-1000000.0");
    expectIllegalArgument(
        () ->
            SdbScalarOverrides.normalizeImportedValue(
                "SkillBounsEffectInfo", "BloodDeltaValue", "-1000001"),
        "BloodDeltaValue 超出负小整数下界 -1000001 应按 NaN 拒绝");
    expectIllegalArgument(
        () -> SdbScalarOverrides.normalizeImportedValue("OverrideSkillInfo", "Extra0", "-1"),
        "Extra0 未启用小整数分支，-1 应按 NaN 拒绝");

    String negPointSixBits = Integer.toString(Float.floatToRawIntBits(-0.6f));
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", negPointSixBits, "-0.6");
  }

  private static void verifyScientificNotationValues() {
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", "1e-3", "0.001");
    requireNormalized("SkillBounsEffectInfo", "BloodDeltaValue", "5E2", "500.0");
    requireNormalized("OverrideSkillInfo", "Extra0", "1e-3", "0.001");
    requireNormalized("OverrideSkillInfo", "Extra0", "5E2", "500.0");
    requireNormalized("OverrideSkillInfo", "Extra0", "1e-3f", "0.001");

    for (String bad : new String[] {"1e999", "-1e999", "1e", "e5"}) {
      expectIllegalArgument(
          () -> SdbScalarOverrides.normalizeImportedValue("OverrideSkillInfo", "Extra0", bad),
          "Extra0 非法或溢出科学计数法 " + bad);
      expectIllegalArgument(
          () ->
              SdbScalarOverrides.normalizeImportedValue(
                  "SkillBounsEffectInfo", "BloodDeltaValue", bad),
          "BloodDeltaValue 非法或溢出科学计数法 " + bad);
    }
  }

  private static void requireNormalized(
      String table, String column, String rawValue, String expected) {
    String actual = SdbScalarOverrides.normalizeImportedValue(table, column, rawValue);
    require(
        expected.equals(actual),
        table + "." + column + " 输入 " + rawValue + " 期望归一化为 " + expected + "，实际为 " + actual);
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void rethrowUnchecked(Exception e) {
    if (e instanceof RuntimeException runtime) {
      throw runtime;
    }
    throw new AssertionError("Unexpected checked exception: " + e, e);
  }

  private static void requireFloatBits(float actual, float expected, String label) {
    require(
        Float.floatToRawIntBits(actual) == Float.floatToRawIntBits(expected),
        label + ": expected " + expected + " but got " + actual);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void requireZeroLeases(Database db, String phase) {
    int[] counts = db.openLeaseCounts();
    require(
        counts[0] == 0 && counts[1] == 0 && counts[2] == 0,
        "non-zero database leases after " + phase + ": " + Arrays.toString(counts));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
