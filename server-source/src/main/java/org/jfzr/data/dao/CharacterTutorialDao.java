/* 【模块职责】合成教程完成状态、管理项和已报告标记。
 * 【上游入口与下游输出】TutorialProgressSync 经 GameContext 读 character_progress 与 tutorial_progress_marker、character_tutorial_state。
 * 【线程模型与不变量】状态以同一连接事务读取，报告重复插入不产生第二条。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证非法标记及初次/重复报告，不等同于完成教程。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterTutorialDao {
  public static final int MAX_MARKERS_PER_CHARACTER = 1024;
  private static final Logger log = LoggerFactory.getLogger(CharacterTutorialDao.class);

  private final Database database;
  private final int maxMarkersPerCharacter;

  public CharacterTutorialDao(Database inputDatabase) {
    this(inputDatabase, MAX_MARKERS_PER_CHARACTER);
  }

  public CharacterTutorialDao(Database inputDatabase, int maxMarkersPerCharacter) {
    if (maxMarkersPerCharacter < 1
        || maxMarkersPerCharacter > TutorialNoticeCodec.MAX_TUTORIAL_COUNT) {
      throw new IllegalArgumentException("Invalid max tutorial markers limit");
    }
    this.database = inputDatabase;
    this.maxMarkersPerCharacter = maxMarkersPerCharacter;
  }

  public CharacterTutorialDao.State state(long stateId) {
    try (Connection connection = this.database.open()) {
      CharacterTutorialDao.State currentState = initializeAndReadTutorialState(connection, stateId);

      return currentState;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Read character tutorial state failed", currentFailure);
    }
  }

  private CharacterTutorialDao.State initializeAndReadTutorialState(
      Connection connection, long stateId) throws Exception {
    CharacterTutorialDao.State currentState;

    connection.setAutoCommit(false);

    try {
      boolean currentEnabled = false;

      try (PreparedStatement findCharacterProgress =
          connection.prepareStatement(
              "SELECT tutorial_done FROM character_progress WHERE character_id=?")) {
        findCharacterProgress.setLong(1, stateId);

        try (ResultSet rows = findCharacterProgress.executeQuery()) {
          if (rows.next()) {
            currentEnabled = rows.getInt(1) != 0;
          }
        }
      }

      LinkedHashSet members = new LinkedHashSet();
      LinkedHashSet currentMembers = new LinkedHashSet();

      try (Statement statement = connection.createStatement();
          ResultSet currentRows =
              statement.executeQuery(
                  "SELECT tutorial_id,enabled FROM tutorial_progress_marker ORDER BY"
                      + " tutorial_id"); ) {
        while (currentRows.next()) {
          members.add(currentRows.getString(1));
          if (currentEnabled && currentRows.getInt(2) != 0) {
            currentMembers.add(currentRows.getString(1));
          }
        }
      }

      try (PreparedStatement findCharacterTutorialState =
          connection.prepareStatement(
              "SELECT tutorial_id FROM character_tutorial_state WHERE character_id=? ORDER BY"
                  + " tutorial_id")) {
        findCharacterTutorialState.setLong(1, stateId);

        try (ResultSet localRows = findCharacterTutorialState.executeQuery()) {
          while (localRows.next()) {
            currentMembers.add(localRows.getString(1));
          }
        }
      }

      connection.commit();
      currentState =
          new CharacterTutorialDao.State(
              currentEnabled, Set.copyOf(members), Set.copyOf(currentMembers));
    } catch (Exception failure) {
      connection.rollback();
      throw failure;
    }
    return currentState;
  }

  public boolean report(long reportId, String reportKey) {
    if (reportId <= 0L || !TutorialNoticeCodec.isValidTutorialId(reportKey)) {
      throw new IllegalArgumentException("Invalid character tutorial report");
    }
    try (Connection connection = this.database.open()) {
      return insertReportInTransaction(connection, reportId, reportKey);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Save character tutorial report failed", sqlFailure);
    }
  }

  private boolean insertReportInTransaction(
      Connection connection, long reportId, String reportKey) throws SQLException {
    connection.setAutoCommit(false);
    try {
      if (markerExists(connection, reportId, reportKey)) {
        connection.commit();
        return true;
      }
      int currentCount = markerCount(connection, reportId);
      if (currentCount >= this.maxMarkersPerCharacter) {
        connection.rollback();
        log.warn(
            "[tutorial-state] char={} reached marker limit ({}/{}), rejecting new marker={}",
            reportId,
            currentCount,
            this.maxMarkersPerCharacter,
            reportKey);
        return false;
      }
      insertMarker(connection, reportId, reportKey);
      connection.commit();
      return true;
    } catch (SQLException sqlFailure) {
      connection.rollback();
      throw sqlFailure;
    }
  }

  private static boolean markerExists(Connection connection, long reportId, String reportKey)
      throws SQLException {
    try (PreparedStatement check =
        connection.prepareStatement(
            "SELECT 1 FROM character_tutorial_state WHERE character_id=? AND tutorial_id=?")) {
      check.setLong(1, reportId);
      check.setString(2, reportKey);
      try (ResultSet rows = check.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int markerCount(Connection connection, long reportId) throws SQLException {
    try (PreparedStatement count =
        connection.prepareStatement(
            "SELECT COUNT(*) FROM character_tutorial_state WHERE character_id=?")) {
      count.setLong(1, reportId);
      try (ResultSet rows = count.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void insertMarker(Connection connection, long reportId, String reportKey)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO character_tutorial_state(character_id,tutorial_id)"
                + " VALUES(?,?)")) {
      insert.setLong(1, reportId);
      insert.setString(2, reportKey);
      insert.executeUpdate();
    }
  }

  public Set<String> derivedMarkers(long derivedMarkersId) {
    CharacterTutorialDao.State currentState = this.state(derivedMarkersId);
    LinkedHashSet members = new LinkedHashSet<>(currentState.markers());
    members.retainAll(currentState.managed());
    return Set.copyOf(members);
  }

  public static record State(boolean tutorialDone, Set<String> managed, Set<String> markers) {}
}
