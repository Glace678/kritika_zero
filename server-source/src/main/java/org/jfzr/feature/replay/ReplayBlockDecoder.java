// 【模块职责】严格解析并校验 KD2 v1 录像归档头、块索引、Zstd 有界解压、CRC32 与逐帧差分块。
// 【上下游】接收 .kd2 归档路径与可信 Zstd 可执行路径，输出确定性的匿名整数帧三维数组。
// 【不变量】无状态只读解析；单次调用独占临时目录并在结束时清理；拒绝超限块、篡改与尾部垃圾字节。
// 【修改指南】修改通道数或头部布局须同步升级版本，并通过 L034ReplayCodecSecurityTest 验证往返与异常边界。
package org.jfzr.feature.replay;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;

public final class ReplayBlockDecoder {
  static final byte[] FILE_MAGIC = {'K', 'D', '2', 'P', '1', '8', 1, 10};
  static final int HEADER_BYTES = 32;
  static final int INDEX_MAGIC = 0x49445831;
  static final int INDEX_ENTRY_BYTES = 24;
  static final int MAX_RATE = 120;
  static final int MAX_FRAMES = 432000;
  static final int MAX_BLOCKS = 432000;
  static final long MAX_ARCHIVE_BYTES = 144L * 1024 * 1024;

  public record Header(
      MatchReplayArchiveService.Source source,
      int tracks,
      int rate,
      int channels,
      int span,
      int frames,
      int blockCount,
      long indexOffset) {}

  public record DecodedReplay(Header header, int[][][] frames) {}

  private record BlockEntry(long offset, int compressed, int raw, int crc, int frames) {}

  private ReplayBlockDecoder() {}

  public static DecodedReplay decode(Path archive, Path compressor) throws IOException {
    Objects.requireNonNull(archive, "archive path required");
    Objects.requireNonNull(compressor, "compressor path required");
    Path validated = validateArchiveFile(archive);
    long fileSize = Files.size(validated);
    if (fileSize < HEADER_BYTES + 4L || fileSize > MAX_ARCHIVE_BYTES) {
      throw new IOException("kd2 archive size out of bounds");
    }
    Path scratch = Files.createTempDirectory("p18-decode-");
    try {
      var zstd = new ReplayCompression(compressor, scratch);
      return decodeWithCompression(validated, fileSize, zstd);
    } finally {
      cleanupScratch(scratch);
    }
  }

  private static Path validateArchiveFile(Path archive) throws IOException {
    Path normalized = archive.toAbsolutePath().normalize();
    Path parent = normalized.getParent();
    Path fileName = normalized.getFileName();
    if (parent == null
        || fileName == null
        || Files.isSymbolicLink(parent)
        || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("kd2 archive parent must be a real directory");
    }
    if (Files.isSymbolicLink(archive)
        || Files.isSymbolicLink(normalized)
        || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("kd2 archive file not found or symlink rejected");
    }
    Path realParent = parent.toRealPath();
    Path resolved = realParent.resolve(fileName).normalize();
    if (!realParent.equals(resolved.getParent())
        || Files.isSymbolicLink(resolved)
        || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("kd2 archive file not found or symlink rejected");
    }
    return resolved;
  }

  private static DecodedReplay decodeWithCompression(
      Path archive, long fileSize, ReplayCompression zstd) throws IOException {
    try (var raf = new RandomAccessFile(archive.toFile(), "r")) {
      Header header = parseHeader(raf, fileSize);
      List<BlockEntry> entries = parseIndex(raf, header);
      int[][][] allFrames = new int[header.frames()][][];
      int cursor = 0;
      for (BlockEntry entry : entries) {
        int[][][] blockFrames = readAndDecodeBlock(raf, zstd, header.tracks(), entry);
        System.arraycopy(blockFrames, 0, allFrames, cursor, blockFrames.length);
        cursor += blockFrames.length;
      }
      if (cursor != header.frames()) {
        throw new IOException("kd2 decoded frame count mismatch");
      }
      return new DecodedReplay(header, allFrames);
    }
  }

  private static Header parseHeader(RandomAccessFile raf, long fileSize) throws IOException {
    byte[] magic = new byte[FILE_MAGIC.length];
    raf.readFully(magic);
    if (!Arrays.equals(magic, FILE_MAGIC)) {
      throw new IOException("invalid kd2 file magic");
    }
    int sourceOrd = raf.readUnsignedByte();
    MatchReplayArchiveService.Source[] sources = MatchReplayArchiveService.Source.values();
    if (sourceOrd >= sources.length) {
      throw new IOException("invalid kd2 source ordinal");
    }
    int tracks = raf.readUnsignedByte();
    int rate = raf.readUnsignedShort();
    int channels = raf.readUnsignedByte();
    int reserved = raf.readUnsignedByte();
    int span = raf.readUnsignedShort();
    int totalFrames = raf.readInt();
    int blockCount = raf.readInt();
    long indexOffset = raf.readLong();
    validateHeaderFields(
        tracks, rate, channels, reserved, span, totalFrames, blockCount, indexOffset, fileSize);
    return new Header(
        sources[sourceOrd], tracks, rate, channels, span, totalFrames, blockCount, indexOffset);
  }

  private static void validateHeaderFields(
      int tracks,
      int rate,
      int channels,
      int reserved,
      int span,
      int totalFrames,
      int blockCount,
      long indexOffset,
      long fileSize)
      throws IOException {
    if (tracks < ReplayBlockEncoder.MIN_TRACKS || tracks > ReplayBlockEncoder.MAX_TRACKS) {
      throw new IOException("kd2 tracks out of range");
    }
    if (rate < 1 || rate > MAX_RATE || span != rate * 5) {
      throw new IOException("kd2 rate or span out of range");
    }
    if (channels != ReplayBlockEncoder.CHANNELS || reserved != 0) {
      throw new IOException("kd2 channel layout invalid");
    }
    if (totalFrames < 1 || totalFrames > MAX_FRAMES) {
      throw new IOException("kd2 frame count out of range");
    }
    if (blockCount < 1 || blockCount > MAX_BLOCKS || blockCount > totalFrames) {
      throw new IOException("kd2 block count out of range");
    }
    long expectedSize = indexOffset + 4L + (long) blockCount * INDEX_ENTRY_BYTES;
    if (indexOffset < HEADER_BYTES || indexOffset >= fileSize || expectedSize != fileSize) {
      throw new IOException("kd2 index offset or trailing bytes mismatch");
    }
  }

  private static List<BlockEntry> parseIndex(RandomAccessFile raf, Header header)
      throws IOException {
    raf.seek(header.indexOffset());
    if (raf.readInt() != INDEX_MAGIC) {
      throw new IOException("invalid kd2 index magic");
    }
    var entries = new ArrayList<BlockEntry>(header.blockCount());
    long minOffset = HEADER_BYTES;
    long totalFrames = 0;
    for (int i = 0; i < header.blockCount(); i++) {
      BlockEntry entry = readIndexEntry(raf, header, minOffset);
      entries.add(entry);
      minOffset = entry.offset() + entry.compressed();
      totalFrames += entry.frames();
      if (totalFrames > header.frames()) {
        throw new IOException("kd2 block frames exceed header total");
      }
    }
    if (totalFrames != header.frames()) {
      throw new IOException("kd2 block frames do not match header total");
    }
    return entries;
  }

  private static BlockEntry readIndexEntry(RandomAccessFile raf, Header header, long minOffset)
      throws IOException {
    long offset = raf.readLong();
    int compressed = raf.readInt();
    int raw = raf.readInt();
    int crc = raf.readInt();
    int frames = raf.readUnsignedShort();
    int reserved = raf.readUnsignedShort();
    if (reserved != 0) {
      throw new IOException("kd2 index entry reserved bytes non-zero");
    }
    if (compressed < ReplayCompression.MIN_COMPRESSED_BLOCK_BYTES
        || compressed > ReplayCompression.MAX_COMPRESSED_BLOCK_BYTES) {
      throw new IOException("kd2 block compressed length out of range");
    }
    if (raw < 1 || raw > ReplayCompression.MAX_RAW_BLOCK_BYTES) {
      throw new IOException("kd2 block raw length out of range");
    }
    if (frames < 1 || frames > header.span()) {
      throw new IOException("kd2 block frame count out of range");
    }
    if (offset < minOffset || offset > header.indexOffset() - compressed) {
      throw new IOException("kd2 block offset out of bounds or overlapping");
    }
    return new BlockEntry(offset, compressed, raw, crc, frames);
  }

  private static int[][][] readAndDecodeBlock(
      RandomAccessFile raf, ReplayCompression zstd, int tracks, BlockEntry entry)
      throws IOException {
    byte[] compressed = new byte[entry.compressed()];
    raf.seek(entry.offset());
    raf.readFully(compressed);
    byte[] raw = zstd.decompress(compressed, entry.raw());
    var crc = new CRC32();
    crc.update(raw);
    if ((int) crc.getValue() != entry.crc()) {
      throw new IOException("kd2 block crc32 mismatch");
    }
    return decodeBlock(raw, tracks, entry.frames());
  }

  public static int[][][] decodeBlock(byte[] raw, int tracks, int expectedFrames)
      throws IOException {
    if (raw == null || raw.length < 1 || raw.length > ReplayCompression.MAX_RAW_BLOCK_BYTES) {
      throw new IOException("kd2 raw block size out of bounds");
    }
    if (tracks < ReplayBlockEncoder.MIN_TRACKS || tracks > ReplayBlockEncoder.MAX_TRACKS) {
      throw new IOException("kd2 tracks out of range");
    }
    if (expectedFrames < 1 || expectedFrames > 0xFFFF) {
      throw new IOException("kd2 expected frame count out of range");
    }
    int[][] state = new int[tracks][ReplayBlockEncoder.CHANNELS];
    int[][][] result = new int[expectedFrames][][];
    int[] cursor = {0};
    long validTrackMask = (1L << tracks) - 1L;
    for (int f = 0; f < expectedFrames; f++) {
      decodeFrame(raw, cursor, state, tracks, validTrackMask, f == 0);
      result[f] = copyFrame(state);
    }
    if (cursor[0] != raw.length) {
      throw new IOException("kd2 block has trailing bytes");
    }
    return result;
  }

  private static void decodeFrame(
      byte[] raw, int[] cursor, int[][] state, int tracks, long validTrackMask, boolean isKey)
      throws IOException {
    long trackMask = readVarint(raw, cursor);
    if ((trackMask & ~validTrackMask) != 0L) {
      throw new IOException("kd2 track mask out of range");
    }
    if (isKey && trackMask != validTrackMask) {
      throw new IOException("kd2 keyframe missing tracks");
    }
    for (int t = 0; t < tracks; t++) {
      if (((trackMask >>> t) & 1L) != 0L) {
        decodeTrack(raw, cursor, state[t], isKey);
      }
    }
  }

  private static void decodeTrack(byte[] raw, int[] cursor, int[] trackState, boolean isKey)
      throws IOException {
    long validChanMask = (1L << ReplayBlockEncoder.CHANNELS) - 1L;
    long chanMask = readVarint(raw, cursor);
    if (chanMask == 0L || (chanMask & ~validChanMask) != 0L) {
      throw new IOException("kd2 channel mask invalid");
    }
    if (isKey && chanMask != validChanMask) {
      throw new IOException("kd2 keyframe missing channels");
    }
    for (int c = 0; c < ReplayBlockEncoder.CHANNELS; c++) {
      if (((chanMask >>> c) & 1L) != 0L) {
        trackState[c] = decodeChannelValue(raw, cursor, isKey ? 0L : trackState[c]);
      }
    }
  }

  private static int decodeChannelValue(byte[] raw, int[] cursor, long base) throws IOException {
    long zz = readVarint(raw, cursor);
    long delta = (zz >>> 1) ^ -(zz & 1L);
    long value = base + delta;
    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
      throw new IOException("kd2 channel value out of int32 range");
    }
    return (int) value;
  }

  private static long readVarint(byte[] raw, int[] cursor) throws IOException {
    int pos = cursor[0];
    long result = 0L;
    for (int shift = 0; shift <= 63; shift += 7) {
      if (pos >= raw.length) {
        throw new IOException("kd2 truncated varint");
      }
      int b = raw[pos++] & 0xFF;
      if (shift == 63 && (b & 0xFE) != 0) {
        throw new IOException("kd2 varint overflow");
      }
      result |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) {
        cursor[0] = pos;
        return result;
      }
    }
    throw new IOException("kd2 varint too long");
  }

  private static int[][] copyFrame(int[][] state) {
    int[][] copy = new int[state.length][];
    for (int t = 0; t < state.length; t++) {
      copy[t] = state[t].clone();
    }
    return copy;
  }

  private static void cleanupScratch(Path scratch) throws IOException {
    if (!Files.exists(scratch)) {
      return;
    }
    try (var entries = Files.list(scratch)) {
      for (Path p : entries.toList()) {
        Files.deleteIfExists(p);
      }
    }
    Files.deleteIfExists(scratch);
  }
}
