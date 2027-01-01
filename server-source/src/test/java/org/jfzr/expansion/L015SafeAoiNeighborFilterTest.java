// 【模块职责】验证 L015SafeAoiNeighborFilter 的就绪/撤销守卫、3D 有限坐标、距离优先扇出上限与副本组队双模式隔离。
// 【上游入口与下游输出】独立单测入口；断言 N2 探针场景、100 人主城截断与跨副本/空分线防泄漏。
// 【线程模型与不变量】单线程内嵌 Netty 通道夹具，不依赖外部数据库，退出前释放全部内嵌通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L015SafeAoiNeighborFilter 任何过滤规则后必须全量通过本测试。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.expansion.l015.L015SafeAoiNeighborFilter;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L015SafeAoiNeighborFilterTest {
  private static int assertions;

  private L015SafeAoiNeighborFilterTest() {}

  public static void main(String[] args) throws Exception {
    verifyReadinessAndRevocationGuards();
    verifyThreeDimensionalFiniteCoordinates();
    verifyDungeonPartyDualModeIsolation();
    verifyBoundedNearestFirstFanout();
    System.out.println(
        "{\"test\":\"L015SafeAoiNeighborFilterTest\",\"assertions\":"
            + assertions
            + ",\"status\":\"PASS\"}");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static Session makeSession(
      SessionManager manager,
      String id,
      int charId,
      boolean village,
      boolean identitySent,
      String currentStage,
      String sector,
      float[] pos) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session(id, ch, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(charId);
    session.villageEntry(village);
    session.identityFrameSent(identitySent);
    session.currentStage(currentStage);
    session.combatSector(sector);
    session.scenePosition(pos);
    manager.add(session);
    return session;
  }

  private static void verifyReadinessAndRevocationGuards() {
    SessionManager manager = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();

    Session actor =
        makeSession(manager, "actor", 1, true, true, "Town_A", "Sec_1", new float[] {0, 0, 0});
    Session readyPeer =
        makeSession(manager, "ready", 2, true, true, "Town_A", "Sec_1", new float[] {10, 0, 0});
    Session uninitPeer =
        makeSession(manager, "uninit", 3, true, false, "Town_A", "Sec_1", new float[] {5, 0, 0});
    Session revokedPeer =
        makeSession(manager, "revoked", 4, true, true, "Town_A", "Sec_1", new float[] {6, 0, 0});

    try {
      scenes.update(actor);
      scenes.update(readyPeer);
      scenes.update(uninitPeer);
      scenes.update(revokedPeer);
      revokedPeer.revoke();

      List<Session> neighbors = L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager);
      check(neighbors.size() == 1, "only 1 ready unrevoked peer should match");
      check(neighbors.contains(readyPeer), "readyPeer must be included");
      check(!neighbors.contains(uninitPeer), "uninitPeer must be excluded");
      check(!neighbors.contains(revokedPeer), "revokedPeer must be excluded");

      actor.identityFrameSent(false);
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "uninit actor must receive 0 neighbors");

      actor.identityFrameSent(true);
      actor.revoke();
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "revoked actor must receive 0 neighbors");
    } finally {
      closeSessions(List.of(actor, readyPeer, uninitPeer, revokedPeer));
    }
  }

  private static void forceScenePosition(Session session, float[] pos) throws Exception {
    Field villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object village = villageField.get(session);
    Field posField = village.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(village, pos);
  }

  private static boolean invokeHasValidPosition(float[] pos) throws Exception {
    Method m =
        L015SafeAoiNeighborFilter.class.getDeclaredMethod("hasValidPosition", float[].class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, (Object) pos);
  }

  private static void verifyThreeDimensionalFiniteCoordinates() throws Exception {
    check(invokeHasValidPosition(new float[] {0f, 1.5f, -2f}), "finite 3D position must pass");
    check(!invokeHasValidPosition(new float[] {0f, Float.NaN, 0f}), "NaN Y must be rejected");
    check(
        !invokeHasValidPosition(new float[] {0f, Float.POSITIVE_INFINITY, 0f}),
        "+Infinity Y must be rejected");
    check(
        !invokeHasValidPosition(new float[] {0f, Float.NEGATIVE_INFINITY, 0f}),
        "-Infinity Y must be rejected");
    check(!invokeHasValidPosition(new float[] {Float.NaN, 0f, 0f}), "NaN X must be rejected");
    check(!invokeHasValidPosition(new float[] {0f, 0f, Float.NaN}), "NaN Z must be rejected");

    SessionManager manager = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();

    Session actor =
        makeSession(manager, "actor", 10, true, true, "Town_A", "Sec_1", new float[] {0, 0, 0});
    Session goodPeer =
        makeSession(manager, "good", 11, true, true, "Town_A", "Sec_1", new float[] {10, 2, 0});
    Session nanYPeer =
        makeSession(manager, "nanY", 12, true, true, "Town_A", "Sec_1", new float[] {5, 0, 0});
    Session infYPeer =
        makeSession(manager, "infY", 13, true, true, "Town_A", "Sec_1", new float[] {5, 0, 0});
    Session negInfZPeer =
        makeSession(manager, "negInfZ", 14, true, true, "Town_A", "Sec_1", new float[] {5, 0, 0});

    try {
      scenes.update(actor);
      scenes.update(goodPeer);
      scenes.update(nanYPeer);
      scenes.update(infYPeer);
      scenes.update(negInfZPeer);

      forceScenePosition(nanYPeer, new float[] {5, Float.NaN, 0});
      forceScenePosition(infYPeer, new float[] {5, Float.POSITIVE_INFINITY, 0});
      forceScenePosition(negInfZPeer, new float[] {5, 0, Float.NEGATIVE_INFINITY});

      List<Session> neighbors = L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager);
      check(neighbors.size() == 1 && neighbors.contains(goodPeer), "only finite 3D peer matches");
      check(!neighbors.contains(nanYPeer), "NaN Y peer must be rejected");
      check(!neighbors.contains(infYPeer), "Infinity Y peer must be rejected");
      check(!neighbors.contains(negInfZPeer), "-Infinity Z peer must be rejected");

      forceScenePosition(actor, new float[] {0, Float.NaN, 0});
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "actor with NaN Y must receive 0 neighbors");

      forceScenePosition(actor, new float[] {0, Float.NEGATIVE_INFINITY, 0});
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "actor with -Infinity Y must receive 0 neighbors");
    } finally {
      closeSessions(List.of(actor, goodPeer, nanYPeer, infYPeer, negInfZPeer));
    }
  }

  private static void verifyDungeonPartyDualModeIsolation() throws Exception {
    SessionManager manager = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();

    Session actor =
        makeSession(
            manager, "dg-actor", 20, false, true, "Dungeon_01", "Room_A", new float[] {0, 0, 0});
    Session teammate1 =
        makeSession(
            manager, "dg-mate1", 21, false, true, "Dungeon_01", "Room_A", new float[] {500, 1, 0});
    Session teammate2 =
        makeSession(
            manager, "dg-mate2", 22, false, true, "Dungeon_01", "Room_A", new float[] {10, 0, 0});
    Session otherRoom =
        makeSession(
            manager, "dg-roomB", 23, false, true, "Dungeon_01", "Room_B", new float[] {1, 0, 0});
    Session otherStage =
        makeSession(
            manager, "dg-stage2", 24, false, true, "Dungeon_02", "Room_A", new float[] {1, 0, 0});
    Session townPeer =
        makeSession(
            manager, "town-peer", 25, true, true, "Dungeon_01", "Room_A", new float[] {1, 0, 0});
    Session uninitMate =
        makeSession(
            manager, "dg-uninit", 26, false, false, "Dungeon_01", "Room_A", new float[] {2, 0, 0});
    Session revokedMate =
        makeSession(
            manager, "dg-revoked", 27, false, true, "Dungeon_01", "Room_A", new float[] {3, 0, 0});
    Session nanYMate =
        makeSession(
            manager, "dg-nanY", 28, false, true, "Dungeon_01", "Room_A", new float[] {4, 0, 0});

    try {
      revokedMate.revoke();
      forceScenePosition(nanYMate, new float[] {4, Float.NaN, 0});

      List<Session> neighbors = L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager);
      check(neighbors.size() == 2, "exactly 2 ready same-stage same-sector teammates must match");
      check(neighbors.contains(teammate1), "teammate1 must be included even at distance 500");
      check(neighbors.contains(teammate2), "teammate2 must be included");
      check(!neighbors.contains(otherRoom), "other combatSector must be isolated");
      check(!neighbors.contains(otherStage), "other currentStage must be isolated");
      check(!neighbors.contains(townPeer), "villageEntry=true peer must not mix with dungeon");
      check(!neighbors.contains(uninitMate), "uninit dungeon teammate must be excluded");
      check(!neighbors.contains(revokedMate), "revoked dungeon teammate must be excluded");
      check(!neighbors.contains(nanYMate), "NaN-Y dungeon teammate must be excluded");

      List<Session> withoutGrid = L015SafeAoiNeighborFilter.findNeighbors(null, actor, manager);
      check(withoutGrid.size() == 2, "dungeon mode works without AOI grid reference");

      actor.combatSector("   ");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "blank combatSector in dungeon mode must return empty without fallback");

      actor.combatSector(null);
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "null combatSector in dungeon mode must return empty without fallback");

      actor.combatSector("Room_A");
      actor.currentStage(" ");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "blank currentStage in dungeon mode must return empty without fallback");
    } finally {
      closeSessions(
          List.of(
              actor,
              teammate1,
              teammate2,
              otherRoom,
              otherStage,
              townPeer,
              uninitMate,
              revokedMate,
              nanYMate));
    }
  }

  private static void verifyBoundedNearestFirstFanout() {
    check(L015SafeAoiNeighborFilter.DEFAULT_MAX_FANOUT == 64, "DEFAULT_MAX_FANOUT must be 64");

    SessionManager manager = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    List<Session> allSessions = new ArrayList<>();

    Session actor =
        makeSession(manager, "crowd-actor", 100, true, true, "Town_A", "Sec_1", new float[] {0, 0, 0});
    allSessions.add(actor);
    scenes.update(actor);

    // Insert 100 town peers in reverse distance order inside the same 3x3 AOI neighborhood.
    Set<String> expectedNearest64 = new HashSet<>();
    for (int dist = 100; dist >= 1; dist--) {
      String id = "peer-" + dist;
      Session peer =
          makeSession(
              manager,
              id,
              1000 + dist,
              true,
              true,
              "Town_A",
              "Sec_1",
              new float[] {dist * 0.5f, 0f, 0f});
      allSessions.add(peer);
      scenes.update(peer);
      if (dist <= 64) {
        expectedNearest64.add(id);
      }
    }

    try {
      List<Session> defaultCapped =
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager);
      check(defaultCapped.size() == 64, "default fanout must cap 100 peers strictly at 64");
      Set<String> actualIds = new HashSet<>();
      for (Session peer : defaultCapped) {
        actualIds.add(peer.id());
      }
      check(
          actualIds.equals(expectedNearest64),
          "default fanout must return the exact 64 nearest peers");
      check("peer-1".equals(defaultCapped.get(0).id()), "nearest peer-1 must be first");
      check("peer-64".equals(defaultCapped.get(63).id()), "64th nearest peer-64 must be last");

      List<Session> customCap =
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager, 5);
      check(customCap.size() == 5, "custom maxFanout=5 must return 5 peers");
      check("peer-1".equals(customCap.get(0).id()) && "peer-5".equals(customCap.get(4).id()),
          "custom maxFanout=5 must return peer-1..peer-5");

      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager, 0).isEmpty(),
          "maxFanout=0 must return empty");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager, -3).isEmpty(),
          "negative maxFanout must return empty");
    } finally {
      closeSessions(allSessions);
    }
  }

  private static void closeSessions(List<Session> sessions) {
    for (Session session : sessions) {
      if (session != null && session.channel() instanceof EmbeddedChannel embedded) {
        embedded.finishAndReleaseAll();
      }
    }
  }
}
