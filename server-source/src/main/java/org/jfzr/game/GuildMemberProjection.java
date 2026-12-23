// 【模块职责】用业务库与在线会话投影公会名单的单个成员。
// 【上游入口与下游输出】GuildSync 提供成员，构造原有显示字段，不变更角色资料。
// 【线程模型与不变量】其他事件循环正处于选角时地图允许为空；记录保持原字段顺序。
// 【安全修改指南】调整成员显示后运行 ZenithGuildStageRegression 和公会装备原有回归。
package org.jfzr.game;

import static org.jfzr.game.GuildSync.m;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.session.Session;

final class GuildMemberProjection {
  private GuildMemberProjection() {}

  static Map<String, Object> fields(GameContext gameContext, GuildDao.Member inputMember) {
    Session clientSession =
        gameContext.sessions().all().stream()
            .filter(
                inputClientSession ->
                    (long) inputClientSession.characterId() == inputMember.character()
                        && inputClientSession.channel() != null
                        && inputClientSession.channel().isActive())
            .findFirst()
            .orElse(null);
    long attackPower = memberCombatPower(gameContext, inputMember);

    Map<String, Object> member =
        m(
            "OidPlayer",
            inputMember.oidPlayer(),
            "PlayerId",
            inputMember.name(),
            "ClassType",
            inputMember.classCode(),
            "Level",
            (long) inputMember.level(),
            "Grade",
            inputMember.grade(),
            "Title",
            inputMember.title(),
            "LatestLogOutTime",
            0L,
            "Joined",
            GuildSync.time(inputMember.joined()),
            "Memo",
            inputMember.memo(),
            "ChannelName",
            clientSession == null ? "" : gameContext.config().worldName(),
            "ChannelId",
            clientSession == null ? "" : "local-game",
            "CurrentStageId",
            GuildSync.memberStage(clientSession),
            "ReceivedSiegeReward",
            List.of(),
            "AttendedSiege",
            List.of(),
            "IsOnline",
            clientSession == null ? 0L : 1L,
            "IsParty",
            0L,
            "IsVillage",
            clientSession != null && clientSession.villageEntry() ? 1L : 0L);
    appendMemberProgress(member, inputMember, attackPower);
    return member;
  }

  private static void appendMemberProgress(
      Map<String, Object> member, GuildDao.Member inputMember, long attackPower) {
    member.putAll(
        m(
            "IsReturnee",
            0L,
            "PvpGradeNumber",
            0L,
            "Coin",
            inputMember.coin(),
            "ContributionPoint",
            inputMember.contribution(),
            "AttackPower",
            attackPower,
            "IsOvercome",
            0L,
            "BossPoint",
            0L,
            "WeeklyContributionWarPoint",
            0L,
            "SiegeCoin",
            0L,
            "TotalSiegePoint",
            0L,
            "WeeklySiegePoint",
            0L,
            "WeeklyDonateCoinForSiege",
            0L,
            "ReceivedDia",
            0L));
  }

  private static long memberCombatPower(GameContext gameContext, GuildDao.Member inputMember) {
    CharacterDao.Character character = gameContext.characters().findById(inputMember.character());
    if (character == null) {
      return 0L;
    }
    var stats = gameContext.playerStatuses().calculate(
        inputMember.classCode(), inputMember.level(), gameContext.equipment().snapshot(inputMember.character()));
    return (long) new StageCombatPowerCalculator(gameContext.database())
        .calculate(inputMember.classCode(), inputMember.level(), stats.values());
  }

}
