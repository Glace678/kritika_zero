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

public final class CharacterTutorialDao {
  private final Database database;

  public CharacterTutorialDao(Database inputDatabase) {
    this.database = inputDatabase;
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
    connection.setAutoCommit(false);
    try {
      boolean tutorialDone = readTutorialDone(connection, stateId);
      Set<String> managed = new LinkedHashSet<>();
      Set<String> reported = new LinkedHashSet<>();
      readManagedMarkers(connection, tutorialDone, managed, reported);
      readReportedMarkers(connection, stateId, reported);
      connection.commit();
      return new State(tutorialDone, Set.copyOf(managed), Set.copyOf(reported));
    } catch (Exception failure) {
      connection.rollback();
      throw failure;
    }
  }

  private static boolean readTutorialDone(Connection connection, long stateId)
      throws SQLException {
    try (PreparedStatement find = connection.prepareStatement(
        "SELECT tutorial_done FROM character_progress WHERE character_id=?")) {
      find.setLong(1, stateId);
      try (ResultSet rows = find.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static void readManagedMarkers(Connection connection, boolean tutorialDone,
      Set<String> managed, Set<String> reported) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(
            "SELECT tutorial_id,enabled FROM tutorial_progress_marker ORDER BY tutorial_id")) {
      while (rows.next()) {
        managed.add(rows.getString(1));
        if (tutorialDone && rows.getInt(2) != 0) {
          reported.add(rows.getString(1));
        }
      }
    }
  }

  private static void readReportedMarkers(Connection connection, long stateId,
      Set<String> reported) throws SQLException {
    try (PreparedStatement find = connection.prepareStatement(
        "SELECT tutorial_id FROM character_tutorial_state WHERE character_id=? ORDER BY"
            + " tutorial_id")) {
      find.setLong(1, stateId);
      try (ResultSet rows = find.executeQuery()) {
        while (rows.next()) {
          reported.add(rows.getString(1));
        }
      }
    }
  }

  public void report(long reportId, String reportKey) {
    if (reportId > 0L
        && reportKey != null
        && !reportKey.isBlank()
        && reportKey.length() <= 1023
        && reportKey.indexOf(0) < 0) {
      try (Connection connection = this.database.open();
          PreparedStatement insertCharacterTutorialState =
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO character_tutorial_state(character_id,tutorial_id)"
                      + " VALUES(?,?)"); ) {
        insertCharacterTutorialState.setLong(1, reportId);
        insertCharacterTutorialState.setString(2, reportKey);
        insertCharacterTutorialState.executeUpdate();
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Save character tutorial report failed", sqlFailure);
      }
    } else {
      throw new IllegalArgumentException("Invalid character tutorial report");
    }
  }

  public Set<String> derivedMarkers(long derivedMarkersId) {
    CharacterTutorialDao.State currentState = this.state(derivedMarkersId);
    Set<String> members = new LinkedHashSet<>(currentState.markers());
    members.retainAll(currentState.managed());
    return Set.copyOf(members);
  }

  public static record State(boolean tutorialDone, Set<String> managed, Set<String> markers) {}
}
