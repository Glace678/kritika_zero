// 【模块职责】声明 SecuritySystem 五条 C2S 安全遥测协议常量与白名单判定，严格排除 DevEnvSystem。
// 【上游入口与下游输出】供 SecurityTelemetryCodec、SecurityTelemetryRouter 与后续主路由挂载查询。
// 【线程模型与不变量】纯无状态常量工具类，线程安全；DevEnvSystem(0x0019/0x764E/0xA528) 恒返回 false。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁将 DevEnvSystem 协议加入白名单，变更后运行 L001SecurityTelemetryEnforcementTest。

package org.jfzr.expansion.l001;

/**
 * C2S opcode whitelist for {@code Apple::Protocol::ToServer::SecuritySystem} telemetry packets.
 *
 * <p>{@code DevEnvSystem} opcodes ({@code 0x0019}, {@code 0x764E}, {@code 0xA528}) are explicitly
 * excluded from this whitelist and {@link #supports(int)} always returns {@code false} for them.
 */
public final class SecurityTelemetryOpcodes {
  public static final int OP_CHECK_RESOURCE_HASH = 0x35DF;
  public static final int OP_PACKET_SEND_STATISTICS = 0x38F0;
  public static final int OP_CHECK_DLL_HASH = 0xA14C;
  public static final int OP_DISCARDED_PACKETS = 0xD9D9;
  public static final int OP_BEING_DEBUGGED = 0xDCE6;

  private static final int[] ALL_OPCODES = {
    OP_CHECK_RESOURCE_HASH,
    OP_PACKET_SEND_STATISTICS,
    OP_CHECK_DLL_HASH,
    OP_DISCARDED_PACKETS,
    OP_BEING_DEBUGGED
  };

  private SecurityTelemetryOpcodes() {}

  /** Returns {@code true} only for the 5 SecuritySystem C2S telemetry opcodes. */
  public static boolean supports(int opcode) {
    return switch (opcode) {
      case OP_CHECK_RESOURCE_HASH,
          OP_PACKET_SEND_STATISTICS,
          OP_CHECK_DLL_HASH,
          OP_DISCARDED_PACKETS,
          OP_BEING_DEBUGGED -> true;
      default -> false;
    };
  }

  /** Returns the canonical protocol name for a supported opcode, or {@code "UNKNOWN"}. */
  public static String nameOf(int opcode) {
    return switch (opcode) {
      case OP_CHECK_RESOURCE_HASH -> "CheckResourceHash";
      case OP_PACKET_SEND_STATISTICS -> "PacketSendStatistics";
      case OP_CHECK_DLL_HASH -> "CheckDllHash";
      case OP_DISCARDED_PACKETS -> "DiscardedPackets";
      case OP_BEING_DEBUGGED -> "BeingDebugged";
      default -> "UNKNOWN";
    };
  }

  /** Returns a defensive copy of all 5 supported opcodes. */
  public static int[] allOpcodes() {
    return ALL_OPCODES.clone();
  }
}
