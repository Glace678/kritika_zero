// 【模块职责】在一次商城可购性查询内共享目录列、预编译语句和会员状态。
// 【上游入口与下游输出】CashPurchasePreview 调用 read；行由真实 cash_product / direct_purchase_product 读取。
// 【线程模型与不变量】只借用当前 SQLite 事务。两个目录语句由 try-with-resources 持有，初始化失败同样关闭。
// 【安全修改指南】同一事务的未找到不是 SQL 错误；不要把旧表缺列、VIP 条件与合法空目录混为一谈。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.function.Function;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CashCatalogQueries.CatalogProductRow;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;

final class CashPreviewSession {
  final Connection connection;
  final BuyerIdentity buyer;
  final long nowMillis;
  final LocalDateTime nowDateTime;
  final ProductLookup cash;
  final ProductLookup direct;
  final boolean hasPurchaseLog;
  final Set<String> logCols;
  final boolean hasQuotaTable;
  private Boolean vipActive;

  record ProductLookup(boolean exists, Set<String> columns, PreparedStatement byOid)
      implements AutoCloseable {
    static ProductLookup open(Connection connection, String table, Function<Set<String>, String> select)
        throws SQLException {
      if (!TradeModels.tableExists(connection, table)) {
        return new ProductLookup(false, Set.of(), null);
      }
      Set<String> columns = CashCatalogQueries.loadTableColumns(connection, table);
      PreparedStatement byOid = columns.contains("oid_product")
          ? connection.prepareStatement(select.apply(columns)) : null;
      return new ProductLookup(true, columns, byOid);
    }

    boolean coversLegacyCashLookup() {
      return byOid != null && columns.contains("product_id") && columns.contains("on_shelf");
    }

    @Override
    public void close() throws SQLException {
      if (byOid != null) {
        byOid.close();
      }
    }
  }

  private CashPreviewSession(Connection connection, BuyerIdentity buyer, long nowMillis,
      ProductLookup cash, ProductLookup direct) throws SQLException {
    this.connection = connection;
    this.buyer = buyer;
    this.nowMillis = nowMillis;
    this.cash = cash;
    this.direct = direct;
    hasPurchaseLog = TradeModels.tableExists(connection, "cash_purchase_log");
    logCols = hasPurchaseLog ? CashCatalogQueries.loadTableColumns(connection, "cash_purchase_log") : Set.of();
    hasQuotaTable = TradeModels.tableExists(connection, "p12_cashshop_quota");
    nowDateTime = DailyGrants.now();
  }

  static BuyerIdentity buyer(Connection connection, int characterId) throws SQLException {
    try {
      return P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    } catch (BusinessRejectionException missing) {
      return null;
    }
  }

  @FunctionalInterface
  interface Read<T> {
    T apply(CashPreviewSession session) throws SQLException;
  }

  static <T> T read(Connection connection, BuyerIdentity buyer, long now, Read<T> action)
      throws SQLException {
    try (var cash = ProductLookup.open(connection, "cash_product", CashCatalogQueries::buildCashProductByOidSql);
        var direct = ProductLookup.open(connection, "direct_purchase_product", CashCatalogQueries::buildDirectPurchaseByOidSql)) {
      return action.apply(new CashPreviewSession(connection, buyer, now, cash, direct));
    }
  }

  CatalogProductRow findCashProduct(long oidProduct) throws SQLException {
    return cash.byOid == null ? null : CashCatalogQueries.queryCashProductByOid(cash.byOid, cash.columns, oidProduct);
  }

  CatalogProductRow findDirectProduct(long oidProduct) throws SQLException {
    return direct.byOid == null ? null : CashCatalogQueries.queryDirectPurchaseByOid(direct.byOid, direct.columns, oidProduct);
  }

  boolean isVipActive() throws SQLException {
    if (vipActive == null) {
      vipActive = TradeModels.tableExists(connection, "account_vip")
          && CashShopCatalogPolicy.hasActiveVip(connection, buyer.accountId(), nowDateTime);
    }
    return vipActive;
  }
}
