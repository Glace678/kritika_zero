// 【模块职责】验证 SpatialAoiGrid.Scenes 的 unitsPerMetre 米制换算、边界过滤与非法输入快速失败。
// 【上游入口与下游输出】使用内嵌通道与内存会话夹具调用 Scenes.update/candidates，断言候选集合与异常契约。
// 【线程模型与不变量】纯内存单线程顺序测试，修改系统属性后在 finally 中恢复，不依赖外部网络或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留默认 10.0、显式 1.0、超距过滤、非法 scale 与 NaN/离村剔除断言。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Collection;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class SpatialAoiGridUnitTest {
  private static final String SCALE_PROP = "jfzr.p14.aoi.unitsPerMetre";

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Session villageSession(SessionManager manager, int id, float x, float z) {
    var channel = new EmbeddedChannel();
    var session = new Session("s-" + id, channel, Stage.GAME);
    session.characterId(100 + id);
    session.playerSerial(id);
    session.villageEntry(true);
    session.currentStage("Town");
    session.combatSector("Square");
    session.scenePosition(new float[] {x, 0f, z});
    manager.add(session);
    return session;
  }

  private static void closeAll(Session... sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static void verifyDefaultScaleRecallAndFiltering() {
    var manager = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes();
    Session origin = villageSession(manager, 1, 0f, 0f);
    Session tenMetres = villageSession(manager, 2, 100f, 0f);
    Session twentyFourMetres = villageSession(manager, 3, 240f, 0f);
    Session fiftyMetres = villageSession(manager, 4, 500f, 0f);
    try {
      scenes.update(origin);
      scenes.update(tenMetres);
      Collection<Session> atTen = scenes.candidates(origin, manager);
      require(atTen.size() == 1 && atTen.contains(tenMetres), "10m peer (100 world units) must be recalled");

      scenes.forget(tenMetres);
      scenes.update(twentyFourMetres);
      Collection<Session> atTwentyFour = scenes.candidates(origin, manager);
      require(
          atTwentyFour.size() == 1 && atTwentyFour.contains(twentyFourMetres),
          "24m peer (240 world units) must be recalled");

      scenes.forget(twentyFourMetres);
      scenes.update(fiftyMetres);
      Collection<Session> atFifty = scenes.candidates(origin, manager);
      require(atFifty.isEmpty(), "50m peer (500 world units) must be filtered out of 3x3 grid");
    } finally {
      closeAll(origin, tenMetres, twentyFourMetres, fiftyMetres);
    }
  }

  private static void verifyExplicitOneToOneScale() {
    var manager = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes(1.0);
    Session origin = villageSession(manager, 11, 0f, 0f);
    Session twentyMetres = villageSession(manager, 12, 20f, 0f);
    Session fiftyMetres = villageSession(manager, 13, 50f, 0f);
    try {
      scenes.update(origin);
      scenes.update(twentyMetres);
      scenes.update(fiftyMetres);
      Collection<Session> found = scenes.candidates(origin, manager);
      require(
          found.size() == 1 && found.contains(twentyMetres) && !found.contains(fiftyMetres),
          "1:1 explicit scale must recall 20m peer and filter 50m peer");
    } finally {
      closeAll(origin, twentyMetres, fiftyMetres);
    }
  }

  private static void verifyInvalidScaleRejected() {
    double[] invalid = {0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : invalid) {
      boolean threw = false;
      try {
        new SpatialAoiGrid.Scenes(bad);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      require(threw, "invalid scale must throw IllegalArgumentException: " + bad);
    }
  }

  private static void verifySystemPropertyScale() {
    String previous = System.getProperty(SCALE_PROP);
    try {
      System.setProperty(SCALE_PROP, "not-a-number");
      boolean threwNumber = false;
      try {
        new SpatialAoiGrid.Scenes();
      } catch (NumberFormatException expected) {
        threwNumber = true;
      }
      require(threwNumber, "non-numeric property must throw NumberFormatException");

      System.setProperty(SCALE_PROP, "0");
      boolean threwIllegal = false;
      try {
        new SpatialAoiGrid.Scenes();
      } catch (IllegalArgumentException expected) {
        threwIllegal = true;
      }
      require(threwIllegal, "non-positive property must throw IllegalArgumentException");
    } finally {
      if (previous == null) {
        System.clearProperty(SCALE_PROP);
      } else {
        System.setProperty(SCALE_PROP, previous);
      }
    }
  }

  private static void verifyInvalidPositionAndNonVillageRemoval() {
    var rawGrid = new SpatialAoiGrid<String>(24);
    rawGrid.put("a", "Town", "Square", 0.0, 0.0);
    rawGrid.put("b", "Town", "Square", 10.0, 0.0);
    require(rawGrid.nearby("a").size() == 1, "raw grid should recall nearby peer");
    rawGrid.put("b", "Town", "Square", Double.NaN, 0.0);
    require(rawGrid.nearby("a").isEmpty(), "NaN coordinate must remove peer from grid");
    rawGrid.put("b", "Town", "Square", 10.0, 0.0);
    require(rawGrid.nearby("a").size() == 1, "raw grid should re-admit valid peer");
    rawGrid.put("b", "Town", "Square", 2e7, 0.0);
    require(rawGrid.nearby("a").isEmpty(), "raw grid coordinate exceeding 1e7 must remove peer");

    var manager = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes();
    Session viewer = villageSession(manager, 21, 0f, 0f);
    Session peer = villageSession(manager, 22, 100f, 0f);
    try {
      scenes.update(viewer);
      scenes.update(peer);
      require(scenes.candidates(viewer, manager).size() == 1, "initial peer should be present");

      boolean rejectedExtreme = false;
      try {
        peer.scenePosition(new float[] {2e8f, 0f, 0f});
      } catch (IllegalArgumentException expected) {
        rejectedExtreme = true;
      }
      require(rejectedExtreme, "SessionVillagePose must reject coordinate exceeding maxWorldCoord");
      require(
          scenes.candidates(viewer, manager).size() == 1,
          "rejected extreme coordinate must not evict peer from grid");

      var fineScenes = new SpatialAoiGrid.Scenes(1e-3);
      fineScenes.update(viewer);
      peer.scenePosition(new float[] {20_000f, 0f, 0f});
      fineScenes.update(peer);
      require(
          fineScenes.candidates(viewer, manager).isEmpty(),
          "coordinate exceeding 1e7 metres must remove peer from grid");

      peer.scenePosition(new float[] {100f, 0f, 0f});
      scenes.update(peer);
      require(scenes.candidates(viewer, manager).size() == 1, "valid peer should rejoin grid");

      peer.scenePosition(null);
      scenes.update(peer);
      require(scenes.candidates(viewer, manager).isEmpty(), "null position must remove peer from grid");

      peer.scenePosition(new float[] {100f, 0f, 0f});
      scenes.update(peer);
      require(scenes.candidates(viewer, manager).size() == 1, "peer with restored position should rejoin");

      peer.villageEntry(false);
      scenes.update(peer);
      require(scenes.candidates(viewer, manager).isEmpty(), "non-village session must be removed from grid");
    } finally {
      closeAll(viewer, peer);
    }
  }

  private static void verifyMatchesSpace() {
    var grid = new SpatialAoiGrid<String>(24);
    require(!grid.matchesSpace("a", "TownA", "Square"), "unindexed peer must not match space");

    grid.put("a", "TownA", "Square", 10.0, 20.0);
    require(grid.matchesSpace("a", "TownA", "Square"), "indexed peer must match exact space");
    require(!grid.matchesSpace("a", "TownB", "Square"), "mismatched region must return false");
    require(!grid.matchesSpace("a", "TownA", "Market"), "mismatched room must return false");
    require(!grid.matchesSpace("a", null, "Square"), "null region must return false");
    require(!grid.matchesSpace("a", "TownA", null), "null room must return false when room non-null");

    grid.put("a", "TownB", null, 10.0, 20.0);
    require(grid.matchesSpace("a", "TownB", null), "updated peer must match new space with null room");
    require(!grid.matchesSpace("a", "TownA", "Square"), "old space must no longer match");

    grid.remove("a");
    require(!grid.matchesSpace("a", "TownB", null), "removed peer must not match space");
  }

  private static void verifyMatchesSpaceContract() {
    var grid = new SpatialAoiGrid<String>(24);
    require(!grid.matchesSpace("missing", "V01", "S1"), "unknown id must not match space");
    grid.put("p1", "V01", "S1", 0.0, 0.0);
    require(grid.matchesSpace("p1", "V01", "S1"), "indexed id must match its current space");
    require(!grid.matchesSpace("p1", "V02", "S1"), "wrong region must not match space");
    require(!grid.matchesSpace("p1", "V01", "S2"), "wrong room must not match space");
    require(!grid.matchesSpace("p1", null, "S1"), "null region must not match space");
    grid.put("p2", "V01", null, 5.0, 0.0);
    require(grid.matchesSpace("p2", "V01", null), "null room must match null room");
    require(!grid.matchesSpace("p2", "V01", "S1"), "null room must not match non-null room");
    grid.remove("p1");
    require(!grid.matchesSpace("p1", "V01", "S1"), "removed id must not match space");
  }

  private static void verifyCrossTownSpaceDriftFilteredAndSwept() {
    var manager = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes();
    Session v01Viewer = villageSession(manager, 31, 0f, 0f);
    Session mover = villageSession(manager, 32, 50f, 0f);
    Session v02Viewer = villageSession(manager, 33, 40f, 0f);
    Session farDrifted = villageSession(manager, 34, 1000f, 1000f);
    v01Viewer.currentStage("V01");
    mover.currentStage("V01");
    v02Viewer.currentStage("V02");
    farDrifted.currentStage("V01");
    try {
      scenes.update(v01Viewer);
      scenes.update(mover);
      scenes.update(v02Viewer);
      scenes.update(farDrifted);
      require(scenes.candidates(v01Viewer, manager).contains(mover), "same-town peer must be returned initially");

      // CASE-2B: mover switches V01 -> V02 without calling scenes.update(mover)
      mover.currentStage("V02");
      Collection<Session> v01AfterSwitch = scenes.candidates(v01Viewer, manager);
      require(
          v01AfterSwitch.isEmpty(),
          "CASE-2B: cross-town drifted peer must not be returned in V01, got " + v01AfterSwitch.size());

      Collection<Session> v02Candidates = scenes.candidates(v02Viewer, manager);
      require(
          v02Candidates.size() == 1 && v02Candidates.contains(mover),
          "drifted peer must be migrated to V02 on detection");

      // Sector drift inside V02 must also be filtered and migrated
      mover.combatSector("East");
      require(
          scenes.candidates(v02Viewer, manager).isEmpty(),
          "cross-sector drifted peer must not be returned in old sector");

      // Periodic sweep must remove far-cell drifted peer whose matchesSpace is false
      farDrifted.currentStage("V02");
      int sizeBeforeSweep = scenes.size();
      for (int i = 0; i < 64; i++) {
        scenes.candidates(v01Viewer, manager);
      }
      require(
          scenes.size() < sizeBeforeSweep,
          "periodic sweep must evict far-cell drifted entry, before="
              + sizeBeforeSweep
              + " after="
              + scenes.size());
    } finally {
      closeAll(v01Viewer, mover, v02Viewer, farDrifted);
    }
  }

  private static void verifyFailClosedForInvalidOrNonVillageQuerier() {
    var manager = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes();
    Session querier = villageSession(manager, 41, 0f, 0f);
    Session sameTownPeer = villageSession(manager, 42, 50f, 0f);
    Session otherTownPeer = villageSession(manager, 43, 50f, 0f);
    Session dungeonPeer = villageSession(manager, 44, 50f, 0f);
    querier.currentStage("V01");
    sameTownPeer.currentStage("V01");
    otherTownPeer.currentStage("V02");
    dungeonPeer.villageEntry(false);
    dungeonPeer.currentStage("Dungeon01");
    try {
      scenes.update(querier);
      scenes.update(sameTownPeer);
      scenes.update(otherTownPeer);
      scenes.update(dungeonPeer);
      Collection<Session> baseline = scenes.candidates(querier, manager);
      require(
          baseline.size() == 1 && baseline.contains(sameTownPeer),
          "baseline valid village querier must see only same-town peer");

      // Null position (mid-teleport) must fail-closed and evict stale querier entry
      querier.scenePosition(null);
      Collection<Session> nullPosCandidates = scenes.candidates(querier, manager);
      require(
          nullPosCandidates.isEmpty()
              && !nullPosCandidates.contains(otherTownPeer)
              && !nullPosCandidates.contains(dungeonPeer),
          "INV-07: null-position querier must fail-closed without leaking other town or dungeon sessions");
      require(
          scenes.candidates(sameTownPeer, manager).isEmpty(),
          "null-position querier must be evicted from AOI grid");

      // Restore valid state and confirm re-admission
      querier.scenePosition(new float[] {0f, 0f, 0f});
      scenes.update(querier);
      require(
          scenes.candidates(querier, manager).contains(sameTownPeer),
          "restored querier must see same-town peer again");

      // Non-village querier (e.g. entered dungeon) must fail-closed and evict stale querier entry
      querier.villageEntry(false);
      Collection<Session> nonVillageCandidates = scenes.candidates(querier, manager);
      require(
          nonVillageCandidates.isEmpty()
              && !nonVillageCandidates.contains(otherTownPeer)
              && !nonVillageCandidates.contains(dungeonPeer),
          "INV-07: non-village querier must fail-closed without leaking other town or dungeon sessions");
      require(
          scenes.candidates(sameTownPeer, manager).isEmpty(),
          "non-village querier must be evicted from AOI grid");

      // Blank or null stage querier must fail-closed
      querier.villageEntry(true);
      scenes.update(querier);
      querier.currentStage("   ");
      require(
          scenes.candidates(querier, manager).isEmpty(),
          "blank-stage querier must fail-closed");
      querier.currentStage(null);
      require(
          scenes.candidates(querier, manager).isEmpty(),
          "null-stage querier must fail-closed");
      require(
          scenes.candidates(null, manager).isEmpty(),
          "null querier must fail-closed");
    } finally {
      closeAll(querier, sameTownPeer, otherTownPeer, dungeonPeer);
    }
  }

  public static void main(String[] args) {
    verifyDefaultScaleRecallAndFiltering();
    verifyExplicitOneToOneScale();
    verifyInvalidScaleRejected();
    verifySystemPropertyScale();
    verifyInvalidPositionAndNonVillageRemoval();
    verifyMatchesSpace();
    verifyMatchesSpaceContract();
    verifyCrossTownSpaceDriftFilteredAndSwept();
    verifyFailClosedForInvalidOrNonVillageQuerier();
    System.out.println("SpatialAoiGridUnitTest OK");
  }
}
