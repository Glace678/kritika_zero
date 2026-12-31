// 【模块职责】验证 GuideCoachConsole 的命令前缀、空白切分、空参拦截与属性数值域校验。
// 【上下游】使用隔离临时目录构建最小 StockBuildCatalog 与 FormulaTables，直接测试 GuideCoachConsole。
// 【不变量】单进程隔离运行，绝不触碰线上数据库或原版资源，测试结束清理临时目录。
// 【修改指南】调整 /coach 参数域或解析契约时，在此同步补充边界正反例断言。
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.guides.GuideCoachConsole;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030CoachConsoleValidationTest {
  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkIllegalArg(ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isBlank(),
          "exception message must not be blank: " + msg);
      return;
    } catch (Throwable other) {
      throw new AssertionError("FAIL (" + msg + "): expected IllegalArgumentException, got " + other, other);
    }
    throw new AssertionError("FAIL (" + msg + "): expected IllegalArgumentException but succeeded");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l030_coach_console_");
    try {
      Path catalogPath = tempDir.resolve("catalog.sqlite");
      String sha = createMiniCatalog(catalogPath);
      Path formulaDir = prepareFormulaResources(tempDir.resolve("formula_res"));
      try (var stock = new StockBuildCatalog(catalogPath, sha)) {
        var coach = new BuildCoachService(FormulaTables.load(formulaDir));
        var console = new GuideCoachConsole(stock, coach);
        verifyNumberDomain();
        verifyCommandParsing(console);
        verifyAttributeBounds(console);
        verifyValidInputs(console);
      }
      System.out.println("L030_COACH_CONSOLE_VALIDATION_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyNumberDomain() {
    check(GuideCoachConsole.number("0") == 0.0, "number(0) accepted");
    check(GuideCoachConsole.number("500.5") == 500.5, "number(500.5) accepted");
    check(GuideCoachConsole.number("1e9") == 1e9, "number(1e9) accepted");
    checkIllegalArg(() -> GuideCoachConsole.number(null), "number(null) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("  "), "number(blank) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("abc"), "number(non-numeric) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("-100000"), "number(-100000) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("-0.001"), "number(-0.001) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("1000000001"), "number(>1e9) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("NaN"), "number(NaN) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("Infinity"), "number(Infinity) rejected");
    checkIllegalArg(() -> GuideCoachConsole.number("-Infinity"), "number(-Infinity) rejected");
  }

  private static void verifyCommandParsing(GuideCoachConsole console) {
    checkIllegalArg(() -> console.evaluate("WARRIOR", null), "command == null rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", "   "), "blank command rejected");
    checkIllegalArg(() -> console.evaluate(null, "/coach skills 70"), "role == null rejected");
    checkIllegalArg(() -> console.evaluate("  ", "/coach skills 70"), "blank role rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", "/evil skills 70"), "illegal prefix rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", "/coach skills notanint"), "non-int skills level rejected");
    checkIllegalArg(
        () -> console.evaluate("WARRIOR", "/coach HandShot x 70 70 1000 0.20 1.50 15 500 8"),
        "non-int rank rejected");
    checkIllegalArg(
        () -> console.evaluate("WARRIOR", "/coach HandShot 1 x 70 1000 0.20 1.50 15 500 8"),
        "non-int level rejected");
    checkIllegalArg(
        () -> console.evaluate("WARRIOR", "/coach HandShot 1 70 x 1000 0.20 1.50 15 500 8"),
        "non-int target level rejected");
  }

  private static void verifyAttributeBounds(GuideCoachConsole console) {
    String prefix = "/coach HandShot 1 70 70 ";
    // Negative TARGET_RESIST (-100000) and TARGET_ARMOR
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 15 500 -100000"),
        "negative TARGET_RESIST rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 15 -10 8"),
        "negative TARGET_ARMOR rejected");
    // Negative or zero ATK
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "-500 0.20 1.50 15 500 8"),
        "negative ATK rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "0 0.20 1.50 15 500 8"),
        "zero ATK rejected");
    // Negative or out-of-range CRIT_BONUS
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 -0.10 1.50 15 500 8"),
        "negative CRIT_BONUS rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 10.01 1.50 15 500 8"),
        "CRIT_BONUS > 10.0 rejected");
    // Negative or < 1.0 or > 100.0 CRIT_MULT
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 -1.50 15 500 8"),
        "negative CRIT_MULT rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 0.99 15 500 8"),
        "CRIT_MULT < 1.0 rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 100.01 15 500 8"),
        "CRIT_MULT > 100.0 rejected");
    // Negative or > 1e6 ELEM_LEVEL
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 -1 500 8"),
        "negative ELEM_LEVEL rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 1000001 500 8"),
        "ELEM_LEVEL > 1e6 rejected");
    // NaN / Infinity in numeric fields
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "NaN 0.20 1.50 15 500 8"),
        "NaN ATK rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 Infinity 1.50 15 500 8"),
        "Infinity CRIT_BONUS rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 15 500 NaN"),
        "NaN TARGET_RESIST rejected");
    checkIllegalArg(() -> console.evaluate("WARRIOR", prefix + "1000 0.20 1.50 15 Infinity 8"),
        "Infinity TARGET_ARMOR rejected");
  }

  private static void verifyValidInputs(GuideCoachConsole console) throws Exception {
    // Tab-separated valid /coach skills command
    Object skillsObj = console.evaluate("WARRIOR", "/coach\tskills\t70");
    check(skillsObj instanceof List<?> list && list.contains("HandShot"),
        "tab-separated /coach skills 70 must return HandShot");

    // Phase18GuideProof-style 1.50 crit overflow input
    var high = (Map<?, ?>) console.evaluate(
        "WARRIOR", "/coach HandShot 1 70 70 1000 1.50 1.50 15 500 8");
    check(((Number) high.get("crit_overflow_percentage_points")).doubleValue() > 0,
        "1.50 crit bonus overflow scenario must succeed");

    // Tab-separated full scenario command with boundary values (0 armor/resist/elem, 1.0 crit mult)
    var tabScenario = (Map<?, ?>) console.evaluate(
        "WARRIOR", "/coach\tHandShot\t1\t70\t70\t1000\t0.0\t1.0\t0\t0\t0");
    check(((Number) tabScenario.get("expected_single_hit")).doubleValue() > 0,
        "tab-separated boundary scenario must succeed");
  }

  private static String createMiniCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,power_growth REAL,"
              + "mp REAL,cooldown REAL,element TEXT,physical TEXT)");
      st.execute(
          "INSERT INTO skill VALUES('HandShot','s1','WARRIOR',1,10,2,1,1.5,0.1,10.0,3.0,'FIRE','SLASH')");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('HandShot','s1','WARRIOR')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static Path prepareFormulaResources(Path root) throws Exception {
    Path srcFormula = Path.of("resource-minimal/Common/Script/Formula");
    Path dstFormula = Files.createDirectories(root.resolve("Common/Script/Formula"));
    try (var stream = Files.list(srcFormula)) {
      for (Path lua : stream.toList()) {
        if (Files.isRegularFile(lua)) {
          Files.copy(lua, dstFormula.resolve(lua.getFileName()));
        }
      }
    }
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item></StageDifficultySettings></Root>");
    return root;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
