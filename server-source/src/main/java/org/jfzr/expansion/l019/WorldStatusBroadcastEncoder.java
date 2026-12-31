/* 【模块职责】编码 0xAD41 (SetShutDownInfo) 与 0xFF6D (WorldInfo) 协议包并提供双向线缆自检。
 * 【上游入口与下游输出】供 ShutdownCountdownCoordinator 及次日挂载的 WorldStatusHandler/GameMessageDelivery 调用。
 * 【线程模型与不变量】无状态纯编码器；每次编码分配独立 byte[]，不复用可变缓冲区；字段顺序严格对齐 p12_s2c_catalog.tsv。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁更改标签 16655/45571 或字段顺序；修改后须通过 verifyWireParity() 与 L019ShutdownCountdownTest。
 */

package org.jfzr.expansion.l019;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.util.Hex;

/**
 * Wire-exact encoder for {@code SessionSystem::SetShutDownInfo} ({@code 0xAD41} / 44353) and
 * dynamic {@code SessionSystem::WorldInfo} ({@code 0xFF6D} / 65389).
 */
public final class WorldStatusBroadcastEncoder {
  /** {@code SessionSystem::SetShutDownInfo} S2C opcode (p12_s2c_catalog.tsv:L791). */
  public static final int OP_SET_SHUTDOWN_INFO = 0xAD41;

  /** {@code SessionSystem::WorldInfo} S2C opcode (p12_s2c_catalog.tsv:L807). */
  public static final int OP_WORLD_INFO = 0xFF6D;

  /** {@code Info|struct_hdr|16655|45571} field tag16 ({@code 0x410F}). */
  public static final int WORLD_INFO_TAG16 = 16655;

  /** {@code Info|struct_hdr|16655|45571} struct type16 ({@code 0xB203}). */
  public static final int WORLD_INFO_TYPE16 = 45571;

  /** Default {@code Shutdown} flag value indicating cancellation / cleared countdown. */
  public static final int SHUTDOWN_FLAG_CANCEL = 0;

  /** Default {@code Shutdown} flag value indicating active shutdown countdown. */
  public static final int SHUTDOWN_FLAG_ACTIVE = 1;

  /** Default maintenance {@code WorldStatus} text (parameterizable for client verification). */
  public static final String DEFAULT_MAINTENANCE_STATUS = "MAINTENANCE";

  private static final long MAX_U32 = 0xFFFF_FFFFL;

  private WorldStatusBroadcastEncoder() {}

  /**
   * Immutable snapshot of all fields required to encode {@code SessionSystem::WorldInfo} (0xFF6D).
   */
  public record WorldInfoSnapshot(
      long worldNumber,
      String worldId,
      String worldName,
      String loginServerAddress,
      String worldStatus,
      long totalCapacity,
      long totalPlayerCount,
      boolean playerCreateDisabled,
      String bannerListUrl,
      String errorReportUrl) {

    public WorldInfoSnapshot {
      validateU32("worldNumber", worldNumber);
      validateU32("totalCapacity", totalCapacity);
      validateU32("totalPlayerCount", totalPlayerCount);
      worldId = Objects.requireNonNullElse(worldId, "");
      worldName = Objects.requireNonNullElse(worldName, "");
      loginServerAddress = Objects.requireNonNullElse(loginServerAddress, "");
      worldStatus = Objects.requireNonNullElse(worldStatus, "");
      bannerListUrl = Objects.requireNonNullElse(bannerListUrl, "");
      errorReportUrl = Objects.requireNonNullElse(errorReportUrl, "");
    }

    /**
     * Builds a snapshot matching {@link WorldStatusPush#buildBody(String, String, String)} defaults
     * ({@code WorldNumber=1, TotalCapacity=500, TotalPlayerCount=77, PlayerCreateDisabled=false,
     * BannerListUrl="", ErrorReportUrl=""}).
     */
    public static WorldInfoSnapshot defaultCompatible(
        String worldName, String loginServerAddress, String worldStatus) {
      String safeName = Objects.requireNonNullElse(worldName, "");
      return new WorldInfoSnapshot(
          1L, safeName, safeName, loginServerAddress, worldStatus, 500L, 77L, false, "", "");
    }

    /** Returns a copy switched to maintenance status with character creation disabled. */
    public WorldInfoSnapshot withMaintenance(String maintenanceStatus) {
      String status =
          (maintenanceStatus == null || maintenanceStatus.isBlank())
              ? DEFAULT_MAINTENANCE_STATUS
              : maintenanceStatus;
      return new WorldInfoSnapshot(
          worldNumber,
          worldId,
          worldName,
          loginServerAddress,
          status,
          totalCapacity,
          totalPlayerCount,
          true,
          bannerListUrl,
          errorReportUrl);
    }

    /** Returns a copy with restored status text and character-creation flag. */
    public WorldInfoSnapshot withRestored(String restoredStatus, boolean restoredCreateDisabled) {
      return new WorldInfoSnapshot(
          worldNumber,
          worldId,
          worldName,
          loginServerAddress,
          restoredStatus == null ? "" : restoredStatus,
          totalCapacity,
          totalPlayerCount,
          restoredCreateDisabled,
          bannerListUrl,
          errorReportUrl);
    }

    /** Returns a copy with updated live capacity and online player count. */
    public WorldInfoSnapshot withCounts(long capacity, long playerCount) {
      return new WorldInfoSnapshot(
          worldNumber,
          worldId,
          worldName,
          loginServerAddress,
          worldStatus,
          capacity,
          playerCount,
          playerCreateDisabled,
          bannerListUrl,
          errorReportUrl);
    }
  }

  /**
   * Encodes {@code SessionSystem::SetShutDownInfo} (0xAD41) payload body:
   * {@code Shutdown|i32|0|0;KickTime|i32|0|0} (fixed 8 bytes, little-endian).
   *
   * @throws IllegalArgumentException if {@code kickTimeSeconds < 0}
   */
  public static byte[] encodeSetShutdownInfoBody(int shutdownFlag, int kickTimeSeconds) {
    if (kickTimeSeconds < 0) {
      throw new IllegalArgumentException(
          "kickTimeSeconds must be >= 0, got: " + kickTimeSeconds);
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(shutdownFlag));
    writer.u32(Integer.toUnsignedLong(kickTimeSeconds));
    return writer.toByteArray();
  }

  /**
   * Encodes a {@code SessionSystem::SetShutDownInfo} (0xAD41) {@link Packet} with a fresh byte[].
   */
  public static Packet encodeSetShutdownInfo(int shutdownFlag, int kickTimeSeconds) {
    return new Packet(OP_SET_SHUTDOWN_INFO, encodeSetShutdownInfoBody(shutdownFlag, kickTimeSeconds));
  }

  /** Shortcut encoding a shutdown cancellation frame ({@code Shutdown=0, KickTime=0}). */
  public static Packet encodeShutdownCancel() {
    return encodeSetShutdownInfo(SHUTDOWN_FLAG_CANCEL, 0);
  }

  /**
   * Encodes {@code SessionSystem::WorldInfo} (0xFF6D) payload body strictly following all 11 fields
   * of {@code p12_s2c_catalog.tsv:L807}.
   */
  public static byte[] encodeWorldInfoBody(WorldInfoSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    PacketWriter writer = new PacketWriter();
    writer.u16(WORLD_INFO_TAG16).u16(WORLD_INFO_TYPE16);
    writer.u32(snapshot.worldNumber());
    writer.bytes(RoleListBuilder.wstr(snapshot.worldId()));
    writer.bytes(RoleListBuilder.wstr(snapshot.worldName()));
    writer.bytes(RoleListBuilder.wstr(snapshot.loginServerAddress()));
    writer.bytes(RoleListBuilder.wstr(snapshot.worldStatus()));
    writer.u32(snapshot.totalCapacity());
    writer.u32(snapshot.totalPlayerCount());
    writer.u8(snapshot.playerCreateDisabled() ? 1 : 0);
    writer.bytes(RoleListBuilder.wstr(snapshot.bannerListUrl()));
    writer.bytes(RoleListBuilder.wstr(snapshot.errorReportUrl()));
    return writer.toByteArray();
  }

  /** Encodes a {@code SessionSystem::WorldInfo} (0xFF6D) {@link Packet} with a fresh byte[]. */
  public static Packet encodeWorldInfo(WorldInfoSnapshot snapshot) {
    return new Packet(OP_WORLD_INFO, encodeWorldInfoBody(snapshot));
  }

  /**
   * Self-check verifying:
   * 1. {@link WorldStatusPush#selfCheck()} passes.
   * 2. Default {@code 0xFF6D} encoding is byte-for-byte identical to {@link WorldStatusPush#buildBody}.
   * 3. Both default and dynamic maintenance {@code 0xFF6D} frames round-trip via
   *    {@link P12BinaryWireCodec#decodeS2c(int, byte[])}.
   * 4. Both active and cancel {@code 0xAD41} frames are 8 bytes and round-trip via
   *    {@link P12BinaryWireCodec#decodeS2c(int, byte[])}.
   */
  public static void verifyWireParity() {
    WorldStatusPush.selfCheck();

    String defaultWorldName = "\u4e00\u533a \u5b8c\u7f8e\u4e16\u754c";
    String defaultGateway = "127.0.0.1:39036";
    String defaultStatus = "COMFORTABLE";

    byte[] legacyBody = WorldStatusPush.buildBody(defaultWorldName, defaultGateway, defaultStatus);
    WorldInfoSnapshot defaultSnapshot =
        WorldInfoSnapshot.defaultCompatible(defaultWorldName, defaultGateway, defaultStatus);
    Packet defaultPacket = encodeWorldInfo(defaultSnapshot);

    if (defaultPacket.opcode() != OP_WORLD_INFO) {
      throw new IllegalStateException("Unexpected 0xFF6D opcode: " + defaultPacket.opcode());
    }
    if (!Arrays.equals(legacyBody, defaultPacket.body())) {
      throw new IllegalStateException(
          "0xFF6D default body mismatch vs WorldStatusPush.buildBody | expected="
              + Hex.toHex(legacyBody)
              + " actual="
              + Hex.toHex(defaultPacket.body()));
    }

    Map<String, Object> decodedDefault =
        P12BinaryWireCodec.decodeS2c(OP_WORLD_INFO, defaultPacket.body());
    verifyWorldInfoFields(defaultSnapshot, decodedDefault);

    WorldInfoSnapshot maintenanceSnapshot =
        new WorldInfoSnapshot(
            2L,
            "world-02",
            defaultWorldName,
            defaultGateway,
            DEFAULT_MAINTENANCE_STATUS,
            1000L,
            128L,
            true,
            "https://banner.example/list",
            "https://error.example/report");
    Packet maintenancePacket = encodeWorldInfo(maintenanceSnapshot);
    Map<String, Object> decodedMaintenance =
        P12BinaryWireCodec.decodeS2c(OP_WORLD_INFO, maintenancePacket.body());
    verifyWorldInfoFields(maintenanceSnapshot, decodedMaintenance);

    Packet activeShutdown = encodeSetShutdownInfo(SHUTDOWN_FLAG_ACTIVE, 600);
    if (activeShutdown.opcode() != OP_SET_SHUTDOWN_INFO || activeShutdown.bodyLength() != 8) {
      throw new IllegalStateException(
          "Unexpected 0xAD41 active frame: op="
              + activeShutdown.opcode()
              + " len="
              + activeShutdown.bodyLength());
    }
    Map<String, Object> decodedActive =
        P12BinaryWireCodec.decodeS2c(OP_SET_SHUTDOWN_INFO, activeShutdown.body());
    verifyFieldEquals("Shutdown", 1L, decodedActive.get("Shutdown"));
    verifyFieldEquals("KickTime", 600L, decodedActive.get("KickTime"));

    Packet cancelShutdown = encodeShutdownCancel();
    if (cancelShutdown.bodyLength() != 8) {
      throw new IllegalStateException(
          "Unexpected 0xAD41 cancel frame len=" + cancelShutdown.bodyLength());
    }
    Map<String, Object> decodedCancel =
        P12BinaryWireCodec.decodeS2c(OP_SET_SHUTDOWN_INFO, cancelShutdown.body());
    verifyFieldEquals("Shutdown", 0L, decodedCancel.get("Shutdown"));
    verifyFieldEquals("KickTime", 0L, decodedCancel.get("KickTime"));
  }

  private static void verifyWorldInfoFields(
      WorldInfoSnapshot expected, Map<String, Object> decoded) {
    verifyFieldEquals("WorldNumber", expected.worldNumber(), decoded.get("WorldNumber"));
    verifyFieldEquals("WorldId", expected.worldId(), decoded.get("WorldId"));
    verifyFieldEquals("WorldName", expected.worldName(), decoded.get("WorldName"));
    verifyFieldEquals(
        "LoginServerAddress", expected.loginServerAddress(), decoded.get("LoginServerAddress"));
    verifyFieldEquals("WorldStatus", expected.worldStatus(), decoded.get("WorldStatus"));
    verifyFieldEquals("TotalCapacity", expected.totalCapacity(), decoded.get("TotalCapacity"));
    verifyFieldEquals(
        "TotalPlayerCount", expected.totalPlayerCount(), decoded.get("TotalPlayerCount"));
    verifyFieldEquals(
        "PlayerCreateDisabled", expected.playerCreateDisabled(), decoded.get("PlayerCreateDisabled"));
    verifyFieldEquals("BannerListUrl", expected.bannerListUrl(), decoded.get("BannerListUrl"));
    verifyFieldEquals("ErrorReportUrl", expected.errorReportUrl(), decoded.get("ErrorReportUrl"));
  }

  private static void verifyFieldEquals(String fieldName, Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
      throw new IllegalStateException(
          "Wire decode mismatch for field "
              + fieldName
              + " | expected="
              + expected
              + " actual="
              + actual);
    }
  }

  private static void validateU32(String fieldName, long value) {
    if (value < 0L || value > MAX_U32) {
      throw new IllegalArgumentException(
          fieldName + " must be in [0, 4294967295], got: " + value);
    }
  }
}
