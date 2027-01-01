// 【模块职责】逐帧写入本工程 KD2 v1：每五秒重置为完整状态，附可随机寻位的 Zstd 块索引与目录隔离配额。
// 【上下游】主动授权的匿名整数帧与受控归档根目录；观测源自己决定哪些字段有依据。
// 【不变量】拒绝软链穿越与路径逃逸，单文件含尾块不超过 128 MiB；未封存或失败时不留半成品与临时目录。
// 【修改指南】十一通道依次 xyz 毫单位、朝向百分度、技能 ID、HP、MP、韧性、承伤、标志、造成伤害；缺值用 UNKNOWN。
package org.jfzr.feature.replay;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

public final class MatchReplayArchiveService implements AutoCloseable {
  public static final int UNKNOWN = Integer.MIN_VALUE;
  public static final long MAX_ARCHIVE_BYTES = 128L * 1024 * 1024;
  public static final long DEFAULT_DIRECTORY_QUOTA_BYTES = 512L * 1024 * 1024;
  public static final int DEFAULT_DIRECTORY_MAX_FILES = 256;

  private static final int INDEX_TRAILER_HEADER_BYTES = 4;
  private static final int INDEX_ENTRY_BYTES = 24;
  private static final String ARCHIVE_SUFFIX = ".kd2";
  private static final Pattern REPLAY_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,96}");

  public enum Source {
    CONTROLLED_FIXTURE,
    OBSERVED_DOJO,
    AUTHORIZED_MATCH
  }

  private record Block(long offset, int compressed, int raw, int crc, int frames) {}

  private record ArchiveEntry(Path path, long size, long lastModifiedMillis, String name) {}

  private final Path archiveRoot;
  private final long directoryQuotaBytes;
  private final int directoryMaxFiles;
  private final Path destination, scratch, stage;
  private final RandomAccessFile file;
  private final ReplayCompression zstd;
  private final ReplayBlockEncoder encoder;
  private final ArrayList<Block> index = new ArrayList<>();
  private final int span;
  private int frames;
  private boolean closed;
  private boolean failed;

  public MatchReplayArchiveService(
      Path target, Path compressor, Source source, int rate, int actors) throws IOException {
    this(validateStandaloneTarget(target), null, 0L, 0, compressor, source, rate, actors);
  }

  public MatchReplayArchiveService(
      Path archiveRoot,
      String replayId,
      Path compressor,
      Source source,
      int rate,
      int actors,
      long maxDirectoryBytes,
      int maxDirectoryFiles)
      throws IOException {
    this(
        resolveReplayPath(archiveRoot, replayId),
        resolveRealDirectory(archiveRoot),
        requirePositiveBytes(maxDirectoryBytes),
        requirePositiveFiles(maxDirectoryFiles),
        compressor,
        source,
        rate,
        actors);
  }

  public static MatchReplayArchiveService openInRoot(
      Path archiveRoot, String replayId, Path compressor, Source source, int rate, int actors)
      throws IOException {
    return openInRoot(
        archiveRoot,
        replayId,
        compressor,
        source,
        rate,
        actors,
        DEFAULT_DIRECTORY_QUOTA_BYTES,
        DEFAULT_DIRECTORY_MAX_FILES);
  }

  public static MatchReplayArchiveService openInRoot(
      Path archiveRoot,
      String replayId,
      Path compressor,
      Source source,
      int rate,
      int actors,
      long maxDirectoryBytes,
      int maxDirectoryFiles)
      throws IOException {
    return new MatchReplayArchiveService(
        archiveRoot,
        replayId,
        compressor,
        source,
        rate,
        actors,
        maxDirectoryBytes,
        maxDirectoryFiles);
  }

  public static Path resolveReplayPath(Path archiveRoot, String replayId) throws IOException {
    Path candidate = resolveCandidateInRoot(archiveRoot, replayId);
    if (targetExistsOrSymlink(candidate)) {
      throw new IOException("new replay target required");
    }
    return candidate;
  }

  public static Path resolveExistingReplayPath(Path archiveRoot, String replayId)
      throws IOException {
    Path candidate = resolveCandidateInRoot(archiveRoot, replayId);
    BasicFileAttributes attrs =
        Files.readAttributes(candidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      throw new IOException("existing regular replay archive required");
    }
    if (!candidate.toRealPath().equals(candidate)) {
      throw new IOException("replay path escapes archive root");
    }
    return candidate;
  }

  private static Path resolveCandidateInRoot(Path archiveRoot, String replayId) throws IOException {
    String fileName = validateReplayId(replayId);
    Path realRoot = resolveRealDirectory(archiveRoot);
    Path candidate = realRoot.resolve(fileName).normalize();
    if (!realRoot.equals(candidate.getParent()) || !candidate.startsWith(realRoot)) {
      throw new IOException("replay path escapes archive root");
    }
    return candidate;
  }

  public static int enforceDirectoryQuota(Path archiveRoot, long maxTotalBytes, int maxFiles)
      throws IOException {
    requirePositiveBytes(maxTotalBytes);
    requirePositiveFiles(maxFiles);
    Path realRoot = resolveRealDirectory(archiveRoot);
    return enforceDirectoryQuotaInternal(realRoot, maxTotalBytes, maxFiles);
  }

  private MatchReplayArchiveService(
      Path resolvedDestination,
      Path controlledRoot,
      long maxDirectoryBytes,
      int maxDirectoryFiles,
      Path compressor,
      Source source,
      int rate,
      int actors)
      throws IOException {
    if (rate < 1 || rate > 120 || actors < 1 || actors > 16) {
      throw new IllegalArgumentException("bounded replay rate and tracks required");
    }
    Objects.requireNonNull(source);
    archiveRoot = controlledRoot;
    directoryQuotaBytes = maxDirectoryBytes;
    directoryMaxFiles = maxDirectoryFiles;
    destination = resolvedDestination;
    scratch = Files.createTempDirectory(destination.getParent(), ".p18-record-");
    stage = scratch.resolve("record.part");
    try {
      zstd = new ReplayCompression(compressor, scratch);
      file = new RandomAccessFile(stage.toFile(), "rw");
    } catch (IOException | RuntimeException e) {
      cleanup();
      throw e;
    }
    encoder = new ReplayBlockEncoder(actors);
    span = rate * 5;
    writeHeader(source, actors, rate);
  }

  private void writeHeader(Source source, int actors, int rate) throws IOException {
    try {
      file.write(new byte[] {'K', 'D', '2', 'P', '1', '8', 1, 10});
      file.writeByte(source.ordinal());
      file.writeByte(actors);
      file.writeShort(rate);
      file.writeByte(ReplayBlockEncoder.CHANNELS);
      file.writeByte(0);
      file.writeShort(span);
      file.writeInt(0);
      file.writeInt(0);
      file.writeLong(0);
    } catch (IOException | RuntimeException e) {
      close();
      throw e;
    }
  }

  public void append(int[][] sample) throws IOException {
    requireOpen();
    if (frames >= 432000) {
      throw new IOException("replay frame limit reached");
    }
    encoder.add(sample);
    frames++;
    if (encoder.count() >= span) {
      writeBlock();
    }
  }

  private void writeBlock() throws IOException {
    try {
      int count = encoder.count();
      if (count < 1 || count > 0xFFFF) {
        throw new IOException("replay block frame count out of range");
      }
      byte[] raw = encoder.bytes();
      byte[] compressed = zstd.compress(raw);
      CRC32 crc = new CRC32();
      crc.update(raw);
      long trailerBytes = INDEX_TRAILER_HEADER_BYTES + INDEX_ENTRY_BYTES * (index.size() + 1L);
      if (file.length() + compressed.length + trailerBytes > MAX_ARCHIVE_BYTES) {
        throw new IOException("replay size limit reached");
      }
      index.add(
          new Block(
              file.getFilePointer(),
              compressed.length,
              raw.length,
              (int) crc.getValue(),
              count));
      file.write(compressed);
      encoder.reset();
    } catch (IOException | RuntimeException e) {
      failed = true;
      encoder.reset();
      throw e;
    }
  }

  public Path seal() throws IOException {
    requireOpen();
    if (frames == 0) {
      throw new IllegalStateException("empty replay cannot be published");
    }
    try {
      if (encoder.count() > 0) {
        writeBlock();
      }
      writeIndexAndSync();
      if (archiveRoot != null) {
        long incomingBytes = Files.size(stage);
        if (incomingBytes > directoryQuotaBytes) {
          throw new IOException("replay archive exceeds directory quota");
        }
        enforceDirectoryQuotaInternal(
            archiveRoot, directoryQuotaBytes - incomingBytes, directoryMaxFiles - 1);
      }
      Path published = publishStage();
      closed = true;
      cleanup();
      return published;
    } catch (IOException | RuntimeException e) {
      failed = true;
      abortAfterFailure(e);
      throw e;
    }
  }

  private void writeIndexAndSync() throws IOException {
    long offset = file.getFilePointer();
    file.writeInt(0x49445831);
    for (var row : index) {
      writeEntry(row);
    }
    file.seek(16);
    file.writeInt(frames);
    file.writeInt(index.size());
    file.writeLong(offset);
    file.getFD().sync();
    file.close();
  }

  private Path publishStage() throws IOException {
    if (Files.isSymbolicLink(destination.getParent()) || targetExistsOrSymlink(destination)) {
      throw new IOException("new replay target required");
    }
    try {
      return Files.move(stage, destination, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      if (Files.isSymbolicLink(destination.getParent()) || targetExistsOrSymlink(destination)) {
        throw new IOException("new replay target required", e);
      }
      return Files.move(stage, destination);
    }
  }

  private void abortAfterFailure(Throwable primary) {
    closed = true;
    try {
      file.close();
    } catch (IOException | RuntimeException secondary) {
      primary.addSuppressed(secondary);
    }
    try {
      cleanup();
    } catch (IOException | RuntimeException secondary) {
      primary.addSuppressed(secondary);
    }
  }

  private void writeEntry(Block row) throws IOException {
    if (row.frames() < 1 || row.frames() > 0xFFFF) {
      throw new IOException("replay block frame count out of range");
    }
    file.writeLong(row.offset());
    file.writeInt(row.compressed());
    file.writeInt(row.raw());
    file.writeInt(row.crc());
    file.writeShort(row.frames());
    file.writeShort(0);
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("replay is closed");
    }
    if (failed) {
      throw new IllegalStateException("replay has failed");
    }
  }

  private void cleanup() throws IOException {
    Files.deleteIfExists(scratch.resolve("block.raw"));
    Files.deleteIfExists(scratch.resolve("block.zst"));
    Files.deleteIfExists(stage);
    Files.deleteIfExists(scratch);
  }

  public static ReplayBlockDecoder.DecodedReplay readArchive(Path archive, Path compressor)
      throws IOException {
    return ReplayBlockDecoder.decode(archive, compressor);
  }

  public static ReplayBlockDecoder.DecodedReplay readArchiveInRoot(
      Path archiveRoot, String replayId, Path compressor) throws IOException {
    Objects.requireNonNull(compressor, "compressor path required");
    Path resolvedArchive = resolveExistingReplayPath(archiveRoot, replayId);
    return ReplayBlockDecoder.decodeInRoot(
        resolvedArchive.getParent(), resolvedArchive, compressor);
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      file.close();
    } finally {
      cleanup();
    }
  }

  private static Path validateStandaloneTarget(Path target) throws IOException {
    Objects.requireNonNull(target);
    Path normalized = target.toAbsolutePath().normalize();
    Path parent = normalized.getParent();
    Path fileName = normalized.getFileName();
    if (parent == null || fileName == null || targetExistsOrSymlink(normalized)) {
      throw new IOException("new replay target required");
    }
    if (Files.isSymbolicLink(parent)
        || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("new replay target required");
    }
    Path realParent = parent.toRealPath();
    Path resolved = realParent.resolve(fileName).normalize();
    if (!realParent.equals(resolved.getParent()) || targetExistsOrSymlink(resolved)) {
      throw new IOException("new replay target required");
    }
    return resolved;
  }

  private static Path resolveRealDirectory(Path archiveRoot) throws IOException {
    Objects.requireNonNull(archiveRoot, "archiveRoot");
    Path normalizedRoot = archiveRoot.toAbsolutePath().normalize();
    if (Files.isSymbolicLink(normalizedRoot)
        || !Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("archive root must be a real directory");
    }
    return normalizedRoot.toRealPath();
  }

  private static String validateReplayId(String replayId) throws IOException {
    if (replayId == null || replayId.isEmpty()) {
      throw new IOException("invalid replay id");
    }
    if (replayId.equals(".")
        || replayId.equals("..")
        || replayId.contains("..")
        || replayId.equals(ARCHIVE_SUFFIX)
        || !REPLAY_ID_PATTERN.matcher(replayId).matches()) {
      throw new IOException("invalid replay id");
    }
    return replayId.endsWith(ARCHIVE_SUFFIX) ? replayId : replayId + ARCHIVE_SUFFIX;
  }

  private static boolean targetExistsOrSymlink(Path path) {
    return Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path);
  }

  private static long requirePositiveBytes(long maxTotalBytes) {
    if (maxTotalBytes < 1L) {
      throw new IllegalArgumentException("bounded directory quota required");
    }
    return maxTotalBytes;
  }

  private static int requirePositiveFiles(int maxFiles) {
    if (maxFiles < 1) {
      throw new IllegalArgumentException("bounded directory file limit required");
    }
    return maxFiles;
  }

  private static int enforceDirectoryQuotaInternal(
      Path realRoot, long maxTotalBytes, int maxFiles) throws IOException {
    List<ArchiveEntry> archives = collectArchives(realRoot);
    archives.sort(
        Comparator.comparingLong(ArchiveEntry::lastModifiedMillis)
            .thenComparing(ArchiveEntry::name));
    long totalBytes = 0L;
    for (ArchiveEntry entry : archives) {
      totalBytes += entry.size();
    }
    int remainingFiles = archives.size();
    int evicted = 0;
    for (ArchiveEntry victim : archives) {
      if (totalBytes <= maxTotalBytes && remainingFiles <= maxFiles) {
        break;
      }
      if (evictRegularArchive(victim.path())) {
        totalBytes -= victim.size();
        remainingFiles--;
        evicted++;
      }
    }
    return evicted;
  }

  private static List<ArchiveEntry> collectArchives(Path realRoot) throws IOException {
    List<ArchiveEntry> archives = new ArrayList<>();
    try (var stream = Files.list(realRoot)) {
      var iterator = stream.iterator();
      while (iterator.hasNext()) {
        ArchiveEntry entry = inspectArchiveEntry(realRoot, iterator.next());
        if (entry != null) {
          archives.add(entry);
        }
      }
    }
    return archives;
  }

  private static ArchiveEntry inspectArchiveEntry(Path realRoot, Path entry) throws IOException {
    if (!realRoot.equals(entry.getParent())) {
      return null;
    }
    String name = entry.getFileName().toString();
    if (!name.endsWith(ARCHIVE_SUFFIX)) {
      return null;
    }
    try {
      BasicFileAttributes attrs =
          Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
        return null;
      }
      return new ArchiveEntry(entry, attrs.size(), attrs.lastModifiedTime().toMillis(), name);
    } catch (NoSuchFileException vanished) {
      return null;
    }
  }

  private static boolean evictRegularArchive(Path path) throws IOException {
    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    return Files.deleteIfExists(path);
  }
}
