import java.util.List;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

/**
 * Targeted regression for extreme-scale support mapping, finite scene bounds clamping,
 * and fail-closed conservative advancement / GJK overflow guards.
 */
public final class Phase10GeometryExtremeSupportCaRegression {
    private Phase10GeometryExtremeSupportCaRegression() {
    }

    public static void main(String[] args) {
        checkHullExtremeSupport();
        checkRotatedHullSceneBroadphaseAndContact();
        checkLargeSpanCapsuleSupportAndScene();
        checkMaxValueStaticSceneBounds();
        checkOppositeExtremeConservativeAdvancementAndGjk();
        checkInvalidArgumentGuardsAndRegularScale();
        System.out.println("Phase10GeometryExtremeSupportCaRegression passed");
    }

    private static void checkHullExtremeSupport() {
        Vec3 v0 = new Vec3(1.6e308, 1.6e308, 1.6e308);
        Vec3 v1 = new Vec3(1e308, 1e308, -1e308);
        Convex.Hull hull = new Convex.Hull(List.of(v0, v1));

        Vec3 unitDir = new Vec3(0.6, 0.6, -Math.sqrt(0.28));
        assertTrue(hull.support(unitDir).equals(v1),
                "expected v1 for unit direction at 1e308 scale, got " + hull.support(unitDir));

        Vec3 hugeDir = new Vec3(0.6e200, 0.6e200, -Math.sqrt(0.28) * 1e200);
        assertTrue(hull.support(hugeDir).equals(v1),
                "expected v1 for 1e200 direction, got " + hull.support(hugeDir));

        Vec3 tinyDir = new Vec3(0.6e-200, 0.6e-200, -Math.sqrt(0.28) * 1e-200);
        assertTrue(hull.support(tinyDir).equals(v1),
                "expected v1 for 1e-200 direction, got " + hull.support(tinyDir));

        assertTrue(hull.support(Vec3.ZERO).equals(v0),
                "expected first vertex for zero direction, got " + hull.support(Vec3.ZERO));
    }

    private static void checkRotatedHullSceneBroadphaseAndContact() {
        Vec3 v0 = new Vec3(1.6e308, 1.6e308, 1.6e308);
        Vec3 v1 = new Vec3(1e308, 1e308, -1e308);
        Convex.Hull hull = new Convex.Hull(List.of(v0, v1));
        Motion staticHull = new Motion(hull, Vec3.ZERO, Vec3.ZERO,
                new Vec3(0, 1, 1), -Math.PI / 4, 0);

        Vec3 worldMaxX = staticHull.support(Vec3.X, 0);
        double expectedMaxX = (Math.sqrt(0.5) + 1.0) * 1e308;
        assertTrue(Math.abs(worldMaxX.x() - expectedMaxX) <= 1e295,
                "expected rotated hull max.x ~" + expectedMaxX + ", got " + worldMaxX);

        StaticConvexScene scene = new StaticConvexScene(List.of(staticHull));
        Motion overlappingMover = Motion.fixed(new Convex.Box(new Vec3(1, 1, 1)), worldMaxX);
        StaticConvexScene.Contact contact = scene.firstContact(
                overlappingMover, 1.0, 1e-3, 1e-6, scene.workspace());
        assertTrue(contact.found() && contact.id() == 0,
                "expected rotated extreme hull contact (found=true, id=0), got " + contact);
    }

    private static void checkLargeSpanCapsuleSupportAndScene() {
        Vec3 start = new Vec3(-1e308, 0, 0);
        Vec3 end = new Vec3(1e308, 0, 0);
        Convex.Capsule capsule = new Convex.Capsule(start, end, 1.0);

        assertTrue(capsule.support(Vec3.X).equals(end),
                "expected capsule support(+X) == (1e308,0,0), got " + capsule.support(Vec3.X));
        assertTrue(capsule.support(Vec3.X.times(-1)).equals(start),
                "expected capsule support(-X) == (-1e308,0,0), got " + capsule.support(Vec3.X.times(-1)));
        assertTrue(capsule.support(Vec3.ZERO).equals(start),
                "expected capsule support(ZERO) == start, got " + capsule.support(Vec3.ZERO));

        StaticConvexScene scene = new StaticConvexScene(List.of(Motion.fixed(capsule, Vec3.ZERO)));
        Motion mover = Motion.fixed(new Convex.Box(new Vec3(1, 1, 1)), end);
        StaticConvexScene.Contact contact = scene.firstContact(
                mover, 1.0, 1e-3, 1e-6, scene.workspace());
        assertTrue(contact.found() && contact.id() == 0,
                "expected large-span capsule scene contact, got " + contact);
    }

    private static void checkMaxValueStaticSceneBounds() {
        Convex point = new Convex.Box(Vec3.ZERO);
        Motion maxBody = Motion.fixed(point, new Vec3(Double.MAX_VALUE, 0, 0));
        Motion minBody = Motion.fixed(point, new Vec3(-Double.MAX_VALUE, 0, 0));
        StaticConvexScene scene = new StaticConvexScene(List.of(maxBody, minBody));

        Motion probe = Motion.fixed(point, new Vec3(Double.MAX_VALUE, 0, 0));
        StaticConvexScene.Contact contact = scene.firstContact(
                probe, 1.0, 1e-3, 1e-6, scene.workspace());
        assertTrue(contact.found() && contact.id() == 0,
                "expected contact at Double.MAX_VALUE, got " + contact);

        // Static body whose origin + offset genuinely overflows Double.MAX_VALUE falls back safely.
        Convex.Box hugeBox = new Convex.Box(new Vec3(1e308, 1, 1));
        Motion overflowBody = Motion.fixed(hugeBox, new Vec3(Double.MAX_VALUE, 0, 0));
        StaticConvexScene overflowScene = new StaticConvexScene(List.of(overflowBody));
        StaticConvexScene.Contact overflowContact = overflowScene.firstContact(
                probe, 1.0, 1e-3, 1e-6, overflowScene.workspace());
        assertTrue(overflowContact.found() && overflowContact.id() == 0,
                "expected conservative contact for overflowing static body, got " + overflowContact);
    }

    private static void checkOppositeExtremeConservativeAdvancementAndGjk() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));

        // Case A: velocity difference overflows -> enters initialContact with overflowing origin gap.
        Motion firstA = new Motion(box, new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0), Vec3.X, 0, 0);
        Motion secondA = new Motion(box, new Vec3(1e308, 0, 0), new Vec3(-1e308, 0, 0), Vec3.X, 0, 0);
        ConservativeAdvancement.Result resA = ConservativeAdvancement.firstContact(
                firstA, secondA, 1.0, 1e-3, 1e-6);
        assertTrue(resA.state() == ConservativeAdvancement.State.POTENTIAL_CONTACT
                        && resA.time() == 0.0
                        && resA.distance() == Double.POSITIVE_INFINITY,
                "Case A firstContact mismatch: " + resA);
        ConservativeAdvancement.Interval bracketA = ConservativeAdvancement.bracketedContact(
                firstA, secondA, 1.0, 1e-3, 1e-6, 1e-2);
        assertTrue(bracketA.advance().state() == ConservativeAdvancement.State.POTENTIAL_CONTACT
                        && !bracketA.hasWitness(),
                "Case A bracketedContact mismatch: " + bracketA);

        // Case B: finite velocity diff, overflowing origin gap -> enters Gjk.difference in firstContact.
        Motion firstB = Motion.fixed(box, new Vec3(-1e308, 0, 0));
        Motion secondB = Motion.fixed(box, new Vec3(1e308, 0, 0));
        ConservativeAdvancement.Result resB = ConservativeAdvancement.firstContact(
                firstB, secondB, 1.0, 1e-3, 1e-6);
        assertTrue(resB.state() == ConservativeAdvancement.State.POTENTIAL_CONTACT
                        && resB.time() == 0.0
                        && resB.distance() == Double.POSITIVE_INFINITY,
                "Case B firstContact mismatch: " + resB);
        ConservativeAdvancement.Interval bracketB = ConservativeAdvancement.bracketedContact(
                firstB, secondB, 1.0, 1e-3, 1e-6, 1e-2);
        assertTrue(bracketB.advance().state() == ConservativeAdvancement.State.POTENTIAL_CONTACT
                        && !bracketB.hasWitness(),
                "Case B bracketedContact mismatch: " + bracketB);

        // Direct Gjk.distance(Gjk.difference(...)) returns UNRESOLVED cleanly.
        Gjk.Support diffB = Gjk.difference(firstB, secondB, 0.0);
        Gjk.Result gjkB = Gjk.distance(diffB, 1e-6);
        assertTrue(gjkB.state() == Gjk.State.UNRESOLVED
                        && gjkB.distance() == Double.POSITIVE_INFINITY,
                "expected UNRESOLVED from Gjk.distance on overflowing difference, got " + gjkB);

        // Directly calling sample() on the overflow sentinel still enforces Vec3 finite invariant.
        assertThrowsIllegalArgument(() -> diffB.sample(Vec3.X), "overflow Support.sample");
    }

    private static void checkInvalidArgumentGuardsAndRegularScale() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Motion a = Motion.fixed(box, Vec3.ZERO);
        Motion b = Motion.fixed(box, new Vec3(5, 0, 0));

        assertThrowsIllegalArgument(
                () -> ConservativeAdvancement.firstContact(a, b, -1.0, 1e-3, 1e-6),
                "negative duration");
        assertThrowsIllegalArgument(
                () -> ConservativeAdvancement.firstContact(a, b, 1.0, 1e-6, 1e-6),
                "clearance <= distanceTolerance");
        assertThrowsIllegalArgument(
                () -> Gjk.difference(a, b, Double.NaN),
                "NaN time in Gjk.difference");
        assertThrowsIllegalArgument(
                () -> Gjk.distance(Gjk.difference(
                        Motion.fixed(box, new Vec3(-1e308, 0, 0)),
                        Motion.fixed(box, new Vec3(1e308, 0, 0)), 0.0), Double.NaN),
                "NaN tolerance in Gjk.distance");

        // Regular-scale sanity check for Hull and Capsule.
        Convex.Hull regularHull = new Convex.Hull(List.of(
                new Vec3(-1, -1, -1), new Vec3(2, 1, 0), new Vec3(0, 3, -2)));
        assertTrue(regularHull.support(new Vec3(1, 0.5, 0)).equals(new Vec3(2, 1, 0)),
                "regular hull support mismatch");
        Convex.Capsule regularCapsule = new Convex.Capsule(
                new Vec3(-2, 0, 0), new Vec3(3, 0, 0), 0.5);
        assertTrue(regularCapsule.support(Vec3.X).equals(new Vec3(3.5, 0, 0)),
                "regular capsule support(+X) mismatch");
        assertTrue(regularCapsule.support(Vec3.X.times(-1)).equals(new Vec3(-2.5, 0, 0)),
                "regular capsule support(-X) mismatch");
    }

    private static void assertThrowsIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected IllegalArgumentException for " + label);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
