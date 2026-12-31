import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jfzr.ServerEntry;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Subprocess adversarial regression for early JDK HttpServer timeout initialization.
 *
 * <p>Verifies: (1) Slowloris header timeout (~5s) still closes incomplete connections even when an
 * earlier HttpServer.create() (simulating LauncherApi) runs before AdminControlPlane; (2) explicit
 * -Dsun.net.httpserver.maxReqTime / maxRspTime values are preserved; (3) non-positive timeout
 * overrides trigger clear WARN logs on AdminControlPlane startup; (4) ServerEntry/Bootstrap main
 * entrypoints pre-initialize timeouts before failing closed on invalid CLI args.
 */
public final class AdminHttpTimeoutInitRaceRegression {
  private static final String MAX_REQ_PROP = "sun.net.httpserver.maxReqTime";
  private static final String MAX_RSP_PROP = "sun.net.httpserver.maxRspTime";
  private static int assertions;

  private AdminHttpTimeoutInitRaceRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 1) {
      switch (args[0]) {
        case "--child-slowloris" -> runSlowlorisChild();
        case "--child-override" -> runOverrideChild();
        case "--child-warn" -> runWarnChild();
        case "--child-entrypoints" -> runEntrypointsChild();
        default -> throw new IllegalArgumentException("Unknown child mode: " + args[0]);
      }
      return;
    }

    String slowlorisOut = runChild("--child-slowloris", List.of());
    check(slowlorisOut.contains("CHILD_SLOWLORIS_OK"), "slowloris child marker:\n" + slowlorisOut);

    String overrideOut =
        runChild("--child-override", List.of("-D" + MAX_REQ_PROP + "=12", "-D" + MAX_RSP_PROP + "=900"));
    check(overrideOut.contains("CHILD_OVERRIDE_OK"), "override child marker:\n" + overrideOut);

    String warnOut =
        runChild("--child-warn", List.of("-D" + MAX_REQ_PROP + "=-1", "-D" + MAX_RSP_PROP + "=0"));
    check(warnOut.contains("CHILD_WARN_OK"), "warn child marker:\n" + warnOut);
    check(
        warnOut.contains("Admin HTTP timeout protection disabled")
            && warnOut.contains(MAX_REQ_PROP + "=-1")
            && warnOut.contains(MAX_RSP_PROP + "=0"),
        "expected WARN log for disabled timeouts:\n" + warnOut);

    String entryOut = runChild("--child-entrypoints", List.of());
    check(entryOut.contains("CHILD_ENTRYPOINTS_OK"), "entrypoints child marker:\n" + entryOut);

    System.out.println(
        "PASS AdminHttpTimeoutInitRaceRegression (" + assertions + " parent assertions)");
  }

  private static String runChild(String mode, List<String> extraJvmArgs) throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    List<String> cmd = new ArrayList<>();
    cmd.add(javaBin);
    cmd.add("-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
    cmd.add("-Djfzr.p9.adminTest=true");
    cmd.addAll(extraJvmArgs);
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(AdminHttpTimeoutInitRaceRegression.class.getName());
    cmd.add(mode);

    Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    boolean finished = proc.waitFor(20, TimeUnit.SECONDS);
    if (!finished) {
      proc.destroyForcibly();
      throw new AssertionError("Child timed out for " + mode + ":\n" + output);
    }
    check(proc.exitValue() == 0, "Child " + mode + " exit=" + proc.exitValue() + ":\n" + output);
    return output;
  }

  private static void runSlowlorisChild() throws Exception {
    check(System.getProperty(MAX_REQ_PROP) == null, "child starts without maxReqTime");
    check(System.getProperty(MAX_RSP_PROP) == null, "child starts without maxRspTime");

    // Simulate ServerListenerRun.start() initializing timeouts before LauncherApi.
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    check("5".equals(System.getProperty(MAX_REQ_PROP)), "maxReqTime initialized to 5");
    check("600".equals(System.getProperty(MAX_RSP_PROP)), "maxRspTime initialized to 600");

    // Simulate LauncherApi calling HttpServer.create() before AdminControlPlane.
    HttpServer launcherStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
    launcherStub.start();
    Path dir = Files.createTempDirectory("p9-slowloris-race-");
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", UUID.randomUUID().toString().toCharArray());
    try (var db = new Database(dir.resolve("fixture.db").toString());
        var plane = new AdminControlPlane(db, new SessionManager(), 0, secrets)) {
      int port = plane.port();
      long elapsedMs = probeSlowlorisDisconnectMs(port);
      check(elapsedMs <= 8000L, "Slowloris closed within 8s, elapsedMs=" + elapsedMs);
      System.out.println("CHILD_SLOWLORIS_OK elapsedMs=" + elapsedMs);
    } finally {
      launcherStub.stop(0);
      deleteRecursively(dir);
    }
  }

  private static long probeSlowlorisDisconnectMs(int port) throws Exception {
    long startNanos = System.nanoTime();
    try (Socket sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(8000);
      byte[] incompleteHeaders =
          ("GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n")
              .getBytes(StandardCharsets.US_ASCII);
      sock.getOutputStream().write(incompleteHeaders);
      sock.getOutputStream().flush();
      try {
        int read = sock.getInputStream().read();
        check(read == -1, "expected EOF on Slowloris timeout, got byte=" + read);
      } catch (SocketException resetByServer) {
        // Server resetting the incomplete TCP connection is also an active disconnect.
      } catch (SocketTimeoutException stillAlive) {
        throw new AssertionError("Slowloris connection stayed alive past 8000ms", stillAlive);
      }
    }
    return (System.nanoTime() - startNanos) / 1_000_000L;
  }

  private static void runOverrideChild() {
    check("12".equals(System.getProperty(MAX_REQ_PROP)), "pre-set maxReqTime=12");
    check("900".equals(System.getProperty(MAX_RSP_PROP)), "pre-set maxRspTime=900");
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    check("12".equals(System.getProperty(MAX_REQ_PROP)), "preserved maxReqTime=12");
    check("900".equals(System.getProperty(MAX_RSP_PROP)), "preserved maxRspTime=900");
    System.out.println("CHILD_OVERRIDE_OK");
  }

  private static void runWarnChild() throws Exception {
    Path dir = Files.createTempDirectory("p9-timeout-warn-");
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", UUID.randomUUID().toString().toCharArray());
    try (var db = new Database(dir.resolve("fixture.db").toString());
        var plane = new AdminControlPlane(db, new SessionManager(), 0, secrets)) {
      check(plane.port() > 0, "admin plane bound");
      check("-1".equals(System.getProperty(MAX_REQ_PROP)), "preserved maxReqTime=-1");
      check("0".equals(System.getProperty(MAX_RSP_PROP)), "preserved maxRspTime=0");
      System.out.println("CHILD_WARN_OK");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void runEntrypointsChild() throws Exception {
    check(System.getProperty(MAX_REQ_PROP) == null, "entrypoints child starts unset");
    check(System.getProperty(MAX_RSP_PROP) == null, "entrypoints child starts unset");
    boolean rejected = false;
    try {
      ServerEntry.main(new String[] {"--unknown-early-init-probe"});
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, "ServerEntry rejects unknown CLI arg");
    check("5".equals(System.getProperty(MAX_REQ_PROP)), "ServerEntry initialized maxReqTime=5");
    check("600".equals(System.getProperty(MAX_RSP_PROP)), "ServerEntry initialized maxRspTime=600");
    System.out.println("CHILD_ENTRYPOINTS_OK");
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
