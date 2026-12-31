// 【模块职责】作为 L012 全部 9 项卡牌收藏协议的单一事务内总路由器，统一调度、三轨回包与提交后同步钩子。
// 【上下游】次日由 Phase9WireCardCollection.cards 事务内委托调用；下游分派状态机、经济守卫、分解守卫、道具处理器与同步钩子。
// 【线程模型与不变量】无共享可变状态；dispatchInTxn 复用调用方 WriteTxn，standalone 入口在提交后触发 L012CardSyncAndCacheHook。
// 【安全修改指南（供人类与轻量 AI 阅读）】所有业务拒单在 dispatchInTxn 内统一抛 IllegalArgumentException；改后运行 L012EndToEndClosureTest。
package org.jfzr.expansion.l012;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;

/** Single authoritative in-transaction protocol router for L012 card collection opcodes. */
public final class L012CardProtocolRouter {
  public static final int OP_MAKE_RANDOM_CARD = 0x135B;
  public static final int OP_REDRAW_CARD = 0xB5E2;
  public static final int OP_DECISION_CARD = 0x9077;
  public static final int OP_DECISION_ALL_CARD = 0x1CDC;
  public static final int OP_MAKE_CARD = 0x7151;
  public static final int OP_DISASSEMBLE_CARD = 0x9510;
  public static final int OP_DISASSEMBLE_ALL_CARD = 0xF3B8;
  public static final int OP_CARD_LEVEL_UP = 0x544F;
  public static final int OP_USE_CARD_ITEM = 0x4FBB;

  private static final int MAX_REPLY_BYTES = 65520;
  private static final Set<Integer> SUPPORTED_OPCODES =
      Set.of(
          OP_MAKE_RANDOM_CARD,
          OP_REDRAW_CARD,
          OP_DECISION_CARD,
          OP_DECISION_ALL_CARD,
          OP_MAKE_CARD,
          OP_DISASSEMBLE_CARD,
          OP_DISASSEMBLE_ALL_CARD,
          OP_CARD_LEVEL_UP,
          OP_USE_CARD_ITEM);

  private record TxnDispatchResult(long accountId, int value) {}

  private L012CardProtocolRouter() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static int dispatch(
      Database db, long ownerCharacterId, Phase9Wire.Request request, String resourceRoot)
      throws SQLException {
    return dispatch(
        db,
        ownerCharacterId,
        request,
        resourceRoot,
        Clock.systemUTC(),
        null,
        L012CardSyncAndCacheHook.defaultHook(),
        null,
        null);
  }

  public static int dispatch(
      Database db,
      long ownerCharacterId,
      Phase9Wire.Request request,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng,
      L012CardSyncAndCacheHook syncHook,
      GameContext ctx,
      Session session)
      throws SQLException {
    if (db == null || ownerCharacterId <= 0 || request == null || request.shape() == null) {
      throw new IllegalArgumentException("Invalid L012 card dispatch arguments");
    }
    int op = request.shape().opcode();
    if (!supports(op)) {
      throw new IllegalArgumentException("Unsupported L012 card opcode: 0x" + Integer.toHexString(op));
    }
    long accountId;
    int result;
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      accountId = L012AccountPointLedger.resolveAccountId(connection, ownerCharacterId);
      result = dispatchInTxn(connection, ownerCharacterId, accountId, request, resourceRoot, clock, rng);
      tx.commit();
    }
    L012CardSyncAndCacheHook hook =
        syncHook == null ? L012CardSyncAndCacheHook.defaultHook() : syncHook;
    hook.onCardWriteCommitted(accountId, op, true, ctx, session);
    return result;
  }

  public static int dispatchInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      Phase9Wire.Request request,
      String resourceRoot)
      throws SQLException {
    return dispatchInTxn(
        connection, ownerCharacterId, accountId, request, resourceRoot, Clock.systemUTC(), null);
  }

  public static int dispatchInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      Phase9Wire.Request request,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng)
      throws SQLException {
    if (connection == null || ownerCharacterId <= 0 || accountId <= 0
        || request == null || request.shape() == null) {
      throw new IllegalArgumentException("Invalid L012 in-transaction dispatch arguments");
    }
    int op = request.shape().opcode();
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    try {
      return executeOpcodeInTxn(
          connection, ownerCharacterId, accountId, op, request, resourceRoot, effectiveClock, rng);
    } catch (IllegalStateException businessRejection) {
      if (businessRejection.getCause() == null) {
        throw new IllegalArgumentException(businessRejection.getMessage(), businessRejection);
      }
      throw businessRejection;
    }
  }

  public static Packet dispatchPacket(
      Database db, long characterId, Packet packet, Clock clock) throws Exception {
    return dispatchPacket(
        db, null, characterId, packet, null, clock, null, L012CardSyncAndCacheHook.defaultHook(), null, null);
  }

  public static Packet dispatchPacket(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Packet packet,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng,
      L012CardSyncAndCacheHook syncHook,
      GameContext ctx,
      Session session)
      throws Exception {
    if (db == null || characterId <= 0 || packet == null || !supports(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported or incomplete L012 card request");
    }
    Phase9Wire.Request request = Phase9Wire.decode(packet);
    return dispatchRequest(db, lane, characterId, request, resourceRoot, clock, rng, syncHook, ctx, session);
  }

  public static Packet dispatchRequest(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Phase9Wire.Request request,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng,
      L012CardSyncAndCacheHook syncHook,
      GameContext ctx,
      Session session)
      throws Exception {
    if (db == null || characterId <= 0 || request == null || request.shape() == null
        || !supports(request.shape().opcode())) {
      throw new IllegalArgumentException("Unsupported or incomplete L012 card request");
    }
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    int op = request.shape().opcode();
    long accountId = resolveAccountId(db, lane, characterId);
    int status = executeTransactional(db, lane, characterId, accountId, request, resourceRoot, effectiveClock, rng);
    if (status == 0) {
      L012CardSyncAndCacheHook hook =
          syncHook == null ? L012CardSyncAndCacheHook.defaultHook() : syncHook;
      hook.onCardWriteCommitted(accountId, op, true, ctx, session);
    }
    return encodeReplyPacket(db, lane, accountId, request, status, effectiveClock);
  }

  public static Packet encodeReply(
      Connection connection, long accountId, Phase9Wire.Request request, int status, Clock clock)
      throws SQLException {
    Packet reply = L012AccountPointLedger.encodeCardReply(connection, accountId, request, status, clock);
    if (reply.bodyLength() >= MAX_REPLY_BYTES) {
      throw new IllegalStateException("L012 reply exceeds packet frame limit");
    }
    return reply;
  }

  private static int executeOpcodeInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      int op,
      Phase9Wire.Request request,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng)
      throws SQLException {
    return switch (op) {
      case OP_MAKE_RANDOM_CARD ->
          L012CardDrawStateMachine.makeRandomCardInTxn(
                  connection, accountId, request.text(0), request.i(1), clock, rng, resourceRoot)
              .created()
              .size();
      case OP_REDRAW_CARD -> {
        L012CardDrawStateMachine.redrawCardInTxn(
            connection, accountId, request.oid(0), clock, rng, resourceRoot);
        yield 1;
      }
      case OP_DECISION_CARD ->
          L012CardDrawStateMachine.decisionCardInTxn(
              connection, accountId, request.oid(0), clock, resourceRoot);
      case OP_DECISION_ALL_CARD ->
          L012CardDrawStateMachine.decisionAllCardInTxn(
              connection, accountId, request.i(0), clock, resourceRoot);
      case OP_MAKE_CARD ->
          guardFor(resourceRoot)
              .makeCardInTxn(connection, accountId, request.text(0), request.i(1))
              .count();
      case OP_DISASSEMBLE_CARD ->
          L012CardDisassembleGuard.disassembleCardInTxn(
              connection, ownerCharacterId, accountId, request.text(0), request.i(1), resourceRoot);
      case OP_DISASSEMBLE_ALL_CARD ->
          L012CardDisassembleGuard.disassembleAllByGradeInTxn(
              connection, ownerCharacterId, accountId, request.i(0), resourceRoot);
      case OP_CARD_LEVEL_UP ->
          L012CardDisassembleGuard.upgradeCardStarInTxn(
              connection, accountId, request.text(0), request.i(1), resourceRoot);
      case OP_USE_CARD_ITEM ->
          L012UseCardItemHandler.useCardItemInTxn(
                  connection,
                  accountId,
                  ownerCharacterId,
                  request.i(0),
                  L012UseCardItemHandler.DEFAULT_CARD_ITEM_TAB,
                  request.i(1),
                  clock.instant())
              .count();
      default ->
          throw new IllegalArgumentException(
              "Unsupported L012 card opcode: 0x" + Integer.toHexString(op));
    };
  }

  private static int executeTransactional(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      long accountId,
      Phase9Wire.Request request,
      String resourceRoot,
      Clock clock,
      RandomGenerator rng)
      throws Exception {
    try {
      if (lane != null) {
        lane.write(
            true,
            connection ->
                dispatchInTxn(connection, characterId, accountId, request, resourceRoot, clock, rng));
      } else {
        try (Connection connection = db.open();
            WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
          dispatchInTxn(connection, characterId, accountId, request, resourceRoot, clock, rng);
          tx.commit();
        }
      }
      return 0;
    } catch (IllegalArgumentException | ArithmeticException rejected) {
      return 1;
    }
  }

  private static long resolveAccountId(
      Database db, SqliteWriteBatchEngine lane, long characterId) throws Exception {
    if (lane != null) {
      return lane.read(connection -> L012AccountPointLedger.resolveAccountId(connection, characterId));
    }
    try (Connection connection = db.open()) {
      return L012AccountPointLedger.resolveAccountId(connection, characterId);
    }
  }

  private static Packet encodeReplyPacket(
      Database db,
      SqliteWriteBatchEngine lane,
      long accountId,
      Phase9Wire.Request request,
      int status,
      Clock clock)
      throws Exception {
    if (lane != null) {
      return lane.read(connection -> encodeReply(connection, accountId, request, status, clock));
    }
    try (Connection connection = db.open()) {
      return encodeReply(connection, accountId, request, status, clock);
    }
  }

  private static L012CardEconomyGuard guardFor(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return L012CardEconomyGuard.defaultGuard();
    }
    return L012CardEconomyGuard.fromResourceRoot(Path.of(resourceRoot));
  }
}
