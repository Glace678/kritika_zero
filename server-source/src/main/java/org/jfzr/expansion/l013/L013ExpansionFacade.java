// 【模块职责】为 L013 图鉴与纹章扩展提供统一门面，收口异常转换、账号解析与在线协议分发。
// 【上游入口与下游输出】供 Phase9GameplayRouter、RoleBusinessFrames 与登录同步管线极简接线；委托包内各处理器与编解码器。
// 【线程模型与不变量】无受检异常泄漏，绝不替代城镇守卫与离线结算，未受管协议号原样返回 false 不吞包。
// 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后运行 L013ExpansionFacadeTest。

package org.jfzr.expansion.l013;

import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013BookmarkGuardHandler.Outcome;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.Snapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified, checked-exception-free facade for L013 item collection and crest expansion wiring.
 *
 * <p>Callers in shared entry points ({@code Phase9GameplayRouter}, {@code RoleBusinessFrames}, and
 * login sync pipelines) must still enforce session auth, {@code WearSync.selected},
 * {@code isTownOnlyOpcode}, and {@code settleSessionIfNeeded} before delegating here.
 */
public final class L013ExpansionFacade {
  public static final int OP_BOOKMARK = L013BookmarkGuardHandler.OP_MARKING_ITEM_COLLECTION_C2S;
  public static final int OP_REGISTER_COLLECTION = L013ItemCollectionRegisterHandler.OPCODE_REQUEST;
  public static final int OP_ENHANCE_CREST = L013CrestAdvancementHandler.OP_ENHANCE_CREST;
  public static final int OP_GROWTH_CREST = L013CrestAdvancementHandler.OP_GROWTH_CREST;
  public static final int OP_GROWTH_RESET_CREST = L013CrestAdvancementHandler.OP_GROWTH_RESET_CREST;
  public static final int OP_MAKE_CREST_ITEM = L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM;
  public static final int OP_PARTIAL_CREST_SNAPSHOT = L013PartialCrestSnapshotBuilder.OPCODE;
  public static final int OP_SYNC_ITEM_COLLECTION = L013SyncItemCollectionCodec.OPCODE;

  private static final int MAX_BOOKMARK_ENVELOPE_BYTES = 4200;
  private static final Logger LOG = LoggerFactory.getLogger(L013ExpansionFacade.class);
  private static final L013BookmarkGuardHandler BOOKMARK_GUARD = new L013BookmarkGuardHandler();

  private L013ExpansionFacade() {}

  public static L013BookmarkGuardHandler bookmarkGuard() {
    return BOOKMARK_GUARD;
  }

  /**
   * Builds a {@code 0xA78D} partial crest snapshot packet without throwing checked exceptions.
   *
   * <p>On {@link SQLException} or invalid arguments, logs a WARN message and degrades safely to a
   * valid empty {@code CrestInfos} frame so login snapshot assembly is never interrupted.
   */
  public static Packet buildPartialCrestPacketUnchecked(
      Database db, long accountId, long characterId, String accountName, String playerName) {
    String safeAccount = accountName == null ? "" : accountName;
    String safePlayer = playerName == null ? "" : playerName;
    try {
      return L013PartialCrestSnapshotBuilder.buildPacket(
          db, accountId, characterId, safeAccount, safePlayer);
    } catch (SQLException | IllegalArgumentException | IllegalStateException | NullPointerException ex) {
      LOG.warn(
          "[l013] failed building 0xA78D crest snapshot accountId={} characterId={}: {}",
          accountId,
          characterId,
          ex.getMessage());
      return L013PartialCrestSnapshotBuilder.encode(
          new Snapshot(safeAccount, safePlayer, List.of()));
    }
  }

  /**
   * Builds chunked {@code 0x9FB5} item collection sync packets without throwing checked exceptions.
   *
   * <p>On {@link SQLException} or invalid arguments, logs a WARN message and returns an empty list.
   */
  public static List<Packet> buildSyncItemCollectionPacketsUnchecked(Database db, long accountId) {
    try {
      return L013SyncItemCollectionCodec.buildPackets(
          db, accountId, L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES);
    } catch (SQLException | IllegalArgumentException | IllegalStateException | NullPointerException ex) {
      LOG.warn(
          "[l013] failed building 0x9FB5 sync packets accountId={}: {}",
          accountId,
          ex.getMessage());
      return List.of();
    }
  }

  /**
   * Unified online protocol entry point for L013 opcodes.
   *
   * <p>Must be invoked in {@code Phase9GameplayRouter.handle} strictly AFTER
   * {@code WearSync.selected}, {@code isTownOnlyOpcode}, and {@code settleSessionIfNeeded}.
   * Unmanaged opcodes return {@code false} without consuming or replying to the packet.
   */
  public static boolean tryHandleOnline(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return false;
    }
    return switch (packet.opcode()) {
      case OP_BOOKMARK -> handleBookmarkOnline(ctx, session, packet);
      case OP_REGISTER_COLLECTION -> L013ItemCollectionRegisterHandler.tryHandle(ctx, session, packet);
      case OP_ENHANCE_CREST, OP_GROWTH_CREST, OP_GROWTH_RESET_CREST ->
          L013CrestAdvancementHandler.handleOnline(ctx, session, packet);
      case OP_MAKE_CREST_ITEM -> handleMakeCrestOnline(ctx, session, packet);
      default -> false;
    };
  }

  private static boolean handleBookmarkOnline(GameContext ctx, Session session, Packet packet) {
    Database db = ctx.database();
    if (db == null || !db.solo().enabled()) {
      return false;
    }
    if (session.accountId() <= 0L && session.characterId() <= 0) {
      return false;
    }
    Packet reply = dispatchBookmarkPacket(db, ctx.config().resourceRoot(), session, packet);
    ctx.sendPacket(session, reply);
    return true;
  }

  private static Packet dispatchBookmarkPacket(
      Database db, String resourceRoot, Session session, Packet packet) {
    try {
      byte[] payload = NativeRequestEnvelope.payload(packet, 0, MAX_BOOKMARK_ENVELOPE_BYTES);
      long accountId = session.accountId();
      if (accountId > 0L) {
        return BOOKMARK_GUARD.handlePacket(db, accountId, resourceRoot, payload);
      }
      return handleBookmarkByCharacter(db, session.characterId(), resourceRoot, payload);
    } catch (SQLException | IllegalArgumentException | IndexOutOfBoundsException ex) {
      LOG.warn(
          "[l013] failed handling 0x12A6 bookmark accountId={} characterId={}: {}",
          session.accountId(),
          session.characterId(),
          ex.getMessage());
      return L013BookmarkGuardHandler.encodeReply(1, false, "");
    }
  }

  private static Packet handleBookmarkByCharacter(
      Database db, long characterId, String resourceRoot, byte[] payload) throws SQLException {
    PacketReader reader = new PacketReader(payload);
    String rawId = QuestCodec.readString(reader);
    int flag = reader.u8();
    boolean bookmarked = flag != 0;
    if (reader.remaining() != 0 || flag > 1) {
      return L013BookmarkGuardHandler.encodeReply(1, bookmarked, rawId);
    }
    Outcome outcome =
        BOOKMARK_GUARD.markByCharacter(db, characterId, resourceRoot, rawId, bookmarked);
    return L013BookmarkGuardHandler.encodeReply(
        outcome.statusCode(), bookmarked, outcome.collectionId());
  }

  private static boolean handleMakeCrestOnline(GameContext ctx, Session session, Packet packet) {
    Database db = ctx.database();
    if (db == null || !db.solo().enabled() || session.characterId() <= 0) {
      return false;
    }
    try {
      Packet reply =
          L013CrestMakeHandler.handlePacket(
              db, ctx.config().resourceRoot(), session.characterId(), packet);
      ctx.sendPacket(session, reply);
    } catch (IllegalArgumentException | IllegalStateException ex) {
      LOG.warn(
          "[l013] failed handling 0xB7E4 crest make characterId={}: {}",
          session.characterId(),
          ex.getMessage());
      ctx.sendPacket(session, L013CrestMakeHandler.encodeReply(1, ""));
    }
    return true;
  }
}
