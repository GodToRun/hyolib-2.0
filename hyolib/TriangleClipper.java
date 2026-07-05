package hyolib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

class ClippedTriangle {
    // Backward compatible: old Engine code uses vertices.get(...),
    // newer experimental code may use v0/v1/v2 directly.
    public final List<Vertex> vertices;
    public final Vertex v0;
    public final Vertex v1;
    public final Vertex v2;

    public ClippedTriangle(List<Vertex> verts) {
        this.vertices = verts;
        this.v0 = verts.get(0);
        this.v1 = verts.get(1);
        this.v2 = verts.get(2);
    }

    public ClippedTriangle(Vertex v0, Vertex v1, Vertex v2) {
        this.v0 = v0;
        this.v1 = v1;
        this.v2 = v2;
        this.vertices = Arrays.asList(v0, v1, v2);
    }
}

public class TriangleClipper {

    public static List<ClippedTriangle> clipTriangle(
        double nearZ,
        double fov,
        double aspect,
        Vertex v0, Vertex v1, Vertex v2
    ) {
        List<Vertex> poly = new ArrayList<Vertex>();
        poly.add(v0);
        poly.add(v1);
        poly.add(v2);

        double tanY = Math.tan(fov / 2.0);
        double tanX = tanY * aspect;

        poly = clipNear(poly, nearZ);
        poly = clipPlane(poly,  1, 0, tanX);   // left:   x + z*tanX >= 0
        poly = clipPlane(poly, -1, 0, tanX);   // right: -x + z*tanX >= 0
        poly = clipPlane(poly,  0, 1, tanY);   // bottom: y + z*tanY >= 0
        poly = clipPlane(poly,  0,-1, tanY);   // top:   -y + z*tanY >= 0

        List<ClippedTriangle> result = new ArrayList<ClippedTriangle>();

        if (poly.size() < 3) return result;

        for (int i = 1; i < poly.size() - 1; i++) {
            Vertex a = poly.get(0);
            Vertex b = poly.get(i);
            Vertex c = poly.get(i + 1);
            if (a == null || b == null || c == null) continue;
            result.add(new ClippedTriangle(a, b, c));
        }

        return result;
    }

    private static List<Vertex> clipNear(List<Vertex> input, double nearZ) {
        List<Vertex> output = new ArrayList<Vertex>();

        for (int i = 0; i < input.size(); i++) {
            Vertex a = input.get(i);
            Vertex b = input.get((i + 1) % input.size());
            if (a == null || b == null) continue;

            boolean aIn = a.v.getZ() >= nearZ;
            boolean bIn = b.v.getZ() >= nearZ;

            if (aIn && bIn) {
                output.add(b);
            }
            else if (aIn && !bIn) {
                output.add(intersectNear(nearZ, a, b));
            }
            else if (!aIn && bIn) {
                output.add(intersectNear(nearZ, a, b));
                output.add(b);
            }
        }

        return output;
    }

    private static Vertex intersectNear(double nearZ, Vertex a, Vertex b) {
        double za = a.v.getZ();
        double zb = b.v.getZ();
        double denom = zb - za;
        if (Math.abs(denom) < 1e-12) return a;

        double t = (nearZ - za) / denom;
        return interpolate(a, b, t);
    }

    // sx*x + sy*y + z*tan >= 0
    private static List<Vertex> clipPlane(
        List<Vertex> input,
        double sx,
        double sy,
        double tan
    ) {
        List<Vertex> output = new ArrayList<Vertex>();
        if (input.size() == 0) return output;

        for (int i = 0; i < input.size(); i++) {
            Vertex a = input.get(i);
            Vertex b = input.get((i + 1) % input.size());
            if (a == null || b == null) continue;

            double da = planeValue(a, sx, sy, tan);
            double db = planeValue(b, sx, sy, tan);

            boolean aIn = da >= 0.0;
            boolean bIn = db >= 0.0;

            if (aIn && bIn) {
                output.add(b);
            }
            else if (aIn && !bIn) {
                double denom = da - db;
                if (Math.abs(denom) > 1e-12) output.add(interpolate(a, b, da / denom));
            }
            else if (!aIn && bIn) {
                double denom = da - db;
                if (Math.abs(denom) > 1e-12) output.add(interpolate(a, b, da / denom));
                output.add(b);
            }
        }

        return output;
    }

    private static double planeValue(Vertex v, double sx, double sy, double tan) {
        return sx * v.v.getX() + sy * v.v.getY() + v.v.getZ() * tan;
    }

    private static Vertex interpolate(Vertex a, Vertex b, double t) {
        if (t < 0.0) t = 0.0;
        if (t > 1.0) t = 1.0;

        double x = a.v.getX() + t * (b.v.getX() - a.v.getX());
        double y = a.v.getY() + t * (b.v.getY() - a.v.getY());
        double z = a.v.getZ() + t * (b.v.getZ() - a.v.getZ());

        Vector3d pos = new Vector3d(x, y, z);

        Vector2d uv = null;
        if (a.uv != null && b.uv != null) {
            double u = a.uv.getX() + t * (b.uv.getX() - a.uv.getX());
            double v = a.uv.getY() + t * (b.uv.getY() - a.uv.getY());
            uv = new Vector2d(u, v);
        }

        Vector3d n = null;
        if (a.n != null && b.n != null) {
            double nx = a.n.getX() + t * (b.n.getX() - a.n.getX());
            double ny = a.n.getY() + t * (b.n.getY() - a.n.getY());
            double nz = a.n.getZ() + t * (b.n.getZ() - a.n.getZ());
            n = new Vector3d(nx, ny, nz);
        }

        Vector3d sn = null;
        Vector3d asn = a.shaderNormal != null ? a.shaderNormal : a.n;
        Vector3d bsn = b.shaderNormal != null ? b.shaderNormal : b.n;
        if (asn != null && bsn != null) {
            double nx = asn.getX() + t * (bsn.getX() - asn.getX());
            double ny = asn.getY() + t * (bsn.getY() - asn.getY());
            double nz = asn.getZ() + t * (bsn.getZ() - asn.getZ());
            sn = new Vector3d(nx, ny, nz);
        }

        Vector3d swp = null;
        if (a.shaderWorldPos != null && b.shaderWorldPos != null) {
            double wx = a.shaderWorldPos.getX() + t * (b.shaderWorldPos.getX() - a.shaderWorldPos.getX());
            double wy = a.shaderWorldPos.getY() + t * (b.shaderWorldPos.getY() - a.shaderWorldPos.getY());
            double wz = a.shaderWorldPos.getZ() + t * (b.shaderWorldPos.getZ() - a.shaderWorldPos.getZ());
            swp = new Vector3d(wx, wy, wz);
        }

        int col = blendColor(a.col, b.col, t);

        Vertex out = new Vertex(pos, uv, n, col);
        out.shaderNormal = sn;
        out.shaderWorldPos = swp;
        out.diffuse = a.diffuse + t * (b.diffuse - a.diffuse);
        out.specular = a.specular + t * (b.specular - a.specular);

        return out;
    }

    private static int blendColor(int c1, int c2, double t) {
        int a1 = (c1 >>> 24) & 0xFF;
        int r1 = (c1 >>> 16) & 0xFF;
        int g1 = (c1 >>> 8) & 0xFF;
        int b1 = c1 & 0xFF;

        int a2 = (c2 >>> 24) & 0xFF;
        int r2 = (c2 >>> 16) & 0xFF;
        int g2 = (c2 >>> 8) & 0xFF;
        int b2 = c2 & 0xFF;

        int a = (int)(a1 + t * (a2 - a1));
        int r = (int)(r1 + t * (r2 - r1));
        int g = (int)(g1 + t * (g2 - g1));
        int b = (int)(b1 + t * (b2 - b1));

        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
