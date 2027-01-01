/* 【模块职责】向当前角色补发已学习技能的等级快照。
 * 【上游入口与下游输出】ClassPromotionSync 和 ProgressionSync 调用；读取 SkillGrowthDao 与 promotion.skill_tab_index，发 0x1AA5。
 * 【线程模型与不变量】核对当前角色和非零角色序号；只发布存档，不改变等级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整页签映射后用 p4_feature_completion_e2e.py 验证已有技能重登。
 */

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class SkillGrowthSync {
  private SkillGrowthSync() {}

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0 && clientSession.playerSerial() != 0) {
      int number = resolveSkillTabIndex(gameContext, clientSession.characterId());
      new SkillGrowthDao(gameContext.database())
          .learned((long) clientSession.characterId())
          .forEach(
              (publishKey, inputNumber) ->
                  gameContext.sendPacket(
                      clientSession,
                      new Packet(
                          6821,
                          ClassPromotionSync.skillLevel(
                              gameContext.database(),
                              (long) clientSession.characterId(),
                              publishKey,
                              inputNumber,
                              clientSession.playerSerial(),
                              number))));
    }
  }

  public static int resolveSkillTabIndex(GameContext gameContext, int characterId) {
    try (Connection conn = gameContext.database().open()) {
      P12ProgressionMiscService.SkillTabState state =
          P12ProgressionMiscService.loadSkillTabState(conn, characterId);
      if (state.extendSkillTab()) {
        return state.selectedTabIndex();
      }
      if (!TradeModels.tableExists(conn, "gameplay_setting")) {
        return 0;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read active skill tab failed", failure);
    }
    String configured = gameContext.stageInfos().optionalSetting("promotion.skill_tab_index");
    return configured == null ? 0 : Integer.parseInt(configured);
  }
}
