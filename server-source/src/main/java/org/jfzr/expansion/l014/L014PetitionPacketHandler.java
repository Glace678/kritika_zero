// 【模块职责】工单上行网关：捕获线层解码与业务边界异常并下发精确 S2C 错误回执，默认委托 L014PetitionGuardService 执行账号级防洪落库。
// 【上游入口与下游输出】供 Phase9GameplayRouter 两行委托接入；下游调用 L014PetitionWireCodec 与 L014PetitionGuardService。
// 【线程模型与不变量】无共享可变状态；支持 0xCF2E/0xC50F，任何边界失败（含 ownerId <= 0）必有对应 S2C 回包（含真实账号剩余冷却秒数），绝不静默吞包。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整错误码或冷却查询逻辑后，须运行 L014PetitionCodecTest 与 L014PetitionWireAndHandlerTest。
package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014PetitionGuardService.PetitionRecord;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeError;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeException;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodedRequest;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.TextSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Packet handler gateway for L014 petition requests ({@code 0xCF2E} and {@code 0xC50F}).
 *
 * <p>Delegates persistence by default to {@link L014PetitionGuardService} so account-level flood
 * control and unified {@link TextSanitizer} validation are always enforced, and converts all wire
 * decoding and validation failures into explicit S2C error replies carrying the real remaining
 * account cooldown seconds.
 */
public final class L014PetitionPacketHandler {
  private static final Logger LOG = LoggerFactory.getLogger(L014PetitionPacketHandler.class);

  public static final int RESULT_OK = 0;
  public static final int RESULT_MALFORMED_PACKET = 1;
  public static final int RESULT_TITLE_EMPTY = 2;
  public static final int RESULT_TITLE_TOO_LONG = 3;
  public static final int RESULT_CONTENT_EMPTY = 4;
  public static final int RESULT_CONTENT_TOO_LONG = 5;
  public static final int RESULT_INVALID_CATEGORY = 6;
  public static final int RESULT_COOLDOWN_ACTIVE = 7;
  public static final int RESULT_QUOTA_EXCEEDED = 8;
  public static final int RESULT_INTERNAL_ERROR = 9;

  public static final int MIN_CATEGORY = 0;
  public static final int MAX_CATEGORY = 100;
  public static final int DEFAULT_COOLDOWN_SECONDS =
      (int) L014PetitionGuardService.PETITION_COOLDOWN_SECONDS;

  private L014PetitionPacketHandler() {}

  /** 防洪持久化服务的返回结果。 */
  public record SubmissionOutcome(int resultCode, int remainSeconds, long ticketId) {
    public static SubmissionOutcome accepted(long ticketId, int cooldownSeconds) {
      return new SubmissionOutcome(RESULT_OK, Math.max(0, cooldownSeconds), ticketId);
    }

    public static SubmissionOutcome cooldownActive(int remainSeconds) {
      return new SubmissionOutcome(RESULT_COOLDOWN_ACTIVE, Math.max(0, remainSeconds), 0L);
    }

    public static SubmissionOutcome rejected(int resultCode, int remainSeconds) {
      int code = resultCode == RESULT_OK ? RESULT_INTERNAL_ERROR : resultCode;
      return new SubmissionOutcome(code, Math.max(0, remainSeconds), 0L);
    }
  }

  /** L014 防洪持久化服务委托接口，支持接入独立持久化实现与单测桩。 */
  @FunctionalInterface
  public interface PetitionPersistenceDelegate {
    SubmissionOutcome submit(long ownerId, String title, String content, int category)
        throws Exception;
  }

  /** 查询角色/账号当前剩余冷却秒数的只读委托。 */
  @FunctionalInterface
  public interface RemainingCooldownQuery {
    int remainingSeconds(long ownerId);
  }

  /**
   * 供 Phase9GameplayRouter 入口两行委托调用的统一入口。
   *
   * @return 若为 0xCF2E/0xC50F 请求并已处理返回 {@code true}，否则返回 {@code false}
   */
  public static boolean tryHandle(GameContext ctx, Session session, Packet inputPacket) {
    if (ctx == null || session == null || inputPacket == null) {
      return false;
    }
    if (!L014PetitionWireCodec.supportsRequestOpcode(inputPacket.opcode())) {
      return false;
    }
    Database db = ctx.database();
    if (db == null || !db.solo().enabled()) {
      return false;
    }
    long ownerId = session.characterId();
    if (ownerId <= 0L) {
      Packet reply =
          L014PetitionWireCodec.encodeReply(inputPacket.opcode(), RESULT_MALFORMED_PACKET, 0);
      ctx.sendPacket(session, reply);
      return true;
    }
    Clock clock = Clock.systemUTC();
    RemainingCooldownQuery cooldownQuery = id -> queryRemainingCooldown(db, id, clock);
    PetitionPersistenceDelegate delegate = defaultDatabaseDelegate(db, clock, cooldownQuery);
    Packet reply = handleNativePacket(inputPacket, ownerId, delegate, cooldownQuery);
    ctx.sendPacket(session, reply);
    return true;
  }

  /** 处理带原生校验尾的 Packet，确保所有异常均映射为精确 S2C 回包而不抛出未捕获异常。 */
  public static Packet handleNativePacket(
      Packet packet,
      long ownerId,
      PetitionPersistenceDelegate persistenceDelegate,
      RemainingCooldownQuery cooldownQuery) {
    if (packet == null || !L014PetitionWireCodec.supportsRequestOpcode(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported petition packet for L014 handler");
    }
    int requestOpcode = packet.opcode();
    if (ownerId <= 0L) {
      return L014PetitionWireCodec.encodeReply(requestOpcode, RESULT_MALFORMED_PACKET, 0);
    }
    try {
      DecodedRequest decoded = L014PetitionWireCodec.decodePacket(packet);
      return processDecodedRequest(decoded, ownerId, persistenceDelegate, cooldownQuery);
    } catch (DecodeException ex) {
      int errorCode = mapDecodeError(ex.error());
      return buildErrorReply(requestOpcode, errorCode, ownerId, cooldownQuery);
    } catch (Exception ex) {
      LOG.warn("Unexpected L014 petition decode failure op=0x{}", Integer.toHexString(requestOpcode), ex);
      return buildErrorReply(requestOpcode, RESULT_INTERNAL_ERROR, ownerId, cooldownQuery);
    }
  }

  /** 处理已剥离校验尾的原始净荷字节，供独立网关测试与协议演练直接调用。 */
  public static Packet handleRawPayload(
      int requestOpcode,
      byte[] payload,
      long ownerId,
      PetitionPersistenceDelegate persistenceDelegate,
      RemainingCooldownQuery cooldownQuery) {
    if (!L014PetitionWireCodec.supportsRequestOpcode(requestOpcode)) {
      throw new IllegalArgumentException(
          "Unsupported petition request opcode: 0x" + Integer.toHexString(requestOpcode));
    }
    if (ownerId <= 0L) {
      return L014PetitionWireCodec.encodeReply(requestOpcode, RESULT_MALFORMED_PACKET, 0);
    }
    try {
      DecodedRequest decoded = L014PetitionWireCodec.decodePayload(requestOpcode, payload);
      return processDecodedRequest(decoded, ownerId, persistenceDelegate, cooldownQuery);
    } catch (DecodeException ex) {
      int errorCode = mapDecodeError(ex.error());
      return buildErrorReply(requestOpcode, errorCode, ownerId, cooldownQuery);
    } catch (Exception ex) {
      LOG.warn("Unexpected L014 petition payload failure op=0x{}", Integer.toHexString(requestOpcode), ex);
      return buildErrorReply(requestOpcode, RESULT_INTERNAL_ERROR, ownerId, cooldownQuery);
    }
  }

  /** 基于 Database 与 L014PetitionGuardService 构建默认账号级防洪持久化委托。 */
  public static PetitionPersistenceDelegate defaultDatabaseDelegate(
      Database db, Clock clock, RemainingCooldownQuery cooldownQuery) {
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    return (ownerId, title, content, category) -> {
      try {
        long now = effectiveClock.instant().getEpochSecond();
        PetitionRecord ticket =
            L014PetitionGuardService.submitPetition(db, ownerId, title, content, category, now);
        return SubmissionOutcome.accepted(ticket.ticketId(), DEFAULT_COOLDOWN_SECONDS);
      } catch (IllegalStateException ex) {
        return mapBusinessStateRejection(ex, ownerId, cooldownQuery);
      } catch (IllegalArgumentException ex) {
        int remain = safeRemainingCooldown(ownerId, cooldownQuery);
        return SubmissionOutcome.rejected(mapBusinessArgumentRejection(ex), remain);
      }
    };
  }

  /**
   * 从只读连接联查账号级配额表（{@code l014_petition_account_quota.last_submit_at}）与工单表，
   * 计算角色所属账号的真实剩余冷却秒数（防时钟回拨负值，读路径零建表）。
   */
  public static int queryRemainingCooldown(Database db, long ownerId, Clock clock) {
    if (db == null || ownerId <= 0L) {
      return 0;
    }
    long now = (clock == null ? Clock.systemUTC() : clock).instant().getEpochSecond();
    try (Connection conn = db.open()) {
      long lastSubmit = queryAccountLastSubmit(conn, ownerId);
      if (lastSubmit <= 0L) {
        return 0;
      }
      return L014PetitionWireCodec.computeRemainingCooldownSeconds(
          DEFAULT_COOLDOWN_SECONDS, now, lastSubmit);
    } catch (SQLException ex) {
      LOG.debug("Unable to query petition cooldown for owner={}: {}", ownerId, ex.getMessage());
      return 0;
    }
  }

  private static long queryAccountLastSubmit(Connection conn, long ownerId) throws SQLException {
    long lastSubmit = 0L;
    long accountId = resolveAccountIdIfPresent(conn, ownerId);
    if (accountId > 0L
        && L014PetitionStoreSupport.tableExists(conn, "l014_petition_account_quota")) {
      lastSubmit =
          Math.max(
              lastSubmit,
              queryScalarLong(
                  conn,
                  "SELECT COALESCE(last_submit_at,0) FROM l014_petition_account_quota WHERE account_id=?",
                  accountId));
    }
    if (L014PetitionStoreSupport.tableExists(conn, "p9_tickets")) {
      if (accountId > 0L && L014PetitionStoreSupport.tableExists(conn, "game_character")) {
        lastSubmit =
            Math.max(
                lastSubmit,
                queryScalarLong(
                    conn,
                    "SELECT COALESCE(MAX(t.created),0) FROM p9_tickets t "
                        + "JOIN game_character c ON c.id=t.owner WHERE c.account_id=?",
                    accountId));
      }
      lastSubmit =
          Math.max(
              lastSubmit,
              queryScalarLong(
                  conn, "SELECT COALESCE(MAX(created),0) FROM p9_tickets WHERE owner=?", ownerId));
    }
    return lastSubmit;
  }

  private static long resolveAccountIdIfPresent(Connection conn, long ownerId) throws SQLException {
    if (!L014PetitionStoreSupport.tableExists(conn, "game_character")) {
      return 0L;
    }
    return queryScalarLong(
        conn, "SELECT COALESCE(account_id,0) FROM game_character WHERE id=? LIMIT 1", ownerId);
  }

  private static long queryScalarLong(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        long val = rs.getLong(1);
        return rs.wasNull() ? 0L : val;
      }
    }
  }

  private static Packet processDecodedRequest(
      DecodedRequest decoded,
      long ownerId,
      PetitionPersistenceDelegate persistenceDelegate,
      RemainingCooldownQuery cooldownQuery) {
    int validationError = validateSemantics(decoded);
    if (validationError != RESULT_OK) {
      return buildErrorReply(decoded.requestOpcode(), validationError, ownerId, cooldownQuery);
    }
    if (persistenceDelegate == null) {
      return buildErrorReply(decoded.requestOpcode(), RESULT_INTERNAL_ERROR, ownerId, cooldownQuery);
    }
    try {
      SubmissionOutcome outcome =
          persistenceDelegate.submit(
              ownerId, decoded.title().trim(), decoded.content().trim(), decoded.category());
      if (outcome == null) {
        return buildErrorReply(
            decoded.requestOpcode(), RESULT_INTERNAL_ERROR, ownerId, cooldownQuery);
      }
      return L014PetitionWireCodec.encodeReply(
          decoded.requestOpcode(), outcome.resultCode(), outcome.remainSeconds());
    } catch (IllegalStateException ex) {
      SubmissionOutcome rejected = mapBusinessStateRejection(ex, ownerId, cooldownQuery);
      return L014PetitionWireCodec.encodeReply(
          decoded.requestOpcode(), rejected.resultCode(), rejected.remainSeconds());
    } catch (IllegalArgumentException ex) {
      int code = mapBusinessArgumentRejection(ex);
      return buildErrorReply(decoded.requestOpcode(), code, ownerId, cooldownQuery);
    } catch (Exception ex) {
      LOG.error("L014 petition persistence delegate failed for owner={}", ownerId, ex);
      return buildErrorReply(decoded.requestOpcode(), RESULT_INTERNAL_ERROR, ownerId, cooldownQuery);
    }
  }

  private static int validateSemantics(DecodedRequest decoded) {
    String title = decoded.title();
    if (title.isBlank()) {
      return RESULT_TITLE_EMPTY;
    }
    if (title.codePointCount(0, title.length()) > L014PetitionWireCodec.MAX_TITLE_CODE_POINTS
        || TextSanitizer.utf8Length(title) > L014PetitionWireCodec.MAX_TITLE_UTF8_BYTES) {
      return RESULT_TITLE_TOO_LONG;
    }
    String content = decoded.content();
    if (content.isBlank()) {
      return RESULT_CONTENT_EMPTY;
    }
    if (content.codePointCount(0, content.length()) > L014PetitionWireCodec.MAX_CONTENT_CODE_POINTS
        || TextSanitizer.utf8Length(content) > L014PetitionWireCodec.MAX_CONTENT_UTF8_BYTES) {
      return RESULT_CONTENT_TOO_LONG;
    }
    if (decoded.category() < MIN_CATEGORY || decoded.category() > MAX_CATEGORY) {
      return RESULT_INVALID_CATEGORY;
    }
    return RESULT_OK;
  }

  private static int mapDecodeError(DecodeError error) {
    return switch (error) {
      case TITLE_TOO_LONG -> RESULT_TITLE_TOO_LONG;
      case CONTENT_TOO_LONG -> RESULT_CONTENT_TOO_LONG;
      default -> RESULT_MALFORMED_PACKET;
    };
  }

  private static SubmissionOutcome mapBusinessStateRejection(
      IllegalStateException ex, long ownerId, RemainingCooldownQuery cooldownQuery) {
    String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
    int remain = safeRemainingCooldown(ownerId, cooldownQuery);
    if (msg.contains("cooldown")) {
      int effectiveRemain = remain > 0 ? remain : 1;
      return SubmissionOutcome.cooldownActive(effectiveRemain);
    }
    return SubmissionOutcome.rejected(RESULT_QUOTA_EXCEEDED, remain);
  }

  private static int mapBusinessArgumentRejection(IllegalArgumentException ex) {
    String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
    boolean isTooLong =
        msg.contains("exceeds max") || msg.contains("too long") || msg.contains("out of bounds");
    if (isTooLong) {
      if (msg.contains("content") || msg.contains("body")) {
        return RESULT_CONTENT_TOO_LONG;
      }
      return RESULT_TITLE_TOO_LONG;
    }
    if (msg.contains("title") && (msg.contains("blank") || msg.contains("empty"))) {
      return RESULT_TITLE_EMPTY;
    }
    if ((msg.contains("content") || msg.contains("body"))
        && (msg.contains("blank") || msg.contains("empty"))) {
      return RESULT_CONTENT_EMPTY;
    }
    if (msg.contains("category")) {
      return RESULT_INVALID_CATEGORY;
    }
    return RESULT_MALFORMED_PACKET;
  }

  private static Packet buildErrorReply(
      int requestOpcode, int errorCode, long ownerId, RemainingCooldownQuery cooldownQuery) {
    int remain = safeRemainingCooldown(ownerId, cooldownQuery);
    return L014PetitionWireCodec.encodeReply(requestOpcode, errorCode, remain);
  }

  private static int safeRemainingCooldown(long ownerId, RemainingCooldownQuery cooldownQuery) {
    if (cooldownQuery == null || ownerId <= 0L) {
      return 0;
    }
    return Math.max(0, cooldownQuery.remainingSeconds(ownerId));
  }
}
