// 【模块职责】锁定 0x297C 与 0xE4FA 原版真值编码称号子组推送帧，并提供登录快照只读投影查询。
// 【上游入口与下游输出】由 L014HiddenAchievementEvaluator 在事务 commit 后生成帧；登录快照层只读查询 TitleSubGroupRewardStatus/StepReward。
// 【线程模型与不变量】无状态纯编码与只读 SQL；严禁误发 opcodes.csv 漂移值 0x2448，只读查询绝不执行 DDL 或写操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改帧编码或快照投影后运行 L014HiddenAchievementConcurrencyTest 做逐字节 decodeS2c 校验。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L014TitleSubGroupNotifier {
  public static final int OPCODE_COMPLETE_TITLE_SUBGROUP = 0x297C;
  public static final int OPCODE_CHANGE_TITLE_SUBGROUP_STEP_REWARD = 0xE4FA;
  public static final int FORBIDDEN_DRIFTED_OPCODE = 0x2448;
  public static final String SNAPSHOT_PROJECTION_ENABLED_PROPERTY =
      "jfzr.l014.snapshotSubGroupProjectionEnabled";

  private L014TitleSubGroupNotifier() {}

  public static boolean isSnapshotProjectionEnabled() {
    return Boolean.getBoolean(SNAPSHOT_PROJECTION_ENABLED_PROPERTY);
  }

  public static Packet encodeCompleteTitleSubGroup(String subGroupId) {
    requireValidSubGroupId(subGroupId);
    Packet packet =
        P12BinaryWireCodec.encodeS2c(
            OPCODE_COMPLETE_TITLE_SUBGROUP, Map.of("SubGroupId", subGroupId));
    assertCanonicalOpcode(packet, OPCODE_COMPLETE_TITLE_SUBGROUP);
    return packet;
  }

  public static Packet encodeChangeTitleSubGroupStepReward(String subGroupId, int newStep) {
    requireValidSubGroupId(subGroupId);
    if (newStep <= 0) {
      throw new IllegalArgumentException("SubGroup step must be positive: " + newStep);
    }
    Packet packet =
        P12BinaryWireCodec.encodeS2c(
            OPCODE_CHANGE_TITLE_SUBGROUP_STEP_REWARD,
            Map.of("SubGroupId", subGroupId, "NewStep", newStep));
    assertCanonicalOpcode(packet, OPCODE_CHANGE_TITLE_SUBGROUP_STEP_REWARD);
    return packet;
  }

  public static List<Packet> buildPostCommitFrames(
      L014HiddenAchievementLedger.ClaimCommitResult commitResult) {
    if (commitResult == null || !commitResult.committed()) {
      return List.of();
    }
    List<Packet> frames = new ArrayList<>();
    for (L014HiddenAchievementLedger.SubGroupStepGrant stepGrant :
        commitResult.newlyGrantedSteps()) {
      frames.add(
          encodeChangeTitleSubGroupStepReward(stepGrant.subGroupId(), stepGrant.step()));
      if (stepGrant.subGroupCompleted()) {
        frames.add(encodeCompleteTitleSubGroup(stepGrant.subGroupId()));
      }
    }
    return List.copyOf(frames);
  }

  public static Map<String, Integer> queryTitleSubGroupStepReward(
      Connection conn, long characterId) throws SQLException {
    if (conn == null || characterId <= 0L || !hasTable(conn, "l014_title_subgroup_step")) {
      return Map.of();
    }
    Map<String, Integer> steps = new LinkedHashMap<>();
    String sql =
        "SELECT subgroup_id, MAX(step) FROM l014_title_subgroup_step"
            + " WHERE character_id=? GROUP BY subgroup_id ORDER BY subgroup_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          steps.put(rs.getString(1), rs.getInt(2));
        }
      }
    }
    return Collections.unmodifiableMap(steps);
  }

  public static Map<String, Float> queryTitleSubGroupRewardStatus(
      Connection conn, L014HiddenAchievementCatalog catalog, long characterId) throws SQLException {
    if (conn == null || catalog == null || characterId <= 0L) {
      return Map.of();
    }
    Map<String, Integer> claimedSteps = queryTitleSubGroupStepReward(conn, characterId);
    if (claimedSteps.isEmpty()) {
      return Map.of();
    }
    TreeMap<String, Float> totals = new TreeMap<>();
    for (Map.Entry<String, Integer> entry : claimedSteps.entrySet()) {
      accumulateStepBonuses(catalog, entry.getKey(), entry.getValue(), totals);
    }
    return Collections.unmodifiableMap(totals);
  }

  public static List<Map<String, Object>> projectRewardStatusEntries(
      Connection conn, L014HiddenAchievementCatalog catalog, long characterId) throws SQLException {
    Map<String, Float> statusMap = queryTitleSubGroupRewardStatus(conn, catalog, characterId);
    if (statusMap.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> entries = new ArrayList<>(statusMap.size());
    for (Map.Entry<String, Float> entry : statusMap.entrySet()) {
      entries.add(Map.of("Key", entry.getKey(), "Value", entry.getValue()));
    }
    return List.copyOf(entries);
  }

  public static List<Map<String, Object>> projectRewardStatusEntriesSafe(
      Connection conn, L014HiddenAchievementCatalog catalog, long characterId) throws SQLException {
    return projectRewardStatusEntriesSafe(
        conn, catalog, characterId, isSnapshotProjectionEnabled());
  }

  public static List<Map<String, Object>> projectRewardStatusEntriesSafe(
      Connection conn,
      L014HiddenAchievementCatalog catalog,
      long characterId,
      boolean codecSupportsNonEmptyEntries)
      throws SQLException {
    if (!codecSupportsNonEmptyEntries) {
      return List.of();
    }
    return projectRewardStatusEntries(conn, catalog, characterId);
  }

  public static List<Map<String, Object>> projectStepRewardEntriesSafe(
      Connection conn, long characterId) throws SQLException {
    return projectStepRewardEntriesSafe(conn, characterId, isSnapshotProjectionEnabled());
  }

  public static List<Map<String, Object>> projectStepRewardEntriesSafe(
      Connection conn, long characterId, boolean codecSupportsNonEmptyEntries) throws SQLException {
    if (!codecSupportsNonEmptyEntries) {
      return List.of();
    }
    Map<String, Integer> stepMap = queryTitleSubGroupStepReward(conn, characterId);
    if (stepMap.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> entries = new ArrayList<>(stepMap.size());
    for (Map.Entry<String, Integer> entry : stepMap.entrySet()) {
      entries.add(Map.of("Key", entry.getKey(), "Value", entry.getValue()));
    }
    return List.copyOf(entries);
  }

  private static void accumulateStepBonuses(
      L014HiddenAchievementCatalog catalog,
      String subGroupId,
      int maxClaimedStep,
      TreeMap<String, Float> totals) {
    L014HiddenAchievementCatalog.SubGroupRule rule = catalog.subGroupRule(subGroupId);
    if (rule == null) {
      return;
    }
    for (L014HiddenAchievementCatalog.SubGroupStepSpec spec : rule.steps()) {
      if (spec.step() <= maxClaimedStep) {
        for (Map.Entry<String, Float> bonus : spec.statusBonuses().entrySet()) {
          totals.merge(bonus.getKey(), bonus.getValue(), Float::sum);
        }
      }
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireValidSubGroupId(String subGroupId) {
    if (subGroupId == null || subGroupId.isBlank() || subGroupId.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid SubGroupId");
    }
  }

  private static void assertCanonicalOpcode(Packet packet, int expectedOpcode) {
    if (packet.opcode() == FORBIDDEN_DRIFTED_OPCODE || packet.opcode() != expectedOpcode) {
      throw new IllegalStateException(
          String.format("Unexpected title subgroup opcode: 0x%04X", packet.opcode()));
    }
  }
}
