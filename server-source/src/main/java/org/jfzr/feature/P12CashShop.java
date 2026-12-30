// 【模块职责】商店页应答、礼包、通行证购买分派。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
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
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_COMBO_PACKAGE_LIST;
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
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PLANT_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_CLOSE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_OPEN;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_POPUP_PRODUCT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PRODUCT_INFO;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_REALTIME_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_USE_COUPON;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;

final class P12CashShop {
  private P12CashShop() {}

  private static final long THIRTY_DAYS_MS = 30L * 86400_000L;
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
      default -> null;
    };
  }

  static String entitlementKeyForOpcode(int opcode, long oidProduct) {
    return switch (opcode) {
      case OP_CASHSHOP_ADD_PLAYER_SLOT -> "premium_player_slot";
      case OP_CASHSHOP_EXPAND_AVATAR_QS -> "avatar_quickslot_expand";
      case OP_CASHSHOP_EXPAND_SOUL -> "soul_capacity_expand";
      case OP_CASHSHOP_BUY_CUSTOM -> "custom_package";
      case OP_CASHSHOP_BUY_BATTLE_PASS -> "battle_pass:" + oidProduct;
      default -> "entitlement_" + Integer.toHexString(opcode);
    };
  }

  static void handleCashShop(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleCashShopEntitlements(stateDao, characterId, opcode, packet, overrides)) {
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
          P12EntitlementTransactions.purchaseEntitlementAtomic(
              stateDao,
              characterId,
              OP_CASHSHOP_RENEW_INTRUSION,
              0L,
              "entitlement_2184",
              0L,
              "intrusion_shop_renew",
              1);
      if (purchased == null) {
        overrides.put("Result", 1);
        return;
      }
      overrides.put("RenewalCount", purchased.progressedValue());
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
      handleCancelPurchase(stateDao, characterId, packet, overrides);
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
      handleResetGachaBoard(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_CASHSHOP_CHECK_BUYABLE) {
      handleCheckBuyable(stateDao, characterId, packet, overrides);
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

  private static void handleCancelPurchase(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    long storageId = 0L;
    if (packet.bodyLength() >= 8) {
      storageId = new PacketReader(packet.body()).u64();
    } else if (packet.bodyLength() >= 4) {
      storageId = new PacketReader(packet.body()).u32();
    }
    boolean refunded = CashShopStore.cancelPurchase(stateDao, 0L, characterId, storageId);
    overrides.put("Result", refunded ? 0 : 1);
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
                  connection, viewer[0], (int) viewer[1]);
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
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    long oidProduct = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    boolean ok =
        P12EntitlementTransactions.resetGachaBoardAtomic(
            stateDao, characterId, oidProduct, P12GachaBoardService.DEFAULT_EVENT_ID);
    overrides.put("Result", ok ? 0 : 1);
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
      return purchaseCustomPackage(stateDao, characterId, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_EXPAND_SOUL) {
      return purchaseProgressionEntitlement(
          stateDao,
          characterId,
          opcode,
          "soul_capacity_expand",
          "soul_capacity_delta",
          8,
          "SoulCapacity",
          16,
          "soul_capacity",
          SOUL_SLOT_QUOTA,
          overrides);
    }
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      long productId = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
      return purchaseBattlePass(stateDao, characterId, productId, overrides);
    }
    return handleCashShopExtraEntitlements(stateDao, characterId, opcode, packet, overrides);
  }

  private static boolean handleCashShopExtraEntitlements(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_ADD_PLAYER_SLOT) {
      P12EntitlementTransactions.EntitlementPurchase purchased =
          P12EntitlementTransactions.purchaseEntitlementAtomic(
              stateDao, characterId, opcode, 0L, "premium_player_slot", 0L, null, 0, PLAYER_SLOT_QUOTA);
      if (purchased == null) {
        overrides.put("Result", 1);
        return true;
      }
      overrides.put("PremiumPlayerSlot", (long) purchased.quantity());
      return true;
    }
    if (opcode == OP_CASHSHOP_EXPAND_AVATAR_QS) {
      return purchaseProgressionEntitlement(
          stateDao,
          characterId,
          opcode,
          "avatar_quickslot_expand",
          "avatar_quickslot_capacity",
          8,
          "Capacity",
          0,
          null,
          AVATAR_QS_QUOTA,
          overrides);
    }
    if (opcode == OP_CASHSHOP_BANK_EXPAND) {
      return purchaseSimpleQuotaEntitlement(
          stateDao, characterId, opcode, 0L, "bank_capacity", 8, BANK_EXPAND_QUOTA, overrides);
    }
    if (opcode == OP_CASHSHOP_PLANT_SLOT) {
      return purchaseSimpleQuotaEntitlement(
          stateDao, characterId, opcode, 0L, "plant_slot_capacity", 1, PLANT_SLOT_QUOTA, overrides);
    }
    if (opcode == OP_CASHSHOP_MULTI_PET) {
      return purchaseSimpleQuotaEntitlement(
          stateDao, characterId, opcode, 0L, null, 0, MULTI_PET_QUOTA, overrides);
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST) {
      return purchaseVipBoost(stateDao, characterId, overrides);
    }
    if (opcode == OP_CASHSHOP_PERIOD_PKG) {
      long expiresAt = System.currentTimeMillis() + THIRTY_DAYS_MS;
      return purchaseSimpleQuotaEntitlement(
          stateDao, characterId, opcode, expiresAt, null, 0, PERIOD_PKG_QUOTA, overrides);
    }
    return false;
  }

  private static boolean purchaseVipBoost(
      P12WaveStateDao stateDao, int characterId, Map<String, Object> overrides) {
    String key = "entitlement_" + Integer.toHexString(OP_CASHSHOP_VIP_BOOST);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseDurationEntitlementAtomic(
            stateDao, characterId, OP_CASHSHOP_VIP_BOOST, 0L, key, THIRTY_DAYS_MS, VIP_BOOST_QUOTA);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("BoostExpiredTime", 0L);
      return true;
    }
    overrides.put("Result", 0);
    overrides.put("BoostExpiredTime", purchased.expiresAt());
    return true;
  }

  private static boolean purchaseSimpleQuotaEntitlement(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long expiresAt,
      String progKey,
      int progDelta,
      P12EntitlementTransactions.QuotaRule quotaRule,
      Map<String, Object> overrides) {
    String key = "entitlement_" + Integer.toHexString(opcode);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao, characterId, opcode, 0L, key, expiresAt, progKey, progDelta, quotaRule);
    overrides.put("Result", purchased == null ? 1 : 0);
    return true;
  }

  private static boolean purchaseCustomPackage(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (!P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", "ARBITRAGE_BLOCKED");
      return true;
    }
    long oid = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_BUY_CUSTOM,
            oid,
            "custom_package",
            0L,
            null,
            0,
            P12EntitlementTransactions.PreferenceWrite.fixed("cashshop_custom_pkg", "PURCHASED"));
    if (purchased == null) {
      overrides.put("Result", "PAYMENT_REQUIRED");
      return true;
    }
    overrides.put("Result", "OK");
    return true;
  }

  private static boolean purchaseBattlePass(
      P12WaveStateDao stateDao, int characterId, long productId, Map<String, Object> overrides) {
    if (productId <= 0L) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao,
            characterId,
            OP_CASHSHOP_BUY_BATTLE_PASS,
            productId,
            "battle_pass:" + productId,
            0L,
            null,
            0,
            P12EntitlementTransactions.PreferenceWrite.fixed("battle_pass_purchased", "true"),
            null,
            connection -> {
              BattlePassRewardService.unlockGrade(
                  connection,
                  characterId,
                  BattlePassRewardService.DEFAULT_SEASON,
                  BattlePassRewardService.PAID_GRADE,
                  true);
              return null;
            });
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    overrides.put("OidProduct", (int) productId);
    return true;
  }

  private static boolean purchaseProgressionEntitlement(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      String entitlementKey,
      String progKey,
      int delta,
      String replyField,
      int baseValue,
      String prefKey,
      P12EntitlementTransactions.QuotaRule quotaRule,
      Map<String, Object> overrides) {
    P12EntitlementTransactions.PreferenceWrite preference =
        prefKey == null
            ? null
            : P12EntitlementTransactions.PreferenceWrite.fromProgress(prefKey, baseValue, delta);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao, characterId, opcode, 0L, entitlementKey, 0L, progKey, delta, preference, quotaRule);
    if (purchased == null) {
      overrides.put("Result", 1);
      return true;
    }
    int finalVal =
        baseValue > 0
            ? baseValue + purchased.progressedValue()
            : Math.max(delta, purchased.progressedValue());
    overrides.put(replyField, (long) finalVal);
    return true;
  }
}
