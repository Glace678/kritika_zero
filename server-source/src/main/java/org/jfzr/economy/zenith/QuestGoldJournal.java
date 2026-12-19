/*
 * 【模块职责】把普通任务已经过秤的正金币奖励记入统一双录账。
 * 【上游入口与下游输出】QuestRuntimeDao 在真实完成事务内调用；对应虚拟世界科目 system:quest。
 * 【线程模型与不变量】每一角色、任务、周期仅有一次普通完成；实读钱包与收据后才记账。
 * 【安全修改指南】不用于接取、批处理、经验或道具；禁止把协议回包当作资产收据。
 */
package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;

public final class QuestGoldJournal {
  public record Receipt(long owner, String quest, String cycle, long before, long after) {}

  private QuestGoldJournal() {}

  public static void record(Connection connection, Receipt receipt) throws SQLException {
    long gold = Math.subtractExact(receipt.after(), receipt.before());
    String wallet = "SELECT count(*) FROM game_character WHERE id=? AND typeof(gold)='integer' AND gold=?";
    String completion = """
        SELECT count(*) FROM character_quest_reward_event
        WHERE character_id=? AND quest_id=? AND cycle=? AND event='COMPLETE'
        """;
    if (gold <= 0 || scalar(connection, wallet, receipt.owner(), receipt.after()) != 1
        || scalar(connection, completion, receipt.owner(), receipt.quest(), receipt.cycle()) != 1) {
      throw new SQLException("Missing committed quest gold or its ordinary completion receipt");
    }

    // Length prefix keeps quest IDs and cycles unambiguous, independent of punctuation in source IDs.
    String key = "quest:ordinary-gold:" + receipt.owner() + ":" + receipt.quest().length() + ":"
        + receipt.quest() + ":" + receipt.cycle();
    var journal = new UnifiedGameLedgerRepository(connection, 0x0138, key);
    journal.grant(receipt.owner(), "quest", "GOLD", 0, gold, receipt.after());
  }
}
