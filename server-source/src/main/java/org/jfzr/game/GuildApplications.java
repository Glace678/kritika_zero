// 【模块职责】处理公会邀请、入会申请、审批和申请名单。
// 【上游入口与下游输出】GuildHandler 传入已选中的角色；GuildDao 落盘，接收者仍按原公会和角色选择。
// 【线程模型与不变量】申请列表只有本公会管理者能看到；其余只收到拒绝结果和空列表。
// 【安全修改指南】不要改变原有操作码、成员等级、邀请回执或公会切换时机。
package org.jfzr.game;

import static org.jfzr.game.GuildSync.number;
import static org.jfzr.game.GuildSync.text;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class GuildApplications {
  private final GameContext ctx;
  private final GuildDao dao;

  GuildApplications(GameContext ctx, GuildDao dao) {
    this.ctx = ctx;
    this.dao = dao;
  }

  void inviteGuildMember(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change localChange =
        this.dao.invite(
            characterId,
            text(lookup, "GuildId"),
            text(lookup, "InviterId"),
            text(lookup, "InviteeId"));
    GuildDao.Member member =
        localChange.guild() == null
            ? null
            : this.dao.members(localChange.guild().oid()).stream()
                .filter(inputMember -> inputMember.character() == characterId)
                .findFirst()
                .orElse(null);
    Packet currentPacket =
        GuildSync.packet(
            14307,
            GuildSync.m(
                "GuildId",
                text(lookup, "GuildId"),
                "OidGuild",
                localChange.guild() == null ? 0L : localChange.guild().oid(),
                "InviterId",
                text(lookup, "InviterId"),
                "OidInviter",
                member == null ? 0L : member.oidPlayer(),
                "InviteeId",
                text(lookup, "InviteeId"),
                "Result",
                (long) localChange.result(),
                "BlockExpiration",
                0L));
    this.ctx.sendRaw(clientSession, currentPacket);
    if (localChange.changed()) {
      for (Session localClientSession : this.ctx.sessions().all()) {
        if ((long) localClientSession.characterId() == localChange.target()) {
          this.ctx.sendRaw(localClientSession, currentPacket);
        }
      }
    }
  }

  void decideMembershipApplication(
      Session clientSession, long characterId, Map<String, Object> lookup, int handleIndex) {
    boolean enabled = handleIndex == 33255;
    GuildDao.Change decision =
        this.dao.approve(
            characterId, text(lookup, "GuildId"), number(lookup, "OidTargetPlayer"), enabled);
    if (enabled) {
      GuildSync.send(ctx,
          clientSession,
          63803,
          GuildSync.m(
              "GuildId",
              text(lookup, "GuildId"),
              "Result",
              (long) decision.result(),
              "IsForTargetUser",
              0L,
              "IsNoviceGuild",
              0L));
      if (decision.changed()) {
        for (Session target : this.ctx.sessions().all()) {
          if ((long) target.characterId() == decision.target()) {
            GuildSync.send(ctx,
                target,
                63803,
                GuildSync.m(
                    "GuildId",
                    text(lookup, "GuildId"),
                    "Result",
                    0L,
                    "IsForTargetUser",
                    1L,
                    "IsNoviceGuild",
                    0L));
            GuildSync.snapshot(this.ctx, target, true);
          }
        }
      }
    } else {
      GuildSync.send(ctx,
          clientSession,
          33600,
          GuildSync.m("GuildId", text(lookup, "GuildId"), "Result", (long) decision.result()));
    }

    if (decision.changed()) {
      this.notifyApplicants(decision.guild());
      GuildSync.refreshGuild(this.ctx, decision.guild().oid());
    }
  }

  void answerGuildInvitation(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    boolean currentEnabled = number(lookup, "Result") == 7L;
    GuildDao.Change invitation =
        this.dao.acceptInvite(
            characterId,
            text(lookup, "GuildId"),
            number(lookup, "OidGuild"),
            text(lookup, "InviterId"),
            number(lookup, "OidInviter"),
            text(lookup, "InviteeId"),
            currentEnabled);
    GuildDao.Member member3 =
        invitation.guild() == null
            ? null
            : this.dao.members(invitation.guild().oid()).stream()
                .filter(member4 -> member4.character() == characterId)
                .findFirst()
                .orElse(null);
    if (member3 == null) {
      member3 =
          new GuildDao.Member(
              characterId,
              0L,
              actor.name(),
              actor.level(),
              this.ctx.classCodeOf(actor.classId()),
              "NORMAL",
              "",
              "",
              0L,
              0L,
              0L,
              characterId);
    }

    Packet localPacket =
        GuildSync.packet(
            2091,
            GuildSync.m(
                "GuildId",
                text(lookup, "GuildId"),
                "InviterId",
                text(lookup, "InviterId"),
                "InviteeMember",
                GuildSync.member(this.ctx, member3),
                "Result",
                (long) invitation.result(),
                "BlockExpiration",
                0L));
    this.ctx.sendRaw(clientSession, localPacket);
    long character2 = this.dao.character(text(lookup, "InviterId"));

    for (Session inviterSession : this.ctx.sessions().all()) {
      if ((long) inviterSession.characterId() == character2) {
        this.ctx.sendRaw(inviterSession, localPacket);
      }
    }

    if (invitation.changed() && currentEnabled) {
      GuildSync.snapshot(this.ctx, clientSession, true);
      GuildSync.refreshGuild(this.ctx, invitation.guild().oid());
    }
  }

  void submitGuildApplication(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change application =
        this.dao.apply(
            characterId,
            number(lookup, "OidGuild"),
            text(lookup, "TargetGuildID"),
            text(lookup, "Memo"));
    GuildSync.send(ctx,
        clientSession,
        59755,
        GuildSync.m(
            "Result",
            (long) application.result(),
            "OidGuild",
            application.guild() == null ? 0L : application.guild().oid(),
            "GuildId",
            application.guild() == null ? text(lookup, "TargetGuildID") : application.guild().id(),
            "BlockExpiration",
            0L));
    if (application.changed()) {
      this.notifyApplicants(application.guild());
    }
  }

  void publishGuildApplicants(Session clientSession, Map<String, Object> lookup) {
    this.applicants(clientSession, text(lookup, "GuildId"));
  }

  void cancelGuildApplication(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Guild guild3 = this.dao.find(number(lookup, "OidGuild"), text(lookup, "GuildId"));
    int cancel =
        this.dao.cancel(characterId, number(lookup, "OidGuild"), text(lookup, "GuildId"));
    GuildSync.send(ctx, clientSession, 30280, GuildSync.m("Result", (long) cancel));
    if (guild3 != null && cancel == 0) {
      this.notifyApplicants(guild3);
    }
  }

  private void applicants(Session clientSession, String applicantsKey) {
    var guild = dao.current(clientSession.characterId());
    if (guild == null || guild.novice() || !guild.id().equals(applicantsKey)) {
      sendApplicants(clientSession, 1L, List.of());
      return;
    }
    var reviewer = dao.members(guild.oid()).stream()
        .filter(member -> member.character() == clientSession.characterId())
        .findFirst().orElse(null);
    if (reviewer == null || !List.of("MASTER", "MANAGER").contains(reviewer.grade())) {
      sendApplicants(clientSession, 1L, List.of());
      return;
    }
    var rows = dao.applicants(guild.oid()).stream().map(GuildApplications::applicantRow).toList();
    sendApplicants(clientSession, 0L, rows);
  }

  private void sendApplicants(Session recipient, long result, List<?> rows) {
    GuildSync.send(ctx, recipient, 48053, GuildSync.m("Result", result, "ApplicantList", rows));
  }

  private static Map<String, Object> applicantRow(GuildDao.Applicant applicant) {
    return GuildSync.m("Value", GuildSync.m(
        "OidPlayer", applicant.oidPlayer(), "PlayerId", applicant.name(),
        "ClassType", applicant.classCode(), "Level", (long) applicant.level(),
        "Message", applicant.memo(), "IsOvercome", 0L));
  }

  private void notifyApplicants(GuildDao.Guild inputGuild) {
    for (Session clientSession : this.ctx.sessions().all()) {
      if (clientSession.characterId() > 0) {
        GuildDao.Guild currentGuild = this.dao.current((long) clientSession.characterId());
        if (currentGuild != null && currentGuild.oid() == inputGuild.oid()) {
          this.applicants(clientSession, inputGuild.id());
        }
      }
    }
  }

}
