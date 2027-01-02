/* 【模块职责】提供 L019 五类 S2C 玩法与活动推送协议（0xD479/0xF6CC/0xCD99/0xD085/0xF6BC）的逐字节编码器。
 * 【上游入口与下游输出】供 WorldBossAndEventPushDispatcher 与接线入口构造不可共享污染的独立 Packet 帧。
 * 【线程模型与不变量】无状态纯静态编解码；0xD085/0xF6BC 严格锁定实测二进制 opcode，禁止回退 opcodes.csv 公式哈希。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改字段顺序或时间戳换算后必须运行 L019BossRaidEventPushTest 全部字节对表用例。
 */

package org.jfzr.expansion.l019;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.EventConfigurationCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RawLzmaCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L019S2cFrameCodec_PR897 {
  /** Apple::Protocol::FromServer::RankSystem::GetWorldBossInfo (native_structured_schema.xml:L105). */
  public static final int OP_GET_WORLD_BOSS_INFO = 0xD479; // 54393

  /** Apple::Protocol::FromServer::GuildSystem::NoticeGuildBossSummoned (p12_s2c_catalog.tsv:L444). */
  public static final int OP_NOTICE_GUILD_BOSS_SUMMONED = 0xF6CC; // 63180

  /** Apple::Protocol::FromServer::RaidSystem::RaidSystemMessage (p12_s2c_catalog.tsv:L727). */
  public static final int OP_RAID_SYSTEM_MESSAGE = 0xCD99; // 52633

  /**
   * Apple::Protocol::FromServer::EventSystem::SetEventNoticeInfos (p12_s2c_catalog.tsv:L309).
   * Must use empirical binary opcode 0xD085 (53381), NEVER opcodes.csv formula hash 0x4FAC (20396).
   */
  public static final int OP_SET_EVENT_NOTICE_INFOS = 0xD085; // 53381

  /**
   * Apple::Protocol::FromServer::EventSystem::SetEventNoticeInfoEnd (p12_s2c_catalog.tsv:L318).
   * Must use empirical binary opcode 0xF6BC (63164), NEVER opcodes.csv formula hash 0x7750 (30544).
   */
  public static final int OP_SET_EVENT_NOTICE_INFO_END = 0xF6BC; // 63164

  public static final int REJECTED_FORMULA_OP_EVENT_NOTICE_INFOS = 0x4FAC; // 20396
  public static final int REJECTED_FORMULA_OP_EVENT_NOTICE_INFO_END = 0x7750; // 30544

  public static final String WORLD_BOSS_PLAYER_DATA_TYPE = "Apple::WorldBossPlayerData";
  public static final String COMPRESSED_EVENT_NOTICE_FIELD = "CompressedEventNoticeInfos";
  public static final int DATETIME_TYPE_TAG = Phase8EconomyCodec.DATETIME_TAG; // 30425
  public static final RawLzmaCodec.Properties EVENT_NOTICE_LZMA_PROPERTIES =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);

  private static final long APPLE_EPOCH_TO_UNIX_EPOCH_SECONDS = 17_987_443_200L;
  private static final long MAX_APPLE_MICROS_EPOCH_SECONDS =
      (Long.MAX_VALUE / 1_000_000L) - APPLE_EPOCH_TO_UNIX_EPOCH_SECONDS;
  private static final long DOTNET_EPOCH_OFFSET_SECONDS = 62_135_596_800L;
  private static final long DOTNET_TICKS_PER_SECOND = 10_000_000L;

  private L019S2cFrameCodec_PR897() {}

  /**
   * 统一将 LocalDateTime 编码为客户端原生 Apple::DateTime（1400-01-01 纪元微秒，typeTag=30425）。
   * 供 0xD479（StartTime/EndTime）与 0xF6BC（ServerTime）共享调用。
   */
  public static long toAppleMicroseconds(LocalDateTime dateTime) {
    Objects.requireNonNull(dateTime, "dateTime");
    return LoginProtocolCodec.appleMicroseconds(dateTime);
  }

  /**
   * 将 UTC Unix 纪元秒编码为客户端原生 Apple::DateTime（1400-01-01 UTC 纪元微秒）。
   * 对 <= 0 或超过 64 位微秒上限的非法纪元秒值安全回退返回 0L。
   */
  public static long toAppleMicroseconds(long epochSeconds) {
    if (epochSeconds <= 0L || epochSeconds > MAX_APPLE_MICROS_EPOCH_SECONDS) {
      return 0L;
    }
    return toAppleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC));
  }

  /**
   * @deprecated 历史 .NET 100ns ticks（0001-01-01 纪元）换算，与原生 Apple::DateTime 线格式不兼容；
   *     请改用 {@link #toAppleMicroseconds(long)}。
   */
  @Deprecated
  public static long toDotNetTicks(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    return (epochSeconds + DOTNET_EPOCH_OFFSET_SECONDS) * DOTNET_TICKS_PER_SECOND;
  }

  public static Packet encodeWorldBossInfoEmpty() {
    return encodeWorldBossInfo(0, 0, 0, 0, 0L, 0L, "", 0L, 0, false, 0L, 0L);
  }

  public static Packet encodeWorldBossInfo(
      WorldBossService.BossInstance instance, long dealtDamage) {
    return encodeWorldBossInfo(instance, dealtDamage, 0, 0);
  }

  public static Packet encodeWorldBossInfo(
      WorldBossService.BossInstance instance, long dealtDamage, int weakness, int weakness2) {
    if (instance == null) {
      return encodeWorldBossInfoEmpty();
    }
    boolean overcome = "KILLED".equals(instance.status());
    return encodeWorldBossInfo(
        instance.bossIndex(),
        instance.bossLevel(),
        weakness,
        weakness2,
        instance.currentHp(),
        dealtDamage,
        instance.finishPlayerName(),
        instance.finishGuildId(),
        instance.finishClassType(),
        overcome,
        toAppleMicroseconds(instance.windowStartEpoch()),
        toAppleMicroseconds(instance.windowEndEpoch()));
  }

  public static Packet encodeWorldBossInfo(
      int index,
      int level,
      int weakness,
      int weakness2,
      long hp,
      long dealtDamage,
      String finishPlayerName,
      long finishGuildId,
      int finishClassType,
      boolean isOvercome,
      long startTimeAppleMicros,
      long endTimeAppleMicros) {
    String safeFinishPlayer = finishPlayerName == null ? "" : finishPlayerName;
    byte[] body =
        new PacketWriter()
            .u32(index)
            .u32(level)
            .u32(weakness)
            .u32(weakness2)
            .u64(hp)
            .u64(dealtDamage)
            .fieldTag("FinishPlayer")
            .fieldTag(WORLD_BOSS_PLAYER_DATA_TYPE)
            .bytes(RoleListBuilder.wstr(safeFinishPlayer))
            .u64(finishGuildId)
            .u32(finishClassType)
            .u8(isOvercome ? 1 : 0)
            .fieldTag("StartTime")
            .u16(DATETIME_TYPE_TAG)
            .u64(startTimeAppleMicros)
            .fieldTag("EndTime")
            .u16(DATETIME_TYPE_TAG)
            .u64(endTimeAppleMicros)
            .toByteArray();
    return new Packet(OP_GET_WORLD_BOSS_INFO, body);
  }

  public static Packet encodeNoticeGuildBossSummoned() {
    return new Packet(OP_NOTICE_GUILD_BOSS_SUMMONED, new byte[0]);
  }

  public static Packet encodeRaidSystemMessage(int result, String message) {
    String safeMessage = message == null ? "" : message;
    return P12BinaryWireCodec.encodeS2c(
        OP_RAID_SYSTEM_MESSAGE, Map.of("Result", result, "Message", safeMessage));
  }

  public static byte[] encodeEventNoticeRawPayload(List<? extends Map<String, ?>> rows) {
    List<? extends Map<String, ?>> safeRows = rows == null ? List.of() : rows;
    return EventConfigurationCodec.eventNoticeInfos(safeRows);
  }

  public static Packet encodeEventNoticeInfos(List<? extends Map<String, ?>> rows) {
    byte[] rawPayload = encodeEventNoticeRawPayload(rows);
    return encodeEventNoticeInfosRaw(rawPayload);
  }

  public static Packet encodeEventNoticeInfosRaw(byte[] rawPayload) {
    byte[] safeRaw = rawPayload == null ? encodeEventNoticeRawPayload(List.of()) : rawPayload;
    EventConfigurationCodec.RawLzmaCompressor compressor =
        RawLzmaCodec.compressor(EVENT_NOTICE_LZMA_PROPERTIES);
    byte[] body =
        EventConfigurationCodec.compressedConfiguration(
            COMPRESSED_EVENT_NOTICE_FIELD, safeRaw, compressor);
    return new Packet(OP_SET_EVENT_NOTICE_INFOS, body);
  }

  public static Packet encodeEventNoticeInfoEnd(LocalDateTime serverTime) {
    Objects.requireNonNull(serverTime, "serverTime");
    long appleMicros = toAppleMicroseconds(serverTime);
    return new Packet(OP_SET_EVENT_NOTICE_INFO_END, LoginProtocolCodec.configurationEnd(appleMicros));
  }

  public static Packet encodeEventNoticeInfoEnd(Instant instant, ZoneId zoneId) {
    Objects.requireNonNull(instant, "instant");
    ZoneId safeZone = zoneId == null ? ZoneId.of("UTC+8") : zoneId;
    return encodeEventNoticeInfoEnd(LocalDateTime.ofInstant(instant, safeZone));
  }

  public static List<Packet> encodeEventNoticeBatch(
      List<? extends Map<String, ?>> rows, LocalDateTime serverTime) {
    return List.of(encodeEventNoticeInfos(rows), encodeEventNoticeInfoEnd(serverTime));
  }

  public static Packet detachedCopy(Packet packet) {
    Objects.requireNonNull(packet, "packet");
    byte[] body = packet.body();
    return new Packet(packet.opcode(), body == null ? new byte[0] : body.clone());
  }
}
