/*
 * 【模块职责】编解码登录帧字段、账户选项和原生日期刻度。
 * 【上游入口与下游输出】网关 LoginBusinessFrames 组包时调用；Apple 日期微秒以 1400-01-01 为基准。
 * 【线程模型与不变量】静态编解码不登录、不保存选项；日期转换与时区选择由调用方分开处理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改日期和字段顺序后跑 Phase4LocalChecks，再验真实本机登录。
 */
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
  private LoginProtocolCodec() {}

  public static long appleMicroseconds(LocalDateTime localDateTime) {
    return ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), localDateTime);
  }

  public static byte[] itemPackageFeverPoints(Map<Integer, Integer> lookup) {
    PacketWriter packetWriter = new PacketWriter();
    container(packetWriter, "ItemPackageFeverPoints", true, lookup.size());
    new TreeMap<Integer, Integer>(lookup)
        .forEach(
            (number, inputNumber) ->
                packetWriter.u32((long) number.intValue()).u32((long) inputNumber.intValue()));
    return packetWriter.toByteArray();
  }

  public static byte[] kirenosSpentFatigue(int kirenosSpentFatigueIndex) {
    return new PacketWriter().u32((long) kirenosSpentFatigueIndex).toByteArray();
  }

  public static byte[] premiumPlayerSlot(int premiumPlayerSlotIndex) {
    return new PacketWriter().u32((long) premiumPlayerSlotIndex).toByteArray();
  }

  public static byte[] configurationEnd(long configurationEndId) {
    PacketWriter packetWriter = new PacketWriter();
    date(packetWriter, "ServerTime", configurationEndId);
    return packetWriter.toByteArray();
  }

  public static byte[] npcRenderInfoEnd() {
    return new byte[0];
  }

  public static byte[] eventNomineeList(List<String> entries) {
    PacketWriter packetWriter = new PacketWriter();
    strings(packetWriter, "EventNomineeList", entries);
    return packetWriter.toByteArray();
  }

  public static byte[] accountOption(
      long accountOptionId,
      String accountOptionKey,
      boolean inputEnabled,
      int accountOptionIndex,
      EventConfigurationCodec.RawLzmaCompressor rawLzmaCompressor) {
    byte[] payload =
        Objects.<String>requireNonNull(accountOptionKey).getBytes(StandardCharsets.UTF_16LE);
    EventConfigurationCodec.LzmaBlock lzmaBlock =
        Objects.<EventConfigurationCodec.RawLzmaCompressor>requireNonNull(rawLzmaCompressor)
            .compress(payload);
    String text =
        Base64.getEncoder().encodeToString(lzmaBlock.data())
            + "|"
            + lzmaBlock.data().length
            + "|"
            + payload.length;
    PacketWriter packetWriter = new PacketWriter().u64(accountOptionId);
    narrow(packetWriter, text);
    bool(packetWriter, inputEnabled);
    packetWriter.u32((long) accountOptionIndex);
    return packetWriter.toByteArray();
  }

  public static byte[] logOn(LoginProtocolCodec.LogOn inputLogOn) {
    Objects.requireNonNull(inputLogOn);
    PacketWriter packetWriter = new PacketWriter().u32((long) inputLogOn.result());
    wide(packetWriter, inputLogOn.accountId());
    packetWriter
        .u32((long) inputLogOn.age())
        .u32((long) inputLogOn.shutdown())
        .u32((long) inputLogOn.kickTime());
    bool(packetWriter, inputLogOn.isGm());
    bool(packetWriter, inputLogOn.isBm());
    bool(packetWriter, inputLogOn.isSpecificAccount());
    bool(packetWriter, inputLogOn.playerNotCreated());
    wide(packetWriter, inputLogOn.worldName());
    wide(packetWriter, inputLogOn.worldId());
    wide(packetWriter, inputLogOn.paymentsUrl());
    packetWriter.u64(inputLogOn.oidAccount());
    visitLoginPrivileges(packetWriter, inputLogOn);
    visitLoginAttendance(packetWriter, inputLogOn);
    visitLoginCardCollection(packetWriter, inputLogOn);
    packetWriter.u32((long) inputLogOn.channelType());
    bool(packetWriter, inputLogOn.isAnonymity());
    return packetWriter.toByteArray();
  }

  private static void visitLoginPrivileges(PacketWriter packetWriter, LogOn inputLogOn) {
    LoginProtocolCodec.Returnee returnee = Objects.requireNonNull(inputLogOn.returneeInfo());
    object(packetWriter, "ReturneeInfo", "Apple::ReturneeInfo");
    bool(packetWriter, returnee.isReturnee());
    date(packetWriter, "ReturnExpiration", returnee.returnExpiration());
    packetWriter
        .u32((long) returnee.returneeGrade())
        .u32((long) returnee.yesterdayFatigueUsed())
        .u32((long) returnee.returnAttendCount())
        .u32((long) returnee.returneeFatigueSeedGrade())
        .u32((long) returnee.leaveDays());
    bool(packetWriter, inputLogOn.isMembership());
    date(packetWriter, "MembershipExpiration", inputLogOn.membershipExpiration());
    date(packetWriter, "Created", inputLogOn.created());
    date(packetWriter, "BlockExpiration", inputLogOn.blockExpiration());
    packetWriter.u32((long) inputLogOn.blockType());
    wide(packetWriter, inputLogOn.blockReason());
    packetWriter.u32((long) inputLogOn.blockGrade());
    date(packetWriter, "BlockGradeExpiration", inputLogOn.blockGradeExpiration());
    wide(packetWriter, inputLogOn.portalId());
    wide(packetWriter, inputLogOn.portalUserId());
    LoginProtocolCodec.Vip vip = Objects.requireNonNull(inputLogOn.vipInfo());
    object(packetWriter, "VipInfo", "Apple::VipInfo");
    packetWriter.u32((long) vip.vipPoint()).u32((long) vip.oldVipPoint());
    wide(packetWriter, vip.boostExpiredTime());
    wide(packetWriter, vip.vipPointUpdateTime());
    wide(packetWriter, vip.vipStep());
    bool(packetWriter, vip.isReceived());
  }

  private static void visitLoginAttendance(PacketWriter packetWriter, LogOn inputLogOn) {
    attendance(packetWriter, "AttendInfo", inputLogOn.attendInfo());
    attendance(packetWriter, "SchoolAttendInfo", inputLogOn.schoolAttendInfo());
    container(packetWriter, "SchoolAttendV2Info", true, inputLogOn.schoolAttendV2Info().size());
    int number = 0;

    for (Entry entry : new TreeMap<>(inputLogOn.schoolAttendV2Info()).entrySet()) {
      packetWriter.u32((long) ((Integer) entry.getKey()).intValue());
      attendance(
          packetWriter,
          "item_second_" + number++,
          (LoginProtocolCodec.Attendance) entry.getValue());
    }
  }

  private static void visitLoginCardCollection(PacketWriter packetWriter, LogOn inputLogOn) {
    date(packetWriter, "SecondPasswordResetDateTime", inputLogOn.secondPasswordResetDateTime());
    packetWriter
        .u32((long) inputLogOn.cardCollectionPoint())
        .u32((long) inputLogOn.cardCollectionGoldPoint())
        .u32((long) inputLogOn.cardCollectionMythPoint());
    container(packetWriter, "CardCollectionList", true, inputLogOn.cardCollectionList().size());
    int number = 0;

    for (Entry currentEntry : new TreeMap<>(inputLogOn.cardCollectionList()).entrySet()) {
      wide(packetWriter, (String) currentEntry.getKey());
      object(packetWriter, "item_second_" + number++, "Apple::CardCollectionCardInfo");
      LoginProtocolCodec.Card card = (LoginProtocolCodec.Card) currentEntry.getValue();
      packetWriter.u32((long) card.count()).u32((long) card.level());
      object(packetWriter, "AutoBattle", "Apple::CardCollectionCardInfo::AutoBattleInfo");
      packetWriter
          .u32((long) card.winCount())
          .u32((long) card.drawCount())
          .u32((long) card.loseCount());
    }

    container(
        packetWriter,
        "RedrawCardCollectionCards",
        false,
        inputLogOn.redrawCardCollectionCards().size());
    number = 0;

    for (LoginProtocolCodec.RedrawCard redrawCard : inputLogOn.redrawCardCollectionCards()) {
      object(packetWriter, "item_" + number++, "Apple::RedrawCardCollectionCardInfo");
      packetWriter.u64(redrawCard.oidCard()).u32((long) redrawCard.cardHash());
      date(packetWriter, "ExpirationTime", redrawCard.expirationTime());
      packetWriter.u32((long) redrawCard.redrawCount());
    }
  }

  public static byte[] channelList(
      List<LoginProtocolCodec.Channel> inputChannelList,
      List<LoginProtocolCodec.ChannelProperty> channelPropertyList) {
    PacketWriter packetWriter = new PacketWriter();
    container(packetWriter, "Channels", false, inputChannelList.size());
    int number = 0;

    for (LoginProtocolCodec.Channel channel : inputChannelList) {
      object(packetWriter, "item_" + number++, "Apple::ChannelElementForClient");
      packetWriter.u32((long) channel.channelNumber());
      wide(packetWriter, channel.channelId());
      wide(packetWriter, channel.title());
      bool(packetWriter, channel.enabled());
      packetWriter
          .u32((long) channel.capacity())
          .u32((long) channel.playerCount())
          .u32((long) channel.minPvpPoint())
          .u32((long) channel.maxPvpPoint());
      wide(packetWriter, channel.channelPropertyId());
      int2(packetWriter, channel.channelCrowdedCriteria());
    }

    container(packetWriter, "DbChannelPropertys", false, channelPropertyList.size());
    number = 0;

    for (LoginProtocolCodec.ChannelProperty channelProperty : channelPropertyList) {
      object(packetWriter, "item_" + number++, "Apple::Sdb::ChannelPropertyInfo::ChannelProperty");
      wide(packetWriter, channelProperty.id());
      container(packetWriter, "LevelRanges", false, channelProperty.levelRanges().size());

      for (LoginProtocolCodec.Int2 currentInt2 : channelProperty.levelRanges()) {
        int2(packetWriter, currentInt2);
      }

      strings(packetWriter, "RegionIds", channelProperty.regionIds());
      packetWriter.f32(channelProperty.xpFactor());
      wide(packetWriter, channelProperty.switchingVillageId());
      packetWriter.u32((long) channelProperty.enterLevel());
    }

    return packetWriter.toByteArray();
  }

  public static byte[] allowSwitchChannel(LoginProtocolCodec.SwitchChannel switchChannel) {
    PacketWriter packetWriter = new PacketWriter().u32((long) switchChannel.result());
    wide(packetWriter, switchChannel.channelId());
    wide(packetWriter, switchChannel.accountId());
    wide(packetWriter, switchChannel.sessionKey());
    container(
        packetWriter, "StageServerAddresses", false, switchChannel.stageServerAddresses().size());
    int number = 0;

    for (LoginProtocolCodec.Address address : switchChannel.stageServerAddresses()) {
      object(packetWriter, "item_" + number++, "AllM::Net::Address");
      narrow(packetWriter, address.ip());
      if (address.port() < 0 || address.port() > 65535) {
        throw new IllegalArgumentException("port");
      }

      packetWriter.u16(address.port());
    }

    wide(packetWriter, switchChannel.prevChannelId());
    return packetWriter.toByteArray();
  }

  private static void attendance(
      PacketWriter packetWriter,
      String attendanceKey,
      LoginProtocolCodec.Attendance inputAttendance) {
    object(packetWriter, attendanceKey, "Apple::AttendEventInfo");
    date(packetWriter, "AttendTime", inputAttendance.attendTime());
    packetWriter
        .u32((long) inputAttendance.attendCount())
        .u32((long) inputAttendance.continueAttendCount());
  }

  static void object(PacketWriter packetWriter, String objectKey, String inputObjectKey) {
    packetWriter.fieldTag(objectKey).u16(OpcodeHash.hash16(inputObjectKey));
  }

  static void container(
      PacketWriter packetWriter, String containerKey, boolean inputEnabled, int containerIndex) {
    if (containerIndex < 0) {
      throw new IllegalArgumentException("negative container count");
    } else {
      object(packetWriter, containerKey, inputEnabled ? "associative_array" : "array");
      packetWriter.u32((long) containerIndex);
    }
  }

  static void strings(PacketWriter packetWriter, String stringsKey, List<String> entries) {
    container(packetWriter, stringsKey, false, entries.size());

    for (String text : entries) {
      wide(packetWriter, text);
    }
  }

  static void int2(PacketWriter packetWriter, LoginProtocolCodec.Int2 inputInt2) {
    packetWriter.u32((long) inputInt2.x()).u32((long) inputInt2.y());
  }

  static void bool(PacketWriter packetWriter, boolean inputEnabled) {
    packetWriter.u8(inputEnabled ? 1 : 0);
  }

  static void date(PacketWriter packetWriter, String dateKey, long dateId) {
    object(packetWriter, dateKey, "Apple::DateTime");
    packetWriter.u64(dateId);
  }

  static void wide(PacketWriter packetWriter, String wideKey) {
    Objects.requireNonNull(wideKey);
    int number = wideKey.length() + 1;
    if (number <= 65535 && wideKey.indexOf(0) < 0) {
      packetWriter.u16(number).bytes(wideKey.getBytes(StandardCharsets.UTF_16LE)).u16(0);
    } else {
      throw new IllegalArgumentException("wstring");
    }
  }

  static void narrow(PacketWriter packetWriter, String narrowKey) {
    Objects.requireNonNull(narrowKey);
    byte[] payload = narrowKey.getBytes(StandardCharsets.UTF_8);
    if (payload.length < 65535 && narrowKey.indexOf(0) < 0) {
      packetWriter.u16(payload.length + 1).bytes(payload).u8(0);
    } else {
      throw new IllegalArgumentException("string");
    }
  }

  public static record Address(String ip, int port) {}

  public static record Attendance(long attendTime, int attendCount, int continueAttendCount) {}

  public static record Card(int count, int level, int winCount, int drawCount, int loseCount) {}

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
      LoginProtocolCodec.Int2 channelCrowdedCriteria) {}

  public static record ChannelProperty(
      String id,
      List<LoginProtocolCodec.Int2> levelRanges,
      List<String> regionIds,
      float xpFactor,
      String switchingVillageId,
      int enterLevel) {}

  public static record Int2(int x, int y) {}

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
      boolean isAnonymity) {}

  public static record RedrawCard(
      long oidCard, int cardHash, long expirationTime, int redrawCount) {}

  public static record Returnee(
      boolean isReturnee,
      long returnExpiration,
      int returneeGrade,
      int yesterdayFatigueUsed,
      int returnAttendCount,
      int returneeFatigueSeedGrade,
      int leaveDays) {}

  public static record SwitchChannel(
      int result,
      String channelId,
      String accountId,
      String sessionKey,
      List<LoginProtocolCodec.Address> stageServerAddresses,
      String prevChannelId) {}

  public static record Vip(
      int vipPoint,
      int oldVipPoint,
      String boostExpiredTime,
      String vipPointUpdateTime,
      String vipStep,
      boolean isReceived) {}
}
