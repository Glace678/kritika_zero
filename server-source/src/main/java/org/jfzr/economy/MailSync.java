// 【模块职责】解析邮件列表、内容和附件相关操作并发送回执。
// 【上游入口与下游输出】路由转给 MailService；列表发 0x95D3，内容发 0xCB66，物品字段查 ItemInfo。
// 【线程模型与不变量】按会话角色读取或领取；历史内容字段与附件提交分开。
// 【安全修改指南（供人类与轻量 AI 阅读）】改邮件包先核对空箱、读取与附件重复领取的差异。

package org.jfzr.economy;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Ordinary list display on an authenticated local character. Do not serialize unverified money/item
 * request variants.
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
    if ((op != 0xF150 && op != 0x9CCC && op != 0x59D4) || !ctx.database().solo().enabled()) {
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
      owner = EconomySession.owner(ctx, clientSession, false);
      payload = NativeRequestEnvelope.payload(packet, expected, expected);
    } catch (IllegalArgumentException denied) {
      return true;
    }
    try {
      var service = new MailService(ctx.database());
      if (listing) {
        ctx.sendPacket(clientSession, new Packet(0x95D3, headers(service.list(owner))));
      } else {
        long id = new PacketReader(payload).u64();
        // Never disclose whether a foreign message ID exists.
        if (id <= 0) {
          return true;
        }

        try {
          var mail = service.read(owner, id);
          ctx.sendPacket(clientSession, new Packet(0xCB66, contents(ctx, mail)));
        } catch (IllegalArgumentException notOwned) {
          return true;
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Local mailbox listing failed", failure);
    }
    return true;
  }

  /**
   * Native 0x59D4 -> 0xE628 local character-to-character mail delivery (text + optional gold
   * transfer).
   */
  private static void handleSend(GameContext ctx, Session clientSession, Packet packet) {
    try {
      int senderId = EconomySession.owner(ctx, clientSession, true);
      var req = Phase8EconomyCodec.readMailSend(packet);
      if (req.receiverId() == null
          || req.receiverId().isBlank()
          || req.title() == null
          || req.title().isBlank()
          || req.gold() < 0
          || req.gold() > Integer.MAX_VALUE
          || req.dia() != 0
          || req.quartz() != 0
          || !req.items().isEmpty()) {
        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
        return;
      }
      long recipientId = -1;
      try (var connection = ctx.database().open();
          var findGameCharacter =
              connection.prepareStatement(
                  "SELECT id FROM game_character WHERE name=? AND delete_at IS NULL LIMIT 1")) {
        findGameCharacter.setString(1, req.receiverId().trim());
        try (var currentRows = findGameCharacter.executeQuery()) {
          if (currentRows.next()) {
            recipientId = currentRows.getLong(1);
          }
        }
      }
      if (recipientId <= 0 || recipientId == senderId) {
        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
        return;
      }
      long walletAfter =
          EconomyTransaction.write(
              ctx.database(),
              inputConnection -> {
                long w =
                    req.gold() > 0
                        ? EconomyTransaction.gold(inputConnection, senderId, -req.gold())
                        : EconomyTransaction.gold(inputConnection, senderId, 0);
                return w;
              });
      String key = "p8-mail:" + senderId + ":" + System.nanoTime();
      new MailService(ctx.database())
          .deliver(
              recipientId,
              key,
              req.title().trim(),
              req.message() == null ? "" : req.message(),
              (int) req.gold(),
              "",
              0);
      if (EconomySession.same(clientSession, senderId)) {
        if (req.gold() > 0) {
          org.jfzr.feature.GoldSender.send(ctx, clientSession, walletAfter);
        }

        ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(0));
      }
    } catch (IllegalArgumentException bad) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.mailSendResult(1));
    } catch (Exception failure) {
      throw new IllegalStateException("Local mail send failed", failure);
    }
  }

  public static byte[] headers(List<MailService.Message> rows) {
    var packetWriter = new PacketWriter().u32(0).fieldTag("List").u16(14652).u32(rows.size());
    int index = 0;
    for (var currentMessage : rows) {
      packetWriter
          .fieldTag("item_" + index++)
          .fieldTag("Apple::MailHeader")
          .u64(currentMessage.id())
          .bytes(RoleListBuilder.wstr(currentMessage.title()))
          .bytes(RoleListBuilder.wstr("冒险者协会"))
          .u8(currentMessage.read() ? 1 : 0)
          .u64(currentMessage.claimed() ? 0 : currentMessage.gold())
          .u64(0)
          .u64(0)
          .bytes(RoleListBuilder.wstr(currentMessage.claimed() ? "" : currentMessage.item()))
          .u8(currentMessage.claimed() ? 1 : 0)
          .bytes(RoleListBuilder.wstr("SYSTEM"))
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

  private static byte[] contents(GameContext ctx, MailService.Message inputMessage)
      throws java.sql.SQLException {
    var packetWriter =
        new PacketWriter()
            .u32(0)
            .fieldTag("Contents")
            .fieldTag("Apple::MailContents")
            .u64(inputMessage.id())
            .u64(0)
            .u32(0)
            .bytes(RoleListBuilder.wstr(inputMessage.content()))
            .u64(inputMessage.claimed() ? 0 : inputMessage.gold())
            .u64(0)
            .u64(0);
    boolean attached = !inputMessage.claimed() && inputMessage.count() > 0;
    packetWriter.fieldTag("Items").u16(14652).u32(attached ? 1 : 0);
    if (attached) {
      writeAttachmentPreview(ctx, inputMessage, packetWriter);
    }
    return packetWriter
        .fieldTag("SendDate")
        .u16(30425)
        .u64(Math.addExact(UNIX, Math.multiplyExact(inputMessage.sentAt(), 1000000L)))
        .toByteArray();
  }

  /**
   * Once a verified local control selected this specific letter, publish authoritative grants and
   * currency.
   */
  public static MailService.Claim claimOwned(GameContext ctx, Session clientSession, long id)
      throws Exception {
    int owner = EconomySession.owner(ctx, clientSession, false);
    var result = new MailService(ctx.database()).claim(owner, id);
    if (EconomySession.same(clientSession, owner)) {
      EconomySession.grants(ctx, clientSession, result.grants());
      org.jfzr.feature.GoldSender.send(ctx, clientSession, result.wallet());
    }
    return result;
  }

  private MailSync() {}
}
