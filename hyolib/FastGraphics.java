package hyolib;

import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Arrays;

import hyolib.opencl.GpuTriangleRenderer;

public class FastGraphics {
    /** Prints CPU/GPU/blit frame timing every profileInterval frames. */
    public static boolean printFrameStats = false;
    public static int profileInterval = 60;
    private static long profileFrameCounter = 0;

    /**
     * true: fillTriangle calls are batched and rendered on GPU during flush().
     * false: original CPU rasterizer path.
     */
    public static boolean useGpuRasterizer = true;

    /**
     * true: skip clockwise/back-facing screen triangles.
     * Set false to debug winding/clipping/culling problems.
     */
    public static boolean cullBackfaces = true;

    private BufferedImage buf;
    private BufferedImage fbuf;
    private int[] pixels;
    private int[] tex, normal;
    private int texWidth, texHeight, normalWidth, normalHeight;
    private float[] depth;
    private int width, height;

    private final GpuTriangleRenderer gpu = new GpuTriangleRenderer();
    private boolean gpuFrameActive = false;
    private boolean cpuFallbackThisFrame = false;
    private boolean cpuBuffersClearedThisFrame = false;
    private PixelShader boundPixelShader = null;

    /** paintComponent()에서 호출 */
    public void init(Graphics g, int compW, int compH) {
        Rectangle clip = g.getClipBounds();
        int w = clip != null ? clip.width : compW;
        int h = clip != null ? clip.height : compH;
        w = compW;
        h = compH;
        if (buf == null || w != width || h != height) {
            width = w;
            height = h;
            System.out.println(w + " : " + h);
            buf = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            pixels = ((DataBufferInt) buf.getRaster().getDataBuffer()).getData();
            depth = new float[w * h];
        }
        // fbuf is only needed when frontFramebuffer()/frontFlush() is used.
        // Do not allocate/resize it on every normal render path.
        if (fbuf != null && (width != fbuf.getWidth() || height != fbuf.getHeight())) {
            fbuf = null;
        }

        gpuFrameActive = false;
        cpuFallbackThisFrame = false;
        cpuBuffersClearedThisFrame = false;
        if (useGpuRasterizer) {
            gpu.beginFrame(width, height);
            gpuFrameActive = gpu.isAvailable();
        }

        // CPU rasterizer needs a cleared framebuffer/depth buffer.
        // GPU rasterizer overwrites the whole framebuffer in the render kernel,
        // so clearing these Java arrays here only wastes time.
        if (!gpuFrameActive) {
            clearCpuBuffersIfNeeded();
        }
    }

    public void setTex(int[] col, int w, int h) {
        tex = col;
        texWidth = w;
        texHeight = h;
        gpu.setTexture(col, w, h);
    }

    public void setNormal(int[] normal, int w, int h) {
        this.normal = normal;
        this.normalWidth = w;
        this.normalHeight = h;
        gpu.setNormal(normal, w, h);
    }

    /**
     * Compiles an inline OpenCL pixel shader named frag and returns a reusable handle.
     * Compile is slow; bindPixelShader(PixelShader) is the cheap per-object call.
     */
    public PixelShader compilePixelShader(String code) {
        return gpu.compilePixelShader(code);
    }

    /**
     * Convenience path: compiles once through the internal cache and binds immediately.
     */
    public void bindPixelShader(String code) {
        bindPixelShader(compilePixelShader(code));
    }

    /**
     * Binds a compiled shader. If triangles are already queued for the previous shader,
     * they are rendered into the persistent GPU framebuffer first without CPU readback.
     * This implements shader-batch rendering.
     */
    public void bindPixelShader(PixelShader shader) {
        if (shader == null) return;
        if (shader == boundPixelShader) return;
        if (useGpuRasterizer && gpuFrameActive && !cpuFallbackThisFrame && gpu.getTriangleCount() > 0) {
            if (!gpu.renderPendingNoRead(pixels)) {
                cpuFallbackThisFrame = true;
                clearCpuBuffersIfNeeded();
            }
        }
        gpu.setPixelShader(shader);
        boundPixelShader = shader;
    }

    public void fillTriangle(
            int x1, int y1, double z1,
            int x2, int y2, double z2,
            int x3, int y3, double z3,
            int argb, Vertex v1, Vertex v2, Vertex v3, int unused
    ) {
        if (useGpuRasterizer && gpuFrameActive && !cpuFallbackThisFrame) {
            if (queueGpuTriangle(x1, y1, z1, x2, y2, z2, x3, y3, z3, argb, v1, v2, v3)) {
                return;
            }
            // Should rarely happen. Keep image correct by falling back for this frame.
            cpuFallbackThisFrame = true;
            clearCpuBuffersIfNeeded();
        }
        clearCpuBuffersIfNeeded();
        fillTriangleCPU(x1, y1, z1, x2, y2, z2, x3, y3, z3, argb, v1, v2, v3, unused);
    }

    private void clearCpuBuffersIfNeeded() {
        if (cpuBuffersClearedThisFrame) return;
        Arrays.fill(pixels, 0);
        Arrays.fill(depth, Float.NEGATIVE_INFINITY);
        cpuBuffersClearedThisFrame = true;
    }

    private boolean queueGpuTriangle(
            int x1, int y1, double z1,
            int x2, int y2, double z2,
            int x3, int y3, double z3,
            int argb, Vertex v1, Vertex v2, Vertex v3
    ) {
        int signedArea = (x2 - x1) * (y3 - y1) - (y2 - y1) * (x3 - x1);
        if (cullBackfaces && signedArea <= 0) return true;

        int minX = Math.max(0, Math.min(Math.min(x1, x2), x3));
        int maxX = Math.min(width - 1, Math.max(Math.max(x1, x2), x3));
        int minY = Math.max(0, Math.min(Math.min(y1, y2), y3));
        int maxY = Math.min(height - 1, Math.max(Math.max(y1, y2), y3));
        if (minX > maxX || minY > maxY) return true;

        double det = (x2 - x1) * (double) (y3 - y1)
                - (x3 - x1) * (double) (y2 - y1);
        if (det == 0.0) return true;

        double invD = 1.0 / det;

        double iz1 = 1.0 / z1;
        double iz2 = 1.0 / z2;
        double iz3 = 1.0 / z3;

        double l1 = v1.diffuse, l2 = v2.diffuse, l3 = v3.diffuse;
        double aL = ((l2 - l1) * (y3 - y1) - (l3 - l1) * (y2 - y1)) * invD;
        double bL = ((x2 - x1) * (l3 - l1) - (x3 - x1) * (l2 - l1)) * invD;
        double cL = l1 - aL * x1 - bL * y1;

        double s1 = v1.specular, s2 = v2.specular, s3 = v3.specular;
        double aS = ((s2 - s1) * (y3 - y1) - (s3 - s1) * (y2 - y1)) * invD;
        double bS = ((x2 - x1) * (s3 - s1) - (x3 - x1) * (s2 - s1)) * invD;
        double cS = s1 - aS * x1 - bS * y1;

        double u1z = v1.uv.getX() * iz1;
        double u2z = v2.uv.getX() * iz2;
        double u3z = v3.uv.getX() * iz3;
        double aU = ((u2z - u1z) * (y3 - y1) - (u3z - u1z) * (y2 - y1)) * invD;
        double bU = ((x2 - x1) * (u3z - u1z) - (x3 - x1) * (u2z - u1z)) * invD;
        double cU = u1z - aU * x1 - bU * y1;

        double v1z = v1.uv.getY() * iz1;
        double v2z = v2.uv.getY() * iz2;
        double v3z = v3.uv.getY() * iz3;
        double aV = ((v2z - v1z) * (y3 - y1) - (v3z - v1z) * (y2 - y1)) * invD;
        double bV = ((x2 - x1) * (v3z - v1z) - (x3 - x1) * (v2z - v1z)) * invD;
        double cV = v1z - aV * x1 - bV * y1;

        double aIZ = ((iz2 - iz1) * (y3 - y1) - (iz3 - iz1) * (y2 - y1)) * invD;
        double bIZ = ((x2 - x1) * (iz3 - iz1) - (x3 - x1) * (iz2 - iz1)) * invD;
        double cIZ = iz1 - aIZ * x1 - bIZ * y1;

        Vector3d n1 = v1.shaderNormal != null ? v1.shaderNormal : v1.n;
        Vector3d n2 = v2.shaderNormal != null ? v2.shaderNormal : v2.n;
        Vector3d n3 = v3.shaderNormal != null ? v3.shaderNormal : v3.n;
        if (n1 == null) n1 = new Vector3d(0, 0, 1);
        if (n2 == null) n2 = new Vector3d(0, 0, 1);
        if (n3 == null) n3 = new Vector3d(0, 0, 1);

        double n1xz = n1.getX() * iz1;
        double n2xz = n2.getX() * iz2;
        double n3xz = n3.getX() * iz3;
        double aNX = ((n2xz - n1xz) * (y3 - y1) - (n3xz - n1xz) * (y2 - y1)) * invD;
        double bNX = ((x2 - x1) * (n3xz - n1xz) - (x3 - x1) * (n2xz - n1xz)) * invD;
        double cNX = n1xz - aNX * x1 - bNX * y1;

        double n1yz = n1.getY() * iz1;
        double n2yz = n2.getY() * iz2;
        double n3yz = n3.getY() * iz3;
        double aNY = ((n2yz - n1yz) * (y3 - y1) - (n3yz - n1yz) * (y2 - y1)) * invD;
        double bNY = ((x2 - x1) * (n3yz - n1yz) - (x3 - x1) * (n2yz - n1yz)) * invD;
        double cNY = n1yz - aNY * x1 - bNY * y1;

        double n1zz = n1.getZ() * iz1;
        double n2zz = n2.getZ() * iz2;
        double n3zz = n3.getZ() * iz3;
        double aNZ = ((n2zz - n1zz) * (y3 - y1) - (n3zz - n1zz) * (y2 - y1)) * invD;
        double bNZ = ((x2 - x1) * (n3zz - n1zz) - (x3 - x1) * (n2zz - n1zz)) * invD;
        double cNZ = n1zz - aNZ * x1 - bNZ * y1;

        Vector3d w1p = v1.shaderWorldPos != null ? v1.shaderWorldPos : v1.v;
        Vector3d w2p = v2.shaderWorldPos != null ? v2.shaderWorldPos : v2.v;
        Vector3d w3p = v3.shaderWorldPos != null ? v3.shaderWorldPos : v3.v;

        double w1xz = w1p.getX() * iz1;
        double w2xz = w2p.getX() * iz2;
        double w3xz = w3p.getX() * iz3;
        double aWX = ((w2xz - w1xz) * (y3 - y1) - (w3xz - w1xz) * (y2 - y1)) * invD;
        double bWX = ((x2 - x1) * (w3xz - w1xz) - (x3 - x1) * (w2xz - w1xz)) * invD;
        double cWX = w1xz - aWX * x1 - bWX * y1;

        double w1yz = w1p.getY() * iz1;
        double w2yz = w2p.getY() * iz2;
        double w3yz = w3p.getY() * iz3;
        double aWY = ((w2yz - w1yz) * (y3 - y1) - (w3yz - w1yz) * (y2 - y1)) * invD;
        double bWY = ((x2 - x1) * (w3yz - w1yz) - (x3 - x1) * (w2yz - w1yz)) * invD;
        double cWY = w1yz - aWY * x1 - bWY * y1;

        double w1zz = w1p.getZ() * iz1;
        double w2zz = w2p.getZ() * iz2;
        double w3zz = w3p.getZ() * iz3;
        double aWZ = ((w2zz - w1zz) * (y3 - y1) - (w3zz - w1zz) * (y2 - y1)) * invD;
        double bWZ = ((x2 - x1) * (w3zz - w1zz) - (x3 - x1) * (w2zz - w1zz)) * invD;
        double cWZ = w1zz - aWZ * x1 - bWZ * y1;

        // Store plane constants relative to the triangle bounding-box origin.
        // This avoids precision loss in the OpenCL float kernel for huge/screen-covering
        // triangles, where c = v - a*x - b*y can become badly rounded.
        double cIZ0 = cIZ + aIZ * minX + bIZ * minY;
        double cL0  = cL  + aL  * minX + bL  * minY;
        double cS0  = cS  + aS  * minX + bS  * minY;
        double cU0  = cU  + aU  * minX + bU  * minY;
        double cV0  = cV  + aV  * minX + bV  * minY;
        double cNX0 = cNX + aNX * minX + bNX * minY;
        double cNY0 = cNY + aNY * minX + bNY * minY;
        double cNZ0 = cNZ + aNZ * minX + bNZ * minY;
        double cWX0 = cWX + aWX * minX + bWX * minY;
        double cWY0 = cWY + aWY * minX + bWY * minY;
        double cWZ0 = cWZ + aWZ * minX + bWZ * minY;

        gpu.queueTriangle(minX, minY, maxX, maxY,
                x1, y1, x2, y2, x3, y3,
                (float) aIZ, (float) bIZ, (float) cIZ0,
                (float) aL, (float) bL, (float) cL0,
                (float) aS, (float) bS, (float) cS0,
                (float) aU, (float) bU, (float) cU0,
                (float) aV, (float) bV, (float) cV0,
                (float) aNX, (float) bNX, (float) cNX0,
                (float) aNY, (float) bNY, (float) cNY0,
                (float) aNZ, (float) bNZ, (float) cNZ0,
                (float) aWX, (float) bWX, (float) cWX0,
                (float) aWY, (float) bWY, (float) cWY0,
                (float) aWZ, (float) bWZ, (float) cWZ0,
                argb);
        return true;
    }

    private void fillTriangleCPU(
            int x1, int y1, double z1,
            int x2, int y2, double z2,
            int x3, int y3, double z3,
            int argb, Vertex v1, Vertex v2, Vertex v3, int unused
    ) {
        int signedArea = (x2 - x1) * (y3 - y1) - (y2 - y1) * (x3 - x1);
        if (cullBackfaces && signedArea <= 0) return;

        int minY = Math.max(0, Math.min(Math.min(y1, y2), y3));
        int maxY = Math.min(height - 1, Math.max(Math.max(y1, y2), y3));
        if (minY > maxY) return;

        double det = (x2 - x1) * (double) (y3 - y1)
                - (x3 - x1) * (double) (y2 - y1);
        if (det == 0) return;

        double invD = 1.0 / det;

        double iz1 = 1.0 / z1;
        double iz2 = 1.0 / z2;
        double iz3 = 1.0 / z3;

        double l1 = v1.diffuse, l2 = v2.diffuse, l3 = v3.diffuse;
        double aL = ((l2 - l1) * (y3 - y1) - (l3 - l1) * (y2 - y1)) * invD;
        double bL = ((x2 - x1) * (l3 - l1) - (x3 - x1) * (l2 - l1)) * invD;
        double cL = l1 - aL * x1 - bL * y1;

        double s1 = v1.specular, s2 = v2.specular, s3 = v3.specular;
        double aS = ((s2 - s1) * (y3 - y1) - (s3 - s1) * (y2 - y1)) * invD;
        double bS = ((x2 - x1) * (s3 - s1) - (x3 - x1) * (s2 - s1)) * invD;
        double cS = s1 - aS * x1 - bS * y1;

        double u1z = v1.uv.getX() * iz1;
        double u2z = v2.uv.getX() * iz2;
        double u3z = v3.uv.getX() * iz3;
        double aU = ((u2z - u1z) * (y3 - y1) - (u3z - u1z) * (y2 - y1)) * invD;
        double bU = ((x2 - x1) * (u3z - u1z) - (x3 - x1) * (u2z - u1z)) * invD;
        double cU = u1z - aU * x1 - bU * y1;

        double v1z = v1.uv.getY() * iz1;
        double v2z = v2.uv.getY() * iz2;
        double v3z = v3.uv.getY() * iz3;
        double aV = ((v2z - v1z) * (y3 - y1) - (v3z - v1z) * (y2 - y1)) * invD;
        double bV = ((x2 - x1) * (v3z - v1z) - (x3 - x1) * (v2z - v1z)) * invD;
        double cV = v1z - aV * x1 - bV * y1;

        double aIZ = ((iz2 - iz1) * (y3 - y1) - (iz3 - iz1) * (y2 - y1)) * invD;
        double bIZ = ((x2 - x1) * (iz3 - iz1) - (x3 - x1) * (iz2 - iz1)) * invD;
        double cIZ = iz1 - aIZ * x1 - bIZ * y1;

        boolean hasTex = tex != null;
        boolean hasNormal = normal != null;

        for (int y = minY; y <= maxY; y++) {
            double left = Double.POSITIVE_INFINITY;
            double right = Double.NEGATIVE_INFINITY;

            if ((y1 <= y && y < y2) || (y2 <= y && y < y1)) {
                double t = (y - y1) / (double) (y2 - y1);
                double x = x1 + t * (x2 - x1);
                if (x < left) left = x;
                if (x > right) right = x;
            }
            if ((y2 <= y && y < y3) || (y3 <= y && y < y2)) {
                double t = (y - y2) / (double) (y3 - y2);
                double x = x2 + t * (x3 - x2);
                if (x < left) left = x;
                if (x > right) right = x;
            }
            if ((y3 <= y && y < y1) || (y1 <= y && y < y3)) {
                double t = (y - y3) / (double) (y1 - y3);
                double x = x3 + t * (x1 - x3);
                if (x < left) left = x;
                if (x > right) right = x;
            }

            if (left > right) continue;

            int xStart = (int) Math.ceil(left);
            int xEnd = (int) Math.floor(right);

            if (xStart < 0) xStart = 0;
            if (xEnd >= width) xEnd = width - 1;
            if (xStart > xEnd) continue;

            int base = y * width;

            double invZ = aIZ * xStart + bIZ * y + cIZ;
            double lv = aL * xStart + bL * y + cL;
            double sv = aS * xStart + bS * y + cS;
            double uz = aU * xStart + bU * y + cU;
            double vz = aV * xStart + bV * y + cV;

            for (int x = xStart; x <= xEnd; x++) {
                int idx = base + x;

                if (invZ > depth[idx]) {
                    depth[idx] = (float) invZ;

                    double u = uz / invZ;
                    double v = vz / invZ;

                    if (u < 0) u = 0;
                    else if (u > 0.999) u = 0.999;
                    if (v < 0) v = 0;
                    else if (v > 0.999) v = 0.999;

                    int clr = 0xFFFFFFFF;
                    int nclr = 0xFFFFFFFF;

                    if (hasTex) clr = tex[(int) (u * texWidth) + (int) (v * texHeight) * texWidth];
                    if (hasNormal) nclr = normal[(int) (u * normalWidth) + (int) (v * normalHeight) * normalWidth];

                    int si = (int) sv;
                    int red = (clr >> 16) & 0xFF;
                    int green = (clr >> 8) & 0xFF;
                    int blue = clr & 0xFF;
                    int redN = (nclr >> 16) & 0xFF;
                    int greenN = (nclr >> 8) & 0xFF;
                    int blueN = nclr & 0xFF;
                    int alpha = (clr >> 24) & 0xFF;
                    int alphaP = clr >>> 24;

                    int ni = Math.min(255, redN + greenN + blueN);
                    si = (int) ((double) si * (double) (ni - 20) / 235D + (ni - 255) / 16D);

                    if (alphaP >= 100) {
                        int r = si + (int) (red * lv);
                        int g = si + (int) (green * lv);
                        int b = si + (int) (blue * lv);

                        if (r < 0) r = 0;
                        else if (r > 255) r = 255;
                        if (g < 0) g = 0;
                        else if (g > 255) g = 255;
                        if (b < 0) b = 0;
                        else if (b > 255) b = 255;

                        pixels[idx] = packARGB(alpha, r, g, b);
                    }
                }

                invZ += aIZ;
                lv += aL;
                sv += aS;
                uz += aU;
                vz += aV;
            }
        }
    }

    public static int packARGB(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    public int[] getRaster() {
        return pixels;
    }

    public Graphics getGraphics() {
        return buf.getGraphics();
    }

    public Graphics getFrontGraphics() {
        ensureFrontBuffer();
        return fbuf.getGraphics();
    }

    private void ensureFrontBuffer() {
        if (fbuf == null || width != fbuf.getWidth() || height != fbuf.getHeight()) {
            fbuf = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        }
    }

    /** 한 번에 화면에 출력 */
    public void flush(Graphics g, int width, int height) {
        long t0 = printFrameStats ? System.nanoTime() : 0L;

        if (useGpuRasterizer && gpuFrameActive && !cpuFallbackThisFrame) {
            if (gpu.getTriangleCount() <= 0 && !gpu.hasRenderedThisFrame()) {
                // No GPU kernel will run, so explicitly clear the previous image.
                Arrays.fill(pixels, 0);
            }
            else if (!gpu.render(pixels)) {
                System.err.println("GPU render failed. Existing CPU path remains available with FastGraphics.useGpuRasterizer=false.");
            }
        }

        long t1 = printFrameStats ? System.nanoTime() : 0L;
        if (width == this.width && height == this.height) {
            g.drawImage(buf, 0, 0, null);
        }
        else {
            g.drawImage(buf, 0, 0, width, height, null);
        }
        long t2 = printFrameStats ? System.nanoTime() : 0L;

        if (printFrameStats) {
            profileFrameCounter++;
            int interval = profileInterval <= 0 ? 60 : profileInterval;
            if (profileFrameCounter % interval == 0) {
                double gpuFlushMs = (t1 - t0) / 1_000_000.0;
                double blitMs = (t2 - t1) / 1_000_000.0;
                double totalMs = (t2 - t0) / 1_000_000.0;
                Engine.printAndResetFrameProfile();
                System.out.printf(
                    "[hyolib FRAME] gpuFlush=%.3fms blit=%.3fms flushTotal=%.3fms%n",
                    gpuFlushMs, blitMs, totalMs
                );
            }
        }
    }

    public void frontFlush(Graphics g, int width, int height) {
        ensureFrontBuffer();
        if (width == this.width && height == this.height) {
            g.drawImage(fbuf, 0, 0, null);
        }
        else {
            g.drawImage(fbuf, 0, 0, width, height, null);
        }
    }
}
