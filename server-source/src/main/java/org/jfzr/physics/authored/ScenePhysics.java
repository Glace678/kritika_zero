// 【模块职责】定义普通 JVM 可用的原创场景物理契约。
// 【上游入口与下游输出】接收上层已批准的几何与控制，返回纯 Java 快照。
// 【线程模型与不变量】结果不可变；调用与关闭的并发语义由实现维护。
// 【安全修改指南】不在此处加载本机库、游戏资源或接收报文。
package org.jfzr.physics.authored;

import java.util.List;

public interface ScenePhysics extends AutoCloseable {
    int MAX_SHARD_POINTS = 64;
    int MAX_SHARD_FACES = 128;
    double MIN_NORM = 1e-9;

    record Vector(double x, double y, double z) {
        public Vector {
            requireFinite(x, "Vector.x");
            requireFinite(y, "Vector.y");
            requireFinite(z, "Vector.z");
        }
    }

    record Rotation(double w, double x, double y, double z) {
        public Rotation {
            requireFinite(w, "Rotation.w");
            requireFinite(x, "Rotation.x");
            requireFinite(y, "Rotation.y");
            requireFinite(z, "Rotation.z");
            double norm = Math.hypot(Math.hypot(w, x), Math.hypot(y, z));
            if (!Double.isFinite(norm) || norm <= MIN_NORM) {
                throw new IllegalArgumentException("Rotation norm must exceed " + MIN_NORM);
            }
        }
    }

    record Geometry(Vector center, Rotation attitude, Vector half, Vector rigOrigin,
                    Rotation rigAttitude, int seed) {
        public Geometry {
            requirePresent(center, "Geometry.center");
            requirePresent(attitude, "Geometry.attitude");
            requirePresent(half, "Geometry.half");
            requirePresent(rigOrigin, "Geometry.rigOrigin");
            requirePresent(rigAttitude, "Geometry.rigAttitude");
            if (half.x() <= 0 || half.y() <= 0 || half.z() <= 0) {
                throw new IllegalArgumentException("Geometry half-extents must be positive");
            }
        }
    }

    record Joint(int parent, Vector point, double radius, double inverseInertia) {
        public Joint {
            requirePresent(point, "Joint.point");
            if (parent < -1) {
                throw new IllegalArgumentException("Joint parent index must be >= -1");
            }
            requireNonNegativeFinite(radius, "Joint.radius");
            requireNonNegativeFinite(inverseInertia, "Joint.inverseInertia");
        }
    }

    record Control(long tick, Vector from, Vector to, double impulse) {
        public Control {
            requirePresent(from, "Control.from");
            requirePresent(to, "Control.to");
            if (tick < 0) {
                throw new IllegalArgumentException("Control tick must be >= 0");
            }
            double dist = Math.hypot(
                Math.hypot(to.x() - from.x(), to.y() - from.y()), to.z() - from.z());
            if (!Double.isFinite(dist) || dist <= MIN_NORM) {
                throw new IllegalArgumentException("Control sweep direction must be non-zero");
            }
            if (!Double.isFinite(impulse) || impulse <= 0) {
                throw new IllegalArgumentException("Control impulse must be positive and finite");
            }
        }
    }

    enum Kind { MISS, PROP, RIG, UNCERTAIN }

    record Contact(long tick, Kind kind, int joint, int fragments, double fraction,
                   Vector point, Vector impulse, Vector anchor, Vector torque, Vector angularDelta) {
        public Contact {
            requirePresent(kind, "Contact.kind");
            requirePresent(point, "Contact.point");
            requirePresent(impulse, "Contact.impulse");
            requirePresent(anchor, "Contact.anchor");
            requirePresent(torque, "Contact.torque");
            requirePresent(angularDelta, "Contact.angularDelta");
            if (tick < 0) {
                throw new IllegalArgumentException("Contact tick must be >= 0");
            }
            if (fragments < 0) {
                throw new IllegalArgumentException("Contact fragments must be >= 0");
            }
            if (!Double.isFinite(fraction) || fraction < 0.0 || fraction > 1.0) {
                throw new IllegalArgumentException("Contact fraction must be within [0, 1]");
            }
        }
    }

    record Face(int a, int b, int c) {
        public Face {
            if (a < 0 || b < 0 || c < 0 || a == b || b == c || a == c) {
                throw new IllegalArgumentException("Face vertex indices must be non-negative and distinct");
            }
        }
    }

    record Shard(List<Vector> points, List<Face> faces) {
        public Shard {
            points = copyNonNullList(points, "Shard.points");
            faces = copyNonNullList(faces, "Shard.faces");
            if (points.isEmpty() || points.size() > MAX_SHARD_POINTS) {
                throw new IllegalArgumentException("Shard point count out of bounds: " + points.size());
            }
            if (faces.isEmpty() || faces.size() > MAX_SHARD_FACES) {
                throw new IllegalArgumentException("Shard face count out of bounds: " + faces.size());
            }
            int vertexCount = points.size();
            for (Face face : faces) {
                if (face.a() >= vertexCount || face.b() >= vertexCount || face.c() >= vertexCount) {
                    throw new IllegalArgumentException("Shard face vertex index exceeds points size");
                }
            }
        }
    }

    record Outcome(List<Contact> contacts, List<Shard> shards) {
        public Outcome {
            contacts = copyNonNullList(contacts, "Outcome.contacts");
            shards = copyNonNullList(shards, "Outcome.shards");
        }
    }

    private static void requireFinite(double value, String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite");
        }
    }

    private static void requireNonNegativeFinite(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(name + " must be finite and >= 0");
        }
    }

    private static <T> T requirePresent(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        return value;
    }

    private static <T> List<T> copyNonNullList(List<T> items, String name) {
        requirePresent(items, name);
        for (T item : items) {
            requirePresent(item, name + " element");
        }
        return List.copyOf(items);
    }

    Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls);

    @Override
    void close();
}
