/* 【模块职责】管理归属账号的角色槽、角色资料及延迟删除状态。
 * 【上游入口与下游输出】GameContext 等按账号加载角色；创建写 game_character，删除与恢复更新 delete_at。
 * 【线程模型与不变量】每次入口使用自己的连接，创建 SQL 排斥同账号槽位或全服活跃重名。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟角色测重复槽、删除期与恢复；不得连接真实档。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterDao {
  private static final Logger log = LoggerFactory.getLogger(CharacterDao.class);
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

  private static String normalizeLogin(String login) {
    if (login == null) {
      return null;
    }
    return login.trim().toLowerCase(Locale.ROOT);
  }

  public List<CharacterDao.Character> listByLogin(String listByLoginKey) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement currentStatement =
              currentConnection.prepareStatement(
                  "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = LOWER(?) ORDER BY ch.slot_index"); ) {
        currentStatement.setString(1, normalizeLogin(listByLoginKey));

        try (ResultSet currentRows = currentStatement.executeQuery()) {
          while (currentRows.next()) {
            entries.add(read(currentRows));
          }
        }
      }

      return entries;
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
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findGameCharacter =
              currentConnection.prepareStatement(
                  "SELECT id, account_id, slot_index, name, class_id, level, exp, gold, dia, part_head, part_upper, part_lower, part_hand, part_foot, part_face, part_eye, color_head, color_upper, color_lower, color_hand, color_foot, color_face, color_eye FROM game_character WHERE account_id = ? ORDER BY slot_index"); ) {
        findGameCharacter.setLong(1, listByAccountId);

        try (ResultSet currentRows = findGameCharacter.executeQuery()) {
          while (currentRows.next()) {
            entries.add(read(currentRows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u89d2\u8272\u5931\u8d25: " + listByAccountId, currentFailure);
    }
  }

  private static CharacterDao.Character read(ResultSet inputRows) throws java.sql.SQLException {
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
    try (Connection connection = db.open()) {
      return insertCharacter(connection, owner, slot, name, classId, 1, null, null);
    } catch (java.sql.SQLException failure) {
      if (isUniqueConstraintViolation(failure)) {
        log.warn("Unable to create character for account {} in slot {}", owner, slot, failure);
        return null;
      }
      throw new IllegalStateException(
          "Could not store character for account " + owner + " in slot " + slot, failure);
    }
  }

  private static Character insertCharacter(
      Connection inputConnection,
      long owner,
      int slot,
      String name,
      int classId,
      int level,
      int[] parts,
      int[] colors)
      throws java.sql.SQLException {
    int maxSlots = maxCharacterSlotsInTx(inputConnection, owner);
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
                    + " WHERE LOWER(a.login) = LOWER(?) AND ch.id = ?"
                    + " AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1")) {
      currentStatement.setString(1, normalizeLogin(login));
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
            + " WHERE LOWER(a.login) = LOWER(?) AND LOWER(ch.name) = LOWER(?)"
            + " AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != ''"
            + " ORDER BY ch.slot_index ASC, ch.id ASC LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, normalizeLogin(login));
      currentStatement.setString(2, name);
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next() ? read(currentRows) : null;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按名查待删角色失败: " + name, currentFailure);
    }
  }

  private LocalDateTime deletionDeadline(String login, String characterName) {
    String sql = """
        SELECT ch.delete_at FROM game_character ch
        JOIN account a ON a.id = ch.account_id
        WHERE LOWER(a.login) = LOWER(?) AND ch.name = ?
        ORDER BY CASE WHEN ch.delete_at IS NULL OR trim(ch.delete_at) = '' THEN 0 ELSE 1 END,
          ch.id ASC
        LIMIT 1""";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(login));
      query.setString(2, characterName);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String stored = rows.getString(1);
        return stored == null || stored.isBlank() ? null : LocalDateTime.parse(stored);
      }
    } catch (java.sql.SQLException | java.time.format.DateTimeParseException failure) {
      throw new IllegalStateException(
          "查询角色删除截止时间失败: " + login + "/" + characterName, failure);
    }
  }

  public LocalDateTime deletionDeadlineById(long characterId) {
    String sql = "SELECT delete_at FROM game_character WHERE id = ? LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String stored = rows.getString(1);
        return stored == null || stored.isBlank() ? null : LocalDateTime.parse(stored);
      }
    } catch (java.sql.SQLException | java.time.format.DateTimeParseException failure) {
      throw new IllegalStateException("查询角色删除截止时间失败: id=" + characterId, failure);
    }
  }

  public long deleteRemainingSeconds(String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(login, characterName);
    return deadline == null ? 0L : Math.max(0L, Duration.between(LocalDateTime.now(), deadline).getSeconds());
  }

  public long deleteRemainingSecondsById(long characterId) {
    LocalDateTime deadline = deletionDeadlineById(characterId);
    return deadline == null ? 0L : Math.max(0L, Duration.between(LocalDateTime.now(), deadline).getSeconds());
  }

  public boolean isDeleteExpired(String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(login, characterName);
    return deadline != null && !deadline.isAfter(LocalDateTime.now());
  }

  public boolean isDeleteExpiredById(long characterId) {
    LocalDateTime deadline = deletionDeadlineById(characterId);
    return deadline != null && !deadline.isAfter(LocalDateTime.now());
  }

  public boolean isDeletePending(String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(login, characterName);
    return deadline != null && deadline.isAfter(LocalDateTime.now());
  }

  public boolean isDeletePendingById(long characterId) {
    LocalDateTime deadline = deletionDeadlineById(characterId);
    return deadline != null && deadline.isAfter(LocalDateTime.now());
  }

  public boolean markDeletedById(long characterId) {
    try (Connection conn = this.db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        List<String> activeEscrows = EscrowGuard.listActiveEscrowSources(conn, characterId);
        if (!activeEscrows.isEmpty()) {
          log.warn("拒绝按 id 软删角色：characterId={} 存在活跃托管来源={}", characterId, activeEscrows);
          tx.execute("ROLLBACK");
          return false;
        }
        boolean updated = updateDeleteAt(conn, characterId);
        tx.execute("COMMIT");
        return updated;
      } catch (Exception | Error failure) {
        rollbackQuietly(tx, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按 id 标记删除失败: " + characterId, currentFailure);
    }
  }

  public boolean markDeleted(String login, String characterName) {
    try (Connection conn = this.db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitMarkDeleted(conn, tx, login, characterName);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6807\u8bb0\u5220\u9664\u5931\u8d25: " + characterName, currentFailure);
    }
  }

  private boolean commitMarkDeleted(
      Connection conn, Statement tx, String login, String characterName)
      throws java.sql.SQLException {
    try {
      long characterId = findDeletableCharacterId(conn, login, characterName);
      if (characterId <= 0L) {
        tx.execute("ROLLBACK");
        return false;
      }
      List<String> activeEscrows = EscrowGuard.listActiveEscrowSources(conn, characterId);
      if (!activeEscrows.isEmpty()) {
        log.warn(
            "拒绝软删角色：账号='{}' 角色名='{}' characterId={} 存在活跃托管来源={}",
            login,
            characterName,
            characterId,
            activeEscrows);
        tx.execute("ROLLBACK");
        return false;
      }
      boolean updated = updateDeleteAt(conn, characterId);
      tx.execute("COMMIT");
      return updated;
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private static long findDeletableCharacterId(
      Connection conn, String login, String characterName) throws java.sql.SQLException {
    String sql =
        "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id "
            + "WHERE LOWER(a.login) = LOWER(?) AND LOWER(ch.name) = LOWER(?) "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') "
            + "ORDER BY ch.slot_index ASC, ch.id ASC LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(login));
      query.setString(2, characterName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static boolean updateDeleteAt(Connection conn, long characterId)
      throws java.sql.SQLException {
    String sql =
        "UPDATE game_character SET delete_at = ?, updated_at = ? "
            + "WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '')";
    try (PreparedStatement update = conn.prepareStatement(sql)) {
      LocalDateTime now = LocalDateTime.now();
      update.setString(1, now.plusHours(DELETE_GRACE_HOURS).toString());
      update.setString(2, now.toString());
      update.setLong(3, characterId);
      return update.executeUpdate() > 0;
    }
  }

  public boolean restore(String restoreKey, String inputRestoreKey) {
    return restore(restoreKey, inputRestoreKey, LocalDateTime.now());
  }

  public boolean restoreById(long characterId) {
    return restoreById(characterId, LocalDateTime.now());
  }

  boolean restoreById(long characterId, LocalDateTime now) {
    String sql =
        "UPDATE game_character SET delete_at = NULL, updated_at = ? "
            + "WHERE id = ? "
            + "AND delete_at IS NOT NULL AND trim(delete_at) != '' "
            + "AND delete_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]*' "
            + "AND delete_at > ? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character active "
            + "WHERE LOWER(active.name) = LOWER(game_character.name) "
            + "AND (active.delete_at IS NULL OR trim(active.delete_at) = ''))";
    String nowText = now.toString();
    try (Connection currentConnection = this.db.open();
        PreparedStatement updateGameCharacter = currentConnection.prepareStatement(sql)) {
      updateGameCharacter.setString(1, nowText);
      updateGameCharacter.setLong(2, characterId);
      updateGameCharacter.setString(3, nowText);
      return updateGameCharacter.executeUpdate() > 0;
    } catch (java.sql.SQLException currentFailure) {
      if (isUniqueConstraintViolation(currentFailure)) {
        log.warn("撤销删除冲突：角色 id={} 名称已被其他活跃角色占用", characterId);
        return false;
      }
      throw new IllegalStateException("按 id 撤销删除失败: " + characterId, currentFailure);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按 id 撤销删除失败: " + characterId, currentFailure);
    }
  }

  public boolean restore(String restoreKey, String inputRestoreKey, LocalDateTime now) {
    try (Connection currentConnection = this.db.open();
        Statement tx = currentConnection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitRestore(currentConnection, tx, restoreKey, inputRestoreKey, now);
    } catch (java.sql.SQLException currentFailure) {
      if (isUniqueConstraintViolation(currentFailure)) {
        log.warn("撤销删除冲突：角色名 '{}' 已被其他活跃角色占用", inputRestoreKey);
        return false;
      }
      throw new IllegalStateException(
          "\u64a4\u9500\u5220\u9664\u5931\u8d25: " + inputRestoreKey, currentFailure);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u64a4\u9500\u5220\u9664\u5931\u8d25: " + inputRestoreKey, currentFailure);
    }
  }

  private boolean commitRestore(
      Connection connection,
      Statement tx,
      String restoreKey,
      String inputRestoreKey,
      LocalDateTime now)
      throws java.sql.SQLException {
    try {
      RestoreTarget target = findRestoreTarget(connection, restoreKey, inputRestoreKey);
      if (target == null || !isRestorableDeadline(target.deleteAt(), now)) {
        tx.execute("COMMIT");
        return false;
      }
      boolean restored = applyRestore(connection, target, inputRestoreKey, now);
      tx.execute("COMMIT");
      return restored;
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private static RestoreTarget findRestoreTarget(
      Connection connection, String restoreKey, String inputRestoreKey)
      throws java.sql.SQLException {
    String sql =
        "SELECT ch.id, ch.delete_at FROM game_character ch "
            + "JOIN account a ON a.id = ch.account_id "
            + "WHERE LOWER(a.login) = LOWER(?) AND LOWER(ch.name) = LOWER(?) "
            + "AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != '' "
            + "ORDER BY ch.slot_index ASC, ch.id ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(restoreKey));
      query.setString(2, inputRestoreKey);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? new RestoreTarget(rows.getLong(1), rows.getString(2)) : null;
      }
    }
  }

  private static boolean isRestorableDeadline(String rawDeleteAt, LocalDateTime now) {
    try {
      return LocalDateTime.parse(rawDeleteAt).isAfter(now);
    } catch (DateTimeParseException ignored) {
      return false;
    }
  }

  private static boolean applyRestore(
      Connection connection, RestoreTarget target, String inputRestoreKey, LocalDateTime now)
      throws java.sql.SQLException {
    String sql =
        "UPDATE game_character SET delete_at = NULL, updated_at = ? "
            + "WHERE id = ? AND delete_at = ? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character active "
            + "WHERE LOWER(active.name) = LOWER(?) "
            + "AND (active.delete_at IS NULL OR trim(active.delete_at) = ''))";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setString(1, DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(now));
      update.setLong(2, target.id());
      update.setString(3, target.deleteAt());
      update.setString(4, inputRestoreKey);
      return update.executeUpdate() > 0;
    }
  }

  public int purgeExpiredByLogin(String login) {
    return purgeExpiredByLogin(login, LocalDateTime.now());
  }

  public int purgeExpiredByLogin(String login, LocalDateTime now) {
    if (login == null || login.isBlank()) {
      return 0;
    }
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitPurge(connection, tx, login, now);
    } catch (java.sql.SQLException | DateTimeParseException failure) {
      throw new IllegalStateException("清理已到期删除角色失败: " + login, failure);
    }
  }

  private int commitPurge(Connection connection, Statement tx, String login, LocalDateTime now)
      throws java.sql.SQLException {
    try {
      List<ExpiredRow> expired = findExpiredRows(connection, login, now);
      int deleted =
          expired.isEmpty() ? 0 : deleteExpiredRows(connection, tx, login, expired, now.toString());
      tx.execute("COMMIT");
      return deleted;
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private List<ExpiredRow> findExpiredRows(Connection connection, String login, LocalDateTime now)
      throws java.sql.SQLException {
    String sql =
        "SELECT ch.id, ch.account_id, ch.delete_at FROM game_character ch "
            + "JOIN account a ON a.id = ch.account_id "
            + "WHERE LOWER(a.login) = LOWER(?) AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != ''";
    List<ExpiredRow> expired = new ArrayList<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(login));
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String rawDeleteAt = rows.getString(3);
          if (!LocalDateTime.parse(rawDeleteAt).isAfter(now)) {
            expired.add(new ExpiredRow(rows.getLong(1), rows.getLong(2), rawDeleteAt));
          }
        }
      }
    }
    return expired;
  }

  private int deleteExpiredRows(
      Connection connection, Statement tx, String login, List<ExpiredRow> expired, String nowText)
      throws java.sql.SQLException {
    String sql = "DELETE FROM game_character WHERE id = ? AND account_id = ? AND delete_at = ?";
    int deleted = 0;
    try (PreparedStatement delete = connection.prepareStatement(sql)) {
      for (ExpiredRow row : expired) {
        List<String> nonMailEscrows = EscrowGuard.listActiveNonMailEscrowSources(connection, row.id());
        if (!nonMailEscrows.isEmpty()) {
          log.warn(
              "跳过到期角色硬删：账号='{}' characterId={} 存在在途非邮件托管={}",
              login,
              row.id(),
              nonMailEscrows);
          continue;
        }
        deleted += purgeSingleExpiredRow(connection, tx, login, row, delete, nowText);
      }
    }
    return deleted;
  }

  private int purgeSingleExpiredRow(
      Connection connection,
      Statement tx,
      String login,
      ExpiredRow row,
      PreparedStatement delete,
      String nowText)
      throws java.sql.SQLException {
    tx.execute("SAVEPOINT sp_purge_char");
    try {
      if (TradeModels.tableExists(connection, "track2_mail")) {
        MailService.returnUnclaimedPlayerMailForCharacter(connection, row.id());
      }
      delete.setLong(1, row.id());
      delete.setLong(2, row.accountId());
      delete.setString(3, nowText);
      int removed = delete.executeUpdate();
      tx.execute("RELEASE SAVEPOINT sp_purge_char");
      return removed;
    } catch (java.sql.SQLException rowFailure) {
      rollbackSavepointQuietly(tx, rowFailure);
      log.error(
          "到期角色退信清算或物理删除失败，已跳过：账号='{}' characterId={}",
          login,
          row.id(),
          rowFailure);
      return 0;
    }
  }

  private static void rollbackSavepointQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK TO SAVEPOINT sp_purge_char");
      tx.execute("RELEASE SAVEPOINT sp_purge_char");
    } catch (java.sql.SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (java.sql.SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  private record RestoreTarget(long id, String deleteAt) {}

  private record ExpiredRow(long id, long accountId, String deleteAt) {}

  public int maxCharacterSlots(String loginName) {
    if (loginName == null || loginName.isBlank()) {
      return MAX_ROLE_PER_ACCOUNT;
    }
    try (Connection connection = this.db.open()) {
      if (!tableExists(connection, "p12_cashshop_entitlement")) {
        return MAX_ROLE_PER_ACCOUNT;
      }
      String sql =
          "SELECT COALESCE(SUM(e.quantity), 0) FROM p12_cashshop_entitlement e "
              + "JOIN game_character ch ON ch.id = e.character_id "
              + "JOIN account a ON a.id = ch.account_id "
              + "WHERE LOWER(a.login) = LOWER(?) AND e.product_key = 'premium_player_slot'";
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setString(1, normalizeLogin(loginName));
        try (ResultSet rows = query.executeQuery()) {
          int extraSlots = rows.next() ? Math.max(0, rows.getInt(1)) : 0;
          return MAX_ROLE_PER_ACCOUNT + Math.min(MAX_EXTRA_ROLE_SLOTS, extraSlots);
        }
      }
    } catch (java.sql.SQLException failure) {
      log.warn("读取账号扩展槽位上限失败 login={}: {}", loginName, failure.toString());
      return MAX_ROLE_PER_ACCOUNT;
    }
  }

  private static int maxCharacterSlotsInTx(Connection connection, long accountId)
      throws java.sql.SQLException {
    if (accountId <= 0L || !tableExists(connection, "p12_cashshop_entitlement")) {
      return MAX_ROLE_PER_ACCOUNT;
    }
    String sql =
        "SELECT COALESCE(SUM(e.quantity), 0) FROM p12_cashshop_entitlement e "
            + "JOIN game_character ch ON ch.id = e.character_id "
            + "WHERE ch.account_id = ? AND e.product_key = 'premium_player_slot'";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        int extraSlots = rows.next() ? Math.max(0, rows.getInt(1)) : 0;
        return MAX_ROLE_PER_ACCOUNT + Math.min(MAX_EXTRA_ROLE_SLOTS, extraSlots);
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName)
      throws java.sql.SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public int nextFreeSlot(String nextFreeSlotKey) {
    boolean[] booleanArray = new boolean[maxCharacterSlots(nextFreeSlotKey)];

    for (CharacterDao.Character currentCharacter : this.listByLogin(nextFreeSlotKey)) {
      if (currentCharacter.slot() >= 0 && currentCharacter.slot() < booleanArray.length) {
        booleanArray[currentCharacter.slot()] = true;
      }
    }

    for (int index = 0; index < booleanArray.length; index++) {
      if (!booleanArray[index]) {
        return index;
      }
    }

    return -1;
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
            + "WHERE (LOWER(name) = LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = '')) "
            + "OR (account_id = ? AND LOWER(name) = LOWER(?)) LIMIT 1";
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
            + "WHERE (LOWER(ch.name) = LOWER(?) AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')) "
            + "OR (LOWER(ch.name) = LOWER(?) AND ch.account_id IN (SELECT id FROM account WHERE LOWER(login) = LOWER(?))) "
            + "LIMIT 1";
    try (Connection currentConnection = this.db.open();
        PreparedStatement currentStatement = currentConnection.prepareStatement(sql)) {
      currentStatement.setString(1, name);
      currentStatement.setString(2, name);
      currentStatement.setString(3, normalizeLogin(login));
      try (ResultSet currentRows = currentStatement.executeQuery()) {
        return currentRows.next();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按登录名与角色名查重失败: " + login + "/" + name, currentFailure);
    }
  }

  public static boolean hasRenameNameConflict(
      Connection conn, long accountId, long excludeCharacterId, String newName)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (newName == null || newName.isBlank()) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character "
            + "WHERE id <> ? "
            + "AND ((LOWER(name) = LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = '')) "
            + "OR (account_id = ? AND LOWER(name) = LOWER(?))) LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, excludeCharacterId);
      query.setString(2, newName);
      query.setLong(3, accountId);
      query.setString(4, newName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isUniqueConstraintViolation(java.sql.SQLException failure) {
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
      return insertCharacter(currentConnection, owner, slot, name, classId, level, parts, colors);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Could not store character and appearance", failure);
    }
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
