/* 【模块职责】用纯内存合成会话逐项验证 MP 所属角色、投影边界、八个槽位和账号切换。
 * 【上游入口与下游输出】只需已编译的自有服务端；不建立连接，不读写账号数据库。
 * 【线程模型与不变量】单线程模拟顺序选角、切区、升级、回村、回选与断连。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不调用实战伤害或奖励路径；异常必须不污染先前余额。
 */

package org.jfzr.practice.zenith;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SessionManaRegression {
  private static int checks;
  private static final String LOGIN = "synthetic-mana";

  private SessionManaRegression() {}

  private static CharacterDao.Character role(long id, long owner, int slot, int level) {
    return new CharacterDao.Character(
        id, owner, slot, "synthetic-" + id, 1, level, 0L, 0L, 0L, null, null);
  }

  private static Session connection() {
    Session result = new Session("synthetic", null, Stage.GAME);
    result.account(LOGIN);
    return result;
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static void reject(Runnable attempt) {
    try {
      attempt.run();
    } catch (IllegalArgumentException | IllegalStateException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Unbound, invalid or foreign identity was accepted");
  }

  private static void checkActive(Session session, CharacterDao.Character role, double expected) {
    check(session.characterId() == role.id(), "character differs");
    check(session.combatPlayerMp() == expected, "incorrect combat MP");
    double displayed = session.sceneMp(session.account(), role, session.playerSerial());
    check(displayed == expected && session.combatPlayerMp() == expected, "projection modified MP");
  }

  private static void switches() {
    Session session = connection();
    var a = role(101, 21, 0, 1);
    var b = role(202, 21, 1, 1);
    session.selectCharacter(a);
    session.playerSerial(3);
    checkActive(session, a, -1.0);
    session.combatPlayerMp(13.0);
    session.selectCharacter(a);
    session.leaveStageRoom();
    session.villageEntry(true);
    checkActive(session, role(101, 21, 0, 3), 13.0);
    SessionSelectionSync.reset(session);
    reject(() -> session.sceneMp(LOGIN, a, 3));
    session.selectCharacter(b);
    session.playerSerial(4);
    checkActive(session, b, -1.0);
    session.combatPlayerMp(0.0);
    session.selectCharacter(a);
    session.playerSerial(5);
    checkActive(session, a, 13.0);
    session.selectCharacter(b);
    session.playerSerial(6);
    checkActive(session, b, 0.0);
    session.selectCharacter(a);
    session.playerSerial(7);
    checkActive(session, a, 13.0);
    Session fresh = connection();
    fresh.selectCharacter(a);
    fresh.playerSerial(7);
    checkActive(fresh, a, -1.0);
    checkActive(session, a, 13.0);
  }

  private static void invalidActors() {
    Session session = connection();
    var actor = role(77, 31, 4, 1);
    var other = role(78, 31, 2, 3);
    session.selectCharacter(actor);
    session.playerSerial(43);
    session.combatPlayerMp(18.5);
    reject(() -> session.selectCharacter(null));
    reject(() -> session.selectCharacter(role(0, 31, 3, 1)));
    reject(() -> session.selectCharacter(role(-7, 31, 5, 1)));
    reject(() -> session.selectCharacter(role(1L + Integer.MAX_VALUE, 31, 1, 1)));
    reject(() -> session.selectCharacter(role(78, 0, 3, 1)));
    reject(() -> session.selectCharacter(role(78, 31, -1, 1)));
    reject(() -> session.selectCharacter(role(78, 31, CharacterDao.MAX_ROLE_PER_ACCOUNT, 1)));
    reject(() -> session.selectCharacter(role(78, 32, 2, 1)));
    reject(() -> session.sceneMp("foreign", actor, 43));
    reject(() -> session.sceneMp(LOGIN, other, 43));
    reject(() -> session.sceneMp(LOGIN, role(77, 33, 4, 1), 43));
    reject(() -> session.sceneMp(LOGIN, actor, 56));
    reject(() -> session.sceneMp(LOGIN, actor, 0));
    checkActive(session, actor, 18.5);
    session.selectCharacter(other);
    session.playerSerial(44);
    checkActive(session, other, -1.0);
    session.selectCharacter(actor);
    session.playerSerial(45);
    checkActive(session, actor, 18.5);
  }

  private static void slotSwapPreservesManaByCharacterId() {
    Session session = connection();
    var charASlot0 = role(301, 41, 0, 10);
    var charBSlot1 = role(302, 41, 1, 12);
    session.selectCharacter(charASlot0);
    session.playerSerial(71);
    checkActive(session, charASlot0, -1.0);
    session.combatPlayerMp(44.5);
    checkActive(session, charASlot0, 44.5);

    // 返回选角，随后将角色 A 交换到槽位 1、角色 B 交换到槽位 0
    SessionSelectionSync.reset(session);
    reject(() -> session.sceneMp(LOGIN, charASlot0, 71));

    var charASlot1 = role(301, 41, 1, 10);
    var charBSlot0 = role(302, 41, 0, 12);
    session.selectCharacter(charASlot1);
    session.playerSerial(72);
    checkActive(session, charASlot1, 44.5);
    // sceneMp 按 characterId 校验，不受槽位变更影响
    check(
        session.sceneMp(LOGIN, role(301, 41, 2, 10), 72) == 44.5,
        "sceneMp 应按 characterId 返回准确蓝量");

    // 切到原槽位 0 的角色 B，不得继承角色 A 的蓝量
    session.selectCharacter(charBSlot0);
    session.playerSerial(73);
    checkActive(session, charBSlot0, -1.0);
    session.combatPlayerMp(22.0);

    // 再次切回槽位 1 的角色 A，蓝量仍准确保留
    session.selectCharacter(charASlot1);
    session.playerSerial(74);
    checkActive(session, charASlot1, 44.5);

    // revoke() 应清空按 characterId 缓存的蓝量，防止残留
    session.revoke();
    check(session.combatPlayerMp() == -1.0, "revoke() 后 combatPlayerMp 应重置为 -1.0");
    reject(() -> session.sceneMp(LOGIN, charASlot1, 74));
    session.selectCharacter(charASlot1);
    session.playerSerial(75);
    checkActive(session, charASlot1, -1.0);
  }

  private static void allSeats() {
    Session session = connection();
    for (int slot = 0; slot < CharacterDao.MAX_ROLE_PER_ACCOUNT; slot++) {
      var role = role(1000 + slot, 11, slot, 1);
      session.selectCharacter(role);
      session.playerSerial(90 + slot);
      checkActive(session, role, -1.0);
      session.combatPlayerMp(4.0 * slot);
    }
    for (int slot = CharacterDao.MAX_ROLE_PER_ACCOUNT - 1; slot >= 0; slot--) {
      SessionSelectionSync.reset(session);
      var role = role(1000 + slot, 11, slot, 8);
      session.selectCharacter(role);
      session.playerSerial(120 + slot);
      checkActive(session, role, 4.0 * slot);
    }
    var reused = role(2051, 11, 5, 1);
    session.selectCharacter(reused);
    session.playerSerial(146);
    checkActive(session, reused, -1.0);
    session.combatPlayerMp(68.0);
    session.account("different-synthetic");
    reject(() -> session.sceneMp(LOGIN, reused, 146));
    var other = role(501, 16, 5, 1);
    session.selectCharacter(other);
    session.playerSerial(157);
    checkActive(session, other, -1.0);
    session.combatPlayerMp(67.0);
    session.account(LOGIN);
    session.selectCharacter(reused);
    session.playerSerial(159);
    checkActive(session, reused, -1.0);
    session.combatPlayerMp(42.0);
    session.account(LOGIN);
    checkActive(session, reused, 42.0);
    session.accountId(9L);
    reject(() -> session.sceneMp(LOGIN, reused, 159));
    session.account("");
    reject(() -> session.selectCharacter(reused));
  }

  public static void main(String[] args) {
    switches();
    invalidActors();
    slotSwapPreservesManaByCharacterId();
    allSeats();
    System.out.println("SessionManaRegression: " + checks + " checks passed");
  }
}
