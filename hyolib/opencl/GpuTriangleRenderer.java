package hyolib.opencl;

import static org.jocl.CL.*;

import org.jocl.*;
import java.util.IdentityHashMap;
import java.util.Arrays;
import java.util.HashMap;

import hyolib.Engine;
import hyolib.PixelShader;

/**
 * Batched OpenCL triangle renderer for hyolib.FastGraphics.
 *
 * Public hyolib API does not have to change:
 * FastGraphics.fillTriangle(...) only records triangle parameters and flush(...)
 * renders the whole frame in one OpenCL launch.
 */
public class GpuTriangleRenderer {
    /**
     * When true, prints GPU batching/binnning timings roughly once per second.
     * Keep false during normal benchmark runs.
     */
    public static boolean printStats = true;
    private static int statFrameCounter = 0;
    private long lastBuildBinsNs, lastUploadNs, lastKernelAndReadNs;
    private int lastTriCount, lastTileRefs, lastMaxTileRefs, lastNonEmptyTiles;

    private static final int TRI_STRIDE = 46;
    private static final int INITIAL_TRI_CAP = 4096;

    private int width = -1;
    private int height = -1;
    private int triCount = 0;
    private float[] triData = new float[INITIAL_TRI_CAP * TRI_STRIDE];

    private cl_context context;
    private cl_command_queue queue;
    private static class ShaderProgram {
        cl_program program;
        cl_kernel renderKernel;
        cl_kernel clearKernel;
    }

    private final HashMap<String, ShaderProgram> shaderCache = new HashMap<String, ShaderProgram>();
    private String currentShaderCode = DEFAULT_SHADER_CODE;
    private ShaderProgram currentShader;
    private boolean frameCleared = false;
    private boolean renderedThisFrame = false;

    private cl_mem depthMem;
    private int depthMemCapacity = 0;

    private static final int TILE_SIZE = 16;
    private cl_mem tileOffsetMem;
    private cl_mem tileIndexMem;
    private cl_mem largeIndexMem;
    private int tileOffsetCapacity = 0;
    private int tileIndexCapacity = 0;
    private int largeIndexCapacity = 0;
    private int[] tileOffsets = new int[0];
    private int[] tileIndices = new int[0];
    private int[] largeIndices = new int[256];
    private int tileIndexCount = 0;
    private int largeIndexCount = 0;
    private static final int LARGE_TILE_THRESHOLD = 256;
    private int tileCount = 0;
    private int tileCols = 0;
    private int tileRows = 0;

    private cl_mem triMem;
    private cl_mem pixelMem;
    private cl_mem texMem;
    private cl_mem texDescMem;
    private cl_mem normalMem;
    private cl_mem normalDescMem;
    private cl_mem uniformMem;
    private int uniformMemCapacityFloats = 0;
    private PixelShader currentPixelShaderObject;

    private int triMemCapacityFloats = 0;
    private int pixelMemCapacity = 0;

    // Texture batching: every setTexture() only changes currentTextureId.
    // All textures used during the frame are packed into one atlas buffer,
    // so we do NOT flush on texture changes.
    private final IdentityHashMap<int[], Integer> textureIds = new IdentityHashMap<int[], Integer>();
    private int[] texAtlas = new int[1];
    private int texAtlasSize = 0;
    private int[] texDesc = new int[64 * 4]; // offset, w, h, enabled
    private int texCount = 0;
    private int currentTexId = -1;
    private boolean textureDirty = true;
    private int texMemCapacity = 0;
    private int texDescCapacity = 0;

    private final IdentityHashMap<int[], Integer> normalIds = new IdentityHashMap<int[], Integer>();
    private int[] normalAtlas = new int[1];
    private int normalAtlasSize = 0;
    private int[] normalDesc = new int[64 * 4]; // offset, w, h, enabled
    private int normalCount = 0;
    private int currentNormalId = -1;
    private boolean normalDirty = true;
    private int normalMemCapacity = 0;
    private int normalDescCapacity = 0;

    private boolean available = false;
    private boolean attemptedInit = false;

    public boolean isAvailable() {
        return available;
    }

    public int getTriangleCount() {
        return triCount;
    }

    public boolean hasRenderedThisFrame() {
        return renderedThisFrame;
    }

    /**
     * Compiles and binds a full inline OpenCL pixel shader function.
     * Preferred form:
     *   inline int frag(__global const int *texAtlas, __global const int *texDesc,
     *                   __global const int *normalAtlas, __global const int *normalDesc,
     *                   int texId, int normalId, int color,
     *                   float light, float spec, float u, float v, float invZ) { ... }
     *
     * The rasterizer only interpolates attributes and performs depth test.
     * Texture sampling, normal-map sampling, color multiplication, alpha cutout,
     * diffuse and specular are now all handled inside frag(...).
     * Return -2 from frag(...) to discard the pixel.
     *
     * For compatibility, if the source does not contain "frag(", it is treated as a function body
     * and wrapped automatically. Compile is slow; bind cached shaders many times.
     */
    public PixelShader compilePixelShader(String code) {
        NormalizedShader ns = normalizeShader(code);
        PixelShader ps = new PixelShader(ns.source, ns.names, ns.offsets, ns.sizes, ns.integers);
        if (!attemptedInit) initOpenCL();
        if (available && context != null) {
            try {
                // Force build now so object-by-object bind is cheap later.
                getOrCompileShader(ps.getSource());
            }
            catch (Throwable t) {
                System.err.println("Pixel shader compile failed: " + t);
            }
        }
        return ps;
    }

    public boolean setPixelShader(PixelShader shader) {
        if (shader == null) return setPixelShader((String)null);
        currentShaderCode = shader.getSource();
        currentPixelShaderObject = shader;
        if (!available || context == null) return true;
        try {
            currentShader = getOrCompileShader(currentShaderCode);
            // Uniforms may have changed while the shader was unbound.
            shader.markUniformsDirty();
            return currentShader != null;
        }
        catch (Throwable t) {
            System.err.println("Pixel shader compile failed. Keeping previous shader: " + t);
            return false;
        }
    }

    public boolean setPixelShader(String code) {
        return setPixelShader(compilePixelShader(code));
    }

    public void setTexture(int[] pixels, int w, int h) {
        currentTexId = registerImage(pixels, w, h, true);
    }

    public void setNormal(int[] pixels, int w, int h) {
        currentNormalId = registerImage(pixels, w, h, false);
    }

    private int registerImage(int[] pixels, int w, int h, boolean colorTexture) {
        if (pixels == null || w <= 0 || h <= 0 || pixels.length <= 0) return -1;
        IdentityHashMap<int[], Integer> ids = colorTexture ? textureIds : normalIds;
        Integer old = ids.get(pixels);
        if (old != null) return old.intValue();

        int id;
        if (colorTexture) {
            id = texCount++;
            ensureDescCapacity(true, texCount);
            ensureAtlasCapacity(true, texAtlasSize + pixels.length);
            System.arraycopy(pixels, 0, texAtlas, texAtlasSize, pixels.length);
            int d = id * 4;
            texDesc[d + 0] = texAtlasSize;
            texDesc[d + 1] = w;
            texDesc[d + 2] = h;
            texDesc[d + 3] = 1;
            texAtlasSize += pixels.length;
            textureDirty = true;
        }
        else {
            id = normalCount++;
            ensureDescCapacity(false, normalCount);
            ensureAtlasCapacity(false, normalAtlasSize + pixels.length);
            System.arraycopy(pixels, 0, normalAtlas, normalAtlasSize, pixels.length);
            int d = id * 4;
            normalDesc[d + 0] = normalAtlasSize;
            normalDesc[d + 1] = w;
            normalDesc[d + 2] = h;
            normalDesc[d + 3] = 1;
            normalAtlasSize += pixels.length;
            normalDirty = true;
        }
        ids.put(pixels, id);
        return id;
    }

    private void ensureAtlasCapacity(boolean colorTexture, int needed) {
        if (colorTexture) {
            if (texAtlas.length >= needed) return;
            int n = texAtlas.length;
            while (n < needed) n *= 2;
            texAtlas = Arrays.copyOf(texAtlas, n);
        }
        else {
            if (normalAtlas.length >= needed) return;
            int n = normalAtlas.length;
            while (n < needed) n *= 2;
            normalAtlas = Arrays.copyOf(normalAtlas, n);
        }
    }

    private void ensureDescCapacity(boolean colorTexture, int count) {
        int needed = count * 4;
        if (colorTexture) {
            if (texDesc.length >= needed) return;
            texDesc = Arrays.copyOf(texDesc, Math.max(needed, texDesc.length * 2));
        }
        else {
            if (normalDesc.length >= needed) return;
            normalDesc = Arrays.copyOf(normalDesc, Math.max(needed, normalDesc.length * 2));
        }
    }

    public void beginFrame(int w, int h) {
        width = w;
        height = h;
        triCount = 0;
        frameCleared = false;
        renderedThisFrame = false;
        if (!attemptedInit) initOpenCL();
        if (available && currentShader == null) setPixelShader(currentShaderCode);
    }

    public void queueTriangle(
            int minX, int minY, int maxX, int maxY,
            float x1, float y1, float x2, float y2, float x3, float y3,
            float aIZ, float bIZ, float cIZ,
            float aL, float bL, float cL,
            float aS, float bS, float cS,
            float aU, float bU, float cU,
            float aV, float bV, float cV,
            float aNX, float bNX, float cNX,
            float aNY, float bNY, float cNY,
            float aNZ, float bNZ, float cNZ,
            float aWX, float bWX, float cWX,
            float aWY, float bWY, float cWY,
            float aWZ, float bWZ, float cWZ,
            int color) {
        ensureTriCapacity(triCount + 1);
        int o = triCount * TRI_STRIDE;
        triData[o++] = minX;
        triData[o++] = minY;
        triData[o++] = maxX;
        triData[o++] = maxY;
        triData[o++] = x1;
        triData[o++] = y1;
        triData[o++] = x2;
        triData[o++] = y2;
        triData[o++] = x3;
        triData[o++] = y3;
        triData[o++] = aIZ;
        triData[o++] = bIZ;
        triData[o++] = cIZ;
        triData[o++] = aL;
        triData[o++] = bL;
        triData[o++] = cL;
        triData[o++] = aS;
        triData[o++] = bS;
        triData[o++] = cS;
        triData[o++] = aU;
        triData[o++] = bU;
        triData[o++] = cU;
        triData[o++] = aV;
        triData[o++] = bV;
        triData[o++] = cV;
        triData[o++] = aNX;
        triData[o++] = bNX;
        triData[o++] = cNX;
        triData[o++] = aNY;
        triData[o++] = bNY;
        triData[o++] = cNY;
        triData[o++] = aNZ;
        triData[o++] = bNZ;
        triData[o++] = cNZ;
        triData[o++] = aWX;
        triData[o++] = bWX;
        triData[o++] = cWX;
        triData[o++] = aWY;
        triData[o++] = bWY;
        triData[o++] = cWY;
        triData[o++] = aWZ;
        triData[o++] = bWZ;
        triData[o++] = cWZ;
        triData[o++] = Float.intBitsToFloat(color);
        triData[o++] = currentTexId;
        triData[o++] = currentNormalId;
        triCount++;
    }

    public boolean render(int[] pixels) {
        return renderInternal(pixels, true);
    }

    /** Render queued triangles into the persistent GPU framebuffer but do not read back yet.
     * Used when bindPixelShader() changes shader mid-frame. */
    public boolean renderPendingNoRead(int[] pixels) {
        return renderInternal(pixels, false);
    }

    private boolean renderInternal(int[] pixels, boolean readBack) {
        if (!available || width <= 0 || height <= 0) return false;
        if (currentShader == null) setPixelShader(currentShaderCode);
        if (currentShader == null) return false;

        try {
            int pixelCount = width * height;
            ensurePixelMem(pixelCount);
            ensureDepthMem(pixelCount);

            if (!frameCleared) {
                int arg = 0;
                clSetKernelArg(currentShader.clearKernel, arg++, Sizeof.cl_mem, Pointer.to(pixelMem));
                clSetKernelArg(currentShader.clearKernel, arg++, Sizeof.cl_mem, Pointer.to(depthMem));
                clSetKernelArg(currentShader.clearKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { pixelCount }));
                long[] globalClear = new long[] { pixelCount };
                clEnqueueNDRangeKernel(queue, currentShader.clearKernel, 1, null, globalClear, null, 0, null, null);
                frameCleared = true;
            }

            if (triCount <= 0) {
                if (readBack && renderedThisFrame) {
                    clEnqueueReadBuffer(queue, pixelMem, CL_TRUE, 0,
                            Sizeof.cl_int * pixelCount,
                            Pointer.to(pixels), 0, null, null);
                }
                return true;
            }

            int frameTriCount = triCount;
            ensureTriMem(triCount * TRI_STRIDE);
            ensureTextureMem();
            ensureNormalMem();
            ensureUniformMem();

            long t0 = System.nanoTime();
            buildTileBins();
            long t1 = System.nanoTime();
            ensureTileMem(tileCount + 1, tileIndexCount, largeIndexCount);

            clEnqueueWriteBuffer(queue, triMem, CL_TRUE, 0,
                    Sizeof.cl_float * triCount * TRI_STRIDE,
                    Pointer.to(triData), 0, null, null);
            clEnqueueWriteBuffer(queue, tileOffsetMem, CL_TRUE, 0,
                    Sizeof.cl_int * (tileCount + 1),
                    Pointer.to(tileOffsets), 0, null, null);
            if (tileIndexCount > 0) {
                clEnqueueWriteBuffer(queue, tileIndexMem, CL_TRUE, 0,
                        Sizeof.cl_int * tileIndexCount,
                        Pointer.to(tileIndices), 0, null, null);
            }
            if (largeIndexCount > 0) {
                clEnqueueWriteBuffer(queue, largeIndexMem, CL_TRUE, 0,
                        Sizeof.cl_int * largeIndexCount,
                        Pointer.to(largeIndices), 0, null, null);
            }
            long t2 = System.nanoTime();

            int arg = 0;
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(pixelMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(depthMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { width }));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { height }));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(triMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(tileOffsetMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(tileIndexMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(largeIndexMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { largeIndexCount }));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { tileCols }));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { tileRows }));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(texMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(texDescMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(normalMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(normalDescMem));
            clSetKernelArg(currentShader.renderKernel, arg++, Sizeof.cl_mem, Pointer.to(uniformMem));

            long[] global = new long[] { (long)tileCount * 256L };
            long[] local = new long[] { 256L };
            clEnqueueNDRangeKernel(queue, currentShader.renderKernel, 1, null, global, local, 0, null, null);
            if (readBack) {
                clEnqueueReadBuffer(queue, pixelMem, CL_TRUE, 0,
                        Sizeof.cl_int * pixelCount,
                        Pointer.to(pixels), 0, null, null);
            }
            long t3 = System.nanoTime();

            lastBuildBinsNs = t1 - t0;
            lastUploadNs = t2 - t1;
            lastKernelAndReadNs = t3 - t2;
            lastTriCount = frameTriCount;
            lastTileRefs = tileIndexCount;
            renderedThisFrame = true;
            printStatsIfNeeded();
            return true;
        }
        catch (Throwable t) {
            System.err.println("GPU rasterizer failed, falling back to CPU: " + t);
            available = false;
            return false;
        }
        finally {
            triCount = 0;
        }
    }

    private void initOpenCL() {
        attemptedInit = true;
        try {
            CL.setExceptionsEnabled(true);

            int[] nPlatforms = new int[1];
            clGetPlatformIDs(0, null, nPlatforms);
            if (nPlatforms[0] <= 0) return;

            cl_platform_id[] platforms = new cl_platform_id[nPlatforms[0]];
            clGetPlatformIDs(platforms.length, platforms, null);

            cl_device_id selected = null;
            for (int p = 0; p < platforms.length && selected == null; p++) {
                int[] nDevices = new int[1];
                try {
                    clGetDeviceIDs(platforms[p], CL_DEVICE_TYPE_GPU, 0, null, nDevices);
                    if (nDevices[0] > 0) {
                        cl_device_id[] devs = new cl_device_id[nDevices[0]];
                        clGetDeviceIDs(platforms[p], CL_DEVICE_TYPE_GPU, devs.length, devs, null);
                        selected = devs[0];
                    }
                } catch (Throwable ignored) {}
            }
            if (selected == null) return;

            context = clCreateContext(null, 1, new cl_device_id[] { selected }, null, null, null);
            queue = clCreateCommandQueue(context, selected, 0, null);
            available = true;
            setPixelShader(currentShaderCode);
        }
        catch (Throwable t) {
            System.err.println("GPU rasterizer init failed: " + t);
            available = false;
        }
    }

    private void ensureTriCapacity(int neededTris) {
        int needed = neededTris * TRI_STRIDE;
        if (triData.length >= needed) return;
        int n = triData.length;
        while (n < needed) n *= 2;
        float[] next = new float[n];
        System.arraycopy(triData, 0, next, 0, triCount * TRI_STRIDE);
        triData = next;
    }

    private void ensurePixelMem(int pixelCount) {
        if (pixelMem != null && pixelMemCapacity >= pixelCount) return;
        if (pixelMem != null) clReleaseMemObject(pixelMem);
        pixelMem = clCreateBuffer(context, CL_MEM_READ_WRITE, Sizeof.cl_int * pixelCount, null, null);
        pixelMemCapacity = pixelCount;
    }

    private void ensureDepthMem(int pixelCount) {
        if (depthMem != null && depthMemCapacity >= pixelCount) return;
        if (depthMem != null) clReleaseMemObject(depthMem);
        depthMem = clCreateBuffer(context, CL_MEM_READ_WRITE, Sizeof.cl_float * pixelCount, null, null);
        depthMemCapacity = pixelCount;
    }

    private void ensureTriMem(int floats) {
        if (triMem != null && triMemCapacityFloats >= floats) return;
        if (triMem != null) clReleaseMemObject(triMem);
        triMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_float * floats, null, null);
        triMemCapacityFloats = floats;
    }

    private void buildTileBins() {
        tileCols = (width + TILE_SIZE - 1) / TILE_SIZE;
        tileRows = (height + TILE_SIZE - 1) / TILE_SIZE;
        tileCount = tileCols * tileRows;

        if (tileOffsets.length < tileCount + 1) {
            tileOffsets = new int[tileCount + 1];
        }
        for (int i = 0; i <= tileCount; i++) tileOffsets[i] = 0;
        largeIndexCount = 0;

        // Count how many triangle references each screen tile needs.
        // Very large screen-covering triangles are NOT duplicated into hundreds/thousands
        // of tile references. They go into largeIndices once and are tested separately
        // by every pixel. This removes tileRefs spikes like tris=4, tileRefs=3990.
        for (int t = 0; t < triCount; t++) {
            int o = t * TRI_STRIDE;
            int minTX = Math.max(0, ((int)triData[o + 0]) / TILE_SIZE);
            int minTY = Math.max(0, ((int)triData[o + 1]) / TILE_SIZE);
            int maxTX = Math.min(tileCols - 1, ((int)triData[o + 2]) / TILE_SIZE);
            int maxTY = Math.min(tileRows - 1, ((int)triData[o + 3]) / TILE_SIZE);
            int refsForTri = (maxTX - minTX + 1) * (maxTY - minTY + 1);
            if (refsForTri >= LARGE_TILE_THRESHOLD) {
                ensureLargeIndexCapacity(largeIndexCount + 1);
                largeIndices[largeIndexCount++] = t;
                continue;
            }
            for (int ty = minTY; ty <= maxTY; ty++) {
                int row = ty * tileCols;
                for (int tx = minTX; tx <= maxTX; tx++) {
                    tileOffsets[row + tx + 1]++;
                }
            }
        }

        // Prefix sum: tileOffsets[tile]..tileOffsets[tile+1] is the index range.
        for (int i = 1; i <= tileCount; i++) tileOffsets[i] += tileOffsets[i - 1];
        int refs = tileOffsets[tileCount];
        tileIndexCount = refs;
        if (tileIndices.length < refs) tileIndices = new int[refs];

        int[] cursor = new int[tileCount];
        System.arraycopy(tileOffsets, 0, cursor, 0, tileCount);

        for (int t = 0; t < triCount; t++) {
            int o = t * TRI_STRIDE;
            int minTX = Math.max(0, ((int)triData[o + 0]) / TILE_SIZE);
            int minTY = Math.max(0, ((int)triData[o + 1]) / TILE_SIZE);
            int maxTX = Math.min(tileCols - 1, ((int)triData[o + 2]) / TILE_SIZE);
            int maxTY = Math.min(tileRows - 1, ((int)triData[o + 3]) / TILE_SIZE);
            int refsForTri = (maxTX - minTX + 1) * (maxTY - minTY + 1);
            if (refsForTri >= LARGE_TILE_THRESHOLD) continue;
            for (int ty = minTY; ty <= maxTY; ty++) {
                int row = ty * tileCols;
                for (int tx = minTX; tx <= maxTX; tx++) {
                    int tile = row + tx;
                    tileIndices[cursor[tile]++] = t;
                }
            }
        }

        lastMaxTileRefs = 0;
        lastNonEmptyTiles = 0;
        for (int i = 0; i < tileCount; i++) {
            int refsInTile = tileOffsets[i + 1] - tileOffsets[i];
            if (refsInTile > 0) lastNonEmptyTiles++;
            if (refsInTile > lastMaxTileRefs) lastMaxTileRefs = refsInTile;
        }
    }

    private void ensureLargeIndexCapacity(int needed) {
        if (largeIndices.length >= needed) return;
        int n = largeIndices.length;
        while (n < needed) n *= 2;
        largeIndices = Arrays.copyOf(largeIndices, n);
    }

    private void printStatsIfNeeded() {
        if (!printStats) return;
        statFrameCounter++;
        if ((statFrameCounter % 60) != 0) return;
        double binMs = lastBuildBinsNs / 1_000_000.0;
        double uploadMs = lastUploadNs / 1_000_000.0;
        double gpuMs = lastKernelAndReadNs / 1_000_000.0;
        double avgRefs = tileCount == 0 ? 0.0 : (double) lastTileRefs / (double) tileCount;
        System.out.println(String.format(
                "[hyolib GPU] tris=%d tileRefs=%d large=%d tiles=%d nonEmpty=%d avgRefs=%.1f maxRefs=%d bin=%.3fms upload=%.3fms gpu+read=%.3fms",
                lastTriCount, lastTileRefs, largeIndexCount, tileCount, lastNonEmptyTiles, avgRefs, lastMaxTileRefs, binMs, uploadMs, gpuMs));
        if (Engine.printFrameStats) Engine.printAndResetFrameProfile();
    }

    private void ensureTileMem(int offsets, int indices, int largeIndicesNeeded) {
        if (tileOffsetMem == null || tileOffsetCapacity < offsets) {
            if (tileOffsetMem != null) clReleaseMemObject(tileOffsetMem);
            tileOffsetMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * Math.max(1, offsets), null, null);
            tileOffsetCapacity = Math.max(1, offsets);
        }
        if (tileIndexMem == null || tileIndexCapacity < indices) {
            if (tileIndexMem != null) clReleaseMemObject(tileIndexMem);
            tileIndexMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * Math.max(1, indices), null, null);
            tileIndexCapacity = Math.max(1, indices);
        }
        if (largeIndexMem == null || largeIndexCapacity < largeIndicesNeeded) {
            if (largeIndexMem != null) clReleaseMemObject(largeIndexMem);
            largeIndexMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * Math.max(1, largeIndicesNeeded), null, null);
            largeIndexCapacity = Math.max(1, largeIndicesNeeded);
        }
    }

    private void ensureTextureMem() {
        if (texMem == null || texMemCapacity < Math.max(1, texAtlasSize)) {
            if (texMem != null) clReleaseMemObject(texMem);
            texMemCapacity = Math.max(1, texAtlasSize);
            texMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * texMemCapacity, null, null);
            textureDirty = true;
        }
        if (texDescMem == null || texDescCapacity < Math.max(4, texCount * 4)) {
            if (texDescMem != null) clReleaseMemObject(texDescMem);
            texDescCapacity = Math.max(4, texCount * 4);
            texDescMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * texDescCapacity, null, null);
            textureDirty = true;
        }
        if (textureDirty) {
            int atlasInts = Math.max(1, texAtlasSize);
            int descInts = Math.max(4, texCount * 4);
            clEnqueueWriteBuffer(queue, texMem, CL_TRUE, 0, Sizeof.cl_int * atlasInts, Pointer.to(texAtlas), 0, null, null);
            clEnqueueWriteBuffer(queue, texDescMem, CL_TRUE, 0, Sizeof.cl_int * descInts, Pointer.to(texDesc), 0, null, null);
            textureDirty = false;
        }
    }

    private void ensureNormalMem() {
        if (normalMem == null || normalMemCapacity < Math.max(1, normalAtlasSize)) {
            if (normalMem != null) clReleaseMemObject(normalMem);
            normalMemCapacity = Math.max(1, normalAtlasSize);
            normalMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * normalMemCapacity, null, null);
            normalDirty = true;
        }
        if (normalDescMem == null || normalDescCapacity < Math.max(4, normalCount * 4)) {
            if (normalDescMem != null) clReleaseMemObject(normalDescMem);
            normalDescCapacity = Math.max(4, normalCount * 4);
            normalDescMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * normalDescCapacity, null, null);
            normalDirty = true;
        }
        if (normalDirty) {
            int atlasInts = Math.max(1, normalAtlasSize);
            int descInts = Math.max(4, normalCount * 4);
            clEnqueueWriteBuffer(queue, normalMem, CL_TRUE, 0, Sizeof.cl_int * atlasInts, Pointer.to(normalAtlas), 0, null, null);
            clEnqueueWriteBuffer(queue, normalDescMem, CL_TRUE, 0, Sizeof.cl_int * descInts, Pointer.to(normalDesc), 0, null, null);
            normalDirty = false;
        }
    }


    private void ensureUniformMem() {
        int count = 1;
        PixelShader ps = currentPixelShaderObject;
        if (ps != null) count = Math.max(1, ps.getUniformFloatCount());
        if (uniformMem == null || uniformMemCapacityFloats < count) {
            if (uniformMem != null) clReleaseMemObject(uniformMem);
            uniformMemCapacityFloats = count;
            uniformMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_float * uniformMemCapacityFloats, null, null);
            if (ps != null) ps.markUniformsDirty();
        }
        if (ps == null) {
            float[] zero = new float[] { 0.0f };
            clEnqueueWriteBuffer(queue, uniformMem, CL_TRUE, 0, Sizeof.cl_float, Pointer.to(zero), 0, null, null);
            return;
        }
        if (ps.isUniformsDirty()) {
            clEnqueueWriteBuffer(queue, uniformMem, CL_TRUE, 0,
                    Sizeof.cl_float * count,
                    Pointer.to(ps.getUniformData()), 0, null, null);
            ps.markUniformsClean();
        }
    }

    private static final String FRAG_SIGNATURE =
        "inline int frag(__global const int *texAtlas, __global const int *texDesc, " +
        "__global const int *normalAtlas, __global const int *normalDesc, " +
        "__global const float *uniforms, " +
        "int texId, int normalId, int color, float light, float spec, float u, float v, float invZ, " +
        "float nx, float ny, float nz, float wx, float wy, float wz)";

    private static final String DEFAULT_SHADER_BODY =
        "int tex = sample_texture(texAtlas, texDesc, texId, u, v, color);\n" +
        "int ta = get_a(tex);\n" +
        "if (ta < 100) return -2;\n" +
        "int tinted = tint_color(tex, color);\n" +
        "return mul_color(tinted, clamp(light, 0.0f, 2.0f), clamp(spec, 0.0f, 255.0f));";

    private static final String DEFAULT_SHADER_CODE =
        FRAG_SIGNATURE + " {\n" + DEFAULT_SHADER_BODY + "\n}";

    private static class NormalizedShader {
        String source;
        String[] names;
        int[] offsets;
        int[] sizes;
        boolean[] integers;
    }

    private static NormalizedShader normalizeShader(String code) {
        String c = code == null ? DEFAULT_SHADER_CODE : code.trim();
        if (c.length() == 0) c = DEFAULT_SHADER_CODE;

        // Parse GLSL-like uniform declarations before OpenCL build.
        // Supported forms:
        //   uniform float time;
        //   uniform int mode;
        //   uniform float2 uvScale;
        //   uniform float3 lightDir;
        //   uniform float4 tint;
        java.util.ArrayList<String> names = new java.util.ArrayList<String>();
        java.util.ArrayList<Integer> offsets = new java.util.ArrayList<Integer>();
        java.util.ArrayList<Integer> sizes = new java.util.ArrayList<Integer>();
        java.util.ArrayList<Boolean> integers = new java.util.ArrayList<Boolean>();
        StringBuilder body = new StringBuilder();
        StringBuilder defines = new StringBuilder();
        int nextOffset = 0;

        String[] lines = c.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.trim();
            if (t.startsWith("uniform ") && t.endsWith(";")) {
                String inner = t.substring("uniform ".length(), t.length() - 1).trim();
                String[] parts = inner.split("\\s+");
                if (parts.length >= 2) {
                    String type = parts[0].trim();
                    String name = parts[1].trim();
                    int bracket = name.indexOf('[');
                    if (bracket >= 0) name = name.substring(0, bracket);
                    int size = 1;
                    boolean integer = false;
                    if ("float".equals(type)) size = 1;
                    else if ("float2".equals(type)) size = 2;
                    else if ("float3".equals(type)) size = 3;
                    else if ("float4".equals(type)) size = 4;
                    else if ("int".equals(type)) { size = 1; integer = true; }
                    else {
                        body.append(line).append('\n');
                        continue;
                    }
                    int off = nextOffset;
                    nextOffset += size;
                    names.add(name);
                    offsets.add(Integer.valueOf(off));
                    sizes.add(Integer.valueOf(size));
                    integers.add(Boolean.valueOf(integer));
                    if (integer) {
                        defines.append("#define ").append(name).append(" ((int)uniforms[").append(off).append("])\n");
                    } else if (size == 1) {
                        defines.append("#define ").append(name).append(" uniforms[").append(off).append("]\n");
                    } else if (size == 2) {
                        defines.append("#define ").append(name).append(" ((float2)(uniforms[").append(off).append("], uniforms[").append(off + 1).append("]))\n");
                    } else if (size == 3) {
                        defines.append("#define ").append(name).append(" ((float3)(uniforms[").append(off).append("], uniforms[").append(off + 1).append("], uniforms[").append(off + 2).append("]))\n");
                    } else {
                        defines.append("#define ").append(name).append(" ((float4)(uniforms[").append(off).append("], uniforms[").append(off + 1).append("], uniforms[").append(off + 2).append("], uniforms[").append(off + 3).append("]))\n");
                    }
                    continue;
                }
            }
            body.append(line).append('\n');
        }

        c = body.toString().trim();
        if (c.indexOf("frag(") < 0) {
            c = FRAG_SIGNATURE + " {\n"
              + "int tex = sample_texture(texAtlas, texDesc, texId, u, v, color);\n"
              + "float3 surface_normal = normalize((float3)(nx, ny, nz));\n"
              + "float3 normal = sample_normal(normalAtlas, normalDesc, normalId, u, v);\n"
              + c + "\n"
              + "}";
        } else {
            if (c.indexOf("__global const float *uniforms") < 0) {
                // Compatibility with shaders compiled before uniform support.
                c = c.replace("__global const int *normalAtlas, __global const int *normalDesc,",
                              "__global const int *normalAtlas, __global const int *normalDesc, __global const float *uniforms,");
            }
            if (c.indexOf("float nx") < 0) {
                // Compatibility with shaders compiled before interpolated surface normal support.
                c = c.replace("float light, float spec, float u, float v, float invZ)",
                              "float light, float spec, float u, float v, float invZ, float nx, float ny, float nz, float wx, float wy, float wz)");
            }
            else if (c.indexOf("float wx") < 0) {
                // Compatibility with shaders compiled before interpolated world-position support.
                c = c.replace("float nx, float ny, float nz)",
                              "float nx, float ny, float nz, float wx, float wy, float wz)");
            }
        }

        NormalizedShader ns = new NormalizedShader();
        ns.source = defines.toString() + c;
        ns.names = names.toArray(new String[names.size()]);
        ns.offsets = new int[offsets.size()];
        ns.sizes = new int[sizes.size()];
        ns.integers = new boolean[integers.size()];
        for (int i = 0; i < offsets.size(); i++) {
            ns.offsets[i] = offsets.get(i).intValue();
            ns.sizes[i] = sizes.get(i).intValue();
            ns.integers[i] = integers.get(i).booleanValue();
        }
        return ns;
    }

    private ShaderProgram getOrCompileShader(String code) {
        ShaderProgram cached = shaderCache.get(code);
        if (cached != null) return cached;
        String src = buildSource(code);
        cl_program prog = clCreateProgramWithSource(context, 1, new String[] { src }, null, null);
        clBuildProgram(prog, 0, null, null, null, null);
        ShaderProgram sp = new ShaderProgram();
        sp.program = prog;
        sp.renderKernel = clCreateKernel(prog, "renderFrame", null);
        sp.clearKernel = clCreateKernel(prog, "clearFrame", null);
        shaderCache.put(code, sp);
        return sp;
    }

    private static String buildSource(String userShader) {
        // userShader is already a complete inline function named frag(...).
        return COMMON_SOURCE + "\n" + userShader + "\n" + RASTER_SOURCE;
    }

    private static final String COMMON_SOURCE =
        "#define TRI_STRIDE 46\n" +
        "#define TILE_SIZE 16\n" +
        "#define LOCAL_TRI_CAP 256\n" +
        "int pack_argb(int a, int r, int g, int b) {\n" +
        "    a = clamp(a, 0, 255); r = clamp(r, 0, 255); g = clamp(g, 0, 255); b = clamp(b, 0, 255);\n" +
        "    return (a << 24) | (r << 16) | (g << 8) | b;\n" +
        "}\n" +
        "int packARGB(int a, int r, int g, int b) { return pack_argb(a, r, g, b); }\n" +
        "int get_a(int c) { return (c >> 24) & 255; }\n" +
        "int get_r(int c) { return (c >> 16) & 255; }\n" +
        "int get_g(int c) { return (c >> 8) & 255; }\n" +
        "int get_b(int c) { return c & 255; }\n" +
        "float4 unpack_argb(int c) {\n" +
        "    return (float4)((float)get_r(c) / 255.0f, (float)get_g(c) / 255.0f, (float)get_b(c) / 255.0f, (float)get_a(c) / 255.0f);\n" +
        "}\n" +
        "int pack_float4(float4 c) {\n" +
        "    int r = (int)(clamp(c.x, 0.0f, 1.0f) * 255.0f);\n" +
        "    int g = (int)(clamp(c.y, 0.0f, 1.0f) * 255.0f);\n" +
        "    int b = (int)(clamp(c.z, 0.0f, 1.0f) * 255.0f);\n" +
        "    int a = (int)(clamp(c.w, 0.0f, 1.0f) * 255.0f);\n" +
        "    return pack_argb(a, r, g, b);\n" +
        "}\n" +
        "int sample_texture(__global const int *atlas, __global const int *desc, int id, float u, float v, int fallback) {\n" +
        "    if (id < 0) return fallback;\n" +
        "    int d = id * 4;\n" +
        "    int off = desc[d + 0]; int w = desc[d + 1]; int h = desc[d + 2]; int en = desc[d + 3];\n" +
        "    if (en == 0 || w <= 0 || h <= 0) return fallback;\n" +
        "    u = clamp(u, 0.0f, 0.999999f);\n" +
        "    v = clamp(v, 0.0f, 0.999999f);\n" +
        "    int x = (int)(u * (float)w);\n" +
        "    int y = (int)(v * (float)h);\n" +
        "    if (x < 0) x = 0; if (x >= w) x = w - 1;\n" +
        "    if (y < 0) y = 0; if (y >= h) y = h - 1;\n" +
        "    return atlas[off + y * w + x];\n" +
        "}\n" +
        "int sampleAtlas(__global const int *atlas, __global const int *desc, int id, float u, float v, int fallback) { return sample_texture(atlas, desc, id, u, v, fallback); }\n" +
        "float3 sample_normal(__global const int *atlas, __global const int *desc, int id, float u, float v) {\n" +
        "    int c = sample_texture(atlas, desc, id, u, v, 0xff8080ff);\n" +
        "    float nx = ((float)get_r(c) / 255.0f) * 2.0f - 1.0f;\n" +
        "    float ny = ((float)get_g(c) / 255.0f) * 2.0f - 1.0f;\n" +
        "    float nz = ((float)get_b(c) / 255.0f) * 2.0f - 1.0f;\n" +
        "    float len = sqrt(nx * nx + ny * ny + nz * nz);\n" +
        "    if (len > 0.0001f) { nx /= len; ny /= len; nz /= len; }\n" +
        "    return (float3)(nx, ny, nz);\n" +
        "}\n" +
        "int mul_color(int clr, float light, float spec) {\n" +
        "    int a = get_a(clr);\n" +
        "    int r = (int)((float)get_r(clr) * light + spec);\n" +
        "    int g = (int)((float)get_g(clr) * light + spec);\n" +
        "    int b = (int)((float)get_b(clr) * light + spec);\n" +
        "    return pack_argb(a, r, g, b);\n" +
        "}\n" +
        "int mulColor(int clr, float light, float spec) { return mul_color(clr, light, spec); }\n" +
        "int tint_color(int tex, int color) {\n" +
        "    int a = (get_a(tex) * get_a(color)) / 255;\n" +
        "    int r = (get_r(tex) * get_r(color)) / 255;\n" +
        "    int g = (get_g(tex) * get_g(color)) / 255;\n" +
        "    int b = (get_b(tex) * get_b(color)) / 255;\n" +
        "    return pack_argb(a, r, g, b);\n" +
        "}\n" +
        "int grayscale(int clr) {\n" +
        "    int y = (get_r(clr) * 30 + get_g(clr) * 59 + get_b(clr) * 11) / 100;\n" +
        "    return pack_argb(get_a(clr), y, y, y);\n" +
        "}\n" +
        "int shade_standard(int tex, int color, float light, float spec, float3 normal) {\n" +
        "    int tinted = tint_color(tex, color);\n" +
        "    float nboost = clamp(normal.z * 0.5f + 0.5f, 0.0f, 1.0f);\n" +
        "    float final_light = clamp(light * (0.75f + nboost * 0.25f), 0.0f, 4.0f);\n" +
        "    float final_spec = clamp(spec * nboost, 0.0f, 255.0f);\n" +
        "    return mul_color(tinted, final_light, final_spec);\n" +
        "}\n" +
        "__kernel void clearFrame(__global int *pixels, __global float *depth, int pixelCount) {\n" +
        "    int id = get_global_id(0);\n" +
        "    if (id >= pixelCount) return;\n" +
        "    pixels[id] = 0;\n" +
        "    depth[id] = -3.402823466e+38f;\n" +
        "}";

    private static final String RASTER_SOURCE =
        "__kernel void renderFrame(__global int *pixels, __global float *depth, int width, int height,\n" +
        "                          __global const float *tri,\n" +
        "                          __global const int *tileOffsets, __global const int *tileIndices,\n" +
        "                          __global const int *largeIndices, int largeCount,\n" +
        "                          int tileCols, int tileRows,\n" +
        "                          __global const int *texAtlas, __global const int *texDesc,\n" +
        "                          __global const int *normalAtlas, __global const int *normalDesc,\n" +
        "                          __global const float *uniforms) {\n" +
        "    int lid = get_local_id(0);\n" +
        "    int tile = get_group_id(0);\n" +
        "    if (tile >= tileCols * tileRows) return;\n" +
        "    int tx = tile % tileCols;\n" +
        "    int ty = tile / tileCols;\n" +
        "    int lx = lid & 15;\n" +
        "    int ly = lid >> 4;\n" +
        "    int x = tx * TILE_SIZE + lx;\n" +
        "    int y = ty * TILE_SIZE + ly;\n" +
        "    int insidePixel = (x < width && y < height);\n" +
        "    int pixIndex = y * width + x;\n" +
        "    int start = tileOffsets[tile];\n" +
        "    int end = tileOffsets[tile + 1];\n" +
        "    float best = insidePixel ? depth[pixIndex] : -3.402823466e+38f;\n" +
        "    int bestColor = insidePixel ? pixels[pixIndex] : 0;\n" +
        "    float px = (float)x + 0.5f; float py = (float)y + 0.5f;\n" +
        "    __local int localTri[LOCAL_TRI_CAP];\n" +
        "    for (int base = start; base < end; base += LOCAL_TRI_CAP) {\n" +
        "        int localCount = min(LOCAL_TRI_CAP, end - base);\n" +
        "        if (lid < localCount) localTri[lid] = tileIndices[base + lid];\n" +
        "        barrier(CLK_LOCAL_MEM_FENCE);\n" +
        "        if (insidePixel) {\n" +
        "            for (int kk = 0; kk < localCount; kk++) {\n" +
        "                int t = localTri[kk];\n" +
        "                int o = t * TRI_STRIDE;\n" +
        "                int minX = (int)tri[o + 0]; int minY = (int)tri[o + 1];\n" +
        "                int maxX = (int)tri[o + 2]; int maxY = (int)tri[o + 3];\n" +
        "                if (x < minX || x > maxX || y < minY || y > maxY) continue;\n" +
        "                float x1 = tri[o + 4]; float y1 = tri[o + 5];\n" +
        "                float x2 = tri[o + 6]; float y2 = tri[o + 7];\n" +
        "                float x3 = tri[o + 8]; float y3 = tri[o + 9];\n" +
        "                float e0 = (px - x1) * (y2 - y1) - (py - y1) * (x2 - x1);\n" +
        "                float e1 = (px - x2) * (y3 - y2) - (py - y2) * (x3 - x2);\n" +
        "                float e2 = (px - x3) * (y1 - y3) - (py - y3) * (x1 - x3);\n" +
        "                if (!((e0 >= 0.0f && e1 >= 0.0f && e2 >= 0.0f) || (e0 <= 0.0f && e1 <= 0.0f && e2 <= 0.0f))) continue;\n" +
        "                float qx = px - (float)minX;\n" +
        "                float qy = py - (float)minY;\n" +
        "                float invZ = tri[o + 10] * qx + tri[o + 11] * qy + tri[o + 12];\n" +
        "                if (!isfinite(invZ) || invZ <= best) continue;\n" +
        "                float lv = tri[o + 13] * qx + tri[o + 14] * qy + tri[o + 15];\n" +
        "                float sv = tri[o + 16] * qx + tri[o + 17] * qy + tri[o + 18];\n" +
        "                float uz = tri[o + 19] * qx + tri[o + 20] * qy + tri[o + 21];\n" +
        "                float vz = tri[o + 22] * qx + tri[o + 23] * qy + tri[o + 24];\n" +
        "                float nxz = tri[o + 25] * qx + tri[o + 26] * qy + tri[o + 27];\n" +
        "                float nyz = tri[o + 28] * qx + tri[o + 29] * qy + tri[o + 30];\n" +
        "                float nzz = tri[o + 31] * qx + tri[o + 32] * qy + tri[o + 33];\n" +
        "                float wxz = tri[o + 34] * qx + tri[o + 35] * qy + tri[o + 36];\n" +
        "                float wyz = tri[o + 37] * qx + tri[o + 38] * qy + tri[o + 39];\n" +
        "                float wzz = tri[o + 40] * qx + tri[o + 41] * qy + tri[o + 42];\n" +
        "                float u = uz / invZ;\n" +
        "                float v = vz / invZ;\n" +
        "                float nx = nxz / invZ;\n" +
        "                float ny = nyz / invZ;\n" +
        "                float nz = nzz / invZ;\n" +
        "                float wx = wxz / invZ;\n" +
        "                float wy = wyz / invZ;\n" +
        "                float wz = wzz / invZ;\n" +
        "                int baseClr = as_int(tri[o + 43]);\n" +
        "                int texId = (int)tri[o + 44];\n" +
        "                int norId = (int)tri[o + 45];\n" +
        "                int shaded = frag(texAtlas, texDesc, normalAtlas, normalDesc, uniforms, texId, norId, baseClr, lv, sv, u, v, invZ, nx, ny, nz, wx, wy, wz);\n" +
        "                if (shaded == -2) continue;\n" +
        "                best = invZ;\n" +
        "                bestColor = shaded;\n" +
        "            }\n" +
        "        }\n" +
        "        barrier(CLK_LOCAL_MEM_FENCE);\n" +
        "    }\n" +
        "    if (insidePixel) {\n" +
        "        for (int li = 0; li < largeCount; li++) {\n" +
        "            int t = largeIndices[li];\n" +
        "            int o = t * TRI_STRIDE;\n" +
        "            int minX = (int)tri[o + 0]; int minY = (int)tri[o + 1];\n" +
        "            int maxX = (int)tri[o + 2]; int maxY = (int)tri[o + 3];\n" +
        "            if (x < minX || x > maxX || y < minY || y > maxY) continue;\n" +
        "            float x1 = tri[o + 4]; float y1 = tri[o + 5];\n" +
        "            float x2 = tri[o + 6]; float y2 = tri[o + 7];\n" +
        "            float x3 = tri[o + 8]; float y3 = tri[o + 9];\n" +
        "            float e0 = (px - x1) * (y2 - y1) - (py - y1) * (x2 - x1);\n" +
        "            float e1 = (px - x2) * (y3 - y2) - (py - y2) * (x3 - x2);\n" +
        "            float e2 = (px - x3) * (y1 - y3) - (py - y3) * (x1 - x3);\n" +
        "            if (!((e0 >= 0.0f && e1 >= 0.0f && e2 >= 0.0f) || (e0 <= 0.0f && e1 <= 0.0f && e2 <= 0.0f))) continue;\n" +
        "            float qx = px - (float)minX;\n" +
        "            float qy = py - (float)minY;\n" +
        "            float invZ = tri[o + 10] * qx + tri[o + 11] * qy + tri[o + 12];\n" +
        "            if (!isfinite(invZ) || invZ <= best) continue;\n" +
        "            float lv = tri[o + 13] * qx + tri[o + 14] * qy + tri[o + 15];\n" +
        "            float sv = tri[o + 16] * qx + tri[o + 17] * qy + tri[o + 18];\n" +
        "            float uz = tri[o + 19] * qx + tri[o + 20] * qy + tri[o + 21];\n" +
        "            float vz = tri[o + 22] * qx + tri[o + 23] * qy + tri[o + 24];\n" +
        "            float nxz = tri[o + 25] * qx + tri[o + 26] * qy + tri[o + 27];\n" +
        "            float nyz = tri[o + 28] * qx + tri[o + 29] * qy + tri[o + 30];\n" +
        "            float nzz = tri[o + 31] * qx + tri[o + 32] * qy + tri[o + 33];\n" +
        "            float wxz = tri[o + 34] * qx + tri[o + 35] * qy + tri[o + 36];\n" +
        "            float wyz = tri[o + 37] * qx + tri[o + 38] * qy + tri[o + 39];\n" +
        "            float wzz = tri[o + 40] * qx + tri[o + 41] * qy + tri[o + 42];\n" +
        "            float u = uz / invZ;\n" +
        "            float v = vz / invZ;\n" +
        "            float nx = nxz / invZ;\n" +
        "            float ny = nyz / invZ;\n" +
        "            float nz = nzz / invZ;\n" +
        "            float wx = wxz / invZ;\n" +
        "            float wy = wyz / invZ;\n" +
        "            float wz = wzz / invZ;\n" +
        "            int baseClr = as_int(tri[o + 43]);\n" +
        "            int texId = (int)tri[o + 44];\n" +
        "            int norId = (int)tri[o + 45];\n" +
        "            int shaded = frag(texAtlas, texDesc, normalAtlas, normalDesc, uniforms, texId, norId, baseClr, lv, sv, u, v, invZ, nx, ny, nz, wx, wy, wz);\n" +
        "            if (shaded == -2) continue;\n" +
        "            best = invZ;\n" +
        "            bestColor = shaded;\n" +
        "        }\n" +
        "        depth[pixIndex] = best;\n" +
        "        pixels[pixIndex] = bestColor;\n" +
        "    }\n" +
        "}";

}
