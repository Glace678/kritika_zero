/* 【模块职责】辨认独立的召唤讨伐次数与限定关卡；未获服务端召唤归属证据前不允许普通击杀代替。
 * 【上游入口与下游输出】QuestDao 读取 NpcCondition；QuestRuntimeDao 和只读诊断读取同一任务规则树。
 * 【线程模型与不变量】不可变纯值，无任务号或可变角色缓存；召唤计数不写入普通 ID 目标或客户端字段。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增形状必须核实原表和召唤实例来源，再跑 QuestSummonRegression。
 */

package org.jfzr.world.quest;

import java.util.List;
import java.util.Optional;
import org.jfzr.data.dao.QuestRulesDao;

public record QuestSummonRequirement(int count, String approvedStage) {
  public static final String FIELD = "SummonNpcHuntingCount";
  private static final String NPC = "Apple::StaticDatabase::Quest::Condition::NpcCondition";

  public QuestSummonRequirement {
    if (count <= 0 || !singleStage(approvedStage)) {
      throw new IllegalArgumentException("Expected a positive summon count and a single approved stage");
    }
  }

  private static boolean singleStage(String value) {
    return value != null && !value.isBlank() && value.indexOf('|') < 0 && value.indexOf(0) < 0;
  }

  /** Only call for a row with absent Type, Key and Value. Empty ordinary fields are not SQL NULL. */
  public static Optional<QuestSummonRequirement> read(String amount, String stage) {
    if (amount == null || !singleStage(stage) || !amount.matches("[1-9][0-9]*") || amount.length() > 10) {
      return Optional.empty();
    }
    long parsed = Long.parseLong(amount);
    if (parsed > Integer.MAX_VALUE) {
      return Optional.empty();
    }
    return Optional.of(new QuestSummonRequirement((int) parsed, stage));
  }

  /** No broad match on a stage or an NPC: other missions can require a specific ID in this same stage. */
  public static Optional<QuestSummonRequirement> find(QuestRulesDao.Rule rule) {
    List<QuestRulesDao.Value> entries = rule.complete().child("NpcConditions").children();
    if (entries.size() != 1) {
      return Optional.empty();
    }
    var target = entries.getFirst();
    var amount = target.child(FIELD);
    var stages = target.child("ApprovedStages");
    if (!target.type().equals(NPC) || !target.name().equals("item") || target.children().size() != 2
        || !amount.type().equals("uint32") || !amount.children().isEmpty()
        || !stages.type().equals("array") || stages.children().size() != 1) {
      return Optional.empty();
    }
    var stage = stages.children().getFirst();
    if (!stage.name().equals("item") || !stage.type().equals("wstring") || !stage.children().isEmpty()) {
      return Optional.empty();
    }
    return read(amount.text(), stage.text());
  }

  public static boolean unresolved(QuestRulesDao.Rule rule) {
    return find(rule).isPresent();
  }
}
