package hyolib;

import java.util.HashMap;

/**
 * Compiled/cached pixel shader handle for the OpenCL rasterizer.
 *
 * Create once with Engine.compilePixelShader(...), then bind it per object with
 * Engine.bindPixelShader(shader). Uniform setters are cheap and may be called
 * before binding/drawing.
 */
public final class PixelShader {
    private final String source;
    private final HashMap<String, Uniform> uniforms = new HashMap<String, Uniform>();
    private float[] uniformData = new float[64];
    private boolean uniformsDirty = true;

    static final class Uniform {
        final int offset;
        final int size;
        final boolean integer;
        Uniform(int offset, int size, boolean integer) {
            this.offset = offset;
            this.size = size;
            this.integer = integer;
        }
    }

    public PixelShader(String source) {
        this.source = source;
    }

    public PixelShader(String source, String[] names, int[] offsets, int[] sizes, boolean[] integers) {
        this.source = source;
        if (names != null) {
            for (int i = 0; i < names.length; i++) {
                uniforms.put(names[i], new Uniform(offsets[i], sizes[i], integers[i]));
            }
        }
    }

    public String getSource() {
        return source;
    }

    public boolean hasUniform(String name) {
        return uniforms.containsKey(name);
    }

    public PixelShader setUniform(String name, float v) { return setFloat(name, v); }
    public PixelShader setUniform(String name, int v) { return setInt(name, v); }
    public PixelShader setUniform(String name, float x, float y) { return setVec2(name, x, y); }
    public PixelShader setUniform(String name, float x, float y, float z) { return setVec3(name, x, y, z); }
    public PixelShader setUniform(String name, float x, float y, float z, float w) { return setVec4(name, x, y, z, w); }

    public PixelShader setFloat(String name, float v) {
        Uniform u = require(name, 1);
        uniformData[u.offset] = v;
        uniformsDirty = true;
        return this;
    }

    public PixelShader setInt(String name, int v) {
        Uniform u = require(name, 1);
        uniformData[u.offset] = (float)v;
        uniformsDirty = true;
        return this;
    }

    public PixelShader setVec2(String name, float x, float y) {
        Uniform u = require(name, 2);
        uniformData[u.offset + 0] = x;
        uniformData[u.offset + 1] = y;
        uniformsDirty = true;
        return this;
    }

    public PixelShader setVec3(String name, float x, float y, float z) {
        Uniform u = require(name, 3);
        uniformData[u.offset + 0] = x;
        uniformData[u.offset + 1] = y;
        uniformData[u.offset + 2] = z;
        uniformsDirty = true;
        return this;
    }

    public PixelShader setVec4(String name, float x, float y, float z, float w) {
        Uniform u = require(name, 4);
        uniformData[u.offset + 0] = x;
        uniformData[u.offset + 1] = y;
        uniformData[u.offset + 2] = z;
        uniformData[u.offset + 3] = w;
        uniformsDirty = true;
        return this;
    }

    private Uniform require(String name, int minSize) {
        Uniform u = uniforms.get(name);
        if (u == null) throw new IllegalArgumentException("Unknown pixel shader uniform: " + name);
        if (u.size < minSize) throw new IllegalArgumentException("Uniform '" + name + "' is too small");
        ensureUniformCapacity(u.offset + minSize);
        return u;
    }

    private void ensureUniformCapacity(int needed) {
        if (uniformData.length >= needed) return;
        int n = uniformData.length;
        while (n < needed) n *= 2;
        float[] next = new float[n];
        System.arraycopy(uniformData, 0, next, 0, uniformData.length);
        uniformData = next;
        uniformsDirty = true;
    }

    public float[] getUniformData() {
        return uniformData;
    }

    public int getUniformFloatCount() {
        int max = 1;
        for (Uniform u : uniforms.values()) {
            int end = u.offset + u.size;
            if (end > max) max = end;
        }
        return max;
    }

    public boolean isUniformsDirty() {
        return uniformsDirty;
    }

    public void markUniformsClean() {
        uniformsDirty = false;
    }

    public void markUniformsDirty() {
        uniformsDirty = true;
    }
}
