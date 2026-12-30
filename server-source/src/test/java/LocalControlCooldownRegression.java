import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Targeted regression tests for LocalControl bounded cooldown backoff and periodic WARNING summaries. */
public final class LocalControlCooldownRegression {

  private static final String INVALID_PAYLOAD = "PING secret-invalid-probe-token-9999\n";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("local-control-cooldown-");
    try {
      verifyTwelveInvalidAttemptsBackoffAndSummaryLogs(tempDir);
      verifyValidPingAndStopNotStarvedByConcurrentBackoff(tempDir);
      verifyCloseInterruptsActiveBackoffPromptly(tempDir);
      System.out.println("LocalControlCooldownRegression PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyTwelveInvalidAttemptsBackoffAndSummaryLogs(Path root) throws Exception {
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    List<String> warnings = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record != null && record.getLevel().intValue() >= Level.WARNING.intValue()) {
              String msg = record.getMessage();
              Object[] params = record.getParameters();
              if (params != null && params.length > 0) {
                msg = MessageFormat.format(msg, params);
              }
              warnings.add(msg);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("cooldown-summary.json");
      Constructor<?> ctor =
          Class.forName("org.jfzr.LocalControl")
              .getDeclaredConstructor(String.class, Runnable.class, long.class);
      ctor.setAccessible(true);
      // 600ms summary interval: attempts 9 & 10 (~250ms each) are suppressed, attempt 11 emits summary.
      try (var control = (AutoCloseable) ctor.newInstance(state.toString(), (Runnable) () -> {}, 600L)) {
        ControlEndpoint endpoint = readEndpoint(state);
        long startNanos = System.nanoTime();
        for (int i = 0; i < 12; i++) {
          String reply = send(endpoint.port(), INVALID_PAYLOAD);
          if (!"DENIED".equals(reply)) {
            throw new AssertionError("Attempt " + (i + 1) + " expected DENIED, got: " + reply);
          }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (elapsedMs < 1500L) {
          throw new AssertionError(
              "12 invalid attempts completed too quickly (" + elapsedMs + "ms); backoff not enforced");
        }

        boolean sawConsecutive8 = false;
        boolean sawSummaryWithSuppressed = false;
        Pattern cooldown8000 = Pattern.compile("cooldownMs=8,?000");
        for (String warning : warnings) {
          if (warning.contains(endpoint.token()) || warning.contains("secret-invalid-probe-token-9999")) {
            throw new AssertionError("Auth warning leaked secret token or payload: " + warning);
          }
          if (warning.contains("consecutive=8") && cooldown8000.matcher(warning).find()) {
            sawConsecutive8 = true;
          }
          if (warning.contains("consecutive=8")
              && warning.contains("suppressed=")
              && cooldown8000.matcher(warning).find()) {
            Matcher m = Pattern.compile("suppressed=(\\d+)").matcher(warning);
            if (m.find() && Integer.parseInt(m.group(1)) >= 1) {
              sawSummaryWithSuppressed = true;
            }
          }
        }
        if (!sawConsecutive8) {
          throw new AssertionError("Missing WARNING for consecutive=8; warnings=" + warnings);
        }
        if (!sawSummaryWithSuppressed) {
          throw new AssertionError(
              "Missing periodic WARNING summary with suppressed>=1 after streak 8; warnings=" + warnings);
        }

        // Valid PING must still bypass cooldown and reset failure state.
        long pingStart = System.nanoTime();
        String pingReply = send(endpoint.port(), "PING " + endpoint.token() + "\n");
        long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
        if (!endpoint.expectedOk().equals(pingReply)) {
          throw new AssertionError("Valid PING after cooldown expected " + endpoint.expectedOk() + ", got " + pingReply);
        }
        if (pingMs > 300L) {
          throw new AssertionError("Valid PING was delayed by cooldown: " + pingMs + "ms");
        }

        // First invalid request after reset must not be delayed (streak=1 < threshold=3).
        long postResetStart = System.nanoTime();
        String postResetReply = send(endpoint.port(), INVALID_PAYLOAD);
        long postResetMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - postResetStart);
        if (!"DENIED".equals(postResetReply)) {
          throw new AssertionError("Post-reset invalid expected DENIED, got: " + postResetReply);
        }
        if (postResetMs > 150L) {
          throw new AssertionError("Cooldown state was not reset by valid PING: " + postResetMs + "ms");
        }
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyValidPingAndStopNotStarvedByConcurrentBackoff(Path root) throws Exception {
    Path state = root.resolve("concurrency.json");
    CountDownLatch stopped = new CountDownLatch(1);
    Constructor<?> ctor =
        Class.forName("org.jfzr.LocalControl")
            .getDeclaredConstructor(String.class, Runnable.class);
    ctor.setAccessible(true);
    try (var control =
        (AutoCloseable) ctor.newInstance(state.toString(), (Runnable) stopped::countDown)) {
      ControlEndpoint endpoint = readEndpoint(state);
      enterCooldown(endpoint.port());

      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
        // Hold 3 concurrent invalid connections in backoff (filling all MAX_WORKERS - 1 = 3 slots).
        List<Future<String>> invalidFutures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
          invalidFutures.add(pool.submit(() -> send(endpoint.port(), INVALID_PAYLOAD)));
        }
        Thread.sleep(40L);

        // 4th concurrent invalid connection sees no free backoff slot and fails fast (<150ms).
        long overflowStart = System.nanoTime();
        String overflowReply = send(endpoint.port(), INVALID_PAYLOAD);
        long overflowMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - overflowStart);
        if (!"DENIED".equals(overflowReply)) {
          throw new AssertionError("Overflow invalid connection expected DENIED, got: " + overflowReply);
        }
        if (overflowMs > 150L) {
          throw new AssertionError("Overflow invalid connection did not fail fast: " + overflowMs + "ms");
        }

        // 4th concurrent valid PING must complete within 300ms and reset cooldown.
        long pingStart = System.nanoTime();
        String pingReply = send(endpoint.port(), "PING " + endpoint.token() + "\n");
        long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
        if (!endpoint.expectedOk().equals(pingReply)) {
          throw new AssertionError("Concurrent valid PING failed: " + pingReply);
        }
        if (pingMs > 300L) {
          throw new AssertionError("Concurrent valid PING stalled under 3 backoff workers: " + pingMs + "ms");
        }
        for (Future<String> f : invalidFutures) {
          if (!"DENIED".equals(f.get(2, TimeUnit.SECONDS))) {
            throw new AssertionError("Concurrent invalid connection did not return DENIED");
          }
        }

        // Re-enter cooldown and verify 4th concurrent valid STOP also succeeds within 300ms.
        enterCooldown(endpoint.port());
        invalidFutures.clear();
        for (int i = 0; i < 3; i++) {
          invalidFutures.add(pool.submit(() -> send(endpoint.port(), INVALID_PAYLOAD)));
        }
        Thread.sleep(40L);

        long stopStart = System.nanoTime();
        String stopReply = send(endpoint.port(), "STOP " + endpoint.token() + "\n");
        long stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
        if (!endpoint.expectedOk().equals(stopReply)) {
          throw new AssertionError("Concurrent valid STOP failed: " + stopReply);
        }
        if (stopMs > 300L) {
          throw new AssertionError("Concurrent valid STOP stalled under 3 backoff workers: " + stopMs + "ms");
        }
        if (!stopped.await(2, TimeUnit.SECONDS)) {
          throw new AssertionError("STOP callback was not triggered");
        }
        for (Future<String> f : invalidFutures) {
          if (!"DENIED".equals(f.get(2, TimeUnit.SECONDS))) {
            throw new AssertionError("Concurrent invalid connection during STOP did not return DENIED");
          }
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static void verifyCloseInterruptsActiveBackoffPromptly(Path root) throws Exception {
    Path state = root.resolve("close-during-backoff.json");
    Constructor<?> ctor =
        Class.forName("org.jfzr.LocalControl")
            .getDeclaredConstructor(String.class, Runnable.class);
    ctor.setAccessible(true);
    var control = (AutoCloseable) ctor.newInstance(state.toString(), (Runnable) () -> {});
    ControlEndpoint endpoint = readEndpoint(state);
    enterCooldown(endpoint.port());

    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      for (int i = 0; i < 3; i++) {
        pool.submit(
            () -> {
              try {
                send(endpoint.port(), INVALID_PAYLOAD);
              } catch (Exception ignoredDuringClose) {
                // Closing server interrupts backoff workers and closes sockets.
              }
            });
      }
      Thread.sleep(40L);
      long closeStart = System.nanoTime();
      control.close();
      long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
      if (closeMs > 300L) {
        throw new AssertionError("close() was delayed by active backoff workers: " + closeMs + "ms");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void enterCooldown(int port) throws Exception {
    for (int i = 0; i < 3; i++) {
      String reply = send(port, INVALID_PAYLOAD);
      if (!"DENIED".equals(reply)) {
        throw new AssertionError("enterCooldown attempt " + (i + 1) + " got: " + reply);
      }
    }
  }

  private static ControlEndpoint readEndpoint(Path state) throws Exception {
    String json = Files.readString(state, StandardCharsets.UTF_8);
    int port = Integer.parseInt(extract(json, "\"port\":(\\d+)"));
    String pid = extract(json, "\"pid\":(\\d+)");
    String token = extract(json, "\"token\":\"([0-9a-f]+)\"");
    return new ControlEndpoint(port, token, "OK " + pid);
  }

  private static String extract(String json, String regex) {
    Matcher m = Pattern.compile(regex).matcher(json);
    if (!m.find()) {
      throw new AssertionError("Missing field " + regex + " in " + json);
    }
    return m.group(1);
  }

  private static String send(int port, String payload) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(2000);
      socket.getOutputStream().write(payload.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private record ControlEndpoint(int port, String token, String expectedOk) {}
}
