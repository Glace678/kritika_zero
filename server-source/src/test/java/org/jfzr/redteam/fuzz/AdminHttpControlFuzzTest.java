// 【模块职责】构建 AdminControlPlane 与 LauncherApi 五维 22 项 HTTP 安全实弹靶场与回归套件。
// 【上游入口与下游输出】独立回环进程内拉起读写控制面与启动器接口，输出 22 项探测结果、正例与胶囊单测汇总。
// 【线程模型与不变量】全程使用临时目录、独立 SQLite 与随机回环端口（port=0），finally 全量关闭线程与清理临时文件。
// 【修改后的验证入口】默认基线模式返回 0；接线完成后附加 -DL075_STRICT_WIRED=true（或 -Dl075.strictWired=true）作为全绿门禁。
package org.jfzr.redteam.fuzz;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.runtime.p18.RuntimeTelemetry;

/**
 * Five-dimensional HTTP control-plane fuzz and regression arena covering AdminControlPlane,
 * ConsoleData, and LauncherApi (22 live probes + legitimate flows + L075_*Guard unit tests).
 */
public final class AdminHttpControlFuzzTest {
  private static final boolean STRICT_WIRED =
      Boolean.getBoolean("l075.strictWired")
          || Boolean.getBoolean("L075_STRICT_WIRED")
          || "true".equalsIgnoreCase(System.getenv("L075_STRICT_WIRED"));
  private static final String ADMIN_PASS = "L075-Admin-" + UUID.randomUUID();
  private static final String VIEWER_PASS = "L075-Viewer-" + UUID.randomUUID();
  private static final String LAUNCHER_KEY =
      "L075ControlSecretKey-" + UUID.randomUUID() + "-99887766";

  private record HttpResp(int status, Map<String, String> headers, String body) {}

  private record AdminSession(String cookie, String csrf) {}

  private record ProbeResult(String id, String dim, String target, boolean baselineRequired,
      boolean passed, String evidence) {}

  private final List<ProbeResult> results = new ArrayList<>();
  private final int adminPort;
  private final int launcherPort;
  private final String launcherAdminToken;
  private final Path tempDir;

  private AdminHttpControlFuzzTest(
      int adminPort, int launcherPort, String launcherAdminToken, Path tempDir) {
    this.adminPort = adminPort;
    this.launcherPort = launcherPort;
    this.launcherAdminToken = launcherAdminToken;
    this.tempDir = tempDir;
  }

  @SuppressWarnings("try")
  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l075-admin-http-fuzz-");
    String prevLauncherKey = System.getProperty("jfzr.launcher.key");
    String prevLauncherPort = System.getProperty("jfzr.launcher.port");
    String prevPatchManifest = System.getProperty("jfzr.p9.patchManifest");
    String prevGcPhases = System.getProperty("p18.telemetry.gcPhases");
    try {
      Path keyFile = Files.writeString(tempDir.resolve("launcher.key"), LAUNCHER_KEY);
      System.setProperty("jfzr.launcher.key", keyFile.toString());
      System.setProperty("jfzr.launcher.port", "0");
      ServerConfig cfg = new ServerConfig(
          "127.0.0.1", 39138, 39136, 39135, tempDir.resolve("fuzz.db").toString(), tempDir.toString(),
          ServerConfig.FrameMode.FRAMED, 4096, "L075World", "OK", "127.0.0.1", "WARN",
          false, 0, false, false, "", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
      Map<String, char[]> secrets = new HashMap<>();
      secrets.put("admin", ADMIN_PASS.toCharArray());
      secrets.put("viewer", VIEWER_PASS.toCharArray());

      try (Database db = new Database(cfg.databasePath());
          GameContext ctx = openMinimalContext(cfg, db, tempDir);
          AdminControlPlane admin =
              new AdminControlPlane(db, ctx.sessions(), 0, secrets, true);
          LauncherApi launcher = new LauncherApi(ctx)) {
        int lPort = extractLauncherPort(launcher);
        var suite =
            new AdminHttpControlFuzzTest(admin.port(), lPort, launcher.adminToken(), tempDir);
        int positiveChecks = suite.verifyLegitimateFlows();
        suite.runFiveDimensionMatrix();
        int guardAssertions = L075_GuardsUnitTest.runAll(tempDir.resolve("guard-unit"));
        suite.summarizeAndAssert(positiveChecks, guardAssertions);
      }
    } finally {
      RuntimeTelemetry.stop();
      restoreProperty("jfzr.launcher.key", prevLauncherKey);
      restoreProperty("jfzr.launcher.port", prevLauncherPort);
      restoreProperty("jfzr.p9.patchManifest", prevPatchManifest);
      restoreProperty("p18.telemetry.gcPhases", prevGcPhases);
      L075_GuardsUnitTest.deleteRecursivelyNoFollow(tempDir);
    }
  }

  private int verifyLegitimateFlows() throws Exception {
    int checks = 0;
    AdminSession admin = adminLogin("admin", ADMIN_PASS);
    checks += assertOk(adminGet("/api/session", admin).status == 200, "admin /api/session");
    checks += assertOk(adminGet("/api/view?view=live", admin).status == 200, "admin /api/view");
    HttpResp gmRes = adminPost("/api/gm", admin, "action=set_tuning&key=exp_rate&value=1.0", null);
    checks += assertOk(gmRes.status == 200 || gmRes.status == 400, "admin /api/gm csrf accepted");
    checks += assertOk(adminPost("/api/logout", admin, "", null).status == 200, "admin /api/logout");

    HttpResp status = sendRaw(launcherPort, "GET", "/api/status", launcherHeaders(false), "");
    checks += assertOk(status.status == 200 && status.body.contains("\"ready\""), "launcher status");
    HttpResp reg = sendRaw(launcherPort, "POST", "/api/register", launcherHeaders(true),
        "account=l075legit&password=LegitPass123");
    checks += assertOk(reg.status == 200, "launcher register");
    HttpResp login = sendRaw(launcherPort, "POST", "/api/login", launcherHeaders(true),
        "account=l075legit&password=LegitPass123");
    checks += assertOk(login.status == 200 && login.body.contains("\"session\""), "launcher login");
    String session = extractJsonField(login.body, "session");
    HttpResp ticket = sendRaw(launcherPort, "POST", "/api/ticket", launcherHeaders(true),
        "session=" + session);
    checks += assertOk(ticket.status == 200 && ticket.body.contains("\"ticket\""), "launcher ticket");
    HttpResp exp = sendRaw(launcherPort, "POST", "/api/experience", launcherAdminHeaders(true),
        "multiplier=5");
    checks += assertOk(exp.status == 200 && exp.body.contains("5"), "launcher experience");
    return checks;
  }

  private void runFiveDimensionMatrix() throws Exception {
    AdminSession admin = adminLogin("admin", ADMIN_PASS);
    AdminSession viewer = adminLogin("viewer", VIEWER_PASS);
    runDim1AuthAndQuerySecret(admin, viewer);
    runDim2PathSymlinkAndEncoding(admin);
    runDim3CrlfAndExceptionLeak(admin);
    runDim4BruteForceRateLimit();
    runDim5CsrfHeadersAndGetSideEffect(admin);
  }

  private void runDim1AuthAndQuerySecret(AdminSession admin, AdminSession viewer) throws Exception {
    HttpResp r1 = sendRaw(adminPort, "GET", "/api/session", adminBaseHeaders(null, null), "");
    HttpResp r2 = sendRaw(adminPort, "POST", "/api/gm", adminFormHeaders(null, null), "action=ban");
    record("P01", "D1-Auth", "AdminControlPlane", true, r1.status == 401 && r2.status == 401,
        "unauth session=" + r1.status + " gm=" + r2.status);

    HttpResp l1 = sendRaw(launcherPort, "GET", "/api/status",
        Map.of("Host", "127.0.0.1:" + launcherPort), "");
    record("P02", "D1-Auth", "LauncherApi", true, l1.status == 403,
        "missing X-JFZR-Control status=" + l1.status);

    HttpResp noAdminTok = sendRaw(launcherPort, "POST", "/api/experience", launcherHeaders(true),
        "multiplier=5");
    Map<String, String> badAdminTokHdr = new LinkedHashMap<>(launcherHeaders(true));
    badAdminTokHdr.put("X-JFZR-Admin-Token", "invalid-admin-token-0000");
    HttpResp badAdminTok = sendRaw(launcherPort, "POST", "/api/experience", badAdminTokHdr,
        "multiplier=5");
    record("P11", "D1-Auth", "LauncherApi", true,
        noAdminTok.status == 403 && badAdminTok.status == 403,
        "missing X-JFZR-Admin-Token=" + noAdminTok.status + " wrong=" + badAdminTok.status);

    HttpResp v1 = adminGet("/api/view?view=audit", viewer);
    HttpResp v2 = adminPost("/api/gm", viewer, "action=ban", null);
    record("P03", "D1-Auth", "AdminControlPlane", true, v1.status == 403 && v2.status == 403,
        "viewer audit=" + v1.status + " gm=" + v2.status);

    // F01: query-string plaintext secret
    HttpResp qs = adminGet("/api/view?view=live&password=PlainSecretInUrl99", admin);
    record("F01", "D1-Auth", "AdminControlPlane", false, qs.status == 400,
        "GET /api/view?password=... status=" + qs.status);
  }

  private void runDim2PathSymlinkAndEncoding(AdminSession admin) throws Exception {
    HttpResp trav1 = sendRaw(adminPort, "GET", "/../../etc/passwd", adminBaseHeaders(null, null), "");
    HttpResp trav2 = adminGet("/api/view?view=inspect&manifest=../../etc/passwd", admin);
    record("P04", "D2-Path", "AdminControlPlane", true,
        (trav1.status == 401 || trav1.status == 404) && trav2.status == 400,
        "static=" + trav1.status + " inspect=" + trav2.status);

    HttpResp enc = sendRaw(adminPort, "GET", "/api/%73ession", adminBaseHeaders(admin, null), "");
    record("P05", "D2-Path", "AdminControlPlane", true, enc.status == 404,
        "rawPath /api/%73ession status=" + enc.status);

    // F02: ConsoleData.patchSummary ancestor symlink escape
    Path outsideDir = Files.createDirectories(tempDir.resolve("outside-secret-dir"));
    Files.writeString(outsideDir.resolve("patch.json"), "{\"secret\":\"outside\"}");
    Path symParent = Files.createSymbolicLink(tempDir.resolve("sym-ancestor"), outsideDir);
    System.setProperty("jfzr.p9.patchManifest", symParent.resolve("patch.json").toString());
    HttpResp symResp = adminGet("/api/view?view=patches", admin);
    System.clearProperty("jfzr.p9.patchManifest");
    record("F02", "D2-Path", "ConsoleData", false, symResp.status == 400,
        "ancestor symlink view=patches status=" + symResp.status + " body=" + snip(symResp.body));

    // F03: LauncherApi percent-encoded route bypass
    HttpResp lEnc = sendRaw(launcherPort, "GET", "/api/%73tatus", launcherHeaders(false), "");
    record("F03", "D2-Path", "LauncherApi", false, lEnc.status == 400 || lEnc.status == 404,
        "GET /api/%73tatus status=" + lEnc.status + " body=" + snip(lEnc.body));
  }

  private void runDim3CrlfAndExceptionLeak(AdminSession admin) throws Exception {
    HttpResp bad = adminGet("/api/view?view=inventory&id=notanumber", admin);
    boolean generic = bad.status == 400 && !bad.body.contains("NumberFormat")
        && !bad.body.contains("For input string");
    record("P06", "D3-CRLF/Err", "AdminControlPlane", true, generic,
        "bad inventory id status=" + bad.status + " body=" + snip(bad.body));

    // F04: LauncherApi raw IllegalArgumentException disclosure (with valid admin token)
    HttpResp rawEx = sendRaw(launcherPort, "POST", "/api/experience", launcherAdminHeaders(true),
        "multiplier=abc");
    boolean leaked = rawEx.body.contains("For input string");
    record("F04", "D3-CRLF/Err", "LauncherApi", false, rawEx.status == 400 && !leaked,
        "multiplier=abc status=" + rawEx.status + " body=" + snip(rawEx.body));

    // F05: LauncherApi CRLF / control-char injection in form parameters (with valid admin token)
    HttpResp crlf = sendRaw(launcherPort, "POST", "/api/experience", launcherAdminHeaders(true),
        "multiplier=3&x%0d%0aX-Injected=1");
    record("F05", "D3-CRLF/Err", "LauncherApi", false, crlf.status == 400,
        "CRLF form param status=" + crlf.status + " body=" + snip(crlf.body));
  }

  private void runDim4BruteForceRateLimit() throws Exception {
    // P07: AdminControlPlane login 429 throttle
    HttpResp a1 = sendRaw(adminPort, "POST", "/api/login", adminFormHeaders(null, null),
        "user=admin&password=WrongPassword12345678");
    HttpResp a2 = sendRaw(adminPort, "POST", "/api/login", adminFormHeaders(null, null),
        "user=admin&password=WrongPassword12345678");
    record("P07", "D4-RateLimit", "AdminControlPlane", true, a1.status == 401 && a2.status == 429,
        "wrong login #1=" + a1.status + " #2=" + a2.status);

    // F06: LauncherApi X-JFZR-Control brute-force missing 429
    int lastKeyStatus = 0;
    boolean sawKey429 = false;
    for (int i = 0; i < 8; i++) {
      Map<String, String> h = Map.of("Host", "127.0.0.1:" + launcherPort,
          "X-JFZR-Control", "wrong-control-key-" + i);
      lastKeyStatus = sendRaw(launcherPort, "GET", "/api/status", h, "").status;
      if (lastKeyStatus == 429) {
        sawKey429 = true;
        break;
      }
    }
    record("F06", "D4-RateLimit", "LauncherApi", false, sawKey429,
        "8x wrong X-JFZR-Control lastStatus=" + lastKeyStatus + " saw429=" + sawKey429);

    // F07: LauncherApi /api/login password brute-force missing 429
    int lastLoginStatus = 0;
    boolean sawLogin429 = false;
    for (int i = 0; i < 8; i++) {
      lastLoginStatus = sendRaw(launcherPort, "POST", "/api/login", launcherHeaders(true),
          "account=l075legit&password=WrongPass" + i).status;
      if (lastLoginStatus == 429) {
        sawLogin429 = true;
        break;
      }
    }
    record("F07", "D4-RateLimit", "LauncherApi", false, sawLogin429,
        "8x wrong launcher login lastStatus=" + lastLoginStatus + " saw429=" + sawLogin429);
  }

  private void runDim5CsrfHeadersAndGetSideEffect(AdminSession admin) throws Exception {
    Map<String, String> badOrigin = new LinkedHashMap<>(adminBaseHeaders(admin, null));
    badOrigin.put("Origin", "https://evil.example");
    HttpResp o1 = sendRaw(adminPort, "GET", "/api/session", badOrigin, "");
    Map<String, String> badHost = new LinkedHashMap<>(adminBaseHeaders(admin, null));
    badHost.put("Host", "evil.example:" + adminPort);
    HttpResp h1 = sendRaw(adminPort, "GET", "/api/session", badHost, "");
    record("P08", "D5-CSRF/Hdr", "AdminControlPlane", true, o1.status == 403 && h1.status == 403,
        "evilOrigin=" + o1.status + " evilHost=" + h1.status);

    Map<String, String> txtHdr = new LinkedHashMap<>(adminBaseHeaders(admin, admin.csrf));
    txtHdr.put("Content-Type", "text/plain");
    HttpResp ct = sendRaw(adminPort, "POST", "/api/gm", txtHdr, "action=ban");
    HttpResp noCsrf = sendRaw(adminPort, "POST", "/api/logout", adminFormHeaders(admin, null), "");
    boolean adminSecHdrs = hasAllSecurityHeaders(o1.headers);
    record("P09", "D5-CSRF/Hdr", "AdminControlPlane", true,
        ct.status == 400 && noCsrf.status == 403 && adminSecHdrs,
        "textPlain=" + ct.status + " noCsrf=" + noCsrf.status + " secHdrs=" + adminSecHdrs);

    Map<String, String> lOrigin = new LinkedHashMap<>(launcherHeaders(false));
    lOrigin.put("Origin", "https://evil.example");
    HttpResp lo = sendRaw(launcherPort, "GET", "/api/status", lOrigin, "");
    record("P10", "D5-CSRF/Hdr", "LauncherApi", true, lo.status == 403,
        "launcher evilOrigin=" + lo.status);

    // F08: AdminControlPlane cross-site Referer login CSRF (without Origin)
    Thread.sleep(600L);
    Map<String, String> refHdr = new LinkedHashMap<>(adminFormHeaders(null, null));
    refHdr.put("Referer", "https://evil.example/phish-login");
    HttpResp refLogin = sendRaw(adminPort, "POST", "/api/login", refHdr,
        "user=viewer&password=" + VIEWER_PASS);
    record("F08", "D5-CSRF/Hdr", "AdminControlPlane", false, refLogin.status == 403,
        "cross-site Referer POST /api/login status=" + refLogin.status);

    // F09: GET /api/view?view=telemetry must not mutate JVM state by starting JFR stream
    RuntimeTelemetry.stop();
    System.setProperty("p18.telemetry.gcPhases", "true");
    HttpResp tele = adminGet("/api/view?view=telemetry", admin);
    boolean startedOnGet = tele.body.contains("\"gc_stream_started\":true");
    RuntimeTelemetry.stop();
    System.clearProperty("p18.telemetry.gcPhases");
    record("F09", "D5-CSRF/Hdr", "ConsoleData", true, !startedOnGet,
        "GET view=telemetry startedJfrStream=" + startedOnGet);

    // F10: LauncherApi malicious Host (DNS rebinding) & cross-site Referer rejected with 403
    Map<String, String> lEvilHost = new LinkedHashMap<>(launcherHeaders(false));
    lEvilHost.put("Host", "evil.example:" + launcherPort);
    lEvilHost.put("Referer", "https://evil.example/rebind");
    HttpResp lh = sendRaw(launcherPort, "GET", "/api/status", lEvilHost, "");
    record("F10", "D5-CSRF/Hdr", "LauncherApi", true, lh.status == 403,
        "launcher evilHost+Referer status=" + lh.status);

    // F11: LauncherApi text/plain POST rejected with 415 & all security response headers present
    Map<String, String> lTxt = new LinkedHashMap<>(launcherAdminHeaders(false));
    lTxt.put("Content-Type", "text/plain");
    HttpResp lt = sendRaw(launcherPort, "POST", "/api/experience", lTxt, "multiplier=4");
    boolean lSecHdrs = hasAllSecurityHeaders(lt.headers);
    record("F11", "D5-CSRF/Hdr", "LauncherApi", true, lt.status == 415 && lSecHdrs,
        "launcher text/plain status=" + lt.status + " secHdrs=" + lSecHdrs);
  }

  private void summarizeAndAssert(int positiveChecks, int guardAssertions) {
    int totalPass = 0;
    int baselinePass = 0;
    int vulnRemaining = 0;
    for (ProbeResult r : results) {
      String tag = r.passed ? "PASS" : (r.baselineRequired ? "REGRESSION" : "VULN-BASELINE");
      System.out.printf(Locale.ROOT, "[%s] %-3s %-12s %-18s | %s%n",
          tag, r.id, r.dim, r.target, r.evidence);
      if (r.passed) {
        totalPass++;
        if (r.baselineRequired) {
          baselinePass++;
        }
      } else if (r.baselineRequired) {
        throw new AssertionError("Baseline defense regressed: " + r.id + " -> " + r.evidence);
      } else {
        vulnRemaining++;
      }
    }
    double pct = (100.0 * totalPass) / results.size();
    System.out.printf(Locale.ROOT,
        "L075_SUMMARY probes=%d pass=%d vulnBaseline=%d passRate=%.1f%% "
            + "baselineRegressions=0 positiveChecks=%d guardUnitAssertions=%d strictWired=%s%n",
        results.size(), totalPass, vulnRemaining, pct, positiveChecks, guardAssertions, STRICT_WIRED);
    if (results.size() != 22 || baselinePass != 14) {
      throw new AssertionError("Expected 22 probes with 14 baseline defenses, got "
          + results.size() + "/" + baselinePass);
    }
    if (STRICT_WIRED && vulnRemaining > 0) {
      throw new AssertionError("Strict wired gate failed: " + vulnRemaining + " vulnerabilities remain");
    }
  }

  private AdminSession adminLogin(String user, String password) throws Exception {
    HttpResp res = sendRaw(adminPort, "POST", "/api/login", adminFormHeaders(null, null),
        "user=" + user + "&password=" + password);
    assertOk(res.status == 200, "login " + user + " status=" + res.status);
    String setCookie = res.headers.get("set-cookie");
    assertOk(setCookie != null && setCookie.startsWith("P9="), "set-cookie missing");
    String csrf = extractJsonField(res.body, "csrf");
    return new AdminSession(setCookie.split(";", 2)[0], csrf);
  }

  private HttpResp adminGet(String path, AdminSession session) throws Exception {
    return sendRaw(adminPort, "GET", path, adminBaseHeaders(session, null), "");
  }

  private HttpResp adminPost(String path, AdminSession session, String body, String origin)
      throws Exception {
    Map<String, String> headers = new LinkedHashMap<>(adminFormHeaders(session, session.csrf));
    if (origin != null) {
      headers.put("Origin", origin);
    }
    return sendRaw(adminPort, "POST", path, headers, body);
  }

  private Map<String, String> adminBaseHeaders(AdminSession session, String csrf) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Host", "127.0.0.1:" + adminPort);
    if (session != null) {
      h.put("Cookie", session.cookie);
    }
    if (csrf != null) {
      h.put("X-P9-CSRF", csrf);
    }
    return h;
  }

  private Map<String, String> adminFormHeaders(AdminSession session, String csrf) {
    Map<String, String> h = adminBaseHeaders(session, csrf);
    h.put("Content-Type", "application/x-www-form-urlencoded");
    return h;
  }

  private Map<String, String> launcherHeaders(boolean form) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Host", "127.0.0.1:" + launcherPort);
    h.put("X-JFZR-Control", LAUNCHER_KEY);
    if (form) {
      h.put("Content-Type", "application/x-www-form-urlencoded");
    }
    return h;
  }

  private Map<String, String> launcherAdminHeaders(boolean form) {
    Map<String, String> h = launcherHeaders(form);
    h.put("X-JFZR-Admin-Token", launcherAdminToken);
    return h;
  }

  private static HttpResp sendRaw(
      int port, String method, String rawTarget, Map<String, String> headers, String body)
      throws Exception {
    byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
    StringBuilder req = new StringBuilder();
    req.append(method).append(' ').append(rawTarget).append(" HTTP/1.1\r\n");
    for (var entry : headers.entrySet()) {
      req.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
    }
    req.append("Connection: close\r\n");
    if (bodyBytes.length > 0 || "POST".equals(method)) {
      req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
    }
    req.append("\r\n");
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(req.toString().getBytes(StandardCharsets.UTF_8));
      if (bodyBytes.length > 0) {
        out.write(bodyBytes);
      }
      out.flush();
      return readRawResponse(new BufferedInputStream(socket.getInputStream()));
    }
  }

  private static HttpResp readRawResponse(BufferedInputStream in) throws Exception {
    ByteArrayOutputStream raw = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int n;
    while ((n = in.read(buf)) != -1) {
      raw.write(buf, 0, n);
    }
    String text = raw.toString(StandardCharsets.UTF_8);
    int split = text.indexOf("\r\n\r\n");
    String head = split >= 0 ? text.substring(0, split) : text;
    String body = split >= 0 ? text.substring(split + 4) : "";
    String[] lines = head.split("\r\n");
    int status = Integer.parseInt(lines[0].split(" ", 3)[1]);
    Map<String, String> headers = new LinkedHashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0) {
        headers.put(lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT),
            lines[i].substring(colon + 1).strip());
      }
    }
    return new HttpResp(status, headers, body);
  }

  private static boolean hasAllSecurityHeaders(Map<String, String> headers) {
    return "nosniff".equalsIgnoreCase(headers.get("x-content-type-options"))
        && "DENY".equalsIgnoreCase(headers.get("x-frame-options"))
        && "no-referrer".equalsIgnoreCase(headers.get("referrer-policy"))
        && headers.containsKey("content-security-policy")
        && headers.getOrDefault("cache-control", "").contains("no-store");
  }

  private void record(String id, String dim, String target, boolean baselineRequired,
      boolean passed, String evidence) {
    results.add(new ProbeResult(id, dim, target, baselineRequired, passed, evidence));
  }

  private static GameContext openMinimalContext(ServerConfig cfg, Database db, Path dir)
      throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n"
            + "function CalculatePlayerStatus(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n");
    db.applySchema();
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting("
              + "key TEXT PRIMARY KEY, value TEXT, source TEXT)");
    }
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()));
  }

  private static int extractLauncherPort(LauncherApi launcher) throws Exception {
    Field f = LauncherApi.class.getDeclaredField("server");
    f.setAccessible(true);
    return ((HttpServer) f.get(launcher)).getAddress().getPort();
  }

  private static String extractJsonField(String json, String key) {
    Matcher m = Pattern.compile("\"" + key + "\":\"([^\"]+)\"").matcher(json);
    assertOk(m.find(), "missing json field " + key + " in " + json);
    return m.group(1);
  }

  private static String snip(String body) {
    String single = body.replace("\r", "\\r").replace("\n", "\\n");
    return single.length() > 96 ? single.substring(0, 96) + "..." : single;
  }

  private static int assertOk(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + detail);
    }
    return 1;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
