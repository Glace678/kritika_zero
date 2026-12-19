// 【模块职责】定义普通 JVM 可用的原创场景物理契约。
// 【上游入口与下游输出】接收上层已批准的几何与控制，返回纯 Java 快照。
// 【线程模型与不变量】结果不可变；调用与关闭的并发语义由实现维护。
// 【安全修改指南】不在此处加载本机库、游戏资源或接收报文。
package org.jfzr.physics.authored;

import java.util.List;

public interface ScenePhysics extends AutoCloseable {
    record Vector(double x, double y, double z) {}
    record Rotation(double w, double x, double y, double z) {}
    record Geometry(Vector center, Rotation attitude, Vector half, Vector rigOrigin,
                    Rotation rigAttitude, int seed) {}
    record Joint(int parent, Vector point, double radius, double inverseInertia) {}
    record Control(long tick, Vector from, Vector to, double impulse) {}
    enum Kind { MISS, PROP, RIG, UNCERTAIN }
    record Contact(long tick, Kind kind, int joint, int fragments, double fraction,
                   Vector point, Vector impulse, Vector anchor, Vector torque, Vector angularDelta) {}
    record Face(int a, int b, int c) {}
    record Shard(List<Vector> points, List<Face> faces) {
        public Shard {
            points = List.copyOf(points);
            faces = List.copyOf(faces);
        }
    }
    record Outcome(List<Contact> contacts, List<Shard> shards) {
        public Outcome {
            contacts = List.copyOf(contacts);
            shards = List.copyOf(shards);
        }
    }

    Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls);

    @Override
    void close();
}
