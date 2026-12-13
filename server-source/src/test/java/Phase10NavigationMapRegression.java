import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.Funnel;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.ShortestPath;
import org.jfzr.physics.navigation.WaterNavigation;

/**
 * Exercises generic CDT on selected original terrain patches with complete cell
 * constraints. Uses grid index geometry with explicit per-axis world conversion.
 */
public final class Phase10NavigationMapRegression {
    private Phase10NavigationMapRegression() {
    }

    public static void main(String[] arguments) throws IOException {
        Input input = read(Path.of(arguments[0]));
        long started = System.nanoTime();
        NavigationMesh mesh = build(input);
        long buildElapsed = System.nanoTime() - started;
        Phase10NavigationRegression.verifyMesh(mesh);
        Point2 start = world(input, input.startX + 0.5, input.startZ + 0.5);
        Point2 finish = world(input, input.finishX + 0.5, input.finishZ + 0.5);
        NavigationMesh shallow = mesh.keepFaces(face -> input.depth(face.centroid()) <= 1.2);
        List<WaterNavigation.Route> routes = WaterNavigation.pareto(shallow, start, finish,
            new WaterNavigation.Policy(4, 0.72, 1.2, 0), triangle -> input.depth(triangle.centroid()));
        Phase10NavigationRegression.require(!routes.isEmpty(), "Expected connected original-map patch");
        WaterNavigation.Route first = routes.getFirst();
        List<Point2> pulled = Funnel.pull(first.corridor(), start, finish);
        List<Point2> shortest = ShortestPath.find(shallow, start, finish);
        validatePaths(shallow, routes, pulled, shortest);
        try (PrintWriter output = new PrintWriter(arguments[1])) {
            emit(output, input, mesh, routes, pulled, shortest, buildElapsed);
        }
    }

    private static void validatePaths(NavigationMesh mesh,
                             List<WaterNavigation.Route> routes,
                                      List<Point2> pulled, List<Point2> shortest) {
        for (WaterNavigation.Route route : routes) {
            Phase10NavigationRegression.require(PathSafety.hasClearance(mesh, route.path(), 0),
                "Real-patch Pareto path left walkable geometry");
        }
        Phase10NavigationRegression.require(PathSafety.hasClearance(mesh, pulled, 0),
            "Real-patch funnel path left walkable geometry");
        Phase10NavigationRegression.require(!shortest.isEmpty() && PathSafety.hasClearance(mesh, shortest, 0),
            "Real-patch homogeneous path left walkable geometry");
        Phase10NavigationRegression.require(Phase10NavigationRegression.length(shortest)
            <= Phase10NavigationRegression.length(pulled) + 1e-10, "Global point path longer than funnel");
    }

    private static Input read(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path);
        String[] header = lines.getFirst().split("\\s+");
        int width = Integer.parseInt(header[1]);
        int height = Integer.parseInt(header[2]);
        double tileX = Double.parseDouble(header[3]);
        double tileZ = Double.parseDouble(header[4]);
        int startX = Integer.parseInt(header[5]);
        int startZ = Integer.parseInt(header[6]);
        int finishX = Integer.parseInt(header[7]);
        int finishZ = Integer.parseInt(header[8]);
        double[][] depths = new double[height][width];
        for (int z = 0; z < height; z++) {
            String[] row = lines.get(z + 1).split("\\s+");
            for (int x = 0; x < width; x++) {
                depths[z][x] = Double.parseDouble(row[x]);
            }
        }
        return new Input(header[0], width, height, tileX, tileZ, startX, startZ, finishX, finishZ, depths);
    }

    private static NavigationMesh build(Input input) {
        List<Edge> constraints = new ArrayList<>();
        for (int x = 1; x < input.width; x++) {
            constraints.add(new Edge(world(input, x, 0), world(input, x, input.height)));
        }
        for (int z = 1; z < input.height; z++) {
            addHorizontalSegments(input, constraints, z);
        }
        List<Point2> edgeRing = List.of(world(input, 0, 0), world(input, input.width, 0),
            world(input, input.width, input.height), world(input, 0, input.height));
        return ConstrainedDelaunay.build(edgeRing, List.of(), constraints);
    }

    private static void addHorizontalSegments(Input input, List<Edge> constraints, int z) {
        for (int x = 0; x < input.width; x++) {
            constraints.add(new Edge(world(input, x, z), world(input, x + 1, z)));
        }
    }

    private static Point2 world(Input input, double x, double z) {
        return new Point2(x * input.tileX, z * input.tileZ);
    }

    private static void emit(PrintWriter output, Input input, NavigationMesh mesh,
                             List<WaterNavigation.Route> routes,
                              List<Point2> pulled, List<Point2> shortest, long elapsed) {
        output.printf(Locale.ROOT, "map %s %d %d %d %.6f%n", input.name, input.width, input.height,
            mesh.triangles().size(), elapsed / 1e6);
        for (Triangle face : mesh.triangles()) {
            output.printf(Locale.ROOT, "face %.17g %s %s %s%n",
                input.depth(face.centroid()), coordinate(face.first()), coordinate(face.second()),
                coordinate(face.third()));
        }
        for (WaterNavigation.Route route : routes) {
            output.printf(Locale.ROOT, "route %.17g %.17g", route.time(), route.wettedLength());
            emitPoints(output, route.path());
        }
        output.print("funnel");
        emitPoints(output, pulled);
        output.print("homogeneous");
        emitPoints(output, shortest);
    }

    private static void emitPoints(PrintWriter output, List<Point2> path) {
        for (Point2 point : path) {
            output.print(" " + coordinate(point));
        }
        output.println();
    }

    private static String coordinate(Point2 point) {
        return point.x() + " " + point.y();
    }

    private record Input(String name, int width, int height, double tileX, double tileZ, int startX, int startZ,
                         int finishX, int finishZ, double[][] depths) {
        double depth(Point2 world) {
            return depths[(int) (world.y() / tileZ)][(int) (world.x() / tileX)];
        }
    }
}
