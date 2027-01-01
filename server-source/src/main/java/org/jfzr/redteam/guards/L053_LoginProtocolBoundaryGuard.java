/* 【模块职责】提供登录与切线协议边界的零冲突守卫，校验登录包尾字节、窄字符串、切线信封尾、封禁复核、异常撤销及 ShutDown 票据吊销。
 * 【上游入口与下游输出】供合并窗口由 ClientLogon、LoginBusinessFrames、GatewayHandler 与 GatewayBusinessRequests 1 行接线调用；依赖既有协议与会话类型。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；不修改入参字节数组，失败与关闭路径先 revoke 会话再吊销票据并关闭连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改边界上限、信封尾或 ShutDown 规则后运行 L053_LoginProtocolBoundaryFuzzTest 与 test.py。
 */

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;

public final class L053_LoginProtocolBoundaryGuard {
  public static final int OP_LOGON = 28971;
  public static final int OP_SWITCH_CHANNEL = 46725;
  public static final int OP_GATEWAY_SHUTDOWN = 58185;
  public static final int MAX_LOGIN_KEY_BYTES = 256;
  public static final int MAX_GAME_SIGNATURE_BYTES = 512;
  private static final int ENVELOPE_TRAILER_BYTES = 3;

  private L053_LoginProtocolBoundaryGuard() {}

  public static ClientLogon validateClientLogonPacket(Packet packet) {
    if (packet == null || packet.opcode() != OP_LOGON) {
      throw new IllegalArgumentException("Not a LogOn packet");
    }
    byte[] body = packet.body();
    if (body == null) {
      throw new IllegalArgumentException("Empty LogOn packet body");
    }

    PacketReader reader = new PacketReader(body);
    String account = QuestCodec.readString(reader);
    String portalUserId = QuestCodec.readString(reader);
    String loginKey = readStrictNarrow(reader, MAX_LOGIN_KEY_BYTES, "loginKey");
    boolean otp = readStrictFlag(reader);
    boolean inGameWeb = readStrictFlag(reader);
    String gameSignature = readStrictNarrow(reader, MAX_GAME_SIGNATURE_BYTES, "gameSignature");
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing bytes in LogOn packet: " + reader.remaining());
    }
    return new ClientLogon(account, portalUserId, loginKey, otp, inGameWeb, gameSignature);
  }

  public static boolean isValidNativeEnvelopeTrailer(int opcode, byte[] body, int payloadLength) {
    if (body == null || payloadLength < 0 || body.length != payloadLength + ENVELOPE_TRAILER_BYTES) {
      return false;
    }
    try {
      NativeRequestEnvelope.payload(new Packet(opcode, body), payloadLength, payloadLength);
      return true;
    } catch (IllegalArgumentException invalidEnvelope) {
      return false;
    }
  }

  public static boolean verifySwitchClaimEnvelopeTrailer(byte[] body, PacketReader reader) {
    if (body == null || reader == null) {
      return false;
    }
    return validateSwitchClaimTrailer(body, reader.position(), reader.remaining(), true);
  }

  public static boolean validateSwitchClaimTrailer(byte[] body, int offsetAfterKey, int remaining) {
    return validateSwitchClaimTrailer(body, offsetAfterKey, remaining, true);
  }

  public static boolean validateSwitchClaimTrailer(
      byte[] body, int offsetAfterKey, int remaining, boolean allowEnvelopeTrailer) {
    if (body == null || offsetAfterKey < 0 || remaining < 0) {
      return false;
    }
    if (offsetAfterKey > body.length || remaining != body.length - offsetAfterKey) {
      return false;
    }
    if (remaining == 0) {
      return true;
    }
    if (!allowEnvelopeTrailer || remaining != ENVELOPE_TRAILER_BYTES) {
      return false;
    }
    return isValidNativeEnvelopeTrailer(OP_SWITCH_CHANNEL, body, offsetAfterKey);
  }

  public static boolean canIssueSwitchTicket(AccountDao.Account account) {
    return account != null && account.id() > 0L && !account.banned();
  }

  public static void requireSwitchTicketEligible(AccountDao.Account account) {
    if (!canIssueSwitchTicket(account)) {
      throw new IllegalArgumentException("Account is not eligible for switch channel ticket");
    }
  }

  public static void revokeAndCloseOnLogonFailure(Session session, Runnable closeAction) {
    try {
      if (session != null) {
        session.revoke();
      }
    } finally {
      if (closeAction != null) {
        closeAction.run();
      }
    }
  }

  public static void onGatewayShutdown(Session session, Runnable revokeTickets) {
    try {
      if (session != null) {
        session.shutdownRequested(true);
        session.revoke();
      }
      if (revokeTickets != null) {
        revokeTickets.run();
      }
    } finally {
      if (session != null && session.channel() != null) {
        session.channel().close();
      }
    }
  }

  private static String readStrictNarrow(PacketReader reader, int maxBytes, String fieldName) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Missing native narrow string length: " + fieldName);
    }
    int length = reader.u16();
    if (length < 1 || length > maxBytes || length > reader.remaining()) {
      throw new IllegalArgumentException(
          "Invalid native narrow string length for " + fieldName + ": " + length);
    }
    byte[] bytes = reader.bytes(length);
    if (bytes[length - 1] != 0) {
      throw new IllegalArgumentException("Missing native narrow string terminator: " + fieldName);
    }
    if (containsEmbeddedNull(bytes, length - 1)) {
      throw new IllegalArgumentException("Embedded null byte in native narrow string: " + fieldName);
    }
    return new String(bytes, 0, length - 1, StandardCharsets.ISO_8859_1);
  }

  private static boolean containsEmbeddedNull(byte[] bytes, int payloadLength) {
    for (int index = 0; index < payloadLength; index++) {
      if (bytes[index] == 0) {
        return true;
      }
    }
    return false;
  }

  private static boolean readStrictFlag(PacketReader reader) {
    int value = reader.u8();
    if (value > 1) {
      throw new IllegalArgumentException("Invalid native boolean");
    }
    return value == 1;
  }
}
