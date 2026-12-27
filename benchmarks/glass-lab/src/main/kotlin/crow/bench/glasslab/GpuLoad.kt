package crow.bench.glasslab

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A steady GPU load beside the app (`--ei load <loop count>`), so the GPU's governor holds a high
 * clock. Without it a lighter frame runs at a lower clock and can report a longer GPU time, so GPU
 * times of different builds can't be compared. Logs its own pace, which shows whether the clock was
 * the same: a pass always does the same work.
 */
object GpuLoad {
    fun start(loops: Int) {
        if (loops <= 0) return
        Thread { run(loops) }.apply { isDaemon = true }.start()
    }

    private fun run(loops: Int) {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(d, IntArray(1), 0, IntArray(1), 0)
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(
            d,
            intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 4, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE),
            0, configs, 0, 1, IntArray(1), 0,
        )
        val c = EGL14.eglCreateContext(d, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val s = EGL14.eglCreatePbufferSurface(d, configs[0], intArrayOf(EGL14.EGL_WIDTH, 256, EGL14.EGL_HEIGHT, 256, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(d, s, s, c)
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also { GLES20.glShaderSource(it, src); GLES20.glCompileShader(it) }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 a;void main(){gl_Position=vec4(a,0.,1.);}"))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, "precision highp float;void main(){float x=gl_FragCoord.x*.01;for(int i=0;i<$loops;i++){x=sin(x*1.7+gl_FragCoord.y);}gl_FragColor=vec4(x);}"))
        GLES20.glLinkProgram(p)
        GLES20.glUseProgram(p)
        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        quad.position(0)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        val times = ArrayList<Long>()
        while (true) {
            val t = System.nanoTime()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()
            times += System.nanoTime() - t
            if (times.size == 1000) {
                times.sort()
                android.util.Log.i("GpuLoad", "p10 ${times[100] / 1000} p50 ${times[500] / 1000} us")
                times.clear()
            }
        }
    }
}
