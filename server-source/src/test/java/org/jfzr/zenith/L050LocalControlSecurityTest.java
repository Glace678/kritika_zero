package org.jfzr.zenith;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Security regression tests for LocalControl file boundaries, lock cleanup, loopback check, and timeout cooldown. */
public final class L050LocalControlSecurityTest {

  private static final Set<PosixFilePermission> EXPECTED_DIR_PERMS =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> EXPECTED_FILE_PERMS =
      PosixFilePermissions.fromString("rw-------");

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l050-local-control-sec-");
    try {
      verifySymlinkPathsRejected(tempDir);
      verifyPosixPermissionsAndLockCleanup(tempDir);
      verifyCloseGuardsSymlinkAndOversizedState(tempDir);
      verifyNonLoopbackConnectionRejected(tempDir);
      verifyTimeoutTriggersCooldownWithoutStarvingValidCommands(tempDir);
      System.out.println("L050LocalControlSecurityTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifySymlinkPathsRejected(Path root) throws Exception {
    Path targetFile = Files.writeString(root.resolve("real-target.txt"), "do-not-touch", StandardCharsets.UTF_8);
    Path realDir = Files.createDirectories(root.resolve("real-dir"));

    // 1. State file is a symlink to an existing file.
    Path stateLinkDir = Files.createDirectories(root.resolve("case-state-link"));
    Path stateLink = stateLinkDir.resolve("control.json");
    Files.createSymbolicLink(stateLink, targetFile);
    assertConstructThrowsSymlinkIoException(stateLink, "existing-target state symlink");

    // 2. State file is a dangling symlink.
    Path danglingStateDir = Files.createDirectories(root.resolve("case-dangling-state"));
    Path danglingState = danglingStateDir.resolve("control.json");
    Files.createSymbolicLink(danglingState, root.resolve("nonexistent-state-target"));
    assertConstructThrowsSymlinkIoException(danglingState, "dangling state symlink");

    // 3. Lock file is a symlink to an existing file.
    Path lockLinkDir = Files.createDirectories(root.resolve("case-lock-link"));
    Path lockLinkState = lockLinkDir.resolve("control.json");
    Path lockLink = lockLinkDir.resolve("control.json.lock");
    Files.createSymbolicLink(lockLink, targetFile);
    assertConstructThrowsSymlinkIoException(lockLinkState, "existing-target lock symlink");

    // 4. Lock file is a dangling symlink.
    Path danglingLockDir = Files.createDirectories(root.resolve("case-dangling-lock"));
    Path danglingLockState = danglingLockDir.resolve("control.json");
    Path danglingLock = danglingLockDir.resolve("control.json.lock");
    Files.createSymbolicLink(danglingLock, root.resolve("nonexistent-lock-target"));
    assertConstructThrowsSymlinkIoException(danglingLockState, "dangling lock symlink");

    // 5. Parent directory is a symlink.
    Path parentLink = root.resolve("case-parent-link");
    Files.createSymbolicLink(parentLink, realDir);
    assertConstructThrowsSymlinkIoException(parentLink.resolve("control.json"), "parent dir symlink");

    // Target file must remain untouched.
    String content = Files.readString(targetFile, StandardCharsets.UTF_8);
    if (!"do-not-touch".equals(content)) {
      throw new AssertionError("Symlink target file was modified: " + content);
    }
  }

  private static void verifyPosixPermissionsAndLockCleanup(Path root) throws Exception {
    Path dir = root.resolve("posix-case");
    Path state = dir.resolve("control.json");
    Path lock = dir.resolve("control.json.lock");

    try (AutoCloseable control = newLocalControl(state, () -> {})) {
      if (!Files.isRegularFile(state, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("control.json was not created as regular file");
      }
      if (!Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("control.json.lock was not created as regular file");
      }
      if (Files.getFileAttributeView(state, PosixFileAttributeView.class) != null) {
        Set<PosixFilePermission> dirPerms = Files.getPosixFilePermissions(dir);
        Set<PosixFilePermission> statePerms = Files.getPosixFilePermissions(state);
        Set<PosixFilePermission> lockPerms = Files.getPosixFilePermissions(lock);
        if (!EXPECTED_DIR_PERMS.equals(dirPerms)) {
          throw new AssertionError("Expected parent dir 0700 (rwx------), got: " + PosixFilePermissions.toString(dirPerms));
        }
        if (!EXPECTED_FILE_PERMS.equals(statePerms)) {
          throw new AssertionError("Expected control.json 0600 (rw-------), got: " + PosixFilePermissions.toString(statePerms));
        }
        if (!EXPECTED_FILE_PERMS.equals(lockPerms)) {
          throw new AssertionError("Expected control.json.lock 0600 (rw-------), got: " + PosixFilePermissions.toString(lockPerms));
        }
      }
    }

    if (Files.exists(state, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("control.json was not deleted on close()");
    }
    if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("control.json.lock was not deleted on close()");
    }
  }

  private static void verifyCloseGuardsSymlinkAndOversizedState(Path root) throws Exception {
    // 1. Oversized state file (> 4096 bytes) must not be deleted by close(), while lock is deleted.
    Path oversizeDir = root.resolve("close-oversize");
    Path oversizeState = oversizeDir.resolve("control.json");
    Path oversizeLock = oversizeDir.resolve("control.json.lock");
    try (AutoCloseable control = newLocalControl(oversizeState, () -> {})) {
      ControlEndpoint ep = readEndpoint(oversizeState);
      String bloated = "{\"token\":\"" + ep.token() + "\",\"pad\":\"" + "x".repeat(5000) + "\"}";
      Files.writeString(oversizeState, bloated, StandardCharsets.UTF_8);
    }
    if (!Files.exists(oversizeState, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("close() deleted oversized state file (>4096 bytes)");
    }
    if (Files.exists(oversizeLock, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("close() did not delete lock file after oversized state guard");
    }

    // 2. State file replaced by symlink before close() must not delete symlink or target.
    Path swapDir = root.resolve("close-symlink-swap");
    Path swapState = swapDir.resolve("control.json");
    Path swapLock = swapDir.resolve("control.json.lock");
    Path innocentTarget = Files.writeString(root.resolve("innocent.json"), "keep-me", StandardCharsets.UTF_8);
    try (AutoCloseable control = newLocalControl(swapState, () -> {})) {
      Files.delete(swapState);
      Files.createSymbolicLink(swapState, innocentTarget);
    }
    if (!Files.isSymbolicLink(swapState)) {
      throw new AssertionError("close() deleted symlinked state file");
    }
    if (!Files.exists(innocentTarget)) {
      throw new AssertionError("close() deleted symlink target");
    }
    if (Files.exists(swapLock, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("close() did not delete lock file after symlink state guard");
    }
  }

  private static void verifyNonLoopbackConnectionRejected(Path root) throws Exception {
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    List<String> warnings = new CopyOnWriteArrayList<>();
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("loopback-check").resolve("control.json");
      try (AutoCloseable control = newLocalControl(state, () -> {})) {
        AtomicBoolean socketClosed = new AtomicBoolean();
        InetAddress nonLoopback = InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
        Socket fakeRemote =
            new Socket() {
              @Override
              public InetAddress getInetAddress() {
                return nonLoopback;
              }

              @Override
              public synchronized void close() {
                socketClosed.set(true);
              }
            };
        Method serveConnection =
            Class.forName("org.jfzr.LocalControl").getDeclaredMethod("serveConnection", Socket.class);
        serveConnection.setAccessible(true);
        serveConnection.invoke(control, fakeRemote);

        if (!socketClosed.get()) {
          throw new AssertionError("Non-loopback socket was not closed immediately");
        }
        boolean sawWarning = warnings.stream().anyMatch(msg -> msg.contains("non-loopback"));
        if (!sawWarning) {
          throw new AssertionError("Expected WARNING for non-loopback connection, warnings=" + warnings);
        }
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyTimeoutTriggersCooldownWithoutStarvingValidCommands(Path root)
      throws Exception {
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    List<String> warnings = new CopyOnWriteArrayList<>();
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("timeout-cooldown").resolve("control.json");
      CountDownLatch stopped = new CountDownLatch(1);
      try (AutoCloseable control = newLocalControl(state, stopped::countDown)) {
        ControlEndpoint endpoint = readEndpoint(state);

        // Trigger 4 consecutive SocketTimeoutExceptions by connecting and never sending '\n'.
        for (int i = 0; i < 4; i++) {
          triggerReadTimeout(endpoint.port());
        }

        boolean sawThresholdWarning = false;
        for (String warning : warnings) {
          if (warning.contains(endpoint.token())) {
            throw new AssertionError("WARNING log leaked control token: " + warning);
          }
          if (warning.contains("Local control auth rejected") && warning.contains("consecutive=3")) {
            sawThresholdWarning = true;
          }
        }
        if (!sawThresholdWarning) {
          throw new AssertionError(
              "Expected WARNING for consecutive=3 after idle timeouts; warnings=" + warnings);
        }

        // Next invalid attempt must experience cooldown backoff (>= 150ms, expected ~250ms).
        long invalidStart = System.nanoTime();
        String denied = send(endpoint.port(), "PING wrong-token\n");
        long invalidMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - invalidStart);
        if (!"DENIED".equals(denied)) {
          throw new AssertionError("Expected DENIED after timeout cooldown, got: " + denied);
        }
        if (invalidMs < 150L) {
          throw new AssertionError(
              "Timeout failures did not engage cooldown backoff; invalid reply took " + invalidMs + "ms");
        }

        // While 3 concurrent idle/timeout connections occupy workers, valid PING and STOP must not starve.
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
          List<Future<?>> slowTasks = new ArrayList<>();
          for (int i = 0; i < 3; i++) {
            slowTasks.add(pool.submit(() -> {
              try {
                triggerReadTimeout(endpoint.port());
              } catch (Exception ignored) {
                // Socket closes on read deadline or shutdown.
              }
            }));
          }
          Thread.sleep(60L);

          long pingStart = System.nanoTime();
          String pingReply = send(endpoint.port(), "PING " + endpoint.token() + "\n");
          long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
          if (!endpoint.expectedOk().equals(pingReply)) {
            throw new AssertionError("Valid PING failed during concurrent timeouts: " + pingReply);
          }
          if (pingMs > 300L) {
            throw new AssertionError("Valid PING was starved by timeout connections: " + pingMs + "ms");
          }

          long stopStart = System.nanoTime();
          String stopReply = send(endpoint.port(), "STOP " + endpoint.token() + "\n");
          long stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
          if (!endpoint.expectedOk().equals(stopReply)) {
            throw new AssertionError("Valid STOP failed during concurrent timeouts: " + stopReply);
          }
          if (stopMs > 300L) {
            throw new AssertionError("Valid STOP was starved by timeout connections: " + stopMs + "ms");
          }
          if (!stopped.await(2, TimeUnit.SECONDS)) {
            throw new AssertionError("STOP callback was not triggered");
          }
          for (Future<?> task : slowTasks) {
            task.get(2, TimeUnit.SECONDS);
          }
        } finally {
          pool.shutdownNow();
        }
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void triggerReadTimeout(int port) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(2000);
      socket.getOutputStream().write('P');
      socket.getOutputStream().flush();
      // Wait for server to hit READ_DEADLINE_NANOS (500ms), apply any backoff, and close socket.
      while (socket.getInputStream().read() != -1) {
        // Drain unexpected bytes until EOF.
      }
    }
  }

  private static void assertConstructThrowsSymlinkIoException(Path statePath, String label)
      throws Exception {
    try (AutoCloseable ignored = newLocalControl(statePath, () -> {})) {
      throw new AssertionError("Expected IOException for " + label + " at " + statePath);
    } catch (IOException expected) {
      if (expected.getMessage() == null
          || !expected.getMessage().contains("Control path must not be a symbolic link")) {
        throw new AssertionError(
            "Unexpected IOException message for " + label + ": " + expected.getMessage(), expected);
      }
    }
  }

  private static AutoCloseable newLocalControl(Path statePath, Runnable stop) throws Exception {
    Constructor<?> ctor =
        Class.forName("org.jfzr.LocalControl")
            .getDeclaredConstructor(String.class, Runnable.class);
    ctor.setAccessible(true);
    try {
      return (AutoCloseable) ctor.newInstance(statePath.toString(), stop);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw ex;
    }
  }

  private static Handler createWarningCapture(List<String> warnings) {
    return new Handler() {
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
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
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
