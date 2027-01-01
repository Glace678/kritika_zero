// 【模块职责】解析邮件列表、内容和附件相关操作并发送回执。
// 【上游入口与下游输出】路由转给 MailService；列表发 0x95D3，内容发 0xCB66，物品字段查 ItemInfo。
// 【线程模型与不变量】按会话角色读取或领取；历史内容字段与附件提交分开。
// 【安全修改指南（供人类与轻量 AI 阅读）】改邮件包先核对空箱、读取与附件重复领取的差异。

package org.jfzr.economy;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.redteam.guards.L074_SocialEnforcementGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Handles mailbox listing, reading, cross-player sending (with gold/dia/quartz/item escrow),
 * and authoritative attachment claims in both SOLO and multi-player modes.
 */
public final class MailSync {
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));
  private static final long UNIX =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1970, 1, 1, 0, 0));
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (op != 0xF150 && op != 0x9CCC && op != 0x59D4) {
      return false;
    }
    if (op == 0x59D4) {
      handleSend(ctx, clientSession, packet);
      return true;
    }
    boolean listing = op == 0xF150;
    int expected = listing ? 0 : 8;
    int owner;
    byte[] payload;
    try {
      owner = resolveOwner(ctx, clientSession, false);
      payload = NativeRequestEnvelope.payload(packet, expected, expected);
    } catch (IllegalArgumentException denied) {
      return true;
    }
    dispatchReadOrList(ctx, clientSession, owner, listing, payload);
    return true;
  }

  private static void dispatchReadOrList(
      GameContext ctx, Session clientSession, int owner, boolean listing, byte[] payload) {
    try {
      var service = new MailService(ctx.database());
      if (listing) {
        ctx.sendPacket(clientSession, new Packet(0x95D3, headersDetailed(service.listDetailed(owner))));
        return;
      }
      long id = new PacketReader(payload).u64();
      if (id <= 0) {
        return;
      }
      try {
        var mail = service.readDetailed(owner, id);
        ctx.sendPacket(clientSession, new Packet(0xCB66, contentsDetailed(ctx, mail)));
      } catch (IllegalArgumentException notOwned) {
        return;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Mailbox query failed", failure);
    }
  }

  /**
   * Native 0x59D4 -> 0xE628 cross-player mail delivery with gold, dia, quartz and item escrow.
   */
  private static void handleSend(GameContext ctx, Session clientSession, Packet packet) {
    try {
      int senderId = resolveOwner(ctx, clientSession, true);
      var req = Phase8EconomyCodec.readMailSend(packet);
      if (req.receiverId() == null || req.receiverId().isBlank()
          || req.title() == null || req.title().isBlank()
          || req.gold() < 0 || req.gold() > Integer.MAX_VALUE
          || req.dia() < 0 || req.dia() > Integer.MAX_VALUE
          || req.quartz() < 0 || req.quartz() > Integer.MAX_VALUE) {
        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
        return;
      }
      long receiverCharId = resolveActiveCharacterIdByName(ctx.database(), req.receiverId().trim());
      if (!L074_SocialEnforcementGuard.checkCanInteract(ctx.database(), senderId, receiverCharId)
          .isAllowed()) {
        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
        return;
      }
      var items = new ArrayList<MailService.AttachmentSpecByName>(req.items().size());
      for (var entry : req.items()) {
        items.add(new MailService.AttachmentSpecByName(
            entry.inventoryTab(), entry.itemSlotIndex(), entry.count()));
      }
      String content = req.message() == null ? "" : req.message();
      var sent = new MailService(ctx.database()).sendMailByTabName(
          senderId, req.receiverId().trim(), req.title().trim(), content,
          req.gold(), req.dia(), req.quartz(), items);
      if (sameSession(clientSession, senderId)) {
        if (req.gold() > 0) {
          org.jfzr.feature.GoldSender.send(ctx, clientSession, sent.goldAfter());
        }
        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(0));
      }
    } catch (IllegalArgumentException bad) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
    } catch (Exception failure) {
      throw new IllegalStateException("Mail send failed", failure);
    }
  }

  private static long resolveActiveCharacterIdByName(Database db, String name) {
    if (db == null || name == null || name.isBlank()) {
      return 0L;
    }
    String sql =
        "SELECT id FROM game_character WHERE name=? "
            + "AND (delete_at IS NULL OR trim(delete_at)='') ORDER BY id DESC LIMIT 1";
    try (var conn = db.open();
        var ps = conn.prepareStatement(sql)) {
      ps.setString(1, name);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    } catch (Exception ex) {
      return 0L;
    }
  }

  public static byte[] headers(List<MailService.Message> rows) {
    var details = new ArrayList<MailService.MailDetail>(rows.size());
    for (var msg : rows) {
      details.add(new MailService.MailDetail(msg, 0L, "冒险者协会", 0L, 0L, "SYSTEM", List.of()));
    }
    return headersDetailed(details);
  }

  public static byte[] headersDetailed(List<MailService.MailDetail> rows) {
    var packetWriter = new PacketWriter().u32(0).fieldTag("List").u16(14652).u32(rows.size());
    int index = 0;
    for (var detail : rows) {
      var msg = detail.message();
      String itemPreview = msg.claimed() ? "" : msg.item();
      if (!msg.claimed() && itemPreview.isEmpty() && !detail.attachments().isEmpty()) {
        itemPreview = detail.attachments().getFirst().itemId();
      }
      packetWriter
          .fieldTag("item_" + index++)
          .fieldTag("Apple::MailHeader")
          .u64(msg.id())
          .bytes(RoleListBuilder.wstr(msg.title()))
          .bytes(RoleListBuilder.wstr(detail.senderName()))
          .u8(msg.read() ? 1 : 0)
          .u64(msg.claimed() ? 0 : msg.gold())
          .u64(msg.claimed() ? 0 : detail.dia())
          .u64(msg.claimed() ? 0 : detail.quartz())
          .bytes(RoleListBuilder.wstr(itemPreview))
          .u8(msg.claimed() ? 1 : 0)
          .bytes(RoleListBuilder.wstr(detail.mailKind()))
          .fieldTag("ExpireDate")
          .u16(30425)
          .u64(NEVER)
          .u8(0)
          .bytes(RoleListBuilder.wstr(""));
    }
    return packetWriter.toByteArray();
  }

  private static void writeAttachmentPreview(
      GameContext ctx, MailService.Message inputMessage, PacketWriter packetWriter)
      throws java.sql.SQLException {
    // The preview describes the attached grant, not a pre-existing bag instance.
    try (var connection = ctx.database().open();
        var findItemInfo =
            connection.prepareStatement(
                "SELECT Grade,BindType FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, inputMessage.item());
      try (var currentRows = findItemInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new java.sql.SQLException("Unknown local mailbox attachment definition");
        }

        var item =
            NativeItemCodec.basic(
                ItemHash.of(inputMessage.item()),
                0,
                inputMessage.count(),
                currentRows.getString(1),
                0,
                0,
                Map.of(),
                NO_LOCK,
                NEVER);
        String bind = currentRows.getString(2);
        if (bind != null && !bind.isBlank()) {
          item.put("BindType", bind);
          if (bind.equals("BIND_ON_PICKUP")) {
            item.put("IsTradable", 0L);
          }
        }
        packetWriter.fieldTag("item_0").bytes(NativeItemCodec.encode(item));
      }
    }
  }

  private static void writeEscrowedPreview(
      GameContext ctx, MailService.AttachmentItem att, int index, PacketWriter packetWriter)
      throws java.sql.SQLException {
    String bind = "";
    try (var connection = ctx.database().open();
        var stmt = connection.prepareStatement("SELECT BindType FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      stmt.setString(1, att.itemId());
      try (var rows = stmt.executeQuery()) {
        if (rows.next() && rows.getString(1) != null) {
          bind = rows.getString(1);
        }
      }
    }
    var item = NativeItemCodec.basic(
        ItemHash.of(att.itemId()), att.itemUid(), att.stackCount(), att.grade(),
        att.enhanceLevel(), 0, Map.of(), NO_LOCK, NEVER);
    if (!bind.isBlank()) {
      item.put("BindType", bind);
      if ("BIND_ON_PICKUP".equalsIgnoreCase(bind)) {
        item.put("IsTradable", 0L);
      }
    }
    packetWriter.fieldTag("item_" + index).bytes(NativeItemCodec.encode(item));
  }

  private static byte[] contentsDetailed(GameContext ctx, MailService.MailDetail detail)
      throws java.sql.SQLException {
    var msg = detail.message();
    var packetWriter =
        new PacketWriter()
            .u32(0)
            .fieldTag("Contents")
            .fieldTag("Apple::MailContents")
            .u64(msg.id())
            .u64(detail.senderId())
            .u32(0)
            .bytes(RoleListBuilder.wstr(msg.content()))
            .u64(msg.claimed() ? 0 : msg.gold())
            .u64(msg.claimed() ? 0 : detail.dia())
            .u64(msg.claimed() ? 0 : detail.quartz());
    boolean hasEscrow = !msg.claimed() && !detail.attachments().isEmpty();
    boolean hasLegacy = !msg.claimed() && !hasEscrow && msg.count() > 0;
    int itemCount = 0;
    if (hasEscrow) {
      itemCount = detail.attachments().size();
    } else if (hasLegacy) {
      itemCount = 1;
    }
    packetWriter.fieldTag("Items").u16(14652).u32(itemCount);
    if (hasEscrow) {
      int idx = 0;
      for (var att : detail.attachments()) {
        writeEscrowedPreview(ctx, att, idx++, packetWriter);
      }
    } else if (hasLegacy) {
      writeAttachmentPreview(ctx, msg, packetWriter);
    }
    return packetWriter
        .fieldTag("SendDate")
        .u16(30425)
        .u64(Math.addExact(UNIX, Math.multiplyExact(msg.sentAt(), 1000000L)))
        .toByteArray();
  }

  /**
   * Once a verified control selected this specific letter, publish authoritative grants and gold.
   */
  public static MailService.Claim claimOwned(GameContext ctx, Session clientSession, long id)
      throws Exception {
    int owner = resolveOwner(ctx, clientSession, false);
    var result = new MailService(ctx.database()).claim(owner, id);
    if (sameSession(clientSession, owner)) {
      EconomySession.grants(ctx, clientSession, result.grants());
      org.jfzr.feature.GoldSender.send(ctx, clientSession, result.wallet());
    }
    return result;
  }

  private static int resolveOwner(GameContext ctx, Session session, boolean town) {
    if (session == null || session.stage() != Stage.GAME || session.channel() == null
        || !session.channel().isActive() || session.characterId() <= 0
        || session.account() == null || session.account().isBlank()
        || (town && (!session.villageEntry() || session.combatPlayerHp() <= 0))) {
      throw new IllegalArgumentException("An authenticated character is required");
    }
    var selected = ctx.characters().findById(session.characterId());
    var owner = selected == null ? null : ctx.characters().findByLoginAndName(session.account(), selected.name());
    if (owner == null || owner.id() != session.characterId()) {
      throw new IllegalArgumentException("No selected character");
    }
    return session.characterId();
  }

  private static boolean sameSession(Session session, int owner) {
    return session != null && session.channel() != null && session.channel().isActive()
        && session.characterId() == owner;
  }

  private MailSync() {}
}
