package org.jfzr.protocol;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

/**
 * Session-scoped auxiliary quest title/slot/tier synchronization (zero static WeakHashMap leak).
 */
public final class QuestAuxiliarySync {
  private QuestAuxiliarySync() {}

  public static boolean markPublished(Session session, String key) {
    if (session == null || key == null || key.isEmpty() || session.isClosed()) {
      return false;
    }
    return session.publishedQuestAuxiliaries().add(key);
  }

  public static boolean isPublished(Session session, String key) {
    return session != null && key != null && session.publishedQuestAuxiliaries().contains(key);
  }

  public static void reset(Session session) {
    if (session != null) {
      session.publishedQuestAuxiliaries().clear();
    }
  }

  public static int publishedCount(Session session) {
    return session == null ? 0 : session.publishedQuestAuxiliaries().size();
  }

  static void restoredUnlocks(Session session, long characterId, Collection<String> slots) {
    if (session == null || slots == null) return;
    Set<String> published = session.publishedQuestAuxiliaries();
    for (String slot : slots) {
      published.add(characterId + ":slot:" + slot);
    }
  }

  public static void publish(GameContext context, Session session) {
    if (session == null || session.characterId() <= 0) return;
    QuestAuxiliaryDao dao = new QuestAuxiliaryDao(context.database());
    Set<String> published = session.publishedQuestAuxiliaries();

    for (QuestAuxiliaryDao.Title title : dao.titles(session.characterId(), "")) {
      String key = session.characterId() + ":title:" + title.oid();
      if (published.add(key)) {
        context.sendPacket(session, new Packet(9141, QuestAuxiliaryCodec.activeTitle(title)));
      }
    }

    for (Map.Entry<String, Integer> entry : dao.unlocked(session.characterId()).entrySet()) {
      String key = session.characterId() + ":slot:" + entry.getKey();
      if (published.add(key)) {
        context.sendPacket(
            session, new Packet(62302, QuestAuxiliaryCodec.unlocked(entry.getValue())));
      }
    }

    CharacterDao.Character character = context.characters().findById(session.characterId());
    if (character != null) {
      long tierAtk = dao.statuses(character.id()).getOrDefault("TierAttackPower", 0L);
      String tierKey = character.id() + ":tier:" + tierAtk;
      if (published.add(tierKey)) {
        context.sendRaw(
            session,
            new Packet(
                9317, ProgressionSync.playerInfo(character.name(), 27, tierAtk, tierAtk, 0)));
        ActorEquipmentStatusSync.publish(context, session);
      }
    }
  }
}
