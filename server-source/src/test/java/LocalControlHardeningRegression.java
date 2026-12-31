import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.MessageFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Adversarial regression tests for LocalControl timeout cooldown, loopback checks, and file hardening. */
public final class LocalControlHardeningRegression {

  private static final boolean POSIX =
      FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("local-control-hardening-");
    try {
      verifySlowReadTimeoutsTriggerCooldownAndWarning(tempDir);
      verifyNonLoopbackRejectedByHandleConnection(tempDir);
      verifySymlinkAncestorsAndTargetsRejected(tempDir);
      verifyPosixPermissionsAndCleanClose(tempDir);
      verifyCloseSkipsOversizedStateFileWithoutOom(tempDir);
      verifyCloseSkipsSymlinkStateFileWithoutDeletingTarget(tempDir);
      verifyCloseSkipsFifoStateFileWithoutBlocking(tempDir);
      verifyClosePreservesReplacedLockFile(tempDir);
      verifyCloseDoesNotDeleteLockRecreatedAfterUnlock(tempDir);
      System.out.println("PASS LocalControlHardeningRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifySlowReadTimeoutsTriggerCooldownAndWarning(Path root) throws Exception {
    List<String> warnings = new CopyOnWriteArrayList<>();
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("timeout-cooldown").resolve("control.json");
      Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
      try (var control = newLocalControl(state, () -> {}, 600L)) {
        ControlEndpoint endpoint = readEndpoint(state);

        // Trigger 3 consecutive 500ms silent read timeouts to reach FAILURE_THRESHOLD=3.
        for (int i = 0; i < 3; i++) {
          triggerSilentReadTimeout(endpoint.port());
        }

        // Subsequent invalid request must be delayed by active cooldown (>= 180ms) instead of 0ms.
        long deniedStart = System.nanoTime();
        String deniedReply = send(endpoint.port(), "PING wrong-token-after-timeout\n");
        long deniedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - deniedStart);
        if (!"DENIED".equals(deniedReply)) {
          throw new AssertionError("Expected DENIED after timeouts, got: " + deniedReply);
        }
        if (deniedMs < 180L) {
          throw new AssertionError(
              "Invalid request after 3 read timeouts was not backed off (" + deniedMs + "ms)");
        }

        boolean sawWarning = false;
        for (String warning : warnings) {
          if (warning.contains(endpoint.token()) || warning.contains(root.toString())) {
            throw new AssertionError("WARNING leaked token or local path: " + warning);
          }
          if (warning.contains("Local control auth rejected") && warning.contains("consecutive=3")) {
            sawWarning = true;
          }
        }
        if (!sawWarning) {
          throw new AssertionError("Expected WARNING for consecutive=3 timeouts; warnings=" + warnings);
        }

        // Valid PING must still succeed quickly and reset cooldown.
        long pingStart = System.nanoTime();
        String okReply = send(endpoint.port(), "PING " + endpoint.token() + "\n");
        long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
        if (!endpoint.expectedOk().equals(okReply)) {
          throw new AssertionError("Expected valid PING reply " + endpoint.expectedOk() + ", got: " + okReply);
        }
        if (pingMs > 300L) {
          throw new AssertionError("Valid PING stalled after timeout cooldown: " + pingMs + "ms");
        }
      }
      if (Files.exists(state, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("State file remained after close: " + state);
      }
      if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("Lock file remained after close: " + lockPath);
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyNonLoopbackRejectedByHandleConnection(Path root) throws Exception {
    List<String> warnings = new CopyOnWriteArrayList<>();
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("loopback-check.json");
      try (var control = newLocalControl(state, () -> {})) {
        Method handleConnection =
            control.getClass().getDeclaredMethod("handleConnection", Socket.class);
        handleConnection.setAccessible(true);

        Socket remoteSocket =
            new Socket() {
              @Override
              public InetAddress getInetAddress() {
                try {
                  return InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              }
            };
        boolean stopRemote = (Boolean) handleConnection.invoke(control, remoteSocket);
        if (stopRemote) {
          throw new AssertionError("Non-loopback socket must return false");
        }

        Socket nullAddressSocket =
            new Socket() {
              @Override
              public InetAddress getInetAddress() {
                return null;
              }
            };
        boolean stopNull = (Boolean) handleConnection.invoke(control, nullAddressSocket);
        if (stopNull) {
          throw new AssertionError("Null remote address socket must return false");
        }

        boolean sawRejectWarning =
            warnings.stream().anyMatch(w -> w.contains("rejected non-loopback connection"));
        if (!sawRejectWarning) {
          throw new AssertionError("Expected non-loopback rejection WARNING; warnings=" + warnings);
        }
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifySymlinkAncestorsAndTargetsRejected(Path root) throws Exception {
    if (!POSIX) {
      return;
    }
    Path realDir = Files.createDirectory(root.resolve("real-dir"));
    Path symlinkDir = Files.createSymbolicLink(root.resolve("link-dir"), realDir);
    assertConstructionFailsWithIOException(
        symlinkDir.resolve("control.json"), "symlink ancestor directory");

    Path victim = root.resolve("victim.txt");
    Files.writeString(victim, "preserve-me", StandardCharsets.UTF_8);

    Path symlinkState = root.resolve("symlink-state.json");
    Files.createSymbolicLink(symlinkState, victim);
    assertConstructionFailsWithIOException(symlinkState, "symlink state target");
    if (!"preserve-me".equals(Files.readString(victim, StandardCharsets.UTF_8))) {
      throw new AssertionError("Victim file was modified through symlink state target");
    }

    Path stateWithSymlinkLock = root.resolve("symlink-lock-state.json");
    Path symlinkLock = stateWithSymlinkLock.resolveSibling(stateWithSymlinkLock.getFileName() + ".lock");
    Files.createSymbolicLink(symlinkLock, victim);
    assertConstructionFailsWithIOException(stateWithSymlinkLock, "symlink lock target");
    if (!"preserve-me".equals(Files.readString(victim, StandardCharsets.UTF_8))) {
      throw new AssertionError("Victim file was modified through symlink lock target");
    }
  }

  private static void verifyPosixPermissionsAndCleanClose(Path root) throws Exception {
    Path nestedDir = root.resolve("perm-parent").resolve("nested");
    Path state = nestedDir.resolve("control.json");
    Path lockPath = state.resolveSibling(state.getFileName() + ".lock");

    try (var control = newLocalControl(state, () -> {})) {
      if (POSIX) {
        Set<PosixFilePermission> expectedDir = PosixFilePermissions.fromString("rwx------");
        Set<PosixFilePermission> expectedFile = PosixFilePermissions.fromString("rw-------");

        Set<PosixFilePermission> parentPerms =
            Files.getPosixFilePermissions(nestedDir.getParent(), LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> nestedPerms =
            Files.getPosixFilePermissions(nestedDir, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> statePerms =
            Files.getPosixFilePermissions(state, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> lockPerms =
            Files.getPosixFilePermissions(lockPath, LinkOption.NOFOLLOW_LINKS);

        if (!expectedDir.equals(parentPerms)) {
          throw new AssertionError("Expected 0700 on created parent dir, got: " + parentPerms);
        }
        if (!expectedDir.equals(nestedPerms)) {
          throw new AssertionError("Expected 0700 on created nested dir, got: " + nestedPerms);
        }
        if (!expectedFile.equals(statePerms)) {
          throw new AssertionError("Expected 0600 on state file, got: " + statePerms);
        }
        if (!expectedFile.equals(lockPerms)) {
          throw new AssertionError("Expected 0600 on lock file, got: " + lockPerms);
        }
      }
    }

    if (Files.exists(state, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("State file left behind after close: " + state);
    }
    if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("Lock file left behind after close: " + lockPath);
    }
  }

  private static void verifyCloseSkipsOversizedStateFileWithoutOom(Path root) throws Exception {
    List<String> warnings = new CopyOnWriteArrayList<>();
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("oversized-state.json");
      Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
      var control = newLocalControl(state, () -> {});
      ControlEndpoint endpoint = readEndpoint(state);

      // Overwrite state file with > 4 KiB payload containing the token.
      String oversized = endpoint.token() + "X".repeat(64 * 1024);
      Files.writeString(state, oversized, StandardCharsets.UTF_8);

      control.close();

      if (!Files.exists(state, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("Oversized state file should have been skipped, not deleted");
      }
      if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("Lock file should still be cleaned up when state file is skipped");
      }
      boolean sawSkipWarning =
          warnings.stream().anyMatch(w -> w.contains("Local control cleanup (state file)"));
      if (!sawSkipWarning) {
        throw new AssertionError("Expected cleanup WARNING for oversized state file; warnings=" + warnings);
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyCloseSkipsSymlinkStateFileWithoutDeletingTarget(Path root)
      throws Exception {
    if (!POSIX) {
      return;
    }
    List<String> warnings = new CopyOnWriteArrayList<>();
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("symlink-close-state.json");
      Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
      var control = newLocalControl(state, () -> {});
      ControlEndpoint endpoint = readEndpoint(state);

      Path victim = root.resolve("victim-close-target.txt");
      Files.writeString(victim, "{\"token\":\"" + endpoint.token() + "\"}", StandardCharsets.UTF_8);
      Files.delete(state);
      Files.createSymbolicLink(state, victim);

      control.close();

      if (!Files.exists(victim, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("Symlink target victim file must not be deleted");
      }
      if (!Files.isSymbolicLink(state)) {
        throw new AssertionError("Symlink state file should have been skipped");
      }
      if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("Lock file should still be cleaned up");
      }
      boolean sawSkipWarning =
          warnings.stream().anyMatch(w -> w.contains("Local control cleanup (state file)"));
      if (!sawSkipWarning) {
        throw new AssertionError("Expected cleanup WARNING for symlink state file; warnings=" + warnings);
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyCloseSkipsFifoStateFileWithoutBlocking(Path root) throws Exception {
    if (!POSIX) {
      return;
    }
    Path state = root.resolve("fifo-close-state.json");
    Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
    var control = newLocalControl(state, () -> {});
    Files.delete(state);
    Process mkfifo = new ProcessBuilder("mkfifo", state.toString()).start();
    if (!mkfifo.waitFor(3, TimeUnit.SECONDS) || mkfifo.exitValue() != 0) {
      control.close();
      return;
    }
    long startNanos = System.nanoTime();
    control.close();
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    if (elapsedMs > 1000L) {
      throw new AssertionError("close() blocked on FIFO state file (" + elapsedMs + "ms)");
    }
    if (!Files.exists(state, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("FIFO state file should have been skipped");
    }
    if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("Lock file should be cleaned up after skipping FIFO state file");
    }
  }

  private static void verifyClosePreservesReplacedLockFile(Path root) throws Exception {
    if (!POSIX) {
      return;
    }
    List<String> warnings = new CopyOnWriteArrayList<>();
    Logger julLogger = Logger.getLogger("org.jfzr.LocalControl");
    Handler capture = createWarningCapture(warnings);
    julLogger.addHandler(capture);
    try {
      Path state = root.resolve("replaced-lock-state.json");
      Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
      var control = newLocalControl(state, () -> {});

      // Simulate directory entry replacement: unlink old inode and create a new .lock file.
      Files.delete(lockPath);
      Files.writeString(lockPath, "new-instance-lock", StandardCharsets.UTF_8);

      control.close();

      if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new AssertionError("close() deleted replaced .lock file belonging to another instance");
      }
      String content = Files.readString(lockPath, StandardCharsets.UTF_8);
      if (!"new-instance-lock".equals(content)) {
        throw new AssertionError("Replaced .lock file content was altered: " + content);
      }
      boolean sawSkipWarning =
          warnings.stream().anyMatch(w -> w.contains("skipped replaced lock file"));
      if (!sawSkipWarning) {
        throw new AssertionError("Expected cleanup WARNING for replaced lock file; warnings=" + warnings);
      }
    } finally {
      julLogger.removeHandler(capture);
    }
  }

  private static void verifyCloseDoesNotDeleteLockRecreatedAfterUnlock(Path root) throws Exception {
    Path state = root.resolve("recreated-lock-state.json");
    Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
    var control = newLocalControl(state, () -> {});

    Field ownershipField = control.getClass().getDeclaredField("ownership");
    ownershipField.setAccessible(true);
    FileChannel realOwnership = (FileChannel) ownershipField.get(control);
    ownershipField.set(control, new OnCloseRecreatingLockChannel(realOwnership, lockPath));

    control.close();

    if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("close() deleted new .lock file created after ownership.close()");
    }
    String content = Files.readString(lockPath, StandardCharsets.UTF_8);
    if (!"recreated-after-unlock".equals(content)) {
      throw new AssertionError("Recreated .lock file content was altered: " + content);
    }
  }

  private static final class OnCloseRecreatingLockChannel extends FileChannel {
    private final FileChannel delegate;
    private final Path lockPath;

    private OnCloseRecreatingLockChannel(FileChannel delegate, Path lockPath) {
      this.delegate = delegate;
      this.lockPath = lockPath;
    }

    @Override
    protected void implCloseChannel() throws IOException {
      delegate.close();
      Files.writeString(lockPath, "recreated-after-unlock", StandardCharsets.UTF_8);
    }

    @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
    @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
    @Override public int write(ByteBuffer src) throws IOException { return delegate.write(src); }
    @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
    @Override public long position() throws IOException { return delegate.position(); }
    @Override public FileChannel position(long newPosition) throws IOException { return delegate.position(newPosition); }
    @Override public long size() throws IOException { return delegate.size(); }
    @Override public FileChannel truncate(long size) throws IOException { return delegate.truncate(size); }
    @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
    @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
    @Override public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
    @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }
    @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
    @Override public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
    @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
    @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }
  }

  private static void assertConstructionFailsWithIOException(Path path, String label)
      throws Exception {
    try (var ignored = newLocalControl(path, () -> {})) {
      throw new AssertionError("Expected IOException for " + label + ": " + path);
    } catch (InvocationTargetException ex) {
      if (!(ex.getCause() instanceof IOException)) {
        throw new AssertionError(
            "Expected IOException cause for " + label + ", got: " + ex.getCause(), ex);
      }
    }
  }

  private static AutoCloseable newLocalControl(Path state, Runnable stop) throws Exception {
    Constructor<?> ctor =
        Class.forName("org.jfzr.LocalControl")
            .getDeclaredConstructor(String.class, Runnable.class);
    ctor.setAccessible(true);
    return (AutoCloseable) ctor.newInstance(state.toString(), stop);
  }

  private static AutoCloseable newLocalControl(Path state, Runnable stop, long alertIntervalMs)
      throws Exception {
    Constructor<?> ctor =
        Class.forName("org.jfzr.LocalControl")
            .getDeclaredConstructor(String.class, Runnable.class, long.class);
    ctor.setAccessible(true);
    return (AutoCloseable) ctor.newInstance(state.toString(), stop, alertIntervalMs);
  }

  private static void triggerSilentReadTimeout(int port) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(2000);
      // Stay silent until server enforces the 500ms read deadline and closes the socket.
      socket.getInputStream().read();
    } catch (IOException expected) {
      // Server closed socket after read deadline.
    }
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
