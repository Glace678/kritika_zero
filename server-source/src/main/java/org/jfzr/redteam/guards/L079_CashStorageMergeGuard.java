// 【模块职责】提供保存箱合堆时的背包绑定态（is_bound）、强化态（enhance_level）与时效态（expire_time）隔离防线。
// 【上游入口与下游输出】供 CashStorageStacks.partialStacks 单行接线或直接委托查询 character_inventory 安全可合并堆叠。
// 【线程模型与不变量】无状态纯静态守卫，复用调用方数据库连接与事务边界，兼容缺列旧版 Schema 且绝不吞异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L079_CashStorageMergeGuardTest 验证绑定隔离、强化排除与旧库兼容。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 零冲突保存箱合堆绑定与强化隔离防线胶囊。
 *
 * <p>动态探测 {@code character_inventory} 表列存在性，构建绑定态（{@code is_bound}）、强化态（{@code
 * enhance_level}）与时效态（{@code expire_time}）安全过滤谓词，防止保存箱领取的未绑定道具静默并入已绑定或已强化堆叠。
 */
public final class L079_CashStorageMergeGuard {
  private static final String TABLE_INVENTORY = "character_inventory";

  /** 与 {@code CashStorageStacks.PartialStack} 字段对齐的可合并未满堆叠快照。 */
  public record PartialStack(long id, int slot, int count, long serial) {}

  private L079_CashStorageMergeGuard() {}

  /**
   * 探测 {@code character_inventory} 是否存在指定列（大小写不敏感）。
   *
   * @param db 当前事务数据库连接
   * @param columnName 目标列名
   * @return 列存在时返回 {@code true}，否则返回 {@code false}
   */
  public static boolean hasInventoryColumn(Connection db, String columnName) throws SQLException {
    Objects.requireNonNull(db, "db");
    if (columnName == null || columnName.isBlank()) {
      return false;
    }
    Set<String> cols = loadInventoryColumns(db);
    return cols.contains(columnName.trim().toLowerCase(Locale.ROOT));
  }

  /**
   * 构建用于 {@code CashStorageStacks.partialStacks} WHERE 子句的安全合堆附加谓词。
   *
   * <p>通过单次 {@code PRAGMA table_info(character_inventory)} 探测列存在性：列存在时附加对应过滤条件，列缺失时自动跳过以兼容旧版精简
   * Schema，不抛出 {@code SQLITE_ERROR}。
   *
   * @param db 当前事务数据库连接
   * @return 以空格与 {@code AND} 开头的安全谓词片段（可能为空字符串）
   */
  public static String buildSafeMergeFilterSql(Connection db) throws SQLException {
    Objects.requireNonNull(db, "db");
    return buildSafeMergeFilterSql(loadInventoryColumns(db));
  }

  /**
   * 查询满足绑定态、强化态、附加属性与时效隔离契约的背包可合并未满堆叠列表（按 {@code slot_index} 升序）。
   *
   * @param db 当前事务数据库连接
   * @param characterId 角色 ID
   * @param tab 背包页签编号
   * @param itemRow 物品定义 {@code row_id}
   * @param itemId 物品编码 {@code item_id}
   * @param capacity 当前页签可用格数上限
   * @param cap 物品最大堆叠上限 {@code MaxStackCount}
   * @return 可安全合堆的未满槽位列表
   */
  public static List<PartialStack> findSafePartialStacks(
      Connection db,
      long characterId,
      int tab,
      long itemRow,
      String itemId,
      int capacity,
      int cap)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (capacity <= 0 || cap <= 1 || itemId == null || itemId.isEmpty()) {
      return List.of();
    }
    Set<String> cols = loadInventoryColumns(db);
    String sql = buildPartialStacksQuerySql(cols);
    List<PartialStack> stacks = new ArrayList<>();
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setLong(3, itemRow);
      query.setString(4, itemId);
      query.setInt(5, capacity);
      query.setInt(6, cap);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(
              new PartialStack(
                  rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4)));
        }
      }
    }
    return stacks;
  }

  private static String buildSafeMergeFilterSql(Set<String> cols) {
    StringBuilder filter = new StringBuilder();
    if (cols.contains("is_bound")) {
      filter.append(" AND COALESCE(is_bound,0)=0");
    }
    if (cols.contains("enhance_level")) {
      filter.append(" AND COALESCE(enhance_level,0)=0");
    }
    if (cols.contains("expire_time")) {
      filter.append(" AND COALESCE(expire_time,'')=''");
    }
    return filter.toString();
  }

  private static String buildPartialStacksQuerySql(Set<String> cols) {
    String serialExpr = resolveSerialExpr(cols);
    String optionFilter =
        cols.contains("option_choice") ? " AND COALESCE(option_choice,'')=''" : "";
    return "SELECT id,slot_index,stack_count,"
        + serialExpr
        + " FROM "
        + TABLE_INVENTORY
        + " WHERE character_id=?"
        + " AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0"
        + " AND slot_index<? AND stack_count>0 AND stack_count<?"
        + optionFilter
        + buildSafeMergeFilterSql(cols)
        + " ORDER BY slot_index";
  }

  private static String resolveSerialExpr(Set<String> cols) {
    boolean hasLo = cols.contains("item_serial");
    boolean hasHi = cols.contains("item_serial_hi");
    if (hasLo && hasHi) {
      return "((coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295))";
    }
    if (hasLo) {
      return "COALESCE(item_serial,0)";
    }
    return "0";
  }

  private static Set<String> loadInventoryColumns(Connection db) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement query = db.prepareStatement("PRAGMA table_info(" + TABLE_INVENTORY + ")");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }
}
