import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jfzr.physics.navigation.ExactPredicates;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** Full rectangular authored heightfield build, with exact lattice topology certificates. */
public final class Phase10NavigationWholeTerrainRegression {
    private Phase10NavigationWholeTerrainRegression() {
    }

    public static void main(String[] args) throws IOException {
        Terrain input = read(Path.of(args[0]));
        long started = System.nanoTime();
        TerrainNavigation terrain = TerrainNavigation.fromCells(input.cells);
        long elapsed = System.nanoTime() - started;
        NavigationMesh full = terrain.mesh();
        auditGrid(full, input.width, input.height);
        NavigationMesh retained = terrain.traversableMesh(1.2);
        int expected = (input.cells.size() - input.deepCells) * 2;
        Phase10NavigationRegression.require(retained.triangles().size() == expected, "Wrong deep-mask face count");
        double longVisibleLength = verifyFullExtentProbe(retained, input);
        System.out.printf(Locale.ROOT, """
            {"map":"%s","width":%d,"height":%d,"cells":%d,"triangles":%d,
             "boundaryEdges":%d,"allEdges":%d,"dryCells":%d,"wadeableCells":%d,"blockedDeepCells":%d,
             "navigableMaskedFaces":%d,"fullGridEulerCharacteristic":1,
             "certifiedFullExtentStraightRouteWorldUnits":%.12g,"buildMs":%.6f}
            """, input.name, input.width, input.height, input.cells.size(), full.triangles().size(),
            full.boundaries().size(), full.adjacency().size(), input.dryCells, input.wadeableCells,
            input.deepCells, retained.triangles().size(), longVisibleLength, elapsed / 1e6);
    }

    private static Terrain read(Path source) throws IOException {
        List<String> rows = Files.readAllLines(source);
        String[] fields = rows.getFirst().split("\\s+");
        int width = Integer.parseInt(fields[1]);
        int height = Integer.parseInt(fields[2]);
        Terrain input = new Terrain(fields[0], width, height,
            Double.parseDouble(fields[3]), Double.parseDouble(fields[4]));
        for (int z = 0; z < height; z++) {
            addRow(input, rows.get(z + 1), z);
        }
        return input;
    }

    private static void addRow(Terrain input, String row, int z) {
        String[] depths = row.split("\\s+");
        Phase10NavigationRegression.require(depths.length == input.width, "Unexpected terrain row length");
        for (int x = 0; x < depths.length; x++) {
            double depth = Double.parseDouble(depths[x]);
            Tile tile = new Tile(input.point(x, z), input.point(x + 1, z + 1));
            input.cells.add(new Cell(tile, new Surface(depth, 0.72, 1.2)));
            input.count(depth);
        }
    }

    private static void auditGrid(NavigationMesh mesh, int width, int height) {
        int vertices = (width + 1) * (height + 1);
        int edges = mesh.adjacency().size();
        int faces = mesh.triangles().size();
        Phase10NavigationRegression.require(faces == 2 * width * height, "Wrong number of full-terrain faces");
        Phase10NavigationRegression.require(mesh.boundaries().size() == 2 * (width + height),
            "Wrong number of full-terrain boundary edges");
        Phase10NavigationRegression.require(vertices - edges + faces == 1, "Terrain must have disk topology");
        for (var entry : mesh.adjacency().entrySet()) {
            auditEdge(mesh, entry.getKey(), entry.getValue());
        }
    }

    private static void auditEdge(NavigationMesh mesh, Edge edge, List<Triangle> faces) {
        if (mesh.boundaries().contains(edge)) {
            Phase10NavigationRegression.require(faces.size() == 1, "Boundary must have one face");
        } else {
            Phase10NavigationRegression.require(faces.size() == 2, "Interior edge must have two faces");
        }
        if (!mesh.constraints().contains(edge)) {
            Triangle first = faces.getFirst();
            int sign = ExactPredicates.incircle(
                first.first(), first.second(), first.third(), faces.getLast().opposite(edge));
            Phase10NavigationRegression.require(sign == 0, "Full-terrain free diagonal is not cyclic");
        }
    }

    private static double verifyFullExtentProbe(NavigationMesh mesh, Terrain terrain) {
        for (int z = 0; z < terrain.height; z++) {
            if (terrain.rowWalkable(z)) {
                Point2 start = terrain.point(0.5, z + 0.5);
                Point2 finish = terrain.point(terrain.width - 0.5, z + 0.5);
                double radius = 0.1 * Math.min(terrain.dx, terrain.dz);
                Phase10NavigationRegression.require(PathSafety.hasClearance(mesh, List.of(start, finish), radius),
                    "Full-width row probe failed exact positive-radius check");
                return start.distance(finish);
            }
        }
        // It is legal to have no entirely walkable row; report no full-width path certificate.
        return 0;
    }

    private static final class Terrain {
        private final String name;
        private final int width;
        private final int height;
        private final double dx;
        private final double dz;
        private final List<Cell> cells = new ArrayList<>();
        private int dryCells;
        private int wadeableCells;
        private int deepCells;

        Terrain(String name, int width, int height, double dx, double dz) {
            this.name = name;
            this.width = width;
            this.height = height;
            this.dx = dx;
            this.dz = dz;
        }

        Point2 point(double x, double z) {
            return new Point2(x * dx, z * dz);
        }

        void count(double depth) {
            if (depth == 0) {
                dryCells++;
            } else if (depth <= 1.2) {
                wadeableCells++;
            } else {
                deepCells++;
            }
        }

        boolean rowWalkable(int row) {
            for (int column = 0; column < width; column++) {
                if (cells.get(row * width + column).surface().depth() > 1.2) {
                    return false;
                }
            }
            return true;
        }
    }
}
