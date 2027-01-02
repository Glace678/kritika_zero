// 【职责】验证 WornOptionAudit.auditSnapshotOnly 与 StatusItemProjection 在 Solo 缩放与负 panelAttackPower 上的口径一致。
// 【输入】临时 SQLite、Solo/非 Solo 配置与构造装备快照，不依赖线上库或控制台。
// 【边界】只读审计不写库，覆盖负面板攻击、Solo 缩放超界、非 Solo 无误报及 ENHANCE 不缩放契约。
// 【入口】运行 main，打印 L137WornOptionAuditParityTest PASS 并以退出码 0 结束。
package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.WornOptionAudit;

public final class L137WornOptionAuditParityTest {
  private static final long CHAR_ID = 9101L;
  private static final SoloBalance SOLO_1_5X = new SoloBalance(true, 0, 0, 0, 1, 12, 500);

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l137-worn-option-audit-parity");
    try (Database soloDb = new Database(tempDir.resolve("solo.db").toString(), SOLO_1_5X);
        Database vanillaDb = new Database(tempDir.resolve("vanilla.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(soloDb);
      seedSchema(vanillaDb);
      verifyNegativePanelAttackPower(vanillaDb);
      verifyNegativePanelAttackPower(soloDb);
      verifyNonFinitePanelAttackPower(soloDb);
      verifySoloScaledPanelAttackPowerOverflow(soloDb);
      verifySoloScaledBaseAndSnapshotStatusOverflow(soloDb);
      verifyNonSoloNoFalsePositives(vanillaDb);
      verifyEnhanceNotSoloScaledAndPanelOverridesStatusAttackPower(soloDb);
      verifyDuplicateInstanceIdDeduplicatedInAggregate(vanillaDb);
      verifyThreeArgAuditAutoLoadsFormulaTypes(tempDir);
    }
    System.out.println("L137WornOptionAuditParityTest PASS");
  }

  private static void verifyNegativePanelAttackPower(Database db) throws Exception {
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9201L, "WPN_NEG_PANEL", -500.0, 1, 1L, 70, "EPIC",
        100f, 1, Map.of(), Map.of(), 100f, 10, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-neg");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    check(report.hasAnomalies(), "Negative panelAttackPower=-500.0 must be reported as anomaly");
    WornOptionAudit.Anomaly anomaly = findAnomaly(report, "PANEL", "AttackPower");
    check(anomaly != null, "Expected PANEL/AttackPower anomaly, got " + report.anomalies());
    check(anomaly.status() == WornOptionAudit.Status.OUT_OF_BOUNDS,
        "Expected Status.OUT_OF_BOUNDS, got " + anomaly.status());
    check("NEGATIVE_PANEL_ATTACK_POWER".equals(anomaly.disposition()),
        "Expected NEGATIVE_PANEL_ATTACK_POWER disposition, got " + anomaly.disposition());
    check(Double.compare(anomaly.rawValue(), -500.0) == 0,
        "Expected rawValue=-500.0, got " + anomaly.rawValue());
  }

  private static void verifyNonFinitePanelAttackPower(Database db) throws Exception {
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9202L, "WPN_NAN_PANEL", Double.NaN, 1, 1L, 70, "EPIC",
        100f, 1, Map.of(), Map.of(), 100f, 10, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-nan");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    WornOptionAudit.Anomaly anomaly = findAnomaly(report, "PANEL", "AttackPower");
    check(anomaly != null && anomaly.status() == WornOptionAudit.Status.NON_FINITE,
        "NaN panelAttackPower must be reported as NON_FINITE, got " + report.anomalies());
  }

  private static void verifySoloScaledPanelAttackPowerOverflow(Database db) throws Exception {
    // Raw 800_000_000.0 is within DEFAULT_FLOAT_MAX (1e9), but +10 with 500 bps scales 1.5x to 1.2e9.
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9203L, "WPN_SCALED_PANEL", 800_000_000.0, 1, 1L, 70, "EPIC",
        100f, 1, Map.of(), Map.of(), 100f, 10, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-panel-scale");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    WornOptionAudit.Anomaly anomaly = findAnomaly(report, "PANEL", "AttackPower");
    check(anomaly != null, "Solo-scaled panelAttackPower overflow must be reported: " + report.anomalies());
    check(anomaly.status() == WornOptionAudit.Status.OUT_OF_BOUNDS,
        "Expected Status.OUT_OF_BOUNDS, got " + anomaly.status());
    check(anomaly.disposition().startsWith("REJECTED_EFFECTIVE_"),
        "Expected REJECTED_EFFECTIVE_* disposition, got " + anomaly.disposition());
    check(Math.abs(anomaly.rawValue() - 1_200_000_000.0) < 1.0,
        "Expected scaled value 1.2e9, got " + anomaly.rawValue());
  }

  private static void verifySoloScaledBaseAndSnapshotStatusOverflow(Database db) throws Exception {
    // Both baseStatus (Strength, AttackPower) and snapshot-only status (MaxHp) are legal raw (8e8),
    // but exceed 1e9 after 1.5x Solo scaling at +10.
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "HELMET", 2, 9204L, "HELM_SCALED", 1000.0, 2, 2L, 70, "EPIC",
        100f, 1,
        Map.of("MaxHp", 800_000_000f),
        Map.of("Strength", 800_000_000f, "AttackPower", 800_000_000f),
        100f, 10, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-base-status-scale");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    WornOptionAudit.Anomaly baseStr = findAnomaly(report, "BASE", "Strength");
    check(baseStr != null
            && baseStr.status() == WornOptionAudit.Status.OUT_OF_BOUNDS
            && baseStr.disposition().startsWith("REJECTED_EFFECTIVE_"),
        "Solo-scaled baseStatus Strength overflow must be reported: " + report.anomalies());

    WornOptionAudit.Anomaly baseAtk = findAnomaly(report, "BASE", "AttackPower");
    check(baseAtk != null
            && baseAtk.status() == WornOptionAudit.Status.OUT_OF_BOUNDS
            && baseAtk.disposition().startsWith("REJECTED_EFFECTIVE_"),
        "Solo-scaled baseStatus AttackPower overflow must be reported even with panelAttackPower: "
            + report.anomalies());

    WornOptionAudit.Anomaly statusHp = findAnomaly(report, "STATUS", "MaxHp");
    check(statusHp != null
            && statusHp.status() == WornOptionAudit.Status.OUT_OF_BOUNDS
            && statusHp.disposition().startsWith("REJECTED_EFFECTIVE_"),
        "Solo-scaled snapshot-only STATUS MaxHp overflow must be reported: " + report.anomalies());
  }

  private static void verifyNonSoloNoFalsePositives(Database db) throws Exception {
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9205L, "WPN_VANILLA", 800_000_000.0, 1, 1L, 70, "EPIC",
        100f, 1,
        Map.of("MaxHp", 800_000_000f),
        Map.of("Strength", 800_000_000f),
        100f, 10, Map.of("AttackPower", 800_000_000f));
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-vanilla");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    check(!report.hasAnomalies(),
        "Non-solo 1.0x scaling must not report false positives for legal 8e8 values, got "
            + report.anomalies());
  }

  private static void verifyEnhanceNotSoloScaledAndPanelOverridesStatusAttackPower(Database db)
      throws Exception {
    // ENHANCE does not participate in Solo scaling; STATUS AttackPower is ignored when panelAttackPower != null.
    EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9206L, "WPN_ENHANCE_OVERRIDE", 5000.0, 1, 1L, 70, "EPIC",
        100f, 1,
        Map.of("AttackPower", 800_000_000f),
        Map.of("Strength", 100.0f),
        100f, 10, Map.of("AttackPower", 800_000_000f));
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-enhance");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());

    check(!report.hasAnomalies(),
        "ENHANCE and panel-overridden STATUS AttackPower must not trigger Solo-scaled anomalies, got "
            + report.anomalies());
  }

  private static void verifyDuplicateInstanceIdDeduplicatedInAggregate(Database db) throws Exception {
    EquipmentSnapshot.Item first = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1, 9209L, "WPN_DUP", 800_000_000.0, 1, 1L, 70, "EPIC",
        100f, 1, Map.of(), Map.of(), 100f, 0, Map.of());
    EquipmentSnapshot.Item duplicate = new EquipmentSnapshot.Item(
        "MAIN_WEAPON_DUP", 2, 9209L, "WPN_DUP", 800_000_000.0, 1, 1L, 70, "EPIC",
        100f, 1, Map.of(), Map.of(), 100f, 0, Map.of());
    EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(first, duplicate), "rev-dup");
    WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());
    check(!report.hasAnomalies(),
        "Duplicate inventoryId > 0L must not double-count into cross-slot aggregate: " + report.anomalies());
  }

  private static void verifyThreeArgAuditAutoLoadsFormulaTypes(Path tempDir) throws Exception {
    Path formulaDir = Files.createDirectories(tempDir.resolve("Resource/Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"DEFAULT\"][\"AttackPower\"].Basis = 100;\n"
            + "PlayerStatus[\"DEFAULT\"][\"AttackPower\"].Increment = 10;\n",
        StandardCharsets.UTF_8);
    Files.writeString(formulaDir.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = {\"AttackPower\"}\n"
            + "function CommonStatusInit(actor)\n"
            + "  actor:SetFloat(\"AttackPower\", 100.0);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "end\n",
        StandardCharsets.UTF_8);
    Path dbDir = Files.createDirectories(tempDir.resolve("server/data"));
    try (Database db = new Database(dbDir.resolve("formula.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      EquipmentSnapshot.Item item = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1, 9210L, "WPN_FORMULA", null, 1, 1L, 70, "EPIC",
          100f, 1, Map.of("AttackPower", 100f, "SpoofedUnknownStat", 999_999f), Map.of(), 100f, 0, Map.of());
      EquipmentSnapshot snapshot = new EquipmentSnapshot(CHAR_ID, List.of(item), "rev-formula");
      WornOptionAudit.AuditReport report = WornOptionAudit.audit(db, snapshot, emptyPublished());
      WornOptionAudit.Anomaly spoof = findAnomaly(report, "STATUS", "SpoofedUnknownStat");
      check(spoof != null && spoof.status() == WornOptionAudit.Status.UNSUPPORTED_TYPE,
          "3-arg audit must auto-load formulaTypes and reject SpoofedUnknownStat: " + report.anomalies());
      check(findAnomaly(report, "STATUS", "AttackPower") == null,
          "Known formula stat AttackPower must not be flagged: " + report.anomalies());
    }
  }

  private static WornOptionAudit.Anomaly findAnomaly(
      WornOptionAudit.AuditReport report, String kind, String stat) {
    return report.anomalies().stream()
        .filter(a -> kind.equals(a.kind()) && stat.equals(a.stat()))
        .findFirst()
        .orElse(null);
  }

  private static PlayerStatusCalculator.Result emptyPublished() {
    return new PlayerStatusCalculator.Result(Map.of(), "panel-empty");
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
