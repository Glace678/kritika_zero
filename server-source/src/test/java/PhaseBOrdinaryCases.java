// 【模块职责】集中 PhaseB 自有普通业务定向回归的入口路由，测试基座只负责资源和私有库生命周期。
// 【上下游】复用既有回归和真实内存会话；每个模式仍执行原先同一用例。
// 【不变量】没有目标模式时原综合入口照常执行，故障和清理不改变。
// 【复核】逐一旧新执行可运行普通模式，不以自有内存回归冒充原游戏联机。
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;

final class PhaseBOrdinaryCases {
  private PhaseBOrdinaryCases() {}

  static boolean runTargeted(String mode, GameContext ctx, GameHandler handler,
      Session session, EmbeddedChannel channel, Database db) throws Exception {
    if (mode.equals("--ordinary-quest-death-batch") || mode.startsWith("--ordinary-quest-death-mixed-")) {
      PhaseBStageReplayRegression.copyStaticTables(db,
          List.of("NpcCondition", "quest_category_zh", "character_quest_counter",
              "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo"), false);
      if (mode.equals("--ordinary-quest-death-batch")) {
        org.jfzr.game.QuestDeathBatchRegression.run(ctx, session, db);
      } else {
        org.jfzr.game.QuestDeathBatchRegression.mixed(ctx, session, db, mode.substring("--ordinary-quest-death-mixed-".length()));
      }
      return true;
    }
    if (mode.startsWith("--ordinary-wardrobe-")) {
      org.jfzr.feature.WardrobeCommitRegression.run(mode, ctx, session, channel, db);
      return true;
    }
    if ("--ordinary-guild-application".equals(mode)) {
      PhaseBStageReplayRegression.copyStaticTables(db,
          List.of("guild_application", "guild_invitation"), false);
      org.jfzr.game.ZenithGuildStageRegression.applicationRoute(
          ctx, handler, session, db, () -> PhaseBStageReplayRegression.drainOpcodes(channel));
      return true;
    }
    if ("--ordinary-roster-wardrobe-views".equals(mode)) {
      PhaseBOrdinaryBusinessViews.rosterAndWardrobe(ctx, db);
      return true;
    }
    if ("--ordinary-guild-disband-views".equals(mode)) {
      PhaseBOrdinaryBusinessViews.guild(ctx, handler, session, channel, db);
      return true;
    }
    if ("--ordinary-quest-restored-views".equals(mode)) {
      PhaseBOrdinaryBusinessViews.quests(ctx, session, channel, db);
      return true;
    }
    if ("--ordinary-village-projection".equals(mode)) {
      org.jfzr.handler.TownVillageProjectionCases.run(ctx, handler, session, channel, db);
      return true;
    }
    if ("--ordinary-clear-read-retry".equals(mode)) {
      StageClearPublicationCases.verify(handler, session, channel, db);
      System.out.println("PASS ordinary role-read failure, credit, and replay; checks="
          + PhaseBStageReplayRegression.checkCount());
      return true;
    }
    if ("--ordinary-login-catalog".equals(mode)) {
      PhaseBStageReplayRegression.testDynamicFrames(ctx, handler, session, channel);
      return true;
    }
    if ("--ordinary-combat-hp-reset".equals(mode)) {
      PhaseBStageReplayRegression.testDeathHpResetAndTownSelfHeal(ctx, handler, session, channel, db);
      return true;
    }
    if (mode.startsWith("--ordinary-cross-stage-atomic-")) {
      PhaseBCrossStageAtomicityCases.run(mode, handler, session, channel, db);
      return true;
    }
    if (mode.startsWith("--ordinary-warp-")) {
      warp(mode, handler, session, channel, db);
      return true;
    }
    return false;
  }

  private static void warp(String mode, GameHandler handler, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    StageWarpPresenceCases.testStepInWarpGate(handler, session, channel, db);
    switch (mode) {
      case "--ordinary-warp-order" -> StageWarpPresenceCases.gateExitOrder(handler, session, channel);
      case "--ordinary-warp-retry" -> StageWarpPresenceCases.gatePersistenceRetry(handler, session, channel, db);
      case "--ordinary-warp-cross" ->
          PhaseBStageReplayRegression.testCrossMapWarpGate(handler, session, channel, db);
      default -> throw new IllegalArgumentException("unknown ordinary gate check");
    }
    System.out.println("PASS ordinary warp state checks=" + PhaseBStageReplayRegression.checkCount());
  }
}
