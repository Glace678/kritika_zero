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
  public record Pose(double x, double z, double dx, double dz) {
    boolean valid() {
      return Double.isFinite(x + z + dx + dz) && Math.hypot(dx, dz) > .01;
    }
  }

  private static final int OP_REBIRTH_POS = 0x0968;

  private final Map<Integer, Pose> enemies = new HashMap<>();
  private List<SdbSectorReader.Pop> base;
  private Pose player;
  private long tick, accepted;
  private double credit;
  private double playerHeight = Double.NaN;
  private boolean useVerticalTravel;

  public void useVerticalTravel(boolean enabled) {
    useVerticalTravel = enabled;
  }

  public void reset() {
    playerHeight = Double.NaN;
    enemies.clear();
    base = null;
    player = null;
    tick = 0;
    accepted = 0;
    credit = 0;
  }

  public void npc(int serial, Pose pose) {
    if (pose.valid()) {
      enemies.put(serial, pose);
    }
  }

  public Pose enemyPose(int serial) {
    return enemies.get(serial);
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
      npc(serial, new Pose(xy[0], xy[1], dir[0], dir[2]));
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
            || !Double.isFinite(pt.x())
            || !Double.isFinite(pt.y())
            || !Double.isFinite(pt.z())) {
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
    if (!Float.isFinite(pos[0])
        || !Float.isFinite(pos[1])
        || !Float.isFinite(pos[2])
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
        || !Double.isFinite(playerHeight)) {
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
