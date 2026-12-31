/* 【模块职责】强制按角色归属隔离仓库与邮件物品附魔编码，阻断 9 参数 NativeItemCodec.basic 跨角色附魔泄露及邮件耐久/强化错位。
 * 【上游入口与下游输出】供 BankSync.encodeItem 与 MailSync.writeEscrowedPreview 委托调用；读取 p8_bank_item_ext_attr 或显式归属附魔并输出 10 参数 NativeItemCodec 线协议字节。
 * 【线程模型与不变量】无状态纯函数与只读查询；拒绝 characterId <= 0 的无主查询，禁止用 p8_bank_item.id 碰撞查询 character_item_enchants，邮件侧严格区分 durability 与 enhanceLevel。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L062_CrossCharEnchantIsolationTest 验证跨角色隔离与字段对齐。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;

public final class L062_CrossCharEnchantIsolationGuard {
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));
  private static final String BANK_EXT_TABLE = "p8_bank_item_ext_attr";
  private static final String BANK_ENCHANT_ATTR = "character_item_enchants";
  private static final int ENCHANT_JSON_FIELDS = 10;

  private L062_CrossCharEnchantIsolationGuard() {}

  public static long requireScopedOwner(long characterId) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException(
          "characterId must be positive for scoped enchant isolation: " + characterId);
    }
    return characterId;
  }

  public static List<Map<String, Object>> loadScopedWireEnchantsBySerial(
      long characterId, long itemSerial) {
    long scopedOwner = requireScopedOwner(characterId);
    if (itemSerial <= 0L) {
      return List.of();
    }
    return EnchantService.loadWireEnchantsBySerial(scopedOwner, itemSerial);
  }

  public static List<Map<String, Object>> loadBankExtWireEnchants(Database db, long bankItemId) {
    if (db == null || bankItemId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      return loadBankExtWireEnchants(conn, bankItemId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to load bank extended enchants for bank_item_id=" + bankItemId, ex);
    }
  }

  public static List<Map<String, Object>> loadBankExtWireEnchants(Connection conn, long bankItemId)
      throws SQLException {
    if (conn == null || bankItemId <= 0L || !tableExists(conn, BANK_EXT_TABLE)) {
      return List.of();
    }
    List<EnchantService.EnchantEntry> entries = new ArrayList<>();
    String sql =
        "SELECT payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id=? AND attr_table=? ORDER BY row_seq";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setString(2, BANK_ENCHANT_ATTR);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          entries.add(parseBankEnchantRow(bankItemId, rs.getString(1)));
        }
      }
    }
    return entries.isEmpty() ? List.of() : EnchantService.toWireEnchants(entries);
  }

  public static byte[] encodeIsolatedBankItem(BankService.BankItem item) {
    return encodeBankItemWithEnchants(item, List.of());
  }

  public static byte[] encodeScopedBankItem(long ownerCharacterId, BankService.BankItem item) {
    requireScopedOwner(ownerCharacterId);
    return encodeBankItemWithEnchants(item, List.of());
  }

  public static byte[] encodeScopedBankItem(
      long ownerCharacterId, BankService.BankItem item, Database db) {
    requireScopedOwner(ownerCharacterId);
    if (item == null) {
      return NativeItemCodec.encode(InventoryItemBusiness.empty());
    }
    List<Map<String, Object>> ownEnchants = loadBankExtWireEnchants(db, item.id());
    return encodeBankItemWithEnchants(item, ownEnchants);
  }

  public static byte[] encodeScopedBankItem(
      long ownerCharacterId,
      BankService.BankItem item,
      List<Map<String, Object>> bankExtEnchants) {
    requireScopedOwner(ownerCharacterId);
    return encodeBankItemWithEnchants(item, bankExtEnchants);
  }

  public static Map<String, Object> buildScopedMailPreview(
      long ownerCharacterId,
      MailService.AttachmentItem att,
      float durability,
      float maxDurability,
      String bindType,
      List<Map<String, Object>> scopedEnchants) {
    requireScopedOwner(ownerCharacterId);
    if (att == null || att.itemId() == null || att.itemId().isBlank()) {
      throw new IllegalArgumentException("Mail attachment item must have a non-blank itemId");
    }
    validateDurability("durability", durability);
    validateDurability("maxDurability", maxDurability);
    String safeGrade = att.grade() == null ? "" : att.grade();
    List<Map<String, Object>> safeEnchants =
        scopedEnchants == null ? List.of() : List.copyOf(scopedEnchants);
    Map<String, Object> item =
        NativeItemCodec.basic(
            ItemHash.of(att.itemId()),
            att.itemUid(),
            att.stackCount(),
            safeGrade,
            durability,
            maxDurability,
            Map.of(),
            NO_LOCK,
            NEVER,
            safeEnchants);
    item.put("EnhanceLevel", (long) att.enhanceLevel());
    if (bindType != null && !bindType.isBlank()) {
      item.put("BindType", bindType);
      if ("BIND_ON_PICKUP".equalsIgnoreCase(bindType)) {
        item.put("IsTradable", 0L);
      }
    }
    return item;
  }

  public static byte[] encodeScopedMailPreview(
      long ownerCharacterId, MailService.AttachmentItem att, String bindType) {
    return encodeScopedMailPreview(ownerCharacterId, att, 0.0f, 0.0f, bindType, List.of());
  }

  public static byte[] encodeScopedMailPreview(
      long ownerCharacterId, MailService.AttachmentItem att, float durability, String bindType) {
    return encodeScopedMailPreview(
        ownerCharacterId, att, durability, durability, bindType, List.of());
  }

  public static byte[] encodeScopedMailPreview(
      long ownerCharacterId,
      MailService.AttachmentItem att,
      float durability,
      float maxDurability,
      String bindType,
      List<Map<String, Object>> scopedEnchants) {
    Map<String, Object> map =
        buildScopedMailPreview(
            ownerCharacterId, att, durability, maxDurability, bindType, scopedEnchants);
    return NativeItemCodec.encode(map);
  }

  private static byte[] encodeBankItemWithEnchants(
      BankService.BankItem item, List<Map<String, Object>> bankExtEnchants) {
    if (item == null) {
      return NativeItemCodec.encode(InventoryItemBusiness.empty());
    }
    if (item.itemId() == null || item.itemId().isBlank()) {
      throw new IllegalArgumentException("Bank item must have a non-blank itemId");
    }
    float currentDurability = (float) item.durability();
    validateDurability("bank durability", currentDurability);
    String safeGrade = item.grade() == null ? "" : item.grade();
    List<Map<String, Object>> safeEnchants =
        bankExtEnchants == null ? List.of() : List.copyOf(bankExtEnchants);
    Map<String, Object> map =
        NativeItemCodec.basic(
            ItemHash.of(item.itemId()),
            item.id(),
            item.stackCount(),
            safeGrade,
            currentDurability,
            currentDurability,
            Map.of(),
            NO_LOCK,
            NEVER,
            safeEnchants);
    map.put("EnhanceLevel", (long) item.enhanceLevel());
    return NativeItemCodec.encode(map);
  }

  private static void validateDurability(String label, float value) {
    if (!Float.isFinite(value) || value < 0.0f) {
      throw new IllegalArgumentException(label + " must be finite and non-negative: " + value);
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static EnchantService.EnchantEntry parseBankEnchantRow(long bankItemId, String payload)
      throws SQLException {
    List<String> fields = decodeJsonArray(payload);
    if (fields.size() != ENCHANT_JSON_FIELDS) {
      throw new SQLException(
          "Unexpected bank enchant field count: " + fields.size() + " != " + ENCHANT_JSON_FIELDS);
    }
    try {
      return new EnchantService.EnchantEntry(
          bankItemId,
          Integer.parseInt(fields.get(0)),
          fields.get(1),
          fields.get(2),
          fields.get(3),
          fields.get(4),
          fields.get(5),
          (float) Double.parseDouble(fields.get(6)),
          (float) Double.parseDouble(fields.get(7)),
          Long.parseLong(fields.get(9)));
    } catch (NumberFormatException ex) {
      throw new SQLException("Malformed numeric field in bank enchant payload", ex);
    }
  }

  private static List<String> decodeJsonArray(String json) throws SQLException {
    if (json == null || json.length() < 2 || json.charAt(0) != '[') {
      throw new SQLException("Malformed bank enchant JSON array");
    }
    List<String> out = new ArrayList<>();
    int idx = 1;
    int len = json.length();
    while (idx < len && json.charAt(idx) != ']') {
      idx = skipWhitespace(json, idx);
      if (idx >= len) {
        throw new SQLException("Unterminated bank enchant JSON array");
      }
      idx = json.charAt(idx) == '"' ? readJsonString(json, idx + 1, out) : readJsonNumber(json, idx, out);
      idx = skipWhitespace(json, idx);
      if (idx < len && json.charAt(idx) == ',') {
        idx++;
      } else if (idx >= len || json.charAt(idx) != ']') {
        throw new SQLException("Expected delimiter in bank enchant JSON array");
      }
    }
    return out;
  }

  private static int skipWhitespace(String text, int start) {
    int idx = start;
    while (idx < text.length() && Character.isWhitespace(text.charAt(idx))) {
      idx++;
    }
    return idx;
  }

  private static int readJsonString(String json, int start, List<String> out) throws SQLException {
    StringBuilder sb = new StringBuilder();
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i++);
      if (ch == '"') {
        out.add(sb.toString());
        return i;
      }
      if (ch != '\\') {
        sb.append(ch);
        continue;
      }
      i = appendEscape(json, i, sb);
    }
    throw new SQLException("Unterminated string in bank enchant JSON");
  }

  private static int appendEscape(String json, int idx, StringBuilder sb) throws SQLException {
    if (idx >= json.length()) {
      throw new SQLException("Unterminated escape in bank enchant JSON");
    }
    char esc = json.charAt(idx++);
    switch (esc) {
      case '"', '\\', '/' -> sb.append(esc);
      case 'b' -> sb.append('\b');
      case 'f' -> sb.append('\f');
      case 'n' -> sb.append('\n');
      case 'r' -> sb.append('\r');
      case 't' -> sb.append('\t');
      case 'u' -> {
        if (idx + 4 > json.length()) {
          throw new SQLException("Truncated unicode escape in bank enchant JSON");
        }
        sb.append((char) Integer.parseInt(json.substring(idx, idx + 4), 16));
        idx += 4;
      }
      default -> throw new SQLException("Invalid escape in bank enchant JSON: " + esc);
    }
    return idx;
  }

  private static int readJsonNumber(String json, int start, List<String> out) throws SQLException {
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i);
      if (ch == ',' || ch == ']' || Character.isWhitespace(ch)) {
        break;
      }
      i++;
    }
    if (i == start) {
      throw new SQLException("Empty token in bank enchant JSON");
    }
    out.add(json.substring(start, i));
    return i;
  }
}
