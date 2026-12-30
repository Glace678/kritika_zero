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
  private record Space(String region, Object room) {}

  private record Loc(Space space, int x, int z, long cellKey) {}

  private final Map<Space, Map<Long, LinkedHashSet<T>>> spaces = new HashMap<>();
  private final Map<T, Loc> location = new HashMap<>();
  private final double width;

  public SpatialAoiGrid(double width) {
    if (!(width >= 1 && width <= 2048)) {
      throw new IllegalArgumentException("cell width");
    }

    this.width = width;
  }

  private static long pack(int x, int z) {
    return ((long) x << 32) | Integer.toUnsignedLong(z);
  }

  public synchronized void put(T id, String region, Object room, double x, double z) {
    if (region == null || !Double.isFinite(x + z) || Math.abs(x) > 1e7 || Math.abs(z) > 1e7) {
      remove(id);
      return;
    }
    int cx = (int) Math.floor(x / width), cz = (int) Math.floor(z / width);
    long ck = pack(cx, cz);
    Loc cur = location.get(id);
    if (cur != null
        && cur.cellKey == ck
        && cur.space.region.equals(region)
        && Objects.equals(cur.space.room, room)) {
      return;
    }

    Space sp =
        (cur != null && cur.space.region.equals(region) && Objects.equals(cur.space.room, room))
            ? cur.space
            : new Space(region, room);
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
        && cur.space.region.equals(region)
        && Objects.equals(cur.space.room, room);
  }

  public synchronized List<T> nearby(T id) {
    return nearby(id, 1);
  }

  public synchronized List<T> nearby(T id, int cellRadius) {
    if (cellRadius < 1) {
      throw new IllegalArgumentException("cell radius");
    }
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
    for (int x = loc.x - cellRadius; x <= loc.x + cellRadius; x++) {
      for (int z = loc.z - cellRadius; z <= loc.z + cellRadius; z++) {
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

    public Scenes() {
      this(VillagePositionStream.configuredUnitsPerMetre());
    }

    public Scenes(double unitsPerMetre) {
      if (!Double.isFinite(unitsPerMetre) || unitsPerMetre <= 0) {
        throw new IllegalArgumentException("a positive world-units-per-metre scale is required");
      }
      this.unitsPerMetre = unitsPerMetre;
    }

    public void update(Session clientSession) {
      float[] position = clientSession.scenePosition();
      if (position == null
          || position.length < 3
          || clientSession.characterId() <= 0
          || !clientSession.villageEntry()) {
        grid.remove(clientSession);
        return;
      }
      grid.put(
          clientSession,
          clientSession.currentStage(),
          clientSession.combatSector(),
          position[0] / unitsPerMetre,
          position[2] / unitsPerMetre);
    }

    public void forget(Session clientSession) {
      grid.remove(clientSession);
    }

    int size() {
      return grid.size();
    }

    private static boolean isLiveVillageSession(Session session, SessionManager manager) {
      return session != null
          && session.channel().isActive()
          && manager.get(session.id()) == session
          && session.stage() == Stage.GAME
          && session.villageEntry()
          && session.characterId() > 0
          && session.currentStage() != null
          && !session.currentStage().isBlank();
    }

    private static boolean sameVillageSpace(Session first, Session second) {
      return Objects.equals(first.currentStage(), second.currentStage())
          && Objects.equals(first.combatSector(), second.combatSector());
    }

    public Collection<Session> candidates(Session clientSession, SessionManager manager) {
      if (!clientSession.villageEntry() || clientSession.scenePosition() == null) {
        return manager.byStage(Stage.GAME);
      }

      update(clientSession);
      List<Session> nearby = grid.nearby(clientSession);
      List<Session> live = new ArrayList<>(nearby.size());
      for (Session peer : nearby) {
        if (!isLiveVillageSession(peer, manager)) {
          grid.remove(peer);
        } else if (!sameVillageSpace(peer, clientSession)) {
          update(peer);
        } else {
          live.add(peer);
        }
      }
      if ((queryCount.incrementAndGet() & (SWEEP_INTERVAL - 1)) == 0) {
        grid.removeIf(
            session ->
                !isLiveVillageSession(session, manager)
                    || !grid.matchesSpace(session, session.currentStage(), session.combatSector()));
      }
      return live;
    }
  }
}
