// 【模块职责】编排本地购买、仓储领取及会员奖励。
// 【上游入口与下游输出】FeatureHandler 提交账户、角色及商品，FeatureDb 和账本返回结果。
// 【线程模型与不变量】不从客户端价格生成扣款；仓储领取以数据库结果为准。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归已领、容量不足与钱包失败，禁止造默认成功。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureService {
  private static final Logger log = LoggerFactory.getLogger(FeatureService.class);
  private final FeatureDb db;

  public FeatureService(FeatureDb inputDb) {
    this.db = inputDb;
  }

  public FeatureDb db() {
    return this.db;
  }

  public FeatureService.Result purchase(long purchaseId, long inputPurchaseId, String purchaseKey) {
    if (!FeatureConfig.SHOP_ENABLED) {
      return new Result(false, "DISABLED", "商城未启用", 0);
    }

    if (db.soloEnabled()) {
      var product = db.product(purchaseKey);
      if (product != null && !"MEMBERSHIP".equalsIgnoreCase(product.category())) {
        return db.soloPurchase(purchaseId, inputPurchaseId, purchaseKey);
      }
    }
    return FeatureLedger.purchase(db, purchaseId, inputPurchaseId, purchaseKey);
  }

  static int parseDays(String daysKey) {
    try {
      int number = Integer.parseInt(daysKey == null ? "" : daysKey.trim());
      return number > 0 ? number : 30;
    } catch (RuntimeException runtimeException) {
      return 30;
    }
  }

  public FeatureService.Result claim(long claimId, long inputClaimId, long localClaimId) {
    FeatureDb.StorageRow storageRow =
        this.db.storage(inputClaimId, true).stream()
            .filter(inputStorageRow -> inputStorageRow.id() == localClaimId)
            .findFirst()
            .orElse(null);
    int number;
    if (storageRow != null && "PLAYER".equals(storageRow.tab())) {
      number = 2;
    } else {
      if (storageRow != null && "EVENT".equals(storageRow.tab())) {
        number = 3;
      } else {
        number = 1;
      }
    }

    return this.claimWithChanges(claimId, inputClaimId, localClaimId, number).result();
  }

  public FeatureService.ClaimResult claimWithChanges(
      long claimWithChangesId,
      long inputClaimWithChangesId,
      long localClaimWithChangesId,
      int claimWithChangesIndex) {
    int cashPoint = this.db.cashPoint(claimWithChangesId);

    FeatureDb.ClaimTransfer claimTransfer;
    try {
      claimTransfer =
          this.db.claimToInventory(
              inputClaimWithChangesId, localClaimWithChangesId, claimWithChangesIndex);
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[storage] claim rolled back char={} order={}: {}",
          new Object[] {
            inputClaimWithChangesId, localClaimWithChangesId, runtimeException.getMessage()
          });
      claimTransfer = new FeatureDb.ClaimTransfer("TRANSFER_FAILED", List.of());
    }

    String currentCode = claimTransfer.code();

    String text =
        switch (currentCode) {
          case "OK" -> "\u9886\u53d6\u6210\u529f";
          case "INVENTORY_FULL" -> "\u80cc\u5305\u5df2\u6ee1";
          case "ALREADY_RECEIVE" -> "\u7269\u54c1\u5df2\u9886\u53d6";
          default -> "\u4fdd\u5b58\u7bb1\u5185\u65e0\u6b64\u7269\u54c1";
        };
    log.info(
        "[storage] claim char={} order={} result={} changedRows={}",
        new Object[] {
          inputClaimWithChangesId,
          localClaimWithChangesId,
          claimTransfer.code(),
          claimTransfer.changes().size()
        });
    return new FeatureService.ClaimResult(
        new FeatureService.Result(claimTransfer.ok(), claimTransfer.code(), text, cashPoint),
        claimTransfer.changes());
  }

  public boolean dailyVip(long dailyVipId) {
    return dailyVip(dailyVipId, DailyGrants.now());
  }

  boolean dailyVip(long account, LocalDateTime now) {
    return FeatureConfig.VIP_DAILY && FeatureLedger.dailyVip(db, account, now);
  }

  boolean dailyVip(Connection connection, long account, LocalDateTime now) throws SQLException {
    return FeatureConfig.VIP_DAILY && FeatureLedger.dailyVipInTxn(connection, account, now);
  }

  public int grantStepRewards(long accountId, int lastStep, List<Long> characterIds) {
    int recorded = 0;
    for (long characterId : characterIds) {
      for (int step = 1; step <= lastStep; step++) {
        if (db.recordRewardIfNew(characterId, step)) {
          recorded++;
        }
      }
    }
    if (recorded > 0) {
      log.info("[vip] {} new role/step rewards recorded", recorded);
    }
    return recorded;
  }

  public void extendMembership(long extendMembershipId, int extendMembershipIndex) {
    FeatureLedger.extend(db, extendMembershipId, extendMembershipIndex);
  }

  public static record ClaimResult(
      FeatureService.Result result, List<FeatureDb.InventoryChange> changes) {}

  public static record Result(boolean ok, String code, String message, int cashAfter) {}
}
