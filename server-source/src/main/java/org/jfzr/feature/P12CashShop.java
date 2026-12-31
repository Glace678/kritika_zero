// 【模块职责】商店页应答、礼包、通行证购买分派。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.redteam.guards.L069_BattlePassGuard;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.feature.P12EconomyService.CHARGED_INFO_ENTRY_TYPE16;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_ACTIVE_POPUP;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_AUTO_POST_REWARD_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BANK_EXPAND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BOOKMARK_FONT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CHARGE_CASH;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_COMBO_PACKAGE_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_DELETE_EXPIRED_EVENT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_DISCOUNT_COUPON_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_SOUL;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_FINALIZE_CHARGE_CASH;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_LIST_CUSTOM_PACKAGE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MULTI_PET;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PLANT_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POINT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_CLOSE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_OPEN;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_PRODUCT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PRODUCT_INFO;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_REALTIME_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_USE_COUPON;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_STEP_UP;
import static org.jfzr.feature.P12EconomyService.POINT_LIST_ENTRY_TYPE16;
import static org.jfzr.feature.P12EconomyService.POINT_REFUND_ENTRY_TYPE16;

final class P12CashShop {
  private static final Logger log = LoggerFactory.getLogger(P12CashShop.class);
  private static final int MAX_CONSTRAINT_BATCH = 256;

  private P12CashShop() {}

  private static final long DAY_MS = 86_400_000L;
  private static final long THIRTY_DAYS_MS = 30L * DAY_MS;
  private static final int S2C_PERIOD_PKG_REWARD_RESULT = 0x7E09;
  private static final DateTimeFormatter VIP_EXPIRE_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final P12EntitlementTransactions.QuotaRule PLAYER_SLOT_QUOTA =
      new P12EntitlementTransactions.QuotaRule("premium_player_slot", 8, false);
  private static final P12EntitlementTransactions.QuotaRule BANK_EXPAND_QUOTA =
      new P12EntitlementTransactions.QuotaRule("bank_expand", 6, false);
  private static final P12EntitlementTransactions.QuotaRule PLANT_SLOT_QUOTA =
      new P12EntitlementTransactions.QuotaRule("plant_premium_slot", 4, false);
  private static final P12EntitlementTransactions.QuotaRule MULTI_PET_QUOTA =
      new P12EntitlementTransactions.QuotaRule("multi_pet_unlock", 1, false);
  private static final P12EntitlementTransactions.QuotaRule AVATAR_QS_QUOTA =
      new P12EntitlementTransactions.QuotaRule("avatar_quickslot_expand", 4, false);
  private static final P12EntitlementTransactions.QuotaRule SOUL_SLOT_QUOTA =
      new P12EntitlementTransactions.QuotaRule("soul_capacity_expand", 8, false);
  private static final P12EntitlementTransactions.QuotaRule PERIOD_PKG_QUOTA =
      new P12EntitlementTransactions.QuotaRule("period_package", 0, true);
  private static final P12EntitlementTransactions.QuotaRule VIP_BOOST_QUOTA =
      new P12EntitlementTransactions.QuotaRule("vip_boost", 0, false);
  private static final P12EntitlementTransactions.QuotaRule INTRUSION_RENEW_QUOTA =
      new P12EntitlementTransactions.QuotaRule("intrusion_shop_renew", 10, false);

  static P12EntitlementTransactions.QuotaRule quotaRuleForOpcode(int opcode) {
    return switch (opcode) {
      case OP_CASHSHOP_ADD_PLAYER_SLOT -> PLAYER_SLOT_QUOTA;
      case OP_CASHSHOP_BANK_EXPAND -> BANK_EXPAND_QUOTA;
      case OP_CASHSHOP_PLANT_SLOT -> PLANT_SLOT_QUOTA;
      case OP_CASHSHOP_MULTI_PET -> MULTI_PET_QUOTA;
      case OP_CASHSHOP_EXPAND_AVATAR_QS -> AVATAR_QS_QUOTA;
      case OP_CASHSHOP_EXPAND_SOUL -> SOUL_SLOT_QUOTA;
      case OP_CASHSHOP_PERIOD_PKG -> PERIOD_PKG_QUOTA;
      case OP_CASHSHOP_VIP_BOOST -> VIP_BOOST_QUOTA;
      case OP_CASHSHOP_RENEW_INTRUSION -> INTRUSION_RENEW_QUOTA;
      default -> null;
    };
  }

  static P12EntitlementTransactions.QuotaRule periodPackageQuotaRule(long oidProduct) {
    return new P12EntitlementTransactions.QuotaRule("period_package:" + oidProduct, 0, true);
  }

  private record BattlePassSeasonWindow(String seasonId, long expiryMillis) {}

  static String entitlementKeyForOpcode(int opcode, long oidProduct) {
    return entitlementKeyForOpcode(opcode, oidProduct, BattlePassRewardService.DEFAULT_SEASON);
  }

  static String entitlementKeyForOpcode(int opcode, long oidProduct, String seasonId) {
    return switch (opcode) {
      case OP_CASHSHOP_ADD_PLAYER_SLOT -> "premium_player_slot";
      case OP_CASHSHOP_EXPAND_AVATAR_QS -> "avatar_quickslot_expand";
      case OP_CASHSHOP_EXPAND_SOUL -> "soul_capacity_expand";
      case OP_CASHSHOP_BUY_CUSTOM ->
          oidProduct > 0L ? "custom_package:" + oidProduct : "custom_package";
      case OP_CASHSHOP_BUY_BATTLE_PASS ->
          BattlePassRewardService.entitlementKey(seasonId, oidProduct);
      case OP_CASHSHOP_PERIOD_PKG -> "period_package:" + oidProduct;
      default -> "entitlement_" + Integer.toHexString(opcode);
    };
  }

  static String entitlementKeyForOpcode(
      java.sql.Connection connection, int opcode, long oidProduct) throws java.sql.SQLException {
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS && connection != null) {
      String activeSeasonId = BattlePassRewardService.resolveActiveSeasonId(connection);
      if (activeSeasonId != null) {
        return BattlePassRewardService.entitlementKey(activeSeasonId, oidProduct);
      }
    }
    return entitlementKeyForOpcode(opcode, oidProduct);
  }

  private static String resolveExpectedAccount(Session clientSession) {
    if (clientSession == null) {
      return null;
    }
    String account = clientSession.account();
    return account == null || account.isBlank() ? null : account;
  }

  private static void markWalletSync(
      Map<String, Object> overrides, P12EntitlementTransactions.EntitlementPurchase purchased) {
    if (overrides == null || purchased == null) {
      return;
    }
    if (purchased.cashCurrency()) {
      overrides.put(P12StockSaveBridge.STOCK_CASH_SYNC_KEY, Boolean.TRUE);
    } else {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  static void handleCashShop(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    String expectedAccount = resolveExpectedAccount(clientSession);
    if (opcode == OP_CASHSHOP_PERIOD_PKG_REWARD) {
      claimPeriodPackageReward(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (handleCashShopEntitlements(
        stateDao, characterId, expectedAccount, opcode, packet, overrides)) {
      return;
    }
    if (opcode == OP_CASHSHOP_BOOKMARK_FONT && packet.bodyLength() >= 5) {
      PacketReader reader = new PacketReader(packet.body());
      int fontHash = (int) reader.u32();
      boolean bookmark = reader.u8() != 0;
      overrides.put("FontHash", fontHash);
      overrides.put("IsBookmark", bookmark);
      stateDao.putPreference(characterId, "damage_font_" + fontHash, Boolean.toString(bookmark));
      return;
    }
    if (opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      P12EntitlementTransactions.EntitlementPurchase purchased =
          P12EntitlementTransactions.renewIntrusionShopAtomic(
              stateDao, characterId, INTRUSION_RENEW_QUOTA, expectedAccount);
      if (purchased == null) {
        overrides.put("Result", 1);
        return;
      }
      overrides.put("Result", 0);
      overrides.put("RenewalCount", purchased.progressedValue());
      markWalletSync(overrides, purchased);
      return;
    }
    if (opcode == OP_CASHSHOP_HOT_LIST
        || opcode == OP_CASHSHOP_MAIN_HOT_LIST
        || opcode == OP_CASHSHOP_REALTIME_HOT_LIST) {
      handleHotList(stateDao, characterId, opcode, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_PRODUCT_INFO) {
      handleProductInfo(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_DISCOUNT_COUPON_LIST) {
      handleDiscountCouponList(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_CANCEL_PURCHASE) {
      handleCancelPurchase(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_DELETE_EXPIRED_EVENT) {
      int deleted =
          CashStorageStacks.deleteExpiredEventProducts(
              stateDao, characterId, System.currentTimeMillis());
      overrides.put("Result", 0);
      overrides.put("_deletedExpiredEventCount", deleted);
      return;
    }
    if (opcode == OP_CASHSHOP_RESET_GACHA_BOARD) {
      handleResetGachaBoard(stateDao, characterId, expectedAccount, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_POINT_REFUND_LIST) {
      handlePointRefundList(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_POINT_LIST) {
      handlePointList(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_CHECK_BUYABLE) {
      handleCheckBuyable(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_CHECK_CONSTRAINT) {
      handleCheckPurchaseConstraint(stateDao, characterId, packet, overrides);
      return;
    }
    if (handleFailClosedExtendedRoutes(opcode, overrides)) {
      return;
    }
    overrides.put("Result", 1);
  }

  private static void handleCheckBuyable(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    long oidProduct = 0L;
    int targetOpcode = 0;
    if (packet.bodyLength() >= 4) {
      PacketReader reader = new PacketReader(packet.body());
      oidProduct = reader.u32();
      if (reader.remaining() >= 4) {
        targetOpcode = (int) reader.u32();
      }
    }
    var status =
        P12EntitlementTransactions.checkBuyableStatus(
            stateDao, characterId, targetOpcode, oidProduct, PERIOD_PKG_QUOTA);
    overrides.put("Result", status.buyable() ? 0 : 1);
    overrides.put("RemainDate", status.remainDays());
  }

  private static void handleCheckPurchaseConstraint(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    List<Long> oids = parseConstraintOids(packet.body());
    if (oids == null || oids.isEmpty() || oids.size() > MAX_CONSTRAINT_BATCH) {
      int parsedSize = oids == null ? -1 : oids.size();
      log.warn(
          "[cashshop] Invalid 0x279C CheckPurchaseConstraint request: characterId={}, bodyLen={}, parsedSize={}",
          characterId,
          packet.bodyLength(),
          parsedSize);
      overrides.put("Result", 1);
      overrides.put("CheckList", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    List<P12EntitlementTransactions.PrecheckResult> checked =
        P12EntitlementTransactions.checkPurchaseConstraintsBatch(stateDao, characterId, oids);
    if (checked == null) {
      log.warn(
          "[cashshop] 0x279C CheckPurchaseConstraint evaluation unavailable: characterId={}, count={}",
          characterId,
          oids.size());
      overrides.put("Result", 1);
      overrides.put("CheckList", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    overrides.put("Result", 0);
    overrides.put("CheckList", encodeConstraintCheckList(checked));
  }

  private static List<Long> parseConstraintOids(byte[] body) {
    if (body == null || body.length < 4) {
      return List.of();
    }
    PacketReader reader = new PacketReader(body);
    long count;
    if (body.length >= 8 && isArrayContainerHeader(body)) {
      reader.u16();
      reader.u16();
      count = reader.u32();
    } else {
      count = reader.u32();
    }
    if (count == 0L && reader.remaining() == 0) {
      return List.of();
    }
    if (count <= 0L || count > MAX_CONSTRAINT_BATCH) {
      return null;
    }
    if (reader.remaining() != count * 4L) {
      return null;
    }
    List<Long> oids = new ArrayList<>((int) count);
    for (int i = 0; i < count; i++) {
      oids.add(reader.u32());
    }
    return oids;
  }

  private static boolean isArrayContainerHeader(byte[] body) {
    int type16 = (body[2] & 0xFF) | ((body[3] & 0xFF) << 8);
    return type16 == P12BinaryWireCodec.ARRAY_TYPE_TAG;
  }

  private static ContainerPayload encodeConstraintCheckList(
      List<P12EntitlementTransactions.PrecheckResult> results) {
    if (results.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(results.size());
    for (P12EntitlementTransactions.PrecheckResult entry : results) {
      byte[] encoded =
          new PacketWriter()
              .u32(entry.oidProduct())
              .u32(entry.reasonCode())
              .u32(entry.remainQuantity())
              .u32(entry.remainDays())
              .u8(entry.buyable() ? 1 : 0)
              .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, P12EconomyService.CASHSHOP_CONSTRAINT_ENTRY_TYPE16);
  }

  private static void handleCancelPurchase(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    long storageId = 0L;
    if (packet.bodyLength() >= 8) {
      storageId = new PacketReader(packet.body()).u64();
    } else if (packet.bodyLength() >= 4) {
      storageId = new PacketReader(packet.body()).u32();
    }
    long accountId = clientSession != null ? clientSession.accountId() : 0L;
    boolean refunded = CashShopStore.cancelPurchase(stateDao, accountId, characterId, storageId);
    overrides.put("Result", refunded ? 0 : 1);
    if (refunded) {
      overrides.put(P12StockSaveBridge.STOCK_CASH_SYNC_KEY, Boolean.TRUE);
    }
  }

  private static void handleHotList(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    int category = 0;
    int limit = 12;
    if (opcode == OP_CASHSHOP_HOT_LIST && packet.bodyLength() >= 4) {
      PacketReader reader = new PacketReader(packet.body());
      category = (int) reader.u32();
      if (reader.remaining() >= 4) {
        int requested = (int) reader.u32();
        if (requested > 0 && requested <= 100) {
          limit = requested;
        }
      }
    }
    final int queryCategory = category;
    final int queryLimit = limit;
    boolean realtime = opcode == OP_CASHSHOP_REALTIME_HOT_LIST;
    if (stateDao == null) {
      overrides.put("Result", 1);
      return;
    }
    List<FeatureDb.Product> products =
        stateDao.runRead(
            connection -> {
              if (!TradeModels.tableExists(connection, "cash_product")) {
                return null;
              }
              long[] viewer = CashCatalogQueries.resolveViewerIdentity(connection, characterId);
              return CashCatalogQueries.queryHotProducts(
                  connection, viewer[0], (int) viewer[1], queryCategory, queryLimit, realtime);
            });
    if (products == null) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("ProductList", CashCatalogQueries.encodeProducts(products));
    if (opcode == OP_CASHSHOP_HOT_LIST) {
      overrides.put("OnPageProductCount", (long) products.size());
      overrides.put("Category", queryCategory);
    } else if (opcode == OP_CASHSHOP_MAIN_HOT_LIST) {
      overrides.put("OnPageProductCount", (long) products.size());
    }
  }

  private static void handleProductInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    if (stateDao == null || oidProduct <= 0L) {
      overrides.put("Result", 1);
      overrides.put("Product", CashCatalogQueries.encodeProducts(List.of()));
      overrides.put("IsPromotion", false);
      return;
    }
    FeatureDb.Product product =
        stateDao.runRead(
            connection -> {
              long[] viewer = CashCatalogQueries.resolveViewerIdentity(connection, characterId);
              return CashCatalogQueries.queryProductDetail(
                  connection, viewer[0], (int) viewer[1], oidProduct);
            });
    if (product == null) {
      overrides.put("Result", 1);
      overrides.put("Product", CashCatalogQueries.encodeProducts(List.of()));
      overrides.put("IsPromotion", false);
      return;
    }
    boolean promotion =
        (product.discountPrice() > 0 && product.discountPrice() < product.price())
            || product.featured() != 0
            || product.productTag() != 0;
    overrides.put("Result", 0);
    overrides.put("Product", CashCatalogQueries.encodeProducts(List.of(product)));
    overrides.put("IsPromotion", promotion);
  }

  private static void handleDiscountCouponList(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (stateDao == null) {
      overrides.put("Result", 1);
      overrides.put("TotalCount", 0L);
      return;
    }
    List<FeatureDb.Product> all =
        stateDao.runRead(
            connection -> {
              if (!TradeModels.tableExists(connection, "cash_product")) {
                return null;
              }
              long[] viewer = CashCatalogQueries.resolveViewerIdentity(connection, characterId);
              return CashCatalogQueries.queryDiscountCouponProducts(
                  connection, viewer[0], (int) viewer[1], characterId);
            });
    if (all == null) {
      overrides.put("Result", 1);
      overrides.put("TotalCount", 0L);
      return;
    }
    int limit = 20;
    if (packet.bodyLength() >= 4) {
      int requested = (int) new PacketReader(packet.body()).u32();
      if (requested > 0 && requested <= 100) {
        limit = requested;
      }
    }
    List<FeatureDb.Product> page = all.size() > limit ? all.subList(0, limit) : all;
    overrides.put("Result", 0);
    overrides.put("ProductList", CashCatalogQueries.encodeProducts(page));
    overrides.put("TotalCount", (long) all.size());
  }

  private static void handleResetGachaBoard(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    boolean ok =
        P12EntitlementTransactions.resetGachaBoardAtomic(
            stateDao, characterId, oidProduct, P12GachaBoardService.DEFAULT_EVENT_ID, expectedAccount);
    overrides.put("Result", ok ? 0 : 1);
    if (ok) {
      overrides.put(P12StockSaveBridge.STOCK_CASH_SYNC_KEY, Boolean.TRUE);
    }
  }

  private static boolean handleFailClosedExtendedRoutes(
      int opcode, Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_FINALIZE_CHARGE_CASH) {
      overrides.put("Result", 1);
      overrides.put("_cashShopDisabledRoute", "d433");
      return true;
    }
    if (opcode == OP_CASHSHOP_COMBO_PACKAGE_LIST) {
      overrides.put("Result", 1);
      overrides.put("ComboPackageInfos", ContainerPayload.arrayOf(List.of(), 0));
      overrides.put("ComboProducts", ContainerPayload.mapOf(List.of()));
      overrides.put("ComboPackagePurchaseInfos", ContainerPayload.arrayOf(List.of(), 0));
      return true;
    }
    if (opcode == OP_CASHSHOP_AUTO_POST_REWARD_LIST) {
      overrides.put("PurchaseCount", 0L);
      overrides.put("TargetOidProduct", 0L);
      overrides.put("ProductList", CashCatalogQueries.encodeProducts(List.of()));
      return true;
    }
    if (opcode == OP_CASHSHOP_POPUP_PRODUCT_LIST) {
      overrides.put("ProductList", CashCatalogQueries.encodeProducts(List.of()));
      return true;
    }
    if (opcode == OP_CASHSHOP_LIST_CUSTOM_PACKAGE
        || opcode == OP_CASHSHOP_POPUP_OPEN
        || opcode == OP_CASHSHOP_POPUP_CLOSE
        || opcode == OP_CASHSHOP_ACTIVE_POPUP) {
      overrides.put("Result", 1);
      overrides.put("_cashShopDisabledRoute", Integer.toHexString(opcode));
      return true;
    }
    return false;
  }

  private static boolean handleCashShopEntitlements(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_CHARGE_CASH) {
      overrides.put("Result", 1);
      overrides.put("ProductNumber", 0);
      return true;
    }
    if (opcode == OP_CASHSHOP_USE_COUPON) {
      long couponId = 0L;
      long targetOid = 0L;
      if (packet.bodyLength() >= 12) {
        PacketReader reader = new PacketReader(packet.body());
        couponId = reader.u64();
        targetOid = reader.u32();
      } else if (packet.bodyLength() >= 8) {
        PacketReader reader = new PacketReader(packet.body());
        couponId = reader.u32();
        targetOid = reader.u32();
      } else if (packet.bodyLength() >= 4) {
        couponId = new PacketReader(packet.body()).u32();
      }
      boolean consumed =
          P12EntitlementTransactions.useDiscountCouponAtomic(
              stateDao, characterId, couponId, targetOid);
      overrides.put("Result", consumed ? 0 : 1);
      return true;
    }
    if (opcode == OP_CASHSHOP_BUY_CUSTOM) {
      return purchaseCustomPackage(stateDao, characterId, expectedAccount, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_EXPAND_SOUL) {
      return purchaseSoulExpansion(stateDao, characterId, expectedAccount, overrides);
    }
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      long productId = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
      return purchaseBattlePass(stateDao, characterId, expectedAccount, productId, overrides);
    }
    return handleCashShopExtraEntitlements(
        stateDao, characterId, expectedAccount, opcode, packet, overrides);
  }

  private static boolean handleCashShopExtraEntitlements(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_ADD_PLAYER_SLOT) {
      P12EntitlementTransactions.EntitlementPurchase purchased =
          P12EntitlementTransactions.purchaseEntitlementAtomic(
              stateDao,
              characterId,
              opcode,
              0L,
              "premium_player_slot",
              0L,
              null,
              0,
              PLAYER_SLOT_QUOTA,
              expectedAccount);
      if (purchased == null) {
        overrides.put("Result", 1);
        return true;
      }
      overrides.put("PremiumPlayerSlot", (long) purchased.quantity());
      markWalletSync(overrides, purchased);
      return true;
    }
    if (opcode == OP_CASHSHOP_EXPAND_AVATAR_QS) {
      return purchaseAvatarQuickSlotExpand(stateDao, characterId, expectedAccount, overrides);
    }
    if (opcode == OP_CASHSHOP_BANK_EXPAND) {
      return purchaseSimpleQuotaEntitlement(
          stateDao,
          characterId,
          expectedAccount,
          opcode,
          0L,
          "bank_capacity",
          8,
          BANK_EXPAND_QUOTA,
          overrides);
    }
    if (opcode == OP_CASHSHOP_PLANT_SLOT) {
      return purchaseSimpleQuotaEntitlement(
          stateDao,
          characterId,
          expectedAccount,
          opcode,
          0L,
          "plant_slot_capacity",
          1,
          PLANT_SLOT_QUOTA,
          overrides);
    }
    if (opcode == OP_CASHSHOP_MULTI_PET) {
      return purchaseSimpleQuotaEntitlement(
          stateDao,
          characterId,
          expectedAccount,
          opcode,
          0L,
          null,
          0,
          MULTI_PET_QUOTA,
          overrides);
    }
    if (opcode == OP_CASHSHOP_CONTRACT_EXTEND) {
      return purchaseContractExtend(stateDao, characterId, expectedAccount, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_VIP_STEP_UP) {
      return purchaseVipStepUp(stateDao, characterId, expectedAccount, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST) {
      return purchaseVipBoost(stateDao, characterId, expectedAccount, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_PERIOD_PKG) {
      return purchasePeriodPackage(stateDao, characterId, expectedAccount, packet, overrides);
    }
    return false;
  }

  private static boolean purchaseContractExtend(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    var spec = P12EntitlementCatalogGuard.directSpecFor(OP_CASHSHOP_CONTRACT_EXTEND, oidProduct);
    if (spec == null) {
      overrides.put("Result", 1);
      return true;
    }
    long durationSec = spec.durationDays() * 86_400L;
    long durationMs = spec.durationDays() * DAY_MS;
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseDurationEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_CONTRACT_EXTEND,
            oidProduct,
            spec.contractId(),
            durationMs,
            null,
            (conn, accountId, effectiveExpiresAt) -> {
              long nowSec = System.currentTimeMillis() / 1000L;
              long contractExpSec = ContractStore.extendInTx(
                  conn, characterId, spec.contractId(), spec.contractKind(), durationSec, nowSec);
              if (contractExpSec <= 0L) {
                throw new BusinessRejectionException("Contract extend failed");
              }
              if (spec.nobleMembership()) {
                long vipExpMs = Math.max(effectiveExpiresAt, Math.multiplyExact(contractExpSec, 1000L));
                syncAccountVipExpireInTx(conn, accountId, vipExpMs, false);
              }
            },
            expectedAccount);
    overrides.put("Result", purchased == null ? 1 : 0);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static boolean purchaseVipStepUp(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    var spec = P12EntitlementCatalogGuard.directSpecFor(OP_CASHSHOP_VIP_STEP_UP, oidProduct);
    if (spec == null) {
      overrides.put("Result", 1);
      return true;
    }
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseDurationEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_VIP_STEP_UP,
            oidProduct,
            "vip_step_up:" + oidProduct,
            0L,
            null,
            (conn, accountId, ignoredExp) -> upgradeVipStepInTx(conn, accountId, spec.targetVipStep()),
            expectedAccount);
    overrides.put("Result", purchased == null ? 1 : 0);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static boolean purchasePeriodPackage(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    var spec = P12EntitlementCatalogGuard.periodPackageSpec(oidProduct);
    if (spec == null) {
      overrides.put("Result", 1);
      return true;
    }
    long now = System.currentTimeMillis();
    long expiresAt = now + spec.periodDays() * DAY_MS;
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao, characterId, OP_CASHSHOP_PERIOD_PKG, oidProduct,
            entitlementKeyForOpcode(OP_CASHSHOP_PERIOD_PKG, oidProduct), expiresAt,
            null, 0, null, periodPackageQuotaRule(oidProduct),
            connection -> {
              P12EntitlementTransactions.insertPeriodPackageScheduleInTx(
                  connection, characterId, oidProduct, spec, now);
              return null;
            },
            expectedAccount);
    overrides.put("Result", purchased == null ? 1 : 0);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static void claimPeriodPackageReward(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = 0L;
    int requestedPeriod = 0;
    if (packet.bodyLength() >= 4) {
      PacketReader reader = new PacketReader(packet.body());
      oidProduct = reader.u32();
      if (reader.remaining() >= 4) {
        requestedPeriod = (int) reader.u32();
      }
    }
    int result = P12EntitlementTransactions.claimPeriodPackageRewardAtomic(
        stateDao, characterId, oidProduct, requestedPeriod);
    overrides.put("Result", result);
    Packet reply = P12BinaryWireCodec.encodeS2c(S2C_PERIOD_PKG_REWARD_RESULT, Map.of("Result", result));
    sendDirectS2c(clientSession, reply);
  }

  private static void sendDirectS2c(Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.channel() == null || !clientSession.channel().isActive()) {
      return;
    }
    Channel channel = clientSession.channel();
    Runnable sendTask = () -> {
      if (!channel.isActive()) {
        return;
      }
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
      if (clientSession.cryptEnabled()) {
        clientSession.enc().encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
      clientSession.countTx(frame.length);
      clientSession.countTxFrame();
      WriteBatchScope.write(channel, frame);
    };
    if (channel.eventLoop() == null || channel.eventLoop().inEventLoop()) {
      sendTask.run();
    } else {
      channel.eventLoop().execute(sendTask);
    }
  }

  private static boolean purchaseVipBoost(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    long durationMs = THIRTY_DAYS_MS;
    if (oidProduct > 0L) {
      var spec = P12EntitlementCatalogGuard.directSpecFor(OP_CASHSHOP_VIP_BOOST, oidProduct);
      if (spec == null) {
        overrides.put("Result", 1);
        overrides.put("BoostExpiredTime", 0L);
        return true;
      }
      durationMs = spec.durationDays() * DAY_MS;
    }
    String key = "entitlement_" + Integer.toHexString(OP_CASHSHOP_VIP_BOOST);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseDurationEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_VIP_BOOST,
            oidProduct,
            key,
            durationMs,
            VIP_BOOST_QUOTA,
            (conn, accountId, effectiveExpiresAt) ->
                syncAccountVipExpireInTx(conn, accountId, effectiveExpiresAt, true),
            expectedAccount);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("BoostExpiredTime", 0L);
      return true;
    }
    overrides.put("Result", 0);
    overrides.put("BoostExpiredTime", toAppleDateTimeMicros(purchased.expiresAt()));
    markWalletSync(overrides, purchased);
    return true;
  }

  private static void syncAccountVipExpireInTx(
      Connection conn, long accountId, long expiresAtMs, boolean preferNobleTicket)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "account_vip")) {
      return;
    }
    Set<String> cols = P12EntitlementCatalogGuard.loadColumns(conn, "account_vip");
    String targetCol = null;
    if (preferNobleTicket && cols.contains("noble_ticket_expire")) {
      targetCol = "noble_ticket_expire";
    } else if (cols.contains("membership_expire")) {
      targetCol = "membership_expire";
    }
    if (targetCol == null) {
      return;
    }
    LocalDateTime candidate = toServerLocalDateTime(expiresAtMs);
    LocalDateTime existing = readAccountVipExpire(conn, accountId, targetCol);
    if (existing != null && existing.isAfter(candidate)) {
      candidate = existing;
    }
    String sql = "INSERT INTO account_vip(account_id, " + targetCol + ") VALUES(?, ?)"
        + " ON CONFLICT(account_id) DO UPDATE SET " + targetCol + " = excluded." + targetCol;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, candidate.format(VIP_EXPIRE_FMT));
      stmt.executeUpdate();
    }
  }

  static long readAccountVipBoostExpireMs(Connection conn, long accountId) throws SQLException {
    if (accountId <= 0L || !TradeModels.tableExists(conn, "account_vip")) {
      return 0L;
    }
    Set<String> cols = P12EntitlementCatalogGuard.loadColumns(conn, "account_vip");
    String targetCol = null;
    if (cols.contains("noble_ticket_expire")) {
      targetCol = "noble_ticket_expire";
    } else if (cols.contains("membership_expire")) {
      targetCol = "membership_expire";
    }
    if (targetCol == null) {
      return 0L;
    }
    LocalDateTime existing = readAccountVipExpire(conn, accountId, targetCol);
    if (existing == null) {
      return 0L;
    }
    return existing.atZone(DailyGrants.ZONE).toInstant().toEpochMilli();
  }

  private static LocalDateTime readAccountVipExpire(
      Connection conn, long accountId, String column) throws SQLException {
    String sql = "SELECT " + column + " FROM account_vip WHERE account_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String raw = rows.getString(1);
        if (raw == null || raw.isBlank()) {
          return null;
        }
        try {
          return FeaturePackets.parseExpire(raw);
        } catch (DateTimeParseException invalid) {
          return null;
        }
      }
    }
  }

  record VipStepSnapshot(
      boolean hasActiveVip, int currentStep, long currentPoint, boolean hasVipPointColumn) {
    int effectiveCurrentStep() {
      return Math.max(currentStep, FeatureConfig.stepFor(currentPoint));
    }
  }

  private static LocalDateTime parseExpireOrNull(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return FeaturePackets.parseExpire(raw);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  static VipStepSnapshot inspectAccountVipStep(Connection conn, long accountId)
      throws SQLException {
    if (accountId <= 0L || !TradeModels.tableExists(conn, "account_vip")) {
      return new VipStepSnapshot(false, 0, 0L, false);
    }
    Set<String> cols = P12EntitlementCatalogGuard.loadColumns(conn, "account_vip");
    boolean hasNoble = cols.contains("noble_ticket_expire");
    boolean hasMember = cols.contains("membership_expire");
    boolean hasPoint = cols.contains("vip_point");
    if (!hasNoble && !hasMember) {
      return new VipStepSnapshot(false, 0, 0L, hasPoint);
    }
    String sql =
        "SELECT "
            + (cols.contains("vip_step") ? "COALESCE(vip_step, 0)" : "0")
            + ", "
            + (hasPoint ? "COALESCE(vip_point, 0)" : "0")
            + ", "
            + (hasNoble ? "COALESCE(noble_ticket_expire, '')" : "''")
            + ", "
            + (hasMember ? "COALESCE(membership_expire, '')" : "''")
            + " FROM account_vip WHERE account_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new VipStepSnapshot(false, 0, 0L, hasPoint);
        }
        LocalDateTime now = DailyGrants.now();
        LocalDateTime nobleExp = parseExpireOrNull(rows.getString(3));
        LocalDateTime memberExp = parseExpireOrNull(rows.getString(4));
        boolean active =
            (nobleExp != null && nobleExp.isAfter(now))
                || (memberExp != null && memberExp.isAfter(now));
        return new VipStepSnapshot(active, rows.getInt(1), rows.getLong(2), hasPoint);
      }
    }
  }

  private static void upgradeVipStepInTx(Connection conn, long accountId, int targetStep)
      throws SQLException {
    if (targetStep < 2 || targetStep > FeatureConfig.VIP_STEP_THRESHOLDS.length) {
      throw new BusinessRejectionException("Invalid VIP step-up target");
    }
    if (!TradeModels.tableExists(conn, "account_vip")) {
      throw new BusinessRejectionException("account_vip unavailable");
    }
    VipStepSnapshot snapshot = inspectAccountVipStep(conn, accountId);
    if (!snapshot.hasActiveVip()) {
      throw new BusinessRejectionException("Active VIP required for step-up");
    }
    int effectiveCurrentStep = snapshot.effectiveCurrentStep();
    if (effectiveCurrentStep < 1
        || effectiveCurrentStep > FeatureConfig.VIP_STEP_THRESHOLDS.length
        || effectiveCurrentStep != targetStep - 1) {
      throw new BusinessRejectionException("Invalid VIP step-up transition");
    }
    long minRequiredPoint = FeatureConfig.VIP_STEP_THRESHOLDS[targetStep - 1];
    long nextPoint =
        Math.min(FeatureConfig.VIP_POINT_CAP, Math.max(snapshot.currentPoint(), minRequiredPoint));
    String sql =
        snapshot.hasVipPointColumn()
            ? "UPDATE account_vip SET vip_step = ?, vip_point = ? WHERE account_id = ?"
            : "UPDATE account_vip SET vip_step = ? WHERE account_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, targetStep);
      if (snapshot.hasVipPointColumn()) {
        stmt.setLong(2, nextPoint);
        stmt.setLong(3, accountId);
      } else {
        stmt.setLong(2, accountId);
      }
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Active VIP required for step-up");
      }
    }
  }

  static long toAppleDateTimeMicros(long epochMillis) {
    return ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, toServerLocalDateTime(epochMillis));
  }

  private static LocalDateTime toServerLocalDateTime(long epochMillis) {
    return Instant.ofEpochMilli(epochMillis).atZone(DailyGrants.ZONE).toLocalDateTime();
  }

  private static boolean purchaseSimpleQuotaEntitlement(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      int opcode,
      long expiresAt,
      String progKey,
      int progDelta,
      P12EntitlementTransactions.QuotaRule quotaRule,
      Map<String, Object> overrides) {
    String key = "entitlement_" + Integer.toHexString(opcode);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            opcode,
            0L,
            key,
            expiresAt,
            progKey,
            progDelta,
            quotaRule,
            expectedAccount);
    overrides.put("Result", purchased == null ? 1 : 0);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static boolean purchaseCustomPackage(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", "ARBITRAGE_BLOCKED");
      return true;
    }
    long oid = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    if (oid <= 0L) {
      overrides.put("Result", "PAYMENT_REQUIRED");
      return true;
    }
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_BUY_CUSTOM,
            oid,
            entitlementKeyForOpcode(OP_CASHSHOP_BUY_CUSTOM, oid),
            0L,
            null,
            0,
            P12EntitlementTransactions.PreferenceWrite.fixed("cashshop_custom_pkg", "PURCHASED"),
            null,
            expectedAccount);
    if (purchased == null) {
      overrides.put("Result", "PAYMENT_REQUIRED");
      return true;
    }
    overrides.put("Result", "OK");
    markWalletSync(overrides, purchased);
    return true;
  }

  private static boolean purchaseBattlePass(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      long productId,
      Map<String, Object> overrides) {
    if (stateDao == null || characterId <= 0 || productId <= 0L) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    BattlePassRewardService.SeasonPurchaseTarget target =
        stateDao.runAtomic(false, BattlePassRewardService::resolveActiveSeasonPurchaseTarget);
    if (target == null) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    String entitlementKey = BattlePassRewardService.entitlementKey(target.seasonId(), productId);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_BUY_BATTLE_PASS,
            productId,
            entitlementKey,
            target.expiresAtMillis(),
            null,
            0,
            P12EntitlementTransactions.PreferenceWrite.fixed("battle_pass_purchased", "true"),
            null,
            connection -> {
              BattlePassRewardService.SeasonConfig activeSeason =
                  L069_BattlePassGuard.requireActiveUnexpiredSeason(
                      connection, System.currentTimeMillis() / 1000L);
              if (!target.seasonId().equals(activeSeason.seasonId())) {
                throw new P12WaveStateDao.BusinessRejectionException(
                    "Active battle pass season unavailable or changed");
              }
              BattlePassRewardService.unlockGrade(
                  connection,
                  characterId,
                  activeSeason.seasonId(),
                  BattlePassRewardService.PAID_GRADE,
                  true);
              return null;
            },
            expectedAccount);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    overrides.put("OidProduct", (int) productId);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static BattlePassSeasonWindow resolveActiveBattlePassWindow(P12WaveStateDao stateDao) {
    return stateDao.runAtomic(
        false,
        connection -> {
          BattlePassRewardService.SeasonConfig active =
              BattlePassRewardService.resolveActiveSeason(connection);
          if (active == null) {
            return null;
          }
          long expiryMillis =
              BattlePassRewardService.resolveSeasonExpiryEpochSeconds(
                      connection, active.seasonId())
                  * 1000L;
          return new BattlePassSeasonWindow(active.seasonId(), expiryMillis);
        });
  }

  private static long currentBlockExpiration() {
    return RoleProtocolDefaults.micros(DailyGrants.now());
  }

  private static boolean purchaseSoulExpansion(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Map<String, Object> overrides) {
    long blockExpiration = currentBlockExpiration();
    P12EntitlementTransactions.PreferenceWrite preference =
        P12EntitlementTransactions.PreferenceWrite.fromProgress("soul_capacity", 16, 8);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_EXPAND_SOUL,
            0L,
            "soul_capacity_expand",
            0L,
            "soul_capacity_delta",
            8,
            preference,
            SOUL_SLOT_QUOTA,
            connection -> {
              P12EntitlementTransactions.syncSoulCapacityInTx(
                  connection, characterId, 16, blockExpiration);
              return null;
            },
            expectedAccount);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return true;
    }
    overrides.put("Result", 0);
    overrides.put("SoulCapacity", (long) (16 + purchased.progressedValue()));
    overrides.put("BlockExpiration", blockExpiration);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static boolean purchaseAvatarQuickSlotExpand(
      P12WaveStateDao stateDao,
      int characterId,
      String expectedAccount,
      Map<String, Object> overrides) {
    long blockExpiration = currentBlockExpiration();
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_EXPAND_AVATAR_QS,
            0L,
            "avatar_quickslot_expand",
            0L,
            "avatar_quickslot_capacity",
            8,
            null,
            AVATAR_QS_QUOTA,
            expectedAccount);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return true;
    }
    overrides.put("Result", 0);
    overrides.put("BlockExpiration", blockExpiration);
    markWalletSync(overrides, purchased);
    return true;
  }

  private static void handlePointRefundList(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int resultCode = 0;
    if (packet != null && packet.bodyLength() >= 4) {
      PacketReader reader = new PacketReader(packet.body());
      long action = reader.u32();
      if (action == 1L) {
        long targetLedgerId = 0L;
        if (reader.remaining() >= 8) {
          targetLedgerId = reader.u64();
        } else if (reader.remaining() >= 4) {
          targetLedgerId = reader.u32();
        }
        P12EconomyService.RebateClaimResult claim =
            P12EntitlementTransactions.claimPendingRebatesAtomic(stateDao, characterId, targetLedgerId);
        resultCode = claim.resultCode();
        if (claim.claimed()) {
          overrides.put(P12StockSaveBridge.STOCK_CASH_SYNC_KEY, Boolean.TRUE);
        }
      }
    }
    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(stateDao, characterId);
    overrides.put("Result", resultCode);
    overrides.put("ChargedInfos", encodeChargedInfosPayload(snapshot.chargedInfos()));
    overrides.put("PointRefunds", encodePointRefundsPayload(snapshot.pointRefunds()));
  }

  private static void handlePointList(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int offset = 0;
    int limit = P12EntitlementTransactions.MAX_POINT_LIST_ROWS;
    if (packet != null && packet.bodyLength() >= 8) {
      PacketReader reader = new PacketReader(packet.body());
      offset = (int) Math.min(Integer.MAX_VALUE, reader.u32());
      limit = (int) Math.min(P12EntitlementTransactions.MAX_POINT_LIST_ROWS, Math.max(1L, reader.u32()));
    } else if (packet != null && packet.bodyLength() >= 4) {
      PacketReader reader = new PacketReader(packet.body());
      limit = (int) Math.min(P12EntitlementTransactions.MAX_POINT_LIST_ROWS, Math.max(1L, reader.u32()));
    }
    List<P12EntitlementTransactions.PointListRow> rows =
        P12EntitlementTransactions.loadPointListEntries(stateDao, characterId, offset, limit);
    overrides.put("Result", 0);
    overrides.put("PointList", encodePointListPayload(rows));
  }

  private static ContainerPayload encodeChargedInfosPayload(
      List<P12EntitlementTransactions.ChargedInfoRow> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (P12EntitlementTransactions.ChargedInfoRow row : rows) {
      byte[] encoded =
          new PacketWriter()
              .u64(row.accountId())
              .u64(row.totalSpentPoints())
              .u64(row.totalRebatePoints())
              .u64(row.pendingRebatePoints())
              .u64(row.claimedRebatePoints())
              .u32(row.purchaseCount())
              .u64(row.latestTimestamp())
              .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, CHARGED_INFO_ENTRY_TYPE16);
  }

  private static ContainerPayload encodePointRefundsPayload(
      List<P12EntitlementTransactions.PointRefundRow> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (P12EntitlementTransactions.PointRefundRow row : rows) {
      byte[] encoded =
          new PacketWriter()
              .u64(row.ledgerId())
              .u64(row.purchaseLogId())
              .u32(row.oidProduct())
              .u32(row.spentPoints())
              .u32(row.rebatePoints())
              .u8(row.statusCode())
              .u64(row.createdAt())
              .u64(row.claimedAt())
              .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, POINT_REFUND_ENTRY_TYPE16);
  }

  private static ContainerPayload encodePointListPayload(
      List<P12EntitlementTransactions.PointListRow> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (P12EntitlementTransactions.PointListRow row : rows) {
      byte[] encoded =
          new PacketWriter()
              .u64(row.entryId())
              .u32(row.oidProduct())
              .u32(row.spentPoints())
              .u32(row.rebatePoints())
              .u8(row.statusCode())
              .u64(row.timestamp())
              .u64(row.balanceAfter())
              .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, POINT_LIST_ENTRY_TYPE16);
  }
}
