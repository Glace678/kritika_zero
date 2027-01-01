// 【模块职责】处理公会邀请、入会申请、审批和申请名单。
// 【上游入口与下游输出】GuildHandler 传入已选中的角色；GuildDao 落盘，接收者仍按原公会和角色选择。
// 【线程模型与不变量】申请列表只有本公会管理者能看到；其余只收到拒绝结果和空列表。
// 【安全修改指南】不要改变原有操作码、成员等级、邀请回执或公会切换时机。
package org.jfzr.game;

import static org.jfzr.game.GuildSync.number;
import static org.jfzr.game.GuildSync.text;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L074_SocialEnforcementGuard;
import org.jfzr.session.Session;

final class GuildApplications {
  static final long APPLY_NOTIFY_COOLDOWN_NANOS = Duration.ofSeconds(5).toNanos();
  static final int MAX_NOTIFY_TRACKED = 4096;

  private record ApplyNotifyKey(long guildOid, long characterId) {}

  private final GameContext ctx;
  private final GuildDao dao;
  private final LinkedHashMap<ApplyNotifyKey, Long> applyNotifyStamps =
      new LinkedHashMap<>(64, 0.75f, true);

  GuildApplications(GameContext ctx, GuildDao dao) {
    this.ctx = ctx;
    this.dao = dao;
  }

  void inviteGuildMember(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    long inviteeCharId =
        resolveActiveCharacterIdByName(this.ctx.database(), text(lookup, "InviteeId"));
    if (!L074_SocialEnforcementGuard.checkCanInteract(
            this.ctx.database(), characterId, inviteeCharId)
        .isAllowed()) {
      return;
    }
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

  private static long resolveActiveCharacterIdByName(Database db, String name) {
    if (db == null || name == null || name.isBlank()) {
      return 0L;
    }
    String sql =
        "SELECT id FROM game_character WHERE name=? "
            + "AND (delete_at IS NULL OR trim(delete_at)='') ORDER BY id DESC LIMIT 1";
    try (var conn = db.open();
        var ps = conn.prepareStatement(sql)) {
      ps.setString(1, name.trim());
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    } catch (Exception ex) {
      return 0L;
    }
  }

  void decideMembershipApplication(
      Session session, long characterId, Map<String, Object> request, int opcode) {
    String guild = text(request, "GuildId");
    boolean approve = opcode == 33255;
    var decision = dao.approve(characterId, guild, number(request, "OidTargetPlayer"), approve);
    if (approve) {
      sendApproval(session, guild, decision.result(), 0L);
    } else {
      GuildSync.send(ctx, session, 33600, GuildSync.m("GuildId", guild, "Result", (long) decision.result()));
    }
    if (!decision.changed()) {
      return;
    }
    if (approve) {
      notifyNewMember(decision.target(), guild);
    }
    notifyApplicants(decision.guild());
    GuildSync.refreshGuild(ctx, decision.guild().oid());
  }

  private void notifyNewMember(long characterId, String guild) {
    for (Session target : ctx.sessions().all()) {
      if (target.characterId() == characterId) {
        sendApproval(target, guild, 0L, 1L);
        GuildSync.snapshot(ctx, target, true);
      }
    }
  }

  private void sendApproval(Session target, String guild, long result, long forTarget) {
    GuildSync.send(ctx, target, 63803, GuildSync.m("GuildId", guild, "Result", result,
        "IsForTargetUser", forTarget, "IsNoviceGuild", 0L));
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
    var member = invitedMember(invitation.guild(), characterId, actor);

    Packet localPacket =
        GuildSync.packet(
            2091,
            GuildSync.m(
                "GuildId",
                text(lookup, "GuildId"),
                "InviterId",
                text(lookup, "InviterId"),
                "InviteeMember",
                GuildSync.member(this.ctx, member),
                "Result",
                (long) invitation.result(),
                "BlockExpiration",
                0L));
    this.ctx.sendRaw(clientSession, localPacket);
    if (!invitation.changed()) {
      return;
    }
    long inviterId = invitation.target();
    if (inviterId > 0L) {
      for (Session inviterSession : this.ctx.sessions().all()) {
        if ((long) inviterSession.characterId() == inviterId) {
          this.ctx.sendRaw(inviterSession, localPacket);
        }
      }
    }

    if (currentEnabled) {
      GuildSync.snapshot(this.ctx, clientSession, true);
      GuildSync.refreshGuild(this.ctx, invitation.guild().oid());
    }
  }

  private GuildDao.Member invitedMember(
      GuildDao.Guild guild, long characterId, CharacterDao.Character actor) {
    if (guild != null) {
      for (var member : dao.members(guild.oid())) {
        if (member.character() == characterId) {
          return member;
        }
      }
    }
    return new GuildDao.Member(characterId, 0L, actor.name(), actor.level(), ctx.classCodeOf(actor.classId()),
        "NORMAL", "", "", 0L, 0L, 0L, characterId);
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
    if (application.changed()
        && allowApplyNotify(application.guild().oid(), characterId, System.nanoTime())) {
      this.notifyApplicants(application.guild());
    }
  }

  boolean allowApplyNotify(long guildOid, long characterId, long now) {
    var key = new ApplyNotifyKey(guildOid, characterId);
    synchronized (applyNotifyStamps) {
      Long last = applyNotifyStamps.get(key);
      if (last != null && now - last < APPLY_NOTIFY_COOLDOWN_NANOS) {
        return false;
      }
      evictExpiredOrOldest(now);
      applyNotifyStamps.put(key, now);
      return true;
    }
  }

  private void evictExpiredOrOldest(long now) {
    if (applyNotifyStamps.size() < MAX_NOTIFY_TRACKED) {
      return;
    }
    applyNotifyStamps.entrySet().removeIf(e -> now - e.getValue() >= APPLY_NOTIFY_COOLDOWN_NANOS);
    if (applyNotifyStamps.size() < MAX_NOTIFY_TRACKED) {
      return;
    }
    var oldest = applyNotifyStamps.entrySet().iterator();
    if (oldest.hasNext()) {
      oldest.next();
      oldest.remove();
    }
  }

  void publishGuildApplicants(Session clientSession, Map<String, Object> lookup) {
    this.applicants(clientSession, text(lookup, "GuildId"));
  }

  void cancelGuildApplication(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change cancelled =
        this.dao.cancel(characterId, number(lookup, "OidGuild"), text(lookup, "GuildId"));
    GuildSync.send(ctx, clientSession, 30280, GuildSync.m("Result", (long) cancelled.result()));
    if (cancelled.changed() && cancelled.guild() != null) {
      this.notifyApplicants(cancelled.guild());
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
    if (reviewer == null
        || !dao.hasAuthority(guild.oid(), reviewer.grade(), GuildDao.AUTH_KEY_RECRUIT)) {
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
    var reviewers = new HashSet<Long>();
    for (GuildDao.Member member : this.dao.members(inputGuild.oid())) {
      if (this.dao.hasAuthority(inputGuild.oid(), member.grade(), GuildDao.AUTH_KEY_RECRUIT)) {
        reviewers.add(member.character());
      }
    }
    if (reviewers.isEmpty()) {
      return;
    }
    var targets = new ArrayList<Session>();
    for (Session clientSession : this.ctx.sessions().all()) {
      if (clientSession.characterId() > 0 && reviewers.contains((long) clientSession.characterId())) {
        targets.add(clientSession);
      }
    }
    if (targets.isEmpty()) {
      return;
    }
    var rows =
        this.dao.applicants(inputGuild.oid()).stream()
            .map(GuildApplications::applicantRow)
            .toList();
    for (Session target : targets) {
      sendApplicants(target, 0L, rows);
    }
  }

}
