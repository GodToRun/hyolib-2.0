package hyolib.gpu;

import java.util.ArrayList;

import hyolib.Vector2d;
import hyolib.Vector3d;
import hyolib.Vertex;

/**
 * Persistent mesh data prepared for the full-GPU pipeline.
 *
 * Stage-2 goal:
 * - Keep mesh vertex/index data packed once per source mesh.
 * - Later stages can upload these packed arrays to cl_mem without walking Vertex objects.
 * - Rendering still falls back to the legacy path until primitive/raster handoff is ready.
 */
public class GpuMesh {
    public static final int VERTEX_FLOAT_STRIDE = 8; // pos.xyz, normal.xyz, uv.xy

    private ArrayList<Vertex> sourceVertices;
    private ArrayList<Integer> sourceIndices;

    private float[] vertexFloats = new float[0];
    private int[] indexInts = new int[0];
    private int[] colorInts = new int[0];

    private int vertexCount;
    private int indexCount;
    private int triangleCount;

    private boolean dirty = true;
    private boolean prepared = false;
    private int version = 0;

    public GpuMesh() {}

    public GpuMesh(ArrayList<Vertex> vertices, ArrayList<Integer> indices) {
        setSource(vertices, indices);
    }

    public void setSource(ArrayList<Vertex> vertices, ArrayList<Integer> indices) {
        if (sourceVertices != vertices || sourceIndices != indices) {
            sourceVertices = vertices;
            sourceIndices = indices;
            dirty = true;
            prepared = false;
        }
    }

    public void markDirty() {
        dirty = true;
    }

    public boolean isDirty() {
        return dirty;
    }

    public boolean isPrepared() {
        return prepared;
    }

    public int version() {
        return version;
    }

    public int vertexCount() {
        return vertexCount;
    }

    public int indexCount() {
        return indexCount;
    }

    public int triangleCount() {
        return triangleCount;
    }

    public float[] vertexFloats() {
        return vertexFloats;
    }

    public int[] indexInts() {
        return indexInts;
    }

    public int[] colorInts() {
        return colorInts;
    }

    public ArrayList<Vertex> sourceVertices() {
        return sourceVertices;
    }

    public ArrayList<Integer> sourceIndices() {
        return sourceIndices;
    }

    /**
     * Pack current source lists into contiguous arrays.
     * This is the CPU-side staging format for future persistent OpenCL buffers.
     */
    public boolean prepare() {
        if (sourceVertices == null || sourceIndices == null) return false;

        int vc = sourceVertices.size();
        int ic = sourceIndices.size();

        if (!dirty && prepared && vc == vertexCount && ic == indexCount) {
            return true;
        }

        ensureVertexCapacity(vc);
        ensureIndexCapacity(ic);

        for (int i = 0; i < vc; i++) {
            Vertex v = sourceVertices.get(i);
            if (v == null || v.v == null) return false;

            Vector3d p = v.v;
            Vector3d n = v.n;
            Vector2d uv = v.uv;

            int o = i * VERTEX_FLOAT_STRIDE;
            vertexFloats[o + 0] = (float)p.getX();
            vertexFloats[o + 1] = (float)p.getY();
            vertexFloats[o + 2] = (float)p.getZ();

            if (n != null) {
                vertexFloats[o + 3] = (float)n.getX();
                vertexFloats[o + 4] = (float)n.getY();
                vertexFloats[o + 5] = (float)n.getZ();
            }
            else {
                vertexFloats[o + 3] = 0.0f;
                vertexFloats[o + 4] = 0.0f;
                vertexFloats[o + 5] = 1.0f;
            }

            if (uv != null) {
                vertexFloats[o + 6] = (float)uv.getX();
                vertexFloats[o + 7] = (float)uv.getY();
            }
            else {
                vertexFloats[o + 6] = 0.0f;
                vertexFloats[o + 7] = 0.0f;
            }

            colorInts[i] = v.col;
        }

        for (int i = 0; i < ic; i++) {
            Integer idx = sourceIndices.get(i);
            indexInts[i] = idx == null ? 0 : idx.intValue();
        }

        vertexCount = vc;
        indexCount = ic;
        triangleCount = ic / 3;
        prepared = true;
        dirty = false;
        version++;
        return true;
    }

    private void ensureVertexCapacity(int vertexCount) {
        int vf = Math.max(1, vertexCount * VERTEX_FLOAT_STRIDE);
        if (vertexFloats.length < vf) {
            vertexFloats = new float[nextPow2(vf)];
        }
        if (colorInts.length < Math.max(1, vertexCount)) {
            colorInts = new int[nextPow2(Math.max(1, vertexCount))];
        }
    }

    private void ensureIndexCapacity(int indexCount) {
        int n = Math.max(1, indexCount);
        if (indexInts.length < n) {
            indexInts = new int[nextPow2(n)];
        }
    }

    private static int nextPow2(int v) {
        int n = 1;
        while (n < v) n <<= 1;
        return n;
    }
}
