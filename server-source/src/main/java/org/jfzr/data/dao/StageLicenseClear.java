// 【模块职责】在调用方已有事务里登记一次通关许可，且不拥有金币或经验。
// 【上游入口与下游输出】正常通关与翻卡共用相同角色、run、关卡和难度记录。
// 【线程模型与不变量】原难度未配置与真实存储失败不同；同一角色同一 run 只能登记一次。
// 【安全修改指南】改动时以真实 SQLite 检查已登记录、无许可、下级难度与事务整体回滚。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;

public final class StageLicenseClear {
  public enum Result {
    UNCONFIGURED,
    UNCHANGED,
    RECORDED
  }

  private StageLicenseClear() {}

  public static Result record(
      Connection db, long owner, String run, String stage, String difficulty) throws Exception {
    if (run == null || run.isBlank()) {
      throw new IllegalArgumentException("Clear requires a run identity");
    }
    Integer wire = configuredDifficulty(db, stage, difficulty);
    if (wire == null) {
      return Result.UNCONFIGURED;
    }
    if (!eligible(db, owner, stage, wire)) {
      return Result.UNCHANGED;
    }
    String next = nextDifficulty(db, stage, wire);
    String sql =
        """
        INSERT INTO character_stage_clear(character_id,run_id,stage_id,difficulty,next_difficulty)
        VALUES(?,?,?,?,?) ON CONFLICT(character_id,run_id) DO NOTHING
        """;
    try (var write = db.prepareStatement(sql)) {
      write.setLong(1, owner);
      write.setString(2, run);
      write.setString(3, stage);
      write.setString(4, difficulty);
      write.setString(5, next);
      if (write.executeUpdate() == 0) {
        if (alreadyRecorded(db, owner, run)) {
          return Result.UNCHANGED;
        }
        throw new SQLException("Stage-clear license receipt was not persisted");
      }
    }
    if (next != null) {
      StageLicenseDao.grant(db, owner, stage, next, "CLEAR:" + run + ":" + difficulty);
      if (!hasLicense(db, owner, stage, next)) {
        throw new SQLException("Earned stage difficulty was not persisted");
      }
    }
    return Result.RECORDED;
  }

  private static boolean hasLicense(Connection db, long owner, String stage, String next)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty=?";
    try (var read = db.prepareStatement(sql)) {
      read.setLong(1, owner);
      read.setString(2, stage);
      read.setString(3, next);
      try (var result = read.executeQuery()) {
        return result.next();
      }
    }
  }

  private static boolean alreadyRecorded(Connection db, long owner, String run)
      throws SQLException {
    try (var read =
        db.prepareStatement(
            "SELECT 1 FROM character_stage_clear WHERE character_id=? AND run_id=?")) {
      read.setLong(1, owner);
      read.setString(2, run);
      try (var result = read.executeQuery()) {
        return result.next();
      }
    }
  }

  private static Integer configuredDifficulty(Connection db, String stage, String difficulty)
      throws SQLException {
    String query =
        """
        SELECT e.wire_value FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON e.name=r.difficulty
        WHERE r.stage_id=? AND r.difficulty=?
        """;
    try (var read = db.prepareStatement(query)) {
      read.setString(1, stage);
      read.setString(2, difficulty);
      try (var result = read.executeQuery()) {
        return result.next() ? result.getInt(1) : null;
      }
    }
  }

  private static boolean eligible(Connection db, long owner, String stage, int difficulty)
      throws SQLException {
    String query =
        """
        SELECT 1 FROM character_stage_license l JOIN stage_difficulty_enum e ON e.name=l.difficulty
        WHERE l.character_id=? AND l.stage_id=? AND e.wire_value>=? LIMIT 1
        """;
    try (var read = db.prepareStatement(query)) {
      read.setLong(1, owner);
      read.setString(2, stage);
      read.setInt(3, difficulty);
      try (var result = read.executeQuery()) {
        return result.next();
      }
    }
  }

  private static String nextDifficulty(Connection db, String stage, int wire) throws SQLException {
    String query =
        """
        SELECT r.difficulty FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON e.name=r.difficulty
        WHERE r.stage_id=? AND e.wire_value>? ORDER BY e.wire_value LIMIT 1
        """;
    try (var read = db.prepareStatement(query)) {
      read.setString(1, stage);
      read.setInt(2, wire);
      try (var result = read.executeQuery()) {
        return result.next() ? result.getString(1) : null;
      }
    }
  }
}
