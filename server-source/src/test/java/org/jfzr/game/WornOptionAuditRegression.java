// 【职责】验证多来源默认穿戴词条审计、非有限/超模 fail-closed 拦截及无 Range 整型安全钳制。
// 【输入】临时 SQLite 与构造装备快照，无控制台依赖，非单机模式。
// 【边界】不修改既有表结构或协议字段，验证合法词条保留、异常词条显式审计并拦截。
// 【入口】运行 main，打印 WornOptionAuditRegression PASS 并以退出码 0 结束。
package org.jfzr.game;

import java.nio.charset.StandardCharsets;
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
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.StarEngraveRuleCatalog;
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
      verifyMetadataConvertAntiSaturation();
      verifyExplicitRangeAndPositiveMinItemBonus(db);
      verifyCrossSlotAggregateOverflowAndPositiveMin(tempDir);
      verifyUnknownKeyRejectionWithCatalog(tempDir);
      verifyP12ThreeSourcesAndMissingTableSafety(tempDir);
      verifyPerItemRowLimitIsolation(tempDir);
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
    statusMap.put("Strength", 15.0f);
    statusMap.put("Armor", 42.0f);
    statusMap.put("Dexterity", 18.5f);
    statusMap.put("Intelligence", 23.0f);
    statusMap.put("Vitality", 9.0f);
    Map<String, Float> enhanceMap = Map.of("AttackPower", 1.15f);

    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, ITEM_MULTI_SRC, "WPN_AUDIT", null, 1, 1L, 70, "RARE",
        100f, 1, statusMap, Map.of(), 100f, 10, enhanceMap);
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

  private static void verifyCrossSlotAggregateOverflowAndPositiveMin(Path tempDir) throws Exception {
    try (Database db = new Database(tempDir.resolve("agg.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO DefaultStatusData VALUES (1, 'AttackPower', 'Float', NULL)");
        st.execute("INSERT INTO DefaultStatusData VALUES (2, 'AttackSpeed', 'Float', '(0.5, 3.0)')");
        st.execute("INSERT INTO character_inventory VALUES (9001, 7001, 1), (9002, 7001, 1), (9003, 7001, 1)");
        st.execute("INSERT INTO equipment_instance_status VALUES (9001, 'STATUS', 'AttackPower', 800000000.0, 'monster-loot')");
        st.execute("INSERT INTO equipment_instance_status VALUES (9002, 'STATUS', 'AttackPower', 800000000.0, 'monster-loot')");
        st.execute("INSERT INTO equipment_instance_status VALUES (9001, 'STATUS', 'AttackSpeed', 0.08, 'monster-loot')");
        st.execute("INSERT INTO equipment_instance_status VALUES (9002, 'STATUS', 'AttackSpeed', 0.08, 'monster-loot')");
        st.execute("INSERT INTO equipment_instance_status VALUES (9003, 'STATUS', 'AttackSpeed', 2.5, 'monster-loot')");
      }
      EquipmentSnapshot.Item weapon = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1, 9001L, "WPN_AGG", null, 1, 1L, 70, "EPIC",
          100f, 1, Map.of("AttackPower", 800_000_000f, "AttackSpeed", 0.08f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot.Item ring = new EquipmentSnapshot.Item(
          "RING", 2, 9002L, "RING_AGG", null, 2, 2L, 70, "EPIC",
          100f, 1, Map.of("AttackPower", 800_000_000f, "AttackSpeed", 0.08f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot.Item broken = new EquipmentSnapshot.Item(
          "EARRING", 3, 9003L, "BROKEN_AGG", null, 3, 3L, 70, "EPIC",
          0f, 1, Map.of("AttackSpeed", 2.5f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(weapon, ring, broken), "rev-agg");
      WornOptionAudit.AuditReport report = WornOptionAudit.audit(
          db, snapshot, new PlayerStatusCalculator.Result(Map.of("AttackPower", 1_000_000_000.0), "p-agg"));

      WornOptionAudit.Anomaly aggAtk = report.anomalies().stream()
          .filter(a -> "AGGREGATE".equals(a.kind()) && "AttackPower".equals(a.stat()))
          .findFirst().orElse(null);
      check(aggAtk != null, "Expected cross-slot AGGREGATE AttackPower anomaly: " + report.anomalies());
      check(aggAtk.status() == WornOptionAudit.Status.OUT_OF_BOUNDS
              && "AGGREGATE_OUT_OF_BOUNDS".equals(aggAtk.disposition())
              && Math.abs(aggAtk.rawValue() - 1_600_000_000.0) < 1.0,
          "Unexpected aggregate anomaly details: " + aggAtk);
      boolean speedFlagged = report.anomalies().stream()
          .anyMatch(a -> "AttackSpeed".equals(a.stat()));
      check(!speedFlagged, "AttackSpeed 0.08+0.08 (ignoring broken 2.5) must not flag anomaly: " + report.anomalies());
    }
  }

  private static void verifyUnknownKeyRejectionWithCatalog(Path tempDir) throws Exception {
    try (Database db = new Database(tempDir.resolve("unknown.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO DefaultStatusData VALUES (1, 'AttackPower', 'Float', NULL)");
        st.execute("INSERT INTO character_inventory VALUES (9101, 7001, 1)");
        st.execute("INSERT INTO equipment_instance_status VALUES (9101, 'STATUS', 'AttackPower', 100.0, 'monster-loot')");
        st.execute("INSERT INTO equipment_instance_status VALUES (9101, 'STATUS', 'SpoofedUnknownStat', 999999.0, 'monster-loot')");
      }
      EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1, 9101L, "WPN_SPOOF", null, 1, 1L, 70, "EPIC",
          100f, 1, Map.of("AttackPower", 100f, "SpoofedUnknownStat", 999_999f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-spoof");
      PlayerStatusCalculator.Result pub = new PlayerStatusCalculator.Result(Map.of("AttackPower", 100.0), "p-spoof");

      WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, pub);
      WornOptionAudit.Anomaly spoof = report.anomalies().stream()
          .filter(a -> "SpoofedUnknownStat".equals(a.stat()))
          .findFirst().orElse(null);
      check(spoof != null && spoof.status() == WornOptionAudit.Status.UNSUPPORTED_TYPE,
          "SpoofedUnknownStat must be rejected as UNSUPPORTED_TYPE: " + report.anomalies());
      check(report.entries().stream().noneMatch(e -> "SpoofedUnknownStat".equals(e.stat())),
          "SpoofedUnknownStat must not appear in entries: " + report.entries());

      WornOptionAudit.AuditReport byFormula = WornOptionAudit.audit(
          db, snapshot, pub, Map.of(), Map.of("AttackPower", "Float"));
      check(byFormula.anomalies().stream().anyMatch(
              a -> "SpoofedUnknownStat".equals(a.stat()) && a.status() == WornOptionAudit.Status.UNSUPPORTED_TYPE),
          "formulaTypes catalog must trigger requireKnownType=true: " + byFormula.anomalies());

      WornOptionAudit.AuditReport emptyCatalog = WornOptionAudit.audit(db, snapshot, pub, Map.of(), Map.of());
      check(!emptyCatalog.hasAnomalies(),
          "Empty metadata and formulaTypes must remain compatible without false positives: " + emptyCatalog.anomalies());

      WornOptionAudit.AuditReport forcedStrict = WornOptionAudit.audit(db, snapshot, pub, Map.of(), Map.of(), true);
      check(forcedStrict.anomalies().stream().anyMatch(a -> a.status() == WornOptionAudit.Status.UNSUPPORTED_TYPE),
          "Explicit 6-arg requireKnownType=true must reject unknown keys: " + forcedStrict.anomalies());
    }
  }

  private static void verifyP12ThreeSourcesAndMissingTableSafety(Path tempDir) throws Exception {
    Path resRoot = tempDir.resolve("p12-res");
    writeDiceFixture(resRoot);
    String prevResRoot = System.getProperty("jfzr.resource.root");
    try (Database db = new Database(tempDir.resolve("p12.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1, 9201L, "WPN_P12", null, 1, 1L, 70, "EPIC",
          100f, 1, Map.of(), Map.of("AttackPower", 600_000_000f), 100f, 0, Map.of());
      EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-p12");
      PlayerStatusCalculator.Result pub = new PlayerStatusCalculator.Result(
          Map.of("AttackPower", 1_000_000_000.0, "Strength", 50.0, "Critical", 25.0), "p-p12");

      WornOptionAudit.AuditReport noTables = WornOptionAudit.audit(db, snapshot, pub);
      check(!noTables.hasAnomalies(), "Missing P12 tables must return 0 anomalies: " + noTables.anomalies());

      seedP12TablesAndData(db);
      System.setProperty("jfzr.resource.root", resRoot.toString());
      JewelRuleCatalog.setTestOverride(new JewelRuleCatalog.Rules(
          Map.of(), Map.of(),
          Map.of("JWL_ATK", new JewelRuleCatalog.JewelSpec(
              "JWL_ATK", Set.of(), Set.of(), 0L,
              Map.of("AttackPower", 500_000_000f, "SpoofedP12Stat", 10.0f))),
          Map.of()));
      StarEngraveRuleCatalog.LevelRule dummyLevel = new StarEngraveRuleCatalog.LevelRule(
          0,
          new StarEngraveRuleCatalog.PieceRule(1, 0L, List.of(), 1.0, 0.0, 1),
          new StarEngraveRuleCatalog.LevelUpRule(0L, List.of()));
      StarEngraveRuleCatalog.setTestOverride(new StarEngraveRuleCatalog.RuleSet(
          5, Map.of(0, dummyLevel), Map.of(3, Map.of("Strength", 50.0f, "MaxHp", 1e12f))));

      Map<String, Metadata> meta = Map.of(
          "AttackPower", new Metadata("Float", null, null),
          "Strength", new Metadata("Float", null, null),
          "Critical", new Metadata("Float", null, null),
          "MaxHp", new Metadata("Float", null, null));
      WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, pub, meta, Map.of());

      Set<String> p12Sources = report.entries().stream()
          .filter(e -> "P12".equals(e.kind()))
          .map(WornOptionAudit.Entry::source)
          .collect(Collectors.toSet());
      check(p12Sources.contains("p12_item_jewel_sockets")
              && p12Sources.contains("p12_item_star_engrave")
              && p12Sources.contains("p12_dice_reforge_state"),
          "All 3 P12 sources must be audited into entries: " + report.entries());
      check(report.anomalies().stream().anyMatch(
              a -> "P12".equals(a.kind()) && "p12_item_jewel_sockets".equals(a.source())
                  && "SpoofedP12Stat".equals(a.stat()) && a.status() == WornOptionAudit.Status.UNSUPPORTED_TYPE),
          "Unknown P12 jewel stat must produce UNSUPPORTED_TYPE anomaly: " + report.anomalies());
      check(report.anomalies().stream().anyMatch(
              a -> "P12".equals(a.kind()) && "p12_item_star_engrave".equals(a.source())
                  && "MaxHp".equals(a.stat()) && a.status() == WornOptionAudit.Status.OUT_OF_BOUNDS),
          "Out-of-bounds P12 star engrave stat must produce OUT_OF_BOUNDS anomaly: " + report.anomalies());
      check(report.anomalies().stream().anyMatch(
              a -> "AGGREGATE".equals(a.kind()) && "AttackPower".equals(a.stat())
                  && "AGGREGATE_OUT_OF_BOUNDS".equals(a.disposition())),
          "P12 AttackPower (5e8) + baseStatus (6e8) must trigger AGGREGATE_OUT_OF_BOUNDS: " + report.anomalies());
    } finally {
      JewelRuleCatalog.clearTestOverride();
      StarEngraveRuleCatalog.clearTestOverride();
      if (prevResRoot == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevResRoot);
      }
    }
  }

  private static void verifyPerItemRowLimitIsolation(Path tempDir) throws Exception {
    try (Database db = new Database(tempDir.resolve("rowlimit.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      Map<String, Float> manyStats = new LinkedHashMap<>();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO character_inventory VALUES (9301, 7001, 1), (9302, 7001, 1)");
        for (int i = 1; i <= 257; i++) {
          String stat = String.format("Stat%03d", i);
          manyStats.put(stat, 1.0f);
          st.execute("INSERT INTO equipment_instance_status VALUES (9301, 'STATUS', '"
              + stat + "', 1.0, 'monster-loot')");
        }
        st.execute("INSERT INTO equipment_instance_status VALUES (9302, 'STATUS', 'AttackPower', 1e12, 'monster-loot')");
      }
      EquipmentSnapshot.Item bloated = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1, 9301L, "WPN_257", null, 1, 1L, 70, "EPIC",
          100f, 1, manyStats, Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot.Item second = new EquipmentSnapshot.Item(
          "RING", 2, 9302L, "RING_BAD", null, 2, 2L, 70, "EPIC",
          100f, 1, Map.of("AttackPower", 1e12f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(bloated, second), "rev-limit");

      WornOptionAudit.AuditReport report = WornOptionAudit.audit(
          db, snapshot, new PlayerStatusCalculator.Result(Map.of(), "p-limit"));
      check(report.anomalies().stream().anyMatch(
              a -> a.instanceId() == 9301L
                  && "ITEM_STATUS_ROW_LIMIT_EXCEEDED".equals(a.disposition())
                  && a.status() == WornOptionAudit.Status.OUT_OF_BOUNDS),
          "Item 1 with 257 rows must record ITEM_STATUS_ROW_LIMIT_EXCEEDED: " + report.anomalies());
      check(report.anomalies().stream().anyMatch(
              a -> a.instanceId() == 9302L
                  && "AttackPower".equals(a.stat())
                  && a.status() == WornOptionAudit.Status.OUT_OF_BOUNDS),
          "Item 2 must still be audited after Item 1 exceeds row limit: " + report.anomalies());
    }
  }

  private static void seedP12TablesAndData(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE p12_item_jewel_sockets ("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
          + "socket_count INTEGER NOT NULL DEFAULT 1, primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
          + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', "
          + "secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 1, "
          + "PRIMARY KEY (character_id, item_row_id))");
      st.execute("CREATE TABLE p12_item_star_engrave ("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
          + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 1, "
          + "PRIMARY KEY (character_id, item_row_id))");
      st.execute("CREATE TABLE p12_dice_reforge_state ("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
          + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
          + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL DEFAULT 1, "
          + "PRIMARY KEY (character_id, instance_id, option_slot))");
      st.execute("INSERT INTO p12_item_jewel_sockets(character_id, item_row_id, primary_jewel_id, secondary_jewel_id) "
          + "VALUES (7001, 9201, 'JWL_ATK', '')");
      st.execute("INSERT INTO p12_item_star_engrave(character_id, item_row_id, star_level) VALUES (7001, 9201, 3)");
      st.execute("INSERT INTO p12_dice_reforge_state(character_id, instance_id, option_slot, event_option_id) "
          + "VALUES (7001, 9201, 0, 'OPT_CRIT_25')");
    }
  }

  private static void writeDiceFixture(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database/Item"));
    Files.writeString(dbDir.resolve("DiceInfo.xml"),
        "<DiceInfoList><Dice ItemId=\"WPN_P12\" MaterialItemId=\"MAT\" MaterialCount=\"1\" "
            + "GoldCost=\"10\" SlotCount=\"1\"><Option EventOptionId=\"OPT_CRIT_25\" Weight=\"100\"/></Dice></DiceInfoList>",
        StandardCharsets.UTF_8);
    Files.writeString(resRoot.resolve("Common/Database/EventOptionInfoList.xml"),
        "<EventOptionInfoList><Option EventOptionId=\"OPT_CRIT_25\" StatusKey=\"Critical\" StatusValue=\"25.0\"/></EventOptionInfoList>",
        StandardCharsets.UTF_8);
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
