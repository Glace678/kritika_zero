import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.WaterNavigation;

/**
 * Independent layered dynamic programming on the test portal graph. It does not use
 * the production priority queue, heuristic, or completed-goal pruning.
 */
public final class Phase10NavigationParetoOracle {
    private Phase10NavigationParetoOracle() {
    }

    public static void main(String[] args) {
        NavigationMesh mesh = Phase10NavigationRegression.waterMesh();
        Point2 start = Phase10NavigationRegression.point(4, 5);
        Point2 goal = Phase10NavigationRegression.point(8, 5);
        for (double drag : List.of(0.0, 0.05, 0.4, 1.0, 4.0)) {
            verify(mesh, start, goal, drag);
        }
        System.out.println("Five independent Bellman-Ford Pareto fronts agree with weighted dual A*");
    }

    private static void verify(NavigationMesh mesh, Point2 start, Point2 goal, double drag) {
        List<WaterNavigation.Route> actual = WaterNavigation.pareto(mesh, start, goal,
            new WaterNavigation.Policy(4, drag, 2, 0), face -> depth(face.centroid()));
        List<Cost> expected = independentFront(mesh, start, goal, drag);
        Phase10NavigationRegression.require(actual.size() == expected.size(), "Different Pareto front sizes");
        for (int i = 0; i < actual.size(); i++) {
            Cost wanted = expected.get(i);
            WaterNavigation.Route observed = actual.get(i);
            Phase10NavigationRegression.require(Math.abs(wanted.time - observed.time()) <= 1e-12,
                "Wrong nondominated path time");
            Phase10NavigationRegression.require(Math.abs(wanted.wet - observed.wettedLength()) <= 1e-12,
                "Wrong nondominated wetted length");
        }
    }

    private static List<Cost> independentFront(NavigationMesh mesh, Point2 start, Point2 goal, double drag) {
        Map<State, List<Transition>> graph = transitions(mesh, start, goal, drag);
        Map<State, List<Cost>> distances = new LinkedHashMap<>();
        for (Triangle face : mesh.locate(start)) {
            distances.put(new State(face, start), List.of(new Cost(0, 0)));
        }
        // Positive/zero cycles cannot improve either objective, so a simple path is sufficient.
        for (int step = 0; step < graph.size(); step++) {
            distances = advance(graph, distances);
        }
        return distances.getOrDefault(State.GOAL, List.of()).stream()
            .sorted(Comparator.comparingDouble(Cost::time)).toList();
    }

    private static Map<State, List<Cost>> advance(Map<State, List<Transition>> graph,
                                                  Map<State, List<Cost>> distances) {
        Map<State, List<Cost>> next = new LinkedHashMap<>();
        distances.forEach((state, costs) -> next.put(state, new ArrayList<>(costs)));
        for (var entry : distances.entrySet()) {
            for (Transition arc : graph.getOrDefault(entry.getKey(), List.of())) {
                List<Cost> bucket = next.computeIfAbsent(arc.target, unused -> new ArrayList<>());
                extend(bucket, arc.cost, entry.getValue());
            }
        }
        return next;
    }

    private static void extend(List<Cost> bucket, Cost increment, List<Cost> previousCosts) {
        for (Cost previous : previousCosts) {
            Cost candidate = new Cost(previous.time + increment.time, previous.wet + increment.wet);
            if (bucket.stream().noneMatch(cost -> dominates(cost, candidate))) {
                bucket.removeIf(cost -> dominates(candidate, cost));
                bucket.add(candidate);
            }
        }
    }

    private static boolean dominates(Cost first, Cost second) {
        return first.time <= second.time && first.wet <= second.wet;
    }

    private static Map<State, List<Transition>> transitions(NavigationMesh mesh, Point2 start,
                                                             Point2 goal, double drag) {
        Map<State, List<Transition>> result = new LinkedHashMap<>();
        for (Triangle face : mesh.triangles()) {
            Set<Point2> local = new LinkedHashSet<>();
            for (Edge edge : face.edges()) {
                if (!mesh.boundaries().contains(edge)) {
                    local.addAll(samples(edge));
                }
            }
            if (face.contains(start)) {
                local.add(start);
            }
            for (Point2 point : local) {
                State state = new State(face, point);
                result.put(state, neighbors(mesh, state, goal, drag));
            }
        }
        return result;
    }

    private static List<Transition> neighbors(NavigationMesh mesh, State from, Point2 goal, double drag) {
        List<Transition> result = new ArrayList<>();
        for (Edge edge : from.face.edges()) {
            List<Triangle> owners = mesh.adjacency().get(edge);
            if (owners.size() == 2) {
                addPortalArcs(from, owners, edge, drag, result);
            }
        }
        if (from.face.contains(goal)) {
            result.add(new Transition(State.GOAL, cost(from, goal, drag)));
        }
        return result;
    }

    private static void addPortalArcs(State from, List<Triangle> owners, Edge edge,
                                      double drag, List<Transition> transitions) {
        Triangle neighbor = owners.getFirst();
        if (neighbor.equals(from.face)) {
            neighbor = owners.getLast();
        }
        for (Point2 sample : samples(edge)) {
            transitions.add(new Transition(new State(neighbor, sample), cost(from, sample, drag)));
        }
    }

    private static List<Point2> samples(Edge edge) {
        Point2 middle = new Point2((edge.first().x() + edge.second().x()) / 2,
            (edge.first().y() + edge.second().y()) / 2);
        return List.of(edge.first(), middle, edge.second());
    }

    private static Cost cost(State from, Point2 to, double drag) {
        double length = Math.hypot(from.point.x() - to.x(), from.point.y() - to.y());
        double cellDepth = depth(from.face.centroid());
        double factor = 1 + drag * cellDepth;
        double wetDistance = 0;
        if (cellDepth > 0) {
            wetDistance = length;
        }
        return new Cost(length / (4 / factor), wetDistance);
    }

    private static double depth(Point2 point) {
        if (point.x() > 4 && point.x() < 8 && point.y() > 3 && point.y() < 7) {
            return 0.5;
        }
        return 0;
    }

    private record State(Triangle face, Point2 point) {
        private static final State GOAL = new State(null, null);
    }

    private record Cost(double time, double wet) {
    }

    private record Transition(State target, Cost cost) {
    }
}
