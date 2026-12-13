import java.util.List;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

/** End-to-end static convex scene smoke test using rotated and curved world colliders. */
public final class Phase10GeometrySceneRegression {
    private Phase10GeometrySceneRegression() {
    }

    public static void main(String[] args) {
        Convex sphere = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, 1);
        Convex point = new Convex.Box(Vec3.ZERO);
        Convex box = new Convex.Box(new Vec3(1, 1, .5));
        Motion falsePositive = Motion.fixed(sphere, new Vec3(0, .85, .85));
        Motion rotated = new Motion(box, new Vec3(4, 0, 0), Vec3.ZERO, new Vec3(0, 0, 1), Math.PI / 4, 0);
        Motion later = Motion.fixed(sphere, new Vec3(8, 0, 0));
        StaticConvexScene scene = new StaticConvexScene(List.of(falsePositive, later, rotated));
        Motion ray = new Motion(point, new Vec3(-2, 0, 0), new Vec3(20, 0, 0), Vec3.X, 0, 0);
        StaticConvexScene.Contact contact = scene.firstContact(ray, 1, 1e-10, 1e-13, scene.workspace());
        if (!contact.found() || contact.id() != 2) {
            throw new AssertionError("expected rotated box, not nearest narrow-phase miss: " + contact);
        }
        double expected = (6 - Math.sqrt(2) - 1e-10) / 20;
        if (Math.abs(contact.result().time() - expected) >= 1e-9) {
            throw new AssertionError("wrong rotated box TOI: " + contact);
        }
        if (scene.firstContact(ray, .01, 1e-10, 1e-13, scene.workspace()).found()) {
            throw new AssertionError("short ray must miss");
        }
        System.out.println("Phase10GeometrySceneRegression passed");
    }
}
