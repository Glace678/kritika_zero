// 【模块职责】创建角色、外观和角色槽位额度。
// 【上游入口与下游输出】CharacterDao 调用，读账号权益并写入 game_character。
// 【线程模型与不变量】一个 INSERT 完成槽位、重名检查和外观落盘。
// 【安全修改指南】改动后核对普通注册、满槽和同名冷静期。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jfzr.data.dao.CharacterDao.Character;
import static org.jfzr.data.dao.CharacterDao.MAX_ROLE_PER_ACCOUNT;
import static org.jfzr.data.dao.CharacterDao.MAX_EXTRA_ROLE_SLOTS;
import static org.jfzr.data.dao.CharacterDao.normalizeLogin;
import static org.jfzr.data.dao.CharacterDao.isUniqueConstraintViolation;
import static org.jfzr.data.dao.CharacterDao.read;

/** Creates the role and its appearance in one write, using the account's actual slot allowance. */
final class CharacterCreationStore {
  private static final Logger log = LoggerFactory.getLogger(CharacterDao.class);
  private CharacterCreationStore() {}

  static Character create(Database db, long owner, int slot, String name, int classId) {
    try (Connection connection = db.open()) {
      return insertCharacter(connection, db.serverSchemaApplied(), owner, slot, name, classId, 1, null, null);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException(
          "Could not create character for account " + owner + " in slot " + slot, failure);
    }
  }

  private static Character insertCharacter(
      Connection inputConnection,
      boolean fullSchema,
      long owner,
      int slot,
      String name,
      int classId,
      int level,
      int[] parts,
      int[] colors)
      throws java.sql.SQLException {
    int maxSlots = owner <= 0 ? MAX_ROLE_PER_ACCOUNT : slotLimit(inputConnection, fullSchema, BY_OWNER, owner);
    if (slot < 0 || slot >= maxSlots) {
      return null;
    }

    String columns =
        "part_head,part_upper,part_lower,part_hand,part_foot,part_face,part_eye,"
            + "color_head,color_upper,color_lower,color_hand,color_foot,color_face,color_eye";
    // One SQLite write statement gives both guard checks and appearance data the same commit.
    String sql =
        "INSERT INTO game_character(account_id,slot_index,name,class_id,level,exp,gold,dia,created_at,updated_at,"
            + columns
            + ") SELECT ?,?,?,?,?,0,0,0,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,? "
            + "WHERE NOT EXISTS(SELECT 1 FROM game_character WHERE (account_id=? AND slot_index=?) "
            + "OR (LOWER(name)=LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = '')) "
            + "OR (account_id=? AND LOWER(name)=LOWER(?))) "
            + "RETURNING id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + columns;
    try (PreparedStatement insert = inputConnection.prepareStatement(sql)) {
      String now = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.now());
      insert.setLong(1, owner);
      insert.setInt(2, slot);
      insert.setString(3, name);
      insert.setInt(4, classId);
      insert.setInt(5, Math.max(1, level));
      insert.setString(6, now);
      insert.setString(7, now);
      for (int i = 0; i < 7; i++) {
        insert.setInt(8 + i, parts != null && i < parts.length ? parts[i] : 0);
        insert.setInt(15 + i, colors != null && i < colors.length ? colors[i] : 0);
      }
      insert.setLong(22, owner);
      insert.setInt(23, slot);
      insert.setString(24, name);
      insert.setLong(25, owner);
      insert.setString(26, name);
      try (ResultSet rows = insert.executeQuery()) {
        return rows.next() ? read(rows) : null;
      }
    } catch (java.sql.SQLException failure) {
      if (isUniqueConstraintViolation(failure)) {
        log.warn("Character creation unique conflict for account={} slot={} name='{}'", owner, slot, name);
        return null;
      }
      throw failure;
    }
  }

  private static final String SLOT_COUNT = """
      SELECT COALESCE(SUM(e.quantity),0) FROM p12_cashshop_entitlement e
      JOIN game_character ch ON ch.id=e.character_id
      WHERE e.product_key='premium_player_slot' AND ch.account_id=
      """;
  private static final String BY_OWNER = SLOT_COUNT + "?";
  private static final String BY_LOGIN = SLOT_COUNT + "(SELECT id FROM account WHERE login=?)";

  static int maxCharacterSlots(Database db, String login) {
    if (login == null || login.isBlank()) {
      return MAX_ROLE_PER_ACCOUNT;
    }
    try (var connection = db.open()) {
      return slotLimit(connection, db.serverSchemaApplied(), BY_LOGIN, login);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("读取账号扩展槽位上限失败: " + login, failure);
    }
  }

  private static int slotLimit(Connection connection, boolean fullSchema, String sql, Object owner)
      throws java.sql.SQLException {
    if (!fullSchema && !hasLegacyEntitlements(connection)) {
      return MAX_ROLE_PER_ACCOUNT;
    }
    try (var query = connection.prepareStatement(sql)) {
      query.setObject(1, owner);
      try (var row = query.executeQuery()) {
        row.next(); // A SUM without GROUP BY always returns one row.
        return MAX_ROLE_PER_ACCOUNT + (int) Math.clamp(row.getLong(1), 0L, MAX_EXTRA_ROLE_SLOTS);
      }
    }
  }

  private static boolean hasLegacyEntitlements(Connection connection) throws java.sql.SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_cashshop_entitlement'";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      return rows.next();
    }
  }

  static int nextFreeSlot(Database db, String login) {
    String sql = """
        SELECT ch.slot_index FROM game_character ch JOIN account a ON a.id=ch.account_id
        WHERE LOWER(a.login)=LOWER(?)
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      int max = MAX_ROLE_PER_ACCOUNT;
      if (login != null && !login.isBlank()) {
        max = slotLimit(connection, db.serverSchemaApplied(), BY_LOGIN, login);
      }
      boolean[] occupied = new boolean[max];
      query.setString(1, normalizeLogin(login));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          int slot = rows.getInt(1);
          if (slot >= 0 && slot < max) {
            occupied[slot] = true;
          }
        }
      }
      for (int slot = 0; slot < max; slot++) {
        if (!occupied[slot]) {
          return slot;
        }
      }
      return -1;
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("查找空角色槽失败: " + login, failure);
    }
  }

  static Character create(
      Database db, String login, int slot, String name, int classId, int level, int[] parts, int[] colors) {
    try (Connection currentConnection = db.open();
        PreparedStatement lookup =
            currentConnection.prepareStatement("SELECT id FROM account WHERE LOWER(login) = LOWER(?)")) {
      lookup.setString(1, normalizeLogin(login));
      long owner;
      try (ResultSet currentRows = lookup.executeQuery()) {
        if (!currentRows.next()) {
          return null;
        }

        owner = currentRows.getLong(1);
      }
      return insertCharacter(currentConnection, db.serverSchemaApplied(), owner, slot, name, classId, level, parts, colors);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Could not store character and appearance", failure);
    }
  }

}
