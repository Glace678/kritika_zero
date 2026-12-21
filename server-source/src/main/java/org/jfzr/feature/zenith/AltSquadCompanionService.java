/*
 * 【模块职责】管理同账号小号 AI 助战军团编队（单人凑齐 4 人团本协同）与灵宠磁吸拾取聚合。
 * 【上游入口与下游输出】读写 game_character 与幂等表 p14_alt_squad_preset，衔接 SoloRaidDirector。
 * 【线程模型与不变量】严禁跨账号拉取小号或重复选主号；AI 仅作用于本地单人/房主授权副本会话。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持战术决策确定性，禁止对线上 jfzr.db 跑测试。
 */
package org.jfzr.feature.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.feature.SoloRaidDirector;

public final class AltSquadCompanionService {
  public static final int MAX_COMPANIONS = 3;

  public enum TacticalRole {
    ROLE_ATTACKER_NEAR,
    ROLE_ATTACKER_FAR,
    ROLE_DEFENDER_NEAR,
    ROLE_SUPPORTER
  }

  public enum ActionDecision {
    EVADE_TELEGRAPH,
    STEP_RAID_PLATE,
    SYNERGY_BURST,
    GUARD_AND_HEAL,
    BASIC_COMBO
  }

  public record CompanionMember(
      long characterId, String name, int level, int classType, TacticalRole role) {}

  public record CompanionCommand(long characterId, TacticalRole role, ActionDecision decision) {}

  public record LootDrop(long dropId, double x, double y, int itemCount) {}

  public record MagnetResult(List<Long> collectedDropIds, int totalItems) {}

  public void ensureSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_alt_squad_preset ("
              + "leader_character_id INTEGER NOT NULL, "
              + "slot INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, "
              + "tactical_role TEXT NOT NULL, "
              + "PRIMARY KEY(leader_character_id, slot))");
    }
  }

  public List<CompanionMember> saveSquad(
      Connection conn, long accountId, long leaderId, List<Long> companionIds, List<TacticalRole> roles)
      throws SQLException {
    if (companionIds.isEmpty() || companionIds.size() > MAX_COMPANIONS || companionIds.size() != roles.size()) {
      throw new IllegalArgumentException("Expected 1..3 companion alts with matching roles");
    }
    Set<Long> unique = new LinkedHashSet<>(companionIds);
    if (unique.size() != companionIds.size() || unique.contains(leaderId)) {
      throw new IllegalArgumentException("Duplicate or self companion rejected");
    }
    ensureSchema(conn);
    List<CompanionMember> resolved = new ArrayList<>();
    for (int i = 0; i < companionIds.size(); i++) {
      resolved.add(loadSameAccountCharacter(conn, accountId, companionIds.get(i), roles.get(i)));
    }
    try (var del = conn.prepareStatement("DELETE FROM p14_alt_squad_preset WHERE leader_character_id = ?")) {
      del.setLong(1, leaderId);
      del.executeUpdate();
    }
    try (var ins = conn.prepareStatement(
        "INSERT INTO p14_alt_squad_preset(leader_character_id,slot,companion_character_id,tactical_role) VALUES(?,?,?,?)")) {
      for (int i = 0; i < resolved.size(); i++) {
        CompanionMember m = resolved.get(i);
        ins.setLong(1, leaderId);
        ins.setInt(2, i);
        ins.setLong(3, m.characterId());
        ins.setString(4, m.role().name());
        ins.executeUpdate();
      }
    }
    return List.copyOf(resolved);
  }

  public List<CompanionMember> loadSquad(Connection conn, long accountId, long leaderId) throws SQLException {
    ensureSchema(conn);
    List<CompanionMember> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(
        "SELECT companion_character_id, tactical_role FROM p14_alt_squad_preset "
            + "WHERE leader_character_id = ? ORDER BY slot ASC")) {
      ps.setLong(1, leaderId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(loadSameAccountCharacter(
              conn, accountId, rs.getLong(1), TacticalRole.valueOf(rs.getString(2))));
        }
      }
    }
    return List.copyOf(out);
  }

  private CompanionMember loadSameAccountCharacter(
      Connection conn, long accountId, long characterId, TacticalRole role) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT id, name, level, class_type FROM game_character WHERE id = ? AND account_id = ?")) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Companion does not belong to same account: " + characterId);
        }
        return new CompanionMember(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4), role);
      }
    }
  }

  public List<CompanionCommand> evaluateTick(
      List<CompanionMember> squad,
      SoloRaidDirector.Rule raidRule,
      boolean bossTelegraphActive,
      boolean playerOnRaidPlate,
      int requiredPlates,
      boolean bossSuperArmorBroken,
      double leaderHpRatio) {
    int plateHelpers = raidRule != null && playerOnRaidPlate
        ? Math.min(squad.size(), Math.max(0, raidRule.occupied(requiredPlates, true) - 1))
        : 0;
    List<CompanionCommand> commands = new ArrayList<>(squad.size());
    for (int i = 0; i < squad.size(); i++) {
      CompanionMember m = squad.get(i);
      ActionDecision decision;
      if (bossTelegraphActive) {
        decision = ActionDecision.EVADE_TELEGRAPH;
      } else if (i < plateHelpers) {
        decision = ActionDecision.STEP_RAID_PLATE;
      } else if (leaderHpRatio < 0.45
          && (m.role() == TacticalRole.ROLE_SUPPORTER || m.role() == TacticalRole.ROLE_DEFENDER_NEAR)) {
        decision = ActionDecision.GUARD_AND_HEAL;
      } else if (bossSuperArmorBroken) {
        decision = ActionDecision.SYNERGY_BURST;
      } else {
        decision = ActionDecision.BASIC_COMBO;
      }
      commands.add(new CompanionCommand(m.characterId(), m.role(), decision));
    }
    return List.copyOf(commands);
  }

  public MagnetResult collectMagnetLoot(
      double petX, double petY, double magnetRadius, List<LootDrop> drops) {
    double radiusSq = magnetRadius * magnetRadius;
    List<Long> picked = new ArrayList<>();
    int total = 0;
    for (LootDrop d : drops) {
      double dx = d.x() - petX;
      double dy = d.y() - petY;
      if (dx * dx + dy * dy <= radiusSq && d.itemCount() > 0) {
        picked.add(d.dropId());
        total += d.itemCount();
      }
    }
    return new MagnetResult(List.copyOf(picked), total);
  }

  /**
   * Computes mount banking lean angle theta = atan(v^2 * kappa / g), clamped to [-38, +38] deg.
   */
  public double computeMountLeanRadians(double speedMps, double curvatureInvM, double gravityMps2) {
    double g = gravityMps2 > 0.1 ? gravityMps2 : 9.80665;
    double raw = Math.atan((speedMps * speedMps * curvatureInvM) / g);
    double maxRad = Math.toRadians(38.0);
    return Math.max(-maxRad, Math.min(maxRad, raw));
  }
}
