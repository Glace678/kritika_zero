// 【模块职责】逐帧写入本工程 KD2 v1：每五秒重置为完整状态，附可随机寻位的 Zstd 块索引。
// 【上下游】主动授权的匿名整数帧和新目标文件；观测源自己决定哪些字段有依据。
// 【不变量】不接旧私有录像，不读网络包或身份资料；未封存时不发布半个文件。
// 【修改指南】十一通道依次 xyz 毫单位、朝向百分度、技能 ID、HP、MP、韧性、承伤、标志、造成伤害；缺值用 UNKNOWN。
package org.jfzr.feature.replay;

import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Objects;
import java.util.zip.CRC32;

public final class MatchReplayArchiveService implements AutoCloseable {
  public static final int UNKNOWN = Integer.MIN_VALUE;

  public enum Source {
    CONTROLLED_FIXTURE,
    OBSERVED_DOJO,
    AUTHORIZED_MATCH
  }

  private record Block(long offset, int compressed, int raw, int crc, int frames) {}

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
    if (rate < 1 || rate > 120 || actors < 1 || actors > 16) {
      throw new IllegalArgumentException("bounded replay rate and tracks required");
    }
    Objects.requireNonNull(target);
    Objects.requireNonNull(source);
    Path normalized = target.toAbsolutePath().normalize();
    Path parent = normalized.getParent();
    if (parent == null || !Files.isDirectory(parent) || Files.exists(normalized)) {
      throw new IOException("new replay target required");
    }
    Path realParent = parent.toRealPath();
    destination = realParent.resolve(normalized.getFileName());
    if (Files.exists(destination)) {
      throw new IOException("new replay target required");
    }
    scratch = Files.createTempDirectory(realParent, ".p18-record-");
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
      if (file.length() + compressed.length > 128L * 1024 * 1024) {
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
      closed = true;
      try {
        return Files.move(stage, destination);
      } finally {
        cleanup();
      }
    } catch (IOException | RuntimeException e) {
      failed = true;
      throw e;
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
}
