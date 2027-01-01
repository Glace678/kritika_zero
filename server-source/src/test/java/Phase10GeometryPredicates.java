// 【模块职责】用同一几何验收入口核对四面体朝向、穿透拓扑与极值尺度。
// 【上游入口与下游输出】默认读取十二个坐标并逐行输出精确符号；--self-test 运行既有 EPA/Orient 回归。
// 【线程模型与不变量】单进程、保持原顺序与 0/+1/-1 字节约定，不积攒全份结果。
// 【安全修改指南】运行 p10_geometry_orient.py 的 10,000 组有理数双端对照及 --self-test。
package org.jfzr.physics.geometry;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.util.List;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Adapter for exact rational oracle testing of EPA's orientation predicate. */
public final class Phase10GeometryPredicates {
    private Phase10GeometryPredicates() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--self-test")) {
            checkGeometry();
            return;
        }
        var reader = new InputStreamReader(System.in, StandardCharsets.UTF_8);
        try (BufferedReader input = new BufferedReader(reader);
             var output = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                String[] words = line.split(" ");
                int sign = Orient3.sign(vector(words, 0), vector(words, 3), vector(words, 6), vector(words, 9));
                output.write(Integer.toString(sign));
                output.write('\n');
            }
        }
    }

    private static Vec3 vector(String[] words, int start) {
        return new Vec3(Double.parseDouble(words[start]),
                Double.parseDouble(words[start + 1]), Double.parseDouble(words[start + 2]));
    }
    private static final double[] EPA_EXTREME_SCALES = {1e77, 1e78, 1e79, 1e80};
    private static final double[] ORIENT_EXTREME_SCALES = {1e-110, 1e-100, 1e102, 1e103, 1e154};


    private static void checkGeometry() {
        verifyEpaExtremeScaleTetrahedra();
        verifyEpaDegenerateSeeds();
        verifyOrient3ExtremeScales();
        verifyOrient3Coplanar();
        verifyOrient3MixedScaleUnderflowFallback();
        System.out.println("{\"status\":\"ok\",\"epaExtremeScales\":4,\"orientExtremeScales\":5}");
    }

    private static void verifyEpaExtremeScaleTetrahedra() {
        for (double scale : EPA_EXTREME_SCALES) {
            List<Vec3> tetra = regularOriginTetrahedron(scale);
            Gjk.Support support = hullSupport(tetra);
            Gjk.Result gjk = new Gjk.Result(
                    Gjk.State.NEAR_OR_INTERSECTING, 0.0, 0.0, Vec3.ZERO, tetra, 1);
            Epa.Result result = Epa.penetration(support, gjk, 1e-6 * scale);
            if (result.state() == Epa.State.SEPARATED) {
                throw new AssertionError("穿透四面体不应返回 SEPARATED, scale=" + scale);
            }
            if (result.state() == Epa.State.CONVERGED || result.state() == Epa.State.UNRESOLVED) {
                int euler = result.vertexCount() - result.edgeCount() + result.faceCount();
                if (euler != 2 || !(result.lowerDepth() > 0.0) || !Double.isFinite(result.lowerDepth())) {
                    throw new AssertionError("EPA 拓扑或深度非法, scale=" + scale + ", result=" + result);
                }
                double normalLen = result.normal().norm();
                if (Math.abs(normalLen - 1.0) > 1e-9) {
                    throw new AssertionError("EPA 法向未归一化, scale=" + scale + ", norm=" + normalLen);
                }
            }
        }
    }

    private static void verifyEpaDegenerateSeeds() {
        List<Vec3> coplanar = List.of(
                new Vec3(-1.0, -1.0, 0.0),
                new Vec3(1.0, -1.0, 0.0),
                new Vec3(1.0, 1.0, 0.0),
                new Vec3(-1.0, 1.0, 0.0));
        Gjk.Support support = hullSupport(coplanar);
        Gjk.Result gjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0.0, 0.0, Vec3.ZERO, coplanar, 1);
        Epa.Result result = Epa.penetration(support, gjk, 1e-6);
        if (result.state() != Epa.State.NO_INTERIOR_SEED
                || !Double.isInfinite(result.upperDepth())
                || result.vertexCount() != 0) {
            throw new AssertionError("共面退化种子必须保守返回 NO_INTERIOR_SEED, 实际=" + result);
        }
    }

    private static void verifyOrient3ExtremeScales() {
        for (double scale : ORIENT_EXTREME_SCALES) {
            List<Vec3> tetra = regularOriginTetrahedron(scale);
            int sign = Orient3.sign(tetra.get(0), tetra.get(1), tetra.get(2), tetra.get(3));
            if (sign != -1) {
                throw new AssertionError("极值尺度 Orient3.sign 期望 -1, 实际=" + sign + ", scale=" + scale);
            }
            int reversed = Orient3.sign(tetra.get(0), tetra.get(2), tetra.get(1), tetra.get(3));
            if (reversed != 1) {
                throw new AssertionError("反向顶点 Orient3.sign 期望 +1, 实际=" + reversed + ", scale=" + scale);
            }
            boolean strict = SimplexProjection.containsOriginStrictly(
                    tetra.get(0), tetra.get(1), tetra.get(2), tetra.get(3));
            if (!strict) {
                throw new AssertionError("极值尺度严格包含原点判定失败, scale=" + scale);
            }
        }
    }

    private static void verifyOrient3Coplanar() {
        double[] scales = {1.0, 1e-110, 1e103, 1e154};
        for (double scale : scales) {
            Vec3 a = new Vec3(-scale, -scale, 0.0);
            Vec3 b = new Vec3(scale, -scale, 0.0);
            Vec3 c = new Vec3(scale, scale, 0.0);
            Vec3 d = new Vec3(-scale, scale, 0.0);
            int sign = Orient3.sign(a, b, c, d);
            if (sign != 0) {
                throw new AssertionError("共面四点应返回 0, 实际=" + sign + ", scale=" + scale);
            }
        }
        if (Orient3.sign(Vec3.ZERO, Vec3.ZERO, Vec3.ZERO, Vec3.ZERO) != 0) {
            throw new AssertionError("全零四点应返回 0");
        }
    }

    private static void verifyOrient3MixedScaleUnderflowFallback() {
        Vec3 origin = Vec3.ZERO;
        Vec3 xLarge = new Vec3(1e300, 0.0, 0.0);
        Vec3 yLarge = new Vec3(0.0, 1e300, 0.0);
        Vec3 zTinyPos = new Vec3(0.0, 0.0, 1e-300);
        Vec3 zTinyNeg = new Vec3(0.0, 0.0, -1e-300);
        Vec3 xyTinyCoplanar = new Vec3(1e-300, 1e-300, 0.0);
        if (Orient3.sign(origin, xLarge, yLarge, zTinyPos) != 1) {
            throw new AssertionError("混合极值尺度正体积应返回 +1");
        }
        if (Orient3.sign(origin, xLarge, yLarge, zTinyNeg) != -1) {
            throw new AssertionError("混合极值尺度负体积应返回 -1");
        }
        if (Orient3.sign(origin, xLarge, yLarge, xyTinyCoplanar) != 0) {
            throw new AssertionError("混合极值尺度共面四点应返回 0");
        }
    }

    private static List<Vec3> regularOriginTetrahedron(double scale) {
        return List.of(
                new Vec3(scale, scale, scale),
                new Vec3(scale, -scale, -scale),
                new Vec3(-scale, scale, -scale),
                new Vec3(-scale, -scale, scale));
    }

    private static Gjk.Support hullSupport(List<Vec3> vertices) {
        return direction -> {
            Vec3 best = vertices.getFirst();
            double bestDot = best.dot(direction);
            for (int index = 1; index < vertices.size(); index++) {
                Vec3 candidate = vertices.get(index);
                double dot = candidate.dot(direction);
                if (dot > bestDot) {
                    bestDot = dot;
                    best = candidate;
                }
            }
            return best;
        };
    }
}
