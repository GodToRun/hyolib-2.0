package hyolib;

import java.awt.Canvas;
import java.awt.Color;
import java.awt.Graphics;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;

import javax.imageio.ImageIO;

import Jama.Matrix;
import hyolib.opencl.GpuVertexTransformer;
import hyolib.gpu.EngineGpu;

public class Engine {
    /** Prints CPU-side render timings every profileInterval frames. */
    public static boolean printFrameStats = true;
    public static int profileInterval = 60;

    // Aggregated per displayed frame. Engine.draw() may be called many times per frame
    // for different objects, so printing inside each draw() was noisy and misleading.
    private static long profileVertices = 0;
    private static long profileSourceTris = 0;
    private static long profileVertexNs = 0;
    private static long profileClipSubmitNs = 0;
    private static long profileDrawNs = 0;
    private static int profileDrawCalls = 0;
    
    private int w, h;
    
    public void setSize(int w, int h) {
    	this.w = w;
    	this.h = h;
    }

    static void addFrameProfile(int vertices, int sourceTris, long vertexNs, long clipSubmitNs, long drawNs) {
        if (!printFrameStats) return;
        profileVertices += vertices;
        profileSourceTris += sourceTris;
        profileVertexNs += vertexNs;
        profileClipSubmitNs += clipSubmitNs;
        profileDrawNs += drawNs;
        profileDrawCalls++;
    }

    public static void printAndResetFrameProfile() {
        if (!printFrameStats) return;
        int interval = profileInterval <= 0 ? 60 : profileInterval;
        System.out.printf(
            "[hyolib CPU avg] frames=%d draws/frame=%.1f vertices/frame=%.1f sourceTris/frame=%.1f vertexProject=%.3fms clipSubmit=%.3fms drawTotal=%.3fms%n",
            interval,
            profileDrawCalls / (double) interval,
            profileVertices / (double) interval,
            profileSourceTris / (double) interval,
            profileVertexNs / 1_000_000.0 / interval,
            profileClipSubmitNs / 1_000_000.0 / interval,
            profileDrawNs / 1_000_000.0 / interval
        );
        profileVertices = 0;
        profileSourceTris = 0;
        profileVertexNs = 0;
        profileClipSubmitNs = 0;
        profileDrawNs = 0;
        profileDrawCalls = 0;
    }

    public static boolean useLWJGL = false;
    public static Canvas lwjglPWCanvas;

    Vector3d camPos, camRot;
    ArrayList<Vertex> vertices;
    ArrayList<Integer> inds;
    FastGraphics fg = null;

    /**
     * New GPU pipeline branch. Default is true, but Stage-1 is conservative:
     * EngineGpu may decline a draw and the legacy path below is used automatically.
     */
    public static boolean useGpuPipeline = true;
    private final EngineGpu gpuPipeline = new EngineGpu();

    /** Stage-1 GPU vertex shader: model/world/view transform on GPU, CPU clipping unchanged. */
    public static boolean useGpuVertexShaderStage = true;
    /**
     * Stage-3: keep this false for the new shader pipeline.
     * When false, GPU vertex path does NOT recompute old CPU diffuse/specular per vertex.
     * This removes the remaining per-vertex CPU lighting loop.
     * Turn true only for legacy shaders that still depend on frag(... light, spec ...).
     */
    public static boolean useLegacyCpuVertexLighting = false;
    private final GpuVertexTransformer gpuVertexTransformer = new GpuVertexTransformer();
    private PixelShader activePixelShader;

    private boolean boundsDirty = true;
    private Vector3d localBoundCenter = new Vector3d(0, 0, 0);
    private double localBoundRadius = 0.0;

    Vector3d lightDir;
    Vector3d lightPos;
    private long startNano = System.nanoTime();
    Vector3d translate;
    Vector3d rotate;
    Vector3d scale;

    double fov, specRadius, specular, ambient;

    public static final int IDENTITY_ROTATE = 0B1;
    public static final int IDENTITY_TRANSLATE = 0B10;
    public static final int IDENTITY_VERTICES = 0B100;
    public static final int IDENTITY_INDICES = 0B1000;
    public static final int IDENTITY_SCALE = 0B10000;
    public static final int IDENTITY_SPECRADIUS = 0B100000;
    public static final int IDENTITY_SPECULAR = 0B1000000;
    public static final int IDENTITY_AMBIENT = 0B10000000;
    public static final int IDENTITY_ALL = 0xFFFFFFFF;

    public float interval = 1f;

    double d, hfov;

    private Matrix camMatrixXY, camMatrixXZ, camMatrixYZ;
    private Matrix rotateXY, rotateXZ, rotateYZ;

    public Engine() {
        camPos = new Vector3d(0, 0, 0);
        camRot = new Vector3d(0, 0, 0);
        lightPos = new Vector3d(0, 0, 0);
    }
    private Vector3d rotateFast(Vector3d p, Matrix mXY, Matrix mXZ, Matrix mYZ) {
        double x = p.getX();
        double y = p.getY();
        double z = p.getZ();

        // Z rotation
        double x1 = mXY.get(0,0)*x + mXY.get(0,1)*y;
        double y1 = mXY.get(1,0)*x + mXY.get(1,1)*y;
        double z1 = z;

        // Y rotation
        double x2 = mXZ.get(0,0)*x1 + mXZ.get(0,2)*z1;
        double y2 = y1;
        double z2 = mXZ.get(2,0)*x1 + mXZ.get(2,2)*z1;

        // X rotation
        double x3 = x2;
        double y3 = mYZ.get(1,1)*y2 + mYZ.get(1,2)*z2;
        double z3 = mYZ.get(2,1)*y2 + mYZ.get(2,2)*z2;

        return new Vector3d(x3, y3, z3);
    }
    public void init(double fov) {
        this.fov = fov;

        fg = new FastGraphics();

        camPos = new Vector3d(0, 0, 0);
        camRot = new Vector3d(0, 0, 0);
        lightPos = new Vector3d(0, 0, 0);
        startNano = System.nanoTime();

        identity(IDENTITY_ALL);

        hfov = 2 * Math.atan(Math.tan(fov / 2) * 720.0 / 480.0);
        d = 1.0 / Math.tan(hfov / 2.0);

        refreshRotateMatrix();
        refreshCamMatrix();
    }

    private void refreshRotateMatrix() {
        Vector3d theta = rotate;

        double tx = theta.getX();
        double ty = theta.getY();
        double tz = theta.getZ();

        rotateXY = new Matrix(new double[][] {
            { Math.cos(tz), -Math.sin(tz), 0 },
            { Math.sin(tz),  Math.cos(tz), 0 },
            { 0,             0,            1 }
        });

        rotateXZ = new Matrix(new double[][] {
            { Math.cos(ty), 0, Math.sin(ty) },
            { 0,            1, 0            },
            { -Math.sin(ty),0, Math.cos(ty) }
        });

        rotateYZ = new Matrix(new double[][] {
            { 1, 0,            0             },
            { 0, Math.cos(tx), -Math.sin(tx) },
            { 0, Math.sin(tx),  Math.cos(tx) }
        });
    }

    private void refreshCamMatrix() {
        Vector3d theta = Vector3d.scala(camRot, -1);

        double tx = theta.getX();
        double ty = theta.getY();
        double tz = theta.getZ();

        camMatrixXY = new Matrix(new double[][] {
            { Math.cos(tz), -Math.sin(tz), 0 },
            { Math.sin(tz),  Math.cos(tz), 0 },
            { 0,             0,            1 }
        });

        camMatrixXZ = new Matrix(new double[][] {
            { Math.cos(ty), 0, Math.sin(ty) },
            { 0,            1, 0            },
            { -Math.sin(ty),0, Math.cos(ty) }
        });

        camMatrixYZ = new Matrix(new double[][] {
            { 1, 0,            0             },
            { 0, Math.cos(tx), -Math.sin(tx) },
            { 0, Math.sin(tx),  Math.cos(tx) }
        });
    }

    public void camPos(Vector3d camPos) {
        this.camPos = camPos;
    }

    public void camRot(Vector3d camRot) {
        this.camRot = camRot;
        refreshCamMatrix();
    }

    public void lightDir(Vector3d v) {
        lightDir = v;
    }

    public void lightPos(Vector3d v) {
        lightPos = v;
    }

    private void applyEngineUniforms(PixelShader shader) {
        if (shader == null) return;

        try {
            if (camPos != null) {
                shader.setUniform("cameraPos",
                    (float)camPos.getX(),
                    (float)camPos.getY(),
                    (float)camPos.getZ());
            }

            if (lightDir != null) {
                shader.setUniform("lightDir",
                    (float)lightDir.getX(),
                    (float)lightDir.getY(),
                    (float)lightDir.getZ());
            }

            if (lightPos != null) {
                shader.setUniform("lightPos",
                    (float)lightPos.getX(),
                    (float)lightPos.getY(),
                    (float)lightPos.getZ());
            }

            float time = (float)((System.nanoTime() - startNano) / 1000000000.0);
            shader.setUniform("time", time);
            shader.setUniform("screenWidth", (float)(w * interval));
            shader.setUniform("screenHeight", (float)(h * interval));
        }
        catch (Throwable ignored) {
            // setUniform may reject a name that the current shader does not declare.
            // Built-in uniforms are optional, so silently ignore absent ones.
        }
    }

    public void identity(int mode) {
        if ((mode & IDENTITY_ROTATE) != 0) {
            rotate = new Vector3d(0, 0, 0);
            refreshRotateMatrix();
        }

        if ((mode & IDENTITY_TRANSLATE) != 0) {
            translate = new Vector3d(0, 0, 0);
        }

        if ((mode & IDENTITY_SCALE) != 0) {
            scale = new Vector3d(1, 1, 1);
        }

        if ((mode & IDENTITY_VERTICES) != 0) {
            vertices = new ArrayList<Vertex>();
            boundsDirty = true;
        }

        if ((mode & IDENTITY_INDICES) != 0) {
            inds = new ArrayList<Integer>();
        }

        if ((mode & IDENTITY_SPECRADIUS) != 0) {
            specRadius(1D / 10D);
        }

        if ((mode & IDENTITY_SPECULAR) != 0) {
            specular(200);
        }

        if ((mode & IDENTITY_AMBIENT) != 0) {
            ambient(0.25D);
        }
    }

    public void linkVertices(ArrayList<Vertex> tb) {
        vertices = tb;
        boundsDirty = true;
    }

    public void linkIndices(ArrayList<Integer> tb) {
        inds = tb;
    }

    public void useGpuPipeline(boolean enabled) {
        useGpuPipeline = enabled;
    }

    public boolean isGpuPipelineEnabled() {
        return useGpuPipeline;
    }

    public EngineGpu gpuPipeline() {
        return gpuPipeline;
    }

    public ArrayList<Vertex> currentVerticesForGpu() {
        return vertices;
    }

    public ArrayList<Integer> currentIndicesForGpu() {
        return inds;
    }

    public void markGpuMeshDirty() {
        if (gpuPipeline != null) gpuPipeline.markMeshDirty(vertices);
    }

    public void clearGpuMeshCache() {
        if (gpuPipeline != null) gpuPipeline.clearMeshCache();
    }

    public Vector3d gpuScale() { return scale; }
    public Vector3d gpuTranslate() { return translate; }
    public Vector3d gpuCamPos() { return camPos; }
    public Matrix gpuRotateXY() { return rotateXY; }
    public Matrix gpuRotateXZ() { return rotateXZ; }
    public Matrix gpuRotateYZ() { return rotateYZ; }
    public Matrix gpuCamXY() { return camMatrixXY; }
    public Matrix gpuCamXZ() { return camMatrixXZ; }
    public Matrix gpuCamYZ() { return camMatrixYZ; }

    public void translate(double x, double y, double z) {
        translate = Vector3d.add(translate, new Vector3d(x, y, z));
    }

    public void rotate(double x, double y, double z) {
        rotate = Vector3d.add(rotate, new Vector3d(x, y, z));
        refreshRotateMatrix();
    }

    public void scale(double x, double y, double z) {
        scale = Vector3d.multiply(scale, new Vector3d(x, y, z));
    }

    public void specRadius(double specRadius) {
        this.specRadius = specRadius;
    }

    public void specular(double specular) {
        this.specular = specular;
    }

    public void ambient(double ambient) {
        this.ambient = ambient;
    }

    public void bindTexture(int[] tex, int w, int h) {
        fg.setTex(tex, w, h);
    }

    public void bindNormal(int[] tex, int w, int h) {
        fg.setNormal(tex, w, h);
    }

    /**
     * Compiles an inline OpenCL pixel shader named frag and returns a reusable handle.
     * Compile is slow; do this during loading, not every frame.
     */
    public PixelShader compilePixelShader(String code) {
        return fg.compilePixelShader(code);
    }

    /**
     * Convenience path: compiles once through the internal cache and binds immediately.
     */
    /*public void bindPixelShader(String code) {
        PixelShader shader = compilePixelShader(code);
        bindPixelShader(shader);
    }*/

    /**
     * Fast path for per-object binding. Use a shader created by compilePixelShader(...).
     */
    public void bindPixelShader(PixelShader shader) {
        activePixelShader = shader;
        applyEngineUniforms(shader);
        fg.bindPixelShader(shader);
    }

    public Graphics framebuffer() {
        return fg.getGraphics();
    }

    public Graphics frontFramebuffer() {
        return fg.getFrontGraphics();
    }

    public static Texture loadTexture(String file) {
        try {
            BufferedImage img = ImageIO.read(new File(file));

            int w = img.getWidth();
            int h = img.getHeight();

            int[] col = new int[w * h];

            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) {
                    int clr = img.getRGB(x, h - y - 1);
                    col[x + y * w] = clr;
                }
            }

            return new Texture(col, w, h);
        }
        catch (IOException e) {
            e.printStackTrace();
        }

        return new Texture(new int[] {}, 0, 0);
    }

    public static Matrix rotateLegacy(Vector3d pivot, Vector3d pv, Matrix rotXY, Matrix rotXZ, Matrix rotYZ) {
        Matrix pos = new Matrix(new double[][] {
            { pv.getX() - pivot.getX() },
            { pv.getY() - pivot.getY() },
            { pv.getZ() - pivot.getZ() }
        });

        Matrix result = rotYZ.times(rotXZ.times(rotXY.times(pos)));

        result.set(0, 0, result.get(0, 0) + pivot.getX());
        result.set(1, 0, result.get(1, 0) + pivot.getY());
        result.set(2, 0, result.get(2, 0) + pivot.getZ());

        return result;
    }
    public static Matrix rotate(
            Vector3d pivot,
            Vector3d pv,
            Matrix rotXY,
            Matrix rotXZ,
            Matrix rotYZ
    ) {
        double px = pivot.getX();
        double py = pivot.getY();
        double pz = pivot.getZ();

        double x = pv.getX() - px;
        double y = pv.getY() - py;
        double z = pv.getZ() - pz;

        double x1 = rotXY.get(0, 0) * x + rotXY.get(0, 1) * y + rotXY.get(0, 2) * z;
        double y1 = rotXY.get(1, 0) * x + rotXY.get(1, 1) * y + rotXY.get(1, 2) * z;
        double z1 = rotXY.get(2, 0) * x + rotXY.get(2, 1) * y + rotXY.get(2, 2) * z;

        double x2 = rotXZ.get(0, 0) * x1 + rotXZ.get(0, 1) * y1 + rotXZ.get(0, 2) * z1;
        double y2 = rotXZ.get(1, 0) * x1 + rotXZ.get(1, 1) * y1 + rotXZ.get(1, 2) * z1;
        double z2 = rotXZ.get(2, 0) * x1 + rotXZ.get(2, 1) * y1 + rotXZ.get(2, 2) * z1;

        double x3 = rotYZ.get(0, 0) * x2 + rotYZ.get(0, 1) * y2 + rotYZ.get(0, 2) * z2;
        double y3 = rotYZ.get(1, 0) * x2 + rotYZ.get(1, 1) * y2 + rotYZ.get(1, 2) * z2;
        double z3 = rotYZ.get(2, 0) * x2 + rotYZ.get(2, 1) * y2 + rotYZ.get(2, 2) * z2;

        return new Matrix(new double[][] {
            { x3 + px },
            { y3 + py },
            { z3 + pz }
        });
    }
    public static Matrix rotate(Vector3d pivot, Vector3d pv, Vector3d theta) {

        double tx = theta.getX();
        double ty = theta.getY();
        double tz = theta.getZ();

        double cosZ = Math.cos(tz);
        double sinZ = Math.sin(tz);

        double cosY = Math.cos(ty);
        double sinY = Math.sin(ty);

        double cosX = Math.cos(tx);
        double sinX = Math.sin(tx);

        double x = pv.getX() - pivot.getX();
        double y = pv.getY() - pivot.getY();
        double z = pv.getZ() - pivot.getZ();

        // rotXY
        double x1 = cosZ * x - sinZ * y;
        double y1 = sinZ * x + cosZ * y;
        double z1 = z;

        // rotXZ
        double x2 = cosY * x1 + sinY * z1;
        double y2 = y1;
        double z2 = -sinY * x1 + cosY * z1;

        // rotYZ
        double x3 = x2;
        double y3 = cosX * y2 - sinX * z2;
        double z3 = sinX * y2 + cosX * z2;

        return new Matrix(new double[][] {
            { x3 + pivot.getX() },
            { y3 + pivot.getY() },
            { z3 + pivot.getZ() }
        });
    }
    public static Matrix rotateLegacy(Vector3d pivot, Vector3d pv, Vector3d theta) {
        double tx = theta.getX();
        double ty = theta.getY();
        double tz = theta.getZ();

        Matrix rotXY = new Matrix(new double[][] {
            { Math.cos(tz), -Math.sin(tz), 0 },
            { Math.sin(tz),  Math.cos(tz), 0 },
            { 0,             0,            1 }
        });

        Matrix rotXZ = new Matrix(new double[][] {
            { Math.cos(ty), 0, Math.sin(ty) },
            { 0,            1, 0            },
            { -Math.sin(ty),0, Math.cos(ty) }
        });

        Matrix rotYZ = new Matrix(new double[][] {
            { 1, 0,            0             },
            { 0, Math.cos(tx), -Math.sin(tx) },
            { 0, Math.sin(tx),  Math.cos(tx) }
        });

        return rotateLegacy(pivot, pv, rotXY, rotXZ, rotYZ);
    }

    public Vector3d project(Vector3d v) {
        Vector3d rot = Vector3d.multiply(v, scale);

        // Fast path: avoid Jama.Matrix allocation per vertex.
        if (rotate.getX() != 0 || rotate.getY() != 0 || rotate.getZ() != 0) {
            rot = rotateFast(rot, rotateXY, rotateXZ, rotateYZ);
        }

        rot.setX(rot.getX() + translate.getX());
        rot.setY(rot.getY() + translate.getY());
        rot.setZ(rot.getZ() + translate.getZ());

        return rot;
    }

    public Vector3d camProject(Vector3d project) {
        // Equivalent to rotate(camPos, project, camMatrix*) - camPos,
        // but without constructing Matrix objects.
        Vector3d rel = new Vector3d(
            project.getX() - camPos.getX(),
            project.getY() - camPos.getY(),
            project.getZ() - camPos.getZ()
        );
        return rotateFast(rel, camMatrixXY, camMatrixXZ, camMatrixYZ);
    }

    public Vector3d corePerspective(Vector3d camProject, Vector3d v) {
        double x = camProject.getX();
        double y = camProject.getY();
        double z = camProject.getZ();

        double screenW = w * interval;
        double screenH = h * interval;

        double aspect = screenW / screenH;
        double f = 1.0 / Math.tan(fov / 2.0);

        double ndcX = (x * f / aspect) / z;
        double ndcY = (y * f) / z;

        double sx = (ndcX + 1.0) * 0.5 * screenW;
        double sy = (1.0 - ndcY) * 0.5 * screenH;

        return new Vector3d(sx, sy, z);
    }

    Vector3d perspective(Vector3d worldPos, Vector3d viewPos, Vertex v) {
        Vector3d rp = corePerspective(viewPos, v.v);

        if (lightDir == null || v.n == null) {
            v.diffuse = 1.0;
            v.specular = 0.0;
            return rp;
        }

        Vector3d normal = v.n;

        if (rotate.getX() != 0 || rotate.getY() != 0 || rotate.getZ() != 0) {
            normal = rotateFast(v.n, rotateXY, rotateXZ, rotateYZ);
        }
        v.shaderNormal = normal;

        Vector3d l = Vector3d.scala(lightDir, -1);
        Vector3d nn = Vector3d.normalize(normal);

        double diffuse = Math.max(0, Vector3d.dot(nn, l));

        v.diffuse = Math.min(1, diffuse + ambient);

        if (diffuse > 0 && specular > 1) {
            Vector3d reflect = Vector3d.subtract(Vector3d.scala(nn, 2 * diffuse), l);

            double s = Vector3d.dot(
                Vector3d.normalize(Vector3d.subtract(camPos, worldPos)),
                reflect
            );

            s = Math.max(0, s);

            v.specular = specular * Math.pow(s, 1D / specRadius);
            v.specular *= diffuse;
        }
        else {
            v.specular = 0;
        }

        return rp;
    }

    public static int packARGB(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24)
             | ((r & 0xFF) << 16)
             | ((g & 0xFF) << 8)
             |  (b & 0xFF);
    }

    double sec = 0.0D;
    int draw;

    public boolean vsync(double dt) {
        draw++;
        sec += dt;

        if (sec >= 1D) {
            draw = 0;
            sec = 0;
        }

        return draw < 120;
    }

    public void initDraw(Graphics g) {
        fg.init(g, (int)(w * interval), (int)(h * interval));
    }

    public void line(Graphics g, Vector3d p1, Vector3d p2, int color) {
        Vector3d s1 = corePerspective(camProject(project(p1)), p1);
        Vector3d s2 = corePerspective(camProject(project(p2)), p2);

        g.setColor(new Color(color));
        g.drawLine((int)s1.getX(), (int)s1.getY(), (int)s2.getX(), (int)s2.getY());
    }

    void drawTriangle(Vertex v0, Vertex v1, Vertex v2, boolean clip) {
        double near = 0.1D;

        Vector3d w0 = project(v0.v);
        Vector3d w1 = project(v1.v);
        Vector3d w2 = project(v2.v);

        Vector3d c0 = camProject(w0);
        Vector3d c1 = camProject(w1);
        Vector3d c2 = camProject(w2);

        perspective(w0, c0, v0);
        perspective(w1, c1, v1);
        perspective(w2, c2, v2);

        Vertex cv0 = makeViewVertex(v0, c0, w0);
        Vertex cv1 = makeViewVertex(v1, c1, w1);
        Vertex cv2 = makeViewVertex(v2, c2, w2);

        double screenW = w * interval;
        double screenH = h * interval;
        double aspect = screenW / screenH;

        for (ClippedTriangle t : TriangleClipper.clipTriangle(
                near, fov, aspect, cv0, cv1, cv2)) {
            drawViewTriangle(t.vertices.get(0), t.vertices.get(1), t.vertices.get(2));
        }
    }

    private Vertex makeViewVertex(Vertex src, Vector3d viewPos, Vector3d worldPos) {
        Vertex v = new Vertex(viewPos, src.uv, src.n, src.col);
        v.shaderNormal = src.shaderNormal != null ? src.shaderNormal : src.n;
        v.shaderWorldPos = worldPos;

        v.diffuse = src.diffuse;
        v.specular = src.specular;

        return v;
    }

    private void drawViewTriangle(Vertex v0, Vertex v1, Vertex v2) {
        Vector3d rp0 = corePerspective(v0.v, v0.v);
        Vector3d rp1 = corePerspective(v1.v, v1.v);
        Vector3d rp2 = corePerspective(v2.v, v2.v);

        fg.fillTriangle(
            (int)rp0.getX(), (int)rp0.getY(), rp0.getZ(),
            (int)rp1.getX(), (int)rp1.getY(), rp1.getZ(),
            (int)rp2.getX(), (int)rp2.getY(), rp2.getZ(),
            0xFFFFFFFF,
            v0, v1, v2,
            0
        );
    }
    public void markBoundsDirty() {
        boundsDirty = true;
    }

    private void updateLocalBounds() {
        if (!boundsDirty) return;
        boundsDirty = false;

        if (vertices == null || vertices.size() == 0) {
            localBoundCenter = new Vector3d(0, 0, 0);
            localBoundRadius = 0.0;
            return;
        }

        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < vertices.size(); i++) {
            Vertex v = vertices.get(i);
            if (v == null || v.v == null) continue;
            Vector3d p = v.v;

            if (p.getX() < minX) minX = p.getX();
            if (p.getY() < minY) minY = p.getY();
            if (p.getZ() < minZ) minZ = p.getZ();

            if (p.getX() > maxX) maxX = p.getX();
            if (p.getY() > maxY) maxY = p.getY();
            if (p.getZ() > maxZ) maxZ = p.getZ();
        }

        if (minX == Double.POSITIVE_INFINITY) {
            localBoundCenter = new Vector3d(0, 0, 0);
            localBoundRadius = 0.0;
            return;
        }

        localBoundCenter = new Vector3d(
            (minX + maxX) * 0.5,
            (minY + maxY) * 0.5,
            (minZ + maxZ) * 0.5
        );

        double r2 = 0.0;

        for (int i = 0; i < vertices.size(); i++) {
            Vertex v = vertices.get(i);
            if (v == null || v.v == null) continue;
            Vector3d p = v.v;

            double dx = p.getX() - localBoundCenter.getX();
            double dy = p.getY() - localBoundCenter.getY();
            double dz = p.getZ() - localBoundCenter.getZ();

            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > r2) r2 = d2;
        }

        localBoundRadius = Math.sqrt(r2);
    }

    private boolean objectOutsideFrustum() {
        if (vertices == null || vertices.size() == 0) return false;
        if (w <= 0 || h <= 0 || fov <= 0.0) return false;

        updateLocalBounds();

        if (localBoundRadius <= 0.0) return false;

        double near = 0.1D;

        double screenW = w * interval;
        double screenH = h * interval;
        if (screenH == 0.0) return false;

        double aspect = screenW / screenH;
        double tanY = Math.tan(fov / 2.0);
        double tanX = tanY * aspect;

        Vector3d wc = project(localBoundCenter);
        Vector3d vc = camProject(wc);

        double x = vc.getX();
        double y = vc.getY();
        double z = vc.getZ();

        double maxScale = Math.max(
            Math.abs(scale.getX()),
            Math.max(Math.abs(scale.getY()), Math.abs(scale.getZ()))
        );

        double r = localBoundRadius * maxScale;

        if (z + r < near) return true;

        if (x + r < -z * tanX) return true;
        if (x - r >  z * tanX) return true;

        if (y + r < -z * tanY) return true;
        if (y - r >  z * tanY) return true;

        return false;
    }

    Vertex[] viewVertexCache;
    private int[] gpuTriangleVisible;

    private void applyLightingToTransformedVertex(Vertex v) {
        if (v == null) return;

        Vector3d worldPos = v.shaderWorldPos;
        Vector3d normal = v.shaderNormal != null ? v.shaderNormal : v.n;

        if (lightDir == null || normal == null || worldPos == null) {
            v.diffuse = 1.0;
            v.specular = 0.0;
            return;
        }

        Vector3d l = Vector3d.scala(lightDir, -1);
        Vector3d nn = Vector3d.normalize(normal);

        double diffuse = Math.max(0, Vector3d.dot(nn, l));
        v.diffuse = Math.min(1, diffuse + ambient);

        if (diffuse > 0 && specular > 1) {
            Vector3d reflect = Vector3d.subtract(Vector3d.scala(nn, 2 * diffuse), l);

            double s = Vector3d.dot(
                Vector3d.normalize(Vector3d.subtract(camPos, worldPos)),
                reflect
            );

            s = Math.max(0, s);

            v.specular = specular * Math.pow(s, 1D / specRadius);
            v.specular *= diffuse;
        }
        else {
            v.specular = 0;
        }
    }

	public void draw(Graphics g) {
	    if (useLWJGL) {
	        return;
	    }

        applyEngineUniforms(activePixelShader);

        if (objectOutsideFrustum()) {
            return;
        }

        if (useGpuPipeline && gpuPipeline.draw(this, g)) {
            return;
        }

	    long t0 = printFrameStats ? System.nanoTime() : 0L;

	    int vc = vertices.size();

	    if (viewVertexCache == null || viewVertexCache.length < vc) {
	        viewVertexCache = new Vertex[vc];
	    }

	        boolean gpuVertexOk = false;

        if (useGpuVertexShaderStage) {
            // Stage-3: prefer the new persistent GpuMesh-backed vertex stage.
            // It uses EngineGpu/GpuMesh buffers instead of walking Vertex objects into
            // a temporary OpenCL input array every frame.
            if (useGpuPipeline && gpuPipeline.pipeline().currentMesh() != null) {
                gpuVertexOk = gpuPipeline.pipeline().transformVertices(this, viewVertexCache);
            }

            // Conservative fallback: old standalone transformer.
            if (!gpuVertexOk) {
                gpuVertexOk = gpuVertexTransformer.transform(
                    vertices,
                    vc,
                    scale,
                    translate,
                    camPos,
                    rotateXY, rotateXZ, rotateYZ,
                    camMatrixXY, camMatrixXZ, camMatrixYZ,
                    viewVertexCache
                );
            }
        }

        boolean gpuRejectOk = false;
        int triCountForReject = inds.size() / 3;
        if (gpuVertexOk) {
            if (gpuTriangleVisible == null || gpuTriangleVisible.length < triCountForReject) {
                gpuTriangleVisible = new int[triCountForReject];
            }
            double screenWForReject = w * interval;
            double screenHForReject = h * interval;
            double aspectForReject = screenWForReject / screenHForReject;
            double tanYForReject = Math.tan(fov / 2.0);
            double tanXForReject = tanYForReject * aspectForReject;

            if (useGpuPipeline && gpuPipeline.pipeline().currentMesh() != null) {
                gpuRejectOk = gpuPipeline.pipeline().rejectTriangles(
                    gpuTriangleVisible,
                    0.1D,
                    tanXForReject,
                    tanYForReject
                );
            }

            if (!gpuRejectOk) {
                gpuRejectOk = gpuVertexTransformer.rejectTriangles(
                    inds,
                    triCountForReject,
                    0.1D,
                    tanXForReject,
                    tanYForReject,
                    gpuTriangleVisible
                );
            }
        }

        if (gpuVertexOk) {
            if (useLegacyCpuVertexLighting) {
                for (int i = 0; i < vc; i++) {
                    applyLightingToTransformedVertex(viewVertexCache[i]);
                }
            }
        }
        else {
	        for (int i = 0; i < vc; i++) {
	            Vertex src = vertices.get(i);

	            Vector3d w = project(src.v);
	            Vector3d c = camProject(w);

	            perspective(w, c, src);

	            //viewVertexCache[i] = makeViewVertex(src, c);
	            if (viewVertexCache[i] == null) viewVertexCache[i] = new Vertex(new Vector3d(0, 0, 0));
	            Vertex dst = viewVertexCache[i];

	            dst.v.setX(c.getX());
	            dst.v.setY(c.getY());
	            dst.v.setZ(c.getZ());

	            dst.uv = src.uv;
	            dst.n = src.n;
	            dst.col = src.col;
	            dst.shaderNormal = src.shaderNormal != null ? src.shaderNormal : src.n;
	            dst.shaderWorldPos = w;

	            dst.diffuse = src.diffuse;
	            dst.specular = src.specular;
	        }
        }

	    long t1 = printFrameStats ? System.nanoTime() : 0L;

	    for (int i = 0; i < inds.size(); i += 3) {
            int triId = i / 3;
            if (gpuVertexOk && gpuRejectOk && gpuTriangleVisible[triId] == 0) {
                continue;
            }

	        int i0 = inds.get(i);
	        int i1 = inds.get(i + 1);
	        int i2 = inds.get(i + 2);

	        drawCachedTriangle(
	            viewVertexCache[i0],
	            viewVertexCache[i1],
	            viewVertexCache[i2]
	        );
	    }

	    long t2 = printFrameStats ? System.nanoTime() : 0L;

	    if (printFrameStats) {
	        addFrameProfile(vc, inds.size() / 3, t1 - t0, t2 - t1, t2 - t0);
	    }
	}
    void drawCachedTriangle(Vertex cv0, Vertex cv1, Vertex cv2) {
        double near = 0.1D;

        double screenW = w * interval;
        double screenH = h * interval;
        double aspect = screenW / screenH;
        double tanY = Math.tan(fov / 2.0);
        double tanX = tanY * aspect;

        // Fast reject: all 3 vertices outside the same frustum plane.
        if (allOutsidePlane(cv0, cv1, cv2, near, tanX, tanY)) return;

        // Fast accept: most triangles are already fully inside the frustum.
        // Avoid TriangleClipper allocations in this common case.
        if (insideFrustum(cv0, near, tanX, tanY)
                && insideFrustum(cv1, near, tanX, tanY)
                && insideFrustum(cv2, near, tanX, tanY)) {
            drawViewTriangle(cv0, cv1, cv2);
            return;
        }

        for (ClippedTriangle t : TriangleClipper.clipTriangle(
                near, fov, aspect, cv0, cv1, cv2)) {
            drawViewTriangle(
                t.vertices.get(0),
                t.vertices.get(1),
                t.vertices.get(2)
            );
        }
    }

    private boolean insideFrustum(Vertex v, double near, double tanX, double tanY) {
        double x = v.v.getX();
        double y = v.v.getY();
        double z = v.v.getZ();
        return z >= near
            && x + z * tanX >= 0.0
            && -x + z * tanX >= 0.0
            && y + z * tanY >= 0.0
            && -y + z * tanY >= 0.0;
    }

    private boolean allOutsidePlane(Vertex a, Vertex b, Vertex c, double near, double tanX, double tanY) {
        double ax = a.v.getX(), ay = a.v.getY(), az = a.v.getZ();
        double bx = b.v.getX(), by = b.v.getY(), bz = b.v.getZ();
        double cx = c.v.getX(), cy = c.v.getY(), cz = c.v.getZ();

        if (az < near && bz < near && cz < near) return true;
        if (ax + az * tanX < 0.0 && bx + bz * tanX < 0.0 && cx + cz * tanX < 0.0) return true;
        if (-ax + az * tanX < 0.0 && -bx + bz * tanX < 0.0 && -cx + cz * tanX < 0.0) return true;
        if (ay + az * tanY < 0.0 && by + bz * tanY < 0.0 && cy + cz * tanY < 0.0) return true;
        if (-ay + az * tanY < 0.0 && -by + bz * tanY < 0.0 && -cy + cz * tanY < 0.0) return true;
        return false;
    }

    public void frontFlush(Graphics g, int width, int height) {
        applyEngineUniforms(activePixelShader);
        fg.frontFlush(g, width, height);
    }

    public void flush(Graphics g, int width, int height) {
        applyEngineUniforms(activePixelShader);
        fg.flush(g, width, height);
    }
}