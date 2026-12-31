/* 【模块职责】交易请求严格按已知字段与长度解包，禁止把失效的选槽降级为虚构 UID。
 * 【上游入口与下游输出】P12SocialService 将真实上行交给此类，返回去除原生尾部且已核对的交易业务体。
 * 【线程模型与不变量】纯解析；客户端不能用多余高位别名选择另一个背包格，也不能以零数量发出要约。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字段时使用 ZenithLedgerRegression 的错误长度、高位错槽、单方确认反例。
 */

package org.jfzr.economy.zenith;

import org.jfzr.economy.TradeTransactionService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

public final class TradeWire {
  private TradeWire() {}

  private static final int OP_TRADE_CANCEL = 0x91E0;

  public static Packet decode(Session session, Packet packet) {
    if (packet == null) {
      return null;
    }
    int opcode = packet.opcode();
    if (opcode != OP_TRADE_CANCEL && !isOnlineTownAlive(session)) {
      return null;
    }
    boolean allowLegacyConfirm = TradeTransactionService.allowLegacyZeroByteConfirm();
    int size = switch (opcode) {
      case 0xFDC8 -> 6;
      case 0xA631 -> 4;
      case 0x7FAB -> 16;
      case 0x410E -> 8;
      case 0xD57C, 0x5005 -> allowLegacyConfirm ? 0 : 4;
      case OP_TRADE_CANCEL -> 0;
      default -> -1;
    };
    if (size < 0) {
      return null;
    }
    int maxSize = switch (opcode) {
      case 0xFDC8 -> 516;
      case 0xD57C, 0x5005 -> 4;
      default -> size;
    };
    byte[] body = EconomyEnvelope.body(session, packet, size, maxSize);
    if (body == null || !isValidPayload(opcode, body, allowLegacyConfirm)) {
      return null;
    }
    return new Packet(opcode, body);
  }

  private static boolean isOnlineTownAlive(Session session) {
    if (session == null || session.channel() == null) {
      return true;
    }
    String dungeonRunId = session.dungeonRunId();
    return session.villageEntry()
        && session.characterId() > 0
        && session.combatPlayerHp() > 0.0
        && (dungeonRunId == null || dungeonRunId.isBlank());
  }

  private static boolean isValidPayload(int opcode, byte[] body, boolean allowLegacyConfirm) {
    var reader = new PacketReader(body);
    if (opcode == 0xD57C || opcode == 0x5005) {
      boolean validLen = allowLegacyConfirm
          ? (body.length == 0 || body.length == 4)
          : body.length == 4;
      if (!validLen || (body.length == 4 && reader.u32() > Integer.MAX_VALUE)) {
        return false;
      }
    }
    if (opcode == 0xFDC8 && (reader.u16() * 2 + 2 != body.length
        || body[body.length - 1] != 0 || body[body.length - 2] != 0)) {
      return false;
    }
    if (opcode == 0x7FAB) {
      long index = reader.u32();
      long tab = reader.u32();
      long slot = reader.u32();
      long count = reader.u32();
      if (index > 4095 || tab > 65535 || slot > 4095 || count <= 0 || count > Integer.MAX_VALUE) {
        return false;
      }
    }
    return true;
  }
}
