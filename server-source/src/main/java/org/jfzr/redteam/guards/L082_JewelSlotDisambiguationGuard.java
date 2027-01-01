// 【模块职责】提供 L082 宝石目标装备查询的穿戴态消歧防线，避免穿戴栏与背包同槽位碰撞误拒单。
// 【上游入口与下游输出】供 JewelSocketSchema.loadOwnedItem 接线调用；只读 character_inventory 并返回唯一合法行或 null。
// 【线程模型与不变量】无状态纯函数；同 equipped 态真重复行、无效堆叠或过期物品必返回 null，严禁静默任选。
// 【安全修改指南（供人类与轻量 AI 阅读）】改后运行 org.jfzr.redteam.race.JewelImprintCraftRaceTest 与 JewelSocketServiceRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;

public final class L082_JewelSlotDisambiguationGuard {
  private static final int UNEQUIPPED = 0;
  private static final int EQUIPPED = 1;
  private static final int EXPLICIT_QUERY_LIMIT = 2;
  private static final int DISAMBIGUATE_QUERY_LIMIT = 4;

  public record OwnedItemRow(
      long id,
      int tab,
      int slotIndex,
      String itemId,
      int stackCount,
      int equipped,
      String expireTime) {
    public OwnedItemRow(
        long id, String itemId, int stackCount, int equipped, String expireTime) {
      this(id, 0, 0, itemId, stackCount, equipped, expireTime);
    }
  }

  private L082_JewelSlotDisambiguationGuard() {}

  public static OwnedItemRow loadOwnedItemDisambiguated(
      Connection conn, int characterId, int tab, int slotIndex, Boolean expectedEquipped)
      throws SQLException {
    return loadOwnedItemDisambiguated(conn, characterId, tab, slotIndex, expectedEquipped, false);
  }

  public static OwnedItemRow loadOwnedItemDisambiguated(
      Connection conn,
      int characterId,
      int tab,
      int slotIndex,
      Boolean expectedEquipped,
      boolean requirePermanent)
      throws SQLException {
    if (conn == null || characterId <= 0 || tab < 0 || slotIndex < 0) {
      return null;
    }
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    int resolvedTab = hasTab ? tab : 0;
    List<OwnedItemRow> rows =
        queryCandidateRows(
            conn, characterId, tab, resolvedTab, slotIndex, expectedEquipped, hasTab, hasExpire);
    OwnedItemRow selected = selectDisambiguatedRow(rows, expectedEquipped);
    if (selected == null || selected.stackCount() < 1 || isExpired(selected.expireTime())) {
      return null;
    }
    if (requirePermanent && hasExpireTime(selected.expireTime())) {
      return null;
    }
    return selected;
  }

  private static List<OwnedItemRow> queryCandidateRows(
      Connection conn,
      int characterId,
      int tab,
      int resolvedTab,
      int slotIndex,
      Boolean expectedEquipped,
      boolean hasTab,
      boolean hasExpire)
      throws SQLException {
    String sql = buildQuerySql(expectedEquipped != null, hasTab, hasExpire);
    List<OwnedItemRow> candidates = new ArrayList<>(DISAMBIGUATE_QUERY_LIMIT);
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, tab);
      }
      query.setInt(idx++, slotIndex);
      if (expectedEquipped != null) {
        query.setInt(idx, expectedEquipped ? EQUIPPED : UNEQUIPPED);
      }
      try (ResultSet rs = query.executeQuery()) {
        while (rs.next()) {
          candidates.add(
              new OwnedItemRow(
                  rs.getLong(1),
                  resolvedTab,
                  slotIndex,
                  rs.getString(2),
                  rs.getInt(3),
                  rs.getInt(4),
                  rs.getString(5)));
        }
      }
    }
    return candidates;
  }

  private static String buildQuerySql(
      boolean filterEquipped, boolean hasTab, boolean hasExpire) {
    String expireCol = hasExpire ? ", expire_time" : ", NULL";
    String tabFilter = hasTab ? "AND tab = ? " : "";
    String eqFilter = filterEquipped ? "AND equipped = ? " : "";
    int limit = filterEquipped ? EXPLICIT_QUERY_LIMIT : DISAMBIGUATE_QUERY_LIMIT;
    return "SELECT id, item_id, stack_count, equipped" + expireCol
        + " FROM character_inventory WHERE character_id = ? "
        + tabFilter
        + "AND slot_index = ? "
        + eqFilter
        + "ORDER BY equipped ASC, id ASC LIMIT " + limit;
  }

  private static OwnedItemRow selectDisambiguatedRow(
      List<OwnedItemRow> rows, Boolean expectedEquipped) {
    if (rows.isEmpty()) {
      return null;
    }
    if (expectedEquipped != null) {
      return rows.size() == 1 ? rows.get(0) : null;
    }
    OwnedItemRow unequippedRow = null;
    OwnedItemRow equippedRow = null;
    for (OwnedItemRow row : rows) {
      if (row.equipped() == UNEQUIPPED) {
        if (unequippedRow != null) {
          return null;
        }
        unequippedRow = row;
      } else {
        if (equippedRow != null) {
          return null;
        }
        equippedRow = row;
      }
    }
    return unequippedRow != null ? unequippedRow : equippedRow;
  }

  private static boolean hasExpireTime(String expireTime) {
    return expireTime != null && !expireTime.isBlank();
  }

  private static boolean isExpired(String expireTime) {
    if (expireTime == null || expireTime.isBlank()) {
      return false;
    }
    String trimmed = expireTime.trim();
    Instant parsed = parseInstant(trimmed);
    if (parsed == null) {
      return true;
    }
    return parsed.isBefore(Instant.now());
  }

  private static Instant parseInstant(String value) {
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException firstFailure) {
      return parseLocalUtcInstant(value);
    }
  }

  private static Instant parseLocalUtcInstant(String value) {
    try {
      return LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException secondFailure) {
      return null;
    }
  }
}
