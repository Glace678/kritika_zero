// 【模块职责】执行已授权的本地通知与会话操作并读取服务状态。
// 【上游入口与下游输出】LiveGmOperator 分派；向原有会话管理器及服务提交动作。
// 【线程模型与不变量】持有现有服务引用，未连接玩家不得计入广播结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离会话测试通知计数，不改鉴权或会话凭据。
// Already-authorized notices, session actions and service status. No external entry point is added.
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.sql.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class GmCommunityOperations {
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(GmCommunityOperations.class);
  private static final Set<String> VALID_KICK_TYPES = Set.of("ACCOUNT", "CHARACTER", "IP");
  private final GmOperationServices services;

  GmCommunityOperations(GmOperationServices services) { this.services = services; }

  private record KickOutcome(long auditId, boolean denied, Set<String> protectedAccounts) {}

  Map<String, Object> kickSession(
      AdminAuth.Login user,
      Map<String, String> args,
      Set<String> protectedBindHosts,
      AdminAuth adminAuth)
      throws Exception {
    String rawType = args.get("target_type");
    if (rawType == null) {
      rawType = "CHARACTER";
    }
    check(rawType.codePoints().noneMatch(Character::isISOControl), "invalid_target_type");
    String targetType = rawType.strip().toUpperCase(Locale.ROOT);
    check(
        !targetType.isBlank()
            && targetType.length() <= 16
            && VALID_KICK_TYPES.contains(targetType),
        "invalid_target_type");
    String targetValue = text(args, "target_value", 96);
    String effectiveTarget = targetValue;
    if ("IP".equals(targetType)) {
      String ipRejection = GmEnforcementGuards.validateBanIp(targetValue, protectedBindHosts);
      if (ipRejection != null) {
        recordDeniedKick(user, "IP:" + targetValue, ipRejection);
        throw new IllegalArgumentException(ipRejection);
      }
      effectiveTarget = GmEnforcementGuards.canonicalizeIpLiteral(targetValue);
      check(effectiveTarget != null, "invalid_ip_target");
    }
    String finalTarget = effectiveTarget;
    KickOutcome outcome =
        services.sql().write(
            true,
            connection ->
                commitKickOrDeny(connection, user, adminAuth, targetType, finalTarget));
    if (outcome.denied()) {
      throw new AdminAuth.Denied(403);
    }
    int kicked =
        (user.role() != AdminAuth.Role.SUPER_ADMIN && "IP".equals(targetType))
            ? GmEnforcementGuards.kickNonProtectedIpSessions(
                services.sessions(), finalTarget, outcome.protectedAccounts())
            : FairPlayBanStore.kickMatching(services.sessions(), targetType, finalTarget);
    return Map.of("ok", true, "action", "kick", "kicked", kicked, "auditId", outcome.auditId());
  }

  private void recordDeniedKick(AdminAuth.Login user, String target, String reasonCode)
      throws Exception {
    services.sql().write(
        true,
        connection -> {
          GmDataOperations.ensureSchema(connection);
          return services.audit().append(
              connection,
              user,
              "kick_denied",
              target,
              Map.of(),
              Map.of("denied", true, "reason", reasonCode),
              null);
        });
  }

  private KickOutcome commitKickOrDeny(
      Connection connection,
      AdminAuth.Login user,
      AdminAuth adminAuth,
      String targetType,
      String targetValue)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    boolean nonSuperAdmin = user.role() != AdminAuth.Role.SUPER_ADMIN;
    if (nonSuperAdmin
        && GmEnforcementGuards.isProtectedTarget(
            connection, services.sessions(), adminAuth, targetType, targetValue)) {
      services.audit().append(
          connection,
          user,
          "kick_denied",
          targetType + ":" + targetValue,
          Map.of(),
          Map.of("denied", true, "reason", "protected_super_admin_target"),
          null);
      return new KickOutcome(-1L, true, Set.of());
    }
    Set<String> protectedAccounts =
        (nonSuperAdmin && "IP".equals(targetType))
            ? GmEnforcementGuards.loadProtectedSuperAdminAccounts(connection)
            : Set.of();
    long auditId =
        services.audit().append(
            connection,
            user,
            "kick",
            targetType + ":" + targetValue,
            Map.of("targetType", targetType),
            Map.of("targetType", targetType, "targetValue", targetValue),
            null);
    return new KickOutcome(auditId, false, protectedAccounts);
  }

  private static void persistMute(
      Connection connection, long charId, long until, long nowTs, String actor) throws SQLException {
    check(
        scalar(
                connection,
                "SELECT COUNT(*) FROM game_character WHERE id=? AND delete_at IS NULL",
                charId)
            == 1,
        "character_not_found");
    if (until == 0) {
      update(connection, "DELETE FROM p9_character_mutes WHERE character_id=?", charId);
      return;
    }
    update(
        connection,
        "INSERT INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by) "
            + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
            + "mute_until=excluded.mute_until,updated_at=excluded.updated_at,"
            + "updated_by=excluded.updated_by",
        charId,
        until,
        nowTs,
        actor);
  }

  private record MuteState(long muteUntil, String updatedBy) {}

  private record MuteResult(
      long auditId, long charId, long until, boolean denied, String denyReason, String issuer) {}

  private static MuteState loadMuteState(Connection connection, long charId) throws SQLException {
    var existing =
        rows(
            connection,
            "SELECT mute_until, updated_by FROM p9_character_mutes WHERE character_id=?",
            charId);
    if (existing.isEmpty()) {
      return new MuteState(0L, "");
    }
    var row = existing.getFirst();
    long muteUntil = ((Number) row.get("mute_until")).longValue();
    Object rawUpdatedBy = row.get("updated_by");
    String updatedBy = rawUpdatedBy == null ? "" : String.valueOf(rawUpdatedBy).trim();
    return new MuteState(muteUntil, updatedBy);
  }

  private MuteResult applyMuteTransaction(
      Connection connection, AdminAuth.Login user, long charId, long seconds) throws Exception {
    GmDataOperations.ensureSchema(connection);
    MuteState prev = loadMuteState(connection, charId);
    boolean nonSuperAdmin = user.role() != AdminAuth.Role.SUPER_ADMIN;
    if (nonSuperAdmin
        && GmEnforcementGuards.isProtectedCharacter(connection, services.sessions(), charId)) {
      return new MuteResult(-1L, charId, prev.muteUntil(), true, "protected_super_admin_target", "");
    }
    long nowTs = now();
    long until = seconds == 0 ? 0L : nowTs + seconds;
    String effectiveActor = user.user();
    if (nonSuperAdmin
        && prev.muteUntil() > nowTs
        && !GmEnforcementGuards.canOperatorModifyEnforcement(connection, user, prev.updatedBy())) {
      if (seconds == 0 || until <= prev.muteUntil()) {
        return new MuteResult(
            -1L, charId, prev.muteUntil(), true, "protected_mute_issuer", prev.updatedBy());
      }
      effectiveActor = prev.updatedBy();
    }
    persistMute(connection, charId, until, nowTs, effectiveActor);
    long auditId =
        services.audit().append(
            connection,
            user,
            "mute",
            "char:" + charId,
            Map.of("mute_until", prev.muteUntil()),
            Map.of("mute_until", until),
            null);
    return new MuteResult(auditId, charId, until, false, null, "");
  }

  Map<String, Object> muteCharacter(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long charId = number(args, "id", 1, Integer.MAX_VALUE);
    long seconds = number(args, "seconds", 0, 86400 * 30);

    MuteResult result =
        services.sql().write(
            true,
            connection -> applyMuteTransaction(connection, user, charId, seconds),
            res -> {
              if (!res.denied()) {
                services.tuning().applyMute(res.charId(), res.until());
              }
            });
    if (result.denied()) {
      Map<String, Object> deniedAfter =
          "protected_mute_issuer".equals(result.denyReason())
              ? Map.of("denied", true, "reason", result.denyReason(), "issuer", result.issuer())
              : Map.of("denied", true, "reason", result.denyReason());
      services.deniedAudit().record(
          user,
          "mute_denied",
          "char:" + charId,
          Map.of("mute_until", result.until()),
          deniedAfter);
      throw new AdminAuth.Denied(403);
    }
    return Map.of(
        "ok",
        true,
        "action",
        "mute",
        "characterId",
        result.charId(),
        "muteUntil",
        result.until(),
        "auditId",
        result.auditId());
  }

  static Packet buildNoticePacket(String actor, String message) {
    Packet built = P12ProgressionMiscService.buildAnnoncePush(actor, 1, message);
    if (built != null) {
      return built;
    }
    var pw = new org.jfzr.protocol.PacketWriter().u32(1);
    org.jfzr.protocol.Phase9Wire.wide(pw, actor == null ? "" : actor);
    pw.u32(1);
    org.jfzr.protocol.Phase9Wire.wide(pw, message == null ? "" : message);
    pw.u32(0).u64(0L).u32(0);
    return new Packet(P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, pw.toByteArray());
  }

  Map<String, Object> broadcastNotice(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String msg = text(args, "message", 240);
    Packet noticePacket = buildNoticePacket(user.user(), msg);
    Collection<Session> snapshot = services.sessions().all();
    int online = snapshot.size();
    long auditId =
        services.sql().write(
            true,
            connection -> {
              GmDataOperations.ensureSchema(connection);
              update(
                  connection,
                  "INSERT INTO p9_admin_announcements(at,actor,message) VALUES(?,?,?)",
                  now(),
                  user.user(),
                  msg);
              return services.audit().append(
                  connection,
                  user,
                  "broadcast",
                  "online:" + online,
                  Map.of(),
                  Map.of(
                      "message",
                      msg,
                      "sessions",
                      online,
                      "opcode",
                      noticePacket.opcode()),
                  null);
            });
    BiConsumer<Session, Packet> callback =
        services.localNotice().get() != null ? services.localNotice().get() : services.globalNotice().get();
    int delivered = 0;
    if (callback != null) {
      for (Session target : snapshot) {
        if (target == null) {
          continue;
        }
        callback.accept(target, noticePacket);
        delivered++;
      }
    }
    return Map.of(
        "ok",
        true,
        "action",
        "broadcast",
        "message",
        msg,
        "sessions",
        online,
        "delivered",
        delivered,
        "opcode",
        noticePacket.opcode(),
        "auditId",
        auditId);
  }

  Map<String, Object> handleGmNotice(AdminAuth.Login login, String[] parts)
      throws Exception {
    if (parts.length < 3 || parts[2].isBlank()) {
      return Map.of("ok", false, "error", "missing_message");
    }
    return broadcastNotice(login, Map.of("message", parts[2].trim()));
  }

  Map<String, Object> handleGmKick(
      AdminAuth.Login login,
      String[] parts,
      Set<String> protectedBindHosts,
      AdminAuth adminAuth)
      throws Exception {
    if (parts.length < 3 || parts[2].isBlank()) {
      return Map.of("ok", false, "error", "missing_target");
    }
    String[] targetParts = parts[2].trim().split("\\s+", 2);
    String type = targetParts.length == 2 ? targetParts[0] : "CHARACTER";
    String value = targetParts.length == 2 ? targetParts[1] : targetParts[0];
    try {
      return kickSession(
          login,
          Map.of("target_type", type, "target_value", value),
          protectedBindHosts,
          adminAuth);
    } catch (AdminAuth.Denied ex) {
      return Map.of("ok", false, "error", "access_denied");
    } catch (IllegalArgumentException ex) {
      String code = ex.getMessage();
      return Map.of("ok", false, "error", code == null || code.isBlank() ? "invalid_request" : code);
    }
  }

  Map<String, Object> handleGmStatus(AdminAuth.Login login) throws Exception {
    int online = services.sessions().size();
    long auditId =
        services.sql().write(
            true,
            conn -> {
              GmDataOperations.ensureSchema(conn);
              return services.audit().append(
                  conn, login, "gm_status", "online:" + online, Map.of(), Map.of("online", online), null);
            });
    return Map.of(
        "ok",
        true,
        "action",
        "status",
        "online",
        online,
        "rates",
        services.tuning().snapshot(),
        "auditId",
        auditId);
  }

  private record ReloadResult(
      Map<String, Double> snapshot,
      Map<Long, Long> activeMutes,
      int loadedCount,
      long auditId) {}

  Map<String, Object> handleGmReload(AdminAuth.Login login) throws Exception {
    ReloadResult result =
        services.sql().write(
            true,
            conn -> {
              GmDataOperations.ensureSchema(conn);
              GmDataOperations.LoadedConfig loaded = loadReloadSnapshot(conn);
              Map<Long, Long> activeMutes = GmDataOperations.loadActiveMutes(conn);
              long auditId =
                  services.audit().append(
                      conn,
                      login,
                      "gm_reload",
                      "config",
                      Map.of(),
                      Map.of("reloaded", loaded.loadedCount()),
                      null);
              return new ReloadResult(
                  loaded.snapshot(), activeMutes, loaded.loadedCount(), auditId);
            },
            reloaded -> {
              services.tuning().replaceSnapshot(reloaded.snapshot());
              services.tuning().replaceMutes(reloaded.activeMutes());
            });
    return Map.of(
        "ok",
        true,
        "action",
        "reload",
        "reloaded",
        result.loadedCount(),
        "auditId",
        result.auditId());
  }

  private static GmDataOperations.LoadedConfig loadReloadSnapshot(Connection conn)
      throws SQLException {
    try {
      GmDataOperations.LoadedConfig loaded = GmDataOperations.loadConfigSnapshot(conn);
      if (loaded.rejectedBounds() > 0 || loaded.ignoredUnknown() > 0) {
        log.warn(
            "Ignored {} out-of-range and {} unknown saved server settings during reload",
            loaded.rejectedBounds(),
            loaded.ignoredUnknown());
      }
      return loaded;
    } catch (IllegalArgumentException invalidSnapshot) {
      log.warn(
          "Rejected invalid saved server config snapshot during reload ({})",
          invalidSnapshot.getMessage());
      throw invalidSnapshot;
    }
  }
}
