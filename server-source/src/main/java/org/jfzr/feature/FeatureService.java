package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureService {
  private static final Logger log = LoggerFactory.getLogger(FeatureService.class);
  private final FeatureDb db;
  private static final DateTimeFormatter EXPIRE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  public FeatureService(FeatureDb var1) {
    this.db = var1;
  }

  public FeatureDb db() {
    return this.db;
  }

  public FeatureService.Result purchase(long var1, long var3, String var5) {
    if (!FeatureConfig.SHOP_ENABLED) {
      return new FeatureService.Result(false, "DISABLED", "\u5546\u57ce\u672a\u542f\u7528", 0);
    } else {
      FeatureDb.Product var6 = this.db.product(var5);
      if (var6 == null) {
        return new FeatureService.Result(false, "NO_PRODUCT", "\u5546\u54c1\u4e0d\u5b58\u5728", this.db.cashPoint(var1));
      } else if (var6.onShelf() != 1) {
        return new FeatureService.Result(false, "OFF_SHELF", "\u5546\u54c1\u5df2\u4e0b\u67b6", this.db.cashPoint(var1));
      } else if(this.db.soloEnabled() && !"MEMBERSHIP".equalsIgnoreCase(var6.category())) {
        return this.db.soloPurchase(var1,var3,var5);
      } else {
        int var7 = this.db.cashPoint(var1);
        if (var7 <= 0) {
          return new FeatureService.Result(false, "NO_CASH", "\u70b9\u5238\u4e0d\u8db3", var7);
        } else if (var6.price() > var7) {
          return new FeatureService.Result(false, "NO_CASH", "\u70b9\u5238\u4e0d\u8db3", var7);
        } else if ("MEMBERSHIP".equalsIgnoreCase(var6.category())) {
          if (!this.db.deductCash(var1, var6.price())) {
            return new FeatureService.Result(false, "NO_CASH", "\u70b9\u5238\u4e0d\u8db3", this.db.cashPoint(var1));
          } else {
            int var10 = parseDays(var6.memo());
            this.extendMembership(var1, var10);
            int var11 = this.db.cashPoint(var1);
            this.db.logPurchase(var1, var3, var5, var6.price(), var11, "OK");
            log.info(
              "[shop] \u2605\u4f1a\u5458\u8d2d\u4e70\u6210\u529f account={} product={} +{}\u5929 \u4f59\u989d={}", new Object[]{var1, var5, var10, var11}
            );
            return new FeatureService.Result(true, "OK", "\u4f1a\u5458\u7eed\u8d39 " + var10 + " \u5929", var11);
          }
        } else {
          int var8 = this.db.storageStoredCount(var3);
          if (var8 >= FeatureConfig.STORAGE_CAP) {
            return new FeatureService.Result(false, "STORAGE_FULL", "\u4fdd\u5b58\u7bb1\u5df2\u6ee1", var7);
          } else if (var6.limit() > 0 && this.purchasedCount(var3, var5) >= var6.limit()) {
            return new FeatureService.Result(false, "LIMIT", "\u5df2\u8fbe\u9650\u8d2d", var7);
          } else if (!this.db.deductCash(var1, var6.price())) {
            return new FeatureService.Result(false, "NO_CASH", "\u70b9\u5238\u4e0d\u8db3", this.db.cashPoint(var1));
          } else {
            this.db.addStorage(var3, var6.itemRowId(), var6.itemId(), var6.productId());
            int var9 = this.db.cashPoint(var1);
            this.db.logPurchase(var1, var3, var5, var6.price(), var9, "OK");
            log.info(
              "[shop] \u2605\u8d2d\u4e70\u6210\u529f account={} char={} product={} price={} \u4f59\u989d={} \u4fdd\u5b58\u7bb1={}/{}",
              new Object[]{var1, var3, var5, var6.price(), var9, this.db.storageStoredCount(var3), FeatureConfig.STORAGE_CAP}
            );
            return new FeatureService.Result(true, "OK", "\u8d2d\u4e70\u6210\u529f", var9);
          }
        }
      }
    }
  }

  private static int parseDays(String var0) {
    try {
      int var1 = Integer.parseInt(var0 == null ? "" : var0.trim());
      return var1 > 0 ? var1 : 30;
    } catch (RuntimeException var2) {
      return 30;
    }
  }

  private int purchasedCount(long var1, String var3) {
    try {
      int var7;
      try (
        Connection var4 = this.db.database().open();
        PreparedStatement var5 = var4.prepareStatement("SELECT count(*) FROM cash_purchase_log WHERE character_id=? AND product_id=? AND result='OK'");
      ) {
        var5.setLong(1, var1);
        var5.setString(2, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next() ? var6.getInt(1) : 0;
        }
      }

      return var7;
    } catch (Exception var15) {
      return 0;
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
    if (!FeatureConfig.VIP_DAILY) {
      return false;
    } else {
      LocalDateTime var3 = LocalDateTime.now();
      LocalDate var4 = var3.toLocalDate();
      if (var3.toLocalTime().isBefore(LocalTime.of(6, 0))) {
        var4 = var4.minusDays(1L);
      }

      String var5 = var4.toString();
      FeatureDb.Vip var6 = this.db.vip(var1);
      if (var5.equals(var6.lastDaily())) {
        return false;
      } else {
        int var7 = FeatureConfig.DAILY_VIP_POINT;
        int var8 = var7;
        boolean var9 = false;
        String var10 = this.db.nobleTicket(var1);
        if (var10 != null && !var10.isBlank()) {
          try {
            LocalDateTime var11 = FeaturePackets.parseExpire(var10);
            if (var11 != null && var11.isAfter(var3)) {
              var8 = var7 * 2;
              var9 = true;
            }
          } catch (RuntimeException var15) {
          }
        }

        int var16 = FeatureConfig.VIP_POINT_CAP;
        if (var6.point() >= (long)var16) {
          log.info("[vip] \u2605\u8d26\u53f7 {} \u79ef\u5206\u5df2\u8fbe\u4e0a\u9650 {}\uff0c\u672c\u6b21\u4e0d\u53d1\u653e", var1, var16);
          return false;
        } else {
          long var12 = var6.point() + (long)var8;
          int var14 = FeatureConfig.stepFor(var12);
          this.db.saveVip(new FeatureDb.Vip(var1, var12, var14, var5, var6.membershipExpire()));
          log.info(
            "[vip] \u2605\u8d26\u53f7 {} \u6bcf\u65e5\u767b\u5f55 +{} \u79ef\u5206{} \u21d2 {}\uff08\u7b2c {} \u6bb5{}\uff09",
            new Object[]{
              var1,
              var8,
              var9 ? "\uff08\u8d35\u65cf\u52a0\u901f\u5238\u00d72\uff09" : "",
              var12,
              var14,
              var14 > var6.step() ? "\uff0c\u6bb5\u4f4d\u63d0\u5347" : ""
            }
          );
          return true;
        }
      }
    }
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
    FeatureDb.Vip var4 = this.db.vip(var1);
    LocalDateTime var5 = LocalDateTime.now().withNano(0);
    String var6 = var4.membershipExpire();
    if (var6 != null && !var6.isBlank()) {
      try {
        LocalDateTime var7 = FeaturePackets.parseExpire(var6);
        if (var7 != null && var7.isAfter(var5)) {
          var5 = var7;
        }
      } catch (RuntimeException var8) {
      }
    }

    String var9 = var5.plusDays((long)var3).format(EXPIRE_FMT);
    this.db.saveVip(new FeatureDb.Vip(var1, var4.point(), var4.step(), var4.lastDaily(), var9));
    log.info("[vip] \u2605\u4f1a\u5458\u7eed\u8d39 {} \u5929 \u21d2 \u5230\u671f {}", var3, var9);
  }

  public static record ClaimResult(FeatureService.Result result, List<FeatureDb.InventoryChange> changes) {
  }

  public static record Result(boolean ok, String code, String message, int cashAfter) {
  }
}
