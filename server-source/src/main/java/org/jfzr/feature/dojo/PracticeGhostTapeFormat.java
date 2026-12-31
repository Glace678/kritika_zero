package org.jfzr.feature.dojo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.zip.CRC32;
import org.jfzr.pvp.arena.DuelTimeline;
import org.jfzr.pvp.arena.PracticeDlrTape;

/** Bounds, replay frame layout and physics checks shared by local practice save/load. */
final class PracticeGhostTapeFormat {
  private PracticeGhostTapeFormat() {}

  private static final int DLR1_MAGIC = 0x31524c44;
  private static final int DUEL_FRAME_MAGIC = 0x314c5544;
  private static final int DLR1_HEADER_BYTES = 32;
  private static final int INPUT_RECORD_BYTES = 20;
  private static final int MAX_DLR_BYTES = 20000;
  private static final int MAX_FRAMES = 600;
  private static final int MAX_LAST_TICK = 86400 * 60;
  private static final int MAX_HP = 10000;
  private static final int MAX_TICK_DAMAGE = 600;
  private static final int LEFT_ACTOR_OFFSET = 48;
  private static final int RIGHT_ACTOR_OFFSET = 176;
  private static final double ARENA_EDGE = 12.0;
  private static final double MAX_DASH_SPEED = 9.0;
  private static final double MAX_CONTACT_PUSH = 0.76;
  private static final double STEP_EPSILON = 1e-6;
  static final String CORRUPT_RECORD = "original local ghost record differs";

  private record ActorSnapshot(double x, double z, double vx, double vz, int hp) {}

  private record ProjectionFrame(double lx, double lz, double rx, double rz, int lhp, int rhp) {}

  private record DlrAnchor(
      int warm, ActorSnapshot left, ActorSnapshot right, int firstLeftWord, int firstRightWord) {}

  static boolean validRange(int first, int last) {
    return first >= 1 && last >= first && last <= MAX_LAST_TICK && last - first < MAX_FRAMES;
  }

  static void validate(byte[] dlr, byte[] projection, int first, int last) throws SQLException {
    DlrAnchor anchor = validateDlr1(dlr, first, last);
    validateProjection(projection, last - first + 1, anchor);
  }

  private static boolean validArenaCoord(double value) {
    return Double.isFinite(value) && Math.abs(value) <= ARENA_EDGE;
  }

  private static boolean validHp(int hp) {
    return hp >= 0 && hp <= MAX_HP;
  }

  private static DlrAnchor validateDlr1(byte[] dlr, int firstTick, int lastTick)
      throws SQLException {
    if (dlr == null || dlr.length < DLR1_HEADER_BYTES || dlr.length > MAX_DLR_BYTES
        || firstTick < 1 || lastTick < firstTick || lastTick > MAX_LAST_TICK
        || lastTick - firstTick >= MAX_FRAMES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(dlr).order(ByteOrder.LITTLE_ENDIAN);
    int magic = buf.getInt(), declaredBytes = buf.getInt();
    int end = buf.getInt(), count = buf.getInt();
    int base = buf.getInt(), history = buf.getInt(), warm = buf.getInt();
    int headerCrc = buf.getInt();
    long expectedBytes =
        32L + (long) history * DuelTimeline.BYTES + ((long) count + warm) * INPUT_RECORD_BYTES;
    if (magic != DLR1_MAGIC || declaredBytes != dlr.length || end != lastTick
        || count != lastTick - firstTick + 1 || base < 0 || base % 30 != 0
        || history < 1 || history > 10 || history != Math.min(10, firstTick)
        || warm < 0 || warm >= 30 || (long) base + history + warm != firstTick
        || expectedBytes != dlr.length) {
      throw new SQLException(CORRUPT_RECORD);
    }
    verifyDlrCrc(dlr, headerCrc);
    ActorSnapshot[] lastActors = validateDlrFrames(buf, base, history);
    int inputsStart = DLR1_HEADER_BYTES + history * DuelTimeline.BYTES;
    int[] firstWords = validateDlrInputs(buf, inputsStart, count + warm);
    return new DlrAnchor(warm, lastActors[0], lastActors[1], firstWords[0], firstWords[1]);
  }

  private static void verifyDlrCrc(byte[] dlr, int headerCrc) throws SQLException {
    var crc = new CRC32();
    crc.update(dlr, 0, 28);
    crc.update(dlr, 32, dlr.length - 32);
    if ((int) crc.getValue() != headerCrc) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static ActorSnapshot[] validateDlrFrames(ByteBuffer buf, int base, int history)
      throws SQLException {
    ActorSnapshot lastLeft = null, lastRight = null;
    for (int i = 0; i < history; i++) {
      int frameOffset = DLR1_HEADER_BYTES + i * DuelTimeline.BYTES;
      if (buf.getInt(frameOffset) != DUEL_FRAME_MAGIC
          || buf.getLong(frameOffset + 4) != (long) base + i) {
        throw new SQLException(CORRUPT_RECORD);
      }
      lastLeft = validateActor(buf, frameOffset + LEFT_ACTOR_OFFSET);
      lastRight = validateActor(buf, frameOffset + RIGHT_ACTOR_OFFSET);
    }
    return new ActorSnapshot[] {lastLeft, lastRight};
  }

  private static ActorSnapshot validateActor(ByteBuffer buf, int offset) throws SQLException {
    double x = buf.getDouble(offset + 8), z = buf.getDouble(offset + 16);
    double y = buf.getDouble(offset + 24);
    double vx = buf.getDouble(offset + 32), vz = buf.getDouble(offset + 40);
    double vy = buf.getDouble(offset + 48);
    int hp = buf.getInt(offset + 56);
    if (!validArenaCoord(x) || !validArenaCoord(z)
        || !Double.isFinite(y) || y < 0.0 || y > ARENA_EDGE
        || !Double.isFinite(vx) || !Double.isFinite(vz) || !Double.isFinite(vy)
        || !validHp(hp)) {
      throw new SQLException(CORRUPT_RECORD);
    }
    return new ActorSnapshot(x, z, vx, vz, hp);
  }

  private static int[] validateDlrInputs(ByteBuffer buf, int start, int recordCount)
      throws SQLException {
    int firstLeftWord = 0, firstRightWord = 0;
    for (int i = 0; i < recordCount; i++) {
      int offset = start + i * INPUT_RECORD_BYTES;
      if (buf.getLong(offset + 12) < 0) {
        throw new SQLException(CORRUPT_RECORD);
      }
      if (i == 0) {
        firstLeftWord = buf.getInt(offset);
        firstRightWord = buf.getInt(offset + 4);
      }
    }
    return new int[] {firstLeftWord, firstRightWord};
  }

  private static void validateProjection(byte[] projection, int frameCount, DlrAnchor anchor)
      throws SQLException {
    if (frameCount < 1 || frameCount > MAX_FRAMES || projection == null
        || projection.length != (long) frameCount * PracticeDlrTape.TRACK_BYTES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(projection).order(ByteOrder.LITTLE_ENDIAN);
    int prevLeftHp = -1, prevRightHp = -1;
    for (int i = 0; i < frameCount; i++) {
      var frame =
          new ProjectionFrame(
              buf.getDouble(), buf.getDouble(), buf.getDouble(), buf.getDouble(),
              buf.getInt(), buf.getInt());
      if (!validArenaCoord(frame.lx()) || !validArenaCoord(frame.lz())
          || !validArenaCoord(frame.rx()) || !validArenaCoord(frame.rz())
          || !validHp(frame.lhp()) || !validHp(frame.rhp())) {
        throw new SQLException(CORRUPT_RECORD);
      }
      if (i == 0) {
        validateAnchorConsistency(anchor, frame);
      } else if (frame.lhp() > prevLeftHp || prevLeftHp - frame.lhp() > MAX_TICK_DAMAGE
          || frame.rhp() > prevRightHp || prevRightHp - frame.rhp() > MAX_TICK_DAMAGE) {
        throw new SQLException(CORRUPT_RECORD);
      }
      prevLeftHp = frame.lhp();
      prevRightHp = frame.rhp();
    }
  }

  private static void validateAnchorConsistency(DlrAnchor anchor, ProjectionFrame f)
      throws SQLException {
    long maxLoss = (long) MAX_TICK_DAMAGE * (anchor.warm() + 1L);
    if (f.lhp() > anchor.left().hp() || anchor.left().hp() - f.lhp() > maxLoss
        || f.rhp() > anchor.right().hp() || anchor.right().hp() - f.rhp() > maxLoss) {
      throw new SQLException(CORRUPT_RECORD);
    }
    if (anchor.warm() != 0) {
      return;
    }
    if (anchor.left().hp() == 0 || anchor.right().hp() == 0) {
      if (f.lx() != anchor.left().x() || f.lz() != anchor.left().z()
          || f.rx() != anchor.right().x() || f.rz() != anchor.right().z()
          || f.lhp() != anchor.left().hp() || f.rhp() != anchor.right().hp()) {
        throw new SQLException(CORRUPT_RECORD);
      }
      return;
    }
    if (isBurstEscapeFrame(anchor, f)) {
      return;
    }
    if (Math.abs(f.lx() - anchor.left().x()) > maxSingleTickDelta(anchor.left().vx())
        || Math.abs(f.lz() - anchor.left().z()) > maxSingleTickDelta(anchor.left().vz())
        || Math.abs(f.rx() - anchor.right().x()) > maxSingleTickDelta(anchor.right().vx())
        || Math.abs(f.rz() - anchor.right().z()) > maxSingleTickDelta(anchor.right().vz())) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static boolean isBurstEscapeFrame(DlrAnchor anchor, ProjectionFrame f) {
    boolean burstPressed =
        ((anchor.firstLeftWord() >>> 4) & DuelTimeline.BURST) != 0
            || ((anchor.firstRightWord() >>> 4) & DuelTimeline.BURST) != 0;
    return burstPressed && f.lx() == -2.0 && f.lz() == 0.0 && f.rx() == 2.0 && f.rz() == 0.0
        && f.lhp() == anchor.left().hp() && f.rhp() == anchor.right().hp();
  }

  private static double maxSingleTickDelta(double velocity) {
    return (Math.abs(velocity) + MAX_DASH_SPEED) / 60.0 + MAX_CONTACT_PUSH + STEP_EPSILON;
  }
}
