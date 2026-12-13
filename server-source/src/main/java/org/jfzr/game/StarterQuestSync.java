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
