// 【模块职责】验证 CoopCorrectionPreview 正常预览输出、sourceRatio 精度及全部非法参数/路径均收口为 IllegalArgumentException。
// 【上游入口与下游输出】独立回归测试 main 构造临时最小 XML 夹具，调用 CoopCorrectionPreview.run 并断言输出与异常。
// 【线程模型与不变量】单线程离线执行，所有夹具均在临时目录创建并在 finally 中清理，不接触真实资源库或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整参数或路径校验规则时同步运行 build.py 与本类 main，确认正反例全绿。

package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.world.stage.CoopCorrectionPreview;

public final class L042CoopCorrectionPreviewTest {
  private static final List<String> ATTRIBUTES = List.of(
      "AttackPower", "Armor", "MaxHp", "MaxMp", "CriticalRating", "CriticalDamageRatePlusToMonster",
      "CriticalDamageRate", "DamagePlus", "DamagePlusRate", "HitRating", "EvadeRating",
      "AttackSpeed", "MoveSpeed");
  private static int assertions;

  private L042CoopCorrectionPreviewTest() {}

  private record Fixture(Path root, Path stageFile, String dbListSha, String tableSha, String stageSha) {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("l042-coop-preview-").toRealPath();
    try {
      Fixture fixture = createFixture(temp);
      verifyValidPreview(fixture);
      verifyNullAndShapeGuards(fixture);
      verifyPathTraversalAndSymlinkGuards(fixture);
      verifyLevelAndControlCharGuards(fixture);
      System.out.println("L042CoopCorrectionPreviewTest PASS (" + assertions + " assertions)");
    } finally {
      deleteTree(temp);
    }
  }

  private static void verifyValidPreview(Fixture fixture) throws Exception {
    String[] cli = validArgs(fixture, "Abyss/Stage01.xml", "20", "60");
    var buffer = new ByteArrayOutputStream();
    try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
      CoopCorrectionPreview.run(cli, out);
    }
    String text = buffer.toString(StandardCharsets.UTF_8);
    check(text.contains("previewOnly=true joined=false writeDatabase=false stage=ST_ABYSS_01 "
        + "category=ABYSS difficulty=MASTER stageLevel=60 levelRows=61 fields=13"),
        "Header summary mismatch:\n" + text);
    check(text.contains("firstLevel=20 secondLevel=60 tableSha256=" + fixture.tableSha()),
        "Level/SHA header mismatch:\n" + text);

    checkRatioRow(text, "AttackPower", valueFor(20, 0), valueFor(60, 0));
    checkRatioRow(text, "Armor", valueFor(20, 1), valueFor(60, 1));
    checkRatioRow(text, "MaxHp", valueFor(20, 2), valueFor(60, 2));
    check(text.contains("MaxMp first=" + valueFor(20, 3) + " second=" + valueFor(60, 3) + System.lineSeparator()),
        "Non-comparable attribute should omit sourceRatio");
  }

  private static void verifyNullAndShapeGuards(Fixture fixture) {
    var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    expectIllegalArg("args == null", () -> CoopCorrectionPreview.run(null, sink));
    expectIllegalArg("output == null",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml", "15", "75"), null));

    String[] nullRoot = validArgs(fixture, "Abyss/Stage01.xml", "15", "75");
    nullRoot[1] = null;
    expectIllegalArg("args[1] == null", () -> CoopCorrectionPreview.run(nullRoot, sink));

    String[] nullStage = validArgs(fixture, "Abyss/Stage01.xml", "15", "75");
    nullStage[6] = null;
    expectIllegalArg("args[6] == null", () -> CoopCorrectionPreview.run(nullStage, sink));

    expectIllegalArg("wrong arg count",
        () -> CoopCorrectionPreview.run(new String[] {"--preview-coop-correction"}, sink));
  }

  private static void verifyPathTraversalAndSymlinkGuards(Fixture fixture) throws Exception {
    var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    expectIllegalArg("absolute stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, fixture.stageFile().toString(), "15", "75"), sink));
    expectIllegalArg("parent traversal stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "../Stage/Abyss/Stage01.xml", "15", "75"), sink));
    expectIllegalArg("nested parent traversal stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/../Abyss/Stage01.xml", "15", "75"), sink));
    expectIllegalArg("backslash stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss\\Stage01.xml", "15", "75"), sink));

    Path symlink = fixture.stageFile().getParent().resolve("LinkStage01.xml");
    Files.createSymbolicLink(symlink, fixture.stageFile());
    expectIllegalArg("symlink stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/LinkStage01.xml", "15", "75"), sink));
  }

  private static void verifyLevelAndControlCharGuards(Fixture fixture) {
    var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    expectIllegalArg("first level below 15",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml", "14", "60"), sink));
    expectIllegalArg("second level above 75",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml", "20", "76"), sink));
    expectIllegalArg("first level above 75",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml", "76", "20"), sink));
    expectIllegalArg("second level below 15",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml", "60", "14"), sink));

    expectIllegalArg("NUL char in stageFile",
        () -> CoopCorrectionPreview.run(validArgs(fixture, "Abyss/Stage01.xml\0", "20", "60"), sink));

    String[] newlineStage = validArgs(fixture, "Abyss/Stage01.xml", "20", "60");
    newlineStage[6] = "ST_ABYSS_01\nINJECT";
    expectIllegalArg("newline in stage", () -> CoopCorrectionPreview.run(newlineStage, sink));

    String[] crDifficulty = validArgs(fixture, "Abyss/Stage01.xml", "20", "60");
    crDifficulty[7] = "MASTER\r";
    expectIllegalArg("carriage return in difficulty", () -> CoopCorrectionPreview.run(crDifficulty, sink));

    String[] overlongArg = validArgs(fixture, "Abyss/Stage01.xml", "20", "60");
    overlongArg[6] = "A".repeat(257);
    expectIllegalArg("overlong stage arg", () -> CoopCorrectionPreview.run(overlongArg, sink));
  }

  private static void checkRatioRow(String output, String attribute, String first, String second) {
    String ratio = new BigDecimal(first).divide(new BigDecimal(second), MathContext.DECIMAL128).toPlainString();
    String expected = attribute + " first=" + first + " second=" + second + " sourceRatio=" + ratio;
    check(output.contains(expected), "Expected row [" + expected + "] in:\n" + output);
  }

  private static String[] validArgs(Fixture fixture, String stageFile, String first, String second) {
    return new String[] {
        "--preview-coop-correction",
        fixture.root().toString(),
        fixture.dbListSha(),
        fixture.tableSha(),
        stageFile,
        fixture.stageSha(),
        "ST_ABYSS_01",
        "MASTER",
        first,
        second
    };
  }

  private static Fixture createFixture(Path root) throws Exception {
    Path db = root.resolve("Common/Database");
    Path abyssDir = db.resolve("Stage/Abyss");
    Files.createDirectories(abyssDir);

    Path dbList = db.resolve("DBList.xml");
    String dbListXml = """
        <?xml version="1.0" encoding="utf-8"?>
        <allm version="(0,0)">
          <DatabaseList type="Apple::Sdb">
            <StageCorrectSettingInfoPath type="resource" value="/Database/StageCorrectSettingInfo.xml" />
          </DatabaseList>
        </allm>
        """;
    String dbListSha = writeAndHash(dbList, dbListXml);

    Path table = db.resolve("StageCorrectSettingInfo.xml");
    String tableSha = writeAndHash(table, buildCorrectionTableXml());

    Path stageFile = abyssDir.resolve("Stage01.xml");
    String stageXml = """
        <?xml version="1.0" encoding="utf-8"?>
        <allm version="(0,0)">
          <Stage>
            <item type="Apple::Sdb::StageInfo">
              <Id value="ST_ABYSS_01" />
              <StageType value="STAGE" />
              <StageSelectUIType value="ABYSS" />
              <Level value="60" />
              <StartingSectorId value="SEC_01" />
              <DifficultyInfos>
                <item><key value="MASTER" /></item>
              </DifficultyInfos>
              <Sectors>
                <item type="Apple::Sdb::Sector">
                  <Id value="SEC_01" />
                  <SectorPath value="map/abyss01" />
                  <SectorCenterPosition value="(0,0,0)" />
                </item>
              </Sectors>
            </item>
          </Stage>
        </allm>
        """;
    String stageSha = writeAndHash(stageFile, stageXml);
    return new Fixture(root, stageFile, dbListSha, tableSha, stageSha);
  }

  private static String buildCorrectionTableXml() {
    var sb = new StringBuilder();
    sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
    sb.append("<allm version=\"(0,0)\">\n");
    sb.append("  <StageCorrectSettingInfo type=\"Apple::Sdb::StageCorrectSettingInfo\">\n");
    sb.append("    <StageCorrectSettingList type=\"associative_array\">\n");
    for (int level = 15; level <= 75; level++) {
      sb.append("      <item>\n");
      sb.append("        <key value=\"").append(level).append("\" />\n");
      sb.append("        <value type=\"associative_array\">\n");
      for (int i = 0; i < ATTRIBUTES.size(); i++) {
        sb.append("          <item><key value=\"").append(ATTRIBUTES.get(i))
            .append("\" /><value value=\"").append(valueFor(level, i)).append("\" /></item>\n");
      }
      sb.append("        </value>\n");
      sb.append("      </item>\n");
    }
    sb.append("    </StageCorrectSettingList>\n");
    sb.append("  </StageCorrectSettingInfo>\n");
    sb.append("</allm>\n");
    return sb.toString();
  }

  private static String valueFor(int level, int attrIndex) {
    return (level * 10 + attrIndex + 1) + ".25";
  }

  private static String writeAndHash(Path file, String content) throws Exception {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    Files.write(file, bytes);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(String label, ThrowingRunnable action) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable unexpected) {
      throw new AssertionError(label + ": expected IllegalArgumentException, got " + unexpected, unexpected);
    }
    throw new AssertionError(label + ": expected IllegalArgumentException, but succeeded");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
