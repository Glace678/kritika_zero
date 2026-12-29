/* 【模块职责】实现活动宠物（KriPet）按宠物索引隔离的喂养封顶、经验卡扣除与进化阶段状态机。
 * 【上游入口与下游输出】由 P12EventSessionService 派发 0xF695/0xA5C1，经 P12WaveStateDao 读写 p12_kripet_growth。
 * 【线程模型与不变量】ensureSchema 在业务 runAtomic 外独立幂等提交；拒绝时回滚业务事务且不回滚建表，多宠互不串扰。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阶段经验曲线或扣卡规则后运行 P12KriPetEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;

public final class P12KriPetEventService {
  public static final int RESULT_OK = 0;
  public static final int ERR_INVALID_REQUEST = 1;
  public static final int ERR_EXP_ALREADY_FULL = 2;
  public static final int ERR_INSUFFICIENT_CARDS = 3;
  public static final int ERR_EXP_NOT_FULL = 4;
  public static final int ERR_MAX_STAGE_REACHED = 5;

  public static final int CARD_EXP_UNIT = 50;
  public static final int MAX_CARDS_PER_USE = 1000;
  private static final int[] STAGE_MAX_EXP = {200, 500, 1000, 2000};
  public static final int MAX_STAGE = STAGE_MAX_EXP.length - 1;

  private static final String DDL_KRIPET_GROWTH =
      "CREATE TABLE IF NOT EXISTS p12_kripet_growth ("
          + "character_id INTEGER NOT NULL,"
          + "pet_index INTEGER NOT NULL,"
          + "stage INTEGER NOT NULL DEFAULT 0 CHECK(stage >= 0),"
          + "exp INTEGER NOT NULL DEFAULT 0 CHECK(exp >= 0),"
          + "max_exp INTEGER NOT NULL CHECK(max_exp > 0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, pet_index))";

  private static final Object SCHEMA_LOCK = new Object();
  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  public record GrowthState(int stage, int exp, int maxExp) {}

  private record UseExpCardRequest(int petIndex, int cardCount, String itemId) {}

  private record InventoryStack(long id, int stackCount) {}

  private static final class RejectionHolder {
    int code = ERR_INVALID_REQUEST;
    GrowthState state;
  }

  private P12KriPetEventService() {}

  public static int maxExpForStage(int stage) {
    if (stage < 0 || stage > MAX_STAGE) {
      throw new IllegalArgumentException("invalid kripet stage: " + stage);
    }
    return STAGE_MAX_EXP[stage];
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_KRIPET_GROWTH);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    Database database = stateDao.database();
    synchronized (SCHEMA_LOCK) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
    }
    stateDao.runAtomic(
        true,
        connection -> {
          ensureSchema(connection);
          return null;
        });
    synchronized (SCHEMA_LOCK) {
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  public static void handleUseExpCard(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    UseExpCardRequest request = parseUseExpCardRequest(packet.body());
    if (request == null || characterId <= 0) {
      writeUseExpCardReply(overrides, ERR_INVALID_REQUEST, 0, 0, STAGE_MAX_EXP[0]);
      return;
    }
    ensureSchema(stateDao);
    RejectionHolder rejection = new RejectionHolder();
    try {
      GrowthState updated =
          stateDao.runAtomic(
              true, connection -> applyUseExpCard(connection, characterId, request, rejection));
      writeUseExpCardReply(
          overrides, RESULT_OK, request.petIndex(), updated.exp(), updated.maxExp());
    } catch (BusinessRejectionException rejected) {
      GrowthState current = rejection.state;
      int exp = current != null ? current.exp() : 0;
      int maxExp = current != null ? current.maxExp() : STAGE_MAX_EXP[0];
      writeUseExpCardReply(overrides, rejection.code, request.petIndex(), exp, maxExp);
    }
  }

  public static void handleEvolve(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    int petIndex = parseEvolveRequest(packet.body());
    if (petIndex < 0 || characterId <= 0) {
      writeEvolveReply(overrides, ERR_INVALID_REQUEST, 0);
      return;
    }
    ensureSchema(stateDao);
    RejectionHolder rejection = new RejectionHolder();
    try {
      stateDao.runAtomic(
          true, connection -> applyEvolve(connection, characterId, petIndex, rejection));
      writeEvolveReply(overrides, RESULT_OK, petIndex);
    } catch (BusinessRejectionException rejected) {
      writeEvolveReply(overrides, rejection.code, petIndex);
    }
  }

  public static GrowthState loadGrowth(P12WaveStateDao stateDao, int characterId, int petIndex) {
    ensureSchema(stateDao);
    return stateDao.runAtomic(false, connection -> selectGrowth(connection, characterId, petIndex));
  }

  private static GrowthState applyUseExpCard(
      Connection connection,
      int characterId,
      UseExpCardRequest request,
      RejectionHolder rejection)
      throws SQLException {
    GrowthState existing = selectGrowth(connection, characterId, request.petIndex());
    GrowthState current = existing != null ? existing : new GrowthState(0, 0, STAGE_MAX_EXP[0]);
    rejection.state = current;
    if (current.exp() >= current.maxExp()) {
      rejection.code = ERR_EXP_ALREADY_FULL;
      throw new BusinessRejectionException("kripet exp already at stage max");
    }
    if (inventoryTableExists(connection)) {
      deductExpCards(connection, characterId, request.itemId(), request.cardCount(), rejection);
    }
    long gained = (long) request.cardCount() * CARD_EXP_UNIT;
    int nextExp = (int) Math.min((long) current.maxExp(), (long) current.exp() + gained);
    upsertGrowth(
        connection, characterId, request.petIndex(), current.stage(), nextExp, current.maxExp());
    return new GrowthState(current.stage(), nextExp, current.maxExp());
  }

  private static GrowthState applyEvolve(
      Connection connection, int characterId, int petIndex, RejectionHolder rejection)
      throws SQLException {
    GrowthState current = selectGrowth(connection, characterId, petIndex);
    if (current == null || current.exp() < current.maxExp()) {
      rejection.code = ERR_EXP_NOT_FULL;
      throw new BusinessRejectionException("kripet exp not full for evolve");
    }
    if (current.stage() >= MAX_STAGE) {
      rejection.code = ERR_MAX_STAGE_REACHED;
      throw new BusinessRejectionException("kripet already at max stage");
    }
    int nextStage = current.stage() + 1;
    int nextMaxExp = maxExpForStage(nextStage);
    String sql =
        "UPDATE p12_kripet_growth SET stage = ?, exp = 0, max_exp = ?, updated_at = ? "
            + "WHERE character_id = ? AND pet_index = ? AND stage = ? AND exp >= max_exp";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, nextStage);
      statement.setInt(2, nextMaxExp);
      statement.setLong(3, System.currentTimeMillis());
      statement.setInt(4, characterId);
      statement.setInt(5, petIndex);
      statement.setInt(6, current.stage());
      if (statement.executeUpdate() != 1) {
        rejection.code = ERR_EXP_NOT_FULL;
        throw new BusinessRejectionException("kripet evolve state changed concurrently");
      }
    }
    return new GrowthState(nextStage, 0, nextMaxExp);
  }

  private static GrowthState selectGrowth(Connection connection, int characterId, int petIndex)
      throws SQLException {
    String sql =
        "SELECT stage, exp, max_exp FROM p12_kripet_growth "
            + "WHERE character_id = ? AND pet_index = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setInt(2, petIndex);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new GrowthState(rows.getInt(1), rows.getInt(2), rows.getInt(3));
      }
    }
  }

  private static void upsertGrowth(
      Connection connection,
      int characterId,
      int petIndex,
      int stage,
      int exp,
      int maxExp)
      throws SQLException {
    String sql =
        "INSERT INTO p12_kripet_growth"
            + "(character_id, pet_index, stage, exp, max_exp, updated_at) "
            + "VALUES(?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pet_index) DO UPDATE SET "
            + "stage = excluded.stage, exp = excluded.exp, max_exp = excluded.max_exp, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setInt(2, petIndex);
      statement.setInt(3, stage);
      statement.setInt(4, exp);
      statement.setInt(5, maxExp);
      statement.setLong(6, System.currentTimeMillis());
      statement.executeUpdate();
    }
  }

  private static boolean inventoryTableExists(Connection connection) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'character_inventory'";
    try (PreparedStatement statement = connection.prepareStatement(sql);
        ResultSet rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  private static void deductExpCards(
      Connection connection,
      int characterId,
      String itemId,
      int cardCount,
      RejectionHolder rejection)
      throws SQLException {
    List<InventoryStack> stacks = loadMatchingCardStacks(connection, characterId, itemId);
    long available = 0L;
    for (InventoryStack stack : stacks) {
      available += stack.stackCount();
    }
    if (available < cardCount) {
      rejection.code = ERR_INSUFFICIENT_CARDS;
      throw new BusinessRejectionException("insufficient kripet exp cards");
    }
    int remaining = cardCount;
    for (InventoryStack stack : stacks) {
      if (remaining <= 0) {
        break;
      }
      int consume = Math.min(remaining, stack.stackCount());
      applyStackDeduction(connection, characterId, stack, consume, rejection);
      remaining -= consume;
    }
  }

  private static List<InventoryStack> loadMatchingCardStacks(
      Connection connection, int characterId, String itemId) throws SQLException {
    boolean explicitItem = itemId != null && !itemId.isEmpty();
    String sql =
        explicitItem
            ? "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND stack_count > 0 AND item_id = ? ORDER BY id ASC"
            : "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND stack_count > 0 "
                + "AND (LOWER(item_id) LIKE '%kripet%exp%' OR LOWER(item_id) LIKE '%pet_exp%' "
                + "OR LOWER(item_id) = 'kripet_exp_card') ORDER BY id ASC";
    List<InventoryStack> stacks = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      if (explicitItem) {
        statement.setString(2, itemId);
      }
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          stacks.add(new InventoryStack(rows.getLong(1), rows.getInt(2)));
        }
      }
    }
    return stacks;
  }

  private static void applyStackDeduction(
      Connection connection,
      int characterId,
      InventoryStack stack,
      int consume,
      RejectionHolder rejection)
      throws SQLException {
    int updated;
    if (consume >= stack.stackCount()) {
      String deleteSql =
          "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND stack_count = ?";
      try (PreparedStatement statement = connection.prepareStatement(deleteSql)) {
        statement.setLong(1, stack.id());
        statement.setInt(2, characterId);
        statement.setInt(3, stack.stackCount());
        updated = statement.executeUpdate();
      }
    } else {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND stack_count = ?";
      try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
        statement.setInt(1, consume);
        statement.setLong(2, stack.id());
        statement.setInt(3, characterId);
        statement.setInt(4, stack.stackCount());
        updated = statement.executeUpdate();
      }
    }
    if (updated != 1) {
      rejection.code = ERR_INSUFFICIENT_CARDS;
      throw new BusinessRejectionException("kripet exp card stack changed concurrently");
    }
  }

  private static UseExpCardRequest parseUseExpCardRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return null;
    }
    int petIndex = P12WireDecoders.readIntAt(body, 0);
    if (petIndex < 0) {
      return null;
    }
    if (body.length == 4) {
      return new UseExpCardRequest(petIndex, 1, "");
    }
    if (body.length < 8) {
      return null;
    }
    int cardCount = P12WireDecoders.readIntAt(body, 4);
    if (cardCount <= 0 || cardCount > MAX_CARDS_PER_USE) {
      return null;
    }
    if (body.length == 8) {
      return new UseExpCardRequest(petIndex, cardCount, "");
    }
    String itemId = parseExactWideString(body, 8);
    if (itemId == null || itemId.isBlank()) {
      return null;
    }
    return new UseExpCardRequest(petIndex, cardCount, itemId);
  }

  private static int parseEvolveRequest(byte[] body) {
    if (body == null || body.length != 4) {
      return -1;
    }
    int petIndex = P12WireDecoders.readIntAt(body, 0);
    return petIndex >= 0 ? petIndex : -1;
  }

  private static String parseExactWideString(byte[] body, int offset) {
    if (offset + 4 > body.length) {
      return null;
    }
    int units = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int expectedLength = offset + 2 + units * 2;
    if (units < 1 || expectedLength != body.length) {
      return null;
    }
    int terminatorOffset = expectedLength - 2;
    int terminator = (body[terminatorOffset] & 0xFF) | ((body[terminatorOffset + 1] & 0xFF) << 8);
    if (terminator != 0) {
      return null;
    }
    try {
      ByteBuffer slice = ByteBuffer.wrap(body, offset + 2, (units - 1) * 2);
      String decoded = StandardCharsets.UTF_16LE.newDecoder().decode(slice).toString();
      return decoded.indexOf(0) < 0 ? decoded : null;
    } catch (CharacterCodingException malformed) {
      return null;
    }
  }

  private static void writeUseExpCardReply(
      Map<String, Object> overrides, int result, int petIndex, int resultExp, int maxExp) {
    overrides.put("Result", result);
    overrides.put("PetIndex", petIndex);
    overrides.put("ResultExp", resultExp);
    overrides.put("MaxExp", maxExp);
  }

  private static void writeEvolveReply(Map<String, Object> overrides, int result, int index) {
    overrides.put("Result", result);
    overrides.put("Index", index);
  }
}
