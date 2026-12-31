/* 【模块职责】只读审计已穿戴装备多来源词条（STATUS/ENHANCE）与面板上下界一致性，显式产出合法条目与异常记录。
 * 【上游入口与下游输出】ActorEquipmentStatusSync 在 0x221A 发包前默认调用；与 StatusItemProjection 共享上下界口径。
 * 【线程模型与不变量】只读查询已穿戴实例并带 LIMIT 防护；不写数据库、技能、角色或协议，绝不静默跳过非有限或超界词条。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整审计来源或异常口径后运行 WornOptionAuditRegression 与 Phase19StatusProjectionProof。
 */

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator.Metadata;

public final class WornOptionAudit {
  private static final String P12_BASE_STATUS_SOURCE = "P12_BASE_STATUS";
  private static final String QUERY = """
      SELECT s.kind, COALESCE(s.source, ''), s.status_key, s.value
        FROM equipment_instance_status AS s
        JOIN character_inventory AS i ON i.id=s.instance_id
       WHERE i.character_id=? AND i.id=? AND i.equipped=1
         AND s.kind IN ('STATUS', 'ENHANCE')
       ORDER BY s.kind, s.status_key LIMIT 257
      """;

  public enum Status {
    OK,
    NON_FINITE,
    OUT_OF_BOUNDS,
    SNAPSHOT_MISMATCH,
    UNSUPPORTED_TYPE
  }

  public record Entry(
      long characterId,
      long instanceId,
      String slot,
      String kind,
      String source,
      String stat,
      float resolvedItemValue,
      double panelContribution,
      double finalPanelValue,
      Status status) {}

  public record Anomaly(
      long characterId,
      long instanceId,
      String slot,
      String kind,
      String source,
      String stat,
      double rawValue,
      Status status,
      String disposition) {}

  public record AuditReport(long characterId, List<Entry> entries, List<Anomaly> anomalies) {
    public AuditReport {
      entries = List.copyOf(entries);
      anomalies = List.copyOf(anomalies);
    }

    public boolean hasAnomalies() {
      return !anomalies.isEmpty();
    }
  }

  private WornOptionAudit() {}

  public static List<Entry> inspect(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published) throws SQLException {
    return audit(db, equipment, published).entries();
  }

  public static AuditReport audit(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published) throws SQLException {
    Map<String, Metadata> metadata = StatusStatBounds.loadDefaultStatusMetadata(db);
    return audit(db, equipment, published, metadata, Map.of());
  }

  public static AuditReport audit(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes) throws SQLException {
    Map<String, Metadata> safeMeta = metadata == null ? Map.of() : metadata;
    Map<String, String> safeTypes = formulaTypes == null ? Map.of() : formulaTypes;
    List<Entry> entries = new ArrayList<>();
    List<Anomaly> anomalies = new ArrayList<>();
    int steps = ZenithWeaponCurve.steps(db.solo(), equipment);
    try (Connection connection = db.open();
        PreparedStatement select = connection.prepareStatement(QUERY)) {
      select.setLong(1, equipment.characterId());
      for (var item : equipment.items()) {
        select.setLong(2, item.inventoryId());
        visit(db, select, equipment.characterId(), item, steps, published, safeMeta, safeTypes,
            entries, anomalies);
      }
    }
    return new AuditReport(equipment.characterId(), entries, anomalies);
  }

  private static void visit(Database db, PreparedStatement select, long characterId,
      EquipmentSnapshot.Item item, int steps, PlayerStatusCalculator.Result published,
      Map<String, Metadata> metadata, Map<String, String> formulaTypes,
      List<Entry> entries, List<Anomaly> anomalies) throws SQLException {
    int fields = 0;
    int rank = ZenithWeaponCurve.primaryRank(item, steps);
    Set<String> auditedKeys = new HashSet<>();
    try (ResultSet rows = select.executeQuery()) {
      while (rows.next()) {
        if (++fields > 256) {
          throw new SQLException("Invalid count of resolved item statuses");
        }
        String kind = rows.getString(1);
        String source = rows.getString(2);
        String key = rows.getString(3);
        double rawValue = readRawDouble(rows, 4);
        String channel = snapshotChannel(kind, source);
        if (auditDbRow(db, characterId, item, rank, kind, channel, source, key, rawValue,
            published, metadata, formulaTypes, entries, anomalies)) {
          auditedKeys.add(channel + "|" + key);
        }
      }
    }
    auditSnapshotOnly(db, characterId, item, rank, auditedKeys, metadata, formulaTypes, anomalies);
  }

  private static boolean auditDbRow(Database db, long characterId, EquipmentSnapshot.Item item,
      int rank, String kind, String channel, String source, String key, double rawValue,
      PlayerStatusCalculator.Result published, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes, List<Entry> entries, List<Anomaly> anomalies) {
    StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
        key, rawValue, metadata.get(key), formulaTypes.get(key), false);
    if (!check.ok()) {
      Status status = mapStatus(check.disposition());
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), kind, source,
          key, rawValue, status, check.disposition().name()));
      return false;
    }
    float input = (float) rawValue;
    Float snapshot = snapshotValue(item, channel, key);
    if (snapshot == null || !Float.isFinite(snapshot)
        || Float.floatToRawIntBits(input) != Float.floatToRawIntBits(snapshot)) {
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), kind, source,
          key, rawValue, Status.SNAPSHOT_MISMATCH, "SNAPSHOT_MISMATCH"));
      return false;
    }
    double contribution = resolveContribution(db, item, rank, channel, key, input);
    StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
        key, contribution, metadata.get(key), formulaTypes.get(key), false);
    if (!effCheck.ok()) {
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), kind, source,
          key, contribution, mapStatus(effCheck.disposition()), "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
      return false;
    }
    double panelVal = published != null && published.values().containsKey(key)
        ? published.values().get(key) : 0.0;
    entries.add(new Entry(characterId, item.inventoryId(), item.slot(), kind, source,
        key, input, contribution, panelVal, Status.OK));
    return true;
  }

  private static String snapshotChannel(String kind, String source) {
    if ("STATUS".equals(kind) && P12_BASE_STATUS_SOURCE.equals(source)) {
      return "BASE";
    }
    return kind;
  }

  private static Float snapshotValue(EquipmentSnapshot.Item item, String channel, String key) {
    return switch (channel) {
      case "ENHANCE" -> item.enhanceFactors().get(key);
      case "BASE" -> item.baseStatus().get(key);
      default -> item.status().get(key);
    };
  }

  private static void auditSnapshotOnly(Database db, long characterId, EquipmentSnapshot.Item item,
      int rank, Set<String> auditedKeys, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes, List<Anomaly> anomalies) {
    scanSnapshotMap(db, characterId, item, rank, "STATUS", item.status(), auditedKeys, metadata,
        formulaTypes, anomalies);
    scanSnapshotMap(db, characterId, item, rank, "BASE", item.baseStatus(), auditedKeys, metadata,
        formulaTypes, anomalies);
    scanSnapshotMap(db, characterId, item, rank, "ENHANCE", item.enhanceFactors(), auditedKeys,
        metadata, formulaTypes, anomalies);
    auditPanelAttackPower(db, characterId, item, rank, metadata, formulaTypes, anomalies);
  }

  private static void auditPanelAttackPower(Database db, long characterId,
      EquipmentSnapshot.Item item, int rank, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes, List<Anomaly> anomalies) {
    if (item.panelAttackPower() == null) {
      return;
    }
    double panelAtk = item.panelAttackPower();
    StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
        "AttackPower", panelAtk, metadata.get("AttackPower"), formulaTypes.get("AttackPower"), false);
    if (!check.ok()) {
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), "PANEL", "snapshot",
          "AttackPower", panelAtk, mapStatus(check.disposition()), check.disposition().name()));
      return;
    }
    if (panelAtk < 0.0) {
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), "PANEL", "snapshot",
          "AttackPower", panelAtk, Status.OUT_OF_BOUNDS, "NEGATIVE_PANEL_ATTACK_POWER"));
      return;
    }
    double scaled = db.solo().equipment("AttackPower", rank, panelAtk);
    StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
        "AttackPower", scaled, metadata.get("AttackPower"), formulaTypes.get("AttackPower"), false);
    if (!effCheck.ok()) {
      anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), "PANEL", "snapshot",
          "AttackPower", scaled, mapStatus(effCheck.disposition()),
          "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
    }
  }

  private static void scanSnapshotMap(Database db, long characterId, EquipmentSnapshot.Item item,
      int rank, String kind, Map<String, Float> map, Set<String> auditedKeys,
      Map<String, Metadata> metadata, Map<String, String> formulaTypes, List<Anomaly> anomalies) {
    for (var entry : map.entrySet()) {
      String key = entry.getKey();
      if (auditedKeys.contains(kind + "|" + key)) {
        continue;
      }
      Float val = entry.getValue();
      double raw = val == null ? Double.NaN : val.doubleValue();
      StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
          key, raw, metadata.get(key), formulaTypes.get(key), false);
      if (!check.ok()) {
        anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), kind, "snapshot",
            key, raw, mapStatus(check.disposition()), check.disposition().name()));
        continue;
      }
      if ("ENHANCE".equals(kind)) {
        continue;
      }
      double effective = resolveContribution(db, item, rank, kind, key, val);
      StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
          key, effective, metadata.get(key), formulaTypes.get(key), false);
      if (!effCheck.ok()) {
        anomalies.add(new Anomaly(characterId, item.inventoryId(), item.slot(), kind, "snapshot",
            key, effective, mapStatus(effCheck.disposition()),
            "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
      }
    }
  }

  private static double resolveContribution(Database db, EquipmentSnapshot.Item item,
      int rank, String kind, String key, float input) {
    if ("ENHANCE".equals(kind)
        || ("STATUS".equals(kind) && !StatusItemProjection.usesItemStatus(item, key))) {
      return 0.0;
    }
    return StatusItemProjection.effectiveItemStatus(db, item, rank, key, input);
  }

  private static double readRawDouble(ResultSet rows, int columnIndex) throws SQLException {
    Object raw = rows.getObject(columnIndex);
    if (raw == null) {
      return Double.NaN;
    }
    if (raw instanceof Number number) {
      return number.doubleValue();
    }
    try {
      return Double.parseDouble(raw.toString().trim());
    } catch (NumberFormatException ignored) {
      return Double.NaN;
    }
  }

  private static Status mapStatus(StatusStatBounds.Disposition disposition) {
    return switch (disposition) {
      case REJECTED_NON_FINITE -> Status.NON_FINITE;
      case REJECTED_OUT_OF_BOUNDS, CLAMPED_OUT_OF_BOUNDS -> Status.OUT_OF_BOUNDS;
      case REJECTED_UNSUPPORTED_TYPE -> Status.UNSUPPORTED_TYPE;
      case OK -> Status.OK;
    };
  }
}
