package hyolib.gpu;

import static org.jocl.CL.*;

import java.util.IdentityHashMap;

import org.jocl.*;

import Jama.Matrix;
import hyolib.Engine;
import hyolib.Vector2d;
import hyolib.Vector3d;
import hyolib.Vertex;

/**
 * Stage-3 GPU vertex stage for the new hyolib.gpu pipeline.
 *
 * This uses the persistent GpuMesh packed vertex array instead of walking
 * ArrayList<Vertex> every frame. It still reads VS output back into
 * Engine.viewVertexCache so the legacy CPU clip/submit path can remain active.
 * Later stages will keep VSOut on the GPU and remove this readback.
 */
public class GpuVertexStage {
    private static final int IN_STRIDE = GpuMesh.VERTEX_FLOAT_STRIDE; // pos.xyz, normal.xyz, uv.xy
    private static final int OUT_STRIDE = 9; // view.xyz, world.xyz, worldNormal.xyz

    private static class DeviceMesh {
        cl_mem vertexMem;
        cl_mem indexMem;
        int capacityFloats;
        int indexCapacityInts;
        int version = -1;
        int indexVersion = -1;
    }

    private final IdentityHashMap<GpuMesh, DeviceMesh> deviceMeshes = new IdentityHashMap<GpuMesh, DeviceMesh>();

    private cl_context context;
    private cl_command_queue queue;
    private cl_program program;
    private cl_kernel transformKernel;
    private cl_kernel rejectKernel;
    private cl_mem outMem;
    private cl_mem paramMem;
    private cl_mem visibleMem;
    private int outCapacityFloats;
    private int visibleCapacityInts;

    private float[] outHost = new float[4096 * OUT_STRIDE];

    private boolean attemptedInit;
    private boolean available;

    public boolean isAvailable() {
        return available;
    }

    public boolean transform(GpuMesh mesh, Engine engine, Vertex[] dst) {
        if (mesh == null || engine == null || dst == null) return false;
        if (!mesh.prepare()) return false;
        int count = mesh.vertexCount();
        if (count <= 0) return true;
        if (dst.length < count) return false;
        if (!attemptedInit) initOpenCL();
        if (!available) return false;

        try {
            DeviceMesh dm = ensureDeviceMesh(mesh);
            ensureOut(count);
            ensureParams();

            float[] params = buildParams(
                engine.gpuScale(), engine.gpuTranslate(), engine.gpuCamPos(),
                engine.gpuRotateXY(), engine.gpuRotateXZ(), engine.gpuRotateYZ(),
                engine.gpuCamXY(), engine.gpuCamXZ(), engine.gpuCamYZ()
            );
            clEnqueueWriteBuffer(queue, paramMem, CL_TRUE, 0,
                    Sizeof.cl_float * 36, Pointer.to(params), 0, null, null);

            int arg = 0;
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(dm.vertexMem));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(outMem));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { count }));
            clSetKernelArg(transformKernel, arg++, Sizeof.cl_mem, Pointer.to(paramMem));

            long[] global = new long[] { count };
            clEnqueueNDRangeKernel(queue, transformKernel, 1, null, global, null, 0, null, null);
            clEnqueueReadBuffer(queue, outMem, CL_TRUE, 0,
                    Sizeof.cl_float * count * OUT_STRIDE, Pointer.to(outHost), 0, null, null);

            float[] vf = mesh.vertexFloats();
            int[] colors = mesh.colorInts();
            for (int i = 0; i < count; i++) {
                if (dst[i] == null) dst[i] = new Vertex(new Vector3d(0, 0, 0), new Vector2d(0, 0));
                Vertex d = dst[i];
                int oo = i * OUT_STRIDE;
                int io = i * IN_STRIDE;

                d.v.set(outHost[oo + 0], outHost[oo + 1], outHost[oo + 2]);

                if (d.shaderWorldPos == null) d.shaderWorldPos = new Vector3d(0, 0, 0);
                d.shaderWorldPos.set(outHost[oo + 3], outHost[oo + 4], outHost[oo + 5]);

                if (d.shaderNormal == null) d.shaderNormal = new Vector3d(0, 0, 1);
                d.shaderNormal.set(outHost[oo + 6], outHost[oo + 7], outHost[oo + 8]);

                if (d.uv == null) d.uv = new Vector2d(0, 0);
                d.uv.setX(vf[io + 6]);
                d.uv.setY(vf[io + 7]);

                if (d.n == null) d.n = new Vector3d(0, 0, 1);
                d.n.set(vf[io + 3], vf[io + 4], vf[io + 5]);

                d.col = colors[i];
                d.diffuse = 1.0;
                d.specular = 0.0;
            }
            return true;
        }
        catch (Throwable t) {
            System.err.println("GPU pipeline vertex stage failed, falling back to legacy vertex path: " + t);
            available = false;
            return false;
        }
    }

    public boolean rejectTriangles(GpuMesh mesh, int[] visibleOut, double near, double tanX, double tanY) {
        if (mesh == null || visibleOut == null) return false;
        if (!available || rejectKernel == null || outMem == null) return false;
        if (!mesh.prepare()) return false;
        int triCount = mesh.triangleCount();
        if (triCount <= 0) return true;
        if (visibleOut.length < triCount) return false;

        try {
            DeviceMesh dm = ensureDeviceMesh(mesh);
            ensureIndexUploaded(mesh, dm);
            ensureVisible(triCount);

            int arg = 0;
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(outMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(dm.indexMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_mem, Pointer.to(visibleMem));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_int, Pointer.to(new int[] { triCount }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)near }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)tanX }));
            clSetKernelArg(rejectKernel, arg++, Sizeof.cl_float, Pointer.to(new float[] { (float)tanY }));

            long[] global = new long[] { triCount };
            clEnqueueNDRangeKernel(queue, rejectKernel, 1, null, global, null, 0, null, null);
            clEnqueueReadBuffer(queue, visibleMem, CL_TRUE, 0,
                    Sizeof.cl_int * triCount, Pointer.to(visibleOut), 0, null, null);
            return true;
        }
        catch (Throwable t) {
            System.err.println("GPU pipeline primitive reject failed: " + t);
            return false;
        }
    }

    public void clear() {
        for (DeviceMesh dm : deviceMeshes.values()) {
            if (dm.vertexMem != null) clReleaseMemObject(dm.vertexMem);
            if (dm.indexMem != null) clReleaseMemObject(dm.indexMem);
        }
        deviceMeshes.clear();
    }

    private DeviceMesh ensureDeviceMesh(GpuMesh mesh) {
        DeviceMesh dm = deviceMeshes.get(mesh);
        if (dm == null) {
            dm = new DeviceMesh();
            deviceMeshes.put(mesh, dm);
        }
        int need = Math.max(1, mesh.vertexCount() * IN_STRIDE);
        if (dm.vertexMem == null || dm.capacityFloats < need) {
            if (dm.vertexMem != null) clReleaseMemObject(dm.vertexMem);
            if (dm.indexMem != null) {
                clReleaseMemObject(dm.indexMem);
                dm.indexMem = null;
                dm.indexCapacityInts = 0;
                dm.indexVersion = -1;
            }
            dm.vertexMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_float * need, null, null);
            dm.capacityFloats = need;
            dm.version = -1;
        }
        if (dm.version != mesh.version()) {
            clEnqueueWriteBuffer(queue, dm.vertexMem, CL_TRUE, 0,
                    Sizeof.cl_float * need, Pointer.to(mesh.vertexFloats()), 0, null, null);
            dm.version = mesh.version();
        }
        return dm;
    }

    private void ensureIndexUploaded(GpuMesh mesh, DeviceMesh dm) {
        int need = Math.max(1, mesh.indexCount());
        if (dm.indexMem == null || dm.indexCapacityInts < need) {
            if (dm.indexMem != null) clReleaseMemObject(dm.indexMem);
            dm.indexMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_int * need, null, null);
            dm.indexCapacityInts = need;
            dm.indexVersion = -1;
        }
        if (dm.indexVersion != mesh.version()) {
            clEnqueueWriteBuffer(queue, dm.indexMem, CL_TRUE, 0,
                    Sizeof.cl_int * need, Pointer.to(mesh.indexInts()), 0, null, null);
            dm.indexVersion = mesh.version();
        }
    }

    private void ensureVisible(int triCount) {
        int need = Math.max(1, triCount);
        if (visibleMem == null || visibleCapacityInts < need) {
            if (visibleMem != null) clReleaseMemObject(visibleMem);
            visibleMem = clCreateBuffer(context, CL_MEM_WRITE_ONLY, Sizeof.cl_int * need, null, null);
            visibleCapacityInts = need;
        }
    }

    private void ensureOut(int count) {
        int need = Math.max(1, count * OUT_STRIDE);
        if (outHost.length < need) {
            int n = outHost.length;
            while (n < need) n *= 2;
            outHost = new float[n];
        }
        if (outMem == null || outCapacityFloats < need) {
            if (outMem != null) clReleaseMemObject(outMem);
            outMem = clCreateBuffer(context, CL_MEM_WRITE_ONLY, Sizeof.cl_float * need, null, null);
            outCapacityFloats = need;
        }
    }

    private void ensureParams() {
        if (paramMem == null) {
            paramMem = clCreateBuffer(context, CL_MEM_READ_ONLY, Sizeof.cl_float * 36, null, null);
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
            transformKernel = clCreateKernel(program, "gpuPipelineVertexStage", null);
            rejectKernel = clCreateKernel(program, "gpuPipelineRejectTriangles", null);
            available = true;
        }
        catch (Throwable t) {
            System.err.println("GPU pipeline vertex stage init failed: " + t);
            available = false;
        }
    }

    private static final String SOURCE =
        "__kernel void gpuPipelineVertexStage(__global const float *inData, __global float *outData, int count, __global const float *p) {\n" +
        "    int id = get_global_id(0); if (id >= count) return;\n" +
        "    int io = id * 8; int oo = id * 9;\n" +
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
        "__kernel void gpuPipelineRejectTriangles(__global const float *outData, __global const int *indices, __global int *visible, int triCount, float nearZ, float tanX, float tanY) {\n" +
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
