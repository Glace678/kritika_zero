// 【模块职责】验证控制台审计回滚令牌角色隔离、只读遥测无副作用与有界安全文件读取缓存。
// 【上游入口与下游输出】通过独立临时 SQLite 与本地 AdminControlPlane 验证 HTTP API 契约与子进程遥测状态。
// 【线程模型与不变量】所有测试文件位于临时目录并在 finally 中清理，不依赖或污染线上数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ConsoleData 或 GmDataOperations 后编译并运行本回归测试。
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.runtime.p18.RuntimeTelemetry;
import org.jfzr.session.SessionManager;

/** 对抗回归测试：验证角色级审计脱敏、GET 遥测无副作用、补丁 TTL 缓存及 NOFOLLOW_LINKS 有界读取。 */
public final class ConsoleDataSecurityRegression {
  private static final String ADMIN_PASS = "Adm1n-SecReg#2026!Ok";
  private static final String OPERATOR_PASS = "Oper-SecReg#2026!Ok";
  private static final String VIEWER_PASS = "View-SecReg#2026!Ok";
  private static final long OVERSIZED_BYTES = 16_777_217L;
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private static int assertions;

  private record SessionCreds(String cookie, String csrf) {}

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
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

  private static SessionCreds login(String base, String user, String pass) throws Exception {
    var res = post(base + "/api/login", null, form("user", user, "password", pass));
    check(res.statusCode() == 200, "login " + user + " expected 200 got " + res.statusCode());
    String rawCookie = res.headers().firstValue("Set-Cookie").orElseThrow();
    String cookie = rawCookie.split(";")[0];
    String csrf = extractJsonString(res.body(), "csrf");
    check(csrf != null && csrf.length() >= 16, "login " + user + " issued csrf");
    return new SessionCreds(cookie, csrf);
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

  private static Map<String, char[]> testSecrets() {
    return Map.of(
        "admin", ADMIN_PASS.toCharArray(),
        "operator", OPERATOR_PASS.toCharArray(),
        "viewer", VIEWER_PASS.toCharArray());
  }

  private static void seedFixture(Database db) throws Exception {
    try (var connection = db.open()) {
      AdminSupport.update(
          connection, "INSERT INTO account(id,login,cash_point) VALUES(1,'player1',500)");
      AdminSupport.update(
          connection,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(10,1,0,'HeroA',30,1,1200,5000)");
      AdminSupport.update(
          connection, "INSERT INTO character_vip(character_id,vip_step) VALUES(10,2)");
      AdminSupport.update(
          connection,
          "CREATE TABLE IF NOT EXISTS gameplay_setting("
              + "key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      AdminSupport.update(
          connection,
          "INSERT OR REPLACE INTO gameplay_setting(key,value,source) "
              + "VALUES('progression.max_level','70','test')");
      AdminSupport.update(
          connection,
          "CREATE TABLE IF NOT EXISTS character_exp_curve("
              + "level INTEGER PRIMARY KEY,required_exp INTEGER NOT NULL CHECK(required_exp>0),source TEXT NOT NULL)");
      for (int lv = 1; lv <= 70; lv++) {
        AdminSupport.update(
            connection,
            "INSERT OR REPLACE INTO character_exp_curve(level,required_exp,source) VALUES(?,?,?)",
            lv,
            lv * 100L,
            "test");
      }
    }
  }

  private static void verifyRollbackTokenRoleIsolation(
      Database db, String base, SessionCreds admin, SessionCreds operator) throws Exception {
    var editRes =
        post(
            base + "/api/gm",
            admin,
            form(
                "action",
                "edit_character",
                "id",
                "10",
                "level",
                "50",
                "gold",
                "88888",
                "cash_point",
                "9000",
                "vip_step",
                "5"));
    check(editRes.statusCode() == 200 && editRes.body().contains("\"ok\":true"), "edit_character ok");
    String realToken = extractJsonString(editRes.body(), "rollbackToken");
    check(realToken != null && !realToken.isBlank(), "edit_character returned rollback token");

    var opAudit = get(base + "/api/view?view=audit", operator);
    check(opAudit.statusCode() == 200, "GM_OPERATOR view=audit returns 200");
    check(opAudit.body().contains("\"event\":\"edit_character\""), "GM_OPERATOR sees audit row");
    check(
        !opAudit.body().contains(realToken),
        "GM_OPERATOR view=audit must not leak real rollback_token");
    check(
        opAudit.body().contains("\"rollback_token\":\"\""),
        "GM_OPERATOR view=audit preserves redacted empty rollback_token field");

    var adminAudit = get(base + "/api/view?view=audit", admin);
    check(adminAudit.statusCode() == 200, "SUPER_ADMIN view=audit returns 200");
    check(
        adminAudit.body().contains("\"rollback_token\":\"" + realToken + "\""),
        "SUPER_ADMIN view=audit retains real rollback_token");

    var rbRes = post(base + "/api/gm", admin, form("action", "rollback", "token", realToken));
    check(rbRes.statusCode() == 200 && rbRes.body().contains("\"ok\":true"), "rollback succeeds");
    try (var connection = db.open()) {
      check(
          AdminSupport.scalar(connection, "SELECT gold FROM game_character WHERE id=10") == 5000L,
          "rollback restored character gold");
    }
  }

  private static void verifyPatchCacheAndBoundedReads(
      Path dir, String base, SessionCreds viewer) throws Exception {
    String priorProp = System.getProperty("jfzr.p9.patchManifest");
    try {
      Path targetFile = dir.resolve("secret-target.txt");
      byte[] targetBytes = "sensitive-symlink-target".getBytes(StandardCharsets.UTF_8);
      Files.write(targetFile, targetBytes);
      String targetHash = sha256Hex(targetBytes);
      Path symlinkManifest = dir.resolve("patch-symlink.txt");
      Files.createSymbolicLink(symlinkManifest, targetFile);

      System.setProperty("jfzr.p9.patchManifest", symlinkManifest.toString());
      var symRes = get(base + "/api/view?view=patches", viewer);
      check(symRes.statusCode() == 400, "symlink patch manifest returns 400");
      check(symRes.body().contains("invalid_request"), "symlink patch returns invalid_request");
      check(!symRes.body().contains(targetHash), "symlink patch does not leak target hash");

      Path oversizedManifest = dir.resolve("oversized-patch.bin");
      createSparseFile(oversizedManifest, OVERSIZED_BYTES);
      System.setProperty("jfzr.p9.patchManifest", oversizedManifest.toString());
      var bigRes = get(base + "/api/view?view=patches", viewer);
      check(bigRes.statusCode() == 400, "oversized patch manifest returns 400");
      check(bigRes.body().contains("invalid_request"), "oversized patch returns invalid_request");

      Path validManifest = dir.resolve("release-manifest.txt");
      byte[] v1 = "patch-v1-content".getBytes(StandardCharsets.UTF_8);
      Files.write(validManifest, v1);
      String v1Hash = sha256Hex(v1);
      System.setProperty("jfzr.p9.patchManifest", validManifest.toString());

      ExecutorService pool = Executors.newFixedThreadPool(8);
      try {
        List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
          tasks.add(() -> get(base + "/api/view?view=patches", viewer));
        }
        List<Future<HttpResponse<String>>> futures = pool.invokeAll(tasks);
        for (var future : futures) {
          var res = future.get();
          check(res.statusCode() == 200, "concurrent VIEWER patches request returns 200");
          check(res.body().contains("\"sha256\":\"" + v1Hash + "\""), "concurrent sha256 matches");
          check(res.body().contains("\"bytes\":" + v1.length), "concurrent bytes matches");
        }
      } finally {
        pool.shutdownNow();
      }

      // 在 5 秒 TTL 内修改文件，验证命中缓存而不重复读盘
      Files.write(validManifest, "patch-v2-modified".getBytes(StandardCharsets.UTF_8));
      var cachedRes = get(base + "/api/view?view=patches", viewer);
      check(cachedRes.statusCode() == 200, "cached patches request returns 200");
      check(cachedRes.body().contains("\"sha256\":\"" + v1Hash + "\""), "TTL cache hit verified");

      // 清空系统属性应立即失效缓存
      System.setProperty("jfzr.p9.patchManifest", "");
      var clearedRes = get(base + "/api/view?view=patches", viewer);
      check(clearedRes.statusCode() == 200, "cleared patches returns 200");
      check(clearedRes.body().contains("\"rows\":[]"), "clearing property invalidates patch cache");
    } finally {
      if (priorProp == null) {
        System.clearProperty("jfzr.p9.patchManifest");
      } else {
        System.setProperty("jfzr.p9.patchManifest", priorProp);
      }
    }
  }

  private static void verifyBackupScanSkipsSymlinkAndOversized(
      Path dbFile, String base, SessionCreds admin) throws Exception {
    Path guardDir = dbFile.resolveSibling(dbFile.getFileName() + ".guard");
    Files.createDirectories(guardDir);

    byte[] validPayload = ("a".repeat(64) + "\n").getBytes(StandardCharsets.UTF_8);
    String validHash = sha256Hex(validPayload);
    String validName = "0000000000000001-" + validHash + ".idx";
    Files.write(guardDir.resolve(validName), validPayload);

    Path symTarget = guardDir.resolve("external-target.txt");
    byte[] symPayload = "symlink-idx-payload".getBytes(StandardCharsets.UTF_8);
    Files.write(symTarget, symPayload);
    String symName = "0000000000000002-" + sha256Hex(symPayload) + ".idx";
    Files.createSymbolicLink(guardDir.resolve(symName), symTarget);

    String bigName = "0000000000000003-" + "0".repeat(64) + ".idx";
    createSparseFile(guardDir.resolve(bigName), OVERSIZED_BYTES);

    var res = get(base + "/api/view?view=backups", admin);
    check(res.statusCode() == 200, "view=backups returns 200 with invalid entries present");
    check(res.body().contains("\"manifest\":\"" + validName + "\""), "valid backup included");
    check(res.body().contains("\"indexVerified\":true"), "valid backup verified");
    check(!res.body().contains(symName), "symlink .idx skipped in view=backups");
    check(!res.body().contains(bigName), "oversized .idx skipped in view=backups");
  }

  private static void verifyTelemetryReadOnlyInChildJvm() throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String cp = System.getProperty("java.class.path");
    Process proc =
        new ProcessBuilder(
                javaBin,
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-Djfzr.p9.adminTest=true",
                "-Dp18.telemetry.gcPhases=true",
                "-cp",
                cp,
                "ConsoleDataSecurityRegression",
                "--telemetry-child")
            .redirectErrorStream(true)
            .start();
    String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int code = proc.waitFor();
    check(code == 0, "telemetry child JVM exited " + code + " output:\n" + output);
    check(output.contains("TELEMETRY_CHILD_PASS"), "telemetry child printed pass marker");
  }

  private static void runTelemetryChild() throws Exception {
    Path dir = Files.createTempDirectory("p9-telemetry-ro-");
    Path dbFile = dir.resolve("telemetry.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, testSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var operator = login(base, "operator", OPERATOR_PASS);
        var admin = login(base, "admin", ADMIN_PASS);

        var opRes = get(base + "/api/view?view=telemetry", operator);
        check(opRes.statusCode() == 200, "operator view=telemetry returns 200");
        check(
            opRes.body().contains("\"gc_stream_started\":false"),
            "operator GET telemetry must not start JFR stream");

        var adminRes = get(base + "/api/view?view=telemetry", admin);
        check(adminRes.statusCode() == 200, "admin view=telemetry returns 200");
        check(
            adminRes.body().contains("\"gc_stream_started\":false"),
            "admin GET telemetry must not start JFR stream");
        check(
            Boolean.FALSE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started")),
            "RuntimeTelemetry gc_stream_started remains false without ServerListenerRun");
      }
      System.out.println("TELEMETRY_CHILD_PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }

  private static void createSparseFile(Path path, long size) throws Exception {
    try (var raf = new RandomAccessFile(path.toFile(), "rw")) {
      raf.setLength(size);
    }
  }

  private static void deleteTree(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
      System.err.println("Warning: cleanup failed for " + dir + ": " + ignored.getMessage());
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "--telemetry-child".equals(args[0])) {
      runTelemetryChild();
      return;
    }
    Path dir = Files.createTempDirectory("p9-console-sec-");
    Path dbFile = dir.resolve("console-sec.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedFixture(db);
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, testSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var admin = login(base, "admin", ADMIN_PASS);
        var operator = login(base, "operator", OPERATOR_PASS);
        var viewer = login(base, "viewer", VIEWER_PASS);

        verifyRollbackTokenRoleIsolation(db, base, admin, operator);
        verifyPatchCacheAndBoundedReads(dir, base, viewer);
        verifyBackupScanSkipsSymlinkAndOversized(dbFile, base, admin);
      }
      verifyTelemetryReadOnlyInChildJvm();
      System.out.println("CONSOLE_DATA_SECURITY_REGRESSION_PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }
}
