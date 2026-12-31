// 【职责】验证多来源默认穿戴词条审计、非有限/超模 fail-closed 拦截及无 Range 整型安全钳制。
// 【输入】临时 SQLite 与构造装备快照，无控制台依赖，非单机模式。
// 【边界】不修改既有表结构或协议字段，验证合法词条保留、异常词条显式审计并拦截。
// 【入口】运行 main，打印 WornOptionAuditRegression PASS 并以退出码 0 结束。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator.Metadata;
import org.jfzr.protocol.ActorEquipmentStatusSync;

public final class WornOptionAuditRegression {
  private static final long CHAR_ID = 7001L;
  private static final long ITEM_MULTI_SRC = 8001L;
  private static final long ITEM_ANOMALY = 8002L;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("worn-option-audit-reg");
    Path dbPath = tempDir.resolve("audit.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      verifyDefaultEnabledWithoutConsole();
      verifyMultiSourceAuditCoverage(db);
      verifyNonFiniteAndExtremeFailClosed(db);
      verifyP12BaseStatusWeaponWithPanelAttackPower(db);
      verifySnapshotMismatchStillAuditsOutOfBoundsSnapshot(db);
      verifyMetadataConvertAntiSaturation();
      verifyExplicitRangeAndPositiveMinItemBonus(db);
    }
    System.out.println("WornOptionAuditRegression PASS");
  }

  private static void verifyDefaultEnabledWithoutConsole() {
    String prev = System.getProperty(ActorEquipmentStatusSync.WORN_OPTION_AUDIT_PROP);
    try {
      System.clearProperty(ActorEquipmentStatusSync.WORN_OPTION_AUDIT_PROP);
      check(ActorEquipmentStatusSync.wornOptionAuditEnabled(),
          "Worn option audit must be enabled by default without System.console()");
      System.setProperty(ActorEquipmentStatusSync.WORN_OPTION_AUDIT_PROP, "false");
      check(!ActorEquipmentStatusSync.wornOptionAuditEnabled(),
          "Worn option audit must allow explicit opt-out via system property");
    } finally {
      if (prev == null) {
        System.clearProperty(ActorEquipmentStatusSync.WORN_OPTION_AUDIT_PROP);
      } else {
        System.setProperty(ActorEquipmentStatusSync.WORN_OPTION_AUDIT_PROP, prev);
      }
    }
  }

  private static void verifyMultiSourceAuditCoverage(Database db) throws Exception {
    check(!db.solo().enabled(), "Test DB must run in non-solo mode (SoloBalance.VANILLA)");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, equipped) VALUES (8001, 7001, 1)");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'STATUS', 'Strength', 15.0, 'P12_BASE_STATUS')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'STATUS', 'Armor', 42.0, 'p3:SDB-identify')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'STATUS', 'Dexterity', 18.5, 'monster-loot')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'STATUS', 'Intelligence', 23.0, 'stage-settlement')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'ENHANCE', 'AttackPower', 1.15, 'enhance')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8001, 'STATUS', 'Vitality', 9.0, '')");
    }

    Map<String, Float> statusMap = new LinkedHashMap<>();
    statusMap.put("Armor", 42.0f);
    statusMap.put("Dexterity", 18.5f);
    statusMap.put("Intelligence", 23.0f);
    statusMap.put("Vitality", 9.0f);
    Map<String, Float> baseStatusMap = Map.of("Strength", 15.0f);
    Map<String, Float> enhanceMap = Map.of("AttackPower", 1.15f);

    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, ITEM_MULTI_SRC, "WPN_AUDIT", null, 1, 1L, 70, "RARE",
        100f, 1, statusMap, baseStatusMap, 100f, 10, enhanceMap);
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-1");
    PlayerStatusCalculator.Result published = new PlayerStatusCalculator.Result(
        Map.of("Strength", 115.0, "Armor", 142.0, "Dexterity", 118.5,
            "Intelligence", 123.0, "Vitality", 109.0, "AttackPower", 500.0),
        "panel-1");

    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, published);
    check(!report.hasAnomalies(), "Valid multi-source item must have 0 anomalies, got " + report.anomalies());
    check(report.entries().size() == 6, "Expected all 6 source rows audited, got " + report.entries().size());

    Set<String> sources = report.entries().stream()
        .map(e -> e.kind() + ":" + e.source())
        .collect(Collectors.toSet());
    for (String expected : List.of(
        "STATUS:P12_BASE_STATUS",
        "STATUS:p3:SDB-identify",
        "STATUS:monster-loot",
        "STATUS:stage-settlement",
        "ENHANCE:enhance",
        "STATUS:")) {
      check(sources.contains(expected), "Missing audited source " + expected + " in " + sources);
    }

    WornOptionAudit.Entry identify = report.entries().stream()
        .filter(e -> "p3:SDB-identify".equals(e.source()))
        .findFirst().orElseThrow();
    check(Math.abs(identify.panelContribution() - 42.0) < 1e-6,
        "Expected Armor contribution 42.0, got " + identify.panelContribution());
    check(identify.status() == WornOptionAudit.Status.OK, "Expected Status.OK");
  }

  private static void verifyNonFiniteAndExtremeFailClosed(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, equipped) VALUES (8002, 7001, 1)");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'BrokenNaN', 'NaN', 'p3:SDB-identify')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'BrokenInf', 9e999, 'monster-loot')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'AttackPower', 1e12, 'stage-settlement')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'MismatchStat', 25.0, 'P12_BASE_STATUS')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'Armor', 30.0, 'p3:SDB-identify')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8002, 'STATUS', 'Vitality', 12.0, '')");
    }

    Map<String, Float> statusMap = new LinkedHashMap<>();
    statusMap.put("BrokenNaN", Float.NaN);
    statusMap.put("BrokenInf", Float.POSITIVE_INFINITY);
    statusMap.put("AttackPower", 1e12f);
    statusMap.put("MismatchStat", 99.0f);
    statusMap.put("Armor", 30.0f);
    statusMap.put("Vitality", 12.0f);

    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "HELMET", 2, ITEM_ANOMALY, "HELM_AUDIT", null, 2, 2L, 70, "EPIC",
        100f, 1, statusMap, Map.of("MaxHp", 1e12f, "Strength", 20.0f), 100f, 0, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-2");
    PlayerStatusCalculator.Result published = new PlayerStatusCalculator.Result(
        Map.of("Armor", 30.0, "Vitality", 12.0, "Strength", 20.0), "panel-2");

    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, published);
    check(report.hasAnomalies(), "Corrupted item must produce structured anomalies");

    Map<String, WornOptionAudit.Anomaly> byStat = report.anomalies().stream()
        .collect(Collectors.toMap(WornOptionAudit.Anomaly::stat, a -> a, (a, b) -> a));
    check(byStat.containsKey("BrokenNaN") && byStat.get("BrokenNaN").status() == WornOptionAudit.Status.NON_FINITE,
        "NaN must be reported as NON_FINITE anomaly: " + report.anomalies());
    check(byStat.containsKey("BrokenInf") && byStat.get("BrokenInf").status() == WornOptionAudit.Status.NON_FINITE,
        "Infinity must be reported as NON_FINITE anomaly: " + report.anomalies());
    check(byStat.containsKey("AttackPower") && byStat.get("AttackPower").status() == WornOptionAudit.Status.OUT_OF_BOUNDS,
        "AttackPower=1e12 must be reported as OUT_OF_BOUNDS anomaly: " + report.anomalies());
    check(byStat.containsKey("MismatchStat") && byStat.get("MismatchStat").status() == WornOptionAudit.Status.SNAPSHOT_MISMATCH,
        "MismatchStat must be reported as SNAPSHOT_MISMATCH anomaly: " + report.anomalies());
    check(byStat.containsKey("MaxHp") && byStat.get("MaxHp").status() == WornOptionAudit.Status.OUT_OF_BOUNDS,
        "BaseStatus MaxHp=1e12 must be reported as OUT_OF_BOUNDS anomaly: " + report.anomalies());

    Set<String> validStats = report.entries().stream()
        .map(WornOptionAudit.Entry::stat)
        .collect(Collectors.toSet());
    check(validStats.contains("Armor") && validStats.contains("Vitality"),
        "Valid stats on same item must remain audited as OK: " + validStats);

    Map<String, Double> stats = new HashMap<>();
    Map<String, String> types = Map.of(
        "BrokenNaN", "Float",
        "BrokenInf", "Float",
        "AttackPower", "Int",
        "MaxHp", "Int",
        "Strength", "Int",
        "Armor", "Float",
        "Vitality", "Int",
        "MismatchStat", "Float");
    new StatusItemProjection(db).apply(CHAR_ID, stats, Map.of(), types, item, 0);
    check(!stats.containsKey("BrokenNaN"), "NaN must be omitted from panel");
    check(!stats.containsKey("BrokenInf"), "Infinity must be omitted from panel");
    check(!stats.containsKey("AttackPower"), "Extreme AttackPower=1e12 must be fail-closed omitted");
    check(!stats.containsKey("MaxHp"), "Extreme BaseStatus MaxHp=1e12 must be fail-closed omitted");
    check(Math.abs(stats.getOrDefault("Armor", 0.0) - 30.0) < 1e-6, "Valid Armor=30 must be retained");
    check(Math.abs(stats.getOrDefault("Vitality", 0.0) - 12.0) < 1e-6, "Valid Vitality=12 must be retained");
    check(Math.abs(stats.getOrDefault("Strength", 0.0) - 20.0) < 1e-6, "Valid BaseStatus Strength=20 must be retained");
  }

  private static void verifyP12BaseStatusWeaponWithPanelAttackPower(Database db) throws Exception {
    long instanceId = 8003L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, equipped) VALUES (8003, 7001, 1)");
      st.execute("INSERT INTO equipment_instance_status VALUES (8003, 'STATUS', 'STR', 15.0, 'P12_BASE_STATUS')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8003, 'STATUS', 'AttackPower', 250.0, 'P12_BASE_STATUS')");
    }

    Map<String, Float> statusMap = Map.of("STR", 100.0f);
    Map<String, Float> baseStatusMap = new LinkedHashMap<>();
    baseStatusMap.put("STR", 15.0f);
    baseStatusMap.put("AttackPower", 250.0f);

    EquipmentSnapshot.Item weapon = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 3, instanceId, "WPN_PANEL_P12", 1000.0, 3, 3L, 70, "EPIC",
        100f, 1, statusMap, baseStatusMap, 100f, 0, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(weapon), "rev-p12-panel");
    PlayerStatusCalculator.Result published = new PlayerStatusCalculator.Result(
        Map.of("STR", 115.0, "AttackPower", 1250.0), "panel-p12");

    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, published);
    check(!report.hasAnomalies(),
        "P12_BASE_STATUS weapon with panel_attack_power must have 0 anomalies, got " + report.anomalies());
    check(report.entries().size() == 2,
        "Expected 2 audited P12_BASE_STATUS entries, got " + report.entries().size());

    Map<String, WornOptionAudit.Entry> byStat = report.entries().stream()
        .collect(Collectors.toMap(WornOptionAudit.Entry::stat, e -> e));
    check(byStat.containsKey("STR")
            && Math.abs(byStat.get("STR").panelContribution() - 15.0) < 1e-6
            && byStat.get("STR").status() == WornOptionAudit.Status.OK,
        "Expected valid P12_BASE_STATUS STR=15.0 entry, got " + byStat.get("STR"));
    check(byStat.containsKey("AttackPower")
            && Math.abs(byStat.get("AttackPower").panelContribution() - 250.0) < 1e-6
            && byStat.get("AttackPower").status() == WornOptionAudit.Status.OK,
        "Expected valid P12_BASE_STATUS AttackPower=250.0 entry, got " + byStat.get("AttackPower"));

    Map<String, Double> stats = new HashMap<>();
    Map<String, String> types = Map.of("STR", "Float", "AttackPower", "Float");
    new StatusItemProjection(db).apply(CHAR_ID, stats, Map.of(), types, weapon, 0);
    check(Math.abs(stats.getOrDefault("AttackPower", 0.0) - 1250.0) < 1e-6,
        "Expected AttackPower=1250.0 (1000 panel + 250 P12_BASE_STATUS), got " + stats.get("AttackPower"));
    check(Math.abs(stats.getOrDefault("STR", 0.0) - 115.0) < 1e-6,
        "Expected STR=115.0 (100 ItemInfo + 15 P12_BASE_STATUS), got " + stats.get("STR"));
  }

  private static void verifySnapshotMismatchStillAuditsOutOfBoundsSnapshot(Database db)
      throws Exception {
    long instanceId = 8004L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, equipped) VALUES (8004, 7001, 1)");
      st.execute("INSERT INTO equipment_instance_status VALUES (8004, 'STATUS', 'STR', 25.0, 'p3:SDB-identify')");
      st.execute("INSERT INTO equipment_instance_status VALUES (8004, 'STATUS', 'AttackPower', 50.0, 'P12_BASE_STATUS')");
    }

    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 4, instanceId, "WPN_MISMATCH_OOB", 1000.0, 4, 4L, 70, "EPIC",
        100f, 1, Map.of("STR", 1e12f), Map.of("AttackPower", 1e12f), 100f, 0, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-mismatch-oob");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(
        db, snapshot, new PlayerStatusCalculator.Result(Map.of(), "panel-empty"));

    Set<WornOptionAudit.Status> strStatuses = report.anomalies().stream()
        .filter(a -> "STR".equals(a.stat()))
        .map(WornOptionAudit.Anomaly::status)
        .collect(Collectors.toSet());
    check(strStatuses.contains(WornOptionAudit.Status.SNAPSHOT_MISMATCH)
            && strStatuses.contains(WornOptionAudit.Status.OUT_OF_BOUNDS),
        "STATUS mismatch with OOB snapshot must report both SNAPSHOT_MISMATCH and OUT_OF_BOUNDS, got "
            + report.anomalies());

    Set<WornOptionAudit.Status> atkStatuses = report.anomalies().stream()
        .filter(a -> "AttackPower".equals(a.stat()) && !"PANEL".equals(a.kind()))
        .map(WornOptionAudit.Anomaly::status)
        .collect(Collectors.toSet());
    check(atkStatuses.contains(WornOptionAudit.Status.SNAPSHOT_MISMATCH)
            && atkStatuses.contains(WornOptionAudit.Status.OUT_OF_BOUNDS),
        "P12_BASE_STATUS mismatch with OOB baseStatus must report both SNAPSHOT_MISMATCH and OUT_OF_BOUNDS, got "
            + report.anomalies());
  }

  private static void verifyMetadataConvertAntiSaturation() {
    Metadata intNoRange = new Metadata("Int", null, null);
    double intHigh = intNoRange.convert("AttackPower", 1e12);
    check(intHigh == StatusStatBounds.DEFAULT_INT_MAX && intHigh < Integer.MAX_VALUE,
        "Int without Range must clamp to safe max, not Integer.MAX_VALUE; got " + intHigh);
    double intLow = intNoRange.convert("AttackPower", -1e12);
    check(intLow == -StatusStatBounds.DEFAULT_INT_MAX && intLow > Integer.MIN_VALUE,
        "Int without Range must clamp to safe min, not Integer.MIN_VALUE; got " + intLow);

    Metadata int64NoRange = new Metadata("Int64", null, null);
    double longHigh = int64NoRange.convert("MaxHp", 1e20);
    check(longHigh == StatusStatBounds.DEFAULT_INT64_MAX && longHigh < (double) Long.MAX_VALUE,
        "Int64 without Range must clamp to safe max, not Long.MAX_VALUE; got " + longHigh);
    double longLow = int64NoRange.convert("MaxHp", -1e20);
    check(longLow == -StatusStatBounds.DEFAULT_INT64_MAX && longLow > (double) Long.MIN_VALUE,
        "Int64 without Range must clamp to safe min, not Long.MIN_VALUE; got " + longLow);

    Metadata floatNoRange = new Metadata("Float", null, null);
    double floatHigh = floatNoRange.convert("DamagePlus", 1e12);
    check(floatHigh == StatusStatBounds.DEFAULT_FLOAT_MAX,
        "Float without Range must clamp to safe max; got " + floatHigh);

    boolean threwNan = false;
    try {
      intNoRange.convert("AttackPower", Double.NaN);
    } catch (IllegalArgumentException expected) {
      threwNan = true;
    }
    check(threwNan, "Metadata.convert must reject NaN");
  }

  private static void verifyExplicitRangeAndPositiveMinItemBonus(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES (1, 'AttackSpeed', 'Float', '(0.5, 3.0)')");
    }
    Map<String, Metadata> meta = StatusStatBounds.loadDefaultStatusMetadata(db);
    Metadata atkSpd = meta.get("AttackSpeed");
    check(atkSpd != null && atkSpd.min() == 0.5 && atkSpd.max() == 3.0, "DefaultStatusData must parse AttackSpeed range");

    StatusStatBounds.CheckResult smallBonus =
        StatusStatBounds.checkItemValue("AttackSpeed", 0.08, atkSpd, null, true);
    check(smallBonus.ok(), "Small positive item AttackSpeed bonus (0.08) must be allowed despite total min=0.5");

    StatusStatBounds.CheckResult extremeBonus =
        StatusStatBounds.checkItemValue("AttackSpeed", 5.0, atkSpd, null, true);
    check(extremeBonus.disposition() == StatusStatBounds.Disposition.REJECTED_OUT_OF_BOUNDS,
        "Item AttackSpeed=5.0 exceeding max=3.0 must be rejected");

    check(atkSpd.convert("AttackSpeed", 0.2) == 0.5, "Total panel AttackSpeed below min must clamp to 0.5");
    check(atkSpd.convert("AttackSpeed", 5.0) == 3.0, "Total panel AttackSpeed above max must clamp to 3.0");
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE DefaultStatusData("
              + "row_id INTEGER PRIMARY KEY, Key TEXT NOT NULL, StatusType TEXT NOT NULL, Range TEXT)");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
