// 【模块职责】维护房间内已接受的位置及怪物朝向，供背击判定。
// 【上游入口与下游输出】StageCombatState 提交移动包与怪物姿态；SdbSectorReader 提供出生位置。
// 【线程模型与不变量】位置、移动信用和观察时刻按房间维护，切场调用 reset。
// 【安全修改指南（供人类与轻量 AI 阅读）】纵向路径仅受 useVerticalTravel 开关控制；改后复核 FairPlayValidatorRegression。

package org.jfzr.combat;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Verified room-local floor-plane poses. Unknown or stale transforms never earn the back bonus. */
public final class EncounterGeometry {
  public static final double MAX_WORLD_COORD = 1_000_000.0;
  public static final double MAX_DIR_NORM = 1_000_000.0;
  public static final double MAX_NPC_STEP = 400.0;

  private static final double NPC_INITIAL_CREDIT = 200.0;
  private static final double NPC_SPEED_LIMIT = 1200.0;
  private static final long NPC_FLIP_COOLDOWN_NANOS = 250_000_000L;
  private static final double NPC_FLIP_COSINE_LIMIT = -0.5;
  private static final double MIN_FLIP_TRAJECTORY_STEP = 5.0;
  private static final double MIN_FLIP_TRAJECTORY_ALIGNMENT = 0.7;

  public record Pose(double x, double z, double dx, double dz) {
    public boolean valid() {
      if (!isValidCoord(x)
          || !isValidCoord(z)
          || !Double.isFinite(dx)
          || !Double.isFinite(dz)) {
        return false;
      }
      double dirNorm = Math.hypot(dx, dz);
      return Double.isFinite(dirNorm) && dirNorm > 0.01 && dirNorm <= MAX_DIR_NORM;
    }
  }

  private static final class NpcTrack {
    long lastUpdatedNanos;
    double credit;
    long lastFlipNanos;
    boolean hasFlipped;

    NpcTrack(long now, double initialCredit) {
      this.lastUpdatedNanos = now;
      this.credit = initialCredit;
    }
  }

  private static final int OP_REBIRTH_POS = 0x0968;

  private final Map<Integer, Pose> enemies = new HashMap<>();
  private final Map<Integer, NpcTrack> npcTracks = new HashMap<>();
  private List<SdbSectorReader.Pop> base;
  private Pose player;
  private long tick, accepted;
  private double credit;
  private double playerHeight = Double.NaN;
  private boolean useVerticalTravel = true;

  private static boolean isValidCoord(double value) {
    return Double.isFinite(value) && Math.abs(value) <= MAX_WORLD_COORD;
  }

  public void useVerticalTravel(boolean enabled) {
    useVerticalTravel = enabled;
  }

  public void reset() {
    playerHeight = Double.NaN;
    enemies.clear();
    npcTracks.clear();
    base = null;
    player = null;
    tick = 0;
    accepted = 0;
    credit = 0;
  }

  public void npc(int serial, Pose pose) {
    npc(serial, pose, System.nanoTime());
  }

  public void npc(int serial, Pose pose, long now) {
    if (pose == null || !pose.valid()) {
      return;
    }
    Pose prev = enemies.get(serial);
    NpcTrack track = npcTracks.get(serial);
    if (prev == null || track == null) {
      anchorNpc(serial, pose, now);
      return;
    }
    long elapsedNanos = now - track.lastUpdatedNanos;
    if (elapsedNanos < 0) {
      return;
    }
    double dx = pose.x - prev.x;
    double dz = pose.z - prev.z;
    double step = Math.hypot(dx, dz);
    if (!Double.isFinite(step) || step > MAX_NPC_STEP) {
      return;
    }
    double availableCredit = Math.min(MAX_NPC_STEP, track.credit + elapsedNanos * 1e-9 * NPC_SPEED_LIMIT);
    if (!Double.isFinite(availableCredit) || step > availableCredit) {
      return;
    }
    boolean isFlip = facingDot(prev, pose) < NPC_FLIP_COSINE_LIMIT;
    if (isFlip && !allowNpcFlip(track, dx, dz, step, pose, now, elapsedNanos)) {
      return;
    }
    enemies.put(serial, pose);
    track.credit = availableCredit - step;
    track.lastUpdatedNanos = now;
    if (isFlip) {
      track.hasFlipped = true;
      track.lastFlipNanos = now;
    }
  }

  private void anchorNpc(int serial, Pose pose, long now) {
    if (pose == null || !pose.valid()) {
      return;
    }
    enemies.put(serial, pose);
    npcTracks.put(serial, new NpcTrack(now, NPC_INITIAL_CREDIT));
  }

  private static double facingDot(Pose prev, Pose next) {
    double prevNorm = Math.hypot(prev.dx, prev.dz);
    double nextNorm = Math.hypot(next.dx, next.dz);
    return (prev.dx * next.dx + prev.dz * next.dz) / (prevNorm * nextNorm);
  }

  private static boolean allowNpcFlip(
      NpcTrack track,
      double dx,
      double dz,
      double step,
      Pose next,
      long now,
      long elapsedNanos) {
    if (track.hasFlipped && now - track.lastFlipNanos < NPC_FLIP_COOLDOWN_NANOS) {
      return false;
    }
    if (elapsedNanos >= NPC_FLIP_COOLDOWN_NANOS) {
      return true;
    }
    if (track.hasFlipped || step < MIN_FLIP_TRAJECTORY_STEP) {
      return false;
    }
    double nextNorm = Math.hypot(next.dx, next.dz);
    double alignment = (dx * next.dx + dz * next.dz) / (step * nextNorm);
    return Double.isFinite(alignment) && alignment >= MIN_FLIP_TRAJECTORY_ALIGNMENT;
  }

  public void base(Database db, Session clientSession, int serial, int ordinal) {
    if (db == null || ordinal < 0) {
      return;
    }

    if (base == null) {
      try (Connection connection = db.open()) {
        base =
            SdbSectorReader.popInfos(
                connection,
                SdbSectorReader.sectorRowId(
                    connection, clientSession.currentStage(), clientSession.combatSector()));
      } catch (SQLException sqlFailure) {
        return;
      }
    }

    if (ordinal >= base.size()) {
      return;
    }

    var info = base.get(ordinal);
    var xy = SdbSectorReader.parseVec(info.position());
    var dir = SdbSectorReader.parseVec(info.direction());
    if (xy != null && xy.length == 2 && dir != null && dir.length == 3) {
      anchorNpc(serial, new Pose(xy[0], xy[1], dir[0], dir[2]), System.nanoTime());
    }
  }

  public void observe(Session clientSession, Packet packet, long now) {
    if (clientSession.villageEntry()
        || !clientSession.identityFrameSent()
        || clientSession.playerSerial() == 0
        || packet.opcode() == OP_REBIRTH_POS
        || !LootPositionCodec.supports(packet.opcode())) {
      return;
    }

    try {
      for (var pt : LootPositionCodec.read(packet.opcode(), packet.body())) {
        if (pt.serial() != clientSession.playerSerial()
            || !isValidCoord(pt.x())
            || !isValidCoord(pt.y())
            || !isValidCoord(pt.z())) {
          continue;
        }
        if (player == null) {
          anchorInitialPose(clientSession, now);
          return;
        }
        advancePose(pt, now);
      }
    } catch (IllegalArgumentException ignored) {
      /* no authoritative position update */
    }
  }

  private void anchorInitialPose(Session clientSession, long now) {
    float[] pos = clientSession.scenePosition();
    float[] dir = clientSession.sceneDirection();
    Pose init = initialPose(pos, dir);
    if (init == null) {
      return;
    }
    player = init;
    playerHeight = pos[1];
    credit = 100;
    tick = now;
  }

  private void advancePose(LootPositionCodec.Position pt, long now) {
    if (!isValidCoord(pt.y()) || !isValidCoord(playerHeight)) {
      return;
    }
    credit = Math.min(600, credit + Math.max(0, now - tick) * 1e-9 * 1200);
    tick = now;
    double dx = pt.x() - player.x;
    double dz = pt.z() - player.z;
    double n = Math.hypot(dx, dz);
    double spent =
        useVerticalTravel ? HitFeedbackValidator.travel(dx, pt.y() - playerHeight, dz) : n;
    if (!Double.isFinite(spent) || spent > credit) {
      return;
    }
    double faceX = n > .5 ? dx / n : player.dx;
    double faceZ = n > .5 ? dz / n : player.dz;
    Pose next = new Pose(pt.x(), pt.z(), faceX, faceZ);
    if (!next.valid()) {
      return;
    }
    credit -= spent;
    playerHeight = pt.y();
    accepted = now;
    player = next;
  }

  private static Pose initialPose(float[] pos, float[] dir) {
    if (pos == null || pos.length < 3 || dir == null || dir.length < 3) {
      return null;
    }
    if (!isValidCoord(pos[0])
        || !isValidCoord(pos[1])
        || !isValidCoord(pos[2])
        || !Float.isFinite(dir[0])
        || !Float.isFinite(dir[1])
        || !Float.isFinite(dir[2])) {
      return null;
    }
    Pose init = new Pose(pos[0], pos[2], dir[0], dir[2]);
    return init.valid() ? init : null;
  }

  public boolean stillAtPracticeOrigin(org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    return player == null || accepted == 0
        || (player.x == origin.x() && player.z == origin.z() && playerHeight == origin.y()
            && player.dx == origin.dx() && player.dz == origin.dz());
  }

  public org.jfzr.physics.Vec acceptedPosition(long now) {
    return player != null && accepted == now
        ? new org.jfzr.physics.Vec(player.x, playerHeight, player.z)
        : null;
  }

  public org.jfzr.physics.Vec latestAcceptedPosition(long now, long maxAgeNanos) {
    if (player == null
        || !player.valid()
        || accepted == 0
        || !isValidCoord(playerHeight)) {
      return null;
    }
    long age = now - accepted;
    if (age < 0 || age >= maxAgeNanos) {
      return null;
    }
    return new org.jfzr.physics.Vec(player.x, playerHeight, player.z);
  }

  public void inspectPosition(org.jfzr.world.stage.StageObservation.Row row) {
    if (player != null && accepted != 0) {
      row.position(player.x, playerHeight, player.z);
    }
  }

  public boolean behind(int serial, long now) {
    return accepted != 0
        && now - accepted >= 0
        && now - accepted < 2_000_000_000L
        && behind(player, enemies.get(serial));
  }

  public static boolean behind(Pose pose, Pose inputPose) {
    return HitFeedbackValidator.behind(pose, inputPose, Math.nextDown(600d), -.5);
  }
}
