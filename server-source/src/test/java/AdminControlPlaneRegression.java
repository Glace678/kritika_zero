import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.jfzr.admin.*;
import org.jfzr.admin.AdminConsoleLab;
import org.jfzr.data.Database;
import org.jfzr.session.*;

/**
 * Runs exclusively on a newly created temporary SQLite file and an ephemeral localhost listener.
 */
public final class AdminControlPlaneRegression {
  private static final String[] VIEWS = {
    "live", "players", "characters", "world", "fairplay", "audit", "backups", "tuning", "patches"
  };
  private static final String TEST_PASSWORD = UUID.randomUUID().toString();
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private static URI base;
  private static int assertions;

  private record Account(String cookie, String csrf) {}

  private static void check(boolean ok, String text) {
    if (!ok) {
      throw new AssertionError(text);
    }
    assertions++;
  }

  private static HttpRequest.Builder request(String path, Account account) {
    var builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(6));
    if (account != null) {
      builder.header("Cookie", account.cookie);
    }

    return builder;
  }

  private static HttpResponse<String> get(String path, Account account, int status)
      throws Exception {
    var resp =
        CLIENT.send(request(path, account).GET().build(), HttpResponse.BodyHandlers.ofString());
    check(resp.statusCode() == status, path + " expected " + status + " got " + resp.statusCode());
    return resp;
  }

  private static HttpResponse<String> post(String path, Account account, String body, int status)
      throws Exception {
    return post(path, account, body, null, status);
  }

  private static HttpResponse<String> post(
      String path, Account account, String body, String origin, int status) throws Exception {
    var builder =
        request(path, account).header("Content-Type", "application/x-www-form-urlencoded");
    if (account != null) {
      builder.header("X-P9-CSRF", account.csrf);
    }
    if (origin != null) {
      builder.header("Origin", origin);
    }

    var resp =
        CLIENT.send(
            builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    check(resp.statusCode() == status, path + " expected " + status + " got " + resp.statusCode());
    return resp;
  }

  private static Account login(String name, String role) throws Exception {
    var res = post("/api/login", null, "user=" + name + "&password=" + TEST_PASSWORD, 200);
    String token = res.headers().firstValue("Set-Cookie").orElseThrow();
    check(token.contains("HttpOnly") && token.contains("SameSite=Strict"), "cookie attributes");
    check(res.body().contains(role) && !res.body().contains(TEST_PASSWORD), "role");
    Matcher csrf = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(res.body());
    check(csrf.find() && csrf.group(1).length() == 32, "csrf");
    return new Account(token.split(";")[0], csrf.group(1));
  }

  private static void boundedTimeline(Database db) throws Exception {
    var scorer =
        new org.jfzr.fairplay.FairPlayEnforcementEngine(
            org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
    for (int n = 0; n < 104; n++) {
      var ev = org.jfzr.fairplay.CombatConsistencyValidator.damage(141 + n, 100);
      org.jfzr.fairplay.SessionObservations.add(db, scorer.assess(1, 1000 + n, ev));
    }
    var list = org.jfzr.fairplay.SessionObservations.list(db);
    check(
        list.size() == 100 && org.jfzr.fairplay.SessionObservations.revision(db) == 104, "bounded");
    String parent = null;
    for (var row : list) {
      var fields = new LinkedHashMap<>(row);
      String hash = (String) fields.remove("digest");
      check(hash.equals(AdminSupport.sha(AdminSupport.json(fields))), "recompute");
      if (parent != null) {
        check(parent.equals(hash), "no gap");
      }

      parent = (String) row.get("previous");
    }
    check(!"0".repeat(64).equals(parent), "window is not whole history");
  }

  private static void browser() throws Exception {
    verifyPublicAssetsAndAuthentication();

    var viewer = login("viewer", "VIEWER");
    var operator = login("operator", "GM_OPERATOR");
    var admin = login("admin", "SUPER_ADMIN");
    verifyViewPermissions(viewer, operator, admin);
    verifyReadOnlySearchAndInspection(viewer, operator, admin);
    get(
        "/api/view?view=characters&q=Jade&character_id=1&limit=10"
            + "&password=SecretLeak99&token=TokLeak88&cookie=CkLeak77",
        admin,
        200);
    String readOnlyAudit = get("/api/view?view=audit", admin, 200).body();
    check(readOnlyAudit.contains("\"event\":\"login\""), "read-only audit records login");
    check(
        readOnlyAudit.contains("\"event\":\"view:characters\""),
        "read-only audit records view:characters");
    check(
        readOnlyAudit.contains("\"event\":\"view:audit\""),
        "read-only audit records view:audit");
    check(
        readOnlyAudit.contains("\"target\":\"characters?character_id=1\\u0026q=Jade\\u0026limit=10\""),
        "read-only view audit retains allowlisted query summary");
    check(
        readOnlyAudit.contains("\"event\":\"auth_denied\"")
            && readOnlyAudit.contains("\"event\":\"access_denied\""),
        "read-only audit records 401/403 denials");
    check(
        !readOnlyAudit.contains("SecretLeak99")
            && !readOnlyAudit.contains("TokLeak88")
            && !readOnlyAudit.contains("CkLeak77")
            && !readOnlyAudit.contains(TEST_PASSWORD),
        "read-only audit excludes sensitive query parameters and passwords");
    check(
        readOnlyAudit.contains("\"digest\":\"") && readOnlyAudit.contains("\"previous\":\""),
        "read-only audit preserves in-memory hash chain");
    int auditViewsFirst = countOccurrences(readOnlyAudit, "\"event\":\"view:audit\"");
    String readOnlyAuditRepeat = get("/api/view?view=audit", admin, 200).body();
    int auditViewsSecond = countOccurrences(readOnlyAuditRepeat, "\"event\":\"view:audit\"");
    check(
        auditViewsSecond == auditViewsFirst,
        "view=audit deduplicates rapid repeat reads within same session");
    verifyEventStream(viewer, admin);
    post("/api/login", null, "user=viewer&password=WrongPassLeak123", 401);
    post("/api/login", null, "user=viewer&password=WrongPassLeak123", 429);
    String postLoginFailAudit = get("/api/view?view=audit", admin, 200).body();
    check(
        postLoginFailAudit.contains("\"target\":\"login:401\"")
            && postLoginFailAudit.contains("\"target\":\"login:429\""),
        "read-only audit records 401 and 429 login failures");
    check(
        !postLoginFailAudit.contains("WrongPassLeak123"),
        "read-only audit never stores failed login password");
    for (var currentAccount : List.of(viewer, operator, admin)) {
      post("/api/action", currentAccount, "action=readonly", 403);
      post("/api/logout", new Account(currentAccount.cookie, ""), "", 403);
      get("/api/session", currentAccount, 200);
      post("/api/logout", currentAccount, "", 200);
      get("/api/session", currentAccount, 401);
    }
  }

  private static int countOccurrences(String text, String needle) {
    int count = 0;
    int idx = 0;
    while ((idx = text.indexOf(needle, idx)) >= 0) {
      count++;
      idx += needle.length();
    }
    return count;
  }

  private static String field(String json, String key) {
    var matcher = Pattern.compile("\"" + key + "\":\"([a-f0-9]{64})\"").matcher(json);
    check(matcher.find(), key);
    return matcher.group(1);
  }

  private static String command(Account account, int revision, String args, int code)
      throws Exception {
    return post("/api/lab", account, "revision=" + revision + "&action=" + args, code).body();
  }

  private static void rehearsal(String[] args) throws Exception {
    var secrets = new HashMap<String, char[]>();
    for (var currentText : List.of("admin", "operator", "viewer")) {
      secrets.put(currentText, TEST_PASSWORD.toCharArray());
    }

    try (var lab = new AdminConsoleLab(secrets)) {
      base = URI.create("http://127.0.0.1:" + lab.port());
      if (args.length > 0 && args[0].equals("--lab")) {
        System.out.println("LOCAL_QA " + base + " " + TEST_PASSWORD);
        System.out.flush();
        System.in.read();
        return;
      }
      verifyRehearsalPermissions();
      var account = login("admin", "SUPER_ADMIN");
      check(
          get("/api/session", account, 200).body().contains("isolated-fixture"),
          "explicit isolation");
      command(new Account(account.cookie, ""), 0, "save", 403);
      var saved = command(account, 0, "save", 200);
      var point =
          Pattern.compile("\"points\":\\[\"([a-f0-9]{64})\"")
              .matcher(saved)
              .results()
              .findFirst()
              .orElseThrow()
              .group(1);
      check(saved.contains("\"points\":[\"" + point + "\""), "first snapshot digest");
      command(account, 0, "save", 400);
      verifyRoleEdits(account);
      Matcher savedMail = verifyMailSnapshots(account);
      verifySnapshotRestoration(account, savedMail, point, saved);
      post("/api/logout", account, "", 200);
      get("/api/lab", account, 401);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("--lab")) {
      rehearsal(args);
      return;
    }
    if (args.length > 0 && args[0].equals("--nonloopback-child")) {
      verifyNonLoopbackConfiguredChild();
      return;
    }
    if (args.length > 0 && args[0].equals("--cidr-denied-child")) {
      verifyEntryCidrRejectionChild();
      return;
    }
    if (args.length > 0 && args[0].equals("--reverse-proxy-443-child")) {
      verifyStandard443ReverseProxyChild();
      return;
    }
    var dir = Files.createTempDirectory("p9-console-");
    try (var db = new Database(dir.resolve("fixture.db").toString())) {
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,class_id,level,exp,gold,delete_at)");
        statement.execute("INSERT INTO game_character VALUES(1,'Jade',3,15,827,1080,NULL)");
        statement.execute(
            "CREATE TABLE character_inventory(id,character_id,slot_index,item_id,stack_count,equipped,enhance_level)");
        statement.execute("INSERT INTO character_inventory VALUES(1,1,0,'Potion',2,0,0)");
      }
      var secrets = new HashMap<String, char[]>();
      for (var currentText : List.of("admin", "operator", "viewer")) {
        secrets.put(currentText, TEST_PASSWORD.toCharArray());
      }

      try (var guard = new org.jfzr.data.SaveGuardianService(db.file(), 2)) {
        Path seal = guard.snapshot();
        String block = Files.readAllLines(seal).getFirst();
        Path path = seal.resolveSibling(block + ".blk");
        var original = Files.readAllBytes(path);
        var proof =
            org.jfzr.data.SaveGuardianService.inspect(db.file(), seal.getFileName().toString());
        check(proof.bytes() == original.length && proof.blocks() == 1, "small fixture");
        Files.write(path, new byte[] {12});
        try {
          org.jfzr.data.SaveGuardianService.inspect(db.file(), seal.getFileName().toString());
          throw new AssertionError("bad test-only chunk was accepted");
        } catch (IllegalArgumentException expected) {
          assertions++;
        } finally {
          Files.write(path, original);
        }
      }
      var sessions = new SessionManager();
      verifyInvalidPasswordRejection(db, sessions);
      try (var api = new AdminControlPlane(db, sessions, 0, secrets)) {
        base = URI.create("http://127.0.0.1:" + api.port());
        if (args.length > 0 && args[0].equals("--preview")) {
          var scorer =
              new org.jfzr.fairplay.FairPlayEnforcementEngine(
                  org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
          var event = org.jfzr.fairplay.CombatConsistencyValidator.damage(141, 100);
          org.jfzr.fairplay.SessionObservations.add(db, scorer.assess(1, 1000, event));
          browser();
          System.out.println("LOCAL_QA " + base + " " + TEST_PASSWORD);
          System.out.flush();
          System.in.read();
        } else {
          boundedTimeline(db);
          browser();
          verifySessionQuotaAndSuperAdminReserve(db, sessions);
          verifyDefaultCookieWithoutSecure(secrets, db, sessions);
          verifyFailClosedConfig(db, sessions);
          verifyNonLoopbackChildProcess();
          verifyStandard443ReverseProxyChildProcess();
          verifySlowPostAndUnauthIpLimits(db, sessions);
          verifyEntryCidrRejectionChildProcess();
          verifyStaticQuotaIsolationAndCache(db, sessions);
          verifyLoginAuditFailureDoesNotLeakCookieOrSession(sessions);
          verifyCidrEarlyRejectWithoutSlotConsumption(db, sessions);
          verifyStaticUnauthPerIpAndTotalQuotas(db, sessions);
          verifyReadOnlyBansActiveFilter(sessions);
          verifyBackupsRotationResilience(sessions);
          verifyReadOnlyDenialThrottleIsolationAndSuppressed(db, sessions);
          verifyAuthRbacCategoryAndRoleQuotaIsolation(db, sessions);

        }
        try (var currentConnection = db.open()) {
          check(
              AdminSupport.scalar(currentConnection, "SELECT gold FROM game_character WHERE id=1")
                  == 1080,
              "unchanged");
        }
      }
    }
    int readOnly = assertions;
    if (args.length == 0) {
      rehearsal(args);
    }

    System.out.println("{\"offlineOnlyAssertions\":" + (assertions - readOnly) + "}");
    System.out.println("{\"httpReadOnlyAssertions\":" + readOnly + ",\"writesEnabled\":false}");
  }

  private static void verifyInvalidPasswordRejection(Database db, SessionManager sessions)
      throws Exception {
    List<String> invalidPasswords =
        List.of(
            " ".repeat(20),
            "ValidPrefix1\r\nValidSuff1",
            "ValidPrefix12\0ValidSuff1",
            "ValidPrefix12\tValidSuff1",
            " ValidPassphrase12345678",
            "ValidPassphrase12345678 ",
            " ValidPassphrase123456 ");
    for (String candidate : invalidPasswords) {
      char[] raw = candidate.toCharArray();
      var badSecrets = new HashMap<String, char[]>();
      badSecrets.put("admin", raw);
      boolean rejected = false;
      try (var unused = new AdminControlPlane(db, sessions, 0, badSecrets)) {
        // Expected constructor rejection.
      } catch (IllegalArgumentException expected) {
        rejected = "password_invalid_chars".equals(expected.getMessage());
      }
      check(rejected, "invalid password should be rejected");
      boolean cleared = true;
      for (char c : raw) {
        cleared &= (c == '\0');
      }
      check(cleared, "rejected password array should be zeroed");
    }
    var phraseSecrets = new HashMap<String, char[]>();
    phraseSecrets.put("admin", "correct horse battery staple".toCharArray());
    try (var api = new AdminControlPlane(db, sessions, 0, phraseSecrets)) {
      check(api.port() > 0, "interior-space passphrase accepted");
    }
  }

  private static void verifyPublicAssetsAndAuthentication() throws Exception {
    for (String path :
        new String[] {"/", "/app.js", "/app.css", "/sw.js", "/manifest.webmanifest", "/mark.svg"}) {
      var res = get(path, null, 200);
      check(
          res.headers()
              .firstValue("Content-Security-Policy")
              .orElseThrow()
              .contains("frame-ancestors 'none'"),
          path);
      check(!res.body().isEmpty() && !res.body().contains(TEST_PASSWORD), path);
    }
    for (String currentText : VIEWS) {
      get("/api/view?view=" + currentText, null, 401);
    }
  }

  private static void verifyViewPermissions(Account viewer, Account operator, Account admin)
      throws Exception {
    for (String localText : VIEWS) {
      boolean allowed = Set.of("live", "world", "tuning", "patches").contains(localText);
      var path = "/api/view?view=" + localText;
      get(path, viewer, allowed ? 200 : 403);
      for (var account : List.of(operator, admin)) {
        var res = get(path, account, 200);
        check(
            res.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"),
            "no cache");
        check(res.body().contains("\"rows\":") && !res.body().contains(TEST_PASSWORD), localText);
      }
    }
  }

  private static void verifyReadOnlySearchAndInspection(
      Account viewer, Account operator, Account admin) throws Exception {
    get("/api/lab", admin, 404);
    post("/api/lab", admin, "action=save&revision=0", 403);
    String text2 = "/api/view?view=";
    check(get(text2 + "characters&q=Jade", operator, 200).body().contains("Jade"), "search");
    check(get(text2 + "characters&q=Yew", admin, 200).body().contains("\"rows\":[]"), "no match");
    String index = get(text2 + "backups", admin, 200).body();
    var id = Pattern.compile("[0-9]{16}-[0-9a-f]{64}[.]idx").matcher(index);
    check(id.find(), "disposable SaveGuardian test index");
    String audit = text2 + "inspect&manifest=" + id.group();
    get(audit, viewer, 403);
    get(audit, operator, 403);
    String received = get(audit, admin, 200).body();
    check(
        received.contains("\"payloadVerified\":true") && field(received, "sha256").length() == 64,
        "full digest");
    get(text2 + "inspect&manifest=missing", admin, 400);
    check(get(text2 + "inventory&id=1", admin, 200).body().contains("Potion"), "inventory");
    get(text2 + "inventory&id=1", viewer, 403);
    get(text2 + "inventory&id=0", admin, 400);
    get(text2 + "inventory&id=1&id=1", admin, 400);
    get(text2 + "not_a_view", admin, 404);
  }

  private static void verifyEventStream(Account viewer, Account admin) throws Exception {
    try (var in =
        CLIENT
            .send(request("/api/events", admin).GET().build(), HttpResponse.BodyHandlers.ofLines())
            .body()) {
      String event = in.findFirst().orElseThrow();
      check(event.startsWith("data: {") && event.contains("signalRevision"), "SSE invalidation");
      check(!event.contains("owner") && !event.contains("digest"), "SSE no actor data");
    }
    try (var in =
        CLIENT
            .send(request("/api/events", viewer).GET().build(), HttpResponse.BodyHandlers.ofLines())
            .body()) {
      check(!in.findFirst().orElseThrow().contains("signalRevision"), "operator-only invalidation");
    }
  }

  private static void verifyRehearsalPermissions() throws Exception {
    get("/api/lab", null, 401);
    for (String currentKey : List.of("viewer", "operator")) {
      var user = login(currentKey, currentKey.equals("viewer") ? "VIEWER" : "GM_OPERATOR");
      get("/api/lab", user, 403);
      command(user, 0, "save", 403);
    }
  }

  private static void verifyRoleEdits(Account account) throws Exception {
    String edit = "edit&owner=1&gold=9292&level=52&points=333&vip=6&fatigue=70";
    for (String invalid :
        List.of("vip=6", "gold=9292", "fatigue=70", "level=52", "points=333", "owner=1")) {
      command(account, 1, edit.replace(invalid, invalid.split("=")[0] + "=-10"), 400);
    }
    String changed = command(account, 1, edit, 200);
    for (String field :
        List.of("gold\":9292", "level\":52", "cash_point\":333", "vip_step\":6", "fatigue\":70")) {
      check(changed.contains(field), field);
    }
    check(changed.contains("Cobalt") && changed.contains("\"gold\":1080"), "second role untouched");
  }

  private static Matcher verifyMailSnapshots(Account account) throws Exception {
    command(account, 2, "mail&item=Invalid&owner=1&qty=1", 400);
    String reward = "mail&item=Potion&qty=8&owner=1";
    var first = command(account, 2, reward, 200);
    check(first.contains("Potion") && first.contains("\"quantity\":8"), "reward delivered");
    command(account, 2, reward, 400);
    command(account, 3, "recall&mail=1&owner=2", 400);
    var receipt = command(account, 3, "save", 200);
    var savedMail =
        Pattern.compile("\"points\":\\[\"[a-f0-9]{64}\",\"([a-f0-9]{64})\"").matcher(receipt);
    check(savedMail.find(), "second point");
    String old = command(account, 4, "recall&mail=1&owner=1", 200);
    check(old.contains("\"deleted\":1"), "recalled");
    command(account, 5, "recall&mail=1&owner=1", 400);
    return savedMail;
  }

  private static void verifySnapshotRestoration(
      Account account, Matcher savedMail, String point, String saved) throws Exception {
    check(
        command(account, 5, "mute&owner=1&seconds=90", 200)
            .matches(".*\"mute_until\":[1-9][0-9]{9}.*"),
        "mute status");
    command(account, 6, "mute&owner=1&seconds=0", 200);
    command(account, 7, "restore&point=" + "f".repeat(64), 400);
    var again = command(account, 7, "restore&point=" + savedMail.group(1), 200);
    check(again.contains("Potion") && again.contains("\"deleted\":0"), "restore mail");
    var restored = command(account, 8, "restore&point=" + point, 200);
    check(restored.contains("\"mail\":[]") && restored.contains("\"revision\":9"), "no mail");
    check(
        restored.contains("\"gold\":1080") && restored.contains("\"points\":[\"" + point + "\""),
        "pre-edit data");
    check(restored.contains("\"digest\":\"" + point + "\""), "original digest");
    check(!field(restored, "chain").equals(field(saved, "chain")), "audit not rolled back");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> activeSessions(AdminControlPlane plane) throws Exception {
    Field authField = AdminControlPlane.class.getDeclaredField("auth");
    authField.setAccessible(true);
    Object auth = authField.get(plane);
    Field activeField = auth.getClass().getDeclaredField("active");
    activeField.setAccessible(true);
    return (Map<String, Object>) activeField.get(auth);
  }

  private static Object syntheticLogin(String user, String roleName, long expires)
      throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object role = null;
    for (Object constant : roleClass.getEnumConstants()) {
      if (constant.toString().equals(roleName)) {
        role = constant;
        break;
      }
    }
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(user, role, "csrf-" + user, expires, "127.0.0.1");
  }

  private static void verifySessionQuotaAndSuperAdminReserve(Database db, SessionManager sessions)
      throws Exception {
    var secrets = new HashMap<String, char[]>();
    for (var name : List.of("admin", "operator", "viewer")) {
      secrets.put(name, TEST_PASSWORD.toCharArray());
    }
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      Map<String, Object> active = activeSessions(plane);

      // 1. Per-user cap & rolling eviction (P06: 20 consecutive viewer logins keep only latest 8).
      List<Account> viewerSessions = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        viewerSessions.add(login("viewer", "VIEWER"));
      }
      check(active.size() == 8, "viewer capped at 8 active sessions, got " + active.size());
      for (int i = 0; i < 12; i++) {
        get("/api/session", viewerSessions.get(i), 401);
      }
      for (int i = 12; i < 20; i++) {
        get("/api/session", viewerSessions.get(i), 200);
      }
      var adminOk = login("admin", "SUPER_ADMIN");
      get("/api/session", adminOk, 200);

      // 2. Eviction orders by expires ascending when expires differ.
      active.clear();
      long future = AdminSupport.now() + 3600;
      for (int i = 0; i < 8; i++) {
        long exp = (i == 3) ? (AdminSupport.now() + 60) : (future + i);
        active.put("viewer-exp-" + i, syntheticLogin("viewer", "VIEWER", exp));
      }
      login("viewer", "VIEWER");
      check(!active.containsKey("viewer-exp-3"), "smallest expires session evicted first");
      check(active.size() == 8, "viewer remains at cap after expires-based eviction");

      // 3. SUPER_ADMIN reserved slots: 496 non-admin limit vs 512 full limit.
      active.clear();
      long validUntil = AdminSupport.now() + 1800;
      for (int i = 0; i < 496; i++) {
        active.put("syn-" + i, syntheticLogin("ext-" + i, "VIEWER", validUntil));
      }
      post("/api/login", null, "user=viewer&password=" + TEST_PASSWORD, 429);
      post("/api/login", null, "user=operator&password=" + TEST_PASSWORD, 429);
      var reservedAdmin = login("admin", "SUPER_ADMIN");
      get("/api/session", reservedAdmin, 200);
      check(active.size() == 497, "admin uses reserved slot 497");

      // 4. Expired session cleanup frees slot for non-admin login.
      active.clear();
      for (int i = 0; i < 495; i++) {
        active.put("syn-live-" + i, syntheticLogin("ext-" + i, "VIEWER", validUntil));
      }
      active.put("syn-expired", syntheticLogin("ext-expired", "VIEWER", AdminSupport.now() - 1));
      var viewerAfterCleanup = login("viewer", "VIEWER");
      get("/api/session", viewerAfterCleanup, 200);
      check(!active.containsKey("syn-expired") && active.size() == 496, "expired session purged");

      // 5. Full 512 cap blocks new admin when admin has 0 sessions, but rolls over when at 8.
      active.clear();
      for (int i = 0; i < 512; i++) {
        active.put("full-" + i, syntheticLogin("ext-" + i, "VIEWER", validUntil));
      }
      post("/api/login", null, "user=admin&password=" + TEST_PASSWORD, 429);

      active.clear();
      for (int i = 0; i < 504; i++) {
        active.put("mix-" + i, syntheticLogin("ext-" + i, "VIEWER", validUntil));
      }
      for (int i = 0; i < 8; i++) {
        active.put("adm-" + i, syntheticLogin("admin", "SUPER_ADMIN", validUntil + i));
      }
      var rolledAdmin = login("admin", "SUPER_ADMIN");
      get("/api/session", rolledAdmin, 200);
      check(!active.containsKey("adm-0") && active.size() == 512, "admin rolls over oldest at 512");
    } finally {
      base = savedBase;
    }
  }

  private static void verifyDefaultCookieWithoutSecure(
      Map<String, char[]> secrets, Database db, SessionManager sessions) throws Exception {
    var copy = new HashMap<String, char[]>();
    copy.put("admin", TEST_PASSWORD.toCharArray());
    String prev = System.getProperty("jfzr.p9.adminSecureCookie");
    System.clearProperty("jfzr.p9.adminSecureCookie");
    try (var plain = new AdminControlPlane(db, sessions, 0, copy)) {
      URI savedBase = base;
      int port = plain.port();
      base = URI.create("http://127.0.0.1:" + port);
      try {
        int plainPort = plain.port();
        String host = "127.0.0.1:" + plainPort;
        String httpGet = rawHttpGet(plainPort, host, "http://" + host);
        check(httpGet.startsWith("HTTP/1.1 200"), "default secureCookie=false allows http origin GET");
        String httpsGet = rawHttpGet(plainPort, host, "https://" + host);
        check(
            httpsGet.startsWith("HTTP/1.1 403") && httpsGet.contains("access_denied"),
            "default secureCookie=false rejects https origin GET");

        String loginBody = "user=admin&password=" + TEST_PASSWORD;
        String httpLogin = rawHttpPost(plainPort, "/api/login", host, "http://" + host, loginBody);
        check(
            httpLogin.startsWith("HTTP/1.1 200") && !httpLogin.contains("; Secure"),
            "default secureCookie=false allows http origin login without Secure cookie");
        String httpsLogin =
            rawHttpPost(plainPort, "/api/login", host, "https://" + host, loginBody);
        check(
            httpsLogin.startsWith("HTTP/1.1 403") && httpsLogin.contains("access_denied"),
            "default secureCookie=false rejects https origin login");

        var res = post("/api/login", null, loginBody, 200);
        String cookie = res.headers().firstValue("Set-Cookie").orElseThrow();
        check(!cookie.contains("Secure"), "default login cookie omits Secure");

        String httpOrigin = "http://127.0.0.1:" + port;
        String httpsOrigin = "https://127.0.0.1:" + port;
        var httpOriginLogin =
            post("/api/login", null, "user=admin&password=" + TEST_PASSWORD, httpOrigin, 200);
        String httpOriginCookie = httpOriginLogin.headers().firstValue("Set-Cookie").orElseThrow();
        check(!httpOriginCookie.contains("Secure"), "http origin login cookie omits Secure");
        Matcher csrf = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(httpOriginLogin.body());
        check(csrf.find(), "default http origin csrf");
        post(
            "/api/logout",
            new Account(httpOriginCookie.split(";")[0], csrf.group(1)),
            "",
            httpOrigin,
            200);

        post("/api/login", null, "user=admin&password=" + TEST_PASSWORD, httpsOrigin, 403);
        httpsGet = rawHttpGet(port, "127.0.0.1:" + port, httpsOrigin);
        check(httpsGet.startsWith("HTTP/1.1 403"), "default secureCookie=false rejects https origin");
        check(
            rawHttpGet(port, "127.0.0.1", null).startsWith("HTTP/1.1 403"),
            "default secureCookie=false rejects portless 127.0.0.1 host");
        check(
            rawHttpGet(port, "127.0.0.1:443", null).startsWith("HTTP/1.1 403"),
            "default secureCookie=false rejects 127.0.0.1:443 host");
        check(
            rawHttpGet(port, "localhost", null).startsWith("HTTP/1.1 403"),
            "default secureCookie=false rejects portless localhost host");
      } finally {
        base = savedBase;
      }
    } finally {
      if (prev != null) {
        System.setProperty("jfzr.p9.adminSecureCookie", prev);
      }
    }
  }

  private static void expectConfiguredFailure(
      Database db, SessionManager sessions, Map<String, String> props, String expectedCode)
      throws Exception {
    List<String> keys =
        List.of(
            "jfzr.p9.adminPort",
            "jfzr.p9.adminBind",
            "jfzr.p9.adminAllow",
            "jfzr.p9.adminHost",
            "jfzr.p9.adminSecureCookie");
    var previous = new HashMap<String, String>();
    for (String key : keys) {
      String val = System.getProperty(key);
      if (val != null) {
        previous.put(key, val);
      }
      System.clearProperty(key);
    }
    for (var entry : props.entrySet()) {
      System.setProperty(entry.getKey(), entry.getValue());
    }
    try {
      try (var unexpected = AdminControlPlane.configured(db, sessions)) {
        throw new AssertionError("expected IllegalArgumentException(" + expectedCode + ")");
      }
    } catch (IllegalArgumentException ex) {
      check(
          expectedCode.equals(ex.getMessage()),
          "expected " + expectedCode + " got " + ex.getMessage());
    } finally {
      for (String key : keys) {
        System.clearProperty(key);
      }
      for (var entry : previous.entrySet()) {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
  }

  private static void verifyFailClosedConfig(Database db, SessionManager sessions)
      throws Exception {
    expectConfiguredFailure(
        db,
        sessions,
        Map.of("jfzr.p9.adminPort", "18080", "jfzr.p9.adminBind", "0.0.0.0"),
        "allow_cidr_required");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort",
            "18080",
            "jfzr.p9.adminBind",
            "10.0.0.5",
            "jfzr.p9.adminAllow",
            "0.0.0.0/0"),
        "prefix");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of("jfzr.p9.adminPort", "18080", "jfzr.p9.adminBind", "999.0.0.1"),
        "bind_host");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of("jfzr.p9.adminPort", "18080", "jfzr.p9.adminBind", "01.2.3.4"),
        "bind_host");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort",
            "18080",
            "jfzr.p9.adminBind",
            "0.0.0.0",
            "jfzr.p9.adminAllow",
            "127.0.0.1/32"),
        "admin_host_required");
    for (String badHost : List.of("*.example.com", "a/b", "a@b", "999.0.0.1", "0.0.0.0")) {
      expectConfiguredFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort",
              "18080",
              "jfzr.p9.adminBind",
              "0.0.0.0",
              "jfzr.p9.adminAllow",
              "127.0.0.1/32",
              "jfzr.p9.adminHost",
              badHost),
          "admin_host");
      expectConfiguredFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort",
              "18080",
              "jfzr.p9.adminBind",
              "127.0.0.1",
              "jfzr.p9.adminSecureCookie",
              "true",
              "jfzr.p9.adminHost",
              badHost),
          "admin_host");
    }
  }

  private static void verifyNonLoopbackChildProcess() throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var pb =
        new ProcessBuilder(
            javaBin,
            "-Xmx256m",
            "-cp",
            System.getProperty("java.class.path"),
            "AdminControlPlaneRegression",
            "--nonloopback-child");
    pb.environment().put("P9_ADMIN_PASSWORD", TEST_PASSWORD);
    pb.redirectErrorStream(true);
    Process child = pb.start();
    String output = new String(child.getInputStream().readAllBytes());
    int code = child.waitFor();
    check(code == 0, "nonloopback child failed (" + code + "): " + output);
  }

  private static String rawHttpGet(int port, String hostHeader, String originHeader)
      throws Exception {
    return rawHttpGet(port, "/", hostHeader, originHeader, null);
  }

  private static String rawHttpGet(
      int port, String path, String hostHeader, String originHeader, String cookieHeader)
      throws Exception {
    try (var sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(3000);
      var req = new StringBuilder();
      req.append("GET ").append(path).append(" HTTP/1.1\r\n");
      req.append("Host: ").append(hostHeader).append("\r\n");
      if (originHeader != null) {
        req.append("Origin: ").append(originHeader).append("\r\n");
      }
      if (cookieHeader != null) {
        req.append("Cookie: ").append(cookieHeader).append("\r\n");
      }
      req.append("Connection: close\r\n\r\n");
      sock.getOutputStream().write(req.toString().getBytes());
      sock.getOutputStream().flush();
      return new String(sock.getInputStream().readAllBytes());
    }
  }

  private static String rawHttpPost(int port, String hostHeader, String path, String body)
      throws Exception {
    return rawHttpPost(port, path, hostHeader, null, body);
  }

  private static String rawHttpPost(
      int port, String path, String hostHeader, String originHeader, String body) throws Exception {
    byte[] payload = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    try (var sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(3000);
      var req = new StringBuilder();
      req.append("POST ").append(path).append(" HTTP/1.1\r\n");
      req.append("Host: ").append(hostHeader).append("\r\n");
      if (originHeader != null) {
        req.append("Origin: ").append(originHeader).append("\r\n");
      }
      req.append("Content-Type: application/x-www-form-urlencoded\r\n");
      req.append("Content-Length: ").append(payload.length).append("\r\n");
      req.append("Connection: close\r\n\r\n");
      var out = sock.getOutputStream();
      out.write(req.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      out.write(payload);
      out.flush();
      return new String(
          sock.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  private static boolean hasHeaderIgnoreCase(String rawResponse, String headerLine) {
    return rawResponse.toLowerCase(Locale.ROOT).contains(headerLine.toLowerCase(Locale.ROOT));
  }

  private static void verifyEntryCidrRejectionChildProcess() throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var pb =
        new ProcessBuilder(
            javaBin,
            "-Xmx256m",
            "-cp",
            System.getProperty("java.class.path"),
            "AdminControlPlaneRegression",
            "--cidr-denied-child");
    pb.environment().put("P9_ADMIN_PASSWORD", TEST_PASSWORD);
    pb.redirectErrorStream(true);
    Process child = pb.start();
    String output = new String(child.getInputStream().readAllBytes());
    int code = child.waitFor();
    check(code == 0, "cidr-denied child failed (" + code + "): " + output);
  }

  private static void verifyEntryCidrRejectionChild() throws Exception {
    String password = System.getenv("P9_ADMIN_PASSWORD");
    check(password != null && password.length() >= 18, "cidr child password env");
    int port;
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = probe.getLocalPort();
    }
    System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
    System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
    System.setProperty("jfzr.p9.adminAllow", "10.254.0.0/24");
    System.setProperty("jfzr.p9.adminHost", "127.0.0.1");
    var dir = Files.createTempDirectory("p9-cidr-denied-");
    try (var db = new Database(dir.resolve("fixture.db").toString());
        var api = AdminControlPlane.configured(db, new SessionManager())) {
      check(api != null, "cidr child control plane started");
      int boundPort = api.port();
      Field inFlightField = AdminControlPlane.class.getDeclaredField("inFlight");
      inFlightField.setAccessible(true);
      Semaphore inFlight = (Semaphore) inFlightField.get(api);
      String host = "127.0.0.1:" + boundPort;

      // Even with all 48 inFlight permits exhausted, non-whitelisted IP must get 403 (not 429).
      inFlight.acquire(48);
      try {
        String getDenied = rawHttpGet(boundPort, host, null);
        check(
            getDenied.startsWith("HTTP/1.1 403")
                && getDenied.contains("access_denied")
                && hasHeaderIgnoreCase(getDenied, "connection: close")
                && hasHeaderIgnoreCase(getDenied, "x-frame-options: deny"),
            "non-whitelisted GET / rejected at entry with 403 + Connection: close");
        String postDenied =
            rawHttpPost(boundPort, host, "/api/login", "user=admin&password=" + password);
        check(
            postDenied.startsWith("HTTP/1.1 403")
                && postDenied.contains("access_denied")
                && hasHeaderIgnoreCase(postDenied, "connection: close"),
            "non-whitelisted POST /api/login rejected at entry with 403 + Connection: close");
      } finally {
        inFlight.release(48);
      }

      ExecutorService pool = Executors.newFixedThreadPool(8);
      try {
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
          final int idx = i;
          futures.add(
              pool.submit(
                  () -> {
                    check(
                        inFlight.availablePermits() == 48,
                        "inFlight permits unconsumed during non-whitelisted traffic");
                    return (idx % 2 == 0)
                        ? rawHttpGet(boundPort, host, null)
                        : rawHttpPost(
                            boundPort, host, "/api/login", "user=admin&password=" + password);
                  }));
        }
        for (Future<String> future : futures) {
          String resp = future.get(5, TimeUnit.SECONDS);
          check(
              resp.startsWith("HTTP/1.1 403")
                  && resp.contains("access_denied")
                  && hasHeaderIgnoreCase(resp, "connection: close"),
              "concurrent non-whitelisted request returns 403 + Connection: close");
        }
        check(inFlight.availablePermits() == 48, "inFlight permits remain 48 after burst");
      } finally {
        pool.shutdownNow();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyStaticQuotaIsolationAndCache(Database db, SessionManager sessions)
      throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      int port = plane.port();
      String host = "127.0.0.1:" + port;
      base = URI.create("http://" + host);

      Field contentField = AdminControlPlane.class.getDeclaredField("CONTENT");
      contentField.setAccessible(true);
      Map<String, String> contentMap = (Map<String, String>) contentField.get(null);

      Field assetsField = AdminControlPlane.class.getDeclaredField("staticAssets");
      assetsField.setAccessible(true);
      Map<String, byte[]> staticAssets = (Map<String, byte[]>) assetsField.get(plane);
      check(staticAssets.size() == 9, "startup static cache holds all 9 assets");
      check(staticAssets.keySet().equals(contentMap.keySet()), "static cache keys match CONTENT");
      for (var entry : staticAssets.entrySet()) {
        check(entry.getValue() != null && entry.getValue().length > 0, "cached asset non-empty: " + entry.getKey());
      }
      boolean unmodifiable = false;
      try {
        staticAssets.put("/evil", new byte[1]);
      } catch (UnsupportedOperationException expected) {
        unmodifiable = true;
      }
      check(unmodifiable, "static asset cache is immutable");
      for (String path : contentMap.keySet()) {
        var res = get(path, null, 200);
        check(!res.body().isEmpty(), "cached static HTTP GET 200: " + path);
      }

      Field inFlightField = AdminControlPlane.class.getDeclaredField("inFlight");
      inFlightField.setAccessible(true);
      Semaphore inFlight = (Semaphore) inFlightField.get(plane);

      Field unauthField = AdminControlPlane.class.getDeclaredField("unauthInFlight");
      unauthField.setAccessible(true);
      Semaphore unauthInFlight = (Semaphore) unauthField.get(plane);

      Field staticField = AdminControlPlane.class.getDeclaredField("staticInFlight");
      staticField.setAccessible(true);
      Semaphore staticInFlight = (Semaphore) staticField.get(plane);

      Field staticByIpField = AdminControlPlane.class.getDeclaredField("staticByIp");
      staticByIpField.setAccessible(true);
      ConcurrentHashMap<String, Integer> staticByIp =
          (ConcurrentHashMap<String, Integer>) staticByIpField.get(plane);

      var admin = login("admin", "SUPER_ADMIN");

      // 1. Per-IP static limit (MAX_STATIC_PER_IP = 4): unauth GET / returns 429, admin still 200.
      staticInFlight.acquire(4);
      inFlight.acquire(4);
      staticByIp.put("127.0.0.1", 4);
      try {
        String busyPerIp = rawHttpGet(port, host, null);
        check(
            busyPerIp.startsWith("HTTP/1.1 429")
                && busyPerIp.contains("\"error\":\"busy\"")
                && hasHeaderIgnoreCase(busyPerIp, "connection: close"),
            "unauth static GET over per-IP limit returns 429 busy");
        get("/api/session", admin, 200);
        get("/", admin, 200);
      } finally {
        staticByIp.remove("127.0.0.1");
        inFlight.release(4);
        staticInFlight.release(4);
      }
      check(rawHttpGet(port, host, null).startsWith("HTTP/1.1 200"), "unauth GET / recovers to 200");
      check(staticByIp.isEmpty(), "staticByIp cleaned up after static GET completes");

      // 2. Global static limit (8) + unauth dynamic limit (12) still leaves 28 inFlight slots for admin.
      staticInFlight.acquire(8);
      unauthInFlight.acquire(12);
      inFlight.acquire(20);
      try {
        check(inFlight.availablePermits() == 28, "admin retains 28 inFlight permits");
        String busyGlobal = rawHttpGet(port, host, null);
        check(
            busyGlobal.startsWith("HTTP/1.1 429")
                && busyGlobal.contains("\"error\":\"busy\"")
                && hasHeaderIgnoreCase(busyGlobal, "connection: close"),
            "unauth static GET over global limit returns 429 busy");
        get("/api/session", admin, 200);
      } finally {
        inFlight.release(20);
        unauthInFlight.release(12);
        staticInFlight.release(8);
      }

      // 3. Concurrent burst of unauth static GETs alongside authenticated admin API calls.
      ExecutorService pool = Executors.newFixedThreadPool(12);
      try {
        List<Future<Integer>> staticFutures = new ArrayList<>();
        List<Future<Integer>> adminFutures = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
          staticFutures.add(
              pool.submit(
                  () ->
                      CLIENT
                          .send(request("/", null).GET().build(), HttpResponse.BodyHandlers.ofString())
                          .statusCode()));
        }
        for (int i = 0; i < 4; i++) {
          adminFutures.add(
              pool.submit(
                  () ->
                      CLIENT
                          .send(
                              request("/api/session", admin).GET().build(),
                              HttpResponse.BodyHandlers.ofString())
                          .statusCode()));
        }
        for (Future<Integer> future : staticFutures) {
          int code = future.get(5, TimeUnit.SECONDS);
          check(code == 200 || code == 429, "concurrent static GET status 200 or 429: " + code);
        }
        for (Future<Integer> future : adminFutures) {
          int code = future.get(5, TimeUnit.SECONDS);
          check(code == 200, "concurrent admin /api/session stays 200: " + code);
        }
      } finally {
        pool.shutdownNow();
      }
      check(staticInFlight.availablePermits() == 8, "staticInFlight permits fully released");
      check(inFlight.availablePermits() == 48, "inFlight permits fully released");
      check(staticByIp.isEmpty(), "staticByIp empty after concurrent burst");
    } finally {
      base = savedBase;
    }
  }

  private static void verifyNonLoopbackConfiguredChild() throws Exception {
    String password = System.getenv("P9_ADMIN_PASSWORD");
    check(password != null && password.length() >= 18, "child password env");
    int port;
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = probe.getLocalPort();
    }
    System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
    System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
    System.setProperty("jfzr.p9.adminAllow", "127.0.0.1/32");
    System.setProperty("jfzr.p9.adminHost", "127.0.0.1");
    System.setProperty("jfzr.p9.adminSecureCookie", "true");
    var dir = Files.createTempDirectory("p9-nonloopback-");
    try (var db = new Database(dir.resolve("fixture.db").toString());
        var api = AdminControlPlane.configured(db, new SessionManager())) {
      check(api != null, "configured non-loopback started");
      int boundPort = api.port();
      String host = "127.0.0.1:" + boundPort;
      String spoofed = rawHttpGet(boundPort, "evil.attacker.example:" + boundPort, null);
      check(spoofed.startsWith("HTTP/1.1 403") && spoofed.contains("access_denied"), "spoofed host 403");
      String badOrigin =
          rawHttpGet(boundPort, host, "http://evil.attacker.example:" + boundPort);
      check(badOrigin.startsWith("HTTP/1.1 403"), "spoofed origin 403");
      String httpsOrigin = "https://" + host;
      String httpOrigin = "http://" + host;
      String evilHttpsOrigin = "https://evil.attacker.example:" + boundPort;
      String badHttpsOrigin = rawHttpGet(boundPort, host, evilHttpsOrigin);
      check(
          badHttpsOrigin.startsWith("HTTP/1.1 403") && badHttpsOrigin.contains("access_denied"),
          "cross-site https origin 403");
      String httpOriginGet = rawHttpGet(boundPort, host, httpOrigin);
      check(
          httpOriginGet.startsWith("HTTP/1.1 403") && httpOriginGet.contains("access_denied"),
          "secureCookie=true rejects http origin GET");
      String httpsOriginGet = rawHttpGet(boundPort, host, httpsOrigin);
      check(httpsOriginGet.startsWith("HTTP/1.1 200"), "secureCookie=true allows https origin GET");
      String valid = rawHttpGet(boundPort, host, null);
      check(valid.startsWith("HTTP/1.1 200"), "valid host 200");

      String loginBody = "user=admin&password=" + password;
      String httpsOriginLogin = rawHttpPost(boundPort, "/api/login", host, httpsOrigin, loginBody);
      check(
          httpsOriginLogin.startsWith("HTTP/1.1 200") && httpsOriginLogin.contains("; Secure"),
          "secureCookie=true allows https origin login with Secure cookie");
      String httpOriginLogin = rawHttpPost(boundPort, "/api/login", host, httpOrigin, loginBody);
      check(
          httpOriginLogin.startsWith("HTTP/1.1 403") && httpOriginLogin.contains("access_denied"),
          "secureCookie=true rejects http origin login");
      String evilHttpsOriginLogin =
          rawHttpPost(boundPort, "/api/login", host, evilHttpsOrigin, loginBody);
      check(
          evilHttpsOriginLogin.startsWith("HTTP/1.1 403")
              && evilHttpsOriginLogin.contains("access_denied"),
          "secureCookie=true rejects cross-site https origin login");

      base = URI.create("http://127.0.0.1:" + boundPort);
      post("/api/login", null, loginBody, httpOrigin, 403);
      post("/api/login", null, loginBody, evilHttpsOrigin, 403);
      var httpsLoginResp = post("/api/login", null, loginBody, httpsOrigin, 200);
      String httpsLoginCookie = httpsLoginResp.headers().firstValue("Set-Cookie").orElseThrow();
      check(httpsLoginCookie.contains("; Secure"), "secure cookie on https origin login");
      Matcher httpsCsrf = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(httpsLoginResp.body());
      check(httpsCsrf.find(), "child https origin csrf");
      var httpsLogoutResp =
          post(
              "/api/logout",
              new Account(httpsLoginCookie.split(";")[0], httpsCsrf.group(1)),
              "",
              httpsOrigin,
              200);
      String httpsLogoutCookie = httpsLogoutResp.headers().firstValue("Set-Cookie").orElseThrow();
      check(httpsLogoutCookie.contains("; Secure"), "secure cookie on https origin logout");

      var loginResp = post("/api/login", null, loginBody, 200);
      String loginCookie = loginResp.headers().firstValue("Set-Cookie").orElseThrow();
      check(loginCookie.contains("; Secure"), "secure cookie on login");
      Matcher csrf = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(loginResp.body());
      check(csrf.find(), "child csrf");
      var logoutResp =
          post("/api/logout", new Account(loginCookie.split(";")[0], csrf.group(1)), "", 200);
      String logoutCookie = logoutResp.headers().firstValue("Set-Cookie").orElseThrow();
      check(logoutCookie.contains("; Secure"), "secure cookie on logout");
    }
  }

  private static void verifyStandard443ReverseProxyChildProcess() throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var pb =
        new ProcessBuilder(
            javaBin,
            "-Xmx256m",
            "-cp",
            System.getProperty("java.class.path"),
            "AdminControlPlaneRegression",
            "--reverse-proxy-443-child");
    pb.environment().put("P9_ADMIN_PASSWORD", TEST_PASSWORD);
    pb.redirectErrorStream(true);
    Process child = pb.start();
    String output = new String(child.getInputStream().readAllBytes());
    int code = child.waitFor();
    check(code == 0, "reverse-proxy-443 child failed (" + code + "): " + output);
  }

  private static String extractSessionCookiePair(String rawResponse) {
    Matcher matcher = Pattern.compile("(?im)^set-cookie:\\s*(P9=[^;\\r\\n]+)").matcher(rawResponse);
    check(matcher.find(), "set-cookie P9 token present");
    return matcher.group(1);
  }

  private static void verifyStandard443ReverseProxyChild() throws Exception {
    String password = System.getenv("P9_ADMIN_PASSWORD");
    check(password != null && password.length() >= 18, "reverse proxy child password env");
    String loginBody = "user=admin&password=" + password;

    // 1. Loopback bind + adminSecureCookie=true + adminHost=admin.example.com
    int port1;
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port1 = probe.getLocalPort();
    }
    System.setProperty("jfzr.p9.adminPort", Integer.toString(port1));
    System.setProperty("jfzr.p9.adminBind", "127.0.0.1");
    System.clearProperty("jfzr.p9.adminAllow");
    System.setProperty("jfzr.p9.adminHost", "admin.example.com");
    System.setProperty("jfzr.p9.adminSecureCookie", "true");
    var dir1 = Files.createTempDirectory("p9-proxy443-loopback-");
    try (var db = new Database(dir1.resolve("fixture.db").toString());
        var api = AdminControlPlane.configured(db, new SessionManager())) {
      check(api != null, "loopback 443 control plane started");
      int boundPort = api.port();

      String unauthSession = rawHttpGet(boundPort, "/api/session", "127.0.0.1", null, null);
      check(
          unauthSession.startsWith("HTTP/1.1 401"),
          "secureCookie GET /api/session with Host: 127.0.0.1 passes host check (401, not 403)");
      for (String allowedHost :
          List.of(
              "127.0.0.1",
              "127.0.0.1:443",
              "localhost",
              "localhost:443",
              "admin.example.com",
              "admin.example.com:443")) {
        check(
            rawHttpGet(boundPort, allowedHost, null).startsWith("HTTP/1.1 200"),
            "loopback secureCookie accepts Host: " + allowedHost);
      }
      check(
          rawHttpGet(boundPort, "evil.example.com", null).startsWith("HTTP/1.1 403"),
          "loopback secureCookie rejects unauthorized Host");

      String ipLogin =
          rawHttpPost(boundPort, "127.0.0.1", "https://127.0.0.1", "/api/login", loginBody);
      check(
          ipLogin.startsWith("HTTP/1.1 200") && hasHeaderIgnoreCase(ipLogin, "; secure"),
          "POST /api/login with Host: 127.0.0.1 + Origin: https://127.0.0.1 succeeds with Secure cookie");

      String hostLogin =
          rawHttpPost(
              boundPort, "admin.example.com", "https://admin.example.com", "/api/login", loginBody);
      check(
          hostLogin.startsWith("HTTP/1.1 200") && hasHeaderIgnoreCase(hostLogin, "; secure"),
          "POST /api/login with Host: admin.example.com + Origin: https://admin.example.com succeeds");
      String cookiePair = extractSessionCookiePair(hostLogin);
      String authSession =
          rawHttpGet(boundPort, "/api/session", "admin.example.com", null, cookiePair);
      check(
          authSession.startsWith("HTTP/1.1 200") && authSession.contains("SUPER_ADMIN"),
          "authenticated GET /api/session with Host: admin.example.com succeeds");

      String host443Login =
          rawHttpPost(
              boundPort,
              "admin.example.com:443",
              "https://admin.example.com",
              "/api/login",
              loginBody);
      check(
          host443Login.startsWith("HTTP/1.1 200") && hasHeaderIgnoreCase(host443Login, "; secure"),
          "POST /api/login with Host: admin.example.com:443 + Origin: https://admin.example.com succeeds");

      check(
          rawHttpPost(
                  boundPort, "127.0.0.1", "https://evil.example.com", "/api/login", loginBody)
              .startsWith("HTTP/1.1 403"),
          "cross-origin https://evil.example.com rejected with 403");
      check(
          rawHttpPost(
                  boundPort,
                  "admin.example.com",
                  "http://admin.example.com",
                  "/api/login",
                  loginBody)
              .startsWith("HTTP/1.1 403"),
          "plaintext http origin rejected with 403");
      check(
          rawHttpPost(
                  boundPort,
                  "admin.example.com:443",
                  "https://admin.example.com:443",
                  "/api/login",
                  loginBody)
              .startsWith("HTTP/1.1 403"),
          "explicit :443 in Origin rejected with 403 after normalization");
    }

    // 2. Loopback bind + adminSecureCookie=true without adminHost
    int port2;
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port2 = probe.getLocalPort();
    }
    System.setProperty("jfzr.p9.adminPort", Integer.toString(port2));
    System.setProperty("jfzr.p9.adminBind", "127.0.0.1");
    System.clearProperty("jfzr.p9.adminHost");
    System.setProperty("jfzr.p9.adminSecureCookie", "true");
    var dir2 = Files.createTempDirectory("p9-proxy443-nohost-");
    try (var db = new Database(dir2.resolve("fixture.db").toString());
        var api = AdminControlPlane.configured(db, new SessionManager())) {
      check(api != null, "loopback 443 control plane without adminHost started");
      int boundPort = api.port();
      check(
          rawHttpGet(boundPort, "127.0.0.1", null).startsWith("HTTP/1.1 200"),
          "loopback without adminHost still allows Host: 127.0.0.1");
      check(
          rawHttpGet(boundPort, "admin.example.com", null).startsWith("HTTP/1.1 403"),
          "loopback without adminHost rejects unconfigured admin.example.com");
    }

    // 3. 0.0.0.0 bind + adminSecureCookie=true + adminHost=admin.example.com
    int port3;
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port3 = probe.getLocalPort();
    }
    System.setProperty("jfzr.p9.adminPort", Integer.toString(port3));
    System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
    System.setProperty("jfzr.p9.adminAllow", "127.0.0.1/32");
    System.setProperty("jfzr.p9.adminHost", "admin.example.com");
    System.setProperty("jfzr.p9.adminSecureCookie", "true");
    var dir3 = Files.createTempDirectory("p9-proxy443-wildcard-");
    try (var db = new Database(dir3.resolve("fixture.db").toString());
        var api = AdminControlPlane.configured(db, new SessionManager())) {
      check(api != null, "wildcard 443 control plane started");
      int boundPort = api.port();
      check(
          rawHttpGet(boundPort, "admin.example.com", null).startsWith("HTTP/1.1 200"),
          "0.0.0.0 secureCookie accepts portless adminHost");
      check(
          rawHttpPost(
                  boundPort, "127.0.0.1:443", "https://127.0.0.1", "/api/login", loginBody)
              .startsWith("HTTP/1.1 200"),
          "0.0.0.0 secureCookie accepts 127.0.0.1:443 + https://127.0.0.1");
      check(
          rawHttpGet(boundPort, "localhost", null).startsWith("HTTP/1.1 403"),
          "0.0.0.0 secureCookie rejects localhost");
    }
  }

  private static void verifySlowPostAndUnauthIpLimits(Database db, SessionManager sessions)
      throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    List<Socket> slowSockets = new ArrayList<>();
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      int port = plane.port();
      base = URI.create("http://127.0.0.1:" + port);
      var admin = login("admin", "SUPER_ADMIN");
      byte[] slowPost =
          ("POST /api/login HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "Content-Type: application/x-www-form-urlencoded\r\n"
                  + "Content-Length: 100\r\n"
                  + "\r\n")
              .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      for (int i = 0; i < 48; i++) {
        Socket sock = new Socket("127.0.0.1", port);
        sock.getOutputStream().write(slowPost);
        sock.getOutputStream().flush();
        slowSockets.add(sock);
      }
      Thread.sleep(200);
      long t0 = System.nanoTime();
      String probeResp = rawHttpGet(port, "127.0.0.1:" + port, null);
      long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
      check(probeResp.startsWith("HTTP/1.1 200") && elapsedMs < 2000L, "49th GET / 200 under 2s");
      get("/api/session", admin, 200);

      int rejected429 = 0;
      List<Socket> activeSlow = new ArrayList<>();
      for (Socket sock : slowSockets) {
        sock.setSoTimeout(300);
        try {
          var reader = new BufferedReader(new InputStreamReader(sock.getInputStream()));
          String line = reader.readLine();
          if (line != null && line.startsWith("HTTP/1.1 429")) {
            rejected429++;
          } else if (line != null) {
            throw new AssertionError("unexpected slow-POST response: " + line);
          }
        } catch (SocketTimeoutException stillHeld) {
          activeSlow.add(sock);
        }
      }
      check(rejected429 >= 44, "per-IP unauth limit rejects excess with 429: " + rejected429);
      check(activeSlow.size() <= 4, "at most 4 held slow-POSTs per IP: " + activeSlow.size());

      for (Socket sock : activeSlow) {
        sock.setSoTimeout(3500);
        int eof = sock.getInputStream().read();
        check(eof == -1, "slow-POST closed on read timeout");
      }
      Thread.sleep(150);
      login("admin", "SUPER_ADMIN");
    } finally {
      base = savedBase;
      for (Socket sock : slowSockets) {
        try {
          sock.close();
        } catch (IOException ignored) {
          // Best-effort cleanup of test sockets.
        }
      }
    }
  }

  private static Semaphore reflectSemaphore(AdminControlPlane plane, String fieldName)
      throws Exception {
    Field field = AdminControlPlane.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Semaphore) field.get(plane);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, Integer> reflectIpMap(
      AdminControlPlane plane, String fieldName) throws Exception {
    Field field = AdminControlPlane.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (ConcurrentHashMap<String, Integer>) field.get(plane);
  }

  private static AdminControlPlane newPlaneWithAllowCidr(
      Database db, SessionManager sessions, String allowCidr) throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    Class<?> rehearsalType = Class.forName("org.jfzr.admin.AdminControlPlane$Rehearsal");
    Constructor<AdminControlPlane> ctor =
        AdminControlPlane.class.getDeclaredConstructor(
            Database.class,
            SessionManager.class,
            int.class,
            Map.class,
            rehearsalType,
            SqliteWriteBatchEngine.class,
            boolean.class,
            String.class,
            String.class,
            String.class,
            boolean.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        db, sessions, 0, secrets, null, null, false, "127.0.0.1", allowCidr, null, false);
  }

  private static void verifyCidrEarlyRejectWithoutSlotConsumption(
      Database db, SessionManager sessions) throws Exception {
    try (var plane = newPlaneWithAllowCidr(db, sessions, "198.51.100.1/32")) {
      int boundPort = plane.port();
      Semaphore inFlight = reflectSemaphore(plane, "inFlight");
      Semaphore unauthInFlight = reflectSemaphore(plane, "unauthInFlight");
      Semaphore staticInFlight = reflectSemaphore(plane, "staticInFlight");

      String getResp = rawHttpGet(boundPort, "127.0.0.1:" + boundPort, null);
      check(
          getResp.startsWith("HTTP/1.1 403")
              && getResp.contains("access_denied")
              && getResp.toLowerCase(Locale.ROOT).contains("content-security-policy"),
          "non-CIDR GET / rejected 403 with security headers");
      String postResp =
          rawHttpPost(boundPort, "127.0.0.1:" + boundPort, "/api/login", "user=admin&password=x");
      check(
          postResp.startsWith("HTTP/1.1 403") && postResp.contains("access_denied"),
          "non-CIDR POST /api/login rejected 403");
      check(
          inFlight.availablePermits() == 48
              && unauthInFlight.availablePermits() == 12
              && staticInFlight.availablePermits() == 8,
          "non-CIDR rejection leaves all concurrency slots untouched");

      inFlight.acquire(48);
      unauthInFlight.acquire(12);
      staticInFlight.acquire(8);
      try {
        String getWhenFull = rawHttpGet(boundPort, "127.0.0.1:" + boundPort, null);
        check(
            getWhenFull.startsWith("HTTP/1.1 403") && getWhenFull.contains("access_denied"),
            "non-CIDR GET / still returns 403 when all buckets saturated");
        String postWhenFull =
            rawHttpPost(
                boundPort, "127.0.0.1:" + boundPort, "/api/login", "user=admin&password=x");
        check(
            postWhenFull.startsWith("HTTP/1.1 403") && postWhenFull.contains("access_denied"),
            "non-CIDR POST /api/login still returns 403 when all buckets saturated");
      } finally {
        staticInFlight.release(8);
        unauthInFlight.release(12);
        inFlight.release(48);
      }
    }
  }

  private static void verifyStaticUnauthPerIpAndTotalQuotas(
      Database db, SessionManager sessions) throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      var admin = login("admin", "SUPER_ADMIN");
      Semaphore inFlight = reflectSemaphore(plane, "inFlight");
      Semaphore unauthInFlight = reflectSemaphore(plane, "unauthInFlight");
      Semaphore staticInFlight = reflectSemaphore(plane, "staticInFlight");
      ConcurrentHashMap<String, Integer> staticByIp = reflectIpMap(plane, "staticByIp");

      // 1. Per-IP static unauth quota (4/IP): 5th unauthenticated GET /app.js gets 429 busy.
      staticInFlight.acquire(4);
      staticByIp.put("127.0.0.1", 4);
      try {
        var blocked = get("/app.js", null, 429);
        check(blocked.body().contains("busy"), "5th unauth GET /app.js returns busy");
        check(inFlight.availablePermits() == 48, "429 static rejection consumes no inFlight slot");
        get("/app.js", admin, 200);
      } finally {
        staticByIp.remove("127.0.0.1");
        staticInFlight.release(4);
      }
      get("/app.js", null, 200);

      // 2. All 8 static + 12 unauth slots full: unauth gets 429, admin still gets 200.
      staticInFlight.acquire(8);
      unauthInFlight.acquire(12);
      inFlight.acquire(20);
      try {
        var unauthStatic = get("/", null, 429);
        check(unauthStatic.body().contains("busy"), "unauth GET / busy when static bucket full");
        var unauthApi = post("/api/login", null, "user=admin&password=" + TEST_PASSWORD, 429);
        check(unauthApi.body().contains("busy"), "unauth POST /api/login busy when api bucket full");
        get("/api/session", admin, 200);
        get("/", admin, 200);
      } finally {
        inFlight.release(20);
        unauthInFlight.release(12);
        staticInFlight.release(8);
      }
    } finally {
      base = savedBase;
    }
  }

  private static HttpResponse<InputStream> openEventStream(Account account) throws Exception {
    return CLIENT.send(
        request("/api/events", account).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
  }

  private static String readFirstSseLine(InputStream stream) throws IOException {
    var reader = new BufferedReader(new InputStreamReader(stream));
    return reader.readLine();
  }

  private static String extractRowsJson(String body) {
    var matcher = Pattern.compile("\"rows\":(\\[[^\\]]*\\])").matcher(body);
    check(matcher.find(), "rows array in response");
    return matcher.group(1);
  }

  private static void verifyBackupsCache(Database db, Account admin) throws Exception {
    long startNanos = System.nanoTime();
    String firstRows = extractRowsJson(get("/api/view?view=backups", admin, 200).body());
    String secondRows = extractRowsJson(get("/api/view?view=backups", admin, 200).body());
    check(firstRows.equals(secondRows), "backups view returns consistent cached snapshot");

    Path guardDir = db.file().resolveSibling(db.file().getFileName() + ".guard");
    byte[] content = "cached-ttl-probe\n".getBytes();
    String hash = AdminSupport.sha(new String(content));
    String probeName = "9999999999999999-" + hash + ".idx";
    Path probeFile = guardDir.resolve(probeName);
    Files.write(probeFile, content);
    try {
      String cachedRows = extractRowsJson(get("/api/view?view=backups", admin, 200).body());
      check(cachedRows.equals(firstRows), "backups cache reuses snapshot within 5s TTL");
      check(!cachedRows.contains(probeName), "new backup hidden until 5s TTL expires");

      long remainingMillis = Math.max(0L, 5200L - (System.nanoTime() - startNanos) / 1_000_000L);
      if (remainingMillis > 0) {
        Thread.sleep(remainingMillis);
      }
      String refreshedRows = extractRowsJson(get("/api/view?view=backups", admin, 200).body());
      check(refreshedRows.contains(probeName), "backups cache refreshes after 5s TTL");
    } finally {
      Files.deleteIfExists(probeFile);
    }
  }

  private static void verifyLoginAuditFailureDoesNotLeakCookieOrSession(SessionManager sessions)
      throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    Path dir = Files.createTempDirectory("p9-login-audit-fail-");
    URI savedBase = base;
    try (var writeDb = new Database(dir.resolve("write-fixture.db").toString());
        var plane = new AdminControlPlane(writeDb, sessions, 0, secrets, true)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      Map<String, Object> active = activeSessions(plane);

      var baseline = login("admin", "SUPER_ADMIN");
      get("/api/session", baseline, 200);
      int beforeActiveCount = active.size();
      check(beforeActiveCount == 1, "baseline write-mode login creates 1 active session");

      Field engineField = AdminControlPlane.class.getDeclaredField("engine");
      engineField.setAccessible(true);
      SqliteWriteBatchEngine engine = (SqliteWriteBatchEngine) engineField.get(plane);
      engine.close();

      var failedLogin = post("/api/login", null, "user=admin&password=" + TEST_PASSWORD, 500);
      check(
          failedLogin.headers().allValues("Set-Cookie").isEmpty(),
          "failed login audit must not emit Set-Cookie header");
      check(
          active.size() == beforeActiveCount,
          "failed login audit must revoke newly issued session, expected "
              + beforeActiveCount
              + " got "
              + active.size());
    } finally {
      base = savedBase;
      deleteTree(dir);
    }
  }

  @SuppressWarnings("unchecked")
  private static void shiftThrottleWindowBackward(Object throttle, long deltaNs) throws Exception {
    Field lockField = throttle.getClass().getDeclaredField("lock");
    lockField.setAccessible(true);
    Object lock = lockField.get(throttle);
    Field globalTimesField = throttle.getClass().getDeclaredField("globalTimes");
    globalTimesField.setAccessible(true);
    Field bySubjectField = throttle.getClass().getDeclaredField("bySubject");
    bySubjectField.setAccessible(true);
    synchronized (lock) {
      ArrayDeque<Long> globalTimes = (ArrayDeque<Long>) globalTimesField.get(throttle);
      shiftDequeBackward(globalTimes, deltaNs);
      Map<String, Object> bySubject = (Map<String, Object>) bySubjectField.get(throttle);
      for (Object subjectWindow : bySubject.values()) {
        Field timesField = subjectWindow.getClass().getDeclaredField("times");
        timesField.setAccessible(true);
        shiftDequeBackward((ArrayDeque<Long>) timesField.get(subjectWindow), deltaNs);
      }
    }
  }

  private static void shiftDequeBackward(ArrayDeque<Long> deque, long deltaNs) {
    int size = deque.size();
    for (int i = 0; i < size; i++) {
      deque.addLast(deque.removeFirst() - deltaNs);
    }
  }

  private static void verifyReadOnlyDenialThrottleIsolationAndSuppressed(
      Database db, SessionManager sessions) throws Exception {
    var secrets = new HashMap<String, char[]>();
    for (var name : List.of("admin", "operator", "viewer")) {
      secrets.put(name, TEST_PASSWORD.toCharArray());
    }
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      var viewer = login("viewer", "VIEWER");
      var admin = login("admin", "SUPER_ADMIN");

      // Flood 40 varying-path 401 probes and 40 varying-user login failures.
      for (int i = 0; i < 40; i++) {
        get("/api/probe/" + i, null, 401);
      }
      for (int i = 0; i < 40; i++) {
        var resp =
            CLIENT.send(
                request("/api/login", null)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "user=ro_probe_" + i + "&password=WrongPassword123!"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        check(
            resp.statusCode() == 401 || resp.statusCode() == 429,
            "read-only login flood returns 401 or 429 at i=" + i + " got=" + resp.statusCode());
      }

      // Authenticated VIEWER restricted view 403 must still be recorded in ConsoleData.
      get("/api/view?view=characters", viewer, 403);
      String auditAfterFlood = get("/api/view?view=audit", admin, 200).body();
      check(
          auditAfterFlood.contains("\"actor\":\"viewer\"")
              && auditAfterFlood.contains("\"event\":\"access_denied\"")
              && auditAfterFlood.contains("\"target\":\"view:characters:403\""),
          "read-only audit records VIEWER 403 despite unauth flood");
      int probeRows = countOccurrences(auditAfterFlood, "\"target\":\"/api/probe/");
      check(
          probeRows >= 1 && probeRows <= 3,
          "read-only 40 varying-path probes converged to <= 3 rows, got=" + probeRows);

      // Advance readOnlyUnauthThrottle window past 60s and verify suppressed > 0 is emitted.
      Field dataField = AdminControlPlane.class.getDeclaredField("data");
      dataField.setAccessible(true);
      Object consoleData = dataField.get(plane);
      Field unauthThrottleField = consoleData.getClass().getDeclaredField("readOnlyUnauthThrottle");
      unauthThrottleField.setAccessible(true);
      shiftThrottleWindowBackward(unauthThrottleField.get(consoleData), 61_000_000_000L);

      get("/api/probe/after_window", null, 401);
      String auditAfterWindow = get("/api/view?view=audit", admin, 200).body();
      check(
          auditAfterWindow.contains("\"target\":\"/api/probe/after_window:401\""),
          "read-only audit records post-window probe");
      Matcher suppressedMatcher = Pattern.compile("\"suppressed\":([1-9][0-9]*)").matcher(auditAfterWindow);
      check(
          suppressedMatcher.find() && Long.parseLong(suppressedMatcher.group(1)) >= 37L,
          "read-only audit emits suppressed > 0 after window recovery: " + auditAfterWindow);
    } finally {
      base = savedBase;
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void verifyReadOnlyBansActiveFilter(SessionManager sessions) throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    secrets.put("viewer", TEST_PASSWORD.toCharArray());
    Path tempDir = Files.createTempDirectory("p9-readonly-bans-");
    URI savedBase = base;
    try (var tempDb = new Database(tempDir.resolve("bans.db").toString())) {
      try (var conn = tempDb.open()) {
        org.jfzr.fairplay.FairPlayBanStore.ensureSchema(conn);
        org.jfzr.fairplay.FairPlayBanStore.ban(
            conn, "ACCOUNT", "active_target", 3600, "active_ban_reason", "admin");
        long inactiveId =
            org.jfzr.fairplay.FairPlayBanStore.ban(
                conn, "ACCOUNT", "inactive_target", 3600, "inactive_ban_reason", "admin");
        check(
            org.jfzr.fairplay.FairPlayBanStore.unban(conn, inactiveId, "admin"),
            "seed inactive ban");
      }

      try (var plane = new AdminControlPlane(tempDb, sessions, 0, secrets)) {
        base = URI.create("http://127.0.0.1:" + plane.port());
        var admin = login("admin", "SUPER_ADMIN");
        var viewer = login("viewer", "VIEWER");

        get("/api/view?view=bans&active=true", viewer, 403);

        String activeOnlyBody = get("/api/view?view=bans&active=true", admin, 200).body();
        check(
            activeOnlyBody.contains("\"target_value\":\"active_target\"")
                && !activeOnlyBody.contains("\"target_value\":\"inactive_target\"")
                && countOccurrences(activeOnlyBody, "\"target_value\":") == 1,
            "read-only bans active=true returns only active ban");

        String allBody = get("/api/view?view=bans&active=false", admin, 200).body();
        check(
            allBody.contains("\"target_value\":\"active_target\"")
                && allBody.contains("\"target_value\":\"inactive_target\"")
                && countOccurrences(allBody, "\"target_value\":") == 2,
            "read-only bans active=false returns both active and inactive bans");

        String defaultBody = get("/api/view?view=bans", admin, 200).body();
        check(
            countOccurrences(defaultBody, "\"target_value\":") == 2,
            "read-only bans without active param defaults to all bans");

        String invalidBody = get("/api/view?view=bans&active=invalid", admin, 200).body();
        check(
            countOccurrences(invalidBody, "\"target_value\":") == 2,
            "read-only bans invalid active param defaults to all bans");
      }
    } finally {
      base = savedBase;
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyBackupsRotationResilience(SessionManager sessions) throws Exception {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    Path tempDir = Files.createTempDirectory("p9-backups-rotate-");
    URI savedBase = base;
    try (var tempDb = new Database(tempDir.resolve("backups.db").toString())) {
      Path guardDir = tempDb.file().resolveSibling(tempDb.file().getFileName() + ".guard");
      Files.createDirectories(guardDir);

      byte[] keepBytes = "stable-manifest-payload\n".getBytes();
      String keepHash = AdminSupport.sha(new String(keepBytes));
      String keepName = "0000000000000001-" + keepHash + ".idx";
      Path keepFile = guardDir.resolve(keepName);
      Files.write(keepFile, keepBytes);

      try (var plane = new AdminControlPlane(tempDb, sessions, 0, secrets)) {
        base = URI.create("http://127.0.0.1:" + plane.port());
        var admin = login("admin", "SUPER_ADMIN");

        Field dataField = AdminControlPlane.class.getDeclaredField("data");
        dataField.setAccessible(true);
        Object consoleData = dataField.get(plane);
        Method scanMethod = consoleData.getClass().getDeclaredMethod("scanBackups");
        scanMethod.setAccessible(true);

        var stop = new java.util.concurrent.atomic.AtomicBoolean(false);
        var writerError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        byte[] transientBytes = "rotating-manifest-payload\n".getBytes();
        String transientHash = AdminSupport.sha(new String(transientBytes));
        Thread rotator =
            new Thread(
                () -> {
                  try {
                    long seq = 2L;
                    while (!stop.get()) {
                      List<Path> created = new ArrayList<>();
                      for (int i = 0; i < 8; i++) {
                        String name =
                            String.format("%016d-%s.idx", seq++, transientHash);
                        Path p = guardDir.resolve(name);
                        Files.write(p, transientBytes);
                        created.add(p);
                      }
                      for (Path p : created) {
                        Files.deleteIfExists(p);
                      }
                    }
                  } catch (Throwable t) {
                    writerError.set(t);
                  }
                },
                "backup-rotation-sim");
        rotator.start();
        try {
          for (int i = 0; i < 200; i++) {
            List<Map<String, Object>> rows =
                (List<Map<String, Object>>) scanMethod.invoke(consoleData);
            boolean sawKeep =
                rows.stream()
                    .anyMatch(
                        row ->
                            keepName.equals(row.get("manifest"))
                                && Boolean.TRUE.equals(row.get("indexVerified"))
                                && Long.valueOf(keepBytes.length).equals(row.get("size")));
            check(sawKeep, "scanBackups retains valid manifest during concurrent rotation");
          }
        } finally {
          stop.set(true);
          rotator.join(5000);
        }
        check(writerError.get() == null, "rotation simulator finished cleanly");

        String httpBody = get("/api/view?view=backups", admin, 200).body();
        check(
            httpBody.contains(keepName) && httpBody.contains("\"size\":" + keepBytes.length),
            "backups endpoint returns 200 and valid manifest after rotation");
      }

      // Also verify removing the .guard directory returns HTTP 200 with empty rows (not 500).
      try (var stream = Files.list(guardDir)) {
        for (Path p : stream.toList()) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(guardDir);
      var emptySecrets = new HashMap<String, char[]>();
      emptySecrets.put("admin", TEST_PASSWORD.toCharArray());
      try (var plane = new AdminControlPlane(tempDb, sessions, 0, emptySecrets)) {
        base = URI.create("http://127.0.0.1:" + plane.port());
        var admin = login("admin", "SUPER_ADMIN");
        String emptyBody = get("/api/view?view=backups", admin, 200).body();
        check(
            emptyBody.contains("\"rows\":[]"),
            "backups endpoint returns 200 with empty rows when .guard directory is removed");
      }
    } finally {
      base = savedBase;
    }
  }

  private static void verifyAuthRbacCategoryAndRoleQuotaIsolation(
      Database db, SessionManager sessions) throws Exception {
    verifyRbacCategoryAndRoleThrottleUnits();
    verifyAuthRbacCrossRoleFloodPersistence(sessions);
    verifyReadOnlyAuthRbacCrossRoleFloodIsolation(db, sessions);
  }

  private static void verifyRbacCategoryAndRoleThrottleUnits() throws Exception {
    Class<?> gmOps = Class.forName("org.jfzr.admin.GmDataOperations");
    Method rbacCategory = gmOps.getDeclaredMethod("rbacCategory", String.class);
    rbacCategory.setAccessible(true);
    check("view_denied".equals(rbacCategory.invoke(null, "view:flood_0")), "view:* -> view_denied");
    check("post_route_denied".equals(rbacCategory.invoke(null, "/api/evil")), "/* -> post_route_denied");
    check("gm_action_denied".equals(rbacCategory.invoke(null, "edit_character")), "edit_character -> gm_action_denied");
    check("gm_action_denied".equals(rbacCategory.invoke(null, "rollback")), "rollback -> gm_action_denied");
    check("other_rbac".equals(rbacCategory.invoke(null, (Object) null)), "null -> other_rbac");
    check("other_rbac".equals(rbacCategory.invoke(null, "")), "empty -> other_rbac");
    check("other_rbac".equals(rbacCategory.invoke(null, "   ")), "blank -> other_rbac");
    check("other_rbac".equals(rbacCategory.invoke(null, "custom_flood_1")), "unknown -> other_rbac");

    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object viewerRole = Enum.valueOf(roleClass.asSubclass(Enum.class), "VIEWER");
    Object operatorRole = Enum.valueOf(roleClass.asSubclass(Enum.class), "GM_OPERATOR");
    Object superAdminRole = Enum.valueOf(roleClass.asSubclass(Enum.class), "SUPER_ADMIN");

    Class<?> throttleClass = Class.forName("org.jfzr.admin.GmDataOperations$DeniedAuditThrottle");
    Constructor<?> ctor = throttleClass.getDeclaredConstructor(int.class, int.class);
    ctor.setAccessible(true);
    Object throttle = ctor.newInstance(10, 60);
    Method acquireByRole =
        throttleClass.getDeclaredMethod("acquire", roleClass, String.class, long.class);
    acquireByRole.setAccessible(true);

    long nowNs = 1_000_000_000L;
    for (int actorIdx = 0; actorIdx < 6; actorIdx++) {
      for (int i = 0; i < 10; i++) {
        long res =
            (long) acquireByRole.invoke(throttle, viewerRole, "viewer_" + actorIdx + ":view_denied:403", nowNs);
        check(res >= 0L, "VIEWER quota should allow up to 60 total denials across actors");
      }
    }
    long viewerOverflow = (long) acquireByRole.invoke(throttle, viewerRole, "viewer_extra:view_denied:403", nowNs);
    check(viewerOverflow < 0L, "VIEWER 61st denial must be throttled");
    long nullRoleFallback = (long) acquireByRole.invoke(throttle, null, "unknown_actor:other_rbac:403", nowNs);
    check(nullRoleFallback < 0L, "null role must fall back to saturated VIEWER quota pool");

    long opAllowed = (long) acquireByRole.invoke(throttle, operatorRole, "operator:gm_action_denied:403", nowNs);
    check(opAllowed >= 0L, "GM_OPERATOR quota pool must remain isolated from VIEWER flood");
    long adminAllowed = (long) acquireByRole.invoke(throttle, superAdminRole, "admin:post_route_denied:403", nowNs);
    check(adminAllowed >= 0L, "SUPER_ADMIN quota pool must remain isolated from VIEWER flood");
  }

  private static void verifyAuthRbacCrossRoleFloodPersistence(SessionManager sessions)
      throws Exception {
    var secrets = new HashMap<String, char[]>();
    for (var name : List.of("admin", "operator", "viewer")) {
      secrets.put(name, TEST_PASSWORD.toCharArray());
    }
    Path dir = Files.createTempDirectory("p9-rbac-role-quota-rw-");
    URI savedBase = base;
    try (var writeDb = new Database(dir.resolve("rbac-flood.db").toString());
        var plane = new AdminControlPlane(writeDb, sessions, 0, secrets, true)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      var viewer = login("viewer", "VIEWER");
      var operator = login("operator", "GM_OPERATOR");

      for (int i = 0; i < 60; i++) {
        get("/api/view?view=flood_" + i, viewer, 403);
      }

      post("/api/gm", operator, "action=edit_character&character_id=1&level=99", 403);
      get("/api/view?view=inspect&manifest=missing", operator, 403);

      try (var conn = writeDb.open()) {
        long viewerFloodRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE action='access_denied' AND actor='viewer' AND target LIKE 'view:flood_%:403'");
        check(
            viewerFloodRows == 10L,
            "VIEWER 60 distinct view=flood_i denials must converge to 10 rows, got=" + viewerFloodRows);
        long opEditRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE action='access_denied' AND actor='operator' AND role='GM_OPERATOR' "
                    + "AND target='edit_character:403'");
        check(opEditRows == 1L, "GM_OPERATOR edit_character 403 audit must persist after VIEWER flood");
        long opInspectRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE action='access_denied' AND actor='operator' AND role='GM_OPERATOR' "
                    + "AND target='view:inspect:403'");
        check(opInspectRows == 1L, "GM_OPERATOR view:inspect 403 audit must persist after VIEWER flood");
        check(LiveGmOperator.verifyAuditChain(conn), "audit chain remains valid after RBAC flood test");
      }
    } finally {
      base = savedBase;
      deleteTree(dir);
    }
  }

  private static void verifyReadOnlyAuthRbacCrossRoleFloodIsolation(
      Database db, SessionManager sessions) throws Exception {
    var secrets = new HashMap<String, char[]>();
    for (var name : List.of("admin", "operator", "viewer")) {
      secrets.put(name, TEST_PASSWORD.toCharArray());
    }
    URI savedBase = base;
    try (var plane = new AdminControlPlane(db, sessions, 0, secrets)) {
      base = URI.create("http://127.0.0.1:" + plane.port());
      var viewer = login("viewer", "VIEWER");
      var operator = login("operator", "GM_OPERATOR");
      var admin = login("admin", "SUPER_ADMIN");

      for (int i = 0; i < 60; i++) {
        get("/api/view?view=flood_" + i, viewer, 403);
      }
      get("/api/view?view=inspect&manifest=missing", operator, 403);

      String auditBody = get("/api/view?view=audit", admin, 200).body();
      int viewerFloodCount = countOccurrences(auditBody, "\"target\":\"view:flood_");
      check(
          viewerFloodCount == 10,
          "read-only VIEWER 60 distinct view=flood_i denials must converge to 10 rows, got="
              + viewerFloodCount);
      check(
          auditBody.contains("\"actor\":\"operator\"")
              && auditBody.contains("\"event\":\"access_denied\"")
              && auditBody.contains("\"target\":\"view:inspect:403\""),
          "read-only GM_OPERATOR 403 audit must be recorded after VIEWER flood");
    } finally {
      base = savedBase;
    }
  }
}
