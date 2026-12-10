package org.jfzr.feature;

import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureService {
  private static final Logger log = LoggerFactory.getLogger(FeatureService.class);
  private final FeatureDb db;

  public FeatureService(FeatureDb var1) {
    this.db = var1;
  }

  public FeatureDb db() {
    return this.db;
  }

  public FeatureService.Result purchase(long var1, long var3, String var5) {
    if (!FeatureConfig.SHOP_ENABLED) return new Result(false, "DISABLED", "商城未启用", 0);
    if (db.soloEnabled()) {
      var product = db.product(var5);
      if (product != null && !"MEMBERSHIP".equalsIgnoreCase(product.category())) {
        return db.soloPurchase(var1, var3, var5);
      }
    }
    return FeatureLedger.purchase(db, var1, var3, var5);
  }

  static int parseDays(String var0) {
    try {
      int var1 = Integer.parseInt(var0 == null ? "" : var0.trim());
      return var1 > 0 ? var1 : 30;
    } catch (RuntimeException var2) {
      return 30;
    }
  }

  public FeatureService.Result claim(long var1, long var3, long var5) {
    FeatureDb.StorageRow var7 = this.db.storage(var3, true).stream().filter(var2 -> var2.id() == var5).findFirst().orElse(null);
    int var8 = var7 != null && "PLAYER".equals(var7.tab()) ? 2 : (var7 != null && "EVENT".equals(var7.tab()) ? 3 : 1);
    return this.claimWithChanges(var1, var3, var5, var8).result();
  }

  public FeatureService.ClaimResult claimWithChanges(long var1, long var3, long var5, int var7) {
    int var8 = this.db.cashPoint(var1);

    FeatureDb.ClaimTransfer var9;
    try {
      var9 = this.db.claimToInventory(var3, var5, var7);
    } catch (RuntimeException var13) {
      log.warn("[storage] claim rolled back char={} order={}: {}", new Object[]{var3, var5, var13.getMessage()});
      var9 = new FeatureDb.ClaimTransfer("TRANSFER_FAILED", List.of());
    }

    String var11 = var9.code();

    String var10 = switch (var11) {
      case "OK" -> "\u9886\u53d6\u6210\u529f";
      case "INVENTORY_FULL" -> "\u80cc\u5305\u5df2\u6ee1";
      case "ALREADY_RECEIVE" -> "\u7269\u54c1\u5df2\u9886\u53d6";
      default -> "\u4fdd\u5b58\u7bb1\u5185\u65e0\u6b64\u7269\u54c1";
    };
    log.info("[storage] claim char={} order={} result={} changedRows={}", new Object[]{var3, var5, var9.code(), var9.changes().size()});
    return new FeatureService.ClaimResult(new FeatureService.Result(var9.ok(), var9.code(), var10, var8), var9.changes());
  }

  public boolean dailyVip(long var1) {
    return dailyVip(var1, DailyGrants.now());
  }

  boolean dailyVip(long account, LocalDateTime now) {
    return FeatureConfig.VIP_DAILY && FeatureLedger.dailyVip(db, account, now);
  }

  public int grantStepRewards(long var1, int var3, List<Long> var4) {
    int var5 = 0;

    for (long var7 : var4) {
      for (int var9 = 1; var9 <= var3; var9++) {
        if (!this.db.rewardGranted(var7, var9)) {
          this.db.markReward(var7, var9);
          var5++;
        }
      }
    }

    if (var5 > 0) {
      log.info(
        "[vip] \u2605\u8d26\u53f7 {} \u7b2c {} \u6bb5\uff1a{} \u4e2a\u89d2\u8272 \u00d7 \u6bb5\u4f4d\u5956\u52b1\u767b\u8bb0\u5b8c\u6210\uff08\u5171 {} \u6761\uff09",
        new Object[]{var1, var3, var4.size(), var5}
      );
    }

    return var5;
  }

  public void extendMembership(long var1, int var3) {
    FeatureLedger.extend(db, var1, var3);
  }

  public static record ClaimResult(FeatureService.Result result, List<FeatureDb.InventoryChange> changes) {
  }

  public static record Result(boolean ok, String code, String message, int cashAfter) {
  }
}
