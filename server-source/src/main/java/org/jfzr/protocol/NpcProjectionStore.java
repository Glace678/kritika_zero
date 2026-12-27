/* 【模块职责】保存本机 NPC 选定字段的可丢弃索引，精确匹配原 XML 字节后才复用。
 * 【上游入口与下游输出】NpcXmlCatalog 提供排序文件和解析结果；索引只写入本机用户缓存，不写资源目录。
 * 【线程模型与不变量】独立进程先写临时文件再原子替换；损坏、旧格式和失效快照均从 XML 重建。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持来源路径顺序、内容摘要、载荷校验与首次定义优先；不用对象反序列化。
 */
package org.jfzr.protocol;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class NpcProjectionStore {
  private static final Logger LOG = LoggerFactory.getLogger(NpcProjectionStore.class);
  // Bump the format when the selected fields or their interpretation changes.
  private static final int MAGIC = 0x4e504331;
  private static final int HASH = 32;
  private static final int MAX_BYTES = 24 * 1024 * 1024;
  // StAX reuses tag names. Do the same when decoding a local projection rather than
  // retaining thousands of separately decoded copies of "Scale", "AiScript", etc.
  private static final Map<String, String> LABELS = NpcXmlCatalog.FIELDS.stream()
      .collect(java.util.stream.Collectors.toUnmodifiableMap(label -> label, label -> label));
  private final Path directory;
  private final Path file;

  NpcProjectionStore(Path directory) {
    this.directory = directory;
    String setting = System.getProperty("jfzr.npcProjectionCache", "");
    if ("off".equalsIgnoreCase(setting)) {
      file = null;
      return;
    }
    Path home = setting.isBlank()
        ? Path.of(System.getProperty("user.home"), ".cache", "kritika", "npc-projection")
        : Path.of(setting).toAbsolutePath().normalize();
    Path resources = directory.getParent().getParent().getParent();
    byte[] directoryName = directory.toString().getBytes(StandardCharsets.UTF_8);
    String identity = HexFormat.of().formatHex(digest().digest(directoryName));
    file = home.startsWith(resources) ? null : home.resolve(identity + ".npc1");
  }

  static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("The Java runtime has no SHA-256", impossible);
    }
  }

  byte[] sources(List<Path> files, List<byte[]> hashes) {
    var summary = digest();
    for (int index = 0; index < files.size(); index++) {
      byte[] path = directory.relativize(files.get(index)).toString().replace('\\', '/')
          .getBytes(StandardCharsets.UTF_8);
      summary.update(path);
      summary.update((byte) 0); // NUL is not a legal file-name character.
      summary.update(hashes.get(index));
    }
    return summary.digest();
  }

  private byte[] sources(List<Path> files) throws IOException {
    var hashes = new java.util.ArrayList<byte[]>(files.size());
    byte[] buffer = new byte[65536];
    for (Path source : files) {
      var part = digest();
      try (InputStream input = Files.newInputStream(source)) {
        int count;
        while ((count = input.read(buffer)) != -1) {
          part.update(buffer, 0, count);
        }
      }
      hashes.add(part.digest());
    }
    return sources(files, hashes);
  }

  NpcXmlCatalog.Fragment read(List<Path> files) throws IOException {
    if (file == null || !Files.isRegularFile(file)) {
      return null;
    }
    // Missing or unreadable originals are real input errors, not usable cached data.
    byte[] source = sources(files);
    try {
      long size = Files.size(file);
      if (size < 4 + 2 * HASH || size > MAX_BYTES) {
        return null;
      }
      byte[] bytes;
      try (var stream = new BufferedInputStream(Files.newInputStream(file))) {
        bytes = stream.readNBytes((int)size);
        if (bytes.length != size || stream.read() >= 0) {
          return null;
        }
      }
      return decode(bytes, source);
    } catch (IOException invalid) {
      LOG.debug("NPC projection unavailable; rebuilding {}: {}", file, invalid.toString());
      return null;
    }
  }

  private static NpcXmlCatalog.Fragment decode(byte[] bytes, byte[] expected) throws IOException {
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (in.readInt() != MAGIC || !Arrays.equals(in.readNBytes(HASH), expected)) {
        return null;
      }
      byte[] check = in.readNBytes(HASH);
      var actual = digest();
      actual.update(bytes, 4 + 2 * HASH, bytes.length - 4 - 2 * HASH);
      if (!Arrays.equals(actual.digest(), check)) {
        return null;
      }
      var common = new HashMap<NpcXmlCatalog.Field, NpcXmlCatalog.Field>();
      var base = readRecords(in, common);
      var named = readRecords(in, common);
      if (in.read() != -1) {
        throw new IOException("trailing NPC projection bytes");
      }
      return new NpcXmlCatalog.Fragment(base, named, expected);
    }
  }

  private static Map<String, Map<String, NpcXmlCatalog.Field>> readRecords(
      DataInputStream in, Map<NpcXmlCatalog.Field, NpcXmlCatalog.Field> common) throws IOException {
    int count = in.readInt();
    if (count < 0 || count > 150000) {
      throw new IOException("unusable NPC record count");
    }
    var records = new HashMap<String, Map<String, NpcXmlCatalog.Field>>();
    for (int index = 0; index < count; index++) {
      String id = in.readUTF();
      var fields = readFields(in, id, common);
      var identity = fields.get("Id");
      if (identity == null || !id.equals(identity.value()) || records.put(id, Map.copyOf(fields)) != null) {
        throw new IOException("invalid NPC identity");
      }
    }
    return Map.copyOf(records);
  }

  private static Map<String, NpcXmlCatalog.Field> readFields(
      DataInputStream in, String id, Map<NpcXmlCatalog.Field, NpcXmlCatalog.Field> common) throws IOException {
    int count = in.readUnsignedByte();
    if (count == 0 || count > NpcXmlCatalog.FIELDS.size()) {
      throw new IOException("unusable NPC field count");
    }
    var fields = new LinkedHashMap<String, NpcXmlCatalog.Field>();
    for (int field = 0; field < count; field++) {
      String name = LABELS.get(in.readUTF());
      var scalar = readScalar(in, id, name, common);
      if (name == null || fields.put(name, scalar) != null) {
        throw new IOException("invalid NPC field");
      }
    }
    return fields;
  }

  private static NpcXmlCatalog.Field readScalar(DataInputStream in, String id, String name,
      Map<NpcXmlCatalog.Field, NpcXmlCatalog.Field> common) throws IOException {
    String type = in.readUTF();
    String value = in.readUTF();
    if ("Id".equals(name) && id.equals(value)) {
      return new NpcXmlCatalog.Field(type, id);
    }
    var scalar = new NpcXmlCatalog.Field(type, value);
    if (name == null || name.equals("Id") || name.equals("BaseNpcId")) {
      return scalar;
    }
    return common.computeIfAbsent(scalar, alreadyRead -> alreadyRead);
  }

  void save(byte[] source, Map<String, Map<String, NpcXmlCatalog.Field>> base,
      Map<String, Map<String, NpcXmlCatalog.Field>> named) {
    if (file == null) {
      return;
    }
    try {
      byte[] payload = encode(base, named);
      if (payload.length > MAX_BYTES - 4 - 2 * HASH) {
        return;
      }
      Files.createDirectories(file.getParent());
      Path stage = Files.createTempFile(file.getParent(), ".npc-", ".pending");
      try {
        try (var data = new DataOutputStream(Files.newOutputStream(stage))) {
          data.writeInt(MAGIC);
          data.write(source);
          data.write(digest().digest(payload));
          data.write(payload);
        }
        Files.move(stage, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(stage);
      }
    } catch (IOException failure) {
      LOG.debug("Could not save optional NPC projection at {}: {}", file, failure.toString());
    }
  }

  private static byte[] encode(Map<String, Map<String, NpcXmlCatalog.Field>> base,
      Map<String, Map<String, NpcXmlCatalog.Field>> named) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var output = new DataOutputStream(bytes)) {
      writeRecords(output, base);
      writeRecords(output, named);
    }
    return bytes.toByteArray();
  }

  private static void writeRecords(DataOutputStream out, Map<String, Map<String, NpcXmlCatalog.Field>> records)
      throws IOException {
    out.writeInt(records.size());
    for (String id : new java.util.TreeSet<>(records.keySet())) {
      var fields = records.get(id);
      out.writeUTF(id);
      out.writeByte(fields.size());
      for (String name : NpcXmlCatalog.FIELD_ORDER) {
        var value = fields.get(name);
        if (value != null) {
          out.writeUTF(name);
          out.writeUTF(value.type());
          out.writeUTF(value.value());
        }
      }
    }
  }
}
