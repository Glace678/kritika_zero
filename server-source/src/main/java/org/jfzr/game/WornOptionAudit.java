/* 【模块职责】只读审计已穿戴装备多来源词条（STATUS/ENHANCE）与面板上下界一致性，显式产出合法条目与异常记录。
 * 【上游入口与下游输出】ActorEquipmentStatusSync 在 0x221A 发包前默认调用；与 StatusItemProjection 共享上下界口径。
 * 【线程模型与不变量】只读查询已穿戴实例并带 LIMIT 防护；不写数据库、技能、角色或协议，绝不静默跳过非有限或超界词条。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整审计来源或异常口径后运行 WornOptionAuditRegression 与 Phase19StatusProjectionProof。
 */

package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WornOptionAudit {
  private static final Logger LOG = LoggerFactory.getLogger(WornOptionAudit.class);
  private static final String QUERY = """
      SELECT s.kind, COALESCE(s.source, ''), s.status_key, s.value
        FROM equipment_instance_status AS s
        JOIN character_inventory AS i ON i.id=s.instance_id
       WHERE i.character_id=? AND i.id=? AND i.equipped=1
         AND s.kind IN ('STATUS', 'ENHANCE')
       ORDER BY s.kind, s.status_key LIMIT 257
      """;
  private static final ConcurrentHashMap<Path, StatusFormulaSource> FORMULA_SOURCES =
      new ConcurrentHashMap<>();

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

  private record AuditContext(
      Database db,
      long characterId,
      PlayerStatusCalculator.Result published,
      Map<String, Metadata> metadata,
      Map<String, String> formulaTypes,
      boolean requireKnownType,
      StatusItemProjection projection,
      StatusItemProjection.P12Context p12,
      List<Entry> entries,
      List<Anomaly> anomalies,
      Map<String, Double> aggregateByStat) {}

  private WornOptionAudit() {}

  public static List<Entry> inspect(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published) throws SQLException {
    return audit(db, equipment, published).entries();
  }

  public static AuditReport audit(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published) throws SQLException {
    Map<String, Metadata> metadata = StatusStatBounds.loadDefaultStatusMetadata(db);
    Map<String, String> formulaTypes = loadFormulaTypes(db);
    return audit(db, equipment, published, metadata, formulaTypes);
  }

  public static AuditReport audit(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes) throws SQLException {
    Map<String, Metadata> safeMeta = metadata == null ? Map.of() : metadata;
    Map<String, String> safeTypes = formulaTypes == null ? Map.of() : formulaTypes;
    boolean requireKnownType = !safeMeta.isEmpty() || !safeTypes.isEmpty();
    return audit(db, equipment, published, safeMeta, safeTypes, requireKnownType);
  }

  public static AuditReport audit(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published, Map<String, Metadata> metadata,
      Map<String, String> formulaTypes, boolean requireKnownType) throws SQLException {
    Map<String, Metadata> safeMeta = metadata == null ? Map.of() : metadata;
    Map<String, String> safeTypes = formulaTypes == null ? Map.of() : formulaTypes;
    StatusItemProjection projection = new StatusItemProjection(db);
    StatusItemProjection.P12Context p12 = projection.loadP12Context(equipment.characterId());
    AuditContext ctx = new AuditContext(
        db, equipment.characterId(), published, safeMeta, safeTypes, requireKnownType,
        projection, p12, new ArrayList<>(), new ArrayList<>(), new LinkedHashMap<>());
    int steps = ZenithWeaponCurve.steps(db.solo(), equipment);
    Set<Long> seenInstanceIds = new HashSet<>();
    try (Connection connection = db.open();
        PreparedStatement select = connection.prepareStatement(QUERY)) {
      select.setLong(1, equipment.characterId());
      for (var item : equipment.items()) {
        boolean contributesToPanel = isPanelEligible(item, seenInstanceIds);
        select.setLong(2, item.inventoryId());
        visit(ctx, select, item, steps, contributesToPanel);
      }
    }
    auditAggregates(ctx);
    return new AuditReport(equipment.characterId(), ctx.entries(), ctx.anomalies());
  }

  private static boolean isPanelEligible(
      EquipmentSnapshot.Item item, Set<Long> seenInstanceIds) {
    if (item.inventoryId() > 0L && !seenInstanceIds.add(item.inventoryId())) {
      return false;
    }
    return !(item.maxDurability() > 0.0F && item.durability() <= 0.0F);
  }

  private static Map<String, String> loadFormulaTypes(Database db) {
    Path formulaDir = resolveFormulaDir(db);
    if (formulaDir == null
        || !Files.isRegularFile(formulaDir.resolve("PlayerStatus.lua"))
        || !Files.isRegularFile(formulaDir.resolve("UpdateStatus.lua"))) {
      return Map.of();
    }
    StatusFormulaSource source = FORMULA_SOURCES.computeIfAbsent(formulaDir, StatusFormulaSource::new);
    try {
      synchronized (source) {
        return source.load().types();
      }
    } catch (Exception failure) {
      LOG.warn("[WornOptionAudit] Failed loading formula types from {}: {}",
          formulaDir, failure.getMessage());
      return Map.of();
    }
  }

  private static Path resolveFormulaDir(Database db) {
    String envRoot = System.getenv("JFZR_RESOURCE_ROOT");
    if (envRoot != null && !envRoot.isBlank()) {
      return Path.of(envRoot.trim()).toAbsolutePath().normalize().resolve("Common/Script/Formula");
    }
    if (db == null || db.file() == null || db.file().getParent() == null) {
      return null;
    }
    return db.file().getParent().resolve("../../Resource/Common/Script/Formula")
        .toAbsolutePath().normalize();
  }

  private static void visit(AuditContext ctx, PreparedStatement select,
      EquipmentSnapshot.Item item, int steps, boolean contributesToPanel) throws SQLException {
    int fields = 0;
    int rank = ZenithWeaponCurve.primaryRank(item, steps);
    Set<String> auditedKeys = new HashSet<>();
    try (ResultSet rows = select.executeQuery()) {
      while (rows.next()) {
        if (++fields > 256) {
          ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(),
              "STATUS", "equipment_instance_status", "*", fields,
              Status.OUT_OF_BOUNDS, "ITEM_STATUS_ROW_LIMIT_EXCEEDED"));
          break;
        }
        String kind = rows.getString(1);
        String source = rows.getString(2);
        String key = rows.getString(3);
        double rawValue = readRawDouble(rows, 4);
        auditedKeys.add(kind + "|" + key);
        auditDbRow(ctx, item, rank, kind, source, key, rawValue, contributesToPanel);
      }
    }
    auditSnapshotOnly(ctx, item, rank, auditedKeys, contributesToPanel);
    auditP12Bonuses(ctx, item, contributesToPanel);
  }

  private static void auditDbRow(AuditContext ctx, EquipmentSnapshot.Item item, int rank,
      String kind, String source, String key, double rawValue, boolean contributesToPanel) {
    StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
        key, rawValue, ctx.metadata().get(key), ctx.formulaTypes().get(key), ctx.requireKnownType());
    if (!check.ok()) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), kind,
          source, key, rawValue, mapStatus(check.disposition()), check.disposition().name()));
      return;
    }
    float input = (float) rawValue;
    Float snapshot = "ENHANCE".equals(kind) ? item.enhanceFactors().get(key) : item.status().get(key);
    if (snapshot == null || !Float.isFinite(snapshot)
        || Float.floatToRawIntBits(input) != Float.floatToRawIntBits(snapshot)) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), kind,
          source, key, rawValue, Status.SNAPSHOT_MISMATCH, "SNAPSHOT_MISMATCH"));
      return;
    }
    double contribution = resolveContribution(ctx.db(), item, rank, kind, key, input);
    StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
        key, contribution, ctx.metadata().get(key), ctx.formulaTypes().get(key), ctx.requireKnownType());
    if (!effCheck.ok()) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), kind,
          source, key, contribution, mapStatus(effCheck.disposition()),
          "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
      return;
    }
    double panelVal = publishedValue(ctx.published(), key);
    ctx.entries().add(new Entry(ctx.characterId(), item.inventoryId(), item.slot(), kind, source,
        key, input, contribution, panelVal, Status.OK));
    if (contributesToPanel && "STATUS".equals(kind) && StatusItemProjection.usesItemStatus(item, key)) {
      ctx.aggregateByStat().merge(key, contribution, Double::sum);
    }
  }

  private static void auditSnapshotOnly(AuditContext ctx, EquipmentSnapshot.Item item, int rank,
      Set<String> auditedKeys, boolean contributesToPanel) {
    scanSnapshotMap(ctx, item, rank, "STATUS", item.status(), auditedKeys, contributesToPanel);
    scanSnapshotMap(ctx, item, rank, "BASE", item.baseStatus(), auditedKeys, contributesToPanel);
    scanSnapshotMap(ctx, item, rank, "ENHANCE", item.enhanceFactors(), auditedKeys, contributesToPanel);
    auditPanelAttackPower(ctx, item, rank, contributesToPanel);
  }

  private static void auditPanelAttackPower(AuditContext ctx, EquipmentSnapshot.Item item, int rank,
      boolean contributesToPanel) {
    if (item.panelAttackPower() == null) {
      return;
    }
    double panelAtk = item.panelAttackPower();
    StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
        "AttackPower", panelAtk, ctx.metadata().get("AttackPower"),
        ctx.formulaTypes().get("AttackPower"), ctx.requireKnownType());
    if (!check.ok()) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), "PANEL",
          "snapshot", "AttackPower", panelAtk, mapStatus(check.disposition()), check.disposition().name()));
      return;
    }
    if (panelAtk < 0.0) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), "PANEL",
          "snapshot", "AttackPower", panelAtk, Status.OUT_OF_BOUNDS, "NEGATIVE_PANEL_ATTACK_POWER"));
      return;
    }
    double scaled = ctx.db().solo().equipment("AttackPower", rank, panelAtk);
    StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
        "AttackPower", scaled, ctx.metadata().get("AttackPower"),
        ctx.formulaTypes().get("AttackPower"), ctx.requireKnownType());
    if (!effCheck.ok()) {
      ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), "PANEL",
          "snapshot", "AttackPower", scaled, mapStatus(effCheck.disposition()),
          "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
      return;
    }
    if (contributesToPanel) {
      ctx.aggregateByStat().merge("AttackPower", scaled, Double::sum);
    }
  }

  private static void scanSnapshotMap(AuditContext ctx, EquipmentSnapshot.Item item, int rank,
      String kind, Map<String, Float> map, Set<String> auditedKeys, boolean contributesToPanel) {
    for (var entry : map.entrySet()) {
      String key = entry.getKey();
      if (auditedKeys.contains(kind + "|" + key)) {
        continue;
      }
      Float val = entry.getValue();
      double raw = val == null ? Double.NaN : val.doubleValue();
      StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
          key, raw, ctx.metadata().get(key), ctx.formulaTypes().get(key), ctx.requireKnownType());
      if (!check.ok()) {
        ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), kind,
            "snapshot", key, raw, mapStatus(check.disposition()), check.disposition().name()));
        continue;
      }
      if ("ENHANCE".equals(kind)) {
        continue;
      }
      double effective = resolveContribution(ctx.db(), item, rank, kind, key, val);
      StatusStatBounds.CheckResult effCheck = StatusStatBounds.checkItemValue(
          key, effective, ctx.metadata().get(key), ctx.formulaTypes().get(key), ctx.requireKnownType());
      if (!effCheck.ok()) {
        ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), kind,
            "snapshot", key, effective, mapStatus(effCheck.disposition()),
            "REJECTED_EFFECTIVE_" + effCheck.disposition().name()));
        continue;
      }
      if (contributesToPanel && ("BASE".equals(kind) || StatusItemProjection.usesItemStatus(item, key))) {
        ctx.aggregateByStat().merge(key, effective, Double::sum);
      }
    }
  }

  private static void auditP12Bonuses(AuditContext ctx, EquipmentSnapshot.Item item,
      boolean contributesToPanel) {
    List<StatusItemProjection.P12SourceBonus> bonuses =
        ctx.projection().collectItemP12SourceBonuses(item, ctx.p12());
    for (StatusItemProjection.P12SourceBonus bonus : bonuses) {
      String stat = bonus.stat();
      float value = bonus.value();
      StatusStatBounds.CheckResult check = StatusStatBounds.checkItemValue(
          stat, value, ctx.metadata().get(stat), ctx.formulaTypes().get(stat), ctx.requireKnownType());
      if (!check.ok()) {
        ctx.anomalies().add(new Anomaly(ctx.characterId(), item.inventoryId(), item.slot(), "P12",
            bonus.source(), stat, value, mapStatus(check.disposition()), check.disposition().name()));
        continue;
      }
      double panelVal = publishedValue(ctx.published(), stat);
      ctx.entries().add(new Entry(ctx.characterId(), item.inventoryId(), item.slot(), "P12",
          bonus.source(), stat, value, value, panelVal, Status.OK));
      if (contributesToPanel) {
        ctx.aggregateByStat().merge(stat, (double) value, Double::sum);
      }
    }
  }

  private static void auditAggregates(AuditContext ctx) {
    for (var entry : ctx.aggregateByStat().entrySet()) {
      String stat = entry.getKey();
      double total = entry.getValue();
      if (!Double.isFinite(total)) {
        ctx.anomalies().add(new Anomaly(ctx.characterId(), 0L, "AGGREGATE", "AGGREGATE",
            "cross-slot", stat, total, Status.NON_FINITE, "AGGREGATE_NON_FINITE"));
        continue;
      }
      Metadata meta = ctx.metadata().get(stat);
      String type = meta != null ? meta.type() : ctx.formulaTypes().get(stat);
      String effectiveType = type != null ? type : "Float";
      Double explicitMin = meta != null ? meta.min() : null;
      Double explicitMax = meta != null ? meta.max() : null;
      StatusStatBounds.Range panelRange =
          StatusStatBounds.effectivePanelRange(effectiveType, explicitMin, explicitMax);
      double lowerBound = Math.min(0.0, panelRange.min());
      if (total > panelRange.max() || total < lowerBound) {
        ctx.anomalies().add(new Anomaly(ctx.characterId(), 0L, "AGGREGATE", "AGGREGATE",
            "cross-slot", stat, total, Status.OUT_OF_BOUNDS, "AGGREGATE_OUT_OF_BOUNDS"));
      }
    }
  }

  private static double publishedValue(PlayerStatusCalculator.Result published, String key) {
    if (published == null || !published.values().containsKey(key)) {
      return 0.0;
    }
    return published.values().get(key);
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
