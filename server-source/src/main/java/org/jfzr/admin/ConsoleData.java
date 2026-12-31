// 【模块职责】汇总控制台在线会话、快照和存档视图。
// 【上游入口与下游输出】管理查询入口调用各视图，从会话或隔离数据库读出展示数据。
// 【线程模型与不变量】管理查询线程生成快照，不把展示结果写回运行状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】增加视图后验证新建库的正常查询及控制台显示。
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.session.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** This surface reads bounded projections only. No selectable SQL, secrets, or raw packet data. */
final class ConsoleData {
  private static final Logger log = LoggerFactory.getLogger(ConsoleData.class);
  private static final long BACKUPS_TTL_NANOS = 5_000_000_000L;
  private static final long INTEGRITY_TTL_NANOS = 30_000_000_000L;

  private record BackupsSnapshot(long atNanos, List<Map<String, Object>> rows) {}

  private record IntegritySnapshot(long atNanos, boolean evidenceChainOk, boolean auditChainOk) {}

  private final Database db;
  private final SessionManager sessions;
  private final SqliteWriteBatchEngine sql, observed;
  private final LiveGmOperator gm;
  private final GmDataOperations.DeniedAuditThrottle readOnlyDeniedThrottle =
      new GmDataOperations.DeniedAuditThrottle();
  private final Semaphore verifying = new Semaphore(1);
  private final Object backupsLock = new Object();
  private volatile BackupsSnapshot backupsCache;
  private final Object integrityLock = new Object();
  private volatile IntegritySnapshot integrityCache;
  private final Deque<Map<String, Object>> history = new ArrayDeque<>();
  private final Map<Session, long[]> prior = new IdentityHashMap<>();
  private long sequence, lastTime;
  private String previous = "0".repeat(64);
  private Map<String, Object> metrics = Map.of();

  ConsoleData(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine sql,
      SqliteWriteBatchEngine gameplay,
      LiveGmOperator gm) {
    this.observed = gameplay == null ? sql : gameplay;
    this.db = db;
    this.sessions = sessions;
    this.sql = sql;
    this.gm = gm;
  }

  void record(String actor, AdminAuth.Role role, String action) throws Exception {
    String target = action.startsWith("view:") ? action.substring(5) : "console";
    record(actor, role, action, target);
  }

  void record(String actor, AdminAuth.Role role, String action, String target) throws Exception {
    String safeTarget = target == null ? "console" : target;
    if (gm != null) {
      if (action.startsWith("gm:")) {
        return;
      }
      gm.recordConsoleEvent(actor, role, action, safeTarget);
      return;
    }
    appendHistory(actor, action, safeTarget, null, 0);
  }

  void recordSecurityDenial(
      String ip, String actor, AdminAuth.Role role, String actionName, int status)
      throws Exception {
    recordSecurityDenial(ip, actor, role, actionName, status, false);
  }

  void recordSecurityDenial(
      String ip,
      String actor,
      AdminAuth.Role role,
      String actionName,
      int status,
      boolean authenticated)
      throws Exception {
    if (gm != null) {
      gm.recordSecurityDenial(ip, actor, role, actionName, status, authenticated);
      return;
    }
    String safeIp = GmDataOperations.sanitizeLabel(ip, 45);
    String safeActor = GmDataOperations.sanitizeActor(actor);
    String safeAction = GmDataOperations.sanitizeLabel(actionName, 40);
    if (safeAction.isEmpty()) {
      safeAction = "unknown";
    }
    String key = safeIp + ":" + safeActor + ":" + safeAction + ":" + status;
    if (readOnlyDeniedThrottle.acquire(key, System.nanoTime(), authenticated) < 0L) {
      return;
    }
    String event = status == 403 ? "access_denied" : "auth_denied";
    appendHistory(safeActor, event, safeAction + ":" + status, safeIp, status);
  }

  private synchronized void appendHistory(
      String actor, String action, String target, String ip, int status) throws Exception {
    var row = new LinkedHashMap<String, Object>();
    row.put("id", ++sequence);
    row.put("time", now());
    row.put("actor", actor);
    row.put("event", action);
    row.put("target", target);
    if (ip != null) {
      row.put("ip", ip);
    }
    if (status > 0) {
      row.put("status", status);
    }
    row.put("previous", previous);
    previous = sha(json(row));
    row.put("digest", previous);
    if (history.size() == 500) {
      history.removeLast();
    }
    history.addFirst(row);
  }

  private static long rss() {
    Path proc = Path.of("/proc/self/status");
    if (Files.isReadable(proc)) {
      try (var lines = Files.lines(proc)) {
        return lines
            .filter(rssKey -> rssKey.startsWith("VmRSS:"))
            .mapToLong(inputRssKey -> Long.parseLong(inputRssKey.split("\\s+")[1]) / 1024)
            .findFirst()
            .orElse(-1);
      } catch (Exception ex) {
        return -1;
      }
    }
    // Windows fallback: report JVM committed heap + non-heap footprint in MiB
    var mem = ManagementFactory.getMemoryMXBean();
    long committed =
        Math.max(0, mem.getHeapMemoryUsage().getCommitted())
            + Math.max(0, mem.getNonHeapMemoryUsage().getCommitted());
    return committed >> 20;
  }

  synchronized Map<String, Object> sample() {
    long at = System.nanoTime();
    if (lastTime > 0 && at - lastTime < 800_000_000) {
      return metrics;
    }

    double seconds = Math.max(.1, (at - lastTime) * 1e-9);
    long rx = 0, tx = 0, frames = 0;
    var online = sessions.byStage(Stage.GAME);
    prior.keySet().retainAll(online);
    for (var clientSession : online) {
      long[] values = {
        clientSession.receivedBytes(), clientSession.sentBytes(), clientSession.receivedFrames()
      };
      var old = prior.put(clientSession, values);
      if (old != null) {
        rx += values[0] - old[0];
        tx += values[1] - old[1];
        frames += values[2] - old[2];
      }
    }
    Runtime rt = Runtime.getRuntime();
    var orderedLookup = new LinkedHashMap<String, Object>();
    orderedLookup.put(
        "online",
        online.stream().filter(inputClientSession -> inputClientSession.characterId() > 0).count());
    orderedLookup.put("connections", sessions.size());
    orderedLookup.put("heapMiB", (rt.totalMemory() - rt.freeMemory()) >> 20);
    orderedLookup.put("rssMiB", rss());
    orderedLookup.put("queue", observed.queued());
    orderedLookup.put("commits", observed.commits());
    orderedLookup.put("errors", observed.errors());
    orderedLookup.put("queueScope", observed == sql ? "console" : "p9-gameplay");
    orderedLookup.put("rxPerSec", Math.round(rx / seconds));
    orderedLookup.put("txPerSec", Math.round(tx / seconds));
    orderedLookup.put("framesPerSec", Math.round(frames / seconds));
    orderedLookup.put("uptime", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
    lastTime = at;
    metrics = orderedLookup;
    return orderedLookup;
  }

  Map<String, Object> event(AdminAuth.Role role) {
    var payload = new LinkedHashMap<>(sample());
    if (role != AdminAuth.Role.VIEWER) {
      payload.put("signalRevision", org.jfzr.fairplay.SessionObservations.revision(db));
      if (gm != null) {
        payload.put("evidenceChainOk", gm.lastEvidenceChainOk());
        payload.put("auditChainOk", gm.lastAuditChainOk());
      } else {
        IntegritySnapshot snap = readOnlyIntegrity();
        payload.put("evidenceChainOk", snap.evidenceChainOk());
        payload.put("auditChainOk", snap.auditChainOk());
      }
    }

    return payload;
  }

  private IntegritySnapshot readOnlyIntegrity() {
    long now = System.nanoTime();
    IntegritySnapshot cached = integrityCache;
    if (cached != null && now - cached.atNanos() < INTEGRITY_TTL_NANOS) {
      return cached;
    }
    synchronized (integrityLock) {
      now = System.nanoTime();
      cached = integrityCache;
      if (cached != null && now - cached.atNanos() < INTEGRITY_TTL_NANOS) {
        return cached;
      }
      IntegritySnapshot fresh;
      try {
        fresh =
            sql.read(
                conn ->
                    new IntegritySnapshot(
                        System.nanoTime(),
                        FairPlayEnforcementEngine.verifyJournal(conn),
                        LiveGmOperator.verifyAuditChain(conn)));
      } catch (Exception err) {
        log.error("[Console] read-only integrity check failed", err);
        fresh = new IntegritySnapshot(System.nanoTime(), false, false);
      }
      integrityCache = fresh;
      return fresh;
    }
  }

  private List<Map<String, Object>> online(boolean world) throws Exception {
    var out = new ArrayList<Map<String, Object>>();
    for (var clientSession : sessions.byStage(Stage.GAME)) {
      if (clientSession.characterId() <= 0 || out.size() >= 200) {
        continue;
      }

      var orderedLookup = new LinkedHashMap<String, Object>();
      orderedLookup.put("id", clientSession.characterId());
      orderedLookup.put("stage", Objects.toString(clientSession.currentStage(), "village"));
      if (world) {
        orderedLookup.put("frames", clientSession.receivedFrames());
      } else {
        orderedLookup.put("account_id", clientSession.accountId());
        var details =
            sql.read(
                connection ->
                    rows(
                        connection,
                        "SELECT name,class_id,level FROM game_character WHERE id=?",
                        clientSession.characterId()));
        if (!details.isEmpty()) {
          orderedLookup.putAll(details.getFirst());
        }

        orderedLookup.put("rx", clientSession.receivedBytes());
        orderedLookup.put("tx", clientSession.sentBytes());
      }
      out.add(orderedLookup);
    }
    return out;
  }

  private List<Map<String, Object>> backups() throws Exception {
    long now = System.nanoTime();
    var cached = backupsCache;
    if (cached != null && now - cached.atNanos() < BACKUPS_TTL_NANOS) {
      return cached.rows();
    }
    synchronized (backupsLock) {
      now = System.nanoTime();
      cached = backupsCache;
      if (cached != null && now - cached.atNanos() < BACKUPS_TTL_NANOS) {
        return cached.rows();
      }
      var rows = List.copyOf(scanBackups());
      backupsCache = new BackupsSnapshot(System.nanoTime(), rows);
      return rows;
    }
  }

  private List<Map<String, Object>> scanBackups() throws Exception {
    var dir = db.file().resolveSibling(db.file().getFileName() + ".guard");
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      return List.of();
    }

    List<Path> candidates;
    try (var files = Files.list(dir)) {
      candidates =
          files
              .filter(inputPath -> inputPath.toString().endsWith(".idx"))
              .sorted(Comparator.reverseOrder())
              .limit(256)
              .toList();
    } catch (NoSuchFileException ignored) {
      return List.of();
    }

    var out = new ArrayList<Map<String, Object>>();
    for (var path : candidates) {
      if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }

      var name = path.getFileName().toString();
      if (!name.matches("\\d{16}-[0-9a-f]{64}\\.idx")) {
        continue;
      }

      byte[] bytes;
      try {
        if (Files.size(path) > 16_777_216) {
          continue;
        }
        bytes = Files.readAllBytes(path);
      } catch (NoSuchFileException ignored) {
        continue;
      }
      if (bytes.length > 16_777_216) {
        continue;
      }

      String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      out.add(
          Map.of(
              "manifest",
              name,
              "indexVerified",
              name.endsWith(hash + ".idx"),
              "size",
              (long) bytes.length));
    }
    return out;
  }

  List<?> view(String key, Map<String, String> query, AdminAuth.Role role) throws Exception {
    if (role == AdminAuth.Role.VIEWER
        && !Set.of("live", "world", "tuning", "patches", "zenith").contains(key)) {
      throw new AdminAuth.Denied(403);
    }

    return switch (key) {
      case "live" -> List.of(sample());
      case "telemetry" -> {
        org.jfzr.runtime.p18.RuntimeTelemetry.startIfRequested();
        yield List.of(org.jfzr.runtime.p18.RuntimeTelemetry.snapshot());
      }
      case "world", "players" -> online(key.equals("world"));
      case "characters" -> findCharacters(query);
      case "inventory" -> inventoryView(query);
      case "tuning" ->
          ServerTuning.DEFAULT.keySet().stream()
              .sorted()
              .map(viewKey -> Map.of("key", viewKey, "default", ServerTuning.factor(db, viewKey)))
              .toList();
      case "audit" -> auditView(role);
      case "bans" -> {
        boolean activeOnly = "true".equalsIgnoreCase(query.getOrDefault("active", "false"));
        if (gm != null) {
          yield gm.bans(activeOnly);
        } else {
          yield sql.read(
              localConnection ->
                  scalar(
                              localConnection,
                              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'")
                          == 0
                      ? List.of()
                      : org.jfzr.fairplay.FairPlayBanStore.list(localConnection, activeOnly));
        }
      }
      case "catalog" -> gm != null ? gm.searchCatalog(query.getOrDefault("q", "")) : List.of();
      case "mail" -> {
        if (gm != null) {
          yield gm.recentMail(
              query.containsKey("owner") ? number(query, "owner", 0, Integer.MAX_VALUE) : 0);
        } else {
          yield List.of();
        }
      }
      case "backups" -> backups();
      case "inspect" -> inspectSnapshot(query, role);
      case "fairplay" -> fairPlayView();
      case "patches" -> patchSummary();
      case "zenith" -> org.jfzr.feature.zenith.ZenithPillarHub.activeStatusRows();
      default -> throw new AdminAuth.Denied(404);
    };
  }

  private List<Map<String, Object>> auditView(AdminAuth.Role role) throws Exception {
    if (gm == null) {
      synchronized (this) {
        return List.copyOf(history);
      }
    }
    List<Map<String, Object>> auditRows = gm.recentAudit();
    if (role == AdminAuth.Role.SUPER_ADMIN) {
      return auditRows;
    }
    List<Map<String, Object>> redacted = new ArrayList<>(auditRows.size());
    for (Map<String, Object> row : auditRows) {
      var copy = new LinkedHashMap<>(row);
      if (copy.containsKey("rollback_token")) {
        copy.put("rollback_token", "");
      }
      redacted.add(copy);
    }
    return redacted;
  }

  private List<?> findCharacters(Map<String, String> query) throws Exception {
    String search = query.getOrDefault("q", "").strip();
    check(search.length() <= 60, "search_too_long");
    return sql.read(
        connection ->
            rows(
                connection,
                "SELECT id,name,class_id,level,exp,gold FROM game_character "
                    + "WHERE delete_at IS NULL AND (instr(name,?)>0 OR CAST(id AS TEXT)=?) "
                    + "ORDER BY id LIMIT 100",
                search,
                search));
  }

  private List<?> inventoryView(Map<String, String> query) throws Exception {
    long id = number(query, "id", 1, Integer.MAX_VALUE);
    return sql.read(
        inputConnection ->
            rows(
                inputConnection,
                "SELECT id,slot_index,item_id,stack_count,equipped,enhance_level "
                    + "FROM character_inventory WHERE character_id=? "
                    + "ORDER BY equipped DESC,slot_index LIMIT 256",
                id));
  }

  private List<?> inspectSnapshot(Map<String, String> query, AdminAuth.Role role) throws Exception {
    if (role != AdminAuth.Role.SUPER_ADMIN) {
      throw new AdminAuth.Denied(403);
    }

    if (!verifying.tryAcquire()) {
      throw new AdminAuth.Denied(429);
    }

    try {
      String name = text(query, "manifest", 96);
      var pass = org.jfzr.data.SaveGuardianService.inspect(db.file(), name);
      return List.of(
          Map.of(
              "sha256",
              pass.sha256(),
              "blocks",
              pass.blocks(),
              "bytes",
              pass.bytes(),
              "payloadVerified",
              true));
    } catch (java.io.IOException changed) {
      throw new IllegalArgumentException("snapshot_unavailable");
    } finally {
      verifying.release();
    }
  }

  private List<?> fairPlayView() throws Exception {
    var live = org.jfzr.fairplay.SessionObservations.list(db);
    if (!live.isEmpty()) {
      return live;
    }

    return sql.read(
        connection2 -> {
          if (scalar(
                  connection2,
                  "SELECT COUNT(*) FROM sqlite_master "
                      + "WHERE type='table' AND name='p9_fairplay_evidence'")
              == 0) {
            return List.of();
          }
          Set<String> cols = new HashSet<>();
          for (var col : rows(connection2, "PRAGMA table_info(p9_fairplay_evidence)")) {
            Object name = col.get("name");
            if (name != null) {
              cols.add(String.valueOf(name).toLowerCase(Locale.ROOT));
            }
          }
          boolean hasV2 =
              cols.contains("account") && cols.contains("ip") && cols.contains("ban_id");
          String query =
              hasV2
                  ? "SELECT id,at,owner,account,ip,ban_id,category,score,verdict,detail,digest "
                      + "FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 100"
                  : "SELECT id,at,owner,category,score,verdict,detail,digest "
                      + "FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 100";
          return rows(connection2, query);
        });
  }

  private List<?> patchSummary() throws Exception {
    String ref = System.getProperty("jfzr.p9.patchManifest", "");
    if (ref.isEmpty()) {
      return List.of();
    }

    var file = Path.of(ref);
    check(
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 16_777_216,
        "manifest_unavailable");
    var hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
    return List.of(
        Map.of(
            "manifest",
            file.getFileName().toString(),
            "bytes",
            Files.size(file),
            "sha256",
            HexFormat.of().formatHex(hash)));
  }
}
