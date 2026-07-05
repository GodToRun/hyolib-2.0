package hyolib.opencl;

import static org.jocl.CL.*;

import java.util.ArrayList;

import org.jocl.*;

import Jama.Matrix;
import hyolib.Vector2d;
import hyolib.Vector3d;
import hyolib.Vertex;

/**
 * Stage-1 GPU vertex shader backend.
 *
 * This is intentionally conservative:
 * - CPU API stays unchanged.
 * - GPU transforms model position -> world position -> view position.
 * - GPU transforms model normal -> world normal.
 * - CPU still performs triangle clipping/submission after reading transformed vertices.
 *
 * So this removes most per-vertex project()/camProject()/normal-rotation work while
 * leaving the existing clipper/rasterizer path intact.
 */
public class GpuVertexTransformer {
    private static final int IN_STRIDE = 6;   // pos.xyz, normal.xyz
    private static final int OUT_STRIDE = 9;  // view.xyz, world.xyz, worldNormal.xyz

    private cl_context context;
    private cl_command_queue queue;
    private cl_program program;
    private cl_kernel transformKernel;
    private cl_kernel rejectKernel;
    private cl_mem inMem;
    private cl_mem outMem;
    private cl_mem paramMem;
    private cl_mem indexMem;
    private cl_mem visibleMem;
    private int inCapacityFloats;
    private int outCapacityFloats;
    private int indexCapacityInts;
    private int visibleCapacityInts;

    private float[] in = new float[4096 * IN_STRIDE];
    private float[] out = new float[4096 * OUT_STRIDE];
    private int[] indexHost = new int[4096 * 3];

    private boolean attemptedInit;
    private boolean available;

    public boolean isAvailable() {
        return available;
    }

    public boolean transform(
            ArrayList<Vertex> vertices,
            int count,
            Vector3d scale,
            Vector3d translate,
            Vector3d camPos,
            Matrix rotateXY, Matrix rotateXZ, Matrix rotateYZ,
            Matrix camXY, Matrix camXZ, Matrix camYZ,
            Vertex[] dst) {
        if (count <= 0) return true;
        if (!attemptedInit) initOpenCL();
        if (!available) return false;

        try {
            ensureHost(count);

            for (int i = 0; i < count; i++) {
                Vertex src = vertices.get(i);
                if (src == null || src.v == null) return false;

                Vector3d p = src.v;
                Vector3d n = src.n;
                int o = i * IN_STRIDE;

                in[o + 0] = (float)p.getX();
                in[o + 1] = (float)p.getY();
                in[o + 2] = (float)p.getZ();

                if (n != null) {
                    in[o + 3] = (float)n.getX();
                    in[o + 4] = (float)n.getY();
                    in[o + 5] = (float)n.getZ();
                }
                else {
                    in[o + 3] = 0.0f;
                    in[o + 4] = 0.0f;
                    in[o + 5] = 1.0f;
                }
            }

            ensureDevice(count);
            clEnqueueWriteBuffer(queue, inMem, CL_TRUE, 0,
                    Sizeof.cl_float * count * IN_STRIDE,
                    Pointer.to(in), 0, null, null);

            float[] params = buildParams(scale, translate, camPos,
                    rotateXY, rotateXZ, rotateYZ, camXY, camXZ, camYZ);

            if (paramMem == null) {
                paramMem = clCreateBuffer(context, CL_MEM_READ_ONLY,
                        Sizeof.cl_float * 36, null, null);
            }
            clEnqueueWriteBuffer(queue, paramMem, CL_TRUE, 0,
                    Sizeof.cl_float * 36,
                    Pointer.to(params), 0, null, null);

            int arg = 0;
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(inMem));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(outMem));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { count }));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(paramMem));

            long[] global = new long[] { count };
            clEnqueueNDRangeKernel(queue, transformKernel, 1, null, global, null, 0, null, null);
            clEnqueueReadBuffer(queue, outMem, CL_TRUE, 0,
                    Sizeof.cl_float * count * OUT_STRIDE,
                    Pointer.to(out), 0, null, null);

            for (int i = 0; i < count; i++) {
                Vertex src = vertices.get(i);
                if (dst[i] == null) dst[i] = new Vertex(new Vector3d(0, 0, 0), new Vector2d(0, 0));
                Vertex d = dst[i];
                int o = i * OUT_STRIDE;

                d.v.setX(out[o + 0]);
                d.v.setY(out[o + 1]);
                d.v.setZ(out[o + 2]);

                if (d.shaderWorldPos == null) d.shaderWorldPos = new Vector3d(0, 0, 0);
                d.shaderWorldPos.set(out[o + 3], out[o + 4], out[o + 5]);

                if (d.shaderNormal == null) d.shaderNormal = new Vector3d(0, 0, 1);
                d.shaderNormal.set(out[o + 6], out[o + 7], out[o + 8]);

                d.uv = src.uv;
                d.n = src.n;
                d.col = src.col;

                // Stage-3: modern pixel shaders calculate lighting in frag(...).
                // Keep legacy light/spec harmless unless Engine.useLegacyCpuVertexLighting is enabled.
                d.diffuse = 1.0;
                d.specular = 0.0;
            }

            return true;
        }
        catch (Throwable t) {
            System.err.println("GPU vertex transform failed, falling back to CPU: " + t);
            available = false;
            return false;
        }
    }


    /**
     * Stage-2 GPU primitive reject.
     * Requires transform(...) to have run successfully first, because this reads the
     * transformed view-space output buffer on the GPU. It only rejects triangles
     * that are completely outside one frustum plane; partial triangles still go
     * through the CPU clipper for correctness.
     */
    public boolean rejectTriangles(
            ArrayList<Integer> indices,
            int triCount,
            double near,
            double tanX,
            double tanY,
            int[] visibleOut) {
        if (triCount <= 0) return true;
        if (!available || outMem == null || rejectKernel == null) return false;
        if (indices == null || indices.size() < triCount * 3) return false;
        if (visibleOut == null || visibleOut.length < triCount) return false;

        try {
            ensureRejectHost(triCount);
            ensureRejectDevice(triCount);

            int n = triCount * 3;
            for (int i = 0; i < n; i++) {
                indexHost[i] = indices.get(i).intValue();
            }

            clEnqueueWriteBuffer(queue, indexMem, CL_TRUE, 0,
                    Sizeof.cl_int * n,
                    Pointer.to(indexHost), 0, null, null);

            int arg = 0;
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(outMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(indexMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(visibleMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { triCount }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)near }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)tanX }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)tanY }));

            long[] global = new long[] { triCount };
            clEnqueueNDRangeKernel(queue, rejectKernel, 1, null, global, null, 0, null, null);
            clEnqueueReadBuffer(queue, visibleMem, CL_TRUE, 0,
                    Sizeof.cl_int * triCount,
                    Pointer.to(visibleOut), 0, null, null);

            return true;
        }
        catch (Throwable t) {
            System.err.println("GPU primitive reject failed, falling back to CPU triangle path: " + t);
            return false;
        }
    }

    private void ensureRejectHost(int triCount) {
        int need = triCount * 3;
        if (indexHost.length < need) {
            int n = indexHost.length;
            while (n < need) n *= 2;
            indexHost = new int[n];
        }
    }

    private void ensureRejectDevice(int triCount) {
        int indexNeed = triCount * 3;
        if (indexMem == null || indexCapacityInts < indexNeed) {
            if (indexMem != null) clReleaseMemObject(indexMem);
            indexMem = clCreateBuffer(context, CL_MEM_READ_ONLY,
                    Sizeof.cl_int * indexNeed, null, null);
            indexCapacityInts = indexNeed;
        }
        if (visibleMem == null || visibleCapacityInts < triCount) {
            if (visibleMem != null) clReleaseMemObject(visibleMem);
            visibleMem = clCreateBuffer(context, CL_MEM_WRITE_ONLY,
                    Sizeof.cl_int * triCount, null, null);
            visibleCapacityInts = triCount;
        }
    }

    private void ensureHost(int count) {
        int inNeed = count * IN_STRIDE;
        if (in.length < inNeed) {
            int n = in.length;
            while (n < inNeed) n *= 2;
            in = new float[n];
        }
        int outNeed = count * OUT_STRIDE;
        if (out.length < outNeed) {
            int n = out.length;
            while (n < outNeed) n *= 2;
            out = new float[n];
        }
    }

    private void ensureDevice(int count) {
        int inNeed = count * IN_STRIDE;
        if (inMem == null || inCapacityFloats < inNeed) {
            if (inMem != null) clReleaseMemObject(inMem);
            inMem = clCreateBuffer(context, CL_MEM_READ_ONLY,
                    Sizeof.cl_float * inNeed, null, null);
            inCapacityFloats = inNeed;
        }
        int outNeed = count * OUT_STRIDE;
        if (outMem == null || outCapacityFloats < outNeed) {
            if (outMem != null) clReleaseMemObject(outMem);
            outMem = clCreateBuffer(context, CL_MEM_WRITE_ONLY,
                    Sizeof.cl_float * outNeed, null, null);
            outCapacityFloats = outNeed;
        }
    }

    private float[] buildParams(Vector3d scale, Vector3d translate, Vector3d camPos,
            Matrix rXY, Matrix rXZ, Matrix rYZ, Matrix cXY, Matrix cXZ, Matrix cYZ) {
        float[] p = new float[36];
        p[0] = (float)scale.getX(); p[1] = (float)scale.getY(); p[2] = (float)scale.getZ();
        p[3] = (float)translate.getX(); p[4] = (float)translate.getY(); p[5] = (float)translate.getZ();
        p[6] = (float)camPos.getX(); p[7] = (float)camPos.getY(); p[8] = (float)camPos.getZ();
        put2x2Z(p, 9, rXY); put2x2Y(p, 13, rXZ); put2x2X(p, 17, rYZ);
        put2x2Z(p, 21, cXY); put2x2Y(p, 25, cXZ); put2x2X(p, 29, cYZ);
        return p;
    }

    private static void put2x2Z(float[] p, int o, Matrix m) {
        p[o + 0] = (float)m.get(0, 0); p[o + 1] = (float)m.get(0, 1);
        p[o + 2] = (float)m.get(1, 0); p[o + 3] = (float)m.get(1, 1);
    }
    private static void put2x2Y(float[] p, int o, Matrix m) {
        p[o + 0] = (float)m.get(0, 0); p[o + 1] = (float)m.get(0, 2);
        p[o + 2] = (float)m.get(2, 0); p[o + 3] = (float)m.get(2, 2);
    }
    private static void put2x2X(float[] p, int o, Matrix m) {
        p[o + 0] = (float)m.get(1, 1); p[o + 1] = (float)m.get(1, 2);
        p[o + 2] = (float)m.get(2, 1); p[o + 3] = (float)m.get(2, 2);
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
            program = clCreateProgramWithSource(context, 1, new String[] { SOURCE }, null, null);
            clBuildProgram(program, 0, null, null, null, null);
            transformKernel = clCreateKernel(program, "transformVertices", null);
            rejectKernel = clCreateKernel(program, "rejectTriangles", null);
            available = true;
        }
        catch (Throwable t) {
            System.err.println("GPU vertex transformer init failed: " + t);
            available = false;
        }
    }

    private static final String SOURCE =
        "__kernel void transformVertices(__global const float *inData, __global float *outData, int count, __global const float *p) {\n" +
        "    int id = get_global_id(0); if (id >= count) return;\n" +
        "    int io = id * 6; int oo = id * 9;\n" +
        "    float x = inData[io] * p[0]; float y = inData[io+1] * p[1]; float z = inData[io+2] * p[2];\n" +
        "    float nx = inData[io+3]; float ny = inData[io+4]; float nz = inData[io+5];\n" +
        "    float x1 = p[9]*x + p[10]*y; float y1 = p[11]*x + p[12]*y; float z1 = z;\n" +
        "    float x2 = p[13]*x1 + p[14]*z1; float y2 = y1; float z2 = p[15]*x1 + p[16]*z1;\n" +
        "    float wx = x2; float wy = p[17]*y2 + p[18]*z2; float wz = p[19]*y2 + p[20]*z2;\n" +
        "    wx += p[3]; wy += p[4]; wz += p[5];\n" +
        "    float nnx1 = p[9]*nx + p[10]*ny; float nny1 = p[11]*nx + p[12]*ny; float nnz1 = nz;\n" +
        "    float nnx2 = p[13]*nnx1 + p[14]*nnz1; float nny2 = nny1; float nnz2 = p[15]*nnx1 + p[16]*nnz1;\n" +
        "    float wnx = nnx2; float wny = p[17]*nny2 + p[18]*nnz2; float wnz = p[19]*nny2 + p[20]*nnz2;\n" +
        "    float nlen = sqrt(wnx*wnx + wny*wny + wnz*wnz); if (nlen > 0.00001f) { wnx/=nlen; wny/=nlen; wnz/=nlen; }\n" +
        "    float cx = wx - p[6]; float cy = wy - p[7]; float cz = wz - p[8];\n" +
        "    float a1 = p[21]*cx + p[22]*cy; float b1 = p[23]*cx + p[24]*cy; float c1 = cz;\n" +
        "    float a2 = p[25]*a1 + p[26]*c1; float b2 = b1; float c2 = p[27]*a1 + p[28]*c1;\n" +
        "    float vx = a2; float vy = p[29]*b2 + p[30]*c2; float vzv = p[31]*b2 + p[32]*c2;\n" +
        "    outData[oo] = vx; outData[oo+1] = vy; outData[oo+2] = vzv;\n" +
        "    outData[oo+3] = wx; outData[oo+4] = wy; outData[oo+5] = wz;\n" +
        "    outData[oo+6] = wnx; outData[oo+7] = wny; outData[oo+8] = wnz;\n" +
        "}\n" +
        "__kernel void rejectTriangles(__global const float *outData, __global const int *indices, __global int *visible, int triCount, float nearZ, float tanX, float tanY) {\n" +
        "    int id = get_global_id(0); if (id >= triCount) return;\n" +
        "    int io = id * 3; int i0 = indices[io]; int i1 = indices[io+1]; int i2 = indices[io+2];\n" +
        "    int o0 = i0 * 9; int o1 = i1 * 9; int o2 = i2 * 9;\n" +
        "    float ax = outData[o0]; float ay = outData[o0+1]; float az = outData[o0+2];\n" +
        "    float bx = outData[o1]; float by = outData[o1+1]; float bz = outData[o1+2];\n" +
        "    float cx = outData[o2]; float cy = outData[o2+1]; float cz = outData[o2+2];\n" +
        "    int out = 0;\n" +
        "    if (az < nearZ && bz < nearZ && cz < nearZ) out = 1;\n" +
        "    if (ax + az * tanX < 0.0f && bx + bz * tanX < 0.0f && cx + cz * tanX < 0.0f) out = 1;\n" +
        "    if (-ax + az * tanX < 0.0f && -bx + bz * tanX < 0.0f && -cx + cz * tanX < 0.0f) out = 1;\n" +
        "    if (ay + az * tanY < 0.0f && by + bz * tanY < 0.0f && cy + cz * tanY < 0.0f) out = 1;\n" +
        "    if (-ay + az * tanY < 0.0f && -by + bz * tanY < 0.0f && -cy + cz * tanY < 0.0f) out = 1;\n" +
        "    visible[id] = out ? 0 : 1;\n" +
        "}\n";
}
