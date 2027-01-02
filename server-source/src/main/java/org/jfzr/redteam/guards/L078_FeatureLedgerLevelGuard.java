// 【模块职责】封装非单机直购（0xC30D）与会员直购（0x16C3）的角色等级加载与 8 参目录冷却可用性防线。
// 【上游入口与下游输出】供 FeatureLedger.validatePurchase 解封后 1 行接线及外围预检调用，读取 game_character 并委托 CashShopCatalogPolicy。
// 【线程模型与不变量】所有查询复用调用方事务连接，无状态且线程安全；缺失角色或等级/冷却不合规一律 fail-closed 返回拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验语义后运行 python3 server-source/build.py 与 L078_FeatureLedgerLevelBypassTest 回归验证。

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;

/**
 * 零冲突等级与角色维度冷却防线胶囊（L078）。
 *
 * <p>对齐单机直购路径（{@code CashShopStore.performSoloPurchase}），在非单机与会员直购校验中加载真实
 * {@code (characterId, class_id, level)} 并强制以 {@code checkLevel=true} 调用 8 参
 * {@code CashShopCatalogPolicy.isOfferAvailable}。
 */
public final class L078_FeatureLedgerLevelGuard {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final String POLICY_CLASS = "org.jfzr.feature.CashShopCatalogPolicy";
  private static final String OFFER_CLASS = "org.jfzr.feature.CashShopCatalogPolicy$Offer";

  private static final Class<?> OFFER_TYPE = lookupClass(OFFER_CLASS);
  private static final Method LOAD_OFFER =
      lookupMethod(POLICY_CLASS, "loadOffer", FeatureDb.class, Connection.class, String.class);
  private static final Method IS_OFFER_AVAILABLE_8 =
      lookupMethod(
          POLICY_CLASS,
          "isOfferAvailable",
          Connection.class,
          OFFER_TYPE,
          long.class,
          long.class,
          int.class,
          int.class,
          boolean.class,
          LocalDateTime.class);
  private static final Method OFFER_ON_SHELF = lookupMethod(OFFER_CLASS, "onShelf");
  private static final Method OFFER_MEMBERSHIP = lookupMethod(OFFER_CLASS, "membership");

  public record RoleProfile(long characterId, int roleClass, int roleLevel) {}

  private L078_FeatureLedgerLevelGuard() {}

  /** 读取账号名下指定角色的真实 characterId、职业与等级；不存在或参数非法时返回 {@code null}。 */
  public static RoleProfile loadRoleProfile(
      Connection connection, long accountId, long characterId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (accountId <= 0L || characterId <= 0L) {
      return null;
    }
    String sql =
        "SELECT id, class_id, COALESCE(level, 0) FROM game_character WHERE id = ? AND account_id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setLong(2, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new RoleProfile(rows.getLong(1), rows.getInt(2), rows.getInt(3));
      }
    }
  }

  /**
   * 供 {@code FeatureLedger.validatePurchase} 次日 1 行接线调用的事务内防线：
   * 返回 {@code null} 表示通过等级、职业与角色维度冷却校验；否则返回拒绝结果。
   */
  public static FeatureService.Result validateOfferInTx(
      Connection connection,
      Object offer,
      long accountId,
      long characterId,
      int cash,
      LocalDateTime now)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (offer == null) {
      return new FeatureService.Result(false, "NO_PRODUCT", "商品不存在", cash);
    }
    if (!OFFER_TYPE.isInstance(offer)) {
      throw new IllegalArgumentException("Expected CashShopCatalogPolicy.Offer instance");
    }
    if (readOnShelf(offer) != 1) {
      return new FeatureService.Result(false, "OFF_SHELF", "商品已下架", cash);
    }
    boolean membership = readMembership(offer);
    long resolvedCharId = 0L;
    int roleClass = 0;
    int roleLevel = 0;
    if (!membership || characterId > 0L) {
      RoleProfile profile = loadRoleProfile(connection, accountId, characterId);
      if (profile == null) {
        return new FeatureService.Result(false, "UNAVAILABLE", "角色不可用", cash);
      }
      resolvedCharId = profile.characterId();
      roleClass = profile.roleClass();
      roleLevel = profile.roleLevel();
    }
    LocalDateTime effectiveNow = now != null ? now : LocalDateTime.now(SERVER_ZONE);
    boolean available =
        invokeIsOfferAvailable(
            connection, offer, accountId, resolvedCharId, roleClass, roleLevel, effectiveNow);
    if (!available) {
      return new FeatureService.Result(false, "UNAVAILABLE", "商品不可用", cash);
    }
    return null;
  }

  /** 事务内按商品 ID 加载 Offer 并执行完整等级与角色冷却校验；放行返回 {@code null}。 */
  public static FeatureService.Result validatePurchaseInTx(
      Connection connection,
      FeatureDb db,
      long accountId,
      long characterId,
      String productId,
      int cash)
      throws SQLException {
    return validatePurchaseInTx(
        connection, db, accountId, characterId, productId, cash, LocalDateTime.now(SERVER_ZONE));
  }

  /** 事务内按商品 ID 与指定时钟加载 Offer 并执行完整等级与角色冷却校验；放行返回 {@code null}。 */
  public static FeatureService.Result validatePurchaseInTx(
      Connection connection,
      FeatureDb db,
      long accountId,
      long characterId,
      String productId,
      int cash,
      LocalDateTime now)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(db, "db");
    Object offer = invokeLoadOffer(db, connection, productId);
    return validateOfferInTx(connection, offer, accountId, characterId, cash, now);
  }

  /** 零侵入外围预检封装：在调用 {@code FeatureService.purchase} 前执行防线校验，不合规时零扣点券。 */
  public static FeatureService.Result guardedPurchase(
      FeatureService service, long accountId, long characterId, String productId) {
    return guardedPurchase(
        service, accountId, characterId, productId, LocalDateTime.now(SERVER_ZONE));
  }

  /** 零侵入外围预检封装（支持注入时钟便于冷却窗测试）：预检拒绝时直接返回失败结果且零扣点券。 */
  public static FeatureService.Result guardedPurchase(
      FeatureService service,
      long accountId,
      long characterId,
      String productId,
      LocalDateTime now) {
    Objects.requireNonNull(service, "service");
    FeatureDb db = service.db();
    try (Connection connection = db.database().open()) {
      int cash = readAccountCash(connection, accountId);
      FeatureService.Result failure =
          validatePurchaseInTx(connection, db, accountId, characterId, productId, cash, now);
      if (failure != null) {
        return failure;
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("L078 level/cooldown pre-check failed", sqlFailure);
    }
    return service.purchase(accountId, characterId, productId);
  }

  private static int readAccountCash(Connection connection, long accountId) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Object invokeLoadOffer(FeatureDb db, Connection connection, String productId)
      throws SQLException {
    return invokeSqlStatic(LOAD_OFFER, db, connection, productId);
  }

  private static boolean invokeIsOfferAvailable(
      Connection connection,
      Object offer,
      long accountId,
      long characterId,
      int roleClass,
      int roleLevel,
      LocalDateTime now)
      throws SQLException {
    Object result =
        invokeSqlStatic(
            IS_OFFER_AVAILABLE_8,
            connection,
            offer,
            accountId,
            characterId,
            roleClass,
            roleLevel,
            Boolean.TRUE,
            now);
    return Boolean.TRUE.equals(result);
  }

  private static int readOnShelf(Object offer) throws SQLException {
    return ((Number) invokeSqlInstance(OFFER_ON_SHELF, offer)).intValue();
  }

  private static boolean readMembership(Object offer) throws SQLException {
    return Boolean.TRUE.equals(invokeSqlInstance(OFFER_MEMBERSHIP, offer));
  }

  private static Class<?> lookupClass(String className) {
    try {
      return Class.forName(className);
    } catch (ClassNotFoundException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private static Method lookupMethod(String className, String name, Class<?>... parameterTypes) {
    try {
      Class<?> owner = Class.forName(className);
      Method method = owner.getDeclaredMethod(name, parameterTypes);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private static Object invokeSqlStatic(Method method, Object... args) throws SQLException {
    return invokeSql(method, null, args);
  }

  private static Object invokeSqlInstance(Method method, Object target, Object... args)
      throws SQLException {
    return invokeSql(method, target, args);
  }

  private static Object invokeSql(Method method, Object target, Object... args)
      throws SQLException {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      if (cause instanceof RuntimeException runtimeEx) {
        throw runtimeEx;
      }
      throw new IllegalStateException("CashShopCatalogPolicy reflective call failed", cause);
    } catch (IllegalAccessException ex) {
      throw new IllegalStateException("CashShopCatalogPolicy reflective access denied", ex);
    }
  }
}
