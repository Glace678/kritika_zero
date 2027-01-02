// 【模块职责】疾风贵族加速秘药（0x4977）权威 OID 白名单解析与时长/定价守卫胶囊，阻断空包或 oidProduct=0 套利 30 天加速。
// 【上游入口与下游输出】供 P12CashShop.purchaseVipBoost（L834-L844）前置解析调用；仅只读探测 legacy cash_product 表，不引入新表或 DDL。
// 【线程模型与不变量】无状态纯函数与只读 SQLite 查询；无 legacy entitlement_4977 时严禁对 oidProduct<=0 放行，严禁将 30 天时长用于 3/7/14 天直购档。
// 【安全修改指南】执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L069_VipBoostArbitrageFuzzTest 验证正反全量用例。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class L069_VipBoostDurationGuard {
  public static final int OP_CASHSHOP_VIP_BOOST = P12EconomyService.OP_CASHSHOP_VIP_BOOST;
  public static final long DAY_MS = 86_400_000L;
  public static final long LEGACY_THIRTY_DAYS_MS = 30L * DAY_MS;

  public static final long OID_VIP_BOOST_3D = 104100401L;
  public static final long OID_VIP_BOOST_7D = 104100402L;
  public static final long OID_VIP_BOOST_14D = 104100403L;

  public static final long PRICE_VIP_BOOST_3D = 450L;
  public static final long PRICE_VIP_BOOST_7D = 1050L;
  public static final long PRICE_VIP_BOOST_14D = 2100L;

  public static final String LEGACY_PRODUCT_ID = "entitlement_4977";

  public record AuthoritativeBoostPurchase(
      long authoritativeOid,
      int durationDays,
      long durationMs,
      long expectedCashPrice,
      boolean legacyCashProductFallback) {}

  private L069_VipBoostDurationGuard() {}

  public static AuthoritativeBoostPurchase resolveAuthoritativeBoostPurchase(
      long rawOidProduct, boolean legacyCashProductExists) {
    if (rawOidProduct < 0L || rawOidProduct > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid VIP boost oidProduct: " + rawOidProduct);
    }
    if (rawOidProduct == 0L) {
      if (!legacyCashProductExists) {
        throw new BusinessRejectionException(
            "VIP boost oidProduct is required when no legacy cash_product row exists");
      }
      return new AuthoritativeBoostPurchase(0L, 30, LEGACY_THIRTY_DAYS_MS, 0L, true);
    }
    return resolveOfficialDirectTier(rawOidProduct);
  }

  public static AuthoritativeBoostPurchase resolveAuthoritativeBoostPurchase(
      Packet packet, boolean legacyCashProductExists) {
    long rawOid = extractRawOid(packet);
    return resolveAuthoritativeBoostPurchase(rawOid, legacyCashProductExists);
  }

  public static AuthoritativeBoostPurchase resolveAuthoritativeBoostPurchase(
      Connection connection, long rawOidProduct) throws SQLException {
    if (rawOidProduct != 0L) {
      return resolveAuthoritativeBoostPurchase(rawOidProduct, false);
    }
    boolean legacyExists = hasLegacyVipBoostCashProduct(connection);
    return resolveAuthoritativeBoostPurchase(0L, legacyExists);
  }

  public static AuthoritativeBoostPurchase resolveAuthoritativeBoostPurchase(
      P12WaveStateDao stateDao, long rawOidProduct) {
    if (rawOidProduct != 0L) {
      return resolveAuthoritativeBoostPurchase(rawOidProduct, false);
    }
    if (stateDao == null) {
      return resolveAuthoritativeBoostPurchase(0L, false);
    }
    boolean legacyExists = Boolean.TRUE.equals(stateDao.runRead(L069_VipBoostDurationGuard::hasLegacyVipBoostCashProduct));
    return resolveAuthoritativeBoostPurchase(0L, legacyExists);
  }

  public static AuthoritativeBoostPurchase resolveOrNull(P12WaveStateDao stateDao, Packet packet) {
    try {
      long rawOid = extractRawOid(packet);
      return resolveAuthoritativeBoostPurchase(stateDao, rawOid);
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  public static long extractRawOid(Packet packet) {
    if (packet == null || packet.bodyLength() == 0) {
      return 0L;
    }
    if (packet.bodyLength() < 4) {
      throw new BusinessRejectionException(
          "Truncated VIP boost packet body length: " + packet.bodyLength());
    }
    return new PacketReader(packet.body()).u32();
  }

  public static long expectedCashPriceForOid(long oidProduct) {
    return resolveOfficialDirectTier(oidProduct).expectedCashPrice();
  }

  public static void assertDurationMatchesPrice(
      long oidProduct, long chargedCashPrice, long grantedDurationMs) {
    AuthoritativeBoostPurchase spec = resolveOfficialDirectTier(oidProduct);
    if (grantedDurationMs == LEGACY_THIRTY_DAYS_MS) {
      throw new BusinessRejectionException(
          "Forbidden 30-day fallback duration applied to direct VIP boost oid=" + oidProduct);
    }
    if (chargedCashPrice != spec.expectedCashPrice() || grantedDurationMs != spec.durationMs()) {
      throw new BusinessRejectionException(
          "VIP boost price/duration mismatch for oid="
              + oidProduct
              + ": charged="
              + chargedCashPrice
              + ", grantedMs="
              + grantedDurationMs);
    }
  }

  public static boolean hasLegacyVipBoostCashProduct(Connection connection) throws SQLException {
    if (connection == null || !TradeModels.tableExists(connection, "cash_product")) {
      return false;
    }
    Set<String> cols = loadColumns(connection, "cash_product");
    if (!cols.contains("product_id") || !cols.contains("price_point")) {
      return false;
    }
    String sql = buildLegacyCashProductQuery(cols);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, LEGACY_PRODUCT_ID);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        return isValidLegacyRow(rs);
      }
    }
  }

  private static AuthoritativeBoostPurchase resolveOfficialDirectTier(long oidProduct) {
    if (oidProduct == OID_VIP_BOOST_3D) {
      return new AuthoritativeBoostPurchase(
          OID_VIP_BOOST_3D, 3, 3L * DAY_MS, PRICE_VIP_BOOST_3D, false);
    }
    if (oidProduct == OID_VIP_BOOST_7D) {
      return new AuthoritativeBoostPurchase(
          OID_VIP_BOOST_7D, 7, 7L * DAY_MS, PRICE_VIP_BOOST_7D, false);
    }
    if (oidProduct == OID_VIP_BOOST_14D) {
      return new AuthoritativeBoostPurchase(
          OID_VIP_BOOST_14D, 14, 14L * DAY_MS, PRICE_VIP_BOOST_14D, false);
    }
    throw new BusinessRejectionException("Unsupported VIP boost oidProduct: " + oidProduct);
  }

  private static String buildLegacyCashProductQuery(Set<String> cols) {
    String discountCol = cols.contains("discount_price") ? "COALESCE(discount_price, 0)" : "0";
    String cashCol = cols.contains("is_cash_usable") ? "is_cash_usable" : "1";
    String goldCol = cols.contains("is_gold_usable") ? "is_gold_usable" : "0";
    String shelfFilter = cols.contains("on_shelf") ? " AND on_shelf = 1" : "";
    return "SELECT price_point, "
        + discountCol
        + ", "
        + cashCol
        + ", "
        + goldCol
        + " FROM cash_product WHERE product_id = ?"
        + shelfFilter
        + " LIMIT 1";
  }

  private static boolean isValidLegacyRow(ResultSet rs) throws SQLException {
    long pricePoint = rs.getLong(1);
    long discountPrice = rs.getLong(2);
    boolean cashUsable = rs.getInt(3) == 1;
    boolean goldUsable = rs.getInt(4) == 1;
    if (pricePoint <= 0L || discountPrice < 0L || discountPrice > pricePoint) {
      return false;
    }
    long effectivePrice = discountPrice > 0L ? discountPrice : pricePoint;
    return effectivePrice > 0L && (cashUsable || goldUsable);
  }

  private static Set<String> loadColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }
}
