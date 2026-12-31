/* 【模块职责】管理归属账号的角色槽、角色资料及延迟删除状态。
 * 【上游入口与下游输出】GameContext 等按账号加载角色；创建写 game_character，删除与恢复更新 delete_at。
 * 【线程模型与不变量】每次入口使用自己的连接，创建 SQL 排斥同账号槽位或全服活跃重名。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟角色测重复槽、删除期与恢复；不得连接真实档。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.Database;

public final class CharacterDao {
  private static final String CHARACTER_SELECT_COLUMNS =
      "ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold,"
          + " ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot,"
          + " ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower,"
          + " ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye";
  private final Database db;
  public static final int DELETE_GRACE_HOURS = 72;
  public static final int MAX_ROLE_PER_ACCOUNT = 8;
  public static final int MAX_EXTRA_ROLE_SLOTS = 8;

  public CharacterDao(Database inputDb) {
    this.db = inputDb;
  }

  /** Install the same slot entitlement layout for server startup and isolated P12 workspaces. */
  public static void installSlotEntitlements(java.sql.Statement schema) throws java.sql.SQLException {
    schema.execute("""
        CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement (
          character_id INTEGER NOT NULL, product_key TEXT NOT NULL,
          quantity INTEGER NOT NULL DEFAULT 1, expires_at INTEGER NOT NULL DEFAULT 0,
          updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, product_key))
        """);
  }

  static String normalizeLogin(String login) {
    if (login == null) {
      return null;
    }
    return login.trim().toLowerCase(Locale.ROOT);
  }

  public List<CharacterDao.Character> listByLogin(String listByLoginKey) {
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement =
            currentConnection.prepareStatement(
                "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = LOWER(?) ORDER BY ch.slot_index")) {
      currentStatement.setString(1, normalizeLogin(listByLoginKey));
      return readCharacters(currentStatement);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309\u767b\u5f55\u540d\u67e5\u89d2\u8272\u5931\u8d25: " + listByLoginKey,
          currentFailure);
    }
  }

  public CharacterDao.Character findByLoginAndName(String loginAndName, String inputLoginAndName) {
    if (loginAndName == null || inputLoginAndName == null) {
      return null;
    }
    return this.findByName(loginAndName, inputLoginAndName);
  }

  public List<CharacterDao.Character> listByAccount(long listByAccountId) {
    try (Connection currentConnection = this.db.open();
        PreparedStatement findGameCharacter =
            currentConnection.prepareStatement(
                "SELECT id, account_id, slot_index, name, class_id, level, exp, gold, dia, part_head, part_upper, part_lower, part_hand, part_foot, part_face, part_eye, color_head, color_upper, color_lower, color_hand, color_foot, color_face, color_eye FROM game_character WHERE account_id = ? ORDER BY slot_index")) {
      findGameCharacter.setLong(1, listByAccountId);
      return readCharacters(findGameCharacter);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u89d2\u8272\u5931\u8d25: " + listByAccountId, currentFailure);
    }
  }

  private static List<CharacterDao.Character> readCharacters(PreparedStatement statement)
      throws java.sql.SQLException {
    List<CharacterDao.Character> characters = new ArrayList<>();
    try (ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        characters.add(read(rows));
      }
    }
    return characters;
  }

  static CharacterDao.Character read(ResultSet inputRows) throws java.sql.SQLException {
    int[] numbers = new int[7];
    int[] currentNumbers = new int[7];

    for (int index = 0; index < 7; index++) {
      numbers[index] = inputRows.getInt(10 + index);
    }

    for (int currentIndex = 0; currentIndex < 7; currentIndex++) {
      currentNumbers[currentIndex] = inputRows.getInt(17 + currentIndex);
    }

    return new CharacterDao.Character(
        inputRows.getLong(1),
        inputRows.getLong(2),
        inputRows.getInt(3),
        inputRows.getString(4),
        inputRows.getInt(5),
        inputRows.getInt(6),
        inputRows.getLong(7),
        inputRows.getLong(8),
        inputRows.getLong(9),
        numbers,
        currentNumbers);
  }

  public Character create(long owner, int slot, String name, int classId) {
    return CharacterCreationStore.create(db, owner, slot, name, classId);
  }

  public CharacterDao.Character findById(long idId) {
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement =
            currentConnection.prepareStatement(
                "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch WHERE ch.id = ? LIMIT 1"); ) {
      currentStatement.setLong(1, idId);

      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next() ? read(currentRows) : null;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 id \u67e5\u89d2\u8272\u5931\u8d25: " + idId, currentFailure);
    }
  }

  public int countVisible(String countVisibleKey) {
    try (Connection currentConnection = this.db.open();
        PreparedStatement findGameCharacter =
            currentConnection.prepareStatement(
                "SELECT COUNT(*) FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = LOWER(?) AND ch.delete_at IS NULL"); ) {
      findGameCharacter.setString(1, normalizeLogin(countVisibleKey));

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        return currentRows.next() ? currentRows.getInt(1) : 0;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u7edf\u8ba1\u89d2\u8272\u6570\u5931\u8d25: " + countVisibleKey, currentFailure);
    }
  }

  public boolean isActiveOwned(String login, long characterId) {
    if (login == null || login.isBlank() || characterId <= 0) {
      return false;
    }
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement =
            currentConnection.prepareStatement(
                "SELECT 1 FROM game_character ch JOIN account a ON a.id = ch.account_id"
                    + " WHERE a.login = ? AND ch.id = ? AND ch.delete_at IS NULL LIMIT 1")) {
      currentStatement.setString(1, login);
      currentStatement.setLong(2, characterId);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "按账号校验活跃角色失败: " + login + "/" + characterId, currentFailure);
    }
  }

  public CharacterDao.Character findByName(String inputName, String localName) {
    String sql =
        "SELECT "
            + CHARACTER_SELECT_COLUMNS
            + " FROM game_character ch JOIN account a ON a.id = ch.account_id"
            + " WHERE LOWER(a.login) = LOWER(?) AND ch.name = ?"
            + " ORDER BY CASE WHEN ch.delete_at IS NULL OR trim(ch.delete_at) = '' THEN 0 ELSE 1 END,"
            + " ch.slot_index ASC, ch.id ASC LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, normalizeLogin(inputName));
      currentStatement.setString(2, localName);

      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next() ? read(currentRows) : null;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309\u540d\u67e5\u89d2\u8272\u5931\u8d25: " + localName, currentFailure);
    }
  }

  public CharacterDao.Character findPendingDeletedByLoginAndName(String login, String name) {
    if (login == null || name == null) {
      return null;
    }
    String sql =
        "SELECT "
            + CHARACTER_SELECT_COLUMNS
            + " FROM game_character ch JOIN account a ON a.id = ch.account_id"
            + " WHERE a.login = ? AND ch.name = ?"
            + " AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != ''"
            + " ORDER BY ch.slot_index ASC, ch.id ASC LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, login);
      currentStatement.setString(2, name);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next() ? read(currentRows) : null;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按名查待删角色失败: " + name, currentFailure);
    }
  }

  public LocalDateTime deletionDeadlineById(long id) {
    return CharacterDeletion.deletionDeadlineById(db, id);
  }

  public long deleteRemainingSeconds(String login, String name) {
    return CharacterDeletion.deleteRemainingSeconds(db, login, name);
  }

  public long deleteRemainingSecondsById(long id) {
    return CharacterDeletion.deleteRemainingSecondsById(db, id);
  }

  public boolean isDeleteExpired(String login, String name) {
    return CharacterDeletion.isDeleteExpired(db, login, name);
  }

  public boolean isDeleteExpiredById(long id) {
    return CharacterDeletion.isDeleteExpiredById(db, id);
  }

  public boolean isDeletePending(String login, String name) {
    return CharacterDeletion.isDeletePending(db, login, name);
  }

  public boolean isDeletePendingById(long id) {
    return CharacterDeletion.isDeletePendingById(db, id);
  }

  public boolean markDeletedById(long id) {
    return CharacterDeletion.markDeletedById(db, id);
  }

  public boolean markDeleted(String login, String name) {
    return CharacterDeletion.markDeleted(db, login, name);
  }

  public int purgeExpiredByLogin(String login) {
    return CharacterDeletion.purgeExpiredByLogin(db, login);
  }

  public int purgeExpiredByLogin(String login, LocalDateTime now) {
    return CharacterDeletion.purgeExpiredByLogin(db, login, now);
  }

  public boolean restore(String login, String name) {
    return restore(login, name, LocalDateTime.now());
  }

  public boolean restoreById(long id) {
    return restoreById(id, LocalDateTime.now());
  }

  boolean restoreById(long id, LocalDateTime now) {
    return CharacterRestoration.byId(db, id, now);
  }

  public boolean restore(String login, String name, LocalDateTime now) {
    return CharacterRestoration.byName(db, login, name, now);
  }

  public int maxCharacterSlots(String login) {
    return CharacterCreationStore.maxCharacterSlots(db, login);
  }

  public int nextFreeSlot(String login) {
    return CharacterCreationStore.nextFreeSlot(db, login);
  }

  public void updateGender(long updateGenderId, int updateGenderIndex) {
    if (updateGenderId <= 0 || updateGenderIndex < 0) {
      throw new IllegalArgumentException(
          "非法更新性别参数 id=" + updateGenderId + ", gender=" + updateGenderIndex);
    }
    try (Connection currentConnection = this.db.open();
        PreparedStatement updateGameCharacter =
            currentConnection.prepareStatement(
                "UPDATE game_character SET gender = ? WHERE id = ?"); ) {
      updateGameCharacter.setInt(1, updateGenderIndex);
      updateGameCharacter.setLong(2, updateGenderId);
      int updated = updateGameCharacter.executeUpdate();
      if (updated == 0) {
        throw new IllegalStateException("更新性别失败，角色不存在 id=" + updateGenderId);
      }
    } catch (java.sql.SQLException currentFailure) {
      throw new IllegalStateException("更新性别失败 id=" + updateGenderId, currentFailure);
    }
  }

  public boolean nameExists(String name) {
    if (name == null || name.isBlank()) {
      return false;
    }
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement =
            currentConnection.prepareStatement(
                "SELECT 1 FROM game_character WHERE LOWER(name) = LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = '') LIMIT 1")) {
      currentStatement.setString(1, name);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按名查重角色失败: " + name, currentFailure);
    }
  }

  public boolean nameExistsForAccount(long accountId, String name) {
    if (name == null || name.isBlank()) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character "
            + "WHERE (name = ? AND (delete_at IS NULL OR trim(delete_at) = '')) "
            + "OR (account_id = ? AND name = ?) LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, name);
      currentStatement.setLong(2, accountId);
      currentStatement.setString(3, name);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按账号与名查重角色失败: " + accountId + "/" + name, currentFailure);
    }
  }

  public boolean nameExists(String login, String name) {
    if (name == null || name.isBlank()) {
      return false;
    }
    if (login == null || login.isBlank()) {
      return nameExists(name);
    }
    String sql =
        "SELECT 1 FROM game_character ch "
            + "WHERE (ch.name = ? AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')) "
            + "OR (ch.name = ? AND ch.account_id = (SELECT id FROM account WHERE login = ?)) "
            + "LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, name);
      currentStatement.setString(2, name);
      currentStatement.setString(3, login);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按登录名与角色名查重失败: " + login + "/" + name, currentFailure);
    }
  }

  static boolean isUniqueConstraintViolation(java.sql.SQLException failure) {
    int code = failure.getErrorCode();
    if (code == org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE.code) {
      return true;
    }
    String message = failure.getMessage();
    return (code & 0xFF) == org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT.code
        && message != null
        && message.contains("UNIQUE constraint failed");
  }

  public Character create(
      String login, int slot, String name, int classId, int level, int[] parts, int[] colors) {
    return CharacterCreationStore.create(db, login, slot, name, classId, level, parts, colors);
  }

  public static record Character(
      long id,
      long accountId,
      int slot,
      String name,
      int classId,
      int level,
      long exp,
      long gold,
      long dia,
      int[] partHash,
      int[] partColor) {
    public static final String[] SLOTS =
        new String[] {"head", "upper", "lower", "hand", "foot", "face", "eye"};

    public boolean hasAppearance() {
      if (this.partHash == null) {
        return false;
      }
      for (int number : this.partHash) {
        if (number != 0) {
          return true;
        }
      }

      return false;
    }
  }
}
