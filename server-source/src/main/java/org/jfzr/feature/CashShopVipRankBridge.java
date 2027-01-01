// 【模块职责】在商城真实点券扣款事务提交后安全写入 VIP 消费榜，隔离写榜失败不影响主事务。
// 【上游入口与下游输出】FeatureLedger、CashShopStore、P12EntitlementTransactions 事务提交后调用；写入 RankingPersistenceService。
// 【线程模型与不变量】仅在主扣款事务提交并释放连接后执行，超长幂等键经 SHA-256 归一化，写榜异常仅告警不抛出。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 DpsKnightsRankingArchiveRegression 与 LoopG11CashShopClosureRegression。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RankingPersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CashShopVipRankBridge {
  private static final Logger log = LoggerFactory.getLogger(CashShopVipRankBridge.class);
  private static final int MAX_TX_KEY_LEN = 128;

  private CashShopVipRankBridge() {}

  static void recordAfterCommit(
      Database db, long characterId, long cashSpent, String rawTxKey) {
    if (db == null || characterId <= 0L || characterId > Integer.MAX_VALUE || cashSpent <= 0L) {
      return;
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    recordAfterCommit(dao, (int) characterId, cashSpent, rawTxKey);
  }

  static void recordAfterCommit(
      P12WaveStateDao dao, int characterId, long cashSpent, String rawTxKey) {
    if (dao == null || characterId <= 0 || cashSpent <= 0L) {
      return;
    }
    String txKey = normalizeTxKey(rawTxKey);
    try {
      RankingPersistenceService.recordVipCashUsage(dao, characterId, "", cashSpent, txKey);
    } catch (RuntimeException failure) {
      log.warn(
          "[cashshop] VIP cash ranking write failed char={} amount={}: {}",
          characterId,
          cashSpent,
          failure.getMessage());
    }
  }

  static String normalizeTxKey(String rawTxKey) {
    if (rawTxKey == null) {
      return null;
    }
    String trimmed = rawTxKey.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.length() <= MAX_TX_KEY_LEN) {
      return trimmed;
    }
    return sha256Hex(trimmed);
  }

  private static String sha256Hex(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
        sb.append(Character.forDigit(b & 0xF, 16));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
