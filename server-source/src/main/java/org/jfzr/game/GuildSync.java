// 【模块职责】构造公会成员快照与公会同步帧。
// 【上游入口与下游输出】读取公会和活跃会话的快照；将成员资料交给公会编码器。
// 【线程模型与不变量】不同连接在同一时刻可能仍处选角阶段，尚无地图时发送空串，绝不改写会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改线字段后复跑 ZenithGuildStageRegression 和并行选角进图回归。
package org.jfzr.game;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;

public final class GuildSync {
  private GuildSync() {}

  public static Map<String, Object> dynamic(GameContext gameContext, long dynamicId) {
    org.jfzr.protocol.GameBatch.registerWardrobe(gameContext, dynamicId);
    return new GuildDao(gameContext.database()).dynamic(dynamicId);
  }

  public static Map<String, Object> publicData(GameContext gameContext, GuildDao.Guild inputGuild) {
    if (inputGuild == null) {
      return m(
          "OidGuild",
          0L,
          "GuildId",
          "",
          "Promotion",
          "",
          "GuildMasterId",
          "",
          "NumberOfGuildMember",
          0L,
          "MaxNumberOfGuildMember",
          0L,
          "Level",
          0L);
    } else {
      GuildDao guildDao = new GuildDao(gameContext.database());
      CharacterDao.Character character =
          inputGuild.master() > 0L ? gameContext.characters().findById(inputGuild.master()) : null;
      return m(
          "OidGuild",
          inputGuild.oid(),
          "GuildId",
          inputGuild.id(),
          "Promotion",
          inputGuild.promotion(),
          "GuildMasterId",
          character == null ? guildDao.rule("novice_master") : character.name(),
          "NumberOfGuildMember",
          (long) guildDao.members(inputGuild.oid()).size(),
          "MaxNumberOfGuildMember",
          (long) inputGuild.capacity(),
          "Level",
          (long) inputGuild.level());
    }
  }

  public static Map<String, Object> guild(GameContext ctx, GuildDao.Guild inputGuild) {
    var rows =
        inputGuild == null
            ? List.<Map<String, Object>>of()
            : new GuildDao(ctx.database())
                .members(inputGuild.oid()).stream()
                    .map(inputMember -> m("Value", member(ctx, inputMember)))
                    .toList();
    return guild(ctx, inputGuild, rows);
  }

  private static Map<String, Object> guild(
      GameContext gameContext, GuildDao.Guild inputGuild, List<Map<String, Object>> rows) {
    var progress =
        org.jfzr.feature.SoloGuildProgress.get(
            gameContext.database(), inputGuild == null ? 0 : inputGuild.oid());
    return m(
        "PublicData",
        publicData(gameContext, inputGuild),
        "TitleOfNotice",
        inputGuild == null ? "" : inputGuild.noticeTitle(),
        "ContentOfNotice",
        inputGuild == null ? "" : inputGuild.noticeContent(),
        "ModifiedDateTimeOfNotice",
        inputGuild == null ? 0L : time(inputGuild.noticeTime()),
        "NoticeWriterId",
        inputGuild == null ? "" : inputGuild.noticeWriter(),
        "MemberList",
        rows,
        "StageClearRecords",
        List.of(),
        "Skills",
        progress.wire(),
        "UsedSp",
        progress.spent(),
        "Xp",
        progress.xp(),
        "Dia",
        0L,
        "SkillExpirationTime",
        0L,
        "IsNoviceGuild",
        inputGuild != null && inputGuild.novice() ? 1L : 0L,
        "GuildCompetition",
        m("RatingPoint", 0L, "WarPoint", 0L),
        "Siege",
        m(
            "Point",
            0L,
            "AttackWinCount",
            0L,
            "DefenceWinCount",
            0L,
            "WeeklyDonateWarPoint",
            0L,
            "WeeklyDonateWarPointTime",
            0L),
        "GuildManagementAuthorityList",
        List.of(),
        "Buffs",
        List.of(),
        "HasSiegeZones",
        List.of());
  }

  static String memberStage(Session clientSession) {
    if (clientSession == null) {
      return "";
    }
    // Another event loop can be between selecting a character and entering a scene.
    return java.util.Objects.toString(clientSession.currentStage(), "");
  }

  public static Map<String, Object> member(GameContext gameContext, GuildDao.Member inputMember) {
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
            time(inputMember.joined()),
            "Memo",
            inputMember.memo(),
            "ChannelName",
            clientSession == null ? "" : gameContext.config().worldName(),
            "ChannelId",
            clientSession == null ? "" : "local-game",
            "CurrentStageId",
            memberStage(clientSession),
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
    long attackPower = 0L;
    CharacterDao.Character character = gameContext.characters().findById(inputMember.character());
    if (character != null) {
      Map lookup =
          gameContext
              .playerStatuses()
              .calculate(
                  inputMember.classCode(),
                  inputMember.level(),
                  gameContext.equipment().snapshot(inputMember.character()))
              .values();
      attackPower =
          (long)
              new StageCombatPowerCalculator(gameContext.database())
                  .calculate(inputMember.classCode(), inputMember.level(), lookup);
    }
    return attackPower;
  }

  public static Packet info(GameContext gameContext, Session clientSession) {
    GuildDao guildDao = new GuildDao(gameContext.database());
    guildDao.reconcile((long) clientSession.characterId());
    GuildDao.Guild currentGuild = guildDao.current((long) clientSession.characterId());
    return packet(
        21060,
        m("Result", currentGuild == null ? 1L : 0L, "MyGuild", guild(gameContext, currentGuild)));
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      GuildDao guildDao = new GuildDao(gameContext.database());
      GuildDao.Transition transition = guildDao.reconcile((long) clientSession.characterId());
      if (transition.changed() && transition.before() != null && transition.before().novice()) {
        CharacterDao.Character character =
            gameContext.characters().findById((long) clientSession.characterId());
        gameContext.sendRaw(
            clientSession,
            packet(
                10664,
                m(
                    "GuildId",
                    transition.before().id(),
                    "Result",
                    0L,
                    "BlockExpiration",
                    0L,
                    "IsNoviceGuild",
                    1L)));
        removed(
            gameContext,
            transition.before(),
            character.name(),
            (long) clientSession.characterId(),
            false);
      }

      org.jfzr.feature.SoloGuildProgress.attend(
          gameContext.database(), clientSession.characterId());
      snapshot(gameContext, clientSession, true);
    }
  }

  public static void snapshot(GameContext gameContext, Session clientSession, boolean enabled) {
    if (clientSession.characterId() > 0) {
      GuildDao guildDao = new GuildDao(gameContext.database());
      GuildDao.Guild currentGuild = guildDao.current((long) clientSession.characterId());
      var roster =
          currentGuild == null
              ? List.<Map<String, Object>>of()
              : guildDao.members(currentGuild.oid()).stream()
                  .map(inputMember -> m("Value", member(gameContext, inputMember)))
                  .toList();
      gameContext.sendRaw(
          clientSession,
          packet(
              21060,
              m(
                  "Result",
                  currentGuild == null ? 1L : 0L,
                  "MyGuild",
                  guild(gameContext, currentGuild, roster))));
      gameContext.sendRaw(clientSession, packet(34327, m("Step", 0L, "MemberList", List.of())));
      if (currentGuild != null) {
        gameContext.sendRaw(clientSession, packet(34327, m("Step", 1L, "MemberList", roster)));
      }

      gameContext.sendRaw(clientSession, packet(34327, m("Step", 2L, "MemberList", List.of())));
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (enabled && character != null && !clientSession.account().isBlank()) {
        gameContext.sendRaw(
            clientSession,
            new RoleBusinessFrames(gameContext)
                .byOpcode(
                    new RoleBusinessFrames(gameContext)
                        .snapshot(clientSession.account(), character, clientSession.villageEntry()),
                    15724));
      }

      floating(gameContext, clientSession, List.of(character == null ? "" : character.name()));
    }
  }

  public static void afterPacket(
      GameContext gameContext, Session clientSession, Packet inputPacket) {
    if (clientSession.characterId() > 0) {
      if (inputPacket.opcode() == 0xA425) {
        // Authoritative role-entry acknowledgement. Selection alone does not create a scene actor.
        org.jfzr.feature.SoloGuildProgress.attend(
            gameContext.database(), clientSession.characterId());
        return;
      }
      if (inputPacket.opcode() == 7641) {
        publish(gameContext, clientSession);
      } else {
        if (inputPacket.opcode() == 9317) {
          PacketReader packetReader = new PacketReader(inputPacket.body());
          QuestCodec.readString(packetReader);
          if (packetReader.u32() == 0L) {
            publish(gameContext, clientSession);
          }
        }
      }
    }
  }

  public static void refreshGuild(GameContext gameContext, long refreshGuildId) {
    var dao = new GuildDao(gameContext.database());
    for (Session member : gameContext.sessions().all()) {
      if (member.characterId() <= 0) {
        continue;
      }

      try {
        GuildDao.Guild guild = dao.current(member.characterId());
        if (guild != null && guild.oid() == refreshGuildId) {
          snapshot(gameContext, member, true);
        }

      } catch (RuntimeException ex) {
        org.slf4j.LoggerFactory.getLogger(GuildSync.class)
            .warn("Guild refresh deferred for one session", ex);
      }
    }
  }

  public static void floating(
      GameContext gameContext, Session clientSession, List<String> entries) {
    GuildDao guildDao = new GuildDao(gameContext.database());
    ArrayList currentEntries = new ArrayList();

    for (String text : entries) {
      long character = guildDao.character(text);
      CharacterDao.Character currentCharacter =
          character <= 0L ? null : gameContext.characters().findById(character);
      if (currentCharacter != null) {
        GuildDao.Guild currentGuild = guildDao.current(currentCharacter.id());
        GuildDao.Member currentMember =
            currentGuild == null
                ? null
                : guildDao.members(currentGuild.oid()).stream()
                    .filter(inputMember -> inputMember.character() == currentCharacter.id())
                    .findFirst()
                    .orElse(null);
        String displayGuildName;
        if (currentGuild == null) {
          displayGuildName = "";
        } else {
          if (currentGuild.novice()) {
            displayGuildName = guildDao.rule("novice_name");
          } else {
            displayGuildName = currentGuild.id();
          }
        }
        currentEntries.add(
            m(
                "Value",
                m(
                    "PlayerId",
                    text,
                    "GuildName",
                    displayGuildName,
                    "MemberNickName",
                    currentMember == null ? "" : currentMember.title())));
      }
    }

    gameContext.sendRaw(clientSession, packet(32185, m("PlayerList", currentEntries)));
  }

  public static void removed(
      GameContext gameContext,
      GuildDao.Guild inputGuild,
      String removedKey,
      long removedId,
      boolean enabled) {
    GuildDao guildDao = new GuildDao(gameContext.database());
    Map<String, Object> membershipFields;
    if (enabled) {
      membershipFields =
          m(
              "GuildId",
              inputGuild.id(),
              "ExpelleeId",
              removedKey,
              "MemberCountOfGuild",
              (long) guildDao.members(inputGuild.oid()).size(),
              "IsNoviceGuild",
              inputGuild.novice() ? 1L : 0L);
    } else {
      membershipFields =
          m(
              "GuildId",
              inputGuild.id(),
              "PlayerId",
              removedKey,
              "MemberCountOfGuild",
              (long) guildDao.members(inputGuild.oid()).size());
    }
    Packet currentPacket = packet(enabled ? 21371 : 17472, membershipFields);

    for (Session clientSession : gameContext.sessions().all()) {
      GuildDao.Guild currentGuild =
          clientSession.characterId() > 0
              ? guildDao.current((long) clientSession.characterId())
              : null;
      if ((long) clientSession.characterId() == removedId
          || currentGuild != null && currentGuild.oid() == inputGuild.oid()) {
        gameContext.sendRaw(clientSession, currentPacket);
      }
    }
  }

  public static Packet packet(int packetIndex, Map<String, Object> lookup) {
    return new Packet(packetIndex, GuildCodec.encode(packetIndex, lookup));
  }

  public static Map<String, Object> m(Object... arguments) {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (byte flag = 0; flag < arguments.length; flag += 2) {
      orderedLookup.put((String) arguments[flag], arguments[flag + 1]);
    }

    return orderedLookup;
  }

  private static long time(long timeId) {
    return timeId <= 0L
        ? 0L
        : LoginProtocolCodec.appleMicroseconds(
            LocalDateTime.ofEpochSecond(timeId, 0, ZoneOffset.UTC));
  }
}
