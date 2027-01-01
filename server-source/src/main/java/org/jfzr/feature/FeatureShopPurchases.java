// 【模块职责】处理购物车、会员购买与容量业务。
// 【上游入口与下游输出】商店分派传来会话和商品，返回购买结果与余额。
// 【线程模型与不变量】沿用已有购买提交边界，回执须与落盘状态一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对单次扣款、库存与正常失败，不更改定价。
// Cart handling, membership purchases and capacity. Owned by the same FeatureHandler session
// lifecycle.
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FeatureShopPurchases {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  static final long EXPAND_REPLAY_WINDOW_MS = CashPointJournal.DEFAULT_REPLAY_WINDOW_MS;
  static final int MAX_PRINTABLE_BYTES = 128;
  static final int MAX_PURCHASE_BODY_BYTES = 1049;
  private static final String EXPAND_SLOT_FINGERPRINT = "expand-slot";

  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureService service;
  private final FeatureHandler handler;
  private final FeatureCatalogRequests catalog;
  private final CashPointJournal.ReplayKeyWindow replayWindow;

  FeatureShopPurchases(
      GameContext ctx,
      FeatureDb db,
      FeatureService service,
      FeatureHandler handler,
      FeatureCatalogRequests catalog) {
    this(ctx, db, service, handler, catalog, System::currentTimeMillis);
  }

  FeatureShopPurchases(
      GameContext ctx,
      FeatureDb db,
      FeatureService service,
      FeatureHandler handler,
      FeatureCatalogRequests catalog,
      LongSupplier clockMs) {
    this.ctx = ctx;
    this.db = db;
    this.service = service;
    this.handler = handler;
    this.catalog = catalog;
    this.replayWindow = new CashPointJournal.ReplayKeyWindow(EXPAND_REPLAY_WINDOW_MS, clockMs);
  }

  private record ValidatedPurchase(
      long oid,
      String target,
      FeatureDb.Product product,
      int type,
      int effectivePrice,
      boolean ok) {}

  private static boolean hasValidTrailingBytes(org.jfzr.protocol.PacketReader rd) {
    int remaining = rd.remaining();
    if (remaining == 0) {
      return true;
    }
    if (remaining != 3) {
      return false;
    }
    return rd.u8() == 0 && rd.u8() == 0 && rd.u8() == 0;
  }

  private ValidatedPurchase parseAndValidatePurchase(long characterId, byte[] currentBody) {
    if (currentBody == null || currentBody.length > MAX_PURCHASE_BODY_BYTES) {
      int len = currentBody == null ? 0 : currentBody.length;
      throw new IllegalArgumentException("0xC30D body exceeds max length: " + len);
    }
    var rd = new org.jfzr.protocol.PacketReader(currentBody);
    long oid = rd.u32();
    String target = org.jfzr.protocol.QuestCodec.readString(rd);
    int type = (int) rd.u32();
    long coupon = rd.u64();
    long desired = rd.u32();
    boolean trailingOk = hasValidTrailingBytes(rd);
    var product = this.db.productByOid(oid);
    var role = this.ctx.characters().findById(characterId);
    int effectivePrice =
        product == null
            ? 0
            : CashShopCatalogPolicy.effectivePrice(product.price(), product.discountPrice());
    boolean valid =
        trailingOk
            && product != null
            && role != null
            && (target.isEmpty() || target.equals(role.name()))
            && coupon == 0
            && type == product.productType()
            && effectivePrice >= 1
            && desired == effectivePrice;
    return new ValidatedPurchase(oid, target, product, type, effectivePrice, valid);
  }

  void onPurchase(Session clientSession, Packet packet) {
    long accountId = handler.resolveAccountId(clientSession);
    long characterId = (long) clientSession.characterId();
    byte[] currentBody = packet.body();
    ValidatedPurchase validated;
    try {
      validated = this.parseAndValidatePurchase(characterId, currentBody);
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      log.warn(
          "[shop] 0xC30D \u5305\u4f53\u89e3\u6790\u5931\u8d25\uff08{}B hex={}\uff09: {}",
          packet.bodyLength(),
          Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), MAX_PRINTABLE_BYTES)),
          ex.getMessage());
      this.sendPurchaseResult(clientSession, 1, 0, false);
      return;
    }
    if (!validated.ok()) {
      log.warn(
          "[shop] 0xC30D \u6821\u9a8c\u5931\u8d25\uff08{}B type={} hex={}\uff09",
          packet.bodyLength(),
          validated.type(),
          Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), MAX_PRINTABLE_BYTES)));
      this.sendPurchaseResult(clientSession, 1, validated.type(), false);
      return;
    }
    log.info(
        "[shop] 0xC30D \u8d2d\u4e70\u8bf7\u6c42 {}B hex={} strings={}",
        packet.bodyLength(),
        Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), MAX_PRINTABLE_BYTES)),
        printable(currentBody));
    String text = validated.product().productId();
    String requestKey =
        resolveCanonicalRequestKey("shop-c30d", clientSession, purchaseFingerprint(validated));
    FeatureService.Result currentResult =
        purchaseWithRequestKey(accountId, characterId, text, 0xC30D, requestKey);
    log.info(
        "[shop] 0xC30D \u8d2d\u4e70 product={} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
        text, currentResult.ok(), currentResult.message(), currentResult.cashAfter());
    this.sendPurchaseResult(clientSession, currentResult.ok() ? 0 : 1, validated.type(), false);
    if (!currentResult.ok()) {
      return;
    }
    catalog.onRequestCashInfo(clientSession);
    if ("MEMBERSHIP".equalsIgnoreCase(validated.product().category())) {
      pushMembershipState(clientSession);
    }
  }

  private static String purchaseFingerprint(ValidatedPurchase validated) {
    return validated.oid()
        + ":"
        + validated.product().productId()
        + ":"
        + validated.type()
        + ":"
        + validated.effectivePrice()
        + ":"
        + validated.target();
  }

  private void pushMembershipState(Session clientSession) {
    if (clientSession.playerSerial() != 0) {
      handler.pushMembership(clientSession);
    } else {
      handler.pushMembershipAccount(clientSession);
    }
  }

  String resolveExpandRequestKey(Session clientSession, byte[] body) {
    return resolveCanonicalRequestKey("expand", clientSession, EXPAND_SLOT_FINGERPRINT);
  }

  String resolveCanonicalRequestKey(
      String prefix, Session clientSession, String canonicalFingerprint) {
    long characterId = clientSession.characterId();
    String sessionId = clientSession.id() == null ? "" : clientSession.id();
    return this.replayWindow.resolve(
        prefix, Long.toString(characterId), sessionId, canonicalFingerprint);
  }

  private FeatureService.Result purchaseWithRequestKey(
      long accountId, long characterId, String productId, int opcode, String requestKey) {
    if (!FeatureConfig.SHOP_ENABLED) {
      return new FeatureService.Result(false, "DISABLED", "商城未启用", 0);
    }
    try {
      if (this.db.soloEnabled()) {
        var product = this.db.product(productId);
        if (product != null && !"MEMBERSHIP".equalsIgnoreCase(product.category())) {
          return CashShopStore.soloPurchase(this.db, accountId, characterId, productId, requestKey);
        }
      }
      return FeatureLedger.purchase(this.db, accountId, characterId, productId, opcode, requestKey);
    } catch (BusinessRejectionException rejected) {
      log.warn("[shop] 0x{} 幂等拦截 product={}: {}", Integer.toHexString(opcode), productId, rejected.getMessage());
      return new FeatureService.Result(false, "DUPLICATE", rejected.getMessage(), this.db.cashPoint(accountId));
    }
  }

  void onExpandInventory(Session clientSession, Packet packet) {
    if (clientSession.characterId() <= 0 || packet.bodyLength() != 3) {
      this.sendPurchaseResult(clientSession, 9, 0, false);
      return;
    }
    long characterId = clientSession.characterId();
    long accountId = handler.resolveAccountId(clientSession);
    String requestKey = resolveExpandRequestKey(clientSession, packet.body());
    InventoryCapacityDao.Purchase currentPurchase;
    try {
      if (!isExpandVipAllowed(characterId, accountId, requestKey)) {
        log.info(
            "[inventory-expand] vip guard rejected char={} account={}",
            characterId,
            accountId);
        this.sendPurchaseResult(clientSession, 9, 0, false);
        return;
      }
      currentPurchase =
          new InventoryCapacityDao(this.ctx.database())
              .purchase(characterId, accountId, requestKey);
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[inventory-expand] purchase failed char={}: {}",
          characterId,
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
          characterId,
          currentPurchase.code(),
          currentPurchase.state().slots(),
          currentPurchase.cash()
        });
  }

  private boolean isExpandVipAllowed(long characterId, long accountId, String requestKey) {
    try (Connection connection = this.ctx.database().open()) {
      if (hasRecordedExpandRequest(connection, characterId, requestKey)) {
        return true;
      }
      if (!hasDirectProductColumn(connection, "is_buyable_vip")) {
        return true;
      }
      InventoryCapacityDao.State state = InventoryCapacityDao.state(connection, characterId);
      if (nextExpandBuyableVip(connection, state.wireLevel()) == 0) {
        return true;
      }
      return CashShopCatalogPolicy.hasActiveVip(connection, accountId, DailyGrants.now());
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory expansion VIP pre-check failed", failure);
    }
  }

  private static boolean hasRecordedExpandRequest(
      Connection connection, long characterId, String requestKey) throws SQLException {
    String sql =
        "SELECT 1 FROM inventory_expansion_request WHERE character_id=? AND request_key=?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setString(2, requestKey);
      try (var rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasDirectProductColumn(Connection connection, String columnName)
      throws SQLException {
    try (var statement = connection.prepareStatement("PRAGMA table_info(direct_purchase_product)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static int nextExpandBuyableVip(Connection connection, int wireLevel)
      throws SQLException {
    String sql =
        "SELECT COALESCE(p.is_buyable_vip, 0)"
            + " FROM inventory_expansion_product e"
            + " LEFT JOIN direct_purchase_product p ON p.oid_product = e.oid_product"
            + " WHERE e.expand_level > ? ORDER BY e.expand_level LIMIT 1";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setInt(1, wireLevel);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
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

  static String printable(byte[] payload) {
    if (payload == null || payload.length == 0) {
      return "";
    }
    int limit = Math.min(payload.length, MAX_PRINTABLE_BYTES);
    StringBuilder textBuilder = new StringBuilder();
    StringBuilder currentTextBuilder = new StringBuilder();
    for (int i = 0; i < limit; i++) {
      int number = payload[i] & 0xFF;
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

    currentTextBuilder.setLength(0);
    for (int i = 0; i + 1 < limit; i += 2) {
      int ch = (payload[i] & 0xFF) | ((payload[i + 1] & 0xFF) << 8);
      if (ch > ' ' && ch < 127) {
        currentTextBuilder.append((char) ch);
      } else {
        if (currentTextBuilder.length() >= 5) {
          textBuilder.append("U16:").append((CharSequence) currentTextBuilder).append('|');
        }
        currentTextBuilder.setLength(0);
      }
    }
    if (currentTextBuilder.length() >= 5) {
      textBuilder.append("U16:").append((CharSequence) currentTextBuilder).append('|');
    }
    return textBuilder.toString();
  }

  void onMembershipPurchase(Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    if (currentBody == null || currentBody.length != 1) {
      int len = currentBody == null ? 0 : currentBody.length;
      log.warn("[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70\u5305\u4f53\u957f\u5ea6\u975e\u6cd5\uff08{}B\uff09\uff0c\u5df2\u62d2\u7edd", len);
      this.sendPurchaseResult(clientSession, 1, 0, false);
      return;
    }
    int number = (currentBody[0] & 255) - 87;
    String[] parts =
        new String[] {"JFZR_Membership_30D", "JFZR_Membership_180D", "JFZR_Membership_365D"};
    if (number < 0 || number > 2) {
      log.warn(
          "[shop] 0x16C3 \u975e\u6cd5\u4f1a\u5458\u6863\u4f4d\u5b57\u8282 raw={} body={}\uff0c\u5df2\u62d2\u7edd",
          currentBody[0] & 255,
          Hex.toHex(currentBody, 0, Math.min(currentBody.length, 32)));
      this.sendPurchaseResult(clientSession, 1, 0, false);
      return;
    }

    String text = parts[number];
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70\u8bf7\u6c42 tier={} pid={} body={}",
        number, text, Hex.toHex(currentBody, 0, Math.min(currentBody.length, 32)));
    long accountId = handler.resolveAccountId(clientSession);
    String requestKey =
        resolveCanonicalRequestKey("shop-16c3", clientSession, number + ":" + text);
    FeatureService.Result currentResult =
        purchaseWithRequestKey(
            accountId, (long) clientSession.characterId(), text, 0x16C3, requestKey);
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70 {} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
        new Object[] {
          text, currentResult.ok(), currentResult.message(), currentResult.cashAfter()
        });
    if (currentResult.ok()) {
      catalog.onRequestCashInfo(clientSession);
      pushMembershipState(clientSession);
    } else {
      this.sendPurchaseResult(clientSession, 1, 0, false);
    }
  }
}
