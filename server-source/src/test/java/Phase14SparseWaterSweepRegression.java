// 【模块职责】逐步复核稀疏扫描未改变浅水状态原始位。
// 【上游入口与下游输出】合成固定地形，比较原全扫描实现留下的独立摘要。
// 【线程模型与不变量】单线程运行；两个既有求解器均检验固定内墙、干湿与真实动量。
// 【安全修改指南】不要刷新预期以迁就回退；改完整守恒公式须另做科学对账。
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.SplittableRandom;
import org.jfzr.physics.fluid.ShallowWater;

public final class Phase14SparseWaterSweepRegression {
  private static final int SIZE = 64;
  private static final int STEPS = 64;
  private static final double DRY = 1e-10;
  // Unmodified hot60 JAR 5cee5222f214d09fad7b2d00e2ede346c7de0688cecdf410c91d167a749c9cbf.
  // Reference ran on Temurin 21.0.13.1+2.
  // Order: sparse symmetric/asymmetric, then dense symmetric/asymmetric.
  private static final String[] EXPECTED = {
    "55f79494f7c93f9d3a382e9ebf4ef7019ea35beb063179da60912c5910305d6d",
    "5e2023b7b949c92d8e92314dc381c1e74a511d83a1757c5fee52a33bb92ff22a",
    "0a06fca2accc89efbd6746f86e0546fc4e0c1057ad92bc4bd59b51b68b63ccef",
    "f4b2b17b3e41f29caa28a8fadbec93251f379f66a6ee57a5919d300f173bdcc0"
  };

  private Phase14SparseWaterSweepRegression() {}

  public static void main(String[] args) throws Exception {
    String[] actual = new String[EXPECTED.length];
    int caseIndex = 0;
    for (boolean sparse : new boolean[] {true, false}) {
      for (boolean symmetric : new boolean[] {true, false}) {
        String proof = fingerprint(sparse, symmetric);
        actual[caseIndex++] = proof;
        System.out.printf("sparse=%b symmetric=%b %s%n", sparse, symmetric, proof);
      }
    }
    require(Arrays.equals(actual, EXPECTED), "reference sweep bit patterns changed");
  }

  private static String fingerprint(boolean sparse, boolean symmetric) throws Exception {
    var terrain = new double[SIZE * SIZE];
    var active = new boolean[terrain.length];
    var seed = new SplittableRandom(146_023);
    for (int i = 0; i < terrain.length; i++) {
      int x = i % SIZE;
      int y = i / SIZE;
      active[i] = usable(x, y, sparse);
      terrain[i] = .001 * seed.nextInt(8);
    }
    var water = new ShallowWater(SIZE, SIZE, .18, .21, terrain, active, symmetric);
    water.setCell(1, 1, .22, .017, -.009);
    water.setCell(17, 21, .19, .021, .014);
    water.setCell(48, 48, .13, 0., 0.);
    require(water.cell(2, 1).depth() == 0., "neighbor must start dry");
    var digest = MessageDigest.getInstance("SHA-256");
    var bytes = ByteBuffer.allocate(4 * Double.BYTES);
    boolean wetted = false;
    for (int step = 0; step < STEPS; step++) {
      water.impulse(1, 1, .0007, -.0009);
      double dt = water.step(.015);
      water.dissipate(.2, dt);
      bytes.clear();
      put(bytes, dt);
      digest.update(bytes.array(), 0, Double.BYTES);
      sample(water, bytes, digest);
      wetted |= water.cell(2, 1).depth() > DRY;
      require(water.cell(48, 48).depth() == .13, "isolated wet cell passed a wall");
      require(water.cell(49, 48).depth() == 0., "solid received water");
    }
    require(wetted, "dry neighbor never wetted");
    return HexFormat.of().formatHex(digest.digest());
  }

  private static boolean usable(int x, int y, boolean sparse) {
    if (x == 48 && y == 48) {
      return true;
    }
    if (Math.abs(x - 48) <= 1 && Math.abs(y - 48) <= 1) {
      return false;
    }
    if (x == 6 && y > 1 && y < 13) {
      return false;
    }
    return !sparse || (x < 18 && y < 23);
  }

  private static void sample(ShallowWater water, ByteBuffer bytes, MessageDigest digest) {
    for (int y = 0; y < SIZE; y++) {
      for (int x = 0; x < SIZE; x++) {
        ShallowWater.Cell cell = water.cell(x, y);
        bytes.clear();
        put(bytes, cell.elevation());
        put(bytes, cell.depth());
        put(bytes, cell.qx());
        put(bytes, cell.qy());
        digest.update(bytes.array());
      }
    }
  }

  private static void put(ByteBuffer bytes, double value) {
    bytes.putLong(Double.doubleToRawLongBits(value));
  }

  private static void require(boolean valid, String reason) {
    if (!valid) {
      throw new AssertionError(reason);
    }
  }
}
