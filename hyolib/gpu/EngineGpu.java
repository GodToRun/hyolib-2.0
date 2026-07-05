package hyolib.gpu;

import java.awt.Graphics;
import java.util.ArrayList;
import java.util.IdentityHashMap;

import hyolib.Engine;
import hyolib.Vertex;

/**
 * GPU pipeline branch owned by Engine.
 *
 * Stage-2:
 * - EngineGpu now owns a persistent GpuMesh cache.
 * - Mesh data is packed once per source vertex/index list pair.
 * - draw(...) still returns false so legacy renderer remains the visible output.
 */
public class EngineGpu {
    private final GpuPipeline pipeline = new GpuPipeline();
    private final IdentityHashMap<ArrayList<Vertex>, GpuMesh> meshCache = new IdentityHashMap<ArrayList<Vertex>, GpuMesh>();
    private boolean available = true;

    public boolean isAvailable() {
        return available;
    }

    public GpuPipeline pipeline() {
        return pipeline;
    }

    public boolean draw(Engine engine, Graphics g) {
        if (!available || engine == null) return false;

        GpuMesh mesh = getOrCreateMesh(engine.currentVerticesForGpu(), engine.currentIndicesForGpu());
        if (mesh != null) {
            mesh.prepare();
            pipeline.setCurrentMesh(mesh);
        }

        return pipeline.draw(engine, g);
    }

    public GpuMesh getOrCreateMesh(ArrayList<Vertex> vertices, ArrayList<Integer> indices) {
        if (vertices == null || indices == null) return null;

        GpuMesh mesh = meshCache.get(vertices);
        if (mesh == null) {
            mesh = new GpuMesh(vertices, indices);
            meshCache.put(vertices, mesh);
        }
        else if (mesh.sourceIndices() != indices || mesh.sourceVertices() != vertices) {
            mesh.setSource(vertices, indices);
        }
        return mesh;
    }

    public void markMeshDirty(ArrayList<Vertex> vertices) {
        if (vertices == null) return;
        GpuMesh mesh = meshCache.get(vertices);
        if (mesh != null) mesh.markDirty();
    }

    public void clearMeshCache() {
        meshCache.clear();
    }

    public int cachedMeshCount() {
        return meshCache.size();
    }

    public void setAvailable(boolean available) {
        this.available = available;
    }
}
