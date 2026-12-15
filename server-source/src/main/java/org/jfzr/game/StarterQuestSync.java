// 【模块职责】判断新角色默认任务是否可在入口过渡中自动接受。
// 【上游入口与下游输出】GameHandler 触发；连接 game_character、ClassInfo 等判断，再走 QuestRuntimeDao。
// 【线程模型与不变量】仍使用正常接受事务的角色、等级及前置验证；不由入口重复授予。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更默认任务时覆盖已有任务、历史完成与合法初次进入。

package org.jfzr.game;

import java.sql.SQLException;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.session.Session;

/** Only the class-configured opening quest. Retry after normal level-ups, not through a bypass. */
public final class StarterQuestSync {
  private StarterQuestSync() {}

  public static boolean eligibleTransition(GameContext ctx, Session session) {
    long id = session.characterId();
    if (id <= 0 || ctx.quests().managedMainQuestId(id) != null) {
      return false;
    }

    final String quest;
    try (var connection = ctx.database().open();
        var findGameCharacter =
            connection.prepareStatement(
                "SELECT ci.DefaultQuest FROM game_character ch JOIN ClassInfo ci ON"
                    + " CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND"
                    + " length(ci.DefaultQuest)>0 AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_history h WHERE h.character_id=ch.id AND"
                    + " h.quest_id=ci.DefaultQuest) AND NOT EXISTS(SELECT 1 FROM character_quest cq"
                    + " WHERE cq.character_id=ch.id AND cq.quest_id=ci.DefaultQuest AND"
                    + " cq.state<>'AVAILABLE') ORDER BY ci.row_id LIMIT 1")) {
      findGameCharacter.setLong(1, id);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        quest = rows.getString(1);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot load starter-quest configuration", sqlFailure);
    }
    var runtime = new QuestRuntimeDao(ctx.database());
    // Uses the same class/level/predecessor checks and transaction as a normal acceptance.
    var outcome = runtime.accept(id, quest);
    if (!outcome.ok()) {
      return false;
    }
    // e.g. level 1 vs a minimum level of 3; do not bypass it
    if (outcome.changed()) {
      runtime.reconcileStarterTutorial(
          id, quest, session.dungeonRunId(), session.currentStage(), session.dungeonDifficulty());
    }

    return true;
  }
}
