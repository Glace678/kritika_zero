package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.Map.Entry;

public final class LoginProtocolCodec {
  private LoginProtocolCodec() {
  }

  public static long appleMicroseconds(LocalDateTime var0) {
    return ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), var0);
  }

  public static byte[] itemPackageFeverPoints(Map<Integer, Integer> var0) {
    PacketWriter var1 = new PacketWriter();
    container(var1, "ItemPackageFeverPoints", true, var0.size());
    new TreeMap<Integer, Integer>(var0).forEach((var1x, var2) -> var1.u32((long)var1x.intValue()).u32((long)var2.intValue()));
    return var1.toByteArray();
  }

  public static byte[] kirenosSpentFatigue(int var0) {
    return new PacketWriter().u32((long)var0).toByteArray();
  }

  public static byte[] premiumPlayerSlot(int var0) {
    return new PacketWriter().u32((long)var0).toByteArray();
  }

  public static byte[] configurationEnd(long var0) {
    PacketWriter var2 = new PacketWriter();
    date(var2, "ServerTime", var0);
    return var2.toByteArray();
  }

  public static byte[] npcRenderInfoEnd() {
    return new byte[0];
  }

  public static byte[] eventNomineeList(List<String> var0) {
    PacketWriter var1 = new PacketWriter();
    strings(var1, "EventNomineeList", var0);
    return var1.toByteArray();
  }

  public static byte[] accountOption(long var0, String var2, boolean var3, int var4, EventConfigurationCodec.RawLzmaCompressor var5) {
    byte[] var6 = Objects.<String>requireNonNull(var2).getBytes(StandardCharsets.UTF_16LE);
    EventConfigurationCodec.LzmaBlock var7 = Objects.<EventConfigurationCodec.RawLzmaCompressor>requireNonNull(var5).compress(var6);
    String var8 = Base64.getEncoder().encodeToString(var7.data()) + "|" + var7.data().length + "|" + var6.length;
    PacketWriter var9 = new PacketWriter().u64(var0);
    narrow(var9, var8);
    bool(var9, var3);
    var9.u32((long)var4);
    return var9.toByteArray();
  }

  public static byte[] logOn(LoginProtocolCodec.LogOn var0) {
    Objects.requireNonNull(var0);
    PacketWriter var1 = new PacketWriter().u32((long)var0.result());
    wide(var1, var0.accountId());
    var1.u32((long)var0.age()).u32((long)var0.shutdown()).u32((long)var0.kickTime());
    bool(var1, var0.isGm());
    bool(var1, var0.isBm());
    bool(var1, var0.isSpecificAccount());
    bool(var1, var0.playerNotCreated());
    wide(var1, var0.worldName());
    wide(var1, var0.worldId());
    wide(var1, var0.paymentsUrl());
    var1.u64(var0.oidAccount());
    LoginProtocolCodec.Returnee var2 = Objects.requireNonNull(var0.returneeInfo());
    object(var1, "ReturneeInfo", "Apple::ReturneeInfo");
    bool(var1, var2.isReturnee());
    date(var1, "ReturnExpiration", var2.returnExpiration());
    var1.u32((long)var2.returneeGrade())
      .u32((long)var2.yesterdayFatigueUsed())
      .u32((long)var2.returnAttendCount())
      .u32((long)var2.returneeFatigueSeedGrade())
      .u32((long)var2.leaveDays());
    bool(var1, var0.isMembership());
    date(var1, "MembershipExpiration", var0.membershipExpiration());
    date(var1, "Created", var0.created());
    date(var1, "BlockExpiration", var0.blockExpiration());
    var1.u32((long)var0.blockType());
    wide(var1, var0.blockReason());
    var1.u32((long)var0.blockGrade());
    date(var1, "BlockGradeExpiration", var0.blockGradeExpiration());
    wide(var1, var0.portalId());
    wide(var1, var0.portalUserId());
    LoginProtocolCodec.Vip var3 = Objects.requireNonNull(var0.vipInfo());
    object(var1, "VipInfo", "Apple::VipInfo");
    var1.u32((long)var3.vipPoint()).u32((long)var3.oldVipPoint());
    wide(var1, var3.boostExpiredTime());
    wide(var1, var3.vipPointUpdateTime());
    wide(var1, var3.vipStep());
    bool(var1, var3.isReceived());
    attendance(var1, "AttendInfo", var0.attendInfo());
    attendance(var1, "SchoolAttendInfo", var0.schoolAttendInfo());
    container(var1, "SchoolAttendV2Info", true, var0.schoolAttendV2Info().size());
    int var4 = 0;

    for (Entry var6 : new TreeMap<>(var0.schoolAttendV2Info()).entrySet()) {
      var1.u32((long)((Integer)var6.getKey()).intValue());
      attendance(var1, "item_second_" + var4++, (LoginProtocolCodec.Attendance)var6.getValue());
    }

    date(var1, "SecondPasswordResetDateTime", var0.secondPasswordResetDateTime());
    var1.u32((long)var0.cardCollectionPoint()).u32((long)var0.cardCollectionGoldPoint()).u32((long)var0.cardCollectionMythPoint());
    container(var1, "CardCollectionList", true, var0.cardCollectionList().size());
    var4 = 0;

    for (Entry var12 : new TreeMap<>(var0.cardCollectionList()).entrySet()) {
      wide(var1, (String)var12.getKey());
      object(var1, "item_second_" + var4++, "Apple::CardCollectionCardInfo");
      LoginProtocolCodec.Card var7 = (LoginProtocolCodec.Card)var12.getValue();
      var1.u32((long)var7.count()).u32((long)var7.level());
      object(var1, "AutoBattle", "Apple::CardCollectionCardInfo::AutoBattleInfo");
      var1.u32((long)var7.winCount()).u32((long)var7.drawCount()).u32((long)var7.loseCount());
    }

    container(var1, "RedrawCardCollectionCards", false, var0.redrawCardCollectionCards().size());
    var4 = 0;

    for (LoginProtocolCodec.RedrawCard var13 : var0.redrawCardCollectionCards()) {
      object(var1, "item_" + var4++, "Apple::RedrawCardCollectionCardInfo");
      var1.u64(var13.oidCard()).u32((long)var13.cardHash());
      date(var1, "ExpirationTime", var13.expirationTime());
      var1.u32((long)var13.redrawCount());
    }

    var1.u32((long)var0.channelType());
    bool(var1, var0.isAnonymity());
    return var1.toByteArray();
  }

  public static byte[] channelList(List<LoginProtocolCodec.Channel> var0, List<LoginProtocolCodec.ChannelProperty> var1) {
    PacketWriter var2 = new PacketWriter();
    container(var2, "Channels", false, var0.size());
    int var3 = 0;

    for (LoginProtocolCodec.Channel var5 : var0) {
      object(var2, "item_" + var3++, "Apple::ChannelElementForClient");
      var2.u32((long)var5.channelNumber());
      wide(var2, var5.channelId());
      wide(var2, var5.title());
      bool(var2, var5.enabled());
      var2.u32((long)var5.capacity()).u32((long)var5.playerCount()).u32((long)var5.minPvpPoint()).u32((long)var5.maxPvpPoint());
      wide(var2, var5.channelPropertyId());
      int2(var2, var5.channelCrowdedCriteria());
    }

    container(var2, "DbChannelPropertys", false, var1.size());
    var3 = 0;

    for (LoginProtocolCodec.ChannelProperty var10 : var1) {
      object(var2, "item_" + var3++, "Apple::Sdb::ChannelPropertyInfo::ChannelProperty");
      wide(var2, var10.id());
      container(var2, "LevelRanges", false, var10.levelRanges().size());

      for (LoginProtocolCodec.Int2 var7 : var10.levelRanges()) {
        int2(var2, var7);
      }

      strings(var2, "RegionIds", var10.regionIds());
      var2.f32(var10.xpFactor());
      wide(var2, var10.switchingVillageId());
      var2.u32((long)var10.enterLevel());
    }

    return var2.toByteArray();
  }

  public static byte[] allowSwitchChannel(LoginProtocolCodec.SwitchChannel var0) {
    PacketWriter var1 = new PacketWriter().u32((long)var0.result());
    wide(var1, var0.channelId());
    wide(var1, var0.accountId());
    wide(var1, var0.sessionKey());
    container(var1, "StageServerAddresses", false, var0.stageServerAddresses().size());
    int var2 = 0;

    for (LoginProtocolCodec.Address var4 : var0.stageServerAddresses()) {
      object(var1, "item_" + var2++, "AllM::Net::Address");
      narrow(var1, var4.ip());
      if (var4.port() < 0 || var4.port() > 65535) {
        throw new IllegalArgumentException("port");
      }

      var1.u16(var4.port());
    }

    wide(var1, var0.prevChannelId());
    return var1.toByteArray();
  }

  private static void attendance(PacketWriter var0, String var1, LoginProtocolCodec.Attendance var2) {
    object(var0, var1, "Apple::AttendEventInfo");
    date(var0, "AttendTime", var2.attendTime());
    var0.u32((long)var2.attendCount()).u32((long)var2.continueAttendCount());
  }

  static void object(PacketWriter var0, String var1, String var2) {
    var0.fieldTag(var1).u16(OpcodeHash.hash16(var2));
  }

  static void container(PacketWriter var0, String var1, boolean var2, int var3) {
    if (var3 < 0) {
      throw new IllegalArgumentException("negative container count");
    } else {
      object(var0, var1, var2 ? "associative_array" : "array");
      var0.u32((long)var3);
    }
  }

  static void strings(PacketWriter var0, String var1, List<String> var2) {
    container(var0, var1, false, var2.size());

    for (String var4 : var2) {
      wide(var0, var4);
    }
  }

  static void int2(PacketWriter var0, LoginProtocolCodec.Int2 var1) {
    var0.u32((long)var1.x()).u32((long)var1.y());
  }

  static void bool(PacketWriter var0, boolean var1) {
    var0.u8(var1 ? 1 : 0);
  }

  static void date(PacketWriter var0, String var1, long var2) {
    object(var0, var1, "Apple::DateTime");
    var0.u64(var2);
  }

  static void wide(PacketWriter var0, String var1) {
    Objects.requireNonNull(var1);
    int var2 = var1.length() + 1;
    if (var2 <= 65535 && var1.indexOf(0) < 0) {
      var0.u16(var2).bytes(var1.getBytes(StandardCharsets.UTF_16LE)).u16(0);
    } else {
      throw new IllegalArgumentException("wstring");
    }
  }

  static void narrow(PacketWriter var0, String var1) {
    Objects.requireNonNull(var1);
    byte[] var2 = var1.getBytes(StandardCharsets.UTF_8);
    if (var2.length < 65535 && var1.indexOf(0) < 0) {
      var0.u16(var2.length + 1).bytes(var2).u8(0);
    } else {
      throw new IllegalArgumentException("string");
    }
  }

  public static record Address(String ip, int port) {
  }

  public static record Attendance(long attendTime, int attendCount, int continueAttendCount) {
  }

  public static record Card(int count, int level, int winCount, int drawCount, int loseCount) {
  }

  public static record Channel(
    int channelNumber,
    String channelId,
    String title,
    boolean enabled,
    int capacity,
    int playerCount,
    int minPvpPoint,
    int maxPvpPoint,
    String channelPropertyId,
    LoginProtocolCodec.Int2 channelCrowdedCriteria
  ) {
  }

  public static record ChannelProperty(
    String id, List<LoginProtocolCodec.Int2> levelRanges, List<String> regionIds, float xpFactor, String switchingVillageId, int enterLevel
  ) {
  }

  public static record Int2(int x, int y) {
  }

  public static record LogOn(
    int result,
    String accountId,
    int age,
    int shutdown,
    int kickTime,
    boolean isGm,
    boolean isBm,
    boolean isSpecificAccount,
    boolean playerNotCreated,
    String worldName,
    String worldId,
    String paymentsUrl,
    long oidAccount,
    LoginProtocolCodec.Returnee returneeInfo,
    boolean isMembership,
    long membershipExpiration,
    long created,
    long blockExpiration,
    int blockType,
    String blockReason,
    int blockGrade,
    long blockGradeExpiration,
    String portalId,
    String portalUserId,
    LoginProtocolCodec.Vip vipInfo,
    LoginProtocolCodec.Attendance attendInfo,
    LoginProtocolCodec.Attendance schoolAttendInfo,
    Map<Integer, LoginProtocolCodec.Attendance> schoolAttendV2Info,
    long secondPasswordResetDateTime,
    int cardCollectionPoint,
    int cardCollectionGoldPoint,
    int cardCollectionMythPoint,
    Map<String, LoginProtocolCodec.Card> cardCollectionList,
    List<LoginProtocolCodec.RedrawCard> redrawCardCollectionCards,
    int channelType,
    boolean isAnonymity
  ) {
  }

  public static record RedrawCard(long oidCard, int cardHash, long expirationTime, int redrawCount) {
  }

  public static record Returnee(
    boolean isReturnee, long returnExpiration, int returneeGrade, int yesterdayFatigueUsed, int returnAttendCount, int returneeFatigueSeedGrade, int leaveDays
  ) {
  }

  public static record SwitchChannel(
    int result, String channelId, String accountId, String sessionKey, List<LoginProtocolCodec.Address> stageServerAddresses, String prevChannelId
  ) {
  }

  public static record Vip(int vipPoint, int oldVipPoint, String boostExpiredTime, String vipPointUpdateTime, String vipStep, boolean isReceived) {
  }
}
