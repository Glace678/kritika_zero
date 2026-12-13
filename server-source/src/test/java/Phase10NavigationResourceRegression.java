import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.ExactPredicates;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.WaterNavigation;

/** Drives the game resource's existing loader into the new pure in-memory route entry point. */
public final class Phase10NavigationResourceRegression {
    private Phase10NavigationResourceRegression() {
    }

    public static void main(String[] args) throws IOException, SQLException {
        String map = args[0];
        List<Zone> zones = WaterZoneInteractionService.load(Path.of(args[1]));
        TerrainNavigation navigation = TerrainNavigation.fromWaterZones(map, zones, List.of());
        NavigationMesh full = navigation.mesh();
        NavigationMesh allowed = navigation.traversableMesh(1.2);
        auditMesh(full);
        int accepted = 0;
        int blocked = 0;
        int paths = 0;
        for (Zone zone : zones) {
            if (!zone.map().equals(map)) {
                continue;
            }
            if (verifyCenterClassification(allowed, zone)) {
                if (paths < 3) {
                    verifyRadiusRoute(navigation, allowed, zone);
                    paths++;
                }
                accepted++;
            } else {
                blocked++;
            }
        }
        System.out.printf(Locale.ROOT, """
            {"map":"%s","resourceZones":%d,"faces":%d,"wadeableZoneCenters":%d,
             "blockedZoneCenters":%d,"certifiedLocalRadiusRoutes":%d}
            """, map, accepted + blocked, full.triangles().size(), accepted, blocked, paths);
    }

    private static void auditMesh(NavigationMesh mesh) {
        mesh.adjacency().forEach((edge, faces) -> {
            if (mesh.boundaries().contains(edge)) {
                Phase10NavigationRegression.require(faces.size() == 1, "Water grid boundary is non-manifold");
            } else {
                Phase10NavigationRegression.require(faces.size() == 2, "Water grid interior is non-manifold");
            }
            if (!mesh.constraints().contains(edge)) {
                var first = faces.getFirst();
                Point2 opposite = faces.getLast().opposite(edge);
                Phase10NavigationRegression.require(
                    ExactPredicates.incircle(first.first(), first.second(), first.third(), opposite) == 0,
                    "Rectangular tile diagonal must be exactly cocircular");
            }
        });
    }

    private static boolean verifyCenterClassification(NavigationMesh mesh, Zone zone) {
        double maximum = zone.vertices().stream().mapToDouble(Vec::y).max().orElseThrow();
        Point2 center = interior(zone, 0.5, 0.5);
        boolean accepted = !mesh.locate(center).isEmpty();
        if (maximum > zone.limit()) {
            Phase10NavigationRegression.require(!accepted, "Deep/unsafe tile was classified as safe");
        }
        // Overlapping authored layers can conservatively block a tile even if this layer alone permits it.
        return accepted;
    }

    private static void verifyRadiusRoute(TerrainNavigation navigation, NavigationMesh mesh, Zone zone) {
        Vec lower = zone.vertices().getFirst();
        Vec upper = zone.vertices().get(2);
        double radius = 0.0625 * Math.min(upper.x() - lower.x(), upper.z() - lower.z());
        Point2 start = interior(zone, 0.25, 0.35);
        Point2 finish = interior(zone, 0.72, 0.65);
        List<WaterNavigation.Route> routes = navigation.route(start, finish, 4, 1.2, radius);
        Phase10NavigationRegression.require(!routes.isEmpty(), "No safe route in observed wadeable tile");
        for (WaterNavigation.Route route : routes) {
            Phase10NavigationRegression.require(PathSafety.hasClearance(mesh, route.path(), radius),
                "Original-resource route failed independent clearance check");
        }
    }

    private static Point2 interior(Zone zone, double x, double z) {
        Vec lower = zone.vertices().getFirst();
        Vec upper = zone.vertices().get(2);
        return new Point2(lower.x() + x * (upper.x() - lower.x()), lower.z() + z * (upper.z() - lower.z()));
    }
}
