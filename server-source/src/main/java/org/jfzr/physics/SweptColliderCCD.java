package org.jfzr.physics;

import java.util.List;

public final class SweptColliderCCD {
    public record Box(int id, Vec min, Vec max) {
        public Box {
            for (int i=0; i<3; i++) if (min.at(i)>max.at(i)) throw new IllegalArgumentException("bounds");
        }
    }
    public record Hit(int id, double t, Vec normal) {}
    private SweptColliderCCD() {}

    public static Hit first(Vec origin, Vec delta, Vec half, List<Box> obstacles) {
        if (half.x()<0 || half.y()<0 || half.z()<0) throw new IllegalArgumentException("extent");
        Hit best = null;
        for (var b: obstacles) {
            var h = against(origin,delta,half,b);
            if (h!=null && (best==null || h.t<best.t || (h.t==best.t && h.id<best.id))) best=h;
        }
        return best;
    }
    private static Hit against(Vec p, Vec d, Vec half, Box b) {
        double enter=Double.NEGATIVE_INFINITY, exit=Double.POSITIVE_INFINITY;
        Vec normal=Vec.ZERO;
        for (int i=0; i<3; i++) {
            double a=b.min.at(i)-half.at(i)-p.at(i), end=b.max.at(i)+half.at(i)-p.at(i);
            double v=d.at(i);
            if (Math.abs(v)<1e-12) {
                if (a>0 || end<0) return null;
                continue;
            }
            double near=Math.min(a/v,end/v), far=Math.max(a/v,end/v);
            if (near>enter) {
                enter=near;
                double n=-Math.signum(v);
                normal=new Vec(i==0?n:0,i==1?n:0,i==2?n:0);
            }
            exit=Math.min(exit,far);
            if (exit<enter) return null;
        }
        if (exit<=0 || enter>1) return null;
        return new Hit(b.id,Math.max(enter,0),normal);
    }
}
