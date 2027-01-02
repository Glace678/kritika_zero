// 【模块职责】验证大坐标场景构建、CA 推进、GJK 差值与凸包/胶囊支持映射的防溢出及 NaN 免疫回归。
// 【上游入口与下游输出】独立回归入口，覆盖 PROBE 1a/1b、2a/2b/2d、3b/3c、7a 与 HULL_NAN_POISON。
// 【线程模型与不变量】纯确定性内存断言，无共享状态；所有合法大坐标输入零 IAE、零 NaN 误选、fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Convex、StaticConvexScene、Gjk 或 ConservativeAdvancement 后必须运行本测试。

package org.jfzr.zenith;

import java.util.List;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.ConservativeAdvancement.Interval;
import org.jfzr.physics.geometry.ConservativeAdvancement.Result;
import org.jfzr.physics.geometry.ConservativeAdvancement.State;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

/** Deterministic regressions for extreme-scale overflow and NaN-poisoning guards. */
public final class L038ExtremeScaleOverflowGuardTest {
    private static final Vec3 Z = new Vec3(0, 0, 1);

    private L038ExtremeScaleOverflowGuardTest() {
    }

    public static void main(String[] args) {
        long startNanos = System.nanoTime();
        verifyProbe1aMaxValueBoundsOf();
        verifyProbe1bLargeOriginPlusExtentBoundsOf();
        verifyProbe2aOppositeSignOriginFirstContact();
        verifyProbe2bInitialContactOriginAndVelocityOverflow();
        verifyProbe2dBracketedContactProbeTimeAndLocalDiffOverflow();
        verifyProbe3bHullPlusInfinityTieSelection();
        verifyProbe3cHullZeroTinyAndOrdinaryScale();
        verifyHullNanPoisonImmunity();
        verifyProbe7aCapsuleSupportThicknessOverflow();
        double elapsedMs = (System.nanoTime() - startNanos) / 1e6;
        System.out.printf("L038ExtremeScaleOverflowGuardTest passed in %.3f ms%n", elapsedMs);
    }

    private static void verifyProbe1aMaxValueBoundsOf() {
        Convex maxBox = new Convex.Box(new Vec3(Double.MAX_VALUE, 1, 1));
        StaticConvexScene scene = new StaticConvexScene(List.of(Motion.fixed(maxBox, Vec3.ZERO)));
        Motion mover = new Motion(new Convex.Box(new Vec3(1, 1, 1)),
                new Vec3(10, 0, 0), Vec3.ZERO, Vec3.X, 0, 0);
        StaticConvexScene.Contact contact = scene.firstContact(mover, 1.0, 1e-6, 1e-9, scene.workspace());
        assertTrue(contact.found() && contact.id() == 0,
                "PROBE 1a must fail-closed find collider 0, got " + contact);
        assertTrue(contact.result().state() == State.POTENTIAL_CONTACT,
                "PROBE 1a must return POTENTIAL_CONTACT, got " + contact);
    }

    private static void verifyProbe1bLargeOriginPlusExtentBoundsOf() {
        Convex hugeBox = new Convex.Box(new Vec3(1e308, 1, 1));
        Motion posCollider = Motion.fixed(hugeBox, new Vec3(1e308, 0, 0));
        Motion negCollider = Motion.fixed(hugeBox, new Vec3(-1e308, 0, 0));
        Motion rotatedHuge = new Motion(
                new Convex.Box(new Vec3(1e308, 1e308, 1e308)),
                new Vec3(1e308, -1e308, 0),
                Vec3.ZERO,
                Z,
                Math.PI / 4.0,
                0);
        StaticConvexScene scene = new StaticConvexScene(List.of(posCollider, negCollider, rotatedHuge));
        Motion mover = new Motion(new Convex.Box(new Vec3(1, 1, 1)),
                new Vec3(1e308, 0, 0), new Vec3(-1.0, 0, 0), Vec3.X, 0, 0);
        StaticConvexScene.Contact contact = scene.firstContact(mover, 1.0, 1e-6, 1e-9, scene.workspace());
        assertTrue(contact.found() && contact.result().state() == State.POTENTIAL_CONTACT,
                "PROBE 1b must build scene without IAE and fail-closed on query, got " + contact);
    }

    private static void verifyProbe2aOppositeSignOriginFirstContact() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion first = new Motion(unitBox, new Vec3(1e308, 0, 0), new Vec3(-10, 0, 0), Z, 0, 0);
        Motion second = Motion.fixed(unitBox, new Vec3(-1e308, 0, 0));
        Result result = ConservativeAdvancement.firstContact(first, second, 1.0, 1e-6, 1e-9);
        assertTrue(result.state() == State.POTENTIAL_CONTACT,
                "PROBE 2a expected POTENTIAL_CONTACT, got " + result);
        assertTrue(result.time() == 0.0,
                "PROBE 2a expected safe stopping time 0.0, got " + result);
    }

    private static void verifyProbe2bInitialContactOriginAndVelocityOverflow() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        // Opposite-sign 1e308 velocities trigger initialContact(), while opposite-sign 1e308 origins overflow centerGap.
        Motion first = new Motion(unitBox, new Vec3(1e308, 0, 0), new Vec3(1e308, 0, 0), Z, 0, 0);
        Motion second = new Motion(unitBox, new Vec3(-1e308, 0, 0), new Vec3(-1e308, 0, 0), Z, 0, 0);
        Result result = ConservativeAdvancement.firstContact(first, second, 1.0, 1e-6, 1e-9);
        assertTrue(result.state() == State.POTENTIAL_CONTACT,
                "PROBE 2b expected POTENTIAL_CONTACT, got " + result);
        assertTrue(result.time() == 0.0,
                "PROBE 2b expected safe stopping time 0.0, got " + result);
    }

    private static void verifyProbe2dBracketedContactProbeTimeAndLocalDiffOverflow() {
        Convex largeBox = new Convex.Box(new Vec3(10, 10, 10));
        // Spinning triggers POTENTIAL_CONTACT at t=0; probeTime=5.0 overflows velocity*probeTime = 5e308.
        Motion fastMover = new Motion(largeBox, new Vec3(100, 0, 0), new Vec3(1e308, 0, 0), Z, 0, 1e308);
        Motion fixed = Motion.fixed(largeBox, Vec3.ZERO);
        Interval interval = ConservativeAdvancement.bracketedContact(
                fastMover, fixed, 10.0, 1e-6, 1e-9, 5.0);
        assertTrue(interval.advance().state() == State.POTENTIAL_CONTACT,
                "PROBE 2d expected POTENTIAL_CONTACT, got " + interval);
        assertTrue(!interval.hasWitness() && interval.confirmedBy() == Double.POSITIVE_INFINITY,
                "PROBE 2d expected no witness (+Infinity) on probe overflow, got " + interval);

        // Local support difference overflow: Box(1e308) - Box(-1e308) = +Inf.
        Convex hugeBox = new Convex.Box(new Vec3(1e308, 1, 1));
        Result localOverflow = ConservativeAdvancement.firstContact(
                Motion.fixed(hugeBox, Vec3.ZERO),
                Motion.fixed(hugeBox, Vec3.ZERO),
                1.0, 1e-6, 1e-9);
        assertTrue(localOverflow.state() == State.POTENTIAL_CONTACT && localOverflow.time() == 0.0,
                "PROBE 2d local support difference overflow must fail-closed, got " + localOverflow);
    }

    private static void verifyProbe3bHullPlusInfinityTieSelection() {
        Vec3 nearer = new Vec3(1e308, 0, 0);
        Vec3 farther = new Vec3(1.5e308, 0, 0);
        Convex.Hull hull = new Convex.Hull(List.of(nearer, farther));

        Vec3 chosenModerateDir = hull.support(new Vec3(10, 0, 0));
        assertTrue(chosenModerateDir.equals(farther),
                "PROBE 3b must select farther vertex despite +Inf dot tie, got " + chosenModerateDir);

        Vec3 chosenHugeDir = hull.support(new Vec3(1e308, 0, 0));
        assertTrue(chosenHugeDir.equals(farther),
                "PROBE 3b huge direction must select farther vertex, got " + chosenHugeDir);

        Convex.Hull normalHull = new Convex.Hull(List.of(new Vec3(1, 0, 0), new Vec3(2, 0, 0)));
        assertTrue(normalHull.support(new Vec3(1e308, 0, 0)).equals(new Vec3(2, 0, 0)),
                "PROBE 3b normal hull with huge direction must select (2,0,0)");
    }

    private static void verifyProbe3cHullZeroTinyAndOrdinaryScale() {
        Vec3 first = new Vec3(1, 2, 3);
        Vec3 second = new Vec3(4, 5, 6);
        Convex.Hull ordinary = new Convex.Hull(List.of(first, second));
        assertTrue(ordinary.support(Vec3.ZERO).equals(first),
                "PROBE 3c zero direction must return first vertex");
        assertTrue(ordinary.support(new Vec3(1, 1, 1)).equals(second),
                "PROBE 3c ordinary direction must select farthest vertex");

        Vec3 tinyNear = new Vec3(1e-200, 0, 0);
        Vec3 tinyFar = new Vec3(2e-200, 0, 0);
        Convex.Hull tinyHull = new Convex.Hull(List.of(tinyNear, tinyFar));
        assertTrue(tinyHull.support(new Vec3(1e-200, 0, 0)).equals(tinyFar),
                "PROBE 3c tiny hull & tiny direction must not underflow to wrong vertex");

        Vec3 subNear = new Vec3(Double.MIN_VALUE, 0, 0);
        Vec3 subFar = new Vec3(Double.MIN_VALUE * 4, 0, 0);
        Convex.Hull subHull = new Convex.Hull(List.of(subNear, subFar));
        assertTrue(subHull.support(new Vec3(Double.MIN_VALUE, 0, 0)).equals(subFar),
                "PROBE 3c subnormal hull & direction must select farther vertex");
    }

    private static void verifyHullNanPoisonImmunity() {
        Vec3 poisonFirst = new Vec3(1e308, -1e308, 0);
        Vec3 trueFarthest = new Vec3(1e308, 1e308, 0);
        Convex.Hull hull = new Convex.Hull(List.of(poisonFirst, trueFarthest));

        Vec3 chosen1 = hull.support(new Vec3(1e10, 1e10, 0));
        assertTrue(chosen1.equals(trueFarthest),
                "HULL_NAN_POISON (1e10,1e10,0) must not lock poison vertex, got " + chosen1);

        Vec3 chosen2 = hull.support(new Vec3(10, 10, 0));
        assertTrue(chosen2.equals(trueFarthest),
                "HULL_NAN_POISON (10,10,0) must not lock poison vertex, got " + chosen2);

        Vec3 poison3d = new Vec3(1.5e308, -1.5e308, 1.5e308);
        Vec3 far3d = new Vec3(1.5e308, 1.5e308, 1.5e308);
        Convex.Hull hull3d = new Convex.Hull(List.of(poison3d, far3d));
        assertTrue(hull3d.support(new Vec3(1e5, 1e5, 1e5)).equals(far3d),
                "HULL_NAN_POISON 3D must select true farthest vertex");
    }

    private static void verifyProbe7aCapsuleSupportThicknessOverflow() {
        Convex.Capsule posCapsule = new Convex.Capsule(
                new Vec3(1e308, 0, 0), new Vec3(1e308, 0, 0), 1e308);
        Vec3 posSupport = posCapsule.support(Vec3.X);
        assertTrue(posSupport.x() == Double.MAX_VALUE && posSupport.y() == 0.0 && posSupport.z() == 0.0,
                "PROBE 7a positive thickness overflow must clamp to +Double.MAX_VALUE, got " + posSupport);

        Convex.Capsule negCapsule = new Convex.Capsule(
                new Vec3(-1e308, 0, 0), new Vec3(-1e308, 0, 0), 1e308);
        Vec3 negSupport = negCapsule.support(new Vec3(-1, 0, 0));
        assertTrue(negSupport.x() == -Double.MAX_VALUE && negSupport.y() == 0.0 && negSupport.z() == 0.0,
                "PROBE 7a negative thickness overflow must clamp to -Double.MAX_VALUE, got " + negSupport);

        Convex.Capsule diagCapsule = new Convex.Capsule(
                new Vec3(1.5e308, -1.5e308, 1.5e308),
                new Vec3(1.5e308, -1.5e308, 1.5e308),
                1.5e308);
        Vec3 diagSupport = diagCapsule.support(new Vec3(1, -1, 1));
        assertTrue(diagSupport.x() == Double.MAX_VALUE
                        && diagSupport.y() == -Double.MAX_VALUE
                        && diagSupport.z() == Double.MAX_VALUE,
                "PROBE 7a diagonal overflow must clamp each axis conservatively, got " + diagSupport);

        Convex.Capsule normalCapsule = new Convex.Capsule(Vec3.ZERO, new Vec3(2, 0, 0), 0.5);
        Vec3 normalSupport = normalCapsule.support(Vec3.X);
        assertTrue(normalSupport.equals(new Vec3(2.5, 0, 0)),
                "PROBE 7a ordinary capsule support must remain exact, got " + normalSupport);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
