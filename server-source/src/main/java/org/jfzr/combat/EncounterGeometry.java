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
        || !LootPositionCodec.supports(packet.opcode())) {
      return;
    }

    try {
      for (var pt : LootPositionCodec.read(packet.opcode(), packet.body())) {
        if (pt.serial() != clientSession.playerSerial()) {
          continue;
        }

        if (player == null) {
          float[] pos = clientSession.scenePosition(), dir = clientSession.sceneDirection();
          if (pos == null || dir == null) {
            return;
          }
          player = new Pose(pos[0], pos[2], dir[0], dir[2]);
          playerHeight = pos[1];
          credit = 100;
          tick = now;
        }
        credit = Math.min(600, credit + Math.max(0, now - tick) * 1e-9 * 1200);
        tick = now;
        double dx = pt.x() - player.x, dz = pt.z() - player.z, n = Math.hypot(dx, dz);
        double spent =
            useVerticalTravel ? HitFeedbackValidator.travel(dx, pt.y() - playerHeight, dz) : n;
        if (!Double.isFinite(spent) || spent > credit) {
          continue;
        }

        credit -= spent;
        playerHeight = pt.y();
        accepted = now;
        double x = pt.x(), z = pt.z();
        double faceX = n > .5 ? dx / n : player.dx;
        double faceZ = n > .5 ? dz / n : player.dz;
        player = new Pose(x, z, faceX, faceZ);
      }
    } catch (IllegalArgumentException ignored) {
      /* no authoritative position update */
    }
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

  public void inspectPosition(org.jfzr.world.stage.StageObservation.Row row) {
    if (player != null && accepted != 0) {
      row.position(player.x, playerHeight, player.z);
    }
  }

  public boolean behind(int serial, long now) {
    return accepted != 0 && now - accepted < 2_000_000_000L && behind(player, enemies.get(serial));
  }

  public static boolean behind(Pose pose, Pose inputPose) {
    return HitFeedbackValidator.behind(pose, inputPose, Math.nextDown(600d), -.5);
  }
}
