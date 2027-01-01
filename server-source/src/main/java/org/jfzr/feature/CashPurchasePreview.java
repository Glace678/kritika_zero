// 【模块职责】解析单件或批量商城预检的正式 OID/权益路由，不扣款、不发货。
// 【上游入口与下游输出】P12EntitlementTransactions 提供同一读事务；CashOfferAvailability 返回可购性与余量。
// 【线程模型与不变量】每个请求只使用一次角色身份与一对目录查询；列表顺序、重复项和卖场返回码保真。
// 【安全修改指南】默认周期包、原版直购 OID、空目录和真实 SQL 缺列有不同含义，互相不得替代。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CashCatalogQueries.CatalogProductRow;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;
import org.jfzr.feature.P12EntitlementTransactions.BuyableStatus;
import org.jfzr.feature.P12EntitlementTransactions.PrecheckResult;
import org.jfzr.feature.P12EntitlementTransactions.QuotaRule;

final class CashPurchasePreview {
  private CashPurchasePreview() {}

  record BuyableTarget(int opcode, long oidProduct, QuotaRule quotaRule, String entitlementKey) {}

  static List<PrecheckResult> batch(Connection connection, int characterId, List<Long> oids, long now)
      throws SQLException {
    var buyer = buyerForExistingRole(connection, characterId);
    var results = new ArrayList<PrecheckResult>(oids.size());
    if (buyer == null) {
      for (long oid : oids) {
        results.add(missing(oid));
      }
      return results;
    }
    return CashPreviewSession.read(connection, buyer, now, session -> {
      for (long oid : oids) {
        results.add(evaluateOidInSession(session, characterId, oid));
      }
      return results;
    });
  }

  static BuyableStatus single(Connection connection, int characterId, int opcode, long oid,
      QuotaRule defaultRule, long now) throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")
        && !TradeModels.tableExists(connection, "direct_purchase_product")) {
      return new BuyableStatus(false, 0L);
    }
    var buyer = buyerForExistingRole(connection, characterId);
    if (buyer == null) {
      return new BuyableStatus(false, 0L);
    }
    return CashPreviewSession.read(connection, buyer, now, session -> {
      PrecheckResult result = opcode > 0 || oid <= 0
          ? evaluateExplicitOrDefaultInSession(session, characterId, opcode, oid, defaultRule)
          : evaluateOidInSession(session, characterId, oid);
      return new BuyableStatus(result.buyable(), result.remainDays());
    });
  }

  private static BuyerIdentity buyerForExistingRole(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return null;
    }
    return CashPreviewSession.buyer(connection, characterId);
  }

  private static PrecheckResult missing(long oid) {
    return new PrecheckResult(oid, false, CashOfferAvailability.CONSTRAINT_NOT_FOUND, 0L, 0);
  }

  private static PrecheckResult evaluateExplicitOrDefaultInSession(
      CashPreviewSession session,
      int characterId,
      int requestedOpcode,
      long oidProduct,
      QuotaRule defaultRule)
      throws SQLException {
    BuyableTarget target =
        resolveExplicitTarget(session.connection, requestedOpcode, oidProduct, defaultRule);
    if (target == null) {
      return missing(oidProduct);
    }
    return CashOfferAvailability.entitlement(session, characterId, target);
  }

  private static PrecheckResult evaluateOidInSession(
      CashPreviewSession session, int characterId, long oidProduct) throws SQLException {
    if (oidProduct <= 0L) {
      return missing(oidProduct);
    }
    CatalogProductRow cashRow = session.findCashProduct(oidProduct);
    if (cashRow != null) {
      int inferred = inferOpcodeFromProduct(cashRow.productId(), cashRow.category());
      if (inferred > 0) {
        BuyableTarget target =
            new BuyableTarget(
                inferred,
                oidProduct,
                P12CashShop.quotaRuleForOpcode(inferred),
                P12CashShop.entitlementKeyForOpcode(session.connection, inferred, oidProduct));
        return CashOfferAvailability.catalogRow(session, characterId, cashRow, target);
      }
      return CashOfferAvailability.catalogRow(session, characterId, cashRow, null);
    }
    CatalogProductRow directRow = session.findDirectProduct(oidProduct);
    if (directRow != null) {
      int inferred = P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oidProduct);
      BuyableTarget target = inferred > 0
          ? new BuyableTarget(
              inferred,
              oidProduct,
              inferred == P12EconomyService.OP_CASHSHOP_PERIOD_PKG
                  ? P12CashShop.periodPackageQuotaRule(oidProduct)
                  : P12CashShop.quotaRuleForOpcode(inferred),
              P12CashShop.entitlementKeyForOpcode(session.connection, inferred, oidProduct))
          : null;
      return CashOfferAvailability.catalogRow(session, characterId, directRow, target);
    }
    BuyableTarget legacy = resolveMissingCatalogTarget(session, oidProduct);
    if (legacy != null) {
      return CashOfferAvailability.entitlement(session, characterId, legacy);
    }
    return missing(oidProduct);
  }

  private static BuyableTarget resolveExplicitTarget(
      Connection connection, int requestedOpcode, long oidProduct, QuotaRule defaultRule)
      throws SQLException {
    if (requestedOpcode > 0) {
      QuotaRule rule =
          requestedOpcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG && oidProduct > 0L
              ? P12CashShop.periodPackageQuotaRule(oidProduct)
              : P12CashShop.quotaRuleForOpcode(requestedOpcode);
      if (rule == null && requestedOpcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG) {
        rule = defaultRule;
      }
      return new BuyableTarget(
          requestedOpcode,
          oidProduct,
          rule,
          P12CashShop.entitlementKeyForOpcode(connection, requestedOpcode, oidProduct));
    }
    // The caller reaches this branch only for the default period-package view (no positive OID).
    int opcode = P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
    QuotaRule rule = defaultRule != null ? defaultRule : P12CashShop.quotaRuleForOpcode(opcode);
    return new BuyableTarget(
        opcode, 0L, rule, P12CashShop.entitlementKeyForOpcode(connection, opcode, 0L));
  }

  private static BuyableTarget resolveMissingCatalogTarget(CashPreviewSession session, long oidProduct)
      throws SQLException {
    Connection connection = session.connection;
    if (P12EntitlementCatalogGuard.isOfficialPeriodPackage(oidProduct)) {
      int op = P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
      return new BuyableTarget(
          op,
          oidProduct,
          P12CashShop.periodPackageQuotaRule(oidProduct),
          P12CashShop.entitlementKeyForOpcode(connection, op, oidProduct));
    }
    int directOpcode = P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oidProduct);
    if (directOpcode > 0 && session.direct.exists()) {
      return new BuyableTarget(
          directOpcode,
          oidProduct,
          P12CashShop.quotaRuleForOpcode(directOpcode),
          P12CashShop.entitlementKeyForOpcode(connection, directOpcode, oidProduct));
    }
    // A complete SELECT by this OID already returned no row in the same transaction.
    // Keep the legacy query (and its SQL errors) for incomplete historical table layouts.
    if (session.cash.exists() && !session.cash.coversLegacyCashLookup()) {
      boolean hasCategory = session.cash.columns().contains("category");
      String sql =
          hasCategory
              ? "SELECT product_id, COALESCE(category, '') FROM cash_product"
                  + " WHERE oid_product = ? AND on_shelf = 1 LIMIT 1"
              : "SELECT product_id, '' FROM cash_product"
                  + " WHERE oid_product = ? AND on_shelf = 1 LIMIT 1";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setLong(1, oidProduct);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            int inferred = inferOpcodeFromProduct(rows.getString(1), rows.getString(2));
            if (inferred <= 0) {
              return null;
            }
            return new BuyableTarget(
                inferred,
                oidProduct,
                P12CashShop.quotaRuleForOpcode(inferred),
                P12CashShop.entitlementKeyForOpcode(connection, inferred, oidProduct));
          }
        }
      }
    }
    int asOpcode = (int) oidProduct;
    if (oidProduct <= 0xFFFFL && P12CashShop.quotaRuleForOpcode(asOpcode) != null) {
      return new BuyableTarget(
          asOpcode,
          0L,
          P12CashShop.quotaRuleForOpcode(asOpcode),
          P12CashShop.entitlementKeyForOpcode(connection, asOpcode, 0L));
    }
    return null;
  }

  private static int inferOpcodeFromProduct(String productId, String category) {
    String pid = productId == null ? "" : productId.trim().toLowerCase(Locale.ROOT);
    String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if ("BATTLE_PASS".equals(cat) || pid.startsWith("battle_pass_")) {
      return P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
    }
    if ("CUSTOM_PACKAGE".equals(cat) || pid.startsWith("custom_package_")) {
      return P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
    }
    if (!pid.startsWith("entitlement_")) {
      return 0;
    }
    try {
      return Integer.parseInt(pid.substring("entitlement_".length()), 16);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
