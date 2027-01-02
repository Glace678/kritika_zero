// 同一业务事务内保存、解除及读取随从乘骑；不存在乘骑行时保留本来的无写入结果。
package org.jfzr.feature;

import static org.jfzr.economy.TradeModels.tableExists;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;

final class ServantRideStore {
  private ServantRideStore() {}

  static ServantRideState mount(Connection connection, long characterId, String servantId,
      long servantSerial, long now) throws SQLException {
    String sql =
        """
        INSERT INTO p19_servant_ride_state (
          character_id, servant_id, servant_serial, riding, updated_at
        ) VALUES (?, ?, ?, 1, ?)
        ON CONFLICT(character_id) DO UPDATE SET
          servant_id = excluded.servant_id,
          servant_serial = excluded.servant_serial,
          riding = 1,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      ps.setLong(3, servantSerial);
      ps.setLong(4, now);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR,
            "Failed to persist servant ride state for character " + characterId);
      }
    }
    return new ServantRideState(characterId, servantId, servantSerial, true, now);
  }

  static ServantRideState dismount(Connection connection, long characterId, long now) throws SQLException {
    Optional<ServantRideState> existing = find(connection, characterId);
    if (existing.isEmpty()) {
      return new ServantRideState(characterId, "", 0L, false, now);
    }
    String sql =
        """
        UPDATE p19_servant_ride_state
           SET riding = 0, updated_at = ?
         WHERE character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setLong(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR,
            "Failed to dismount servant for character " + characterId);
      }
    }
    ServantRideState prior = existing.get();
    return new ServantRideState(characterId, prior.servantId(), prior.servantSerial(), false, now);
  }

  static Optional<ServantRideState> find(
      Connection connection, long characterId) throws SQLException {
    String sql =
        """
        SELECT character_id, servant_id, servant_serial, riding, updated_at
          FROM p19_servant_ride_state
         WHERE character_id = ?
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(
            new ServantRideState(
                rs.getLong(1),
                rs.getString(2),
                rs.getLong(3),
                rs.getInt(4) != 0,
                rs.getLong(5)));
      }
    }
  }

  static boolean isRiding(
      Connection connection, long characterId, String petId, long petSerial) throws SQLException {
    if (!tableExists(connection, "p19_servant_ride_state")) {
      return false;
    }
    String sql =
        """
        SELECT 1
          FROM p19_servant_ride_state
         WHERE character_id = ? AND riding = 1
           AND (servant_id = ? OR (servant_serial > 0 AND servant_serial = ?))
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

}
