// 【模块职责】封装 L019 全服通告文本净化、0x2DBC/0x4E4A 协议编码与强化后装备品阶只读查询。
// 【上游入口与下游输出】EnhanceRareDropBroadcastGate 委托本类读取权威品阶并构造 P12 线格式广播帧。
// 【线程模型与不变量】无状态工具类，所有查询均 fail-closed；编码字段与 p12_s2c_catalog.tsv 保持 100% 吻合。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L019EnhanceRareDropBroadcastGateTest 校验往返解码零剩余字节与字符净化。

package org.jfzr.expansion.l019;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class BroadcastWireCodec {
  private static final Logger log = LoggerFactory.getLogger(BroadcastWireCodec.class);

  record ItemMetadata(String itemId, String itemName, String grade) {}

  private BroadcastWireCodec() {}

  static Packet encodeWorldNotice(
      int noticeType, String playerName, int level, String itemName, long itemSerial, long gold) {
    L019S2cFrameCodec.AnnonceNoticeType type =
        L019S2cFrameCodec.AnnonceNoticeType.fromWireCode(noticeType);
    return L019S2cFrameCodec.encodeAnnonceFields(
        type, playerName, level, itemName, itemSerial, gold);
  }

  static List<Packet> buildEnhancePackets(
      String playerName, int targetLevel, String itemName, long itemSerial) {
    Packet notice = encodeWorldNotice(
        EnhanceRareDropBroadcastGate.NOTICE_TYPE_ENHANCE,
        playerName, targetLevel, itemName, itemSerial, 0L);
    String message = "恭喜 「" + playerName + "」 将 「" + itemName + "」 成功强化至 +" + targetLevel + "！";
    Packet world = L019S2cFrameCodec.encodeSystemEventBroadcastToWorld(playerName, message);
    return List.of(notice, world);
  }

  static List<Packet> buildRareDropPackets(
      String playerName, String itemName, long itemSerial, long gold) {
    Packet notice = encodeWorldNotice(
        EnhanceRareDropBroadcastGate.NOTICE_TYPE_RARE_DROP,
        playerName, 0, itemName, itemSerial, gold);
    String message = "恭喜 「" + playerName + "」 获得稀有掉落 「" + itemName + "」！";
    Packet world = L019S2cFrameCodec.encodeSystemEventBroadcastToWorld(playerName, message);
    return List.of(notice, world);
  }

  static String sanitizeText(String raw, int maxCodePoints) {
    if (raw == null || raw.isEmpty() || maxCodePoints <= 0) {
      return "";
    }
    String stripped = stripAndTruncate(raw, maxCodePoints);
    if (stripped.isEmpty() || BroadcastTextSanitizer.isReservedSenderTitle(stripped)) {
      return "";
    }
    try {
      return BroadcastTextSanitizer.sanitizePlayerBody(stripped, maxCodePoints);
    } catch (IllegalArgumentException rejected) {
      return "";
    }
  }

  static String sanitizePlayerName(String rawName, int characterId) {
    return BroadcastTextSanitizer.sanitizeSenderName(rawName, characterId);
  }

  static String resolvePlayerName(GameContext ctx, int characterId) {
    CharacterDao characters = ctx.characters();
    if (characters != null) {
      CharacterDao.Character role = characters.findById(characterId);
      if (role != null && !isBlank(role.name())) {
        return role.name();
      }
    }
    return "Player#" + characterId;
  }

  static ItemMetadata resolveCommittedItem(
      Database db, int characterId, long itemSerial, List<FeatureDb.InvRow> inv) {
    if (db == null || itemSerial <= 0L) {
      return null;
    }
    String fallbackItemId = findItemIdInInventory(inv, itemSerial);
    try (Connection conn = db.open()) {
      String gradeExpr = EnhanceService.gradeColumnExpr(conn);
      boolean hasNameCn = TradeModels.columnExists(conn, "ItemInfo", "Name_cn");
      String nameExpr = hasNameCn ? "COALESCE(NULLIF(i.Name_cn,''),v.item_id)" : "v.item_id";
      String sql = "SELECT v.item_id, " + nameExpr + ", " + gradeExpr
          + " FROM character_inventory v"
          + " LEFT JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
          + " WHERE v.id=? AND v.character_id=? LIMIT 1";
      return queryItemMetadata(conn, sql, itemSerial, characterId, fallbackItemId);
    } catch (SQLException ex) {
      log.warn("[L019] Failed to resolve item grade fail-closed: char={} serial={}",
          characterId, itemSerial, ex);
      return null;
    }
  }

  private static ItemMetadata queryItemMetadata(
      Connection conn, String sql, long itemSerial, int characterId, String fallbackItemId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String itemId = rs.getString(1);
        String itemName = rs.getString(2);
        String grade = rs.getString(3);
        String resolvedId = isBlank(itemId) ? fallbackItemId : itemId;
        String resolvedName = isBlank(itemName) ? resolvedId : itemName;
        return new ItemMetadata(resolvedId, resolvedName, grade == null ? "LOW" : grade);
      }
    }
  }

  private static String findItemIdInInventory(List<FeatureDb.InvRow> inv, long itemSerial) {
    if (inv == null) {
      return "";
    }
    for (FeatureDb.InvRow row : inv) {
      if (row != null && row.id() == itemSerial) {
        return row.itemId() == null ? "" : row.itemId();
      }
    }
    return "";
  }

  private static String stripAndTruncate(String raw, int maxCodePoints) {
    StringBuilder out = new StringBuilder(raw.length());
    int kept = 0;
    for (int i = 0; i < raw.length() && kept < maxCodePoints; ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (!BroadcastTextSanitizer.isDisallowedCodePoint(cp)) {
        out.appendCodePoint(cp);
        kept++;
      }
    }
    return out.toString().strip();
  }

  static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
