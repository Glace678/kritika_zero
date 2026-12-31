// 【模块职责】为独立原创道场工具提供类型化想定接口。
// 【上游入口与下游输出】调用显式选择且校验的本机 C ABI，复制返回自有快照。
// 【线程模型与不变量】同线程使用和关闭；每次调用使用独立作用域。
// 【安全修改指南】不从网络或客户端载入库；不接入游戏默认启动。
package org.jfzr.physics.authored;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.LinkOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class AuthoredScene implements AutoCloseable {
    public record Vector(double x, double y, double z) {}
    public record Rotation(double w, double x, double y, double z) {}
    public record Geometry(Vector center, Rotation attitude, Vector half, Vector rigOrigin,
                           Rotation rigAttitude, int seed) {}
    public record Joint(int parent, Vector point, double radius, double inverseInertia) {}
    public record Control(long tick, Vector from, Vector to, double impulse) {}
    public enum Kind { MISS, PROP, RIG, UNCERTAIN }
    public record Contact(long tick, Kind kind, int joint, int fragments, double fraction,
                          Vector point, Vector impulse, Vector anchor, Vector torque, Vector angularDelta) {}
    public record Face(int a, int b, int c) {}
    public record Shard(List<Vector> points, List<Face> faces) {
        public Shard {
            points = List.copyOf(points);
            faces = List.copyOf(faces);
        }
    }
    public record Outcome(List<Contact> contacts, List<Shard> shards) {
        public Outcome {
            contacts = List.copyOf(contacts);
            shards = List.copyOf(shards);
        }
    }

    private static final StructLayout VECTOR = MemoryLayout.structLayout(JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE);
    private static final StructLayout ROTATION = MemoryLayout.structLayout(
        JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE);
    private static final StructLayout GEOMETRY = MemoryLayout.structLayout(
        VECTOR.withName("center"), ROTATION.withName("attitude"), VECTOR.withName("half"),
        VECTOR.withName("rig_origin"), ROTATION.withName("rig_attitude"),
        JAVA_INT.withName("seed"), JAVA_INT.withName("padding"));
    private static final StructLayout JOINT = MemoryLayout.structLayout(
        JAVA_INT.withName("parent"), JAVA_INT.withName("padding"), VECTOR.withName("local_point"),
        JAVA_DOUBLE.withName("radius"), JAVA_DOUBLE.withName("inverse_inertia"));
    private static final StructLayout CONTROL = MemoryLayout.structLayout(
        JAVA_INT.withName("tick"), JAVA_INT.withName("padding"), VECTOR.withName("from"), VECTOR.withName("to"),
        JAVA_DOUBLE.withName("impulse"));
    private static final StructLayout HIT = MemoryLayout.structLayout(
        JAVA_INT.withName("tick"), JAVA_INT.withName("kind"), JAVA_INT.withName("joint"),
        JAVA_INT.withName("shard_count"), JAVA_DOUBLE.withName("fraction"), VECTOR.withName("point"),
        VECTOR.withName("impulse"), VECTOR.withName("anchor"), VECTOR.withName("torque"),
        VECTOR.withName("angular_delta"));
    private static final StructLayout SHARD = MemoryLayout.structLayout(
        JAVA_INT.withName("vertices"), JAVA_INT.withName("triangles"),
        MemoryLayout.sequenceLayout(64, VECTOR).withName("xyz"),
        MemoryLayout.sequenceLayout(384, JAVA_BYTE).withName("faces"));
    private static final int MAX_JOINTS = 24;
    private static final int MAX_CONTROLS = 64;
    private static final int SHARDS = 20;

    private final Arena owner;
    public static final String LIBRARY = "libkpu_authored_scene_v1.so";
    private static final String SHA256 = "f11ac1bcb8e997be6fe546b210cccc800772d32228c3839b3179f20b11451526";
    private final ReentrantReadWriteLock access = new ReentrantReadWriteLock(true);
    private boolean closed;
    private final MethodHandle handle;

    private AuthoredScene(Arena owner, MethodHandle handle) {
        this.owner = owner;
        this.handle = handle;
    }

    // Startup must pass a deployment-owned directory which no other writer can replace.
    // This wrapper rejects symlinks and group/world writable inputs; it is not a mutable-directory loader.
    public static AuthoredScene open(Path deploymentDirectory) throws IOException {
        if (!"Linux".equals(System.getProperty("os.name")) || !"amd64".equals(System.getProperty("os.arch"))) {
            throw new IOException("Authored scene requires the pinned Linux x86-64 build");
        }
        Path directory = deploymentDirectory.toAbsolutePath().normalize();
        if (!directory.equals(directory.toRealPath())
            || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a real deployment directory");
        }
        Path path = directory.resolve(LIBRARY);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            || writableByOthers(directory) || writableByOthers(path) || !digest(path).equals(SHA256)) {
            throw new IOException("Unapproved local native library");
        }
        Arena owner = Arena.ofShared();
        try {
            var address = SymbolLookup.libraryLookup(path, owner).find("kpu_authored_scene_v1").orElseThrow();
            var signature = FunctionDescriptor.of(
                JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
            return new AuthoredScene(owner, Linker.nativeLinker().downcallHandle(address, signature));
        } catch (RuntimeException | Error ex) {
            owner.close();
            throw ex;
        }
    }

    private static boolean writableByOthers(Path path) throws IOException {
        var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        return permissions.contains(PosixFilePermission.GROUP_WRITE)
            || permissions.contains(PosixFilePermission.OTHERS_WRITE);
    }

    private static String digest(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream stream = Files.newInputStream(path);
                 DigestInputStream input = new DigestInputStream(stream, digest)) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Override public void close() {
        var guard = access.writeLock();
        guard.lock();
        try {
            if (!closed) {
                owner.close();
                closed = true;
            }
        } finally {
            guard.unlock();
        }
    }

    public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        Objects.requireNonNull(geometry);
        List<Joint> rig = boundedCopy(joints, MAX_JOINTS);
        List<Control> motion = boundedCopy(controls, MAX_CONTROLS);
        var guard = access.readLock();
        guard.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Native authored scene is closed");
            }
            return evaluateOpen(geometry, rig, motion);
        } finally {
            guard.unlock();
        }
    }

    private Outcome evaluateOpen(Geometry geometry, List<Joint> rig, List<Control> motion) {
        try (Arena call = Arena.ofConfined()) {
            MemorySegment scene = call.allocate(GEOMETRY);
            MemorySegment bones = call.allocate(MemoryLayout.sequenceLayout(rig.size(), JOINT));
            MemorySegment steps = call.allocate(MemoryLayout.sequenceLayout(motion.size(), CONTROL));
            MemorySegment hits = call.allocate(MemoryLayout.sequenceLayout(motion.size(), HIT));
            MemorySegment shards = call.allocate(MemoryLayout.sequenceLayout(SHARDS, SHARD));
            encode(scene, geometry);
            for (int i = 0; i < rig.size(); ++i) {
                encode(at(bones, JOINT, i), rig.get(i), i);
            }
            long previousTick = -1L;
            for (int i = 0; i < motion.size(); ++i) {
                Control step = motion.get(i);
                encode(at(steps, CONTROL, i), step, previousTick);
                previousTick = step.tick();
            }
            callChecked(scene, bones, rig.size(), steps, motion.size(), hits, shards);
            return decode(hits, motion.size(), shards);
        }
    }

    private void callChecked(MemorySegment scene, MemorySegment bones, int rigCount,
                             MemorySegment steps, int stepCount, MemorySegment hits, MemorySegment shards) {
        hits.fill((byte) 0x43);
        shards.fill((byte) 0x58);
        int status = call(scene, bones, rigCount, steps, stepCount, hits, shards);
        if (status == 0) {
            return;
        }
        assertUntouched(hits, (byte) 0x43);
        assertUntouched(shards, (byte) 0x58);
        if (status == -1) {
            throw new IllegalArgumentException("Native scene rejected geometry, rig or controls");
        }
        throw new IllegalStateException("Native scene failed: " + status);
    }

    private int call(MemorySegment scene, MemorySegment bones, int rigCount,
                     MemorySegment steps, int stepCount, MemorySegment hits, MemorySegment shards) {
        try {
            return (int) handle.invokeExact(scene, bones, rigCount, steps, stepCount, hits, shards);
        } catch (RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void assertUntouched(MemorySegment segment, byte sentinel) {
        for (long i = 0; i < segment.byteSize(); ++i) {
            if (segment.get(JAVA_BYTE, i) != sentinel) {
                throw new IllegalStateException("Failed native call changed its output buffers");
            }
        }
    }

    private static <T> List<T> boundedCopy(List<T> values, int capacity) {
        if (values.isEmpty() || values.size() > capacity) {
            throw new IllegalArgumentException("Unsupported scene batch size");
        }
        return List.copyOf(values);
    }

    private static MemorySegment at(MemorySegment s, StructLayout layout, int row) {
        return s.asSlice(row * layout.byteSize(), layout.byteSize());
    }

    private static MemorySegment field(MemorySegment s, StructLayout layout, String name) {
        return s.asSlice(offset(layout, name));
    }

    private static long offset(StructLayout layout, String name) {
        return layout.byteOffset(MemoryLayout.PathElement.groupElement(name));
    }

    private static void set(MemorySegment s, Vector v) {
        s.set(JAVA_DOUBLE, 0, v.x());
        s.set(JAVA_DOUBLE, 8, v.y());
        s.set(JAVA_DOUBLE, 16, v.z());
    }

    private static Vector vector(MemorySegment s) {
        return new Vector(s.get(JAVA_DOUBLE, 0), s.get(JAVA_DOUBLE, 8), s.get(JAVA_DOUBLE, 16));
    }

    private static void set(MemorySegment s, Rotation q) {
        s.set(JAVA_DOUBLE, 0, q.w());
        s.set(JAVA_DOUBLE, 8, q.x());
        s.set(JAVA_DOUBLE, 16, q.y());
        s.set(JAVA_DOUBLE, 24, q.z());
    }

    private static void encode(MemorySegment s, Geometry g) {
        requireFiniteVector(g.center(), "Geometry.center");
        requireValidRotation(g.attitude(), "Geometry.attitude");
        requirePositiveVector(g.half(), "Geometry.half");
        requireFiniteVector(g.rigOrigin(), "Geometry.rigOrigin");
        requireValidRotation(g.rigAttitude(), "Geometry.rigAttitude");
        set(field(s, GEOMETRY, "center"), g.center());
        set(field(s, GEOMETRY, "attitude"), g.attitude());
        set(field(s, GEOMETRY, "half"), g.half());
        set(field(s, GEOMETRY, "rig_origin"), g.rigOrigin());
        set(field(s, GEOMETRY, "rig_attitude"), g.rigAttitude());
        s.set(JAVA_INT, offset(GEOMETRY, "seed"), g.seed());
    }

    private static void encode(MemorySegment s, Joint j, int index) {
        if (j.parent() < -1 || j.parent() >= index) {
            throw new IllegalArgumentException("Joint parent index out of range: " + j.parent());
        }
        requireFiniteVector(j.point(), "Joint.point");
        if (!Double.isFinite(j.radius()) || j.radius() < 0.0
            || !Double.isFinite(j.inverseInertia()) || j.inverseInertia() < 0.0) {
            throw new IllegalArgumentException("Joint radius and inverseInertia must be finite and >= 0");
        }
        s.set(JAVA_INT, offset(JOINT, "parent"), j.parent());
        set(field(s, JOINT, "local_point"), j.point());
        s.set(JAVA_DOUBLE, offset(JOINT, "radius"), j.radius());
        s.set(JAVA_DOUBLE, offset(JOINT, "inverse_inertia"), j.inverseInertia());
    }

    private static void encode(MemorySegment s, Control c, long previousTick) {
        if (c.tick() < 0 || c.tick() > 0xffffffffL) {
            throw new IllegalArgumentException("Tick does not fit uint32");
        }
        if (c.tick() <= previousTick) {
            throw new IllegalArgumentException("Control ticks must be strictly increasing");
        }
        requireFiniteVector(c.from(), "Control.from");
        requireFiniteVector(c.to(), "Control.to");
        double dist = Math.hypot(
            Math.hypot(c.to().x() - c.from().x(), c.to().y() - c.from().y()),
            c.to().z() - c.from().z());
        if (!Double.isFinite(dist) || dist <= 1e-9) {
            throw new IllegalArgumentException("Control sweep direction must be non-zero");
        }
        if (!Double.isFinite(c.impulse()) || c.impulse() <= 0.0) {
            throw new IllegalArgumentException("Control impulse must be finite and positive");
        }
        s.set(JAVA_INT, offset(CONTROL, "tick"), (int) c.tick());
        set(field(s, CONTROL, "from"), c.from());
        set(field(s, CONTROL, "to"), c.to());
        s.set(JAVA_DOUBLE, offset(CONTROL, "impulse"), c.impulse());
    }

    private static void requireFiniteVector(Vector v, String name) {
        if (v == null || !Double.isFinite(v.x()) || !Double.isFinite(v.y()) || !Double.isFinite(v.z())) {
            throw new IllegalArgumentException(name + " must be non-null and finite");
        }
    }

    private static void requirePositiveVector(Vector v, String name) {
        requireFiniteVector(v, name);
        if (v.x() <= 0.0 || v.y() <= 0.0 || v.z() <= 0.0) {
            throw new IllegalArgumentException(name + " components must be positive");
        }
    }

    private static void requireValidRotation(Rotation q, String name) {
        if (q == null || !Double.isFinite(q.w()) || !Double.isFinite(q.x())
            || !Double.isFinite(q.y()) || !Double.isFinite(q.z())) {
            throw new IllegalArgumentException(name + " must be non-null and finite");
        }
        double norm = Math.hypot(Math.hypot(q.w(), q.x()), Math.hypot(q.y(), q.z()));
        if (!Double.isFinite(norm) || norm <= 1e-9) {
            throw new IllegalArgumentException(name + " norm must exceed 1e-9");
        }
    }

    private static Vector decodedVector(MemorySegment s) {
        Vector v = vector(s);
        if (!Double.isFinite(v.x()) || !Double.isFinite(v.y()) || !Double.isFinite(v.z())) {
            throw new IllegalStateException("Native vector contains non-finite value");
        }
        return v;
    }

    private static Outcome decode(MemorySegment hits, int count, MemorySegment shards) {
        var contacts = new ArrayList<Contact>(count);
        for (int i = 0; i < count; ++i) {
            contacts.add(contact(at(hits, HIT, i)));
        }
        int pieces = contacts.getLast().fragments();
        if (pieces != 0 && pieces != SHARDS) {
            throw new IllegalStateException("Native fragment count outside ABI");
        }
        var result = new ArrayList<Shard>(pieces);
        for (int i = 0; i < pieces; ++i) {
            result.add(shard(at(shards, SHARD, i)));
        }
        return new Outcome(contacts, result);
    }

    private static Contact contact(MemorySegment s) {
        int kindIndex = s.get(JAVA_INT, offset(HIT, "kind"));
        Kind[] kinds = Kind.values();
        if (kindIndex < 0 || kindIndex >= kinds.length) {
            throw new IllegalStateException("Native contact kind outside ABI: " + kindIndex);
        }
        int fragments = s.get(JAVA_INT, offset(HIT, "shard_count"));
        double fraction = s.get(JAVA_DOUBLE, offset(HIT, "fraction"));
        if (fragments < 0 || !Double.isFinite(fraction) || fraction < 0.0 || fraction > 1.0) {
            throw new IllegalStateException("Native contact scalar fields outside ABI");
        }
        return new Contact(Integer.toUnsignedLong(s.get(JAVA_INT, offset(HIT, "tick"))), kinds[kindIndex],
            s.get(JAVA_INT, offset(HIT, "joint")), fragments, fraction,
            decodedVector(field(s, HIT, "point")), decodedVector(field(s, HIT, "impulse")),
            decodedVector(field(s, HIT, "anchor")), decodedVector(field(s, HIT, "torque")),
            decodedVector(field(s, HIT, "angular_delta")));
    }

    private static Shard shard(MemorySegment s) {
        int vertices = s.get(JAVA_INT, offset(SHARD, "vertices"));
        int faces = s.get(JAVA_INT, offset(SHARD, "triangles"));
        if (vertices < 4 || vertices > 64 || faces < 4 || faces > 128) {
            throw new IllegalStateException("Native shard exceeds ABI bounds");
        }
        var points = new ArrayList<Vector>(vertices);
        var triangles = new ArrayList<Face>(faces);
        MemorySegment xyz = field(s, SHARD, "xyz");
        MemorySegment ids = field(s, SHARD, "faces");
        for (int i = 0; i < vertices; ++i) {
            points.add(decodedVector(at(xyz, VECTOR, i)));
        }
        for (int i = 0; i < faces; ++i) {
            long base = 3L * i;
            int a = id(ids, base);
            int b = id(ids, base + 1);
            int c = id(ids, base + 2);
            if (a >= vertices || b >= vertices || c >= vertices || a == b || b == c || a == c) {
                throw new IllegalStateException("Native shard face index invalid");
            }
            triangles.add(new Face(a, b, c));
        }
        return new Shard(points, triangles);
    }

    private static int id(MemorySegment s, long index) {
        return Byte.toUnsignedInt(s.get(JAVA_BYTE, index));
    }

    static void layoutWitness() {
        witness("Geometry", GEOMETRY);
        witness("Joint", JOINT);
        witness("Control", CONTROL);
        witness("Hit", HIT);
        witness("Shard", SHARD);
    }

    private static void witness(String name, StructLayout layout) {
        System.out.printf("%s size=%d align=%d%n", name, layout.byteSize(), layout.byteAlignment());
        for (var member : layout.memberLayouts()) {
            String field = member.name().orElseThrow();
            System.out.printf("%s.%s=%d%n", name, field, offset(layout, field));
        }
    }
}
