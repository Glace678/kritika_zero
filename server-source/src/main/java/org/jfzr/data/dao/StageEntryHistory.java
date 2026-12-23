// 【模块职责】记录角色进入副本时已知的村庄扇区并恢复最近返回点。
// 【上游入口与下游输出】StageLicenseDao 保留原 API；本类只读写真实进入记录。
// 【线程模型与不变量】每次访问有独立连接，未注册扇区不能成为返回点。
// 【安全修改指南】修改时覆盖可用和未知村庄、重复进入及角色隔离。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.Database;

final class StageEntryHistory {
  private final Database database;

  StageEntryHistory(Database database) {
    this.database = database;
  }

  public void recordEntry(
      long recordEntryId,
      String recordEntryKey,
      String inputRecordEntryKey,
      String localRecordEntryKey) {
    this.recordEntry(recordEntryId, recordEntryKey, inputRecordEntryKey, localRecordEntryKey, null);
  }

  public void recordEntry(
      long recordEntryId,
      String recordEntryKey,
      String inputRecordEntryKey,
      String localRecordEntryKey,
      StageLicenseDao.ReturnPoint returnPoint) {
    if (returnPoint == null
        || returnPoint.characterId() == recordEntryId
            && returnPoint.village().equals(localRecordEntryKey)) {
      try (Connection connection = this.database.open();
          PreparedStatement insertCharacterDungeonEntry =
              connection.prepareStatement(
                  "INSERT INTO"
                      + (" character_dungeon_entry(character_id,stage_id,difficulty,origin_villag"
                          + "e,origin_sector,origin_x,origin_y,origin_z)")
                      + " VALUES(?,?,?,?,?,?,?,?)"); ) {
        insertCharacterDungeonEntry.setLong(1, recordEntryId);
        insertCharacterDungeonEntry.setString(2, recordEntryKey);
        insertCharacterDungeonEntry.setString(3, inputRecordEntryKey);
        insertCharacterDungeonEntry.setString(4, localRecordEntryKey);
        insertCharacterDungeonEntry.setString(5, returnPoint == null ? null : returnPoint.sector());
        if (returnPoint == null) {
          for (int index = 6; index <= 8; index++) {
            insertCharacterDungeonEntry.setNull(index, 7);
          }
        } else {
          insertCharacterDungeonEntry.setFloat(6, returnPoint.x());
          insertCharacterDungeonEntry.setFloat(7, returnPoint.y());
          insertCharacterDungeonEntry.setFloat(8, returnPoint.z());
        }

        insertCharacterDungeonEntry.executeUpdate();
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Record dungeon entry failed", sqlFailure);
      }
    } else {
      throw new IllegalArgumentException("Departure point belongs to another character or village");
    }
  }

  public StageLicenseDao.ReturnPoint latestOriginPoint(
      long latestOriginPointId, String latestOriginPointKey) {
    try {
      Object currentValue;
      try (Connection connection = this.database.open();
          PreparedStatement findCharacterDungeonEntry =
              connection.prepareStatement(
                  "SELECT origin_village,origin_sector,origin_x,origin_y,origin_z FROM"
                      + " character_dungeon_entry WHERE character_id=? AND origin_village IS NOT"
                      + " NULL AND origin_village<>'' ORDER BY id DESC LIMIT 1"); ) {
        findCharacterDungeonEntry.setLong(1, latestOriginPointId);

        try (ResultSet rows = findCharacterDungeonEntry.executeQuery()) {
          if (rows.next()
              && Objects.equals(latestOriginPointKey, rows.getString(1))
              && rows.getString(2) != null) {
            return mapLatestOriginPoint(
                connection, latestOriginPointId, latestOriginPointKey, rows);
          }

          currentValue = null;
        }
      }

      return (StageLicenseDao.ReturnPoint) currentValue;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read dungeon departure coordinates failed", sqlFailure);
    }
  }

  public String latestOriginVillage(long latestOriginVillageId) {
    try {
      String text;
      try (Connection connection = this.database.open();
          PreparedStatement findCharacterDungeonEntry =
              connection.prepareStatement(
                  "SELECT origin_village FROM character_dungeon_entry WHERE character_id=? AND"
                      + " origin_village IS NOT NULL AND origin_village<>'' ORDER BY id DESC LIMIT"
                      + " 1"); ) {
        findCharacterDungeonEntry.setLong(1, latestOriginVillageId);

        try (ResultSet rows = findCharacterDungeonEntry.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read latest origin village failed", sqlFailure);
    }
  }

  private static boolean isKnownVillageSector(
      Connection connection, String latestOriginPointKey, String text) throws SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT 1 FROM StageInfo t JOIN Sector s ON s._parent_table='StageInfo' AND"
                + " s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND"
                + " t.StageType='VILLAGE' AND s.Id=? LIMIT 1")) {
      findStageInfo.setString(1, latestOriginPointKey);
      findStageInfo.setString(2, text);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        return currentRows.next();
      }
    }
  }

  private static StageLicenseDao.ReturnPoint mapLatestOriginPoint(
      Connection connection, long latestOriginPointId, String latestOriginPointKey, ResultSet rows)
      throws SQLException {
    for (int index = 3; index <= 5; index++) {
      if (rows.getObject(index) == null || !Float.isFinite(rows.getFloat(index))) {
        return null;
      }
    }

    String text = rows.getString(2);

    if (!isKnownVillageSector(connection, latestOriginPointKey, text)) {
      return null;
    }

    return new StageLicenseDao.ReturnPoint(
        latestOriginPointId,
        latestOriginPointKey,
        text,
        rows.getFloat(3),
        rows.getFloat(4),
        rows.getFloat(5));
  }
}
