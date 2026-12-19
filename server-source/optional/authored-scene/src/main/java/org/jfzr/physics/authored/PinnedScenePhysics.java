// 【模块职责】将稳定原创场景契约转发到已钉住的本机实现。
// 【上游入口与下游输出】一次预检后使用 H95 ABI，转为纯 Java 记录。
// 【线程模型与不变量】共享生命周期受原生包装器保护；记录不携带本机地址。
// 【安全修改指南】只从独立 Java 21 预览源集编译，不进入默认构建。
package org.jfzr.physics.authored;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public final class PinnedScenePhysics implements ScenePhysics {
    private static final int MAX_JOINTS = 24;
    private static final int MAX_CONTROLS = 64;

    private final AuthoredScene nativeScene;

    private PinnedScenePhysics(AuthoredScene nativeScene) {
        this.nativeScene = nativeScene;
    }

    public static ScenePhysics open(Path deploymentDirectory) throws IOException {
        return new PinnedScenePhysics(AuthoredScene.open(deploymentDirectory));
    }

    @Override
    public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        var stableJoints = bounded(joints, MAX_JOINTS);
        var stableControls = bounded(controls, MAX_CONTROLS);
        var g = new AuthoredScene.Geometry(nativeVector(geometry.center()), nativeRotation(geometry.attitude()),
            nativeVector(geometry.half()), nativeVector(geometry.rigOrigin()),
            nativeRotation(geometry.rigAttitude()), geometry.seed());
        var rig = stableJoints.stream().map(PinnedScenePhysics::nativeJoint).toList();
        var steps = stableControls.stream().map(PinnedScenePhysics::nativeControl).toList();
        var raw = nativeScene.evaluate(g, rig, steps);
        return new Outcome(raw.contacts().stream().map(PinnedScenePhysics::contact).toList(),
            raw.shards().stream().map(PinnedScenePhysics::shard).toList());
    }

    @Override
    public void close() {
        nativeScene.close();
    }

    private static <T> List<T> bounded(List<T> list, int maximum) {
        if (list.isEmpty() || list.size() > maximum) {
            throw new IllegalArgumentException("Scene batch size outside ABI");
        }
        return List.copyOf(list);
    }

    private static AuthoredScene.Vector nativeVector(Vector v) {
        return new AuthoredScene.Vector(v.x(), v.y(), v.z());
    }

    private static AuthoredScene.Rotation nativeRotation(Rotation q) {
        return new AuthoredScene.Rotation(q.w(), q.x(), q.y(), q.z());
    }

    private static AuthoredScene.Joint nativeJoint(Joint j) {
        return new AuthoredScene.Joint(j.parent(), nativeVector(j.point()), j.radius(), j.inverseInertia());
    }

    private static AuthoredScene.Control nativeControl(Control c) {
        return new AuthoredScene.Control(c.tick(), nativeVector(c.from()), nativeVector(c.to()), c.impulse());
    }

    private static Vector vector(AuthoredScene.Vector v) {
        return new Vector(v.x(), v.y(), v.z());
    }

    private static Contact contact(AuthoredScene.Contact c) {
        return new Contact(c.tick(), Kind.valueOf(c.kind().name()), c.joint(), c.fragments(), c.fraction(),
            vector(c.point()), vector(c.impulse()), vector(c.anchor()),
            vector(c.torque()), vector(c.angularDelta()));
    }

    private static Shard shard(AuthoredScene.Shard s) {
        return new Shard(s.points().stream().map(PinnedScenePhysics::vector).toList(),
            s.faces().stream().map(f -> new Face(f.a(), f.b(), f.c())).toList());
    }
}
