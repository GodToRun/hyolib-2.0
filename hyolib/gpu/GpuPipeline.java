package hyolib.gpu;

import java.awt.Graphics;

import hyolib.Engine;
import hyolib.Vertex;

/**
 * Full-GPU pipeline coordinator.
 *
 * Stage-2 prepares persistent GpuMesh data but intentionally returns false so
 * legacy rendering stays active until GPU primitive assembly/raster handoff is ready.
 */
public class GpuPipeline {
    private final GpuVertexStage vertexStage = new GpuVertexStage();
    private final GpuPrimitiveStage primitiveStage = new GpuPrimitiveStage();
    private final GpuRasterStage rasterStage = new GpuRasterStage();

    private GpuMesh currentMesh;

    public GpuVertexStage vertexStage() { return vertexStage; }
    public GpuPrimitiveStage primitiveStage() { return primitiveStage; }
    public GpuRasterStage rasterStage() { return rasterStage; }

    public void setCurrentMesh(GpuMesh mesh) {
        this.currentMesh = mesh;
    }

    public GpuMesh currentMesh() {
        return currentMesh;
    }

    /**
     * Stage-3: run the new GPU vertex stage against the persistent GpuMesh.
     * The result is still read back into Engine's legacy viewVertexCache.
     */
    public boolean transformVertices(Engine engine, Vertex[] dst) {
        if (currentMesh == null || engine == null || dst == null) return false;
        return vertexStage.transform(currentMesh, engine, dst);
    }

    public boolean rejectTriangles(int[] visibleOut, double near, double tanX, double tanY) {
        if (currentMesh == null || visibleOut == null) return false;
        return vertexStage.rejectTriangles(currentMesh, visibleOut, near, tanX, tanY);
    }

    public boolean draw(Engine engine, Graphics g) {
        return false;
    }
}
