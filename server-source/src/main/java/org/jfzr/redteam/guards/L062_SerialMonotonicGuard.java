/* 【模块职责】提供跨容器单调低 32 位物品序列号防御胶囊，防止绕过分配器导致幽灵 UID 撞号或 32 位回绕。
 * 【上游入口与下游输出】供 StockInventoryTransactions、P12PuzzleEventService 与 HomesteadInventoryBridge 接线调用，委托 InventorySerialAllocator 分配并做二次断言。
 * 【线程模型与不变量】严格复用调用方已持有的 SQLite 写事务连接（BEGIN IMMEDIATE），不另开连接；强制 0 < serial <= 0xFFFFFFFFL 且 7 表零占用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改断言边界或扫描表集合时须同步运行 InventorySlotOverflowFuzzTest 与 InventorySerialAllocationRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.InventorySerialAllocator;

/**
 * 跨容器低 32 位序列号单调分配守卫胶囊（L062）。
 *
 * <p>在调用方既有的 SQLite 写事务连接内完成 {@code item_serial_seq} 就绪校验、7 表高水位单调取号、
 * 32 位上界检查与 7 表无冲突二次断言，任一不变量受损均 fail-closed 拒绝分配。
 */
public final class L062_SerialMonotonicGuard {
  public static final long MAX_LOW_SERIAL = 0xFFFFFFFFL;

  private L062_SerialMonotonicGuard() {}

  /**
   * 在调用方已开启的 SQLite 写事务内安全分配一个全局唯一的低 32 位物品序列号。
   *
   * <p>严禁在本方法内另开数据库连接，确保全程复用 {@code connection} 避免 {@code SQLITE_BUSY} 锁等待或死锁。
   *
   * @param connection 调用方当前持有的 SQLite 写事务连接
   * @return 严格满足 {@code 0 < serial <= 0xFFFFFFFFL} 且在 7 张表均未占用的单调序列号
   * @throws SQLException 数据库访问或序列持久化失败时抛出
   * @throws IllegalArgumentException 当连接为空或低 32 位序列号空间已耗尽时 fail-closed 抛出
   * @throws IllegalStateException 当返回值越界或二次断言检测到跨容器 UID 占用冲突时 fail-closed 抛出
   */
  public static long allocateSafeLowSerialInTx(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("SQLite transaction connection must not be null");
    }
    InventorySerialAllocator.ensureSchema(connection);
    long serial = InventorySerialAllocator.nextLowSerial(connection);
    verifySafeLowSerial(connection, serial);
    return serial;
  }

  /**
   * 对低 32 位序列号执行范围与 7 表零占用二次断言（fail-closed）。
   *
   * @param connection 调用方当前持有的 SQLite 连接
   * @param serial 待校验的低 32 位序列号
   * @throws SQLException 数据库查询失败时抛出
   */
  public static void verifySafeLowSerial(Connection connection, long serial) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("SQLite transaction connection must not be null");
    }
    if (serial <= 0L || serial > MAX_LOW_SERIAL) {
      throw new IllegalStateException("Allocated low serial out of 32-bit bounds: " + serial);
    }
    if (InventorySerialAllocator.isUidOccupied(connection, 0L, serial)) {
      throw new IllegalStateException(
          "Cross-container UID collision detected across 7 tables for serial: " + serial);
    }
  }
}
