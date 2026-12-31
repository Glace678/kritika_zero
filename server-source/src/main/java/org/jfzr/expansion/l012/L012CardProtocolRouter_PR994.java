// 【模块职责】路由并编解码 L012 抽卡闭环协议（0x135B/0xB5E2/0x9077/0x1CDC），输出标准微秒时间回包。
// 【上下游】次日集成挂载于 FeatureCommandRouter.endgameRequest 之前，委托 L012CardDrawStateMachine 与 L012CardExpirationCodec。
// 【线程模型与不变量】无共享可变状态；支持 -Djfzr.l012.cardDraw=false 瞬时回退；业务拒单统一返回 status=1 且零脏写。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁更改回包字段标签与顺序；改编码后运行 L012PendingDrawClosureTest。
package org.jfzr.expansion.l012;

import static org.jfzr.protocol.Phase9Wire.wide;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L012CardProtocolRouter_PR994 {
  public static final int OP_MAKE_RANDOM_CARD = 0x135B;
  public static final int OP_REDRAW_CARD = 0xB5E2;
  public static final int OP_DECISION_CARD = 0x9077;
  public static final int OP_DECISION_ALL_CARD = 0x1CDC;

  private static final String FLAG_KEY = "jfzr.l012.cardDraw";
  private static final int MAX_REPLY_BYTES = 65520;
  private static final Set<Integer> HANDLED_OPCODES =
      Set.of(OP_MAKE_RANDOM_CARD, OP_REDRAW_CARD, OP_DECISION_CARD, OP_DECISION_ALL_CARD);
  private static final Logger LOG = LoggerFactory.getLogger(L012CardProtocolRouter_PR994.class);

  private L012CardProtocolRouter_PR994() {}

  public static boolean isEnabled() {
    String raw = System.getProperty(FLAG_KEY);
    return raw == null || raw.isBlank() || Boolean.parseBoolean(raw.trim());
  }

  public static boolean supports(int opcode) {
    return HANDLED_OPCODES.contains(opcode);
  }

  public static boolean tryHandle(
      GameContext ctx, Session session, Packet packet, SqliteWriteBatchEngine lane) {
    return tryHandle(ctx, session, packet, lane, Clock.systemUTC());
  }

  public static boolean tryHandle(
      GameContext ctx, Session session, Packet packet, SqliteWriteBatchEngine lane, Clock clock) {
    if (!isEnabled()
        || ctx == null
        || session == null
        || packet == null
        || !supports(packet.opcode())
        || !ctx.database().solo().enabled()) {
      return false;
    }
    long characterId = session.characterId();
    if (characterId <= 0) {
      return true;
    }
    try {
      Packet reply = dispatch(ctx.database(), lane, characterId, packet, clock, null);
      ctx.sendPacket(session, reply);
    } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException malformed) {
      LOG.debug(
          "Rejected L012 card opcode 0x{}: {}",
          Integer.toHexString(packet.opcode()),
          malformed.getMessage());
    } catch (Exception internal) {
      LOG.error("L012 card transaction failed for opcode 0x{}", Integer.toHexString(packet.opcode()), internal);
    }
    return true;
  }

  public static Packet dispatch(Database db, long characterId, Packet packet, Clock clock)
      throws Exception {
    return dispatch(db, null, characterId, packet, clock, null);
  }

  public static Packet dispatch(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Packet packet,
      Clock clock,
      RandomGenerator rng)
      throws Exception {
    if (db == null || characterId <= 0 || packet == null || !supports(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported or incomplete L012 card request");
    }
    Phase9Wire.Request request = Phase9Wire.decode(packet);
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    int status = executeRequest(db, lane, characterId, request, effectiveClock, rng);
    return encodeReply(db, lane, characterId, request, status, effectiveClock);
  }

  private static int executeRequest(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Phase9Wire.Request request,
      Clock clock,
      RandomGenerator rng)
      throws Exception {
    int op = request.shape().opcode();
    try {
      switch (op) {
        case OP_MAKE_RANDOM_CARD ->
            L012CardDrawStateMachine.makeRandomCard(
                db, lane, characterId, request.text(0), request.i(1), clock, rng);
        case OP_REDRAW_CARD ->
            L012CardDrawStateMachine.redrawCard(
                db, lane, characterId, request.oid(0), clock, rng);
        case OP_DECISION_CARD ->
            L012CardDrawStateMachine.decisionCard(db, lane, characterId, request.oid(0), clock);
        case OP_DECISION_ALL_CARD ->
            L012CardDrawStateMachine.decisionAllCard(db, lane, characterId, request.i(0), clock);
        default -> throw new IllegalArgumentException("Unsupported L012 opcode");
      }
      return 0;
    } catch (IllegalArgumentException | ArithmeticException rejected) {
      return 1;
    }
  }

  private static Packet encodeReply(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Phase9Wire.Request request,
      int status,
      Clock clock)
      throws Exception {
    int op = request.shape().opcode();
    boolean success = status == 0;
    PacketWriter writer = new PacketWriter().u32(status);
    if (op == OP_REDRAW_CARD) {
      writePendingArray(db, lane, characterId, writer, "Cards", success, clock);
    } else {
      writeCardReplyBody(db, lane, characterId, request, writer, op, success, clock);
    }
    if (writer.size() >= MAX_REPLY_BYTES) {
      throw new IllegalStateException("L012 reply exceeds packet frame limit");
    }
    return new Packet(request.shape().response(), writer.toByteArray());
  }

  private static void writeCardReplyBody(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Phase9Wire.Request request,
      PacketWriter writer,
      int op,
      boolean success,
      Clock clock)
      throws Exception {
    if (op == OP_DECISION_ALL_CARD) {
      writer.u32(request.i(0));
    } else if (op == OP_DECISION_CARD) {
      writer.u64(request.oid(0));
    }
    writeOwnedCardsMap(db, lane, characterId, writer, success);
    if (op == OP_MAKE_RANDOM_CARD) {
      writePendingArray(db, lane, characterId, writer, "RedrawCardCollectionCards", success, clock);
      long points = L012CardDrawStateMachine.readPoints(db, lane, characterId);
      writer.u32(points).u32(0).u32(0);
    }
  }

  private static void writeOwnedCardsMap(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      PacketWriter writer,
      boolean includeRows)
      throws Exception {
    List<L012CardDrawStateMachine.OwnedCard> owned =
        includeRows ? L012CardDrawStateMachine.listOwnedCards(db, lane, characterId) : List.of();
    writeGroup(writer, "Cards", true, owned.size());
    for (int i = 0; i < owned.size(); i++) {
      L012CardDrawStateMachine.OwnedCard card = owned.get(i);
      wide(writer, card.cardId())
          .fieldTag("item_second_" + i)
          .fieldTag("pair")
          .u32(card.count())
          .u32(card.level());
    }
  }

  private static void writePendingArray(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      PacketWriter writer,
      String fieldTag,
      boolean includeRows,
      Clock clock)
      throws Exception {
    List<L012CardDrawStateMachine.PendingCard> pending =
        includeRows
            ? L012CardDrawStateMachine.listActivePendingCards(db, lane, characterId, clock)
            : List.of();
    writeGroup(writer, fieldTag, false, pending.size());
    for (int i = 0; i < pending.size(); i++) {
      L012CardDrawStateMachine.PendingCard row = pending.get(i);
      writer
          .fieldTag("item_" + i)
          .fieldTag("Apple::RedrawCardCollectionCardInfo")
          .u64(row.oidCard())
          .u32(row.cardHash());
      L012CardExpirationCodec.writeAppleDateTime(writer, "ExpirationTime", row.expirationTime())
          .u32(row.redrawCount());
    }
  }

  private static void writeGroup(PacketWriter writer, String fieldTag, boolean map, int count) {
    int containerTag = map ? Phase8EconomyCodec.MAP_TAG : Phase8EconomyCodec.ARRAY_TAG;
    writer.fieldTag(fieldTag).u16(containerTag).u32(count);
  }
}
