// 【模块职责】构造公会成员快照与公会同步帧。
// 【上游入口与下游输出】读取公会和活跃会话的快照；将成员资料交给公会编码器。
// 【线程模型与不变量】不同连接在同一时刻可能仍处选角阶段，尚无地图时发送空串，绝不改写会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改线字段后复跑 ZenithGuildStageRegression 和并行选角进图回归。
package org.jfzr.game;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import org.jfzr.pvp.GuildExpeditionService;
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
          (long) guildDao.memberCount(inputGuild.oid()),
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
    GuildExpeditionService.GuildSiegeSnapshot siege =
        GuildExpeditionService.readGuildSiegeSnapshot(
            gameContext.database(), inputGuild == null ? 0L : inputGuild.oid());
    List<Map<String, Object>> occupiedZones =
        siege.occupiedZones().stream().map(zone -> m("Value", zone)).toList();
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
            siege.point(),
            "AttackWinCount",
            siege.attackWinCount(),
            "DefenceWinCount",
            siege.defenceWinCount(),
            "WeeklyDonateWarPoint",
            siege.weeklyDonateWarPoint(),
            "WeeklyDonateWarPointTime",
            time(siege.weeklyDonateWarPointTime())),
        "GuildManagementAuthorityList",
        List.of(),
        "Buffs",
        List.of(),
        "HasSiegeZones",
        occupiedZones);
  }

  static String memberStage(Session clientSession) {
    if (clientSession == null) {
      return "";
    }
    // Another event loop can be between selecting a character and entering a scene.
    return java.util.Objects.toString(clientSession.currentStage(), "");
  }

  public static Map<String, Object> member(GameContext context, GuildDao.Member member) {
    Map<String, Object> fields = GuildMemberProjection.fields(context, member);
    GuildExpeditionService.MemberSiegeSnapshot siege =
        GuildExpeditionService.readMemberSiegeSnapshot(
            context.database(), member.guild(), member.character());
    fields.put(
        "ReceivedSiegeReward",
        siege.receivedRewards().stream()
            .map(entry -> m("Key", (long) entry.zoneId(), "Value", time(entry.timestampSec())))
            .toList());
    fields.put(
        "AttendedSiege",
        siege.attendedZones().stream()
            .map(entry -> m("Key", (long) entry.zoneId(), "Value", time(entry.timestampSec())))
            .toList());
    fields.put("SiegeCoin", siege.siegeCoin());
    fields.put("TotalSiegePoint", siege.totalSiegePoint());
    fields.put("WeeklySiegePoint", siege.weeklySiegePoint());
    fields.put("WeeklyDonateCoinForSiege", siege.weeklyDonateCoin());
    return fields;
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

  public static void afterPacket(GameContext context, Session session, Packet packet) {
    if (session.characterId() <= 0) {
      return;
    }
    switch (packet.opcode()) {
      case 0xA425 -> {
        // Selection alone does not create a scene actor; attendance starts after role entry.
        org.jfzr.feature.SoloGuildProgress.attend(context.database(), session.characterId());
      }
      case 7641 -> publish(context, session);
      case 9317 -> {
        var reader = new PacketReader(packet.body());
        QuestCodec.readString(reader);
        if (reader.u32() == 0L) {
          publish(context, session);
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

  public static void floating(GameContext context, Session session, List<String> names) {
    var guilds = new GuildDao(context.database());
    var entries = new ArrayList<Map<String, Object>>();
    for (var label : guilds.floatingLabels(names)) {
      entries.add(m("Value", m("PlayerId", label.player(), "GuildName", label.guild(),
          "MemberNickName", label.nickname())));
    }
    context.sendRaw(session, packet(32185, m("PlayerList", entries)));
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
              (long) guildDao.memberCount(inputGuild.oid()),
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
              (long) guildDao.memberCount(inputGuild.oid()));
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
    return GameFields.ordered(arguments);
  }

  static void send(GameContext context, Session recipient, int opcode, Map<String, Object> fields) {
    context.sendRaw(recipient, packet(opcode, fields));
  }

  static String text(Map<String, Object> fields, String name) {
    return (String) fields.get(name);
  }

  static long number(Map<String, Object> fields, String name) {
    return ((Number) fields.get(name)).longValue();
  }

  static long time(long timeId) {
    return timeId <= 0L
        ? 0L
        : LoginProtocolCodec.appleMicroseconds(
            LocalDateTime.ofEpochSecond(timeId, 0, ZoneOffset.UTC));
  }
}
