import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;

/** Actual legacy authority entry point versus indexed adapter, with strict record equality. */
public final class Phase10GeometryLegacyRegression {
    private Phase10GeometryLegacyRegression() {
    }

    public static void main(String[] args) {
        checkBoundaries();
        Random random = new Random(77910);
        for (int scene = 0; scene < 20; scene++) {
            List<Box> boxes = boxes(random);
            LegacySweptScene index = new LegacySweptScene(boxes);
            SahBvh.Workspace workspace = index.workspace();
            for (int query = 0; query < 500; query++) {
                Vec point = position(random, 6);
                Vec move = position(random, 4);
                if (query % 4 == 0) {
                    move = new Vec(move.x(), -1e-13, 1e-15);
                }
                check(boxes, index, workspace, point, move, new Vec(.2, .35, .2));
            }
        }
        System.out.println("Phase10GeometryLegacyRegression passed (10,000 seeded + 13 boundary queries)");
    }

    private static List<Box> boxes(Random random) {
        List<Box> boxes = new ArrayList<>();
        for (int obstacle = 0; obstacle < 120; obstacle++) {
            Vec min = position(random, 8);
            Vec max = min.add(new Vec(random.nextDouble() * 2, random.nextDouble() * 2, random.nextDouble() * 2));
            boxes.add(new Box(random.nextInt(50) - 10, min, max));
        }
        return boxes;
    }

    private static Vec position(Random random, double radius) {
        return new Vec(random.nextDouble(-radius, radius), random.nextDouble(-radius, radius),
                random.nextDouble(-radius, radius));
    }

    private static void checkBoundaries() {
        List<Box> boxes = List.of(
                new Box(7, new Vec(0, 0, 0), new Vec(1, 2, 2)),
                new Box(7, new Vec(0, 0, 0), new Vec(2, 1, 2)),
                new Box(6, new Vec(1, 1, 1), new Vec(2, 2, 2)),
                new Box(3, new Vec(1, 1, 1), new Vec(2, 2, 2)));
        LegacySweptScene index = new LegacySweptScene(boxes);
        SahBvh.Workspace workspace = index.workspace();
        check(boxes, index, workspace, new Vec(1.5, 1.5, 1.5), new Vec(1, 1, 0), Vec.ZERO);
        check(boxes, index, workspace, Vec.ZERO, new Vec(-1, -1, 0), Vec.ZERO);
        check(boxes, index, workspace, Vec.ZERO, new Vec(-1, 0, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(-1, -1, 0), new Vec(1, 1, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(-1, 0, 0), new Vec(1, 0, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(-1e-13, 0, 0), new Vec(1e-13, -0.0, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(-1e-12, 0, 0), new Vec(1e-12, 0, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(1.5, .5, .5), new Vec(-1, 1, 0), new Vec(.5, .5, .5));
        check(boxes, index, workspace, new Vec(-1e-13, .5, .5), new Vec(2e-13, 0, 0), Vec.ZERO);
        check(boxes, index, workspace, new Vec(-1e308, .5, .5), new Vec(1.5e308, 0, 0), Vec.ZERO);

        List<Box> extended = List.of(
                new Box(11, new Vec(1, 0, 0), new Vec(1, 2, 2)),
                new Box(12, new Vec(0, 0, 0), new Vec(1e308, 2, 2)));
        LegacySweptScene extIndex = new LegacySweptScene(extended);
        SahBvh.Workspace extWorkspace = extIndex.workspace();
        check(extended, extIndex, extWorkspace, new Vec(1 - 1e-13, 1, 1), new Vec(2e-13, 0, 0), Vec.ZERO);
        check(extended, extIndex, extWorkspace, new Vec(1, 1, 1), new Vec(1, 0, 0), Vec.ZERO);
        check(extended, extIndex, extWorkspace, new Vec(-1e308, 1, 1), new Vec(1.5e308, 0, 0), Vec.ZERO);
    }

    private static void check(List<Box> boxes, LegacySweptScene index, SahBvh.Workspace workspace,
                              Vec origin, Vec move, Vec half) {
        Hit legacy = SweptColliderCCD.first(origin, move, half, boxes);
        Hit accelerated = index.first(origin, move, half, workspace);
        if (!Objects.equals(legacy, accelerated)) {
            throw new AssertionError("legacy mismatch: " + legacy + " / " + accelerated);
        }
    }
}
