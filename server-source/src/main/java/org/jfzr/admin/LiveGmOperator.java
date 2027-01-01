// 【模块职责】处理自有本机 GM 变更并维护操作记录。
// 【上游入口与下游输出】控制层把合法操作交给执行器，读取配置或向数据库提交受控变更。
// 【线程模型与不变量】数据库更新和操作记录应保持一致，运行态快照与提交顺序对应。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增操作时只用新建测试库复验正向执行和持久化。
package org.jfzr.admin;


/**
 * Production opt-in GM operational write engine (-AdminWrite). Every mutation is RBAC-checked,
 * parameterized, transactional, logged to an append-only SHA-256 audit chain (p9_admin_audit_log),
 * and paired with a rollback token where applicable.
 */

import static org.jfzr.admin.AdminSupport.*;
import java.net.InetSocketAddress;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class LiveGmOperator {
  public static final String AUDIT_COOLDOWN_MS_PROP = "jfzr.p9.gmAuditCooldownMs";
  private static final long DEFAULT_AUDIT_COOLDOWN_NS = TimeUnit.SECONDS.toNanos(30L);
  private static final String AUDIT_SELECT =
      "SELECT id,at,actor,role,action,target,before_json,after_json,rollback_token,previous,digest "
          + "FROM p9_admin_audit_log";
  private static volatile BiConsumer<Session, Packet> globalNoticeBroadcaster;
  private static volatile LiveGmOperator activeInstance;

  private final GmCharacterOperations characters;
  private final GmMailOperations mail;
  private final GmCommunityOperations community;
  private final GmDataOperations records;
  private final Database db;
  private final SessionManager sessions;
  private final SqliteWriteBatchEngine sql;
  private final AdminAuth adminAuth;
  private final LiveGmOperator previousActive;
  private final ServerTuning tuning = new ServerTuning();
  private final AtomicLong mailSeq = new AtomicLong();
  private final long auditCooldownNanos;
  private final long auditEpochNs = System.nanoTime();
  private final AtomicLong lastAuditScanNs = new AtomicLong();
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(LiveGmOperator.class);
  private static final long AUTH_RBAC_WARN_INTERVAL_NS = 10_000_000_000L;
  private final GmDataOperations.DeniedAuditThrottle inGameUnauthDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle(3, 20);
  private final GmDataOperations.DeniedAuditThrottle inGameRoleDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle(10, 40);
  private volatile Set<String> protectedBindHosts = defaultProtectedBindHosts();
  private final GmDataOperations.DeniedAuditThrottle enforcementDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle();
  private final GmDataOperations.DeniedAuditThrottle unauthWebDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle(3, 20);
  private final GmDataOperations.DeniedAuditThrottle authRbacDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle(10, 60);
  private final java.util.concurrent.atomic.AtomicLong lastAuthRbacThrottleWarnNs =
      new java.util.concurrent.atomic.AtomicLong();
  private volatile BiConsumer<Session, Packet> noticeBroadcaster;
  private volatile boolean lastEvidenceChainOk = true;
  private volatile boolean lastAuditChainOk = true;

  private record IntegrityStatus(boolean evidenceChainOk, boolean auditChainOk, String error) {}

  // Player fields, normal rate configuration and catalog reads.
  List<Map<String, Object>> searchCatalog(String query) throws Exception { return characters.searchCatalog(query); }

  // Validated mailbox transactions and result projections.
  List<Map<String, Object>> recentMail(long owner) throws Exception { return mail.recentMail(owner); }

  // Already-authorized notices, session actions and service status.
  public static Packet buildNoticePacket(String actor, String message) {
    return GmCommunityOperations.buildNoticePacket(actor, message);
  }

  // Owned SQLite setup, read models, ordinary backup and stored result data.
  static void ensureSchema(Connection connection) throws SQLException { GmDataOperations.ensureSchema(connection); }
  public List<Map<String, Object>> recentAudit() throws Exception {
    return recentAudit(AdminAuth.Role.SUPER_ADMIN);
  }
  public List<Map<String, Object>> recentAudit(AdminAuth.Role role) throws Exception {
    return records.recentAudit(role == AdminAuth.Role.SUPER_ADMIN);
  }
  List<Map<String, Object>> bans(boolean activeOnly) throws Exception { return records.bans(activeOnly); }
  private static Map<String, Object> rollbackResponse(
      String act, Map<String, String> flat, long auditId) {
    return GmDataOperations.rollbackResponse(act, flat, auditId);
  }
  private static Map<String, Object> auditRecord(Connection connection, String token)
      throws Exception {
    return GmDataOperations.auditRecord(connection, token);
  }
  private static Map<String, String> parseSimpleFlatJson(String simpleFlatJsonKey) {
    return GmDataOperations.parseSimpleFlatJson(simpleFlatJsonKey);
  }

  public LiveGmOperator(Database db, SessionManager sessions, SqliteWriteBatchEngine sql)
      throws Exception {
    this(db, sessions, sql, null, null, (AdminAuth) null);
  }

  public LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      SaveGuardianService sharedGuardian)
      throws Exception {
    this(db, sessions, sql, null, null, sharedGuardian);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost)
      throws Exception {
    this(db, sessions, sql, bindHost, adminHost, resolveAuditCooldownNanos(), null, null);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost,
      long auditCooldownNanos)
      throws Exception {
    this(db, sessions, sql, bindHost, adminHost, auditCooldownNanos, null, null);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost,
      AdminAuth adminAuth)
      throws Exception {
    this(db, sessions, sql, bindHost, adminHost, resolveAuditCooldownNanos(), adminAuth, null);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost,
      SaveGuardianService sharedGuardian)
      throws Exception {
    this(db, sessions, sql, bindHost, adminHost, resolveAuditCooldownNanos(), null, sharedGuardian);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost,
      AdminAuth adminAuth,
      SaveGuardianService sharedGuardian)
      throws Exception {
    this(db, sessions, sql, bindHost, adminHost, resolveAuditCooldownNanos(), adminAuth, sharedGuardian);
  }

  LiveGmOperator(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      String bindHost,
      String adminHost,
      long auditCooldownNanos,
      AdminAuth adminAuth,
      SaveGuardianService sharedGuardian)
      throws Exception {
    this.db = db;
    this.sessions = sessions;
    this.sql = sql;
    this.auditCooldownNanos = Math.max(0L, auditCooldownNanos);
    this.adminAuth = adminAuth;
    setProtectedBindHosts(bindHost, adminHost);
    var services = new GmOperationServices(db, sessions, sql, tuning, mailSeq,
        () -> noticeBroadcaster, () -> globalNoticeBroadcaster, AUDIT_SELECT,
        LiveGmOperator::appendAudit, this::recordEnforcementDenial, sharedGuardian);
    this.characters = new GmCharacterOperations(services);
    this.mail = new GmMailOperations(services);
    this.community = new GmCommunityOperations(services);
    this.records = new GmDataOperations(services);
    records.initSchemaAndLoadRates();
    runStartupIntegrityCheck();
    ServerTuning.bind(db, tuning);
    this.previousActive = activeInstance;
    activeInstance = this;
  }

  public void close() {
    if (activeInstance == this) {
      activeInstance = previousActive;
    }
    if (previousActive != null && previousActive.db == db) {
      ServerTuning.bind(db, previousActive.tuning);
    } else {
      ServerTuning.remove(db);
    }
  }

  public void setNoticeBroadcaster(BiConsumer<Session, Packet> broadcaster) {
    this.noticeBroadcaster = broadcaster;
  }

  public static void setGlobalNoticeBroadcaster(BiConsumer<Session, Packet> broadcaster) {
    globalNoticeBroadcaster = broadcaster;
  }

  boolean lastEvidenceChainOk() {
    return lastEvidenceChainOk;
  }

  boolean lastAuditChainOk() {
    return lastAuditChainOk;
  }

  private IntegrityStatus checkIntegrityChains() {
    try {
      IntegrityStatus status =
          sql.read(
              connection -> {
                boolean evidenceOk = FairPlayEnforcementEngine.verifyJournal(connection);
                boolean auditOk = verifyAuditChain(connection);
                return new IntegrityStatus(evidenceOk, auditOk, null);
              });
      lastEvidenceChainOk = status.evidenceChainOk();
      lastAuditChainOk = status.auditChainOk();
      return status;
    } catch (Exception err) {
      lastEvidenceChainOk = false;
      lastAuditChainOk = false;
      String msg = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
      log.error("[FairPlay/Audit] integrity chain check failed: {}", msg, err);
      return new IntegrityStatus(false, false, msg);
    }
  }

  private void runStartupIntegrityCheck() {
    IntegrityStatus status = checkIntegrityChains();
    if (status.evidenceChainOk() && status.auditChainOk()) {
      return;
    }
    log.error(
        "[FairPlay/Audit] startup integrity check failed evidenceChainOk={} auditChainOk={} error={}",
        status.evidenceChainOk(),
        status.auditChainOk(),
        status.error() == null ? "" : status.error());
    if (Boolean.getBoolean("jfzr.p9.integrityFailFast")) {
      throw new IllegalStateException(
          "integrity_chain_check_failed:evidence="
              + status.evidenceChainOk()
              + ",audit="
              + status.auditChainOk());
    }
  }

  public static LiveGmOperator activeInstance() {
    return activeInstance;
  }

  void setProtectedBindHosts(String... hosts) {
    Set<String> merged = new LinkedHashSet<>(defaultProtectedBindHosts());
    if (hosts != null) {
      for (String host : hosts) {
        if (host != null && !host.isBlank()) {
          merged.add(host.strip());
        }
      }
    }
    this.protectedBindHosts = Set.copyOf(merged);
  }

  private static Set<String> defaultProtectedBindHosts() {
    Set<String> hosts = new LinkedHashSet<>();
    for (String prop : List.of("jfzr.p9.adminBind", "jfzr.p9.adminHost")) {
      String val = System.getProperty(prop);
      if (val != null && !val.isBlank()) {
        hosts.add(val.strip());
      }
    }
    return Set.copyOf(hosts);
  }

  private static String auditDigest(
      long at,
      String actor,
      String role,
      String action,
      String target,
      String beforeJson,
      String afterJson,
      String token,
      String prev)
      throws Exception {
    return sha(
        json(
            List.of(
                at,
                actor,
                role,
                action,
                target,
                beforeJson,
                afterJson,
                token == null ? "" : token,
                prev)));
  }

  private static long appendAudit(
      Connection connection,
      AdminAuth.Login user,
      String action,
      String target,
      Object beforeObj,
      Object afterObj,
      String rollbackToken)
      throws Exception {
    var last =
        rows(connection, "SELECT at, digest FROM p9_admin_audit_log ORDER BY id DESC LIMIT 1");
    String prev = last.isEmpty() ? "0".repeat(64) : String.valueOf(last.getFirst().get("digest"));
    long lastAt =
        last.isEmpty() ? Long.MIN_VALUE : ((Number) last.getFirst().get("at")).longValue();
    long at = Math.max(now(), lastAt);
    String bJson = json(beforeObj);
    String aJson = json(afterObj);
    String dig =
        auditDigest(
            at, user.user(), user.role().name(), action, target, bJson, aJson, rollbackToken, prev);
    update(
        connection,
        "INSERT INTO p9_admin_audit_log(at,actor,role,action,target,before_json,after_json,"
            + "rollback_token,previous,digest) VALUES(?,?,?,?,?,?,?,?,?,?)",
        at,
        user.user(),
        user.role().name(),
        action,
        target,
        bJson,
        aJson,
        rollbackToken,
        prev,
        dig);
    return scalar(connection, "SELECT last_insert_rowid()");
  }

  public static boolean verifyAuditChain(Connection connection) throws Exception {
    if (scalar(
            connection,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_admin_audit_log'")
        == 0) {
      return true;
    }
    String prev = "0".repeat(64);
    long prevId = 0L;
    long prevAt = Long.MIN_VALUE;
    for (var lookup : rows(connection, AUDIT_SELECT + " ORDER BY id")) {
      if (!(lookup.get("id") instanceof Number idNum)
          || !(lookup.get("at") instanceof Number atNum)) {
        return false;
      }
      long rowId = idNum.longValue();
      long rowAt = atNum.longValue();
      if (rowId <= prevId || rowAt < prevAt || !prev.equals(lookup.get("previous"))) {
        return false;
      }

      String tok =
          lookup.get("rollback_token") == null ? "" : String.valueOf(lookup.get("rollback_token"));
      String expected =
          auditDigest(
              rowAt,
              String.valueOf(lookup.get("actor")),
              String.valueOf(lookup.get("role")),
              String.valueOf(lookup.get("action")),
              String.valueOf(lookup.get("target")),
              String.valueOf(lookup.get("before_json")),
              String.valueOf(lookup.get("after_json")),
              tok,
              prev);
      if (!expected.equals(lookup.get("digest"))) {
        return false;
      }

      prev = expected;
      prevId = rowId;
      prevAt = rowAt;
    }
    return true;
  }

  Map<String, Object> execute(AdminAuth.Login user, Map<String, String> args) throws Exception {
    if (user.role() == AdminAuth.Role.VIEWER) {
      String attempted = args == null ? "gm" : args.getOrDefault("action", "gm");
      recordSecurityDenial(
          GmDataOperations.DenialTier.AUTH_RBAC,
          user.address(),
          user.user(),
          user.role(),
          attempted,
          403);
      throw new AdminAuth.Denied(403);
    }

    String action = text(args, "action", 32);
    return switch (action) {
      case "rates" -> characters.updateRate(user, args);
      case "edit_character" -> {
        if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
          recordSecurityDenial(
              GmDataOperations.DenialTier.AUTH_RBAC,
              user.address(),
              user.user(),
              user.role(),
              "edit_character",
              403);
          throw new AdminAuth.Denied(403);
        }

        yield characters.editCharacter(user, args);
      }
      case "send_mail" -> mail.sendMail(user, args);
      case "recall_mail" -> mail.recallMail(user, args);
      case "kick" -> community.kickSession(user, args, protectedBindHosts, adminAuth);
      case "mute" -> community.muteCharacter(user, args);
      case "ban" -> banTarget(user, args);
      case "unban" -> unbanTarget(user, args);
      case "broadcast" -> community.broadcastNotice(user, args);
      case "backup" -> {
        if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
          recordSecurityDenial(
              GmDataOperations.DenialTier.AUTH_RBAC,
              user.address(),
              user.user(),
              user.role(),
              "backup",
              403);
          throw new AdminAuth.Denied(403);
        }

        yield records.triggerBackup(user);
      }
      case "rollback" -> {
        if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
          recordSecurityDenial(
              GmDataOperations.DenialTier.AUTH_RBAC,
              user.address(),
              user.user(),
              user.role(),
              "rollback",
              403);
          throw new AdminAuth.Denied(403);
        }

        yield rollbackByToken(user, args);
      }
      default -> throw new IllegalArgumentException("unknown_gm_action");
    };
  }

  private record BanOutcome(long banId, Set<String> protectedAccounts) {}

  private Map<String, Object> banTarget(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String targetType = text(args, "target_type", 16).toUpperCase(Locale.ROOT);
    String targetValue = text(args, "target_value", 96);
    long duration = number(args, "duration", 0, 315_360_000L);
    String rawReason = args.get("reason");
    if (rawReason == null) {
      rawReason = "GM 停权处理";
    }
    check(rawReason.codePoints().noneMatch(Character::isISOControl), "reason");
    String reason = rawReason.strip();
    if (reason.isEmpty()) {
      reason = "GM 停权处理";
    }
    check(reason.length() <= 200, "reason");
    check(reason.codePoints().noneMatch(Character::isISOControl), "reason");
    if ("IP".equals(targetType)) {
      String ipRejection = GmEnforcementGuards.validateBanIp(targetValue, protectedBindHosts);
      if (ipRejection != null) {
        recordEnforcementDenial(
            user,
            "ban_denied",
            "IP:" + targetValue,
            Map.of(),
            Map.of("denied", true, "reason", ipRejection));
        throw new IllegalArgumentException(ipRejection);
      }
    }
    String finalReason = reason;
    BanOutcome outcome =
        sql.write(
            true,
            connection ->
                persistBanOrDeny(connection, user, targetType, targetValue, duration, finalReason));
    if (outcome.banId() < 0) {
      throw new AdminAuth.Denied(403);
    }
    int kicked =
        (user.role() != AdminAuth.Role.SUPER_ADMIN && "IP".equals(targetType))
            ? GmEnforcementGuards.kickNonProtectedIpSessions(
                sessions, targetValue, outcome.protectedAccounts())
            : FairPlayBanStore.kickMatching(sessions, targetType, targetValue);
    return Map.of(
        "ok", true,
        "action", "ban",
        "banId", outcome.banId(),
        "kicked", kicked,
        "targetType", targetType,
        "targetValue", targetValue);
  }

  private BanOutcome persistBanOrDeny(
      Connection connection,
      AdminAuth.Login user,
      String targetType,
      String targetValue,
      long duration,
      String reason)
      throws Exception {
    ensureSchema(connection);
    boolean nonSuperAdmin = user.role() != AdminAuth.Role.SUPER_ADMIN;
    if (nonSuperAdmin
        && GmEnforcementGuards.isProtectedTarget(
            connection, sessions, adminAuth, targetType, targetValue)) {
      appendAudit(
          connection,
          user,
          "ban_denied",
          targetType + ":" + targetValue,
          Map.of("active", 0),
          Map.of("denied", true, "reason", "protected_super_admin_target"),
          null);
      return new BanOutcome(-1L, Set.of());
    }
    if (nonSuperAdmin) {
      FairPlayBanStore.ensureSchema(connection);
      String deniedIssuer = protectedActiveBanIssuer(connection, user, targetType, targetValue);
      if (deniedIssuer != null) {
        appendAudit(
            connection,
            user,
            "ban_denied",
            targetType + ":" + targetValue,
            Map.of("active", 1),
            Map.of("denied", true, "reason", "protected_ban_issuer", "issuer", deniedIssuer),
            null);
        return new BanOutcome(-1L, Set.of());
      }
    }
    Set<String> protectedAccounts =
        (nonSuperAdmin && "IP".equals(targetType))
            ? GmEnforcementGuards.loadProtectedSuperAdminAccounts(connection)
            : Set.of();
    long id = FairPlayBanStore.ban(connection, targetType, targetValue, duration, reason, user.user());
    appendAudit(
        connection,
        user,
        "ban",
        targetType + ":" + targetValue,
        Map.of("active", 0),
        Map.of("banId", id, "duration", duration, "reason", reason),
        null);
    return new BanOutcome(id, protectedAccounts);
  }

  private static String protectedActiveBanIssuer(
      Connection connection, AdminAuth.Login user, String targetType, String targetValue)
      throws SQLException {
    long nowSec = now();
    List<Map<String, Object>> existing;
    if ("IP".equals(targetType)) {
      String primaryIp = normalizedIpForBanLookup(targetValue);
      String alternateIp = alternateIpForBanLookup(primaryIp);
      existing =
          rows(
              connection,
              "SELECT actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='IP' "
                  + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              primaryIp,
              alternateIp,
              nowSec);
    } else {
      existing =
          rows(
              connection,
              "SELECT actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type=? AND LOWER(target_value)=? "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              targetType,
              targetValue.strip().toLowerCase(Locale.ROOT),
              nowSec);
    }
    if (existing.isEmpty()) {
      return null;
    }
    Object rawActor = existing.getFirst().get("actor");
    String issuer = rawActor == null ? "" : String.valueOf(rawActor).trim();
    return GmEnforcementGuards.canOperatorUnban(connection, user, issuer) ? null : issuer;
  }

  private static String normalizedIpForBanLookup(String targetValue) {
    String canonical = GmEnforcementGuards.canonicalIpLiteral(targetValue);
    if (canonical != null && !canonical.isEmpty()) {
      return canonical.toLowerCase(Locale.ROOT);
    }
    return targetValue.strip().toLowerCase(Locale.ROOT);
  }

  private static String alternateIpForBanLookup(String canonicalIp) {
    if (isValidIpv4(canonicalIp)) {
      return "::ffff:" + canonicalIp;
    }
    if (canonicalIp.indexOf(':') >= 0) {
      return compressExpandedIpv6(canonicalIp);
    }
    return canonicalIp;
  }

  private static String compressExpandedIpv6(String expanded) {
    String[] parts = expanded.split(":", -1);
    if (parts.length != 8) {
      return expanded;
    }
    int bestStart = -1;
    int bestLen = 0;
    int runStart = -1;
    for (int i = 0; i <= 8; i++) {
      if (i < 8 && "0".equals(parts[i])) {
        if (runStart < 0) {
          runStart = i;
        }
      } else if (runStart >= 0) {
        int runLen = i - runStart;
        if (runLen >= 2 && runLen > bestLen) {
          bestStart = runStart;
          bestLen = runLen;
        }
        runStart = -1;
      }
    }
    if (bestStart < 0) {
      return expanded;
    }
    StringBuilder out = new StringBuilder(39);
    for (int i = 0; i < 8; i++) {
      if (i == bestStart) {
        out.append("::");
        i += bestLen - 1;
        continue;
      }
      if (i > 0 && i != bestStart + bestLen) {
        out.append(':');
      }
      out.append(parts[i]);
    }
    return out.toString();
  }

  private void recordEnforcementDenial(
      AdminAuth.Login user,
      String action,
      String target,
      Map<String, Object> before,
      Map<String, Object> after) {
    String safeActor = GmDataOperations.sanitizeLabel(user == null ? "" : user.user(), 64);
    String safeAction = GmDataOperations.sanitizeLabel(action, 40);
    String safeTarget = GmDataOperations.sanitizeLabel(target, 120);
    String throttleKey = safeActor + ":" + safeAction + ":" + safeTarget;
    long suppressed = enforcementDeniedThrottle.acquire(throttleKey, System.nanoTime());
    if (suppressed < 0L) {
      return;
    }
    Map<String, Object> payload = new LinkedHashMap<>(after == null ? Map.of() : after);
    if (suppressed > 0L) {
      payload.put("suppressed", suppressed);
    }
    Map<String, Object> beforeMap = before == null ? Map.of() : before;
    try {
      sql.write(
          false,
          conn -> {
            ensureSchema(conn);
            return appendAudit(conn, user, action, target, beforeMap, payload, null);
          });
    } catch (Exception err) {
      log.warn("Failed to persist {} audit target={}", safeAction, safeTarget, err);
    }
  }

  private record UnbanOutcome(Map<String, Object> response, boolean denied, String issuer) {}

  private Map<String, Object> unbanTarget(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long banId = number(args, "ban_id", 1, Integer.MAX_VALUE);
    UnbanOutcome outcome =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              FairPlayBanStore.ensureSchema(connection);
              if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
                String deniedIssuer = protectedUnbanIssuer(connection, user, banId);
                if (deniedIssuer != null) {
                  return new UnbanOutcome(null, true, deniedIssuer);
                }
              }
              boolean ok = FairPlayBanStore.unban(connection, banId, user.user());
              check(ok, "ban_not_active");
              long auditId =
                  appendAudit(
                      connection,
                      user,
                      "unban",
                      "ban:" + banId,
                      Map.of("active", 1),
                      Map.of("active", 0),
                      null);
              return new UnbanOutcome(
                  Map.of("ok", true, "action", "unban", "banId", banId, "auditId", auditId),
                  false,
                  null);
            });
    if (outcome.denied()) {
      recordEnforcementDenial(
          user,
          "unban_denied",
          "ban:" + banId,
          Map.of("active", 1),
          Map.of("denied", true, "reason", "protected_ban_issuer", "issuer", outcome.issuer()));
      throw new AdminAuth.Denied(403);
    }
    return outcome.response();
  }

  private static String protectedUnbanIssuer(
      Connection connection, AdminAuth.Login user, long banId) throws Exception {
    var existing =
        rows(connection, "SELECT actor, active FROM p9_fairplay_bans WHERE id=?", banId);
    if (existing.isEmpty()) {
      return null;
    }
    var row = existing.getFirst();
    if (((Number) row.get("active")).intValue() != 1) {
      return null;
    }
    String issuer = row.get("actor") == null ? "" : String.valueOf(row.get("actor")).trim();
    return GmEnforcementGuards.canOperatorUnban(connection, user, issuer) ? null : issuer;
  }

  static String normalizeGmAccount(String account) {
    return normalizeAccountKey(account);
  }

  private static int gmRolePrivilegeRank(String role) {
    return switch (role) {
      case "SUPER_ADMIN" -> 3;
      case "GM_OPERATOR" -> 2;
      case "VIEWER" -> 1;
      default -> 0;
    };
  }

  private static String selectBeforeRole(List<Map<String, Object>> existing) {
    if (existing.isEmpty()) {
      return "NONE";
    }
    String bestRole = String.valueOf(existing.getFirst().get("role"));
    int bestRank = gmRolePrivilegeRank(bestRole);
    for (int i = 1; i < existing.size(); i++) {
      String candidate = String.valueOf(existing.get(i).get("role"));
      int candidateRank = gmRolePrivilegeRank(candidate);
      if (candidateRank > bestRank) {
        bestRole = candidate;
        bestRank = candidateRank;
      }
    }
    return bestRole;
  }

  public static void grantGmRole(Database db, String account, String role, String grantedBy)
      throws Exception {
    check(db != null, "gm_db");
    check(account != null && !account.isBlank() && account.length() <= 64
        && account.codePoints().noneMatch(Character::isISOControl), "gm_account");
    check(role != null && !role.isBlank(), "gm_role");
    AdminAuth.Role parsed = AdminAuth.Role.valueOf(role.trim().toUpperCase(Locale.ROOT));
    check(grantedBy == null || grantedBy.codePoints().noneMatch(Character::isISOControl),
        "gm_grantor");
    String grantor = (grantedBy == null || grantedBy.isBlank()) ? "system" : grantedBy.trim();
    check(grantor.length() <= 64, "gm_grantor");
    String normalizedAccount = normalizeGmAccount(account);
    LiveGmOperator op = activeInstance;
    if (op != null && op.db == db) {
      op.sql.write(true, conn -> {
        grantGmRoleInTxn(conn, normalizedAccount, parsed, grantor);
        return null;
      });
      return;
    }
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      grantGmRoleInTxn(conn, normalizedAccount, parsed, grantor);
      tx.commit();
    }
  }

  private static void grantGmRoleInTxn(
      Connection conn, String account, AdminAuth.Role parsed, String grantor)
      throws Exception {
    ensureSchema(conn);
    String normalizedAccount = normalizeGmAccount(account);
    List<Map<String, Object>> matching = new ArrayList<>();
    for (var row :
        rows(conn, "SELECT account, role FROM p9_gm_roles ORDER BY granted_at DESC, rowid DESC")) {
      Object rawAccount = row.get("account");
      if (rawAccount != null
          && normalizedAccount.equals(normalizeGmAccount(String.valueOf(rawAccount)))) {
        matching.add(row);
      }
    }
    String beforeRole = selectBeforeRole(matching);
    for (var row : matching) {
      String rawAccount = String.valueOf(row.get("account"));
      if (!normalizedAccount.equals(rawAccount)) {
        update(conn, "DELETE FROM p9_gm_roles WHERE account = ?", rawAccount);
      }
    }
    update(conn,
        "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?) "
            + "ON CONFLICT(account) DO UPDATE SET role=excluded.role,granted_at=excluded.granted_at,granted_by=excluded.granted_by",
        normalizedAccount, parsed.name(), now(), grantor);
    var grantorLogin = new AdminAuth.Login(grantor, AdminAuth.Role.SUPER_ADMIN, "", now(), "system");
    appendAudit(conn, grantorLogin, "grant_gm_role", "account:" + normalizedAccount,
        Map.of("role", beforeRole), Map.of("role", parsed.name(), "grantedBy", grantor), null);
  }

  void recordSuperAdminIp(String ip, String account) throws Exception {
    String canonicalIp = GmEnforcementGuards.canonicalIpLiteral(ip);
    if (canonicalIp == null) {
      return;
    }
    sql.write(
        true,
        conn -> {
          ensureSchema(conn);
          GmDataOperations.recordSuperAdminIp(conn, canonicalIp, account);
          return null;
        });
  }

  void recordConsoleEvent(String actor, AdminAuth.Role role, String action, String target)
      throws Exception {
    check(actor != null && !actor.isBlank(), "console_actor");
    check(role != null, "console_role");
    check(action != null && !action.isBlank(), "console_action");
    String safeTarget = target == null ? "" : target;
    var login = new AdminAuth.Login(actor, role, "", now(), "console");
    sql.write(true, conn -> {
      ensureSchema(conn);
      return appendAudit(
          conn, login, action, safeTarget, Map.of(), Map.of("source", "console"), null);
    });
  }

  void recordSecurityDenial(
      String ip, String actor, AdminAuth.Role role, String actionName, int status) {
    recordSecurityDenial(GmDataOperations.DenialTier.UNAUTH, ip, actor, role, actionName, status);
  }

  void recordSecurityDenial(
      GmDataOperations.DenialTier tier,
      String ip,
      String actor,
      AdminAuth.Role role,
      String actionName,
      int status) {
    GmDataOperations.DenialTier effectiveTier =
        tier == null ? GmDataOperations.DenialTier.UNAUTH : tier;
    String safeIp = GmDataOperations.sanitizeLabel(ip, 45);
    String safeActor = GmDataOperations.sanitizeActor(actor);
    String safeAction = GmDataOperations.sanitizeLabel(actionName, 40);
    if (safeAction.isEmpty()) {
      safeAction = "unknown";
    }
    String throttleKey =
        GmDataOperations.denialThrottleKey(effectiveTier, safeIp, safeActor, safeAction, status);
    GmDataOperations.DeniedAuditThrottle throttle =
        effectiveTier == GmDataOperations.DenialTier.AUTH_RBAC
            ? authRbacDeniedThrottle
            : unauthWebDeniedThrottle;
    long nowNs = System.nanoTime();
    long suppressed = throttle.acquire(throttleKey, nowNs);
    if (suppressed < 0L) {
      if (effectiveTier == GmDataOperations.DenialTier.AUTH_RBAC) {
        warnAuthRbacThrottled(nowNs, safeActor, safeAction, status);
      }
      return;
    }
    AdminAuth.Role safeRole = role == null ? AdminAuth.Role.VIEWER : role;
    String event = status == 403 ? "access_denied" : "auth_denied";
    String target = safeAction + ":" + status;
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("source", "console");
    after.put("ip", safeIp);
    after.put("action", safeAction);
    after.put("status", status);
    if (suppressed > 0L) {
      after.put("suppressed", suppressed);
    }
    var login = new AdminAuth.Login(safeActor, safeRole, "", now(), safeIp);
    try {
      sql.write(
          false,
          conn -> {
            ensureSchema(conn);
            return appendAudit(conn, login, event, target, Map.of(), after, null);
          });
    } catch (Exception err) {
      log.warn("Failed to persist {} audit status={} action={}", event, status, safeAction, err);
    }
  }

  private void warnAuthRbacThrottled(long nowNs, String actor, String action, int status) {
    long prev = lastAuthRbacThrottleWarnNs.get();
    if ((prev == 0L || nowNs - prev >= AUTH_RBAC_WARN_INTERVAL_NS)
        && lastAuthRbacThrottleWarnNs.compareAndSet(prev, nowNs)) {
      log.warn(
          "AUTH_RBAC security denial audit throttled actor={} action={} status={}",
          actor,
          action,
          status);
    }
  }

  public static Map<String, Object> dispatchInGameGmCommand(Session sender, String rawCommand)
      throws Exception {
    LiveGmOperator op = activeInstance;
    if (op == null) {
      return Map.of("ok", false, "error", "gm_operator_inactive");
    }
    return op.executeInGameCommand(sender, rawCommand);
  }

  public Map<String, Object> executeInGameCommand(Session sender, String rawCommand)
      throws Exception {
    String trimmed = rawCommand == null ? "" : rawCommand.strip();
    if (!isGmCommandPrefix(trimmed)) {
      return Map.of("ok", false, "error", "not_gm_command");
    }
    String account = (sender == null || sender.account() == null) ? "" : sender.account().trim();
    long characterId = sender == null ? 0L : sender.characterId();
    String[] parts = trimmed.split("\\s+", 3);
    String sub = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "status";
    if (sender == null
        || sender.isRevoked()
        || FairPlayBanStore.isBanned(db, account, characterId, remoteIp(sender))) {
      recordDeniedGmAttempt(GmDataOperations.DenialTier.UNAUTH, account, characterId, sub, rawCommand);
      return Map.of("ok", false, "error", "access_denied");
    }
    AdminAuth.Role role = lookupGmRole(account);
    if (role == null || role == AdminAuth.Role.VIEWER) {
      GmDataOperations.DenialTier tier =
          role == null ? GmDataOperations.DenialTier.UNAUTH : GmDataOperations.DenialTier.AUTH_RBAC;
      recordDeniedGmAttempt(tier, account, characterId, sub, rawCommand);
      return Map.of("ok", false, "error", "access_denied");
    }
    if (role == AdminAuth.Role.SUPER_ADMIN) {
      recordSuperAdminIp(remoteIp(sender), account);
    }
    AdminAuth.Login login = new AdminAuth.Login(account, role, "", now() + 60, "in-game");
    return switch (sub) {
      case "notice" -> community.handleGmNotice(login, parts);
      case "kick" -> community.handleGmKick(login, parts, protectedBindHosts, adminAuth);
      case "status" -> community.handleGmStatus(login);
      case "reload" -> community.handleGmReload(login);
      case "audit" -> handleGmAudit(login);
      default -> Map.of("ok", false, "error", "unknown_gm_subcommand", "subcommand", sub);
    };
  }

  private record AuditSlotAttempt(boolean acquired, long previousSlotNs, long remainingNs) {}

  private static long resolveAuditCooldownNanos() {
    Long configuredMs = Long.getLong(AUDIT_COOLDOWN_MS_PROP);
    if (configuredMs == null || configuredMs < 0L) {
      return DEFAULT_AUDIT_COOLDOWN_NS;
    }
    return TimeUnit.MILLISECONDS.toNanos(configuredMs);
  }

  private AuditSlotAttempt tryAcquireAuditSlot(long nowElapsedNs) {
    if (auditCooldownNanos <= 0L) {
      long prev = lastAuditScanNs.getAndSet(nowElapsedNs);
      return new AuditSlotAttempt(true, prev, 0L);
    }
    while (true) {
      long prev = lastAuditScanNs.get();
      if (prev != 0L) {
        long elapsed = nowElapsedNs - prev;
        if (elapsed < auditCooldownNanos) {
          return new AuditSlotAttempt(false, prev, auditCooldownNanos - elapsed);
        }
      }
      if (lastAuditScanNs.compareAndSet(prev, nowElapsedNs)) {
        return new AuditSlotAttempt(true, prev, 0L);
      }
    }
  }

  private Map<String, Object> recordAuditCooldownDenial(AdminAuth.Login login, long remainingNs)
      throws Exception {
    long retryAfterMs = Math.max(1L, (remainingNs + 999_999L) / 1_000_000L);
    long deniedAuditId =
        sql.write(
            true,
            conn -> {
              ensureSchema(conn);
              return appendAudit(
                  conn,
                  login,
                  "gm_audit_denied",
                  "inventory_snapshot",
                  Map.of(),
                  Map.of("denied", true, "reason", "audit_cooldown", "retryAfterMs", retryAfterMs),
                  null);
            });
    return Map.of(
        "ok", false,
        "action", "audit",
        "error", "audit_cooldown",
        "retryAfterMs", retryAfterMs,
        "auditId", deniedAuditId);
  }

  private long recordAuditStart(AdminAuth.Login login) throws Exception {
    return sql.write(
        true,
        conn -> {
          ensureSchema(conn);
          return appendAudit(
              conn,
              login,
              "gm_audit_start",
              "inventory_snapshot",
              Map.of(),
              Map.of("phase", "start"),
              null);
        });
  }

  private Map<String, Object> handleGmAudit(AdminAuth.Login login) throws Exception {
    long nowElapsedNs = Math.max(1L, System.nanoTime() - auditEpochNs);
    AuditSlotAttempt slot = tryAcquireAuditSlot(nowElapsedNs);
    if (!slot.acquired()) {
      return recordAuditCooldownDenial(login, slot.remainingNs());
    }
    long startAuditId;
    try {
      startAuditId = recordAuditStart(login);
    } catch (Exception ex) {
      lastAuditScanNs.compareAndSet(nowElapsedNs, slot.previousSlotNs());
      throw ex;
    }
    var collisions = org.jfzr.fairplay.FairPlayReportBridge.auditInventorySnapshot(db);
    var telemetry = org.jfzr.fairplay.FairPlayReportBridge.reviewActiveTelemetry();
    long auditId =
        sql.write(
            true,
            conn -> {
              ensureSchema(conn);
              return appendAudit(
                  conn,
                  login,
                  "gm_audit",
                  "inventory_snapshot",
                  Map.of("startAuditId", startAuditId),
                  Map.of(
                      "startAuditId", startAuditId,
                      "duplicateOids", collisions.size(),
                      "telemetryStreams", telemetry.streams(),
                      "telemetryReviewStreams", telemetry.reviewStreams()),
                  null);
            });
    IntegrityStatus integrity = checkIntegrityChains();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("action", "audit");
    out.put("duplicateOids", collisions.size());
    out.put("telemetryStreams", telemetry.streams());
    out.put("telemetryReviewStreams", telemetry.reviewStreams());
    out.put("auditId", auditId);
    out.put("evidenceChainOk", integrity.evidenceChainOk());
    out.put("auditChainOk", integrity.auditChainOk());
    if (integrity.error() != null) { out.put("integrityError", integrity.error()); }
    return out;
  }

  private static boolean isGmCommandPrefix(String trimmed) {
    if (trimmed.equals("/gm")) {
      return true;
    }
    return trimmed.length() > 3
        && trimmed.startsWith("/gm")
        && Character.isWhitespace(trimmed.charAt(3));
  }

  private static String remoteIp(Session sender) {
    if (sender != null
        && sender.channel() != null
        && sender.channel().remoteAddress() instanceof InetSocketAddress isa) {
      if (isa.getAddress() != null) {
        return isa.getAddress().getHostAddress();
      }
      String canonical = GmEnforcementGuards.canonicalIpLiteral(isa.getHostString());
      return canonical != null ? canonical : "";
    }
    return "";
  }

  private AdminAuth.Role lookupGmRole(String account) throws Exception {
    String normalizedAccount = normalizeGmAccount(account);
    if (normalizedAccount.isEmpty()) {
      return null;
    }
    return sql.read(conn -> lookupGmRoleInConn(conn, normalizedAccount));
  }

  private static AdminAuth.Role lookupGmRoleInConn(Connection conn, String normalizedAccount)
      throws SQLException {
    if (scalar(
            conn,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'")
        == 0) {
      return null;
    }
    var exact =
        rows(
            conn,
            "SELECT role FROM p9_gm_roles WHERE account = ? "
                + "ORDER BY granted_at DESC, rowid DESC LIMIT 1",
            normalizedAccount);
    if (!exact.isEmpty()) {
      return AdminAuth.Role.valueOf(String.valueOf(exact.getFirst().get("role")));
    }
    for (var row :
        rows(conn, "SELECT account, role FROM p9_gm_roles ORDER BY granted_at DESC, rowid DESC")) {
      Object rawAccount = row.get("account");
      if (rawAccount != null
          && normalizedAccount.equals(normalizeGmAccount(String.valueOf(rawAccount)))) {
        return AdminAuth.Role.valueOf(String.valueOf(row.get("role")));
      }
    }
    return null;
  }

  private void recordDeniedGmAttempt(
      GmDataOperations.DenialTier tier, String account, long charId, String sub, String raw)
      throws Exception {
    String safeActor = sanitizeAuditField(account, 64).strip();
    if (safeActor.isEmpty()) {
      safeActor = "anonymous";
    }
    String subjectKey =
        account.isEmpty() ? "char:" + charId : "acct:" + account.toLowerCase(Locale.ROOT);
    GmDataOperations.DeniedAuditThrottle throttle =
        tier == GmDataOperations.DenialTier.AUTH_RBAC
            ? inGameRoleDeniedThrottle
            : inGameUnauthDeniedThrottle;
    long suppressed = throttle.acquire(subjectKey, System.nanoTime());
    if (suppressed < 0L) {
      return;
    }
    AdminAuth.Login anon =
        new AdminAuth.Login(safeActor, AdminAuth.Role.VIEWER, "", now(), "in-game");
    String safeSub = sanitizeAuditField(sub, 32);
    if (safeSub.isEmpty()) {
      safeSub = "unknown";
    }
    String clipped = sanitizeAuditField(raw, 120);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("command", clipped);
    if (suppressed > 0L) {
      after.put("suppressed", suppressed);
    }
    String finalSub = safeSub;
    sql.write(
        false,
        conn -> {
          ensureSchema(conn);
          return appendAudit(conn, anon, "gm_denied", finalSub, Map.of(), after, null);
        });
  }

  private static long recordRollback(
      Connection connection,
      AdminAuth.Login user,
      String token,
      Object sourceId,
      Map<String, String> flat)
      throws Exception {
    return appendAudit(
        connection, user, "rollback", token, Map.of("sourceAuditId", sourceId), flat, null);
  }

  private record RateChange(String key, double value) {}

  private record RollbackOutcome(Map<String, Object> response, RateChange rateChange) {}

  private static void applyEditCharacterRollback(
      Connection connection, Map<String, String> flat) throws SQLException {
    long charId = Long.parseLong(flat.get("id"));
    long accId = Long.parseLong(flat.get("account_id"));
    int charUpdated =
        update(
            connection,
            "UPDATE game_character SET level=?,exp=?,gold=? WHERE id=? AND delete_at IS NULL",
            Long.parseLong(flat.get("level")),
            Long.parseLong(flat.get("exp")),
            Long.parseLong(flat.get("gold")),
            charId);
    check(charUpdated == 1, "character_not_found");
    int accountUpdated =
        update(
            connection,
            "UPDATE account SET cash_point=? WHERE id=?",
            Long.parseLong(flat.get("cash_point")),
            accId);
    check(accountUpdated == 1, "account_not_found");
    if (flat.containsKey("vip_step")
        && scalar(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='character_vip'")
            > 0) {
      update(
          connection,
          "UPDATE character_vip SET vip_step=? WHERE character_id=?",
          Long.parseLong(flat.get("vip_step")),
          charId);
    }
  }

  private Map<String, Object> rollbackByToken(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String token = text(args, "token", 64);
    RollbackOutcome outcome =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              var row = auditRecord(connection, token);
              long sourceAuditId = ((Number) row.get("id")).longValue();
              update(
                  connection,
                  "INSERT INTO p9_rollback_consumptions("
                      + "rollback_token,source_audit_id,rolled_back_at,rolled_back_by) "
                      + "VALUES(?,?,?,?)",
                  token,
                  sourceAuditId,
                  now(),
                  user.user());
              String act = String.valueOf(row.get("action"));
              Map<String, String> flat = parseSimpleFlatJson(String.valueOf(row.get("before_json")));
              RateChange rateChange = null;
              if ("rates".equals(act)) {
                rateChange = applyRateRollback(connection, user, flat);
              } else if ("edit_character".equals(act)) {
                applyEditCharacterRollback(connection, flat);
              } else {
                throw new IllegalArgumentException("action_not_rollbackable");
              }
              long auditId = recordRollback(connection, user, token, sourceAuditId, flat);
              return new RollbackOutcome(rollbackResponse(act, flat, auditId), rateChange);
            },
            committed -> {
              if (committed.rateChange() != null) {
                tuning.applyCommittedKey(
                    committed.rateChange().key(), committed.rateChange().value());
              }
            });
    return outcome.response();
  }

  private RateChange applyRateRollback(
      Connection connection, AdminAuth.Login user, Map<String, String> flat) throws SQLException {
    String rateKey = flat.get("key");
    double rateValue = Double.parseDouble(flat.get("value"));
    ServerTuning.validateSingleValue(rateKey, rateValue);
    Map<String, Double> current = GmDataOperations.loadConfigSnapshot(connection).snapshot();
    Map<String, Double> next = new LinkedHashMap<>(current);
    next.put(rateKey, rateValue);
    ServerTuning.validateSnapshot(next);
    update(
        connection,
        "INSERT INTO p9_server_live_config(key,value,updated_at,updated_by) "
            + "VALUES(?,?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,"
            + "updated_at=excluded.updated_at,updated_by=excluded.updated_by",
        rateKey,
        rateValue,
        now(),
        user.user());
    return new RateChange(rateKey, rateValue);
  }

}
