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
  private GuildSync() {
  }

  public static Map<String, Object> dynamic(GameContext var0, long var1) {
    org.jfzr.protocol.GameBatch.registerWardrobe(var0,var1);
    return new GuildDao(var0.database()).dynamic(var1);
  }

  public static Map<String, Object> publicData(GameContext var0, GuildDao.Guild var1) {
    if (var1 == null) {
      return m("OidGuild", 0L, "GuildId", "", "Promotion", "", "GuildMasterId", "", "NumberOfGuildMember", 0L, "MaxNumberOfGuildMember", 0L, "Level", 0L);
    } else {
      GuildDao var2 = new GuildDao(var0.database());
      CharacterDao.Character var3 = var1.master() > 0L ? var0.characters().findById(var1.master()) : null;
      return m(
        "OidGuild",
        var1.oid(),
        "GuildId",
        var1.id(),
        "Promotion",
        var1.promotion(),
        "GuildMasterId",
        var3 == null ? var2.rule("novice_master") : var3.name(),
        "NumberOfGuildMember",
        (long)var2.members(var1.oid()).size(),
        "MaxNumberOfGuildMember",
        (long)var1.capacity(),
        "Level",
        (long)var1.level()
      );
    }
  }

  public static Map<String,Object> guild(GameContext ctx,GuildDao.Guild g){
    var rows=g==null?List.<Map<String,Object>>of():new GuildDao(ctx.database()).members(g.oid()).stream().map(x->m("Value",member(ctx,x))).toList();
    return guild(ctx,g,rows);
  }
  private static Map<String,Object> guild(GameContext var0,GuildDao.Guild var1,List<Map<String,Object>> rows){
    var progress=org.jfzr.feature.SoloGuildProgress.get(var0.database(), var1==null?0:var1.oid());
    return m(
      "PublicData",
      publicData(var0, var1),
      "TitleOfNotice",
      var1 == null ? "" : var1.noticeTitle(),
      "ContentOfNotice",
      var1 == null ? "" : var1.noticeContent(),
      "ModifiedDateTimeOfNotice",
      var1 == null ? 0L : time(var1.noticeTime()),
      "NoticeWriterId",
      var1 == null ? "" : var1.noticeWriter(),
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
      var1 != null && var1.novice() ? 1L : 0L,
      "GuildCompetition",
      m("RatingPoint", 0L, "WarPoint", 0L),
      "Siege",
      m("Point", 0L, "AttackWinCount", 0L, "DefenceWinCount", 0L, "WeeklyDonateWarPoint", 0L, "WeeklyDonateWarPointTime", 0L),
      "GuildManagementAuthorityList",
      List.of(),
      "Buffs",
      List.of(),
      "HasSiegeZones",
      List.of()
    );
  }

  public static Map<String, Object> member(GameContext var0, GuildDao.Member var1) {
    Session var2 = var0.sessions()
      .all()
      .stream()
      .filter(var1x -> (long)var1x.characterId() == var1.character() && var1x.channel() != null && var1x.channel().isActive())
      .findFirst()
      .orElse(null);
    long var3 = 0L;
    CharacterDao.Character var5 = var0.characters().findById(var1.character());
    if (var5 != null) {
      Map var6 = var0.playerStatuses().calculate(var1.classCode(), var1.level(), var0.equipment().snapshot(var1.character())).values();
      var3 = (long)new StageCombatPowerCalculator(var0.database()).calculate(var1.classCode(), var1.level(), var6);
    }

    return m(
      "OidPlayer",
      var1.oidPlayer(),
      "PlayerId",
      var1.name(),
      "ClassType",
      var1.classCode(),
      "Level",
      (long)var1.level(),
      "Grade",
      var1.grade(),
      "Title",
      var1.title(),
      "LatestLogOutTime",
      0L,
      "Joined",
      time(var1.joined()),
      "Memo",
      var1.memo(),
      "ChannelName",
      var2 == null ? "" : var0.config().worldName(),
      "ChannelId",
      var2 == null ? "" : "local-game",
      "CurrentStageId",
      var2 == null ? "" : var2.currentStage(),
      "ReceivedSiegeReward",
      List.of(),
      "AttendedSiege",
      List.of(),
      "IsOnline",
      var2 == null ? 0L : 1L,
      "IsParty",
      0L,
      "IsVillage",
      var2 != null && var2.villageEntry() ? 1L : 0L,
      "IsReturnee",
      0L,
      "PvpGradeNumber",
      0L,
      "Coin",
      var1.coin(),
      "ContributionPoint",
      var1.contribution(),
      "AttackPower",
      var3,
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
      0L
    );
  }

  public static Packet info(GameContext var0, Session var1) {
    GuildDao var2 = new GuildDao(var0.database());
    var2.reconcile((long)var1.characterId());
    GuildDao.Guild var3 = var2.current((long)var1.characterId());
    return packet(21060, m("Result", var3 == null ? 1L : 0L, "MyGuild", guild(var0, var3)));
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      GuildDao var2 = new GuildDao(var0.database());
      GuildDao.Transition var3 = var2.reconcile((long)var1.characterId());
      if (var3.changed() && var3.before() != null && var3.before().novice()) {
        CharacterDao.Character var4 = var0.characters().findById((long)var1.characterId());
        var0.sendRaw(var1, packet(10664, m("GuildId", var3.before().id(), "Result", 0L, "BlockExpiration", 0L, "IsNoviceGuild", 1L)));
        removed(var0, var3.before(), var4.name(), (long)var1.characterId(), false);
      }

      org.jfzr.feature.SoloGuildProgress.attend(var0.database(),var1.characterId());
      snapshot(var0, var1, true);
    }
  }

  public static void snapshot(GameContext var0, Session var1, boolean var2) {
    if (var1.characterId() > 0) {
      GuildDao var3 = new GuildDao(var0.database());
      GuildDao.Guild var4 = var3.current((long)var1.characterId());
      var roster=var4==null?List.<Map<String,Object>>of():var3.members(var4.oid()).stream().map(x->m("Value",member(var0,x))).toList();
      var0.sendRaw(var1,packet(21060,m("Result",var4==null?1L:0L,"MyGuild",guild(var0,var4,roster))));
      var0.sendRaw(var1, packet(34327, m("Step", 0L, "MemberList", List.of())));
      if (var4 != null) {
        var0.sendRaw(var1, packet(34327, m("Step", 1L, "MemberList", roster)));
      }

      var0.sendRaw(var1, packet(34327, m("Step", 2L, "MemberList", List.of())));
      CharacterDao.Character var5 = var0.characters().findById((long)var1.characterId());
      if (var2 && var5 != null && !var1.account().isBlank()) {
        var0.sendRaw(var1, new RoleBusinessFrames(var0).byOpcode(new RoleBusinessFrames(var0).snapshot(var1.account(), var5, var1.villageEntry()), 15724));
      }

      floating(var0, var1, List.of(var5 == null ? "" : var5.name()));
    }
  }

  public static void afterPacket(GameContext var0, Session var1, Packet var2) {
    if (var1.characterId() > 0) {
      if(var2.opcode()==0xA425){
        // Authoritative role-entry acknowledgement. Selection alone does not create a scene actor.
        org.jfzr.feature.SoloGuildProgress.attend(var0.database(),var1.characterId());return;
      }
      if (var2.opcode() == 7641) {
        publish(var0, var1);
      } else {
        if (var2.opcode() == 9317) {
          PacketReader var3 = new PacketReader(var2.body());
          QuestCodec.readString(var3);
          if (var3.u32() == 0L) {
            publish(var0, var1);
          }
        }
      }
    }
  }

  public static void refreshGuild(GameContext var0, long var1) {
    var dao = new GuildDao(var0.database());
    for (Session member : var0.sessions().all()) {
      if (member.characterId() <= 0) continue;
      try {
        GuildDao.Guild guild = dao.current(member.characterId());
        if (guild != null && guild.oid() == var1) snapshot(var0, member, true);
      } catch (RuntimeException ex) {
        org.slf4j.LoggerFactory.getLogger(GuildSync.class).warn("Guild refresh deferred for one session", ex);
      }
    }
  }

  public static void floating(GameContext var0, Session var1, List<String> var2) {
    GuildDao var3 = new GuildDao(var0.database());
    ArrayList var4 = new ArrayList();

    for (String var6 : var2) {
      long var7 = var3.character(var6);
      CharacterDao.Character var9 = var7 <= 0L ? null : var0.characters().findById(var7);
      if (var9 != null) {
        GuildDao.Guild var10 = var3.current(var9.id());
        GuildDao.Member var11 = var10 == null
          ? null
          : var3.members(var10.oid()).stream().filter(var1x -> var1x.character() == var9.id()).findFirst().orElse(null);
        var4.add(
          m(
            "Value",
            m(
              "PlayerId",
              var6,
              "GuildName",
              var10 == null ? "" : (var10.novice() ? var3.rule("novice_name") : var10.id()),
              "MemberNickName",
              var11 == null ? "" : var11.title()
            )
          )
        );
      }
    }

    var0.sendRaw(var1, packet(32185, m("PlayerList", var4)));
  }

  public static void removed(GameContext var0, GuildDao.Guild var1, String var2, long var3, boolean var5) {
    GuildDao var6 = new GuildDao(var0.database());
    Packet var7 = packet(
      var5 ? 21371 : 17472,
      var5
        ? m("GuildId", var1.id(), "ExpelleeId", var2, "MemberCountOfGuild", (long)var6.members(var1.oid()).size(), "IsNoviceGuild", var1.novice() ? 1L : 0L)
        : m("GuildId", var1.id(), "PlayerId", var2, "MemberCountOfGuild", (long)var6.members(var1.oid()).size())
    );

    for (Session var9 : var0.sessions().all()) {
      GuildDao.Guild var10 = var9.characterId() > 0 ? var6.current((long)var9.characterId()) : null;
      if ((long)var9.characterId() == var3 || var10 != null && var10.oid() == var1.oid()) {
        var0.sendRaw(var9, var7);
      }
    }
  }

  public static Packet packet(int var0, Map<String, Object> var1) {
    return new Packet(var0, GuildCodec.encode(var0, var1));
  }

  public static Map<String, Object> m(Object... var0) {
    LinkedHashMap var1 = new LinkedHashMap();

    for (byte var2 = 0; var2 < var0.length; var2 += 2) {
      var1.put((String)var0[var2], var0[var2 + 1]);
    }

    return var1;
  }

  private static long time(long var0) {
    return var0 <= 0L ? 0L : LoginProtocolCodec.appleMicroseconds(LocalDateTime.ofEpochSecond(var0, 0, ZoneOffset.UTC));
  }
}
