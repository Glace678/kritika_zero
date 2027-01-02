// 【模块职责】为原生宠物分解提供事务内召唤/远征互斥拦截与分解后生命周期表同步清理守卫胶囊。
// 【上游入口与下游输出】供 DisassembleService.readPet 校验前置互斥、供 consumeEquipment 删包后委托 PetAndServantLifecycleService.deletePetInstanceInTx 清理孤儿记录。
// 【线程模型与不变量】无状态纯静态工具类，必须在调用方 EconomyTransaction.write 写事务连接内执行；命中已召唤或活跃远征时抛 IllegalArgumentException 保障整笔事务回滚，绝不静默删 p9_explore_pet_binding。
// 【安全修改指南】不得修改 p19_pet_instance 列结构或 *Migration* 文件；修改后须编译 server.jar 并运行 L065_PetDisassembleLifecycleGuardTest 与 DisassembleAndSalvageLegacyExpireRegression。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.PetAndServantLifecycleService;

/**
 * Zero-conflict lifecycle guard capsule for native pet disassembly ({@code 0x6F6B} / {@code
 * DisassembleService.executePet}).
 */
public final class L065_PetDisassembleLifecycleGuard {
  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_CHARACTER_INVENTORY = "character_inventory";

  private L065_PetDisassembleLifecycleGuard() {}

  /**
   * Asserts inside the caller's write transaction that the target pet is neither summoned ({@code
   * p19_pet_instance.summoned != 0}) nor bound to an active expedition ({@code
   * p9_explore_pet_binding}).
   *
   * @param connection active SQLite transaction connection
   * @param owner character id owning the pet
   * @param petSerial 64-bit pet serial resolved from {@code character_inventory}
   * @param petId pet template item id (may be null or blank)
   * @throws IllegalArgumentException if arguments are invalid or the pet is summoned / on expedition
   * @throws SQLException if underlying SQLite queries fail
   */
  public static void assertPetNotSummonedOrExpeditionInTx(
      Connection connection, long owner, long petSerial, String petId) throws SQLException {
    validateConnectionAndOwner(connection, owner);
    if (petSerial <= 0L) {
      throw new IllegalArgumentException("Invalid pet serial");
    }

    boolean hasPetInstanceRow = checkNotSummonedInTx(connection, owner, petSerial);
    String normalizedPetId = petId == null ? "" : petId.trim();
    boolean inExpedition =
        PetAndServantLifecycleService.isPetInExpeditionInTx(
                connection, owner, normalizedPetId, petSerial)
            || (hasPetInstanceRow
                && PetAndServantLifecycleService.isPetInExpeditionInTx(connection, petSerial));
    if (inExpedition) {
      throw new IllegalArgumentException("Cannot disassemble a pet on expedition");
    }
  }

  /**
   * Resolves the 64-bit pet serial for an inventory row using the same bit-packing semantics as
   * {@code DisassembleService.readPet} and {@code PetAndServantLifecycleService}: {@code
   * ((COALESCE(item_serial_hi, 0) << 32) | (COALESCE(item_serial, 0) & 4294967295))}. Compatible
   * with legacy schemas that lack {@code item_serial_hi}.
   *
   * @param connection active SQLite connection
   * @param owner character id owning the inventory row
   * @param inventoryRowId {@code character_inventory.id}
   * @return resolved 64-bit pet serial, or {@code 0L} if the row does not exist
   * @throws IllegalArgumentException if arguments are invalid
   * @throws SQLException if underlying SQLite queries fail
   */
  public static long resolvePetSerialInTx(Connection connection, long owner, long inventoryRowId)
      throws SQLException {
    validateConnectionAndOwner(connection, owner);
    if (inventoryRowId <= 0L) {
      throw new IllegalArgumentException("Invalid inventory row id");
    }
    if (!TradeModels.tableExists(connection, TABLE_CHARACTER_INVENTORY)) {
      return 0L;
    }

    boolean hasSerial = TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "item_serial");
    boolean hasSerialHi =
        hasSerial
            && TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "item_serial_hi");

    String sql;
    if (hasSerialHi) {
      sql =
          "SELECT ((COALESCE(item_serial_hi, 0) << 32) | (COALESCE(item_serial, 0) & 4294967295))"
              + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    } else if (hasSerial) {
      sql =
          "SELECT COALESCE(item_serial, 0)"
              + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    } else {
      sql = "SELECT id FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    }

    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, inventoryRowId);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /**
   * Cleans up pet lifecycle rows inside the same {@code EconomyTransaction.write} transaction after
   * deleting the {@code character_inventory} pet row. Directly delegates to {@link
   * PetAndServantLifecycleService#deletePetInstanceInTx(Connection, long, long)} and never deletes
   * {@code p9_explore_pet_binding} rows.
   *
   * @param connection active SQLite write transaction connection
   * @param owner character id owning the pet
   * @param petSerial 64-bit pet serial
   * @return {@code true} if a {@code p19_pet_instance} row was deleted; {@code false} otherwise
   * @throws IllegalArgumentException if arguments are invalid
   * @throws SQLException if underlying SQLite updates fail
   */
  public static boolean cleanupPetLifecycleInTx(
      Connection connection, long owner, long petSerial) throws SQLException {
    validateConnectionAndOwner(connection, owner);
    if (petSerial <= 0L) {
      throw new IllegalArgumentException("Invalid pet serial");
    }
    return PetAndServantLifecycleService.deletePetInstanceInTx(connection, owner, petSerial);
  }

  private static boolean checkNotSummonedInTx(
      Connection connection, long owner, long petSerial) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_PET_INSTANCE)) {
      return false;
    }
    String sql =
        "SELECT summoned FROM p19_pet_instance WHERE pet_serial = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        if (rs.getInt(1) != 0) {
          throw new IllegalArgumentException("Cannot disassemble a summoned pet");
        }
        return true;
      }
    }
  }

  private static void validateConnectionAndOwner(Connection connection, long owner) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid owner id");
    }
  }
}
