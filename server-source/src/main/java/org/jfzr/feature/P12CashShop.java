// 【模块职责】商店页应答、礼包、通行证购买分派。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BANK_EXPAND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BOOKMARK_FONT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CHARGE_CASH;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_SOUL;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MULTI_PET;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PLANT_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_USE_COUPON;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;

final class P12CashShop {
  private P12CashShop() {}

  private static final long THIRTY_DAYS_MS = 30L * 86400_000L;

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
    if (opcode == OP_CASHSHOP_HOT_LIST || opcode == OP_CASHSHOP_MAIN_HOT_LIST) {
      overrides.put("OnPageProductCount", 0);
      return;
    }
    if (opcode == OP_CASHSHOP_CHECK_BUYABLE) {
      overrides.put("RemainDate", 30L);
    }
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
      overrides.put("Result", 1);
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
              stateDao, characterId, opcode, 0L, "premium_player_slot", 0L, null, 0);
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
          overrides);
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST
        || opcode == OP_CASHSHOP_PERIOD_PKG
        || opcode == OP_CASHSHOP_BANK_EXPAND
        || opcode == OP_CASHSHOP_PLANT_SLOT
        || opcode == OP_CASHSHOP_MULTI_PET) {
      String key = "entitlement_" + Integer.toHexString(opcode);
      long expiresAt = System.currentTimeMillis() + THIRTY_DAYS_MS;
      P12EntitlementTransactions.EntitlementPurchase purchased =
          P12EntitlementTransactions.purchaseEntitlementAtomic(
              stateDao, characterId, opcode, 0L, key, expiresAt, null, 0);
      overrides.put("Result", purchased == null ? 1 : 0);
      return true;
    }
    return false;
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
            P12EntitlementTransactions.PreferenceWrite.fixed("battle_pass_purchased", "true"));
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    BattlePassRewardService.unlockGrade(
        stateDao,
        characterId,
        BattlePassRewardService.DEFAULT_SEASON,
        BattlePassRewardService.PAID_GRADE,
        true);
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
      Map<String, Object> overrides) {
    P12EntitlementTransactions.PreferenceWrite preference =
        prefKey == null
            ? null
            : P12EntitlementTransactions.PreferenceWrite.fromProgress(prefKey, baseValue, delta);
    P12EntitlementTransactions.EntitlementPurchase purchased =
        P12EntitlementTransactions.purchaseEntitlementAtomic(
            stateDao, characterId, opcode, 0L, entitlementKey, 0L, progKey, delta, preference);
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
