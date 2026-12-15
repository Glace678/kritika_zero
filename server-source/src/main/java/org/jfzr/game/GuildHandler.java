// 【模块职责】分发公会创建、邀请、申请和成员操作。
// 【上游入口与下游输出】GameHandler 转入 GuildCodec 已声明请求，由 GuildDao 按角色执行并同步。
// 【线程模型与不变量】当前角色不存在时消化该公会请求而不执行业务；成员权限由服务路径校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增公会操作需核对协议字段与成员权限，不以显示名当成员凭证。

package org.jfzr.game;

import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;

public final class GuildHandler {
  private final GameContext ctx;
  private final GuildDao dao;

  public GuildHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.dao = new GuildDao(this.ctx.database());
  }

  public boolean handle(Session clientSession, int handleIndex, byte[] payload) {
    if (!GuildCodec.REQUESTS.contains(handleIndex)) {
      return false;
    } else if (clientSession.characterId() <= 0) {
      return true;
    } else {
      Map lookup = GuildCodec.request(handleIndex, payload);
      long characterId = (long) clientSession.characterId();
      CharacterDao.Character actor = this.ctx.characters().findById(characterId);
      if (actor == null) {
        return true;
      }

      this.dao.reconcile(characterId);
      dispatchGuildRequest(clientSession, handleIndex, lookup, characterId, actor);
      return true;
    }
  }

  private void dispatchGuildRequest(
      Session clientSession,
      int opcode,
      Map<String, Object> lookup,
      long characterId,
      CharacterDao.Character actor) {
    switch (opcode) {
      case 4224 -> createGuild(clientSession, characterId, lookup, actor);
      case 5589 -> delegateGuildMaster(clientSession, characterId, lookup);
      case 5767 -> inviteGuildMember(clientSession, characterId, lookup);
      case 10952 -> publishFloatingGuild(clientSession, lookup, actor);
      case 14256, 33255 -> decideMembershipApplication(clientSession, characterId, lookup, opcode);
      case 16180 -> updateMemberMemo(clientSession, characterId, lookup);
      case 17947 -> updateMemberGrade(clientSession, characterId, lookup, actor);
      case 20947 -> publishGuildMemos(clientSession, characterId);
      case 25565, 28561 -> editGuildNoticeOrPromotion(clientSession, characterId, lookup, opcode);
      case 30322 -> answerGuildInvitation(clientSession, characterId, lookup, actor);
      case 38596 -> submitGuildApplication(clientSession, characterId, lookup);
      case 40135 -> disbandGuild(clientSession, characterId, lookup);
      case 41007 -> publishGuildApplicants(clientSession, lookup);
      case 42501 -> publishGuildSnapshot(clientSession);
      case 46106 -> expelGuildMember(clientSession, characterId, lookup);
      case 49769 -> queryGuildAvailability(clientSession, characterId, lookup);
      case 54617 -> cancelGuildApplication(clientSession, characterId, lookup);
      case 58391 -> leaveGuild(clientSession, characterId, lookup, actor);
      case 65315 -> searchGuilds(clientSession, lookup);
      default -> throw new IllegalStateException("Unowned guild request");
    }
  }

  private void createGuild(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    CharacterDao.Character character = actor;
    GuildDao.Change change =
        this.dao.create(characterId, string(lookup, "GuildId"), string(lookup, "Promotion"));
    this.send(
        clientSession,
        10184,
        GuildSync.m(
            "Result",
            (long) change.result(),
            "GuildId",
            string(lookup, "GuildId"),
            "BlockExpiration",
            0L,
            "MyGuild",
            GuildSync.guild(this.ctx, change.result() == 0 ? change.guild() : null)));
    if (change.changed()) {
      CharacterDao.Character currentCharacter = this.ctx.characters().findById(characterId);
      if (currentCharacter == null) {
        return;
      }

      this.ctx.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  currentCharacter.name(), 3, currentCharacter.gold(), character.gold(), 0)));
      GuildSync.snapshot(this.ctx, clientSession, true);
    }
  }

  private void delegateGuildMaster(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change currentChange =
        this.dao.delegate(
            characterId,
            string(lookup, "GuildId"),
            string(lookup, "CurrentGuildMasterId"),
            string(lookup, "NewGuildMasterId"));
    this.send(
        clientSession,
        32941,
        GuildSync.m(
            "GuildId",
            string(lookup, "GuildId"),
            "CurrentMasterId",
            string(lookup, "CurrentGuildMasterId"),
            "NewMasterId",
            string(lookup, "NewGuildMasterId"),
            "Result",
            currentChange.result() == 0 ? "SUCCESS" : "NOT_HAVE_PERMISSION"));
    if (currentChange.changed()) {
      Packet packet =
          GuildSync.packet(
              15682,
              GuildSync.m(
                  "GuildId",
                  string(lookup, "GuildId"),
                  "CurrentMasterId",
                  string(lookup, "CurrentGuildMasterId"),
                  "NewMasterId",
                  string(lookup, "NewGuildMasterId"),
                  "Grade",
                  3L));

      for (Session currentClientSession : this.ctx.sessions().all()) {
        GuildDao.Guild currentGuild =
            currentClientSession.characterId() > 0
                ? this.dao.current((long) currentClientSession.characterId())
                : null;
        if (currentGuild != null && currentGuild.oid() == currentChange.guild().oid()) {
          this.ctx.sendRaw(currentClientSession, packet);
        }
      }

      GuildSync.refreshGuild(this.ctx, currentChange.guild().oid());
    }
  }

  private void inviteGuildMember(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change localChange =
        this.dao.invite(
            characterId,
            string(lookup, "GuildId"),
            string(lookup, "InviterId"),
            string(lookup, "InviteeId"));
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
                string(lookup, "GuildId"),
                "OidGuild",
                localChange.guild() == null ? 0L : localChange.guild().oid(),
                "InviterId",
                string(lookup, "InviterId"),
                "OidInviter",
                member == null ? 0L : member.oidPlayer(),
                "InviteeId",
                string(lookup, "InviteeId"),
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

  private void publishFloatingGuild(
      Session clientSession, Map<String, Object> lookup, CharacterDao.Character actor) {
    String currentString = string(lookup, "PlayerId");
    GuildSync.floating(
        this.ctx, clientSession, List.of(currentString.isBlank() ? actor.name() : currentString));
  }

  private void decideMembershipApplication(
      Session clientSession, long characterId, Map<String, Object> lookup, int handleIndex) {
    boolean enabled = handleIndex == 33255;
    GuildDao.Change change2 =
        this.dao.approve(
            characterId, string(lookup, "GuildId"), number(lookup, "OidTargetPlayer"), enabled);
    if (enabled) {
      this.send(
          clientSession,
          63803,
          GuildSync.m(
              "GuildId",
              string(lookup, "GuildId"),
              "Result",
              (long) change2.result(),
              "IsForTargetUser",
              0L,
              "IsNoviceGuild",
              0L));
      if (change2.changed()) {
        for (Session clientSession2 : this.ctx.sessions().all()) {
          if ((long) clientSession2.characterId() == change2.target()) {
            this.send(
                clientSession2,
                63803,
                GuildSync.m(
                    "GuildId",
                    string(lookup, "GuildId"),
                    "Result",
                    0L,
                    "IsForTargetUser",
                    1L,
                    "IsNoviceGuild",
                    0L));
            GuildSync.snapshot(this.ctx, clientSession2, true);
          }
        }
      }
    } else {
      this.send(
          clientSession,
          33600,
          GuildSync.m("GuildId", string(lookup, "GuildId"), "Result", (long) change2.result()));
    }

    if (change2.changed()) {
      this.notifyApplicants(change2.guild());
      GuildSync.refreshGuild(this.ctx, change2.guild().oid());
    }
  }

  private void updateMemberMemo(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change change3 =
        this.dao.edit(
            characterId,
            string(lookup, "GuildId"),
            string(lookup, "TargetPlayerID"),
            "memo",
            string(lookup, "Memo"),
            "");
    GuildDao.Member currentMember =
        change3.guild() == null
            ? null
            : this.dao.members(change3.guild().oid()).stream()
                .filter(localMember -> localMember.character() == change3.target())
                .findFirst()
                .orElse(null);
    this.send(
        clientSession,
        38447,
        GuildSync.m(
            "Result",
            (long) change3.result(),
            "TargetId",
            string(lookup, "TargetPlayerID"),
            "TargetOidPlayer",
            currentMember == null ? 0L : currentMember.oidPlayer(),
            "Memo",
            string(lookup, "Memo"),
            "BlockExpiration",
            0L));
    if (change3.changed()) {
      GuildSync.refreshGuild(this.ctx, change3.guild().oid());
    }
  }

  private void updateMemberGrade(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    String text =
        switch ((int) number(lookup, "Grade")) {
          case 2 -> "MANAGER";
          case 3 -> "NORMAL";
          default -> "";
        };
    GuildDao.Change change4 =
        this.dao.edit(
            characterId,
            string(lookup, "GuildId"),
            string(lookup, "TargetPlayerId"),
            "grade",
            text,
            string(lookup, "Title"));
    this.send(
        clientSession,
        41093,
        GuildSync.m(
            "RequesterId",
            actor.name(),
            "Result",
            (long) change4.result(),
            "BlockReason",
            "",
            "BlockExpiration",
            0L));
    if (change4.changed()) {
      GuildSync.refreshGuild(this.ctx, change4.guild().oid());
    }
  }

  private void publishGuildMemos(Session clientSession, long characterId) {
    GuildDao.Guild localGuild = this.dao.current(characterId);
    this.send(clientSession, 20878, GuildSync.m("Step", 0L, "MemoList", List.of()));
    if (localGuild != null) {
      this.send(
          clientSession,
          20878,
          GuildSync.m(
              "Step",
              1L,
              "MemoList",
              this.dao.members(localGuild.oid()).stream()
                  .map(member2 -> GuildSync.m("Key", member2.oidPlayer(), "Value", member2.memo()))
                  .toList()));
    }

    this.send(clientSession, 20878, GuildSync.m("Step", 2L, "MemoList", List.of()));
  }

  private void editGuildNoticeOrPromotion(
      Session clientSession, long characterId, Map<String, Object> lookup, int handleIndex) {
    GuildDao.Change change5 =
        this.dao.edit(
            characterId,
            string(lookup, "GuildId"),
            "",
            handleIndex == 28561 ? "notice" : "promotion",
            string(lookup, handleIndex == 28561 ? "Title" : "Promotion"),
            handleIndex == 28561 ? string(lookup, "Content") : "");
    this.send(
        clientSession,
        handleIndex == 28561 ? '\ue8c4' : '\u9371',
        GuildSync.m("Result", (long) change5.result(), "BlockReason", "", "BlockExpiration", 0L));
    if (change5.changed()) {
      GuildSync.refreshGuild(this.ctx, change5.guild().oid());
    }
  }

  private void answerGuildInvitation(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    boolean currentEnabled = number(lookup, "Result") == 7L;
    GuildDao.Change change6 =
        this.dao.acceptInvite(
            characterId,
            string(lookup, "GuildId"),
            number(lookup, "OidGuild"),
            string(lookup, "InviterId"),
            number(lookup, "OidInviter"),
            string(lookup, "InviteeId"),
            currentEnabled);
    GuildDao.Member member3 =
        change6.guild() == null
            ? null
            : this.dao.members(change6.guild().oid()).stream()
                .filter(member4 -> member4.character() == characterId)
                .findFirst()
                .orElse(null);
    CharacterDao.Character localCharacter = actor;
    if (member3 == null) {
      member3 =
          new GuildDao.Member(
              characterId,
              0L,
              localCharacter.name(),
              localCharacter.level(),
              this.ctx.classCodeOf(localCharacter.classId()),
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
                string(lookup, "GuildId"),
                "InviterId",
                string(lookup, "InviterId"),
                "InviteeMember",
                GuildSync.member(this.ctx, member3),
                "Result",
                (long) change6.result(),
                "BlockExpiration",
                0L));
    this.ctx.sendRaw(clientSession, localPacket);
    long character2 = this.dao.character(string(lookup, "InviterId"));

    for (Session clientSession3 : this.ctx.sessions().all()) {
      if ((long) clientSession3.characterId() == character2) {
        this.ctx.sendRaw(clientSession3, localPacket);
      }
    }

    if (change6.changed() && currentEnabled) {
      GuildSync.snapshot(this.ctx, clientSession, true);
      GuildSync.refreshGuild(this.ctx, change6.guild().oid());
    }
  }

  private void submitGuildApplication(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change change7 =
        this.dao.apply(
            characterId,
            number(lookup, "OidGuild"),
            string(lookup, "TargetGuildID"),
            string(lookup, "Memo"));
    this.send(
        clientSession,
        59755,
        GuildSync.m(
            "Result",
            (long) change7.result(),
            "OidGuild",
            change7.guild() == null ? 0L : change7.guild().oid(),
            "GuildId",
            change7.guild() == null ? string(lookup, "TargetGuildID") : change7.guild().id(),
            "BlockExpiration",
            0L));
    if (change7.changed()) {
      this.notifyApplicants(change7.guild());
    }
  }

  private void disbandGuild(Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Guild guild2 = this.dao.current(characterId);
    List entries = guild2 == null ? List.of() : this.dao.members(guild2.oid());
    GuildDao.Change change8 = this.dao.breakup(characterId, string(lookup, "GuildId"));
    this.send(clientSession, 12395, GuildSync.m("Result", (long) change8.result()));
    if (change8.changed()) {
      for (GuildDao.Member member5 :
          (java.lang.Iterable<GuildDao.Member>) (java.lang.Iterable<?>) (entries)) {
        GuildSync.removed(this.ctx, guild2, member5.name(), member5.character(), false);

        for (Session clientSession4 : this.ctx.sessions().all()) {
          if ((long) clientSession4.characterId() == member5.character()) {
            GuildSync.snapshot(this.ctx, clientSession4, true);
          }
        }
      }
    }
  }

  private void publishGuildApplicants(Session clientSession, Map<String, Object> lookup) {
    this.applicants(clientSession, string(lookup, "GuildId"));
  }

  private void publishGuildSnapshot(Session clientSession) {
    GuildSync.snapshot(this.ctx, clientSession, false);
  }

  private void expelGuildMember(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change change9 =
        this.dao.kick(characterId, string(lookup, "GuildId"), string(lookup, "ExpelleeId"));
    this.send(
        clientSession, 3479, GuildSync.m("Result", (long) change9.result(), "BlockExpiration", 0L));
    if (change9.changed()) {
      GuildSync.removed(
          this.ctx, change9.guild(), string(lookup, "ExpelleeId"), change9.target(), true);

      for (Session clientSession5 : this.ctx.sessions().all()) {
        if ((long) clientSession5.characterId() == change9.target()) {
          GuildSync.snapshot(this.ctx, clientSession5, true);
        }
      }

      GuildSync.refreshGuild(this.ctx, change9.guild().oid());
    }
  }

  private void queryGuildAvailability(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    this.send(
        clientSession,
        1135,
        GuildSync.m(
            "Result", (long) this.dao.available(characterId, string(lookup, "TargetGuildID"))));
  }

  private void cancelGuildApplication(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Guild guild3 = this.dao.find(number(lookup, "OidGuild"), string(lookup, "GuildId"));
    int cancel =
        this.dao.cancel(characterId, number(lookup, "OidGuild"), string(lookup, "GuildId"));
    this.send(clientSession, 30280, GuildSync.m("Result", (long) cancel));
    if (guild3 != null && cancel == 0) {
      this.notifyApplicants(guild3);
    }
  }

  private void leaveGuild(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    GuildDao.Change change10 = this.dao.leave(characterId, string(lookup, "GuildId"));
    this.send(
        clientSession,
        10664,
        GuildSync.m(
            "GuildId",
            string(lookup, "GuildId"),
            "Result",
            (long) change10.result(),
            "BlockExpiration",
            0L,
            "IsNoviceGuild",
            change10.guild() != null && change10.guild().novice() ? 1L : 0L));
    if (change10.changed()) {
      GuildSync.removed(this.ctx, change10.guild(), actor.name(), characterId, false);
      GuildSync.snapshot(this.ctx, clientSession, true);
      GuildSync.refreshGuild(this.ctx, change10.guild().oid());
    }
  }

  private void searchGuilds(Session clientSession, Map<String, Object> lookup) {
    List currentEntries =
        this.dao.search(
            string(lookup, "SearchWord"),
            (int) number(lookup, "SearchType"),
            (int) number(lookup, "MinimumLevel"),
            (int) number(lookup, "MaximumLevel"),
            (int) number(lookup, "AlignType"));
    this.send(
        clientSession,
        24556,
        GuildSync.m(
            "Result",
            0L,
            "GuildList",
            currentEntries.stream()
                .map(
                    value ->
                        GuildSync.m(
                            "Value", GuildSync.publicData(this.ctx, (GuildDao.Guild) value)))
                .toList()));
  }

  private void applicants(Session clientSession, String applicantsKey) {
    GuildDao.Guild currentGuild = this.dao.current((long) clientSession.characterId());
    GuildDao.Member member =
        currentGuild == null
            ? null
            : this.dao.members(currentGuild.oid()).stream()
                .filter(
                    inputMember -> inputMember.character() == (long) clientSession.characterId())
                .findFirst()
                .orElse(null);
    boolean enabled =
        currentGuild != null
            && !currentGuild.novice()
            && currentGuild.id().equals(applicantsKey)
            && member != null
            && List.of("MASTER", "MANAGER").contains(member.grade());
    this.send(
        clientSession,
        48053,
        GuildSync.m(
            "Result",
            enabled ? 0L : 1L,
            "ApplicantList",
            enabled
                ? this.dao.applicants(currentGuild.oid()).stream()
                    .map(
                        applicant ->
                            GuildSync.m(
                                "Value",
                                GuildSync.m(
                                    "OidPlayer",
                                    applicant.oidPlayer(),
                                    "PlayerId",
                                    applicant.name(),
                                    "ClassType",
                                    applicant.classCode(),
                                    "Level",
                                    (long) applicant.level(),
                                    "Message",
                                    applicant.memo(),
                                    "IsOvercome",
                                    0L)))
                    .toList()
                : List.of()));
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

  private void send(Session clientSession, int sendIndex, Map<String, Object> lookup) {
    this.ctx.sendRaw(clientSession, GuildSync.packet(sendIndex, lookup));
  }

  private static String string(Map<String, Object> lookup, String stringKey) {
    return (String) lookup.get(stringKey);
  }

  private static long number(Map<String, Object> lookup, String numberKey) {
    return ((Number) lookup.get(numberKey)).longValue();
  }
}
