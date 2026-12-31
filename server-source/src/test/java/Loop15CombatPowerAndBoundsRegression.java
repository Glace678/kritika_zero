// 【模块职责】验证战力计算器严格权威契约与装备属性有限值边界防线。
// 【上游入口与下游输出】独立运行于临时 SQLite 与内存 XML，覆盖 StageCombatPowerCalculator、StatusItemProjection 与 InventoryStatusSource。
// 【线程模型与不变量】单线程隔离执行，不接触真实存档，退出前清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 javac 编译后直接执行 main，断言失败即抛 AssertionError。

import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.StageCombatPowerCalculator;

public final class Loop15CombatPowerAndBoundsRegression {
  private Loop15CombatPowerAndBoundsRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop15-cp-bounds-");
    try {
      testAuthoritativeCombatPowerContract(tempDir);
      testStatusItemProjectionPanelAttackPowerGuards(tempDir);
      testInventoryStatusSourceNonFiniteXmlFilter();
      System.out.println("ALL PASS: Loop15CombatPowerAndBoundsRegression");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void testAuthoritativeCombatPowerContract(Path tempDir) throws Exception {
    Map<String, Double> stats = sampleStats();

    // (a1) Empty DB: calculateAuthoritative must reject silent fallback
    try (Database emptyDb = new Database(tempDir.resolve("empty.db").toString())) {
      var calc = new StageCombatPowerCalculator(emptyDb);
      var breakdown = calc.calculateBreakdown("WARRIOR", 70, stats);
      check(breakdown.usedFallback(), "empty DB breakdown must report usedFallback=true");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, stats),
          "stage_combat_power_setting",
          "empty DB must reject calculateAuthoritative");
    }

    // (a2) Complete DB: calculateAuthoritative succeeds and rejects missing key / class / level
    try (Database fullDb = new Database(tempDir.resolve("full.db").toString())) {
      seedFullCombatPowerTables(fullDb);
      var calc = new StageCombatPowerCalculator(fullDb);
      var breakdown = calc.calculateBreakdown("WARRIOR", 70, stats);
      check(!breakdown.usedFallback(), "complete tables must set usedFallback=false");
      float authoritative = calc.calculateAuthoritative("WARRIOR", 70, stats);
      check(
          Math.abs(authoritative - 31860.0F) < 0.01F,
          "expected authoritative combat power 31860.0, got " + authoritative);

      // 合法零攻击角色：rawTotal == 0.0 时 clamped 为 false，权威计算应返回 0.0F
      Map<String, Double> zeroAttackStats = new HashMap<>(stats);
      zeroAttackStats.put("AttackPower", 0.0);
      var zeroBreakdown = calc.calculateBreakdown("WARRIOR", 70, zeroAttackStats);
      check(!zeroBreakdown.usedFallback(), "zero attack breakdown must report usedFallback=false");
      check(!zeroBreakdown.clamped(), "zero attack breakdown must report clamped=false");
      check(
          calc.calculateAuthoritative("WARRIOR", 70, zeroAttackStats) == 0.0F,
          "zero attack authoritative combat power must return 0.0F");

      // 溢出钳位场景：rawTotal > Float.MAX_VALUE 时 clamped 为 true，权威入口必须严格拒绝
      Map<String, Double> overflowStats = new HashMap<>(stats);
      overflowStats.put("AttackPower", 1.0E38);
      overflowStats.put("AttackSpeed", 100.0);
      var overflowBreakdown = calc.calculateBreakdown("WARRIOR", 70, overflowStats);
      check(!overflowBreakdown.usedFallback(), "overflow breakdown must report usedFallback=false");
      check(overflowBreakdown.clamped(), "overflow breakdown must report clamped=true");
      check(
          overflowBreakdown.totalCombatPower() == Float.MAX_VALUE,
          "overflow breakdown totalCombatPower must be clamped to Float.MAX_VALUE");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, overflowStats),
          "clamped",
          "clamped overflow must reject calculateAuthoritative");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, overflowStats),
          "classId=WARRIOR, level=70",
          "clamped overflow exception must carry classId and level context");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, overflowStats),
          String.valueOf(Float.MAX_VALUE),
          "clamped overflow exception must carry clamped total context");
      // 非权威展示入口 calculate() 保持原钳位行为不受影响
      check(
          calc.calculate("WARRIOR", 70, overflowStats) == Float.MAX_VALUE,
          "non-authoritative calculate() must preserve clamped Float.MAX_VALUE display fallback");

      expectIllegalState(
          () -> calc.calculateAuthoritative("UNKNOWN_CLASS", 70, stats),
          "missing_class_info:UNKNOWN_CLASS",
          "unknown class must reject calculateAuthoritative");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 95, stats),
          "nearest_critical_requirement:level=95",
          "nearest-level fallback must reject calculateAuthoritative");

      exec(fullDb, "DELETE FROM stage_combat_power_setting WHERE key='attack_factor'");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, stats),
          "missing_setting_keys:attack_factor",
          "missing required setting key must reject calculateAuthoritative");
    }
    System.out.println("PASS: StageCombatPowerCalculator authoritative contract");
  }

  private static void testStatusItemProjectionPanelAttackPowerGuards(Path tempDir)
      throws Exception {
    Class<?> projectionClass = Class.forName("org.jfzr.game.StatusItemProjection");
    Constructor<?> ctor = projectionClass.getDeclaredConstructor(Database.class);
    ctor.setAccessible(true);
    Method applyMethod =
        projectionClass.getDeclaredMethod(
            "apply",
            Map.class,
            Map.class,
            Map.class,
            EquipmentSnapshot.Item.class,
            int.class);
    applyMethod.setAccessible(true);

    try (Database db = new Database(tempDir.resolve("status-proj.db").toString())) {
      Object projection = ctor.newInstance(db);
      Map<String, String> types =
          Map.of("AttackPower", "Float", "Armor", "Float", "Strength", "Float");
      Map<String, Double> stats = new HashMap<>();

      EquipmentSnapshot.Item nanWeapon =
          makeItem("MAIN_WEAPON", "DirtyNaNWeapon", Double.NaN, Map.of("Armor", 10f, "AttackPower", 999f), Map.of("Strength", 5f));
      EquipmentSnapshot.Item posInfWeapon =
          makeItem("SUB_WEAPON", "DirtyPosInfWeapon", Double.POSITIVE_INFINITY, Map.of("Armor", 20f, "AttackPower", 888f), Map.of());
      EquipmentSnapshot.Item negInfWeapon =
          makeItem("RING", "DirtyNegInfRing", Double.NEGATIVE_INFINITY, Map.of("Armor", 3f), Map.of());
      EquipmentSnapshot.Item negWeapon =
          makeItem("NECKLACE", "DirtyNegNeck", -50.0, Map.of("Armor", 4f), Map.of());
      EquipmentSnapshot.Item validWeapon =
          makeItem("GLOVE", "ValidGlove", 300.0, Map.of("Armor", 7f), Map.of());
      EquipmentSnapshot.Item zeroPanelItem =
          makeItem("SHOES", "ZeroPanelShoes", 0.0, Map.of("AttackPower", 777f), Map.of());
      EquipmentSnapshot.Item nullPanelItem =
          makeItem("HELMET", "NullPanelHelmet", null, Map.of("AttackPower", 25f), Map.of());

      for (EquipmentSnapshot.Item item :
          new EquipmentSnapshot.Item[] {
            nanWeapon, posInfWeapon, negInfWeapon, negWeapon, validWeapon, zeroPanelItem, nullPanelItem
          }) {
        applyMethod.invoke(projection, stats, Map.of(), types, item, 0);
      }

      double expectedAttack =
          db.solo().equipment("AttackPower", 0, 300.0)
              + db.solo().equipment("AttackPower", 0, 0.0)
              + db.solo().equipment("AttackPower", 0, 25f);
      double expectedArmor = 10.0 + 20.0 + 3.0 + 4.0 + 7.0;
      double expectedStrength = db.solo().equipment("Strength", 0, 5f);

      check(
          Double.isFinite(stats.getOrDefault("AttackPower", Double.NaN))
              && Math.abs(stats.get("AttackPower") - expectedAttack) < 0.01,
          "invalid panelAttackPower must be skipped without stacking fallback status AttackPower: " + stats);
      check(
          Math.abs(stats.getOrDefault("Armor", -1.0) - expectedArmor) < 0.01,
          "other equipment stats must still be accumulated: " + stats);
      check(
          Math.abs(stats.getOrDefault("Strength", -1.0) - expectedStrength) < 0.01,
          "baseStatus must still be accumulated: " + stats);
    }
    System.out.println("PASS: StatusItemProjection panelAttackPower finite/non-negative guards");
  }

  private static void testInventoryStatusSourceNonFiniteXmlFilter() throws Exception {
    Class<?> sourceClass = Class.forName("org.jfzr.data.dao.InventoryStatusSource");
    Method readEquip =
        sourceClass.getDeclaredMethod(
            "readEquipmentStatusEntries", XMLStreamReader.class, String.class, Map.class);
    Method readBase =
        sourceClass.getDeclaredMethod(
            "readBaseStatusEntries", XMLStreamReader.class, String.class, Map.class);
    readEquip.setAccessible(true);
    readBase.setAccessible(true);

    String equipXml =
        "<allm><item type='Apple::ItemInfo'><Id value='selected'/><EquipInfo><Status>"
            + "<item><key value='AttackPower'/><value value='120.5'/></item>"
            + "<item><key value='BadNaN'/><value value='NaN'/></item>"
            + "<item><key value='BadPosInf'/><value value='Infinity'/></item>"
            + "<item><key value='BadNegInf'/><value value='-Infinity'/></item>"
            + "<item><key value='Armor'/><value value='42.0'/></item>"
            + "</Status></EquipInfo></item></allm>";
    String baseXml =
        "<allm><item type='Apple::Sdb::BaseStatusOptionDetail'><Id value='selected'/><Statuses>"
            + "<item><Id value='Strength'/><ValueRange value='(15,15)'/></item>"
            + "<item><Id value='BadNaN'/><ValueRange value='(NaN,NaN)'/></item>"
            + "<item><Id value='BadInf'/><ValueRange value='(Infinity,Infinity)'/></item>"
            + "<item><Id value='BadNegInf'/><ValueRange value='(-Infinity,-Infinity)'/></item>"
            + "</Statuses></item></allm>";

    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    Map<String, Float> equipValues = new TreeMap<>();
    XMLStreamReader equipReader = factory.createXMLStreamReader(new StringReader(equipXml));
    try {
      readEquip.invoke(null, equipReader, "selected", equipValues);
    } finally {
      equipReader.close();
    }
    check(
        equipValues.equals(Map.of("AttackPower", 120.5f, "Armor", 42.0f)),
        "equipment XML must filter NaN/Infinity: " + equipValues);

    Map<String, Float> baseValues = new TreeMap<>();
    XMLStreamReader baseReader = factory.createXMLStreamReader(new StringReader(baseXml));
    try {
      readBase.invoke(null, baseReader, "selected", baseValues);
    } finally {
      baseReader.close();
    }
    check(
        baseValues.equals(Map.of("Strength", 15.0f)),
        "base status XML must filter NaN/Infinity: " + baseValues);
    System.out.println("PASS: InventoryStatusSource XML non-finite float filter");
  }

  private static Map<String, Double> sampleStats() {
    return Map.of(
        "AttackPower", 10000.0,
        "Strength", 100.0,
        "AttackSpeed", 1.2,
        "CriticalRating", 2200.0,
        "CriticalBonusRate", 0.1,
        "CriticalDamageRate", 1.5,
        "CriticalDamageRatePlusToMonster", 0.2,
        "DamagePlusRate", 0.25);
  }

  private static void seedFullCombatPowerTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    exec(
        db,
        "INSERT INTO stage_combat_power_setting VALUES"
            + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + "('primary_step_bonus',0.03),('attack_factor',1.0),"
            + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
            + "('critical_Min',0.0),('critical_Max',6.0)");
    exec(db, "CREATE TABLE ClassInfo(row_id INT, Id TEXT, BaseStatusId TEXT)");
    exec(db, "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 'Strength')");
    exec(
        db,
        "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    exec(
        db,
        "INSERT INTO stage_combat_power_critical_requirement VALUES(1, 1000.0),(70, 2200.0)");
  }

  private static EquipmentSnapshot.Item makeItem(
      String slot,
      String defId,
      Double panelAttackPower,
      Map<String, Float> status,
      Map<String, Float> baseStatus) {
    return new EquipmentSnapshot.Item(
        slot, 1L, 2L, defId, panelAttackPower, 0, 1L, 1, "LOW", 1f, 1, status, baseStatus, 1f, 0, Map.of());
  }

  private static void expectIllegalState(Runnable action, String expectedToken, String context) {
    try {
      action.run();
      throw new AssertionError(context + ": expected IllegalStateException");
    } catch (IllegalStateException expected) {
      String msg = expected.getMessage();
      check(
          msg != null && msg.contains(expectedToken),
          context + ": expected message containing '" + expectedToken + "', got: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
