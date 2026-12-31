package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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

  private static Shard validShard(double offsetX) {
    return new Shard(
        List.of(
            vec(offsetX + 0.0, 0.0, 0.0),
            vec(offsetX + 1.0, 0.0, 0.0),
            vec(offsetX + 0.0, 1.0, 0.0),
            vec(offsetX + 0.0, 0.0, 1.0)),
        List.of(
            new Face(0, 1, 2),
            new Face(0, 1, 3),
            new Face(0, 2, 3),
            new Face(1, 2, 3)));
  }

  private static Outcome validOutcome() {
    List<Shard> shards = List.of(validShard(0.0), validShard(2.0));
    List<Contact> contacts = List.of(
        new Contact(1, Kind.PROP, -1, 0, 0.25, vec(0, 1, 2.8), vec(1, 0, 0), vec(0, 1, 2.8),
            vec(0, 0, 0), vec(0, 0, 0)),
        new Contact(2, Kind.PROP, -1, 2, 0.50, vec(0, 1, 2.8), vec(-2, 0, 0), vec(0, 1, 2.8),
            vec(0, 0.1, 0), vec(0.05, 0, 0)),
        new Contact(3, Kind.MISS, -1, 2, 1.0, vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0),
            vec(0, 0, 0), vec(0, 0, 0)),
        new Contact(4, Kind.RIG, 1, 2, 0.75, vec(3.2, 0.85, 2.8), vec(3, 0, 0), vec(3.2, 0.85, 2.8),
            vec(0, 0.2, 0), vec(0.12, -0.04, 0.01)));
    return new Outcome(contacts, shards);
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
    String first = PracticeSceneRecording.payload(7L, outcome);
    String second = PracticeSceneRecording.payload(7L, outcome);
    check(first.equals(second), "R4: consecutive payload serializations must be byte-identical");
    check(first.contains("\"schemaVersion\":1"), "R4: contains schemaVersion");
    check(first.contains("\"layoutDigest\":\"" + PracticeSceneRecording.layoutDigest() + "\""),
        "R4: contains layoutDigest");
    check(first.contains("\"payloadSha256\":\""), "R4: contains payloadSha256");
    check(first.contains("\"operator\":\"paid-practice-scene\""), "compat: operator field");
    check(first.contains("\"scope\":\"authored local scene\""), "compat: scope field");
    check(first.contains("\"castId\":7"), "compat: castId field");
    check(first.contains("\"frames\":["), "compat: frames field");
    check(first.contains("\"shards\":["), "compat: shards field");
    String verified = PracticeSceneRecording.verifyPayload(7L, first);
    check(verified.equals(first), "R4: verifyPayload round-trip matches canonical payload");
  }

  private static void testGenuineJfrExportAndMain() throws Exception {
    Outcome outcome = validOutcome();
    Path jfr = writeGenuineJfr(42L, outcome);
    try {
      String exported = PracticeSceneRecording.exportRecording(jfr);
      check(exported.equals(PracticeSceneRecording.payload(42L, outcome)),
          "genuine JFR export matches recorded payload");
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

  private static void testForgedAndTamperedJfrRejected() throws Exception {
    String valid = PracticeSceneRecording.payload(10L, validOutcome());

    String tamperedAngular = valid.replace("0.12,-0.04,0.01", "9.99,-0.04,0.01");
    check(!tamperedAngular.equals(valid), "angularDelta mutation applied");
    Path jfrAngular = writeForgedJfr(10L, tamperedAngular);
    try {
      expectRejectChecked(() -> PracticeSceneRecording.main(new String[] {jfrAngular.toString()}),
          "R1: reject tampered angularDelta in JFR");
    } finally {
      Files.deleteIfExists(jfrAngular);
    }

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

    String wrongVersion = valid.replace("\"schemaVersion\":1", "\"schemaVersion\":99");
    expectReject(() -> PracticeSceneRecording.verifyPayload(10L, wrongVersion),
        "R4: reject unsupported schemaVersion");

    String extraKey = valid.substring(0, valid.length() - 1) + ",\"extra\":1}";
    expectReject(() -> PracticeSceneRecording.verifyPayload(10L, extraKey),
        "R1: reject extra unhashed top-level field");
  }

  private static void expectRejectGeometryJson(String rawJson, String validJson, String label) {
    check(!rawJson.equals(validJson), label + ": mutation must alter JSON payload");
    assertions++;
    try {
      PracticeSceneRecording.verifyPayload(9L, rawJson);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      String msg = expected.getMessage();
      check(msg == null || !msg.contains("payloadSha256"),
          label + ": expected geometry/value check before hash check, got: " + msg);
      return;
    } catch (RuntimeException other) {
      throw new AssertionError("Unexpected runtime exception for " + label + ": " + other, other);
    }
    throw new AssertionError("Expected rejection but succeeded: " + label);
  }

  private static void testNonFiniteValuesRejected() {
    List<Shard> shards = List.of(validShard(0.0));
    expectReject(() -> {
      Contact nanContact = new Contact(1, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(Double.NaN, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(nanContact), shards));
    }, "R2: reject NaN in contact anchor");

    expectReject(() -> {
      Contact infContact = new Contact(1, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(0, 0, 0), vec(0, 0, 0), vec(0, Double.POSITIVE_INFINITY, 0));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(infContact), shards));
    }, "R2: reject Infinity in contact angularDelta");

    Contact ok = new Contact(1, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    expectReject(() -> {
      Shard nanShard = new Shard(
          List.of(vec(Double.NaN, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(nanShard)));
    }, "R2: reject NaN in shard vertex");

    expectReject(() -> {
      Shard negInfShard = new Shard(
          List.of(vec(Double.NEGATIVE_INFINITY, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(negInfShard)));
    }, "R2: reject -Infinity in shard vertex");
  }

  private static void testEmptyAndInvalidShardsRejected() {
    Contact ok = new Contact(1, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));

    expectReject(() -> {
      Shard emptyPoints = new Shard(List.of(), List.of(new Face(0, 1, 2)));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(emptyPoints)));
    }, "R3: reject empty shard vertices");

    expectReject(() -> {
      Shard emptyFaces = new Shard(List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)), List.of());
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(emptyFaces)));
    }, "R3: reject empty shard faces");

    expectReject(() -> {
      Shard oobFace = new Shard(
          List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 5)));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(oobFace)));
    }, "R3: reject out-of-bounds face index");

    expectReject(() -> {
      Shard dupFace = new Shard(
          List.of(vec(0, 0, 0), vec(1, 0, 0), vec(0, 1, 0)),
          List.of(new Face(0, 1, 1)));
      PracticeSceneRecording.payload(1L, new Outcome(List.of(ok), List.of(dupFace)));
    }, "R3: reject duplicate vertex index in face");
  }

  private static void testMalformedJsonShardGeometryRejected() {
    String valid = PracticeSceneRecording.payload(9L, validOutcome());

    String emptyPositions = valid.replaceFirst("\"positions\":\\[\\[.*?\\]\\]", "\"positions\":[]");
    expectRejectGeometryJson(emptyPositions, valid, "R3 JSON: reject empty shard positions");

    String emptyTriangles = valid.replaceFirst("\"triangles\":\\[\\[.*?\\]\\]", "\"triangles\":[]");
    expectRejectGeometryJson(emptyTriangles, valid, "R3 JSON: reject empty shard triangles");

    String oobTriangle = valid.replace("[0,1,2]", "[0,1,5]");
    expectRejectGeometryJson(oobTriangle, valid, "R3 JSON: reject out-of-bounds triangle index");

    String dupTriangle = valid.replace("[0,1,2]", "[0,1,1]");
    expectRejectGeometryJson(dupTriangle, valid, "R3 JSON: reject duplicate vertex index in triangle");

    String overflowFloat = valid.replace("0.12,-0.04,0.01", "1e999,-0.04,0.01");
    expectRejectGeometryJson(overflowFloat, valid, "R2 JSON: reject non-finite overflow float");
  }

  private static void testTickOrderingAndBoundsRejected() {
    List<Shard> shards = List.of(validShard(0.0));
    Contact c1 = new Contact(2, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    Contact c2Reverse = new Contact(1, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(List.of(c1, c2Reverse), shards)),
        "R5: reject reverse tick order");

    Contact c2Dup = new Contact(2, Kind.PROP, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
        vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0));
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(List.of(c1, c2Dup), shards)),
        "R5: reject duplicate tick");

    List<Contact> tooManyFrames = new ArrayList<>();
    for (int i = 1; i <= PracticeSceneRecording.MAX_FRAMES + 1; i++) {
      tooManyFrames.add(new Contact(i, Kind.MISS, -1, 1, 0.5, vec(0, 0, 0), vec(0, 0, 0),
          vec(0, 0, 0), vec(0, 0, 0), vec(0, 0, 0)));
    }
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(tooManyFrames, shards)),
        "bounds: reject frame count > MAX_FRAMES");

    List<Shard> tooManyShards = new ArrayList<>();
    for (int i = 0; i <= PracticeSceneRecording.MAX_SHARDS; i++) {
      tooManyShards.add(validShard(i));
    }
    expectReject(() -> PracticeSceneRecording.payload(1L, new Outcome(List.of(c1), tooManyShards)),
        "bounds: reject shard count > MAX_SHARDS");

    String valid = PracticeSceneRecording.payload(5L, validOutcome());
    String reversedJson = valid.replace("\"tick\":2", "\"tick\":1");
    expectReject(() -> PracticeSceneRecording.verifyPayload(5L, reversedJson),
        "R5: reject duplicate/non-increasing tick on export");
  }

  public static void main(String[] args) throws Exception {
    testDeterministicSerializationAndBinding();
    testGenuineJfrExportAndMain();
    testForgedAndTamperedJfrRejected();
    testNonFiniteValuesRejected();
    testEmptyAndInvalidShardsRejected();
    testMalformedJsonShardGeometryRejected();
    testTickOrderingAndBoundsRejected();
    System.out.println("L041RecordingIntegrityTest PASS assertions=" + assertions + " recording=5/5");
  }
}
