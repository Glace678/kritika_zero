// 【模块职责】封装公会技能请求分发、事务内时钟采样、0x6CCE/0x7E87 推送与公会快照刷新。
// 【上游入口与下游输出】供路由委托调用；调用 SoloGuildProgress 落库，输出回包覆盖字段并经 GameContext/GuildSync 广播。
// 【线程模型与不变量】System.currentTimeMillis() 在 runAtomic 写事务内采样消除时钟倒挂，DDL 先于业务事务幂等提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改分发或推送逻辑后运行 L005GuildSkillWireAndConcurrencyTest 与 GuildSkillAndRenameRegression。

package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Expansion L005 dispatcher for guild skill lifecycle opcodes ({@code 0x3C2D}, {@code 0x3D31},
 * {@code 0x5CBC}, {@code 0x78E9}) with in-transaction clock sampling, {@code 0x6CCE}/{@code 0x7E87}
 * push emission, and {@link GuildSync#refreshGuild} synchronization.
 */
public final class L005GuildSkillDispatcher {
  private static final Logger log = LoggerFactory.getLogger(L005GuildSkillDispatcher.class);

  public static final Set<Integer> SKILL_OPCODES = Set.of(
      GuildExpeditionService.OP_LEARN_GUILD_SKILL,
      GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
      GuildExpeditionService.OP_EXPIRE_GUILD_SKILL,
      GuildExpeditionService.OP_RESET_GUILD_SKILL);

  private L005GuildSkillDispatcher() {}

  public static boolean supports(int opcode) {
    return SKILL_OPCODES.contains(opcode);
  }

  /** Live wiring entry point delegating from P12WaveHandlers without modifying existing services. */
  public static void handle(
      GameContext context,
      P12WaveStateDao dao,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    handle(context, dao, session, packet, overrides, null);
  }

  /**
   * Executes guild skill lifecycle handling with optional {@code pushSink} capture for offline
   * verification when {@code context} is {@code null}.
   */
  public static void handle(
      GameContext context,
      P12WaveStateDao dao,
      Session session,
      Packet packet,
      Map<String, Object> overrides,
      Consumer<Packet> pushSink) {
    if (packet == null || !supports(packet.opcode())) {
      return;
    }
    int op = packet.opcode();
    int characterId = session == null ? 0 : Math.max(0, session.characterId());
    String account = session == null || session.account() == null ? "" : session.account();
    List<String> args = L005GuildSkillCodec.decodeWideArgsWithTail(packet.body());
    if (characterId <= 0 || args == null || !hasRequiredArgs(op, args)) {
      failRequest(context, session, op, account, overrides, pushSink);
      return;
    }
    if (dao == null || !hasGuildBaseTables(dao)) {
      failRequest(context, session, op, account, overrides, pushSink);
      return;
    }
    ensureLifecycleSchemaCommitted(dao);
    TxOutcome outcome = dao.runAtomic(true, conn -> executeInTx(conn, characterId, op, args));
    applyOverrides(op, account, outcome.result(), overrides);
    emitPushAndSync(context, session, op, outcome, pushSink);
  }

  private record TxOutcome(
      GuildDao.SkillLifecycleResult result, long guildOid, String skillId, int skillLevel) {}

  private static TxOutcome executeInTx(
      Connection conn, int characterId, int op, List<String> args) throws SQLException {
    long nowMs = System.currentTimeMillis();
    String reqGuild = args.size() >= 2 ? args.get(0) : "";
    String skillArg = targetArg(args);
    GuildDao.SkillLifecycleResult res = dispatchSkillOp(conn, characterId, op, reqGuild, skillArg, args, nowMs);
    if (res.result() != 0) {
      return new TxOutcome(res, 0L, skillArg, 0);
    }
    GuildDao.ActorGuild actor = GuildDao.loadActorGuild(conn, characterId);
    long guildOid = actor == null ? 0L : actor.oid();
    int level = 0;
    if (op == GuildExpeditionService.OP_LEARN_GUILD_SKILL && guildOid > 0L) {
      level = readSkillLevel(conn, guildOid, skillArg);
    }
    return new TxOutcome(res, guildOid, skillArg, level);
  }

  private static GuildDao.SkillLifecycleResult dispatchSkillOp(
      Connection conn, int characterId, int op, String reqGuild, String skillArg,
      List<String> args, long nowMs) throws SQLException {
    if (op == GuildExpeditionService.OP_EXPIRE_GUILD_SKILL) {
      return L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
          conn, characterId, reqGuild, skillArg, nowMs);
    }
    GuildDao.ActorGuild actor = GuildDao.loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return new GuildDao.SkillLifecycleResult(1, "", "", 0L);
    }
    if (op == GuildExpeditionService.OP_RESET_GUILD_SKILL) {
      if (!L005GuildAuthorityGuard.canResetSkills(conn, actor.oid(), characterId)) {
        return new GuildDao.SkillLifecycleResult(1, actor.id(), actor.playerName(), 0L);
      }
      String resetGuild = args.isEmpty() ? "" : args.get(0);
      return SoloGuildProgress.resetGuildSkills(conn, characterId, resetGuild, nowMs);
    }
    if (!L005GuildAuthorityGuard.canManageSkills(conn, actor.oid(), characterId)) {
      return new GuildDao.SkillLifecycleResult(1, actor.id(), actor.playerName(), 0L);
    }
    if (op == GuildExpeditionService.OP_LEARN_GUILD_SKILL) {
      return SoloGuildProgress.learnSkill(conn, characterId, reqGuild, skillArg, nowMs);
    }
    return SoloGuildProgress.extendSkillExpiration(conn, characterId, reqGuild, skillArg, nowMs);
  }

  private static int readSkillLevel(Connection conn, long guildOid, String skillId) throws SQLException {
    List<GuildDao.SkillStateRow> rows = GuildDao.readSkillStates(conn, guildOid);
    if (rows == null) {
      return 0;
    }
    for (GuildDao.SkillStateRow row : rows) {
      if (row.skillId().equals(skillId)) {
        return row.level();
      }
    }
    return 0;
  }

  private static void applyOverrides(
      int op, String account, GuildDao.SkillLifecycleResult res, Map<String, Object> overrides) {
    overrides.put("Result", res.result());
    if (op == GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", res.guildId());
      overrides.put("PlayerId", res.playerId().isBlank() ? account : res.playerId());
      overrides.put("ExpirationTime", SoloGuildProgress.toAppleMicros(res.expirationTimeMs()));
    }
  }

  private static void emitPushAndSync(
      GameContext context, Session session, int op, TxOutcome outcome, Consumer<Packet> pushSink) {
    GuildDao.SkillLifecycleResult res = outcome.result();
    if (op == GuildExpeditionService.OP_LEARN_GUILD_SKILL) {
      if (res.result() == 0) {
        Packet changePacket = L005GuildSkillCodec.encodeChangeGuildSkillInfo(
            res.guildId(), outcome.skillId(), outcome.skillLevel());
        broadcastToGuild(context, outcome.guildOid(), changePacket, pushSink);
        refreshGuildIfLive(context, outcome.guildOid());
        return;
      }
      Packet failedPacket = L005GuildSkillCodec.encodeSkillPointUseFailed(res.result());
      unicastToRequester(context, session, failedPacket, pushSink);
      return;
    }
    if (res.result() == 0) {
      refreshGuildIfLive(context, outcome.guildOid());
      return;
    }
    if (op == GuildExpeditionService.OP_RESET_GUILD_SKILL) {
      Packet failedPacket = L005GuildSkillCodec.encodeSkillPointUseFailed(res.result());
      unicastToRequester(context, session, failedPacket, pushSink);
    }
  }

  private static void failRequest(
      GameContext context, Session session, int op, String account,
      Map<String, Object> overrides, Consumer<Packet> pushSink) {
    overrides.put("Result", 1);
    if (op == GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", "");
      overrides.put("PlayerId", account);
      overrides.put("ExpirationTime", 0L);
    } else if (op == GuildExpeditionService.OP_LEARN_GUILD_SKILL
        || op == GuildExpeditionService.OP_RESET_GUILD_SKILL) {
      Packet failedPacket = L005GuildSkillCodec.encodeSkillPointUseFailed(1);
      unicastToRequester(context, session, failedPacket, pushSink);
    }
  }

  private static void unicastToRequester(
      GameContext context, Session session, Packet packet, Consumer<Packet> pushSink) {
    if (context != null && session != null) {
      context.sendRaw(session, packet);
    }
    if (pushSink != null) {
      pushSink.accept(packet);
    }
  }

  private static void broadcastToGuild(
      GameContext context, long guildOid, Packet packet, Consumer<Packet> pushSink) {
    if (context != null && guildOid > 0L) {
      Collection<Session> sessions = context.sessions().all();
      if (!sessions.isEmpty()) {
        Set<Integer> aliveMemberIds = loadAliveGuildMemberIds(context, guildOid);
        for (Session member : sessions) {
          sendIfMatchedMember(context, member, aliveMemberIds, packet);
        }
      }
    }
    if (pushSink != null) {
      pushSink.accept(packet);
    }
  }

  private static Set<Integer> loadAliveGuildMemberIds(GameContext context, long guildOid) {
    try (Connection conn = context.database().open()) {
      return loadAliveGuildMemberIds(conn, guildOid);
    } catch (SQLException ex) {
      log.warn("Failed to load guild members for broadcast guildOid={}", guildOid, ex);
      return Set.of();
    }
  }

  /**
   * Loads all alive member character IDs for {@code guildOid} in a single SQL query to eliminate
   * N+1 per-session DB lookups during guild broadcasts.
   */
  public static Set<Integer> loadAliveGuildMemberIds(Connection conn, long guildOid)
      throws SQLException {
    if (conn == null || guildOid <= 0L || !GuildDao.hasTable(conn, "guild_member")) {
      return Set.of();
    }
    boolean hasChar = GuildDao.hasTable(conn, "game_character");
    String sql = hasChar
        ? "SELECT m.character_id FROM guild_member m "
            + "JOIN game_character ch ON ch.id=m.character_id "
            + "WHERE m.guild_id=? AND "
            + L005GuildAuthorityGuard.aliveCharacterPredicate(conn, "ch")
        : "SELECT character_id FROM guild_member WHERE guild_id=?";
    Set<Integer> memberIds = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int cid = rs.getInt(1);
          if (cid > 0) {
            memberIds.add(cid);
          }
        }
      }
    }
    return Set.copyOf(memberIds);
  }

  private static void sendIfMatchedMember(
      GameContext context, Session member, Set<Integer> aliveMemberIds, Packet packet) {
    if (member == null || !aliveMemberIds.contains(member.characterId())) {
      return;
    }
    try {
      context.sendRaw(member, packet);
    } catch (RuntimeException ex) {
      log.warn("Guild skill push deferred for session charId={}", member.characterId(), ex);
    }
  }

  private static boolean hasRequiredArgs(int op, List<String> args) {
    if (op == GuildExpeditionService.OP_LEARN_GUILD_SKILL) {
      return !targetArg(args).isBlank();
    }
    return true;
  }

  private static void refreshGuildIfLive(GameContext context, long guildOid) {
    if (context != null && guildOid > 0L) {
      GuildSync.refreshGuild(context, guildOid);
    }
  }

  private static void ensureLifecycleSchemaCommitted(P12WaveStateDao dao) {
    dao.runAtomic(true, conn -> {
      GuildDao.ensureLifecycleSchema(conn);
      return null;
    });
  }

  private static boolean hasGuildBaseTables(P12WaveStateDao dao) {
    try (Connection conn = dao.database().open()) {
      return GuildDao.hasTable(conn, "game_guild") && GuildDao.hasTable(conn, "guild_member");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect guild tables", failure);
    }
  }

  private static String targetArg(List<String> args) {
    if (args.size() >= 2) {
      return args.get(1);
    }
    if (args.size() == 1) {
      return args.get(0);
    }
    return "";
  }
}
