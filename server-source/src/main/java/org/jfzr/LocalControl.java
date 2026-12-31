// 【模块职责】提供本机控制服务及关闭管理。
// 【上游入口与下游输出】启动流程注册控制服务，serve 分派本机请求，close 回收资源。
// 【线程模型与不变量】控制服务与游戏事件循环分开；同步关闭不得留下监听资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】改生命周期后仅回归合法本机请求和正常退出。
package org.jfzr;

import java.io.*;
import java.net.*;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Loopback-only, per-run authenticated status and graceful shutdown endpoint. */
final class LocalControl implements AutoCloseable {
  private static final System.Logger log = System.getLogger(LocalControl.class.getName());
  private static final int MAX_REQUEST_BYTES = 256;
  private static final int MAX_STATE_FILE_BYTES = 4096;
  private static final Set<PosixFilePermission> DIR_PERMISSIONS =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> FILE_PERMISSIONS =
      PosixFilePermissions.fromString("rw-------");
  private static final int MAX_WORKERS = 4;
  private static final int MAX_PENDING_CONNECTIONS = 4;
  private static final long WORKER_KEEP_ALIVE_SECONDS = 30L;
  private static final long READ_DEADLINE_NANOS = TimeUnit.MILLISECONDS.toNanos(500L);
  private static final int FAILURE_THRESHOLD = 3;
  private static final int MAX_FAILURE_STREAK = 8;
  private static final long BASE_BACKOFF_MS = 250L;
  private static final long MAX_BACKOFF_MS = 8000L;
  private static final long MAX_REPLY_DELAY_MS = 250L;
  private static final long DEFAULT_ALERT_SUMMARY_MS = MAX_BACKOFF_MS;
  private static final long MAX_STATE_FILE_BYTES = 4096L;
  private static final Set<PosixFilePermission> DIR_PERMISSIONS =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> FILE_PERMISSIONS =
      PosixFilePermissions.fromString("rw-------");

  private enum Command {
    NONE,
    PING,
    STOP
  }

  private record FailureDecision(boolean inCooldown, long delayMs) {
    private static final FailureDecision NONE = new FailureDecision(false, 0L);
  }

  private final ServerSocket server;
  private final Path state;
  private final Path lockPath;
  private final FileChannel ownership;
  private final String token;
  private final byte[] tokenBytes;
  private final Runnable stop;
  private final ThreadPoolExecutor workers;
  private final Semaphore backoffSlots = new Semaphore(MAX_WORKERS - 1);
  private final long alertSummaryIntervalNanos;
  private final AtomicInteger workerSeq = new AtomicInteger();
  private final AtomicBoolean stopTriggered = new AtomicBoolean();
  private final Object authLock = new Object();
  private final Object backoffLock = new Object();
  private final Object overloadLogLock = new Object();
  private volatile boolean closed;
  private int consecutiveFailures;
  private long blockedUntilNanos;
  private int suppressedFailures;
  private long lastAlertNanos;
  private boolean hasAlerted;
  private long lastOverloadAlertNanos;
  private boolean hasOverloadAlerted;

  LocalControl(String filename, Runnable stop) throws IOException {
    this(filename, stop, DEFAULT_ALERT_SUMMARY_MS);
  }

  LocalControl(String filename, Runnable stop, long alertSummaryIntervalMs) throws IOException {
    this.stop = stop;
    this.alertSummaryIntervalNanos =
        TimeUnit.MILLISECONDS.toNanos(Math.max(1L, alertSummaryIntervalMs));
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    token = HexFormat.of().formatHex(random);
    tokenBytes = token.getBytes(StandardCharsets.US_ASCII);
    state = Path.of(filename).toAbsolutePath().normalize();
    Path parent = state.getParent();
    Path fileName = state.getFileName();
    if (parent == null || fileName == null) {
      throw new IOException("Control path must include a parent directory and file name");
    }
    lockPath = state.resolveSibling(fileName + ".lock");
    validateNoSymlinkAncestors(state);
    ensureParentDirectories(parent);
    validateRegularOrMissing(state);
    validateRegularOrMissing(lockPath);
    ownership = openLockChannel(lockPath);
    ServerSocket opened = null;
    boolean lockAcquired = false;
    try {
      acquireOwnershipLock();
      lockAcquired = true;
      validateNoSymlinkAncestors(state);
      validateRegularOrMissing(lockPath);
      validateRegularOrMissing(state);
      applyOwnerOnlyPermissions(lockPath, FILE_PERMISSIONS);
      opened = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
      server = opened;
      writeStateFile(parent);
    } catch (IOException | RuntimeException ex) {
      closeAfterFailedStart(opened, lockAcquired, ex);
      throw ex;
    }
    workers = createWorkerPool();
    Thread thread = new Thread(this::serve, "local-control");
    thread.setDaemon(true);
    thread.start();
  }

  private void acquireOwnershipLock() throws IOException {
    try {
      if (ownership.tryLock() == null) {
        throw new IOException("Another local server owns the control file");
      }
    } catch (java.nio.channels.OverlappingFileLockException busy) {
      throw new IOException("Another local server owns the control file", busy);
    }
  }

  private void publishStateFile(Path parent) throws IOException {
    Path temporary = Files.createTempFile(parent, ".control-", ".tmp");
    try {
      applyOwnerOnlyPermissions(temporary, FILE_PERMISSIONS);
      String json =
          "{\"pid\":"
              + ProcessHandle.current().pid()
              + ",\"port\":"
              + server.getLocalPort()
              + ",\"token\":\""
              + token
              + "\"}";
      Files.writeString(temporary, json, StandardCharsets.UTF_8);
      rejectSymbolicLink(state);
      moveStateFile(temporary, state);
      applyOwnerOnlyPermissions(state, FILE_PERMISSIONS);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static void moveStateFile(Path source, Path target) throws IOException {
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException fallback) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void rejectSymbolicLink(Path path) throws IOException {
    if (path != null && Files.isSymbolicLink(path)) {
      throw new IOException("Control path must not be a symbolic link");
    }
  }

  private static void applyOwnerOnlyPermissions(
      Path path, Set<PosixFilePermission> permissions) throws IOException {
    if (path == null || Files.getFileAttributeView(path, PosixFileAttributeView.class) == null) {
      return;
    }
    try {
      Files.setPosixFilePermissions(path, permissions);
    } catch (UnsupportedOperationException nonPosix) {
      log.log(System.Logger.Level.DEBUG, "POSIX permissions not supported on control filesystem");
    }
  }

  private ThreadPoolExecutor createWorkerPool() {
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            MAX_WORKERS,
            MAX_WORKERS,
            WORKER_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING_CONNECTIONS),
            this::newWorkerThread,
            new ThreadPoolExecutor.AbortPolicy());
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  private Thread newWorkerThread(Runnable task) {
    Thread thread = new Thread(task, "local-control-worker-" + workerSeq.incrementAndGet());
    thread.setDaemon(true);
    return thread;
  }

  private void writeStateFile(Path parent) throws IOException {
    Path temporary = createOwnerOnlyTempFile(parent);
    try {
      String json =
          "{\"pid\":"
              + ProcessHandle.current().pid()
              + ",\"port\":"
              + server.getLocalPort()
              + ",\"token\":\""
              + token
              + "\"}";
      Files.writeString(temporary, json, StandardCharsets.UTF_8);
      setPosixPermissionsIfSupported(temporary, FILE_PERMISSIONS);
      validateRegularOrMissing(state);
      moveStateFile(temporary, state);
      setPosixPermissionsIfSupported(state, FILE_PERMISSIONS);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static void validateNoSymlinkAncestors(Path target) throws IOException {
    Path parent = target.toAbsolutePath().normalize().getParent();
    if (parent == null || parent.getRoot() == null) {
      throw new IOException("Control path ancestor is unsafe");
    }
    Path cursor = parent.getRoot();
    for (Path part : parent) {
      cursor = cursor.resolve(part);
      BasicFileAttributes attrs = readAttributesNoFollow(cursor);
      if (attrs == null) {
        return;
      }
      if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
        throw new IOException("Control path ancestor is unsafe");
      }
    }
  }

  private static void ensureParentDirectories(Path parent) throws IOException {
    Path cursor = parent.getRoot();
    if (cursor == null) {
      throw new IOException("Control path ancestor is unsafe");
    }
    for (Path part : parent) {
      cursor = cursor.resolve(part);
      BasicFileAttributes attrs = readAttributesNoFollow(cursor);
      if (attrs == null) {
        createOwnerOnlyDirectory(cursor);
      } else if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
        throw new IOException("Control path ancestor is unsafe");
      }
    }
  }

  private static void createOwnerOnlyDirectory(Path dir) throws IOException {
    try {
      Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_PERMISSIONS));
      setPosixPermissionsIfSupported(dir, DIR_PERMISSIONS);
    } catch (UnsupportedOperationException nonPosix) {
      Files.createDirectory(dir);
    } catch (FileAlreadyExistsException race) {
      BasicFileAttributes attrs = readAttributesNoFollow(dir);
      if (attrs == null || attrs.isSymbolicLink() || !attrs.isDirectory()) {
        throw new IOException("Control path ancestor is unsafe", race);
      }
    }
  }

  private static void validateRegularOrMissing(Path target) throws IOException {
    BasicFileAttributes attrs = readAttributesNoFollow(target);
    if (attrs != null && (attrs.isSymbolicLink() || !attrs.isRegularFile())) {
      throw new IOException("Control target path is unsafe");
    }
  }

  private static BasicFileAttributes readAttributesNoFollow(Path path) throws IOException {
    try {
      return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException missing) {
      return null;
    }
  }

  private static FileChannel openLockChannel(Path lockPath) throws IOException {
    Set<OpenOption> options =
        Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    FileChannel channel;
    try {
      channel =
          FileChannel.open(lockPath, options, PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
    } catch (UnsupportedOperationException nonPosix) {
      channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }
    setPosixPermissionsIfSupported(lockPath, FILE_PERMISSIONS);
    return channel;
  }

  private static Path createOwnerOnlyTempFile(Path parent) throws IOException {
    try {
      return Files.createTempFile(
          parent, ".control-", ".tmp", PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
    } catch (UnsupportedOperationException nonPosix) {
      return Files.createTempFile(parent, ".control-", ".tmp");
    }
  }

  private static void setPosixPermissionsIfSupported(
      Path path, Set<PosixFilePermission> permissions) throws IOException {
    BasicFileAttributes attrs = readAttributesNoFollow(path);
    if (attrs == null || attrs.isSymbolicLink()) {
      return;
    }
    try {
      Files.setPosixFilePermissions(path, permissions);
    } catch (UnsupportedOperationException nonPosix) {
      // Non-POSIX filesystems (e.g. Windows) do not support POSIX permission bits.
    }
  }

  private void closeAfterFailedStart(
      ServerSocket opened, boolean lockAcquired, Throwable startupFailure) {
    try {
      if (opened != null) {
        opened.close();
      }
    } catch (IOException cleanupFailure) {
      startupFailure.addSuppressed(cleanupFailure);
    }
    if (lockAcquired) {
      try {
        BasicFileAttributes attrs = readAttributesNoFollow(lockPath);
        if (attrs != null && !attrs.isSymbolicLink() && attrs.isRegularFile()) {
          Files.deleteIfExists(lockPath);
        }
      } catch (IOException cleanupFailure) {
        startupFailure.addSuppressed(cleanupFailure);
      }
    }
    try {
      ownership.close();
    } catch (IOException cleanupFailure) {
      startupFailure.addSuppressed(cleanupFailure);
    }

    if (lockAcquired) {
      try {
        if (!Files.isSymbolicLink(lockPath)) {
          Files.deleteIfExists(lockPath);
        }
      } catch (IOException cleanupFailure) {
        startupFailure.addSuppressed(cleanupFailure);
      }
    }
  }

  private void serve() {
    while (!closed) {
      Socket socket;
      try {
        socket = server.accept();
      } catch (IOException failure) {
        if (closed) {
          return;
        }
        log.log(
            System.Logger.Level.DEBUG,
            "Local control accept error: {0}",
            failure.getClass().getSimpleName());
        continue;
      }
      if (!isLoopbackClient(socket)) {
        log.log(System.Logger.Level.WARNING, "Local control rejected non-loopback connection");
        closeQuietly(socket);
        continue;
      }
      dispatchConnection(socket);
    }
  }

  private void dispatchConnection(Socket socket) {
    if (closed) {
      closeQuietly(socket);
      return;
    }
    try {
      workers.execute(() -> serveConnection(socket));
    } catch (RejectedExecutionException overloaded) {
      logWorkerOverload();
      closeQuietly(socket);
    }
  }

  private void logWorkerOverload() {
    long now = System.nanoTime();
    boolean shouldLog = false;
    synchronized (overloadLogLock) {
      if (!hasOverloadAlerted || (now - lastOverloadAlertNanos) >= alertSummaryIntervalNanos) {
        hasOverloadAlerted = true;
        lastOverloadAlertNanos = now;
        shouldLog = true;
      }
    }
    if (shouldLog) {
      log.log(
          System.Logger.Level.WARNING,
          "Local control worker pool overloaded; connection rejected");
    }
  }

  private static boolean isLoopbackClient(Socket socket) {
    InetAddress remote = socket.getInetAddress();
    return remote != null && remote.isLoopbackAddress();
  }

  private void serveConnection(Socket socket) {
    try (Socket conn = socket) {
      InetAddress remote = conn.getInetAddress();
      if (remote == null || !remote.isLoopbackAddress()) {
        log.log(System.Logger.Level.WARNING, "Local control rejected non-loopback connection");
        return;
      }
      if (handleConnection(conn)) {
        triggerStop();
      }
    } catch (IOException failure) {
      if (!closed) {
        log.log(
            System.Logger.Level.DEBUG,
            "Local control connection ended: {0}",
            failure.getClass().getSimpleName());
      }
    }
  }

  private void triggerStop() {
    if (stopTriggered.compareAndSet(false, true)) {
      stop.run();
    }
  }

  private void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException failure) {
      log.log(
          System.Logger.Level.DEBUG,
          "Local control socket close failed: {0}",
          failure.getClass().getSimpleName());
    }
  }

  private boolean handleConnection(Socket socket) throws IOException {
    if (!isLoopbackClient(socket)) {
      log.log(System.Logger.Level.WARNING, "Local control rejected non-loopback connection");
      return false;
    }
    byte[] line;
    try {
      line = readLine(socket);
    } catch (SocketTimeoutException timeout) {
      if (!closed) {
        FailureDecision decision = recordFailure(System.nanoTime());
        applyCooldownBackoff(decision);
      }
      return false;
    }
    Command command = authenticate(line);
    if (command == Command.NONE) {
      FailureDecision decision = recordFailure(System.nanoTime());
      applyCooldownBackoff(decision);
      if (!closed) {
        writeReply(socket, "DENIED\n");
      }
      return false;
    }
    resetFailures();
    writeReply(socket, "OK " + ProcessHandle.current().pid() + "\n");
    return command == Command.STOP;
  }

  private boolean isInCooldown(long nowNanos) {
    return consecutiveFailures >= FAILURE_THRESHOLD && (blockedUntilNanos - nowNanos) > 0L;
  }

  private FailureDecision recordFailure(long nowNanos) {
    int streak;
    long backoffMs;
    int suppressed = 0;
    boolean shouldLog = false;
    boolean summaryLog = false;
    long delayMs;
    synchronized (authLock) {
      boolean wasInCooldown = isInCooldown(nowNanos);
      int previousStreak = consecutiveFailures;
      consecutiveFailures = Math.min(MAX_FAILURE_STREAK, consecutiveFailures + 1);
      if (consecutiveFailures < FAILURE_THRESHOLD) {
        return FailureDecision.NONE;
      }
      streak = consecutiveFailures;
      backoffMs =
          Math.min(
              MAX_BACKOFF_MS,
              BASE_BACKOFF_MS << Math.min(5, consecutiveFailures - FAILURE_THRESHOLD));
      boolean summaryDue = hasAlerted && (nowNanos - lastAlertNanos) >= alertSummaryIntervalNanos;
      if (previousStreak < MAX_FAILURE_STREAK) {
        blockedUntilNanos = nowNanos + TimeUnit.MILLISECONDS.toNanos(backoffMs);
        lastAlertNanos = nowNanos;
        hasAlerted = true;
        shouldLog = true;
      } else if (!wasInCooldown || summaryDue) {
        blockedUntilNanos = nowNanos + TimeUnit.MILLISECONDS.toNanos(backoffMs);
        suppressed = suppressedFailures;
        suppressedFailures = 0;
        lastAlertNanos = nowNanos;
        hasAlerted = true;
        shouldLog = true;
        summaryLog = true;
      } else {
        suppressedFailures++;
      }
      delayMs = boundedRemainingDelayMs(nowNanos);
    }
    if (shouldLog) {
      logAuthRejection(streak, suppressed, backoffMs, summaryLog);
    }
    return new FailureDecision(delayMs > 0L, delayMs);
  }

  private long boundedRemainingDelayMs(long nowNanos) {
    long remainingNanos = blockedUntilNanos - nowNanos;
    if (remainingNanos <= 0L) {
      return 0L;
    }
    long remainingMs = (remainingNanos + 999_999L) / 1_000_000L;
    return Math.min(remainingMs, MAX_REPLY_DELAY_MS);
  }

  private void logAuthRejection(int streak, int suppressed, long backoffMs, boolean summaryLog) {
    // Keep the control token, raw payload, and local paths out of the auth log.
    if (summaryLog) {
      log.log(
          System.Logger.Level.WARNING,
          "Local control auth rejected (consecutive={0}, suppressed={1}, cooldownMs={2})",
          streak,
          suppressed,
          backoffMs);
      return;
    }
    log.log(
        System.Logger.Level.WARNING,
        "Local control auth rejected (consecutive={0}, cooldownMs={1})",
        streak,
        backoffMs);
  }

  private void applyCooldownBackoff(FailureDecision decision) {
    if (closed || !decision.inCooldown() || decision.delayMs() <= 0L) {
      return;
    }
    if (!backoffSlots.tryAcquire()) {
      return;
    }
    try {
      waitUntilDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(decision.delayMs()));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      backoffSlots.release();
    }
  }

  private void waitUntilDeadline(long deadlineNanos) throws InterruptedException {
    synchronized (backoffLock) {
      long remainingNanos = deadlineNanos - System.nanoTime();
      while (!closed && remainingNanos > 0L) {
        backoffLock.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
        remainingNanos = deadlineNanos - System.nanoTime();
      }
    }
  }

  private void resetFailures() {
    synchronized (authLock) {
      consecutiveFailures = 0;
      blockedUntilNanos = 0L;
      suppressedFailures = 0;
      lastAlertNanos = 0L;
      hasAlerted = false;
    }
  }

  private Command authenticate(byte[] line) {
    if (line == null || line.length == 0) {
      return Command.NONE;
    }
    int space = indexOfSpace(line);
    if (space <= 0 || space >= line.length - 1) {
      return Command.NONE;
    }
    Command verb = parseVerb(line, space);
    if (verb == Command.NONE || !isPrintableToken(line, space + 1)) {
      return Command.NONE;
    }
    byte[] presented = Arrays.copyOfRange(line, space + 1, line.length);
    return MessageDigest.isEqual(tokenBytes, presented) ? verb : Command.NONE;
  }

  private static byte[] readLine(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    byte[] buffer = new byte[MAX_REQUEST_BYTES];
    int length = 0;
    long deadlineNanos = System.nanoTime() + READ_DEADLINE_NANOS;
    int lastTimeoutMs = -1;
    while (true) {
      lastTimeoutMs = updateReadTimeout(socket, deadlineNanos, lastTimeoutMs);
      int b = in.read();
      if (b < 0 || b == '\n') {
        break;
      }
      if (length == MAX_REQUEST_BYTES) {
        return null;
      }
      buffer[length++] = (byte) b;
    }
    if (length > 0 && buffer[length - 1] == '\r') {
      length--;
    }
    return Arrays.copyOf(buffer, length);
  }

  private static int updateReadTimeout(Socket socket, long deadlineNanos, int lastTimeoutMs)
      throws IOException {
    long remainingNanos = deadlineNanos - System.nanoTime();
    if (remainingNanos <= 0L) {
      throw new SocketTimeoutException("Local control read deadline exceeded");
    }
    int timeoutMs = (int) Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
    if (timeoutMs != lastTimeoutMs) {
      socket.setSoTimeout(timeoutMs);
    }
    return timeoutMs;
  }

  private static int indexOfSpace(byte[] line) {
    for (int i = 0; i < line.length; i++) {
      if (line[i] == ' ') {
        return i;
      }
    }
    return -1;
  }

  private static Command parseVerb(byte[] line, int length) {
    if (length != 4) {
      return Command.NONE;
    }
    String verb = new String(line, 0, length, StandardCharsets.US_ASCII);
    if ("STOP".equals(verb)) {
      return Command.STOP;
    }
    if ("PING".equals(verb)) {
      return Command.PING;
    }
    return Command.NONE;
  }

  private static boolean isPrintableToken(byte[] line, int offset) {
    for (int i = offset; i < line.length; i++) {
      int b = line[i] & 0xFF;
      if (b <= 0x20 || b >= 0x7F) {
        return false;
      }
    }
    return true;
  }

  private static void writeReply(Socket socket, String text) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(text.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }

    closed = true;
    synchronized (backoffLock) {
      backoffLock.notifyAll();
    }
    try {
      server.close();
    } catch (IOException failure) {
      warnCleanup("listener", failure);
    }
    workers.shutdownNow();
    try {
      deleteOwnedStateFile();
    } catch (IOException failure) {
      warnCleanup("state file", failure);
    } finally {
      try {
        deleteLockFileIfSafe();
      } catch (IOException failure) {
        warnCleanup("owner lock file", failure);
      } finally {
        try {
          ownership.close();
        } catch (IOException failure) {
          warnCleanup("owner lock", failure);
        }
      }
      try {
        if (!Files.isSymbolicLink(lockPath)) {
          Files.deleteIfExists(lockPath);
        }
      } catch (IOException failure) {
        warnCleanup("lock file", failure);
      }
    }
  }

  private void deleteOwnedStateFile() throws IOException {
    if (!Files.exists(state, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(state)
        || !Files.isRegularFile(state, LinkOption.NOFOLLOW_LINKS)
        || Files.size(state) > MAX_STATE_FILE_BYTES) {
      return;
    }
    String content = Files.readString(state, StandardCharsets.UTF_8);
    if (content.contains("\"token\":\"" + token + "\"")) {
      Files.deleteIfExists(state);
    }
  }

  private void deleteOwnedStateFile() throws IOException {
    BasicFileAttributes attrs = readAttributesNoFollow(state);
    if (attrs == null) {
      return;
    }
    if (attrs.isSymbolicLink() || !attrs.isRegularFile() || attrs.size() > MAX_STATE_FILE_BYTES) {
      warnCleanup("state file", "skipped unsafe or oversized file");
      return;
    }
    byte[] buffer = new byte[MAX_STATE_FILE_BYTES + 1];
    int total = 0;
    try (InputStream in = Files.newInputStream(state, LinkOption.NOFOLLOW_LINKS)) {
      while (total < buffer.length) {
        int read = in.read(buffer, total, buffer.length - total);
        if (read < 0) {
          break;
        }
        total += read;
      }
    }
    if (total > MAX_STATE_FILE_BYTES) {
      warnCleanup("state file", "skipped oversized file");
      return;
    }
    String content = new String(buffer, 0, total, StandardCharsets.UTF_8);
    if (content.contains(token)) {
      Files.deleteIfExists(state);
    }
  }

  private void deleteLockFileIfSafe() throws IOException {
    BasicFileAttributes attrs = readAttributesNoFollow(lockPath);
    if (attrs == null) {
      return;
    }
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      warnCleanup("owner lock file", "skipped unsafe lock file");
      return;
    }
    Files.deleteIfExists(lockPath);
  }

  private static void warnCleanup(String operation, IOException failure) {
    // Keep the control token and local paths out of the lifecycle log.
    log.log(
        System.Logger.Level.WARNING,
        "Local control cleanup ({0}): {1}",
        operation,
        failure.getClass().getSimpleName());
  }

  private static void warnCleanup(String operation, String reason) {
    log.log(System.Logger.Level.WARNING, "Local control cleanup ({0}): {1}", operation, reason);
  }
}
