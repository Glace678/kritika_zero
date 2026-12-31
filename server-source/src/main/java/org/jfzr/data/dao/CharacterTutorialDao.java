/* 【模块职责】合成教程完成状态、管理项和已报告标记。
 * 【上游入口与下游输出】TutorialProgressSync 经 GameContext 读 character_progress 与 tutorial_progress_marker、character_tutorial_state。
 * 【线程模型与不变量】三类状态共读一个快照；写事务在限额检查后提交一次，重复报告不占新名额。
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
import org.jfzr.feature.WriteTxn;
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

  public State state(long characterId) {
    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);
      boolean done = readTutorialDone(connection, characterId);
      Set<String> managed = new LinkedHashSet<>();
      Set<String> reported = new LinkedHashSet<>();
      readManagedMarkers(connection, done, managed, reported);
      readReportedMarkers(connection, characterId, reported);
      connection.commit();
      return new State(done, Set.copyOf(managed), Set.copyOf(reported));
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character tutorial state failed", failure);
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
    try (WriteTxn txn = WriteTxn.withFiveSecondWait(connection)) {
      if (markerExists(connection, reportId, reportKey)) {
        txn.commit();
        return true;
      }
      int currentCount = markerCount(connection, reportId);
      if (currentCount >= this.maxMarkersPerCharacter) {
        txn.rollback();
        log.warn(
            "[tutorial-state] char={} reached marker limit ({}/{}), rejecting new marker={}",
            reportId,
            currentCount,
            this.maxMarkersPerCharacter,
            reportKey);
        return false;
      }
      insertMarker(connection, reportId, reportKey);
      txn.commit();
      return true;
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
            "INSERT INTO character_tutorial_state(character_id,tutorial_id)"
                + " VALUES(?,?)")) {
      insert.setLong(1, reportId);
      insert.setString(2, reportKey);
      if (insert.executeUpdate() != 1 || !markerExists(connection, reportId, reportKey)) {
        throw new SQLException("Tutorial marker was not recorded: " + reportKey);
      }
    }
  }

  public Set<String> derivedMarkers(long derivedMarkersId) {
    CharacterTutorialDao.State currentState = this.state(derivedMarkersId);
    LinkedHashSet<String> members = new LinkedHashSet<>(currentState.markers());
    members.retainAll(currentState.managed());
    return Set.copyOf(members);
  }

  public static record State(boolean tutorialDone, Set<String> managed, Set<String> markers) {}
}
