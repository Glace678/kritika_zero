// 【模块职责】回归验证 LobbyPreferenceData 与 RawLzmaCodec 的输出上限、压缩比校验与分块限额解压。
// 【上游入口与下游输出】在隔离临时 SQLite 库上直接调用协议编解码、保存与读取入口，不接触玩家数据。
// 【线程模型与不变量】单线程隔离执行，覆盖正常往返、极短载荷、PROBE-4 放大载荷、超 256 KiB 与历史大记录读取。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整上限或解压流实现后，编译并运行本类确认边界行为全部通过。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;
import org.jfzr.data.Database;

public final class LobbyPreferenceLzmaLimitRegression {
  private static final RawLzmaCodec.Properties OPTION_PROPERTIES =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final long ACCOUNT_ID = 42L;

  private LobbyPreferenceLzmaLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("lobby-pref-lzma-test-");
    Path dbFile = tempDir.resolve("fixture.db");
    try (var db = new Database(dbFile.toString())) {
      seedSchema(db);
      verifyNormalRoundTrip(db);
      verifyShortAndSmallPayloads();
      verifyProbe4RejectedBeforeAllocation(db);
      verifyOver256KibRejected(db);
      verifyHighRatioWithin256KibRejected(db);
      verifyValidLargePayloadAccepted(db);
      verifyStreamBoundaryRejections();
      verifyHistoricalLargeRecordReadable(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("PASS: LobbyPreferenceData and RawLzmaCodec decompression limits verified");
  }

  private static void seedSchema(Database db) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE account (id INTEGER PRIMARY KEY)");
      statement.execute(
          """
          CREATE TABLE account_protocol_option (
            account_id INTEGER PRIMARY KEY,
            json_value TEXT NOT NULL,
            input_command_reset INTEGER NOT NULL DEFAULT 0,
            source TEXT,
            updated_at TEXT
          )
          """);
      statement.execute("INSERT INTO account(id) VALUES (" + ACCOUNT_ID + ")");
    }
  }

  private static void verifyNormalRoundTrip(Database db) throws Exception {
    String json =
        "{\"Ver\":1,\"IC\":{\"Commands\":[{\"Key\":\"Attack\",\"Code\":65}]},"
            + "\"OP\":[{\"Name\":\"Volume\",\"Value\":80},{\"Name\":\"UiScale\",\"Value\":100}]}";
    PacketReader reader = buildClientSaveReader(json);
    LobbyPreferenceData.save(db, ACCOUNT_ID, reader);

    try (var connection = db.open()) {
      var stored = LobbyPreferenceData.readStoredAccountOption(connection, ACCOUNT_ID);
      require(json.equals(stored.json()), "Normal account option JSON round-trip mismatch");
      require(!stored.reset(), "Expected reset flag false after client save");
    }
  }

  private static void verifyShortAndSmallPayloads() {
    byte[] shortJson = "{}".getBytes(StandardCharsets.UTF_16LE);
    require(shortJson.length == 4, "Expected {} UTF-16LE length to be 4");
    var compressedShort = RawLzmaCodec.compress(shortJson, OPTION_PROPERTIES);
    byte[] decodedShort =
        RawLzmaCodec.decompressSized(
            compressedShort.bytes(),
            OPTION_PROPERTIES,
            shortJson.length,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_EXPANSION_RATIO);
    require(Arrays.equals(shortJson, decodedShort), "Short JSON {} must decompress cleanly");

    byte[] smallRepetitive = "a".repeat(2048).getBytes(StandardCharsets.UTF_16LE);
    require(smallRepetitive.length == 4096, "Expected small repetitive payload at 4096B threshold");
    var compressedSmall = RawLzmaCodec.compress(smallRepetitive, OPTION_PROPERTIES);
    require(
        smallRepetitive.length > compressedSmall.bytes().length * 64L,
        "Small repetitive fixture should exceed 64x ratio to verify <= 4096B exemption");
    byte[] decodedSmall =
        RawLzmaCodec.decompressSized(
            compressedSmall.bytes(),
            OPTION_PROPERTIES,
            smallRepetitive.length,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_EXPANSION_RATIO);
    require(Arrays.equals(smallRepetitive, decodedSmall), "Small <=4096B payload must not be rejected");
  }

  private static void verifyProbe4RejectedBeforeAllocation(Database db) {
    int eightMiB = 8 * 1024 * 1024;
    byte[] bombRaw = new byte[eightMiB];
    Arrays.fill(bombRaw, (byte) ' ');
    var bombCompressed = RawLzmaCodec.compress(bombRaw, OPTION_PROPERTIES);
    require(
        bombCompressed.bytes().length < 4096,
        "PROBE-4 fixture should compress 8 MiB down to ~1-2 KiB, got " + bombCompressed.bytes().length);

    PacketReader saveReader = buildRawEnvelopeReader(bombCompressed.bytes(), eightMiB);
    rejects(
        () -> LobbyPreferenceData.save(db, ACCOUNT_ID, saveReader),
        "PROBE-4 8 MiB bomb in LobbyPreferenceData.save");
    rejects(
        () -> RawLzmaCodec.decompressSized(bombCompressed.bytes(), OPTION_PROPERTIES, eightMiB),
        "PROBE-4 8 MiB bomb in default RawLzmaCodec.decompressSized");
    rejects(
        () ->
            RawLzmaCodec.decompressSized(
                bombCompressed.bytes(), OPTION_PROPERTIES, eightMiB, eightMiB, 64),
        "PROBE-4 8 MiB bomb with explicit 64x ratio limit");
  }

  private static void verifyOver256KibRejected(Database db) {
    int overLimitBytes = LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES + 2;
    byte[] dummyCompressed = new byte[8192];
    Arrays.fill(dummyCompressed, (byte) 0x5A);
    PacketReader reader = buildRawEnvelopeReader(dummyCompressed, overLimitBytes);
    rejects(
        () -> LobbyPreferenceData.save(db, ACCOUNT_ID, reader),
        "outputBytes exceeding 256 KiB even with low compression ratio");
    rejects(
        () ->
            RawLzmaCodec.decompressSized(
                dummyCompressed,
                OPTION_PROPERTIES,
                overLimitBytes,
                LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
                LobbyPreferenceData.MAX_ACCOUNT_OPTION_EXPANSION_RATIO),
        "RawLzmaCodec.decompressSized exceeding maxOutputBytes");
  }

  private static void verifyHighRatioWithin256KibRejected(Database db) {
    int size = 65_536;
    byte[] repetitive = new byte[size];
    Arrays.fill(repetitive, (byte) 'A');
    var compressed = RawLzmaCodec.compress(repetitive, OPTION_PROPERTIES);
    require(
        size > (long) compressed.bytes().length * 64L,
        "64 KiB repetitive fixture must exceed 64x ratio");

    PacketReader reader = buildRawEnvelopeReader(compressed.bytes(), size);
    rejects(
        () -> LobbyPreferenceData.save(db, ACCOUNT_ID, reader),
        "64 KiB high-ratio payload in LobbyPreferenceData.save");
    rejects(
        () -> RawLzmaCodec.decompressSized(compressed.bytes(), OPTION_PROPERTIES, size),
        "64 KiB high-ratio payload in RawLzmaCodec.decompressSized");
  }

  private static void verifyValidLargePayloadAccepted(Database db) throws Exception {
    StringBuilder payload = new StringBuilder(60_000);
    payload.append("{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[{\"Blob\":\"");
    Random random = new Random(20261228L);
    for (int i = 0; i < 16_000; i++) {
      payload.append((char) ('a' + random.nextInt(26)));
    }
    payload.append("\"}]}");
    String largeJson = payload.toString();
    byte[] utf16 = largeJson.getBytes(StandardCharsets.UTF_16LE);
    require(
        utf16.length > 4096 && utf16.length <= LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
        "Expected large valid JSON between 4 KiB and 256 KiB");

    PacketReader reader = buildClientSaveReader(largeJson);
    LobbyPreferenceData.save(db, ACCOUNT_ID, reader);
    try (var connection = db.open()) {
      var stored = LobbyPreferenceData.readStoredAccountOption(connection, ACCOUNT_ID);
      require(largeJson.equals(stored.json()), "Large valid JSON round-trip mismatch");
    }
  }

  private static void verifyStreamBoundaryRejections() {
    byte[] validRaw = "boundary-check-payload".repeat(20).getBytes(StandardCharsets.UTF_16LE);
    var compressed = RawLzmaCodec.compress(validRaw, OPTION_PROPERTIES);

    byte[] withTrailing = Arrays.copyOf(compressed.bytes(), compressed.bytes().length + 1);
    withTrailing[withTrailing.length - 1] = 0x7F;
    rejects(
        () -> RawLzmaCodec.decompressSized(withTrailing, OPTION_PROPERTIES, validRaw.length),
        "trailing unread compressed bytes");

    byte[] truncated = Arrays.copyOf(compressed.bytes(), compressed.bytes().length - 2);
    rejects(
        () -> RawLzmaCodec.decompressSized(truncated, OPTION_PROPERTIES, validRaw.length),
        "truncated compressed stream");

    rejects(
        () -> RawLzmaCodec.decompressSized(compressed.bytes(), OPTION_PROPERTIES, validRaw.length, -1, 64),
        "negative maxOutputBytes");
    rejects(
        () ->
            RawLzmaCodec.decompressSized(
                compressed.bytes(), OPTION_PROPERTIES, validRaw.length, 65536, 0),
        "non-positive maxExpansionRatio");
  }

  private static void verifyHistoricalLargeRecordReadable(Database db) throws Exception {
    String legacyLarge = "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[{\"Legacy\":\""
        + "x".repeat(140_000)
        + "\"}]}";
    require(
        legacyLarge.getBytes(StandardCharsets.UTF_16LE).length
            > LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
        "Legacy record must exceed 256 KiB in UTF-16LE");
    try (var connection = db.open();
        var statement =
            connection.prepareStatement(
                "UPDATE account_protocol_option SET json_value=? WHERE account_id=?")) {
      statement.setString(1, legacyLarge);
      statement.setLong(2, ACCOUNT_ID);
      statement.executeUpdate();
    }
    try (var connection = db.open()) {
      var stored = LobbyPreferenceData.readStoredAccountOption(connection, ACCOUNT_ID);
      require(legacyLarge.equals(stored.json()), "Historical >256 KiB record must remain readable");
    }
  }

  private static PacketReader buildClientSaveReader(String json) {
    byte[] downlink =
        LoginProtocolCodec.accountOption(
            ACCOUNT_ID, json, false, 0, RawLzmaCodec.compressor(OPTION_PROPERTIES));
    byte[] clientPayload = Arrays.copyOfRange(downlink, 8, downlink.length - 5);
    return new PacketReader(clientPayload);
  }

  private static PacketReader buildRawEnvelopeReader(byte[] compressed, int declaredOutputBytes) {
    String envelope =
        Base64.getEncoder().encodeToString(compressed)
            + "|"
            + compressed.length
            + "|"
            + declaredOutputBytes;
    byte[] ascii = envelope.getBytes(StandardCharsets.US_ASCII);
    byte[] body = new PacketWriter().u16(ascii.length + 1).bytes(ascii).u8(0).toByteArray();
    return new PacketReader(body);
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void rejects(Runnable operation, String description) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + description);
  }
}
