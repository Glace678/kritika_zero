// 【模块职责】处理购物车、会员购买与容量业务。
// 【上游入口与下游输出】商店分派传来会话和商品，返回购买结果与余额。
// 【线程模型与不变量】沿用已有购买提交边界，回执须与落盘状态一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对单次扣款、库存与正常失败，不更改定价。
// Cart handling, membership purchases and capacity. Owned by the same FeatureHandler session
// lifecycle.
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FeatureShopPurchases {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureService service;
  private final FeatureHandler handler;
  private final FeatureCatalogRequests catalog;

  FeatureShopPurchases(
      GameContext ctx,
      FeatureDb db,
      FeatureService service,
      FeatureHandler handler,
      FeatureCatalogRequests catalog) {
    this.ctx = ctx;
    this.db = db;
    this.service = service;
    this.handler = handler;
    this.catalog = catalog;
  }

  private void onSoloPurchase(
      Session clientSession, long accountId, long characterId, byte[] currentBody) {
    try {
      var rd = new org.jfzr.protocol.PacketReader(currentBody);
      long oid = rd.u32();
      String target = org.jfzr.protocol.QuestCodec.readString(rd);
      int type = (int) rd.u32();
      long coupon = rd.u64();
      long desired = rd.u32();
      var product = this.db.productByOid(oid);
      var role = this.ctx.characters().findById(characterId);
      if ((rd.remaining() != 0 && rd.remaining() != 3)
          || product == null
          || role == null
          || !target.isEmpty() && !target.equals(role.name())
          || coupon != 0
          || type != product.productType()
          || desired != product.price()) {
        this.sendPurchaseResult(clientSession, 1, type, false);
        return;
      }
      var result = this.service.purchase(accountId, characterId, product.productId());
      this.sendPurchaseResult(clientSession, result.ok() ? 0 : 1, type, false);
      if (result.ok()) {
        catalog.onRequestCashInfo(clientSession);
      }
      return;
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      this.sendPurchaseResult(clientSession, 1, 0, false);
      return;
    }
  }

  void onPurchase(Session clientSession, Packet packet) {
    long accountId = handler.resolveAccountId(clientSession);
    long characterId = (long) clientSession.characterId();
    byte[] currentBody = packet.body();
    log.info(
        "[shop] 0xC30D \u8d2d\u4e70\u8bf7\u6c42 {}B hex={} strings={}",
        new Object[] {
          packet.bodyLength(),
          Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), 128)),
          printable(currentBody)
        });
    if (this.db.soloEnabled()) {
      this.onSoloPurchase(clientSession, accountId, characterId, currentBody);
      return;
    }
    FeatureDb.Product currentProduct = null;
    if (currentBody.length >= 4) {
      long identifier =
          (long) currentBody[0] & 255L
              | ((long) currentBody[1] & 255L) << 8
              | ((long) currentBody[2] & 255L) << 16
              | ((long) currentBody[3] & 255L) << 24;
      currentProduct = this.db.productByOid(identifier);
      log.info(
          "[shop] 0xC30D OidProduct={} \u21d2 \u5546\u54c1={}",
          identifier,
          currentProduct == null ? "(\u672a\u547d\u4e2d)" : currentProduct.productId());
    }

    String text =
        currentProduct != null
            ? currentProduct.productId()
            : findProductId(currentBody, this.db.productIds());
    if (text == null) {
      text = this.matchMembership(currentBody);
    }

    if (text == null) {
      log.warn(
          "[shop] 0xC30D"
              + " \u672a\u5339\u914d\u5230\u5546\u54c1/\u4f1a\u5458\u6807\u8bc6\uff08{}B\uff09",
          packet.bodyLength());
      this.sendPurchaseResult(clientSession, 1, 0, false);
    } else {
      FeatureService.Result currentResult = this.service.purchase(accountId, characterId, text);
      log.info(
          "[shop] 0xC30D \u8d2d\u4e70 product={} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
          new Object[] {
            text, currentResult.ok(), currentResult.message(), currentResult.cashAfter()
          });
      this.sendPurchaseResult(clientSession, currentResult.ok() ? 0 : 1, 0, false);
      if (currentResult.ok()) {
        catalog.onRequestCashInfo(clientSession);
        FeatureDb.Product localProduct = this.db.product(text);
        if (localProduct != null && "MEMBERSHIP".equalsIgnoreCase(localProduct.category())) {
          handler.pushMembership(clientSession);
        }
      }
    }
  }

  void onExpandInventory(Session clientSession, Packet packet) {
    if (clientSession.characterId() > 0 && packet.bodyLength() == 3) {
      InventoryCapacityDao.Purchase currentPurchase;
      try {
        currentPurchase =
            new InventoryCapacityDao(this.ctx.database())
                .purchase(
                    (long) clientSession.characterId(),
                    handler.resolveAccountId(clientSession),
                    UUID.randomUUID().toString());
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[inventory-expand] purchase failed char={}: {}",
            clientSession.characterId(),
            runtimeException.getMessage());
        this.sendPurchaseResult(clientSession, 9, 0, false);
        return;
      }

      String currentCode = currentPurchase.code();

      byte flag =
          switch (currentCode) {
            case "OK" -> 0;
            case "MAXIMUM" -> 5;
            case "NO_CASH" -> 7;
            default -> 9;
          };
      if (currentPurchase.ok()) {
        InventoryCapacitySync.publish(this.ctx, clientSession);
        catalog.onRequestCashInfo(clientSession);
      }

      this.sendPurchaseResult(clientSession, flag, currentPurchase.productType(), false);
      log.info(
          "[inventory-expand] char={} code={} slots={} cash={}",
          new Object[] {
            clientSession.characterId(),
            currentPurchase.code(),
            currentPurchase.state().slots(),
            currentPurchase.cash()
          });
    } else {
      this.sendPurchaseResult(clientSession, 9, 0, false);
    }
  }

  private void sendPurchaseResult(
      Session clientSession,
      int sendPurchaseResultIndex,
      int inputSendPurchaseResultIndex,
      boolean enabled) {
    try {
      byte[] purchaseResult =
          FeaturePackets.purchaseResult(
              sendPurchaseResultIndex, inputSendPurchaseResultIndex, enabled, 0L);
      this.ctx.sendPacket(clientSession, new Packet(1425, purchaseResult));
      log.info(
          "[shop] \u26050x0591 \u8d2d\u4e70\u7ed3\u679c\u5df2\u56de\uff1aResult={} ProductType={}"
              + " IsPresent={}\uff08{}B\uff09",
          new Object[] {
            sendPurchaseResultIndex, inputSendPurchaseResultIndex, enabled, purchaseResult.length
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[shop] 0x0591 \u56de\u5305\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private String matchMembership(byte[] payload) {
    String text = new String(payload, StandardCharsets.ISO_8859_1);
    String currentText = new String(payload, StandardCharsets.UTF_16LE);
    boolean enabled = false;

    for (String localText :
        new String[] {"MemberShip", "Membership", "MEMBERSHIP", "Cash_Contract_Membership"}) {
      if (text.contains(localText) || currentText.contains(localText)) {
        enabled = true;
        break;
      }
    }

    if (!enabled) {
      return null;
    } else {
      String text2 = "JFZR_Membership_30D";
      if (text.contains("180") || currentText.contains("180")) {
        text2 = "JFZR_Membership_180D";
      }

      if (text.contains("365") || currentText.contains("365")) {
        text2 = "JFZR_Membership_365D";
      }

      return text2;
    }
  }

  static String printable(byte[] payload) {
    StringBuilder textBuilder = new StringBuilder();
    StringBuilder currentTextBuilder = new StringBuilder();

    for (byte flag : payload) {
      int number = flag & 255;
      if (number >= 32 && number < 127) {
        currentTextBuilder.append((char) number);
      } else {
        if (currentTextBuilder.length() >= 4) {
          textBuilder.append((CharSequence) currentTextBuilder).append('|');
        }

        currentTextBuilder.setLength(0);
      }
    }

    if (currentTextBuilder.length() >= 4) {
      textBuilder.append((CharSequence) currentTextBuilder);
    }

    String index = new String(payload, StandardCharsets.UTF_16LE);
    StringBuilder localTextBuilder = new StringBuilder();

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      char character = index.charAt(currentIndex);
      if (character >= ' ' && character < 127) {
        localTextBuilder.append(character);
      } else {
        localTextBuilder.append(' ');
      }
    }

    String[] split = localTextBuilder.toString().split(" +");

    for (String text : split) {
      if (text.length() >= 5) {
        textBuilder.append("U16:").append(text).append('|');
      }
    }

    return textBuilder.toString();
  }

  void onMembershipPurchase(Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    int number = currentBody.length > 0 ? (currentBody[0] & 255) - 87 : 0;
    String[] parts =
        new String[] {"JFZR_Membership_30D", "JFZR_Membership_180D", "JFZR_Membership_365D"};
    if (number < 0 || number > 2) {
      number = 0;
    }

    String text = parts[number];
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70\u8bf7\u6c42 tier={} pid={} body={}",
        new Object[] {number, text, Hex.toHex(currentBody, 0, Math.min(currentBody.length, 32))});
    long accountId = handler.resolveAccountId(clientSession);
    FeatureService.Result currentResult =
        this.service.purchase(accountId, (long) clientSession.characterId(), text);
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70 {} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
        new Object[] {
          text, currentResult.ok(), currentResult.message(), currentResult.cashAfter()
        });
    if (currentResult.ok()) {
      catalog.onRequestCashInfo(clientSession);
      if (clientSession.playerSerial() != 0) {
        handler.pushMembership(clientSession);
      } else {
        handler.pushMembershipAccount(clientSession);
      }
    }
  }

  static String findProductId(byte[] payload, List<String> entries) {
    if (payload != null && payload.length != 0) {
      String text = new String(payload, StandardCharsets.ISO_8859_1);
      String currentText = new String(payload, StandardCharsets.UTF_16LE);
      String localText = null;

      for (String text2 : entries) {
        if (text2 != null
            && text2.length() >= 4
            && (text.contains(text2) || currentText.contains(text2))
            && (localText == null || text2.length() > localText.length())) {
          localText = text2;
        }
      }

      return localText;
    } else {
      return null;
    }
  }
}
