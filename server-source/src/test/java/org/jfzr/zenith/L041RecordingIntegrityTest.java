package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import org.jfzr.physics.authored.PracticeSceneRecording;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;

public final class L041RecordingIntegrityTest {
  private static final String TEST_KEY_STR = "l041-test-recording-hmac-key-0123456789abcdef";
  private static final byte[] TEST_KEY = TEST_KEY_STR.getBytes(StandardCharsets.UTF_8);
  private static final byte[] WRONG_KEY =
      "l041-wrong-recording-hmac-key-fedcba9876543210".getBytes(StandardCharsets.UTF_8);
  private static int assertions;

  @Name(PracticeSceneRecording.EVENT)
  @Label("Forged test event")
  @Category({"Kritika", "Test"})
  @Enabled(false)
  @StackTrace(false)
  private static final class ForgedEvent extends Event {
    long castId;
    String geometry;
  }

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static void expectReject(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException expected) {
      return;
    } catch (RuntimeException other) {
      throw new AssertionError("Unexpected runtime exception for " + label + ": " + other, other);
    }
    throw new AssertionError("Expected rejection but succeeded: " + label);
  }

  private static void expectIllegalArg(ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError("Expected IllegalArgumentException for " + label + " but got: " + other, other);
    }
    throw new AssertionError("Expected IllegalArgumentException but succeeded: " + label);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectRejectChecked(ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException | java.io.IOException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError("Unexpected exception for " + label + ": " + other, other);
    }
    throw new AssertionError("Expected rejection but succeeded: " + label);
  }

  private static Vector vec(double x, double y, double z) {
    return new Vector(x, y, z);
  }

  private static Shard boxShard(double x0, double x1, double y0, double y1, double z0, double z1) {
    List<Vector> points = List.of(
        vec(x0, y0, z0), vec(x1, y0, z0),
        vec(x1, y1, z0), vec(x0, y1, z0),
        vec(x0, y0, z1), vec(x1, y0, z1),
        vec(x1, y1, z1), vec(x0, y1, z1));
    List<Face> faces = List.of(
        new Face(0, 2, 1), new Face(0, 3, 2),
        new Face(4, 5, 6), new Face(4, 6, 7),
        new Face(0, 1, 5), new Face(0, 5, 4),
        new Face(2, 3, 7), new Face(2, 7, 6),
        new Face(0, 4, 7), new Face(0, 7, 3),
        new Face(1, 2, 6), new Face(1, 6, 5));
    return new Shard(points, faces);
  }

  private static List<Shard> validTwentyShards(double scale) {
    double width = 2.0 * 0.37 * scale;
    double height = 2.0 * 0.71 * scale;
    double depth = 2.0 * 0.31 * scale;
    double slice = width / 20.0;
    List<Shard> shards = new ArrayList<>(20);
    for (int i = 0; i < 20; i++) {
      shards.add(boxShard(i * slice, (i + 1) * slice, 0.0, height, 0.0, depth));
    }
    return shards;
  }

  private static List<Contact> validFourContacts() {
    return List.of(
        new Contact(1, Kind.PROP, -1, 0, 0.25, vec(0, 1, 2.8), vec(1, 0, 0), vec(0, 1, 2.8),
            vec(0, 0, 0), vec(0, 0, 0)),
        new Contact(2, Kind.PROP, -1, 20, 0.50, vec(0, 1, 2.8), vec(-2, 0, 0), vec(0, 1, 2.8),
            vec(0, 0.1, 0), vec(0.05, 0, 0)),
        new Contact(3, Kind.MISS, -1, 20, 1.0, vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0),
            vec(0, 0, 0), vec(0, 0, 0)),
        new Contact(4, Kind.RIG, 1, 20, 0.75, vec(3.2, 0.85, 2.8), vec(3, 0, 0), vec(3.2, 0.85, 2.8),
            vec(0, 0.2, 0), vec(0.12, -0.04, 0.01)));
  }

  private static Outcome validOutcome() {
    return new Outcome(validFourContacts(), validTwentyShards(1.0));
  }

  private static String sha256Hex(String text) throws Exception {
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(digest);
  }

  private static String hmacSha256Hex(String text, byte[] key) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
  }

  private static String rebuildWithRecomputedShaOnly(String validV2, String mutatedPrefixBody) throws Exception {
    String newSha = sha256Hex(mutatedPrefixBody);
    String withSha = mutatedPrefixBody.substring(0, mutatedPrefixBody.length() - 1)
        + ",\"payloadSha256\":\"" + newSha + "\"";
    int hmacMarker = validV2.lastIndexOf(",\"payloadHmacSha256\":");
    return withSha + validV2.substring(hmacMarker);
  }

  private static String signV2Body(String bodyWithoutDigests, byte[] key) throws Exception {
    String sha = sha256Hex(bodyWithoutDigests);
    String withSha = bodyWithoutDigests.substring(0, bodyWithoutDigests.length() - 1)
        + ",\"payloadSha256\":\"" + sha + "\"}";
    String hmac = hmacSha256Hex(withSha, key);
    return withSha.substring(0, withSha.length() - 1)
        + ",\"payloadHmacSha256\":\"" + hmac + "\"}";
  }

  private static Path writeForgedJfr(long castId, String geometry) throws Exception {
    Path file = Files.createTempFile("l041-forged-", ".jfr");
    try (Recording rec = new Recording()) {
      rec.enable(PracticeSceneRecording.EVENT);
      rec.start();
      ForgedEvent ev = new ForgedEvent();
      ev.castId = castId;
      ev.geometry = geometry;
      ev.commit();
      rec.stop();
      rec.dump(file);
    }
    return file;
  }

  private static Path writeGenuineJfr(long castId, Outcome outcome) throws Exception {
    Path file = Files.createTempFile("l041-genuine-", ".jfr");
    try (Recording rec = new Recording()) {
      rec.enable(PracticeSceneRecording.EVENT);
      rec.start();
      PracticeSceneRecording.record(castId, outcome);
      rec.stop();
      rec.dump(file);
    }
    return file;
  }

  private static void testDeterministicSerializationAndBinding() {
    Outcome outcome = validOutcome();
    String first = PracticeSceneRecording.payload(7L, outcome, TEST_KEY);
    String second = PracticeSceneRecording.payload(7L, outcome, TEST_KEY);
    check(first.equals(second), "R4: consecutive payload serializations must be byte-identical");
    check(first.contains("\"schemaVersion\":2"), "R4: contains schemaVersion=2");
    check(first.contains("\"layoutDigest\":\"" + PracticeSceneRecording.layoutDigest() + "\""),
        "R4: contains layoutDigest");
    check(first.contains("\"payloadSha256\":\""), "R4: contains payloadSha256");
    check(first.contains("\"payloadHmacSha256\":\""), "R4: contains payloadHmacSha256");
    check(first.contains("\"operator\":\"paid-practice-scene\""), "compat: operator field");
    check(first.contains("\"scope\":\"authored local scene\""), "compat: scope field");
    check(first.contains("\"castId\":7"), "compat: castId field");
    check(first.contains("\"frames\":["), "compat: frames field");
    check(first.contains("\"shards\":["), "compat: shards field");
    String verified = PracticeSceneRecording.verifyPayload(7L, first, TEST_KEY);
    check(verified.equals(first), "R4: verifyPayload round-trip matches canonical payload");
    check(PracticeSceneRecording.payload(7L, outcome).equals(first),
        "system property key matches explicit byte[] key");
    check(PracticeSceneRecording.verifyPayload(7L, first).equals(first),
        "system property verifyPayload matches explicit byte[] key");
  }

  private static void testGenuineJfrExportAndMain() throws Exception {
    Outcome outcome = validOutcome();
    Path jfr = writeGenuineJfr(42L, outcome);
    try {
      String exported = PracticeSceneRecording.exportRecording(jfr);
      String exportedExplicit = PracticeSceneRecording.exportRecording(jfr, TEST_KEY);
      String expected = PracticeSceneRecording.payload(42L, outcome, TEST_KEY);
      check(exported.equals(expected), "genuine JFR export matches recorded payload");
      check(exportedExplicit.equals(expected), "explicit-key JFR export matches recorded payload");
      PrintStream prev = System.out;
      var buf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        PracticeSceneRecording.main(new String[] {jfr.toString()});
      } finally {
        System.setOut(prev);
      }
      String stdout = buf.toString(StandardCharsets.UTF_8).trim();
      check(stdout.equals(exported), "PracticeSceneRecording.main outputs verified JSON");
    } finally {
      Files.deleteIfExists(jfr);
    }
  }

  private static void testHmacKeyFailClosedAndWrongKeyRejected() throws Exception {
    Outcome outcome = validOutcome();
    String valid = PracticeSceneRecording.payload(10L, outcome, TEST_KEY);
    Path jfr = writeGenuineJfr(10L, outcome);
    try {
      // Wrong key must reject on both verifyPayload and exportRecording.
      expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, valid, WRONG_KEY),
          "HMAC: reject wrong key in verifyPayload");
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfr, WRONG_KEY),
          "HMAC: reject wrong key in exportRecording");

      // Null and short (<32 bytes) keys must fail closed.
      byte[] shortKey = "too-short-31-bytes-0123456789ab".getBytes(StandardCharsets.UTF_8);
      check(shortKey.length == 31, "short key fixture is 31 bytes");
      expectIllegalArg(() -> PracticeSceneRecording.payload(10L, outcome, null),
          "HMAC: reject null key in payload");
      expectIllegalArg(() -> PracticeSceneRecording.payload(10L, outcome, shortKey),
          "HMAC: reject <32B key in payload");
      expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, valid, null),
          "HMAC: reject null key in verifyPayload");
      expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, valid, shortKey),
          "HMAC: reject <32B key in verifyPayload");
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfr, shortKey),
          "HMAC: reject <32B key in exportRecording");

      // Missing key in system property (when env var is unset) must fail closed.
      String prev = System.getProperty(PracticeSceneRecording.HMAC_KEY_PROP);
      try {
        System.clearProperty(PracticeSceneRecording.HMAC_KEY_PROP);
        if (System.getenv(PracticeSceneRecording.HMAC_KEY_ENV) == null) {
          expectIllegalArg(() -> PracticeSceneRecording.payload(10L, outcome),
              "HMAC: fail-closed payload when key missing");
          expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, valid),
              "HMAC: fail-closed verifyPayload when key missing");
          expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfr),
              "HMAC: fail-closed exportRecording when key missing");
          expectIllegalArg(() -> writeGenuineJfr(10L, outcome),
              "HMAC: fail-closed record when JFR active and key missing");
        }
        System.setProperty(PracticeSceneRecording.HMAC_KEY_PROP, "short-prop-key");
        expectIllegalArg(() -> PracticeSceneRecording.payload(10L, outcome),
            "HMAC: fail-closed payload when system property key < 32 bytes");
        expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfr),
            "HMAC: fail-closed exportRecording when system property key < 32 bytes");
      } finally {
        if (prev == null) {
          System.clearProperty(PracticeSceneRecording.HMAC_KEY_PROP);
        } else {
          System.setProperty(PracticeSceneRecording.HMAC_KEY_PROP, prev);
        }
      }
    } finally {
      Files.deleteIfExists(jfr);
    }
  }

  private static void testForgedAndTamperedJfrRejected() throws Exception {
    String valid = PracticeSceneRecording.payload(10L, validOutcome(), TEST_KEY);

    // 1. Offline mutation of angularDelta + recomputed payloadSha256 (without valid HMAC)
    int shaIdx = valid.lastIndexOf(",\"payloadSha256\":");
    String baseBody = valid.substring(0, shaIdx) + "}";
    String mutatedAngularBody = baseBody.replace("0.12,-0.04,0.01", "9.99,-0.04,0.01");
    check(!mutatedAngularBody.equals(baseBody), "angularDelta mutation applied");
    String forgedAngularWithNewSha = rebuildWithRecomputedShaOnly(valid, mutatedAngularBody);
    Path jfrAngular = writeForgedJfr(10L, forgedAngularWithNewSha);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, forgedAngularWithNewSha, TEST_KEY),
          "offline angularDelta + recomputed payloadSha256 rejected in verifyPayload");
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrAngular, TEST_KEY),
          "offline angularDelta + recomputed payloadSha256 rejected in exportRecording");
    } finally {
      Files.deleteIfExists(jfrAngular);
    }

    // 2. Tampered operator, castId mismatch, layoutDigest mismatch, extra field
    String tamperedOperator = valid.replace("paid-practice-scene", "forged-operator");
    Path jfrOp = writeForgedJfr(10L, tamperedOperator);
    try {
      expectRejectChecked(() -> PracticeSceneRecording.main(new String[] {jfrOp.toString()}),
          "R1: reject tampered operator in JFR");
    } finally {
      Files.deleteIfExists(jfrOp);
    }

    Path jfrCastMismatch = writeForgedJfr(11L, valid);
    try {
      expectRejectChecked(() -> PracticeSceneRecording.main(new String[] {jfrCastMismatch.toString()}),
          "R1: reject mismatched event castId vs payload castId");
    } finally {
      Files.deleteIfExists(jfrCastMismatch);
    }

    String wrongDigest = valid.replace(
        PracticeSceneRecording.layoutDigest(), "0".repeat(64));
    Path jfrLayout = writeForgedJfr(10L, wrongDigest);
    try {
      expectRejectChecked(() -> PracticeSceneRecording.main(new String[] {jfrLayout.toString()}),
          "R4: reject replaced layoutDigest in JFR");
    } finally {
      Files.deleteIfExists(jfrLayout);
    }

    String wrongVersion = valid.replace("\"schemaVersion\":2", "\"schemaVersion\":99");
    expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, wrongVersion, TEST_KEY),
        "R4: reject unsupported schemaVersion");

    String extraKey = valid.substring(0, valid.length() - 1) + ",\"extra\":1}";
    expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, extraKey, TEST_KEY),
        "R1: reject extra unhashed top-level field");
  }

  private static void testV1DowngradeRejected() throws Exception {
    String validV2 = PracticeSceneRecording.payload(10L, validOutcome(), TEST_KEY);
    int shaIdx = validV2.lastIndexOf(",\"payloadSha256\":");
    String v1Base = validV2.substring(0, shaIdx).replace("\"schemaVersion\":2", "\"schemaVersion\":1") + "}";
    String v1Sha = sha256Hex(v1Base);
    String v1Payload = v1Base.substring(0, v1Base.length() - 1) + ",\"payloadSha256\":\"" + v1Sha + "\"}";
    Path jfrV1 = writeForgedJfr(10L, v1Payload);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.verifyPayload(10L, v1Payload, TEST_KEY),
          "downgrade: reject v1 payload in verifyPayload");
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrV1, TEST_KEY),
          "downgrade: reject v1 payload in exportRecording");
    } finally {
      Files.deleteIfExists(jfrV1);
    }
  }

  private static void testPhysicsAndManifoldInvariantsRejected() throws Exception {
    // 1. Time-jump tick=9999 + open triangle single-frame forged JFR (L041ForgeRepro pattern)
    String forgedSingleFrameBody = "{\"schemaVersion\":2,\"layoutDigest\":\""
        + PracticeSceneRecording.layoutDigest()
        + "\",\"operator\":\"paid-practice-scene\",\"scope\":\"authored local scene\",\"castId\":10,"
        + "\"frames\":[{\"tick\":9999,\"kind\":2,\"joint\":1,\"pieces\":1,"
        + "\"anchor\":[0.0,0.0,0.0],\"angularDelta\":[99.0,0.0,0.0]}],"
        + "\"shards\":[{\"position\":[0.0,0.0,0.0],\"rotation\":[1,0,0,0],"
        + "\"positions\":[[0.0,0.0,0.0],[1.0,0.0,0.0],[0.0,1.0,0.0]],\"triangles\":[[0,1,2]]}]}";
    String forgedSingleSigned = signV2Body(forgedSingleFrameBody, TEST_KEY);
    Path jfrForgedSingle = writeForgedJfr(10L, forgedSingleSigned);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrForgedSingle, TEST_KEY),
          "invariants: reject tick=9999 + open triangle even if HMAC-signed");
    } finally {
      Files.deleteIfExists(jfrForgedSingle);
    }

    // 2. Time-jump tick=9999 on 4-frame sequence (signed with valid key)
    String valid = PracticeSceneRecording.payload(10L, validOutcome(), TEST_KEY);
    int shaIdx = valid.lastIndexOf(",\"payloadSha256\":");
    String baseBody = valid.substring(0, shaIdx) + "}";
    String jumpedTickBody = baseBody.replace("\"tick\":4", "\"tick\":9999");
    String jumpedTickSigned = signV2Body(jumpedTickBody, TEST_KEY);
    Path jfrJump = writeForgedJfr(10L, jumpedTickSigned);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrJump, TEST_KEY),
          "invariants: reject tick=9999 jump even with valid HMAC");
    } finally {
      Files.deleteIfExists(jfrJump);
    }

    // 3. Fewer than 20 shards rejected in payload(...)
    List<Shard> nineteenShards = validTwentyShards(1.0).subList(0, 19);
    expectIllegalArg(() -> PracticeSceneRecording.payload(1L,
        new Outcome(validFourContacts(), nineteenShards), TEST_KEY),
        "invariants: reject 19 shards in payload");

    // 4. Open triangle shard rejected in payload(...)
    List<Shard> openShards = new ArrayList<>(validTwentyShards(1.0));
    Shard firstBox = openShards.getFirst();
    openShards.set(0, new Shard(firstBox.points(), firstBox.faces().subList(0, firstBox.faces().size() - 1)));
    expectIllegalArg(() -> PracticeSceneRecording.payload(1L,
        new Outcome(validFourContacts(), openShards), TEST_KEY),
        "invariants: reject open manifold shard in payload");

    // 5. Non-conserved total volume (scale 0.95) rejected in payload(...)
    expectIllegalArg(() -> PracticeSceneRecording.payload(1L,
        new Outcome(validFourContacts(), validTwentyShards(0.95)), TEST_KEY),
        "invariants: reject non-conserved total shard volume in payload");

    // 6. Open triangle in JSON rejected in verifyPayload/exportRecording even with valid HMAC
    String openShardBody = baseBody.replace(",[1,6,5]]", "]");
    check(!openShardBody.equals(baseBody), "open shard mutation applied");
    String openShardSigned = signV2Body(openShardBody, TEST_KEY);
    Path jfrOpen = writeForgedJfr(10L, openShardSigned);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrOpen, TEST_KEY),
          "invariants: reject open shard in exportRecording even with valid HMAC");
    } finally {
      Files.deleteIfExists(jfrOpen);
    }

    // 7. Non-conserved total volume in JSON rejected even with valid HMAC
    // Scale one vertex offset drastically to break total volume while staying closed
    String badVolumeBody = baseBody.replace("0.71", "1.42");
    check(!badVolumeBody.equals(baseBody), "volume mutation applied");
    String badVolumeSigned = signV2Body(badVolumeBody, TEST_KEY);
    Path jfrBadVol = writeForgedJfr(10L, badVolumeSigned);
    try {
      expectIllegalArg(() -> PracticeSceneRecording.exportRecording(jfrBadVol, TEST_KEY),
          "invariants: reject non-conserved volume in exportRecording even with valid HMAC");
    } finally {
      Files.deleteIfExists(jfrBadVol);
    }
  }

  private static void testNonFiniteValuesRejected() {
    List<Shard> shards = validTwentyShards(1.0);
    expectReject(() -> {
      Contact nanContact = new Contact(1, Kind.PROP, -1, 0, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(Double.NaN, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(nanContact), shards), TEST_KEY);
    }, "R2: reject NaN in contact anchor");

    expectReject(() -> {
      Contact infContact = new Contact(1, Kind.PROP, -1, 0, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(0, 0, 0), vec(0, 0, 0), vec(0, Double.POSITIVE_INFINITY, 0));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(infContact), shards), TEST_KEY);
    }, "R2: reject Infinity in contact angularDelta");

    expectReject(() -> {
      Shard nanShard = new Shard(
          List.of(vec(Double.NaN, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(nanShard)), TEST_KEY);
    }, "R2: reject NaN in shard vertex");

    expectReject(() -> {
      Shard negInfShard = new Shard(
          List.of(vec(Double.NEGATIVE_INFINITY, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(negInfShard)), TEST_KEY);
    }, "R2: reject -Infinity in shard vertex");
  }

  private static void testEmptyAndInvalidShardsRejected() {
    expectReject(() -> {
      Shard emptyPoints = new Shard(List.of(), List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(emptyPoints)), TEST_KEY);
    }, "R3: reject empty shard vertices");

    expectReject(() -> {
      Shard emptyFaces = new Shard(List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)), List.of());
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(emptyFaces)), TEST_KEY);
    }, "R3: reject empty shard faces");

    expectReject(() -> {
      Shard oobFace = new Shard(
          List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 5)));
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(oobFace)), TEST_KEY);
    }, "R3: reject out-of-bounds face index");

    expectReject(() -> {
      Shard dupFace = new Shard(
          List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 1)));
      PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), List.of(dupFace)), TEST_KEY);
    }, "R3: reject duplicate vertex index in face");
  }

  private static void testTickOrderingAndBoundsRejected() {
    List<Shard> shards = validTwentyShards(1.0);
    Contact c1 = new Contact(2, Kind.PROP, -1, 0, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    Contact c2Reverse = new Contact(1, Kind.PROP, -1, 20, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(List.of(c1, c2Reverse), shards), TEST_KEY),
        "R5: reject reverse tick order");

    Contact c2Dup = new Contact(2, Kind.PROP, -1, 20, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(List.of(c1, c2Dup), shards), TEST_KEY),
        "R5: reject duplicate tick");

    List<Contact> tooManyFrames = new ArrayList<>();
    for (int i = 1; i <= PracticeSceneRecording.MAX_FRAMES + 1; i++) {
      tooManyFrames.add(new Contact(i, Kind.MISS, -1, 20, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0)));
    }
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(tooManyFrames, shards), TEST_KEY),
        "bounds: reject frame count > MAX_FRAMES");

    List<Shard> tooManyShards = new ArrayList<>();
    for (int i = 0; i <= PracticeSceneRecording.MAX_SHARDS; i++) {
      tooManyShards.add(boxShard(i, i + 1, 0, 1, 0, 1));
    }
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(validFourContacts(), tooManyShards), TEST_KEY),
        "bounds: reject shard count > MAX_SHARDS");

    String valid = PracticeSceneRecording.payload(5L, validOutcome(), TEST_KEY);
    String reversedJson = valid.replace("\"tick\":2", "\"tick\":1");
    expectReject(() -> PracticeSceneRecording.verifyPayload(5L, reversedJson, TEST_KEY),
        "R5: reject duplicate/non-increasing tick on export");
  }

  public static void main(String[] args) throws Exception {
    String prevKey = System.getProperty(PracticeSceneRecording.HMAC_KEY_PROP);
    System.setProperty(PracticeSceneRecording.HMAC_KEY_PROP, TEST_KEY_STR);
    try {
      testDeterministicSerializationAndBinding();
      testGenuineJfrExportAndMain();
      testHmacKeyFailClosedAndWrongKeyRejected();
      testForgedAndTamperedJfrRejected();
      testV1DowngradeRejected();
      testPhysicsAndManifoldInvariantsRejected();
      testNonFiniteValuesRejected();
      testEmptyAndInvalidShardsRejected();
      testTickOrderingAndBoundsRejected();
      System.out.println("L041RecordingIntegrityTest PASS assertions=" + assertions + " recording=9/9");
    } finally {
      if (prevKey == null) {
        System.clearProperty(PracticeSceneRecording.HMAC_KEY_PROP);
      } else {
        System.setProperty(PracticeSceneRecording.HMAC_KEY_PROP, prevKey);
      }
    }
  }
}
