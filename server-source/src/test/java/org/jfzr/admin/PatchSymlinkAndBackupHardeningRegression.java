// 【模块职责】回归验证补丁清单祖先符号链接阻断、备份扫描并发删除容错、轮转异常解耦与 keep 审计限幅对齐。
// 【上游入口与下游输出】通过独立临时 SQLite、本地 AdminControlPlane 与 GmManualBackupStore 核验 HTTP 与磁盘审计契约。
// 【线程模型与不变量】并发扫描用例在隔离临时目录执行，所有系统属性与临时文件在 finally 中恢复和清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ConsoleData、GmManualBackupStore 或 GmDataOperations 后编译运行本类。
package org.jfzr.admin;

import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.session.SessionManager;

public final class PatchSymlinkAndBackupHardeningRegression {
  private static final String ADMIN_PASS = "Adm1n-Harden#2026!Ok";
  private static final String VIEWER_PASS = "View-Harden#2026!Ok";
  private static final long OVERSIZED_BYTES = 16_777_217L;
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private static int assertions;

  private record SessionCreds(String cookie, String csrf) {}

  private PatchSymlinkAndBackupHardeningRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-harden-reg-");
    Path dbFile = dir.resolve("harden.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, testSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        SessionCreds admin = login(base, "admin", ADMIN_PASS);
        SessionCreds viewer = login(base, "viewer", VIEWER_PASS);

        verifyAncestorSymlinkRejected(dir, base, viewer);
        verifyConcurrentScanSkipsVanishedEntries(dbFile, base, admin);
        verifyRotationFailureDoesNotMarkBackupFailed(db, dbFile, base, admin);
        verifyKeepAuditClamping(db, base, admin);
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("PATCH_SYMLINK_AND_BACKUP_HARDENING_PASS assertions=" + assertions);
  }

  private static void verifyAncestorSymlinkRejected(Path dir, String base, SessionCreds viewer)
      throws Exception {
    String prior = System.getProperty("jfzr.p9.patchManifest");
    try {
      Path outsideDir = Files.createDirectories(dir.resolve("outside-secret"));
      Path secretFile = outsideDir.resolve("patch.json");
      byte[] secretBytes = "{\"secret\":\"ancestor-escape\"}".getBytes(StandardCharsets.UTF_8);
      Files.write(secretFile, secretBytes);
      String secretHash = sha256Hex(secretBytes);

      Path symParent = Files.createSymbolicLink(dir.resolve("sym-ancestor"), outsideDir);
      System.setProperty("jfzr.p9.patchManifest", symParent.resolve("patch.json").toString());
      var res1 = get(base + "/api/view?view=patches", viewer);
      check(res1.statusCode() == 400, "direct ancestor symlink returns 400 got=" + res1.statusCode());
      check(!res1.body().contains(secretHash), "direct ancestor symlink leaks no hash");

      Path nestedHost = Files.createDirectories(dir.resolve("nested-host"));
      Path deepSym = Files.createSymbolicLink(nestedHost.resolve("deep-sym"), outsideDir);
      System.setProperty("jfzr.p9.patchManifest", deepSym.resolve("patch.json").toString());
      var res2 = get(base + "/api/view?view=patches", viewer);
      check(res2.statusCode() == 400, "deep ancestor symlink returns 400 got=" + res2.statusCode());
      check(!res2.body().contains(secretHash), "deep ancestor symlink leaks no hash");

      Path validDir = Files.createDirectories(dir.resolve("legit/v1"));
      Path validFile = validDir.resolve("release.txt");
      byte[] validBytes = "legit-nested-manifest".getBytes(StandardCharsets.UTF_8);
      Files.write(validFile, validBytes);
      String validHash = sha256Hex(validBytes);
      System.setProperty("jfzr.p9.patchManifest", validFile.toString());
      var okRes = get(base + "/api/view?view=patches", viewer);
      check(okRes.statusCode() == 200, "legitimate nested manifest returns 200 got=" + okRes.statusCode());
      check(okRes.body().contains("\"sha256\":\"" + validHash + "\""), "legit sha256 matches");
      check(okRes.body().contains("\"bytes\":" + validBytes.length), "legit bytes matches");

      System.setProperty(
          "jfzr.p9.patchManifest", validDir.resolve("../v1/release.txt").toString());
      var dotDotRes = get(base + "/api/view?view=patches", viewer);
      check(dotDotRes.statusCode() == 400, "parent traversal .. segment returns 400");
    } finally {
      restoreProperty("jfzr.p9.patchManifest", prior);
    }
  }

  private static void verifyConcurrentScanSkipsVanishedEntries(
      Path dbFile, String base, SessionCreds admin) throws Exception {
    Path guardDir = GmManualBackupStore.guardianDir(dbFile);
    Files.createDirectories(guardDir);

    byte[] validPayload = ("b".repeat(64)).getBytes(StandardCharsets.US_ASCII);
    String validHash = sha256Hex(validPayload);
    String validName = "0000000000000001-" + validHash + ".idx";
    Files.write(guardDir.resolve(validName), validPayload);

    Path symTarget = guardDir.resolve("sym-target.txt");
    Files.writeString(symTarget, "a".repeat(64), StandardCharsets.US_ASCII);
    String symName = "0000000000000002-" + "c".repeat(64) + ".idx";
    Files.createSymbolicLink(guardDir.resolve(symName), symTarget);

    String bigName = "0000000000000003-" + "d".repeat(64) + ".idx";
    createSparseFile(guardDir.resolve(bigName), OVERSIZED_BYTES);

    AtomicBoolean stop = new AtomicBoolean(false);
    CountDownLatch started = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> churner =
          pool.submit(
              () -> {
                started.countDown();
                for (int i = 10; i < 400 && !stop.get(); i++) {
                  String name = String.format(Locale.ROOT, "%016d-%s.idx", i, validHash);
                  Path transientIdx = guardDir.resolve(name);
                  try {
                    Files.write(transientIdx, validPayload);
                    Files.deleteIfExists(transientIdx);
                  } catch (Exception ignored) {
                    // Best-effort churn during concurrent scan test.
                  }
                }
              });
      started.await();
      for (int i = 0; i < 60; i++) {
        var rows = GmManualBackupStore.scanAllBackups(dbFile);
        check(
            rows.stream().anyMatch(r -> validName.equals(r.get("manifest"))),
            "scanAllBackups retains valid manifest under concurrent deletion");
        check(
            rows.stream().noneMatch(r -> symName.equals(r.get("manifest"))),
            "scanAllBackups skips symlink .idx");
        check(
            rows.stream().noneMatch(r -> bigName.equals(r.get("manifest"))),
            "scanAllBackups skips oversized .idx");
      }
      stop.set(true);
      churner.get();
    } finally {
      pool.shutdownNow();
    }

    var httpRes = get(base + "/api/view?view=backups", admin);
    check(httpRes.statusCode() == 200, "view=backups returns 200 after churn");
    check(httpRes.body().contains(validName), "view=backups includes valid manifest");
  }

  private static void verifyRotationFailureDoesNotMarkBackupFailed(
      Database db, Path dbFile, String base, SessionCreds admin) throws Exception {
    String priorKeep = System.getProperty("jfzr.p9.keep");
    System.setProperty("jfzr.p9.keep", "2");
    try (var heldGuardian = new SaveGuardianService(dbFile, 2)) {
      var r1 = post(base + "/api/gm", admin, form("action", "backup"));
      var r2 = post(base + "/api/gm", admin, form("action", "backup"));
      check(r1.statusCode() == 200 && r2.statusCode() == 200, "initial manual backups succeed");

      String secondManifest = extractJsonString(r2.body(), "manifest");
      check(secondManifest != null && secondManifest.endsWith(".idx"), "second manifest returned");
      Path manualDir = GmManualBackupStore.manualDir(dbFile);
      Files.writeString(manualDir.resolve(secondManifest), "corrupted-index-body", StandardCharsets.US_ASCII);

      var r3 = post(base + "/api/gm", admin, form("action", "backup"));
      check(
          r3.statusCode() == 200 && r3.body().contains("\"ok\":true"),
          "3rd backup succeeds even when rotate fails on corrupted older manifest got=" + r3.statusCode());
      String thirdManifest = extractJsonString(r3.body(), "manifest");
      check(thirdManifest != null && Files.isRegularFile(manualDir.resolve(thirdManifest)), "3rd manifest exists");
      var inspection = GmManualBackupStore.inspect(dbFile, thirdManifest);
      check(inspection.blocks() > 0 && inspection.bytes() > 0, "3rd manifest verifies cleanly");

      try (var conn = db.open()) {
        long failedCount =
            AdminSupport.scalar(
                conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='backup_failed'");
        check(failedCount == 0, "no backup_failed audit row written for published backup");
        long okCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='backup' AND target=?",
                thirdManifest);
        check(okCount == 1, "backup audit row recorded for 3rd published manifest");
        check(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after rotation warning");
      }
    } finally {
      restoreProperty("jfzr.p9.keep", priorKeep);
    }
  }

  private static void verifyKeepAuditClamping(Database db, String base, SessionCreds admin)
      throws Exception {
    String priorKeep = System.getProperty("jfzr.p9.keep");
    try {
      Map<String, Integer> cases = Map.of("1", 2, "-5", 2, "999", 64, "12", 12);
      for (var entry : cases.entrySet()) {
        System.setProperty("jfzr.p9.keep", entry.getKey());
        var res = post(base + "/api/gm", admin, form("action", "backup"));
        check(
            res.statusCode() == 200 && res.body().contains("\"ok\":true"),
            "backup with jfzr.p9.keep=" + entry.getKey() + " returns 200");
        try (var conn = db.open()) {
          var latest =
              AdminSupport.rows(
                  conn,
                  "SELECT after_json FROM p9_admin_audit_log "
                      + "WHERE action='backup_requested' ORDER BY id DESC LIMIT 1");
          check(!latest.isEmpty(), "backup_requested audit row present");
          String json = String.valueOf(latest.getFirst().get("after_json"));
          check(
              json.contains("\"keep\":" + entry.getValue()),
              "audited keep for raw=" + entry.getKey() + " expected=" + entry.getValue() + " got=" + json);
        }
      }
    } finally {
      restoreProperty("jfzr.p9.keep", priorKeep);
    }
  }

  private static Map<String, char[]> testSecrets() {
    return Map.of(
        "admin", ADMIN_PASS.toCharArray(),
        "viewer", VIEWER_PASS.toCharArray());
  }

  private static SessionCreds login(String base, String user, String pass) throws Exception {
    var res = post(base + "/api/login", null, form("user", user, "password", pass));
    check(res.statusCode() == 200, "login " + user + " expected 200 got=" + res.statusCode());
    String cookie = res.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    String csrf = extractJsonString(res.body(), "csrf");
    check(csrf != null && csrf.length() >= 16, "login issued csrf");
    return new SessionCreds(cookie, csrf);
  }

  private static HttpResponse<String> get(String url, SessionCreds creds) throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(6)).GET();
    if (creds != null) {
      builder.header("Cookie", creds.cookie());
    }
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(String url, SessionCreds creds, String body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(6))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (creds != null) {
      builder.header("Cookie", creds.cookie());
      builder.header("X-P9-CSRF", creds.csrf());
    }
    return CLIENT.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String form(String... kv) {
    var sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  private static String extractJsonString(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static String sha256Hex(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static void createSparseFile(Path path, long size) throws Exception {
    try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw")) {
      raf.setLength(size);
    }
  }

  private static void restoreProperty(String key, String prior) {
    if (prior == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prior);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // Cleanup best effort.
                }
              });
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
