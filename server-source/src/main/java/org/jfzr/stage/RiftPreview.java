// 【模块职责】生成原创裂隙房间的离线拓扑，提供可重放的四向门槽数据。
// 【上游入口与下游输出】ServerEntry --plan-rift 调用，输出种子和逐层门掩码；不写数据库。
// 【线程模型与不变量】运行中所有域只由调用线程修改，跨边缘门互逆，保留连通骨架。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门型后重跑独立连通和矛盾测试；本入口不加载原版房间或怪物。
package org.jfzr.stage;

import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.SplittableRandom;

public final class RiftPreview {
  static final int SIZE = 6;
  static final int CELLS = SIZE * SIZE;
  public static final int MIN_FLOOR = 1;
  public static final int MAX_FLOOR = 1000;
  private static final int ALL_TILES = 0xffff;
  private static final int[] OPEN_TILES = {0xaaaa, 0xcccc, 0xf0f0, 0xff00};
  private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
  private static final long FLOOR_MIX_SALT = 0xD1B54A32D192ED03L;
  private static final byte[] DIGEST_DOMAIN = "rift-floor-seed-v2:".getBytes(StandardCharsets.UTF_8);

  public record FloorScaling(int floor, double hpMultiplier, double attackMultiplier) {}

  private RiftPreview() {}

  public static void run(String[] args, PrintStream out) {
    if (args.length != 3 || !args[0].equals("--plan-rift")) {
      throw new IllegalArgumentException("Expected --plan-rift <seed> <layers 1..1000>");
    }
    long seed = Long.parseLong(args[1]);
    int layers = Integer.parseInt(args[2]);
    if (layers < MIN_FLOOR || layers > MAX_FLOOR) {
      throw new IllegalArgumentException("Expected 1..1000 layers");
    }
    HexFormat hex = HexFormat.of();
    out.println("rift-topology-v2 " + SIZE + " " + seed);
    for (int layer = MIN_FLOOR; layer <= layers; layer++) {
      long floorSeed = deriveFloorSeed(seed, layer);
      byte[] doors = generateTopology(floorSeed);
      FloorScaling scaling = floorScaling(layer);
      out.printf(
          Locale.ROOT,
          "%d %s %s hp=%.3f atk=%.3f%n",
          layer,
          redactedSeedDigest(floorSeed),
          hex.formatHex(doors),
          scaling.hpMultiplier(),
          scaling.attackMultiplier());
    }
  }

  public static long deriveFloorSeed(long runSeed, int floor) {
    validateFloor(floor);
    long z = (runSeed + (floor * GOLDEN_GAMMA)) ^ FLOOR_MIX_SALT;
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  public static FloorScaling floorScaling(int floor) {
    validateFloor(floor);
    int step = floor - 1;
    double hpMultiplier = Math.round((1.0 + step * 0.15) * 1000.0) / 1000.0;
    double attackMultiplier = Math.round((1.0 + step * 0.08) * 1000.0) / 1000.0;
    return new FloorScaling(floor, hpMultiplier, attackMultiplier);
  }

  public static String redactedSeedDigest(long floorSeed) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update(DIGEST_DOMAIN);
      md.update(ByteBuffer.allocate(Long.BYTES).putLong(floorSeed).array());
      byte[] hash = md.digest();
      return "sha256:" + HexFormat.of().formatHex(hash, 0, 8);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 algorithm unavailable", unavailable);
    }
  }

  private static void validateFloor(int floor) {
    if (floor < MIN_FLOOR || floor > MAX_FLOOR) {
      throw new IllegalArgumentException(
          "Rift floor must be in range " + MIN_FLOOR + ".." + MAX_FLOOR + ": " + floor);
    }
  }

  public static byte[] generateTopology(long floorSeed) {
    return generate(new SplittableRandom(floorSeed));
  }

  static byte[] generate(SplittableRandom random) {
    int[] backbone = backbone(random);
    int[] domains = new int[CELLS];
    Arrays.fill(domains, ALL_TILES);
    for (int cell = 0; cell < CELLS; cell++) {
      for (int door = 0; door < 4; door++) {
        if (neighbor(cell, door) < 0) {
          domains[cell] &= socket(door, false);
        }
        if ((backbone[cell] & (1 << door)) != 0) {
          domains[cell] &= socket(door, true);
        }
      }
    }
    return collapse(domains, random);
  }

  private static int[] backbone(SplittableRandom random) {
    int[] doors = new int[CELLS];
    boolean[] visited = new boolean[CELLS];
    var stack = new ArrayDeque<Integer>();
    stack.push(0);
    visited[0] = true;
    while (!stack.isEmpty()) {
      int cell = stack.peek();
      int door = unvisitedDoor(cell, visited, random);
      if (door < 0) {
        stack.pop();
        continue;
      }
      int next = neighbor(cell, door);
      visited[next] = true;
      doors[cell] |= 1 << door;
      doors[next] |= 1 << opposite(door);
      stack.push(next);
    }
    return doors;
  }

  private static int unvisitedDoor(int cell, boolean[] visited, SplittableRandom random) {
    int start = random.nextInt(4);
    for (int offset = 0; offset < 4; offset++) {
      int door = (start + offset) % 4;
      int next = neighbor(cell, door);
      if (next >= 0 && !visited[next]) {
        return door;
      }
    }
    return -1;
  }

  private static byte[] collapse(int[] domains, SplittableRandom random) {
    var agenda = new ArrayDeque<Integer>();
    for (int cell = 0; cell < CELLS; cell++) {
      agenda.add(cell);
    }
    propagate(domains, agenda);
    for (int cell = smallestDomain(domains); cell >= 0; cell = smallestDomain(domains)) {
      int remaining = domains[cell];
      int selected = random.nextInt(Integer.bitCount(remaining));
      for (int i = 0; i < selected; i++) {
        remaining &= remaining - 1;
      }
      domains[cell] = Integer.lowestOneBit(remaining);
      agenda.add(cell);
      propagate(domains, agenda);
    }
    byte[] result = new byte[CELLS];
    for (int i = 0; i < CELLS; i++) {
      result[i] = (byte) Integer.numberOfTrailingZeros(domains[i]);
    }
    return result;
  }

  private static int smallestDomain(int[] domains) {
    int selected = -1;
    int best = 17;
    for (int cell = 0; cell < CELLS; cell++) {
      int count = Integer.bitCount(domains[cell]);
      if (count > 1 && count < best) {
        selected = cell;
        best = count;
      }
    }
    return selected;
  }

  static void propagate(int[] domains, ArrayDeque<Integer> agenda) {
    while (!agenda.isEmpty()) {
      int cell = agenda.removeFirst();
      if (domains[cell] == 0) {
        throw new IllegalArgumentException("Unsatisfiable door sockets");
      }
      for (int door = 0; door < 4; door++) {
        int next = neighbor(cell, door);
        if (next >= 0 && revise(domains, cell, door, next)) {
          agenda.add(next);
        }
      }
    }
  }

  private static boolean revise(int[] domains, int from, int door, int to) {
    int allowed = 0;
    int reverse = opposite(door);
    if ((domains[from] & socket(door, false)) != 0) {
      allowed |= socket(reverse, false);
    }
    if ((domains[from] & socket(door, true)) != 0) {
      allowed |= socket(reverse, true);
    }
    int old = domains[to];
    domains[to] &= allowed;
    return old != domains[to];
  }

  private static int socket(int door, boolean opened) {
    int mask = OPEN_TILES[door];
    if (!opened) {
      return ALL_TILES ^ mask;
    }
    return mask;
  }

  private static int opposite(int door) {
    return door ^ 2;
  }

  private static int neighbor(int cell, int door) {
    int row = cell / SIZE;
    int column = cell % SIZE;
    return switch (door) {
      case 0 -> row > 0 ? cell - SIZE : -1;
      case 1 -> column + 1 < SIZE ? cell + 1 : -1;
      case 2 -> row + 1 < SIZE ? cell + SIZE : -1;
      case 3 -> column > 0 ? cell - 1 : -1;
      default -> throw new AssertionError("Invalid cardinal direction");
    };
  }
}
