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
import org.jfzr.session.*;

/** This surface reads bounded projections only. No selectable SQL, secrets, or raw packet data. */
final class ConsoleData {
  private static final long BACKUPS_TTL_NANOS = 5_000_000_000L;
  private static final long PATCH_TTL_NANOS = 5_000_000_000L;
  private static final long MAX_HASH_BYTES = 16_777_216L;

  private record BackupsSnapshot(long atNanos, List<Map<String, Object>> rows) {}

  private record PatchSnapshot(String ref, long atNanos, List<Map<String, Object>> rows) {}

  private record HashedFile(String sha256, long bytes) {}

  private final Database db;
  private final SessionManager sessions;
  private final SqliteWriteBatchEngine sql, observed;
  private final LiveGmOperator gm;
  private final GmDataOperations.DeniedAuditThrottle readOnlyUnauthThrottle =
      new GmDataOperations.DeniedAuditThrottle(3, 20);
  private final GmDataOperations.DeniedAuditThrottle readOnlyAuthRbacThrottle =
      new GmDataOperations.DeniedAuditThrottle(10, 60);
  private final Semaphore verifying = new Semaphore(1);
  private final Object backupsLock = new Object();
  private volatile BackupsSnapshot backupsCache;
  private final Object patchLock = new Object();
  private volatile PatchSnapshot patchCache;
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
    appendHistory(actor, action, safeTarget, null, 0, 0L);
  }

  void recordSecurityDenial(
      String ip, String actor, AdminAuth.Role role, String actionName, int status)
      throws Exception {
    recordSecurityDenial(GmDataOperations.DenialTier.UNAUTH, ip, actor, role, actionName, status);
  }

  void recordSecurityDenial(
      GmDataOperations.DenialTier tier,
      String ip,
      String actor,
      AdminAuth.Role role,
      String actionName,
      int status)
      throws Exception {
    GmDataOperations.DenialTier effectiveTier =
        tier == null ? GmDataOperations.DenialTier.UNAUTH : tier;
    if (gm != null) {
      gm.recordSecurityDenial(effectiveTier, ip, actor, role, actionName, status);
      return;
    }
    String safeIp = GmDataOperations.sanitizeLabel(ip, 45);
    String safeActor = GmDataOperations.sanitizeActor(actor);
    String safeAction = GmDataOperations.sanitizeLabel(actionName, 40);
    if (safeAction.isEmpty()) {
      safeAction = "unknown";
    }
    String key =
        GmDataOperations.denialThrottleKey(effectiveTier, safeIp, safeActor, safeAction, status);
    GmDataOperations.DeniedAuditThrottle throttle =
        effectiveTier == GmDataOperations.DenialTier.AUTH_RBAC
            ? readOnlyAuthRbacThrottle
            : readOnlyUnauthThrottle;
    long suppressed = throttle.acquire(key, System.nanoTime());
    if (suppressed < 0L) {
      return;
    }
    String event = status == 403 ? "access_denied" : "auth_denied";
    appendHistory(safeActor, event, safeAction + ":" + status, safeIp, status, suppressed);
  }

  private synchronized void appendHistory(
      String actor, String action, String target, String ip, int status, long suppressed)
      throws Exception {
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
    if (suppressed > 0L) {
      row.put("suppressed", suppressed);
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
    }

    return payload;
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

  void invalidateBackupsCache() {
    synchronized (backupsLock) {
      backupsCache = null;
    }
  }

  private List<Map<String, Object>> scanBackups() throws Exception {
    return GmManualBackupStore.scanAllBackups(db.file());
  }

  List<?> view(String key, Map<String, String> query, AdminAuth.Role role) throws Exception {
    if (role == AdminAuth.Role.VIEWER
        && !Set.of("live", "world", "tuning", "patches", "zenith").contains(key)) {
      throw new AdminAuth.Denied(403);
    }

    return switch (key) {
      case "live" -> List.of(sample());
      case "telemetry" -> List.of(org.jfzr.runtime.p18.RuntimeTelemetry.snapshot());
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
        if (gm != null) {
          yield gm.bans("true".equalsIgnoreCase(query.getOrDefault("active", "false")));
        } else {
          yield sql.read(
              localConnection ->
                  scalar(
                              localConnection,
                              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'")
                          == 0
                      ? List.of()
                      : org.jfzr.fairplay.FairPlayBanStore.list(localConnection, false));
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
      var pass = inspectAcrossChannels(name);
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

  private org.jfzr.data.SaveGuardianService.Inspection inspectAcrossChannels(String name)
      throws Exception {
    try {
      return org.jfzr.data.SaveGuardianService.inspect(db.file(), name);
    } catch (IllegalArgumentException ex) {
      String reason = ex.getMessage();
      if ("snapshot_root".equals(reason) || "missing_chunk".equals(reason)) {
        return GmManualBackupStore.inspect(db.file(), name);
      }
      throw ex;
    }
  }

  private List<?> fairPlayView() throws Exception {
    var live = org.jfzr.fairplay.SessionObservations.list(db);
    if (!live.isEmpty()) {
      return live;
    }

    return sql.read(
        connection2 ->
            scalar(
                        connection2,
                        "SELECT COUNT(*) FROM sqlite_master "
                            + "WHERE type='table' AND name='p9_fairplay_evidence'")
                    == 0
                ? List.of()
                : rows(
                    connection2,
                    "SELECT id,at,owner,category,score,verdict,detail,digest FROM p9_fairplay_evidence "
                        + "ORDER BY id DESC LIMIT 100"));
  }

  private static HashedFile hashBoundedRegularFile(Path file, long maxBytes) throws Exception {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("file_unavailable");
    }
    Path realBefore = file.toRealPath();
    if (!realBefore.equals(file)) {
      throw new IllegalArgumentException("file_unavailable");
    }
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[8192];
    long totalBytes = 0L;
    try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      if (!file.toRealPath().equals(realBefore)) {
        throw new IllegalArgumentException("file_unavailable");
      }
      int read;
      while ((read = in.read(buffer)) != -1) {
        totalBytes += read;
        if (totalBytes > maxBytes) {
          throw new IllegalArgumentException("file_too_large");
        }
        digest.update(buffer, 0, read);
      }
    }
    return new HashedFile(HexFormat.of().formatHex(digest.digest()), totalBytes);
  }

  private Path resolveNoSymlinkPath(Path rawFile) throws java.io.IOException {
    for (Path segment : rawFile) {
      if ("..".equals(segment.toString())) {
        throw new IllegalArgumentException("file_unavailable");
      }
    }
    Path normalized = rawFile.toAbsolutePath().normalize();
    Path walkBase = resolveWalkBase(normalized);
    Path realBase = walkBase.toRealPath();
    Path relative = normalized.startsWith(realBase)
        ? realBase.relativize(normalized)
        : walkBase.relativize(normalized);
    if (relative.getNameCount() == 0) {
      throw new IllegalArgumentException("file_unavailable");
    }
    Path current = realBase;
    for (Path segment : relative) {
      current = current.resolve(segment);
      if (Files.isSymbolicLink(current) || !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("file_unavailable");
      }
    }
    if (!current.toRealPath().equals(current)) {
      throw new IllegalArgumentException("file_unavailable");
    }
    return current;
  }

  private Path resolveWalkBase(Path normalized) {
    List<Path> candidates = new ArrayList<>(3);
    if (db != null && db.file() != null && db.file().toAbsolutePath().normalize().getParent() != null) {
      candidates.add(db.file().toAbsolutePath().normalize().getParent());
    }
    candidates.add(Path.of("").toAbsolutePath().normalize());
    String tmpProp = System.getProperty("java.io.tmpdir", "");
    if (!tmpProp.isBlank()) {
      candidates.add(Path.of(tmpProp).toAbsolutePath().normalize());
    }
    Path best = null;
    for (Path candidate : candidates) {
      if (candidate.getNameCount() == 0 || !Files.isDirectory(candidate)) {
        continue;
      }
      if (!matchesPrefix(normalized, candidate)) {
        continue;
      }
      if (best == null || candidate.getNameCount() < best.getNameCount()) {
        best = candidate;
      }
    }
    if (best != null) {
      return best;
    }
    Path root = normalized.getRoot();
    check(root != null, "file_unavailable");
    return root;
  }

  private static boolean matchesPrefix(Path target, Path base) {
    if (target.startsWith(base)) {
      return true;
    }
    try {
      return target.startsWith(base.toRealPath());
    } catch (java.io.IOException ignored) {
      return false;
    }
  }

  private List<?> patchSummary() throws Exception {
    String ref = System.getProperty("jfzr.p9.patchManifest", "");
    if (ref.isEmpty()) {
      patchCache = null;
      return List.of();
    }
    long now = System.nanoTime();
    PatchSnapshot cached = patchCache;
    if (cached != null && cached.ref().equals(ref) && now - cached.atNanos() < PATCH_TTL_NANOS) {
      return cached.rows();
    }
    synchronized (patchLock) {
      now = System.nanoTime();
      cached = patchCache;
      if (cached != null && cached.ref().equals(ref) && now - cached.atNanos() < PATCH_TTL_NANOS) {
        return cached.rows();
      }
      Path file = parsePatchPath(ref);
      HashedFile hashed = hashPatchManifest(file);
      Path fileName = file.getFileName();
      check(fileName != null, "manifest_unavailable");
      List<Map<String, Object>> rows =
          List.of(
              Map.of(
                  "manifest",
                  fileName.toString(),
                  "bytes",
                  hashed.bytes(),
                  "sha256",
                  hashed.sha256()));
      patchCache = new PatchSnapshot(ref, System.nanoTime(), rows);
      return rows;
    }
  }

  private Path parsePatchPath(String ref) {
    try {
      return Path.of(ref);
    } catch (InvalidPathException invalid) {
      patchCache = null;
      throw new IllegalArgumentException("manifest_unavailable", invalid);
    }
  }

  private HashedFile hashPatchManifest(Path file) throws Exception {
    try {
      Path verified = resolveNoSymlinkPath(file);
      return hashBoundedRegularFile(verified, MAX_HASH_BYTES);
    } catch (java.io.IOException unavailable) {
      patchCache = null;
      throw new IllegalArgumentException("manifest_unavailable", unavailable);
    } catch (IllegalArgumentException invalid) {
      patchCache = null;
      throw invalid;
    }
  }
}
