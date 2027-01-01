// 【模块职责】按空间和网格维护场景成员及邻近查询。
// 【上游入口与下游输出】AOI 更新入口登记或移除成员，查询返回指定范围候选。
// 【线程模型与不变量】以同步边界维护位置和索引的一致性，不混合不同空间。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整网格后用固定位置夹具对照增删和邻近结果。
package org.jfzr.net.aoi;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.jfzr.session.*;

/**
 * Per-instance identity is part of the key. Unknown or stale positions never create a new audience.
 */
public final class SpatialAoiGrid<T> {
  public static final int MAX_CELL_RADIUS = 16;
  private static final double MAX_HYSTERESIS_MARGIN = 2.0;
  private static final double HYSTERESIS_RATIO = 0.1;

  private record Space(String region, Object room) {}

  private record Loc(Space space, int x, int z, long cellKey) {}

  private final Map<Space, Map<Long, LinkedHashSet<T>>> spaces = new HashMap<>();
  private final Map<T, Loc> location = new HashMap<>();
  private final double width;
  private final double hysteresisMargin;
  private long cellChanges;

  public SpatialAoiGrid(double width) {
    if (!(width >= 1 && width <= 2048)) {
      throw new IllegalArgumentException("cell width");
    }

    this.width = width;
    this.hysteresisMargin = Math.min(MAX_HYSTERESIS_MARGIN, width * HYSTERESIS_RATIO);
  }

  public double hysteresisMargin() {
    return hysteresisMargin;
  }

  public synchronized long cellChanges() {
    return cellChanges;
  }

  private static long pack(int x, int z) {
    return ((long) x << 32) | Integer.toUnsignedLong(z);
  }

  private boolean withinHysteresis(Loc cur, double x, double z) {
    double minX = cur.x * width - hysteresisMargin;
    double maxX = (cur.x + 1) * width + hysteresisMargin;
    double minZ = cur.z * width - hysteresisMargin;
    double maxZ = (cur.z + 1) * width + hysteresisMargin;
    return x >= minX && x < maxX && z >= minZ && z < maxZ;
  }

  public synchronized void put(T id, String region, Object room, double x, double z) {
    if (region == null
        || !Double.isFinite(x)
        || !Double.isFinite(z)
        || Math.abs(x) > 1e7
        || Math.abs(z) > 1e7) {
      remove(id);
      return;
    }
    Loc cur = location.get(id);
    boolean sameSpace =
        cur != null && cur.space.region.equals(region) && Objects.equals(cur.space.room, room);
    if (sameSpace && withinHysteresis(cur, x, z)) {
      return;
    }
    int cx = (int) Math.floor(x / width);
    int cz = (int) Math.floor(z / width);
    long ck = pack(cx, cz);
    if (sameSpace && cur.cellKey == ck) {
      return;
    }

    Space sp = sameSpace ? cur.space : new Space(region, room);
    if (cur != null) {
      cellChanges++;
    }
    remove(id);
    spaces
        .computeIfAbsent(sp, inputSpace -> new HashMap<>())
        .computeIfAbsent(ck, k -> new LinkedHashSet<>())
        .add(id);
    location.put(id, new Loc(sp, cx, cz, ck));
  }

  public synchronized void remove(T id) {
    Loc old = location.remove(id);
    if (old == null) {
      return;
    }

    var grid = spaces.get(old.space);
    if (grid == null) {
      return;
    }

    var list = grid.get(old.cellKey);
    if (list != null) {
      list.remove(id);
      if (list.isEmpty()) {
        grid.remove(old.cellKey);
        if (grid.isEmpty()) {
          spaces.remove(old.space);
        }
      }
    }
  }

  public synchronized boolean contains(T id) {
    return location.containsKey(id);
  }

  public synchronized boolean matchesSpace(T id, String region, Object room) {
    Loc cur = location.get(id);
    return cur != null
        && Objects.equals(cur.space.region, region)
        && Objects.equals(cur.space.room, room);
  }

  public synchronized List<T> nearby(T id) {
    return nearby(id, 1);
  }

  public synchronized List<T> nearby(T id, int cellRadius) {
    int clampedRadius = Math.max(0, Math.min(cellRadius, MAX_CELL_RADIUS));
    Loc loc = location.get(id);
    if (loc == null) {
      return List.of();
    }

    var grid = spaces.get(loc.space);
    if (grid == null) {
      return List.of();
    }

    ArrayList<T> neighbours = new ArrayList<>(8);
    // Visit cells and peers in insertion order; observers depend on stable snapshots.
    for (int x = loc.x - clampedRadius; x <= loc.x + clampedRadius; x++) {
      for (int z = loc.z - clampedRadius; z <= loc.z + clampedRadius; z++) {
        var cell = grid.get(pack(x, z));
        if (cell == null) {
          continue;
        }
        appendOtherPeers(neighbours, cell, id);
      }
    }
    return neighbours;
  }

  private static <T> void appendOtherPeers(List<T> output, Set<T> peers, T self) {
    for (T peer : peers) {
      if (!Objects.equals(peer, self)) {
        output.add(peer);
      }
    }
  }

  public synchronized int removeIf(Predicate<T> shouldRemove) {
    if (shouldRemove == null || location.isEmpty()) {
      return 0;
    }
    ArrayList<T> stale = new ArrayList<>();
    for (T id : location.keySet()) {
      if (shouldRemove.test(id)) {
        stale.add(id);
      }
    }
    for (T id : stale) {
      remove(id);
    }
    return stale.size();
  }

  public synchronized int size() {
    return location.size();
  }

  public static final class Scenes {
    private static final int SWEEP_INTERVAL = 64;
    private final SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(24);
    private final AtomicInteger queryCount = new AtomicInteger();

    private final double unitsPerMetre;
    private final double maxWorldCoord;

    public Scenes() {
      this(VillagePositionStream.configuredUnitsPerMetre());
    }

    public Scenes(double unitsPerMetre) {
      if (!Double.isFinite(unitsPerMetre) || unitsPerMetre <= 0) {
        throw new IllegalArgumentException("a positive world-units-per-metre scale is required");
      }
      this.unitsPerMetre = unitsPerMetre;
      this.maxWorldCoord =
          VillageMotionFields.MotionLimits.fromProperties(unitsPerMetre).maxWorldCoord();
    }

    public void update(Session clientSession) {
      if (clientSession == null) {
        return;
      }
      float[] position = clientSession.scenePosition();
      if (clientSession.characterId() <= 0
          || !clientSession.villageEntry()
          || !validPosition(position)) {
        grid.remove(clientSession);
        return;
      }
      double mx = position[0] / unitsPerMetre;
      double mz = position[2] / unitsPerMetre;
      double maxMetres = maxWorldCoord / unitsPerMetre;
      if (!Double.isFinite(mx)
          || !Double.isFinite(mz)
          || Math.abs(mx) > maxMetres
          || Math.abs(mz) > maxMetres) {
        grid.remove(clientSession);
        return;
      }
      grid.put(
          clientSession,
          clientSession.currentStage(),
          clientSession.combatSector(),
          mx,
          mz);
    }

    public void forget(Session clientSession) {
      grid.remove(clientSession);
    }

    int size() {
      return grid.size();
    }

    private boolean validPosition(float[] position) {
      return VillageMotionFields.validPoint(position, maxWorldCoord);
    }

    private boolean isLiveVillageSession(Session session, SessionManager manager) {
      return session != null
          && manager != null
          && session.channel().isActive()
          && manager.get(session.id()) == session
          && session.stage() == Stage.GAME
          && session.villageEntry()
          && session.characterId() > 0
          && session.currentStage() != null
          && !session.currentStage().isBlank()
          && validPosition(session.scenePosition());
    }

    private static boolean sameVillageSpace(Session first, Session second) {
      return Objects.equals(first.currentStage(), second.currentStage())
          && Objects.equals(first.combatSector(), second.combatSector());
    }

    public Collection<Session> candidates(Session clientSession, SessionManager manager) {
      if (clientSession == null) {
        return List.of();
      }
      if (!clientSession.villageEntry()
          || !validPosition(clientSession.scenePosition())
          || clientSession.currentStage() == null
          || clientSession.currentStage().isBlank()) {
        grid.remove(clientSession);
        return List.of();
      }

      update(clientSession);
      List<Session> nearby = grid.nearby(clientSession, 1);
      List<Session> live = new ArrayList<>(nearby.size());
      for (Session peer : nearby) {
        if (!isLiveVillageSession(peer, manager)) {
          grid.remove(peer);
        } else if (!sameVillageSpace(peer, clientSession)
            || !grid.matchesSpace(peer, peer.currentStage(), peer.combatSector())) {
          update(peer);
        } else {
          live.add(peer);
        }
      }
      if ((queryCount.incrementAndGet() & (SWEEP_INTERVAL - 1)) == 0) {
        sweepStaleEntries(manager);
      }
      return live;
    }

    private void sweepStaleEntries(SessionManager manager) {
      grid.removeIf(
          session ->
              !isLiveVillageSession(session, manager)
                  || !grid.matchesSpace(session, session.currentStage(), session.combatSector()));
    }
  }
}
