package hyolib.opencl;

import static org.jocl.CL.*;

import org.jocl.*;

public class HelloJOCL {
    public static void main(String[] args) {
    	CL.setExceptionsEnabled(true);

        int n = 10;
        float[] a = new float[n];
        float[] b = new float[n];
        float[] c = new float[n];

        for (int i = 0; i < n; i++) {
            a[i] = i;
            b[i] = i * 10;
        }

        String programSource =
            "__kernel void add(__global const float *a, " +
            "                  __global const float *b, " +
            "                  __global float *c) {" +
            "    int id = get_global_id(0);" +
            "    c[id] = a[id] + b[id];" +
            "}";

        // 플랫폼 선택
        int[] numPlatformsArray = new int[1];
        clGetPlatformIDs(0, null, numPlatformsArray);

        cl_platform_id[] platforms = new cl_platform_id[numPlatformsArray[0]];
        clGetPlatformIDs(platforms.length, platforms, null);

        cl_platform_id platform = platforms[0];

        // GPU 디바이스 선택
        int[] numDevicesArray = new int[1];
        clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, 0, null, numDevicesArray);

        cl_device_id[] devices = new cl_device_id[numDevicesArray[0]];
        clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, devices.length, devices, null);

        cl_device_id device = devices[0];

        // 컨텍스트 / 큐 생성
        cl_context context = clCreateContext(null, 1, new cl_device_id[] { device }, null, null, null);
        cl_command_queue queue = clCreateCommandQueue(context, device, 0, null);

        // 프로그램 / 커널 생성
        cl_program program = clCreateProgramWithSource(context, 1, new String[] { programSource }, null, null);
        clBuildProgram(program, 0, null, null, null, null);

        cl_kernel kernel = clCreateKernel(program, "add", null);

        // GPU 메모리 생성
        cl_mem memA = clCreateBuffer(context,
                CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                Sizeof.cl_float * n,
                Pointer.to(a),
                null);

        cl_mem memB = clCreateBuffer(context,
                CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                Sizeof.cl_float * n,
                Pointer.to(b),
                null);

        cl_mem memC = clCreateBuffer(context,
                CL_MEM_WRITE_ONLY,
                Sizeof.cl_float * n,
                null,
                null);

        // 커널 인자 설정
        clSetKernelArg(kernel, 0, Sizeof.cl_mem, Pointer.to(memA));
        clSetKernelArg(kernel, 1, Sizeof.cl_mem, Pointer.to(memB));
        clSetKernelArg(kernel, 2, Sizeof.cl_mem, Pointer.to(memC));

        // 커널 실행
        long[] globalWorkSize = new long[] { n };
        clEnqueueNDRangeKernel(queue, kernel, 1, null, globalWorkSize, null, 0, null, null);

        // 결과 읽기
        clEnqueueReadBuffer(queue, memC, CL_TRUE, 0,
                Sizeof.cl_float * n,
                Pointer.to(c),
                0, null, null);

        for (int i = 0; i < n; i++) {
            System.out.println(a[i] + " + " + b[i] + " = " + c[i]);
        }

        // 정리
        clReleaseMemObject(memA);
        clReleaseMemObject(memB);
        clReleaseMemObject(memC);
        clReleaseKernel(kernel);
        clReleaseProgram(program);
        clReleaseCommandQueue(queue);
        clReleaseContext(context);
    }
}
