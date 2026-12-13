import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** Line-oriented adapter for independent, seeded oracle cases; not a live server hook. */
public final class Phase10GeometryCases {
    private static final Vec3 Z = new Vec3(0, 0, 1);
    private static final double GJK_TOLERANCE = 4e-13;
    private static final double CLEARANCE = 1e-11;

    private record Pair(Motion first, Motion second, boolean penetration) {
    }

    private Phase10GeometryCases() {
    }

    public static void main(String[] arguments) throws Exception {
        var inputReader = new InputStreamReader(System.in, StandardCharsets.UTF_8);
        var outputWriter = new OutputStreamWriter(System.out, StandardCharsets.UTF_8);
        try (BufferedReader input = new BufferedReader(inputReader);
             BufferedWriter output = new BufferedWriter(outputWriter)) {
            String line;
            while ((line = input.readLine()) != null) {
                String[] columns = line.split(" ");
                int scenario = Integer.parseInt(columns[0]);
                double parameter = Double.parseDouble(columns[1]);
                double variation = Double.parseDouble(columns[2]);
                double extent = Double.parseDouble(columns[3]);
                Pair pair = fixture(scenario, parameter, variation, extent);
                output.write(compute(pair));
                output.newLine();
            }
        }
    }

    private static String compute(Pair pair) {
        Gjk.Support support = Gjk.difference(pair.first, pair.second, 0);
        Gjk.Result distance = Gjk.distance(support, GJK_TOLERANCE);
        ConservativeAdvancement.Interval interval = ConservativeAdvancement.bracketedContact(
                pair.first, pair.second, 1, CLEARANCE, GJK_TOLERANCE, 7e-10);
        ConservativeAdvancement.Result contact = interval.advance();
        String first = distance.state().ordinal() + " " + distance.distance() + " " + distance.lowerBound()
                + " " + contact.state().ordinal() + " " + contact.time() + " " + contact.iterations();
        double witness = -1;
        if (interval.hasWitness()) {
            witness = interval.confirmedBy();
        }
        first += " " + witness;
        if (!pair.penetration) {
            return first + " -1 0 0 0 0 0 0 0";
        }
        Epa.Result epa = Epa.penetration(support, distance, 5e-8);
        int euler = epa.vertexCount() - epa.edgeCount() + epa.faceCount();
        return first + " " + epa.state().ordinal() + " " + epa.lowerDepth()
                + " " + epa.upperDepth() + " " + epa.normal().norm() + " " + euler
                + " " + epa.normal().x() + " " + epa.normal().y() + " " + epa.normal().z();
    }

    private static Pair fixture(int scenario, double parameter, double variation, double extent) {
        return switch (scenario) {
            case 0 -> nearGap(parameter, variation);
            case 1 -> boxesOverlap(parameter, variation);
            case 2 -> coplanar(parameter, variation);
            case 3 -> parallelCapsules(parameter, variation);
            case 4 -> fastBoxes(parameter, variation);
            case 5 -> rotatingAgainstWall(parameter, variation, extent, false);
            case 6 -> boxCapsuleOverlap(parameter, variation);
            case 7 -> sphereGrazing(parameter, variation);
            case 8 -> rotatingAgainstWall(parameter, variation, extent, true);
            case 9 -> capsuleOctahedron(parameter, variation);
            default -> throw new IllegalArgumentException("unknown fixture");
        };
    }

    private static Pair nearGap(double gap, double offset) {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        return new Pair(Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(2 + gap, offset, 0)), false);
    }

    private static Pair boxesOverlap(double depth, double offset) {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Convex hull = boxHull(.5, .8, .7);
        return new Pair(Motion.fixed(box, Vec3.ZERO),
                Motion.fixed(hull, new Vec3(1.5 - depth, offset, .1)), true);
    }

    private static Pair coplanar(double gap, double offset) {
        Convex face = new Convex.Hull(List.of(Vec3.ZERO, new Vec3(-1, -1, 0), new Vec3(1, -1, 0),
                new Vec3(1, 1, 0), new Vec3(-1, 1, 0), new Vec3(1, 1, 0)));
        Convex line = new Convex.Hull(List.of(new Vec3(-.6, 0, 0), new Vec3(.6, 0, 0)));
        return new Pair(Motion.fixed(face, Vec3.ZERO), Motion.fixed(line, new Vec3(offset, 0, gap)), false);
    }

    private static Pair parallelCapsules(double gap, double offset) {
        return new Pair(Motion.fixed(capsule(.75, .375), Vec3.ZERO),
                Motion.fixed(capsule(.5, .525), new Vec3(.9 + gap, offset, 0)), gap < 0);
    }

    private static Pair fastBoxes(double start, double offset) {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Convex hull = boxHull(.5, .8, .7);
        Motion fast = new Motion(box, new Vec3(start, offset, 0), new Vec3(-1000, 0, 0), Z, 0, 0);
        return new Pair(fast, Motion.fixed(hull, Vec3.ZERO), false);
    }

    private static Pair rotatingAgainstWall(double wallMin, double angularSpeed,
                                            double halfLength, boolean rounded) {
        Convex rotor = new Convex.Box(new Vec3(.25, halfLength, .35));
        if (rounded) {
            rotor = capsule(halfLength, .2);
        }
        Convex wall = new Convex.Box(new Vec3(.5, 4, 4));
        Vec3 velocity = Vec3.ZERO;
        if (halfLength > 1.2) {
            velocity = new Vec3(1000, 0, 0);
        }
        Motion first = new Motion(rotor, Vec3.ZERO, velocity, Z, 0, angularSpeed);
        return new Pair(first, Motion.fixed(wall, new Vec3(wallMin + .5, 0, 0)), false);
    }

    private static Pair boxCapsuleOverlap(double depth, double angle) {
        Convex box = new Convex.Box(new Vec3(.8, 1.2, .6));
        Motion first = new Motion(box, Vec3.ZERO, Vec3.ZERO, Z, angle, 0);
        Motion second = Motion.fixed(capsule(.5, .3), new Vec3(0, 0, .9 - depth));
        return new Pair(first, second, true);
    }

    private static Pair sphereGrazing(double start, double offset) {
        Convex sphere = capsule(0, .5);
        Motion fast = new Motion(sphere, new Vec3(-start, offset, 0), new Vec3(1000, 0, 0), Z, 0, 0);
        return new Pair(fast, Motion.fixed(sphere, Vec3.ZERO), false);
    }

    private static Pair capsuleOctahedron(double separation, double angle) {
        Convex hull = new Convex.Hull(List.of(new Vec3(1, 0, 0), new Vec3(-1, 0, 0),
                new Vec3(0, 1, 0), new Vec3(0, -1, 0), new Vec3(0, 0, 1), new Vec3(0, 0, -1)));
        Motion first = new Motion(hull, Vec3.ZERO, Vec3.ZERO, Vec3.X, angle, 0);
        Convex shape = capsule(.5, .2);
        return new Pair(first, Motion.fixed(shape, new Vec3(1.2 + separation, 0, 0)), false);
    }

    private static Convex capsule(double halfSegment, double radius) {
        return new Convex.Capsule(new Vec3(0, -halfSegment, 0), new Vec3(0, halfSegment, 0), radius);
    }

    private static Convex boxHull(double halfX, double halfY, double halfZ) {
        List<Vec3> corners = new ArrayList<>();
        for (int x = 1; x >= -1; x -= 2) {
            for (int y = 1; y >= -1; y -= 2) {
                for (int z = 1; z >= -1; z -= 2) {
                    corners.add(new Vec3(x * halfX, y * halfY, z * halfZ));
                }
            }
        }
        return new Convex.Hull(corners);
    }
}
