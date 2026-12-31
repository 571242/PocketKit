package cn.xianhua.pocketkit.media.video;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.view.Surface;

import java.io.IOException;

/**
 * Pure-Java EGL 1.4 context and surface lifecycle manager for MediaCodec Surface encoding.
 *
 * <p>Uses {@code EGL_RECORDABLE_ANDROID} so the EGL window surface can target the H.264 encoder's
 * input {@link Surface} and attach presentation timestamps via
 * {@link EGLExt#eglPresentationTimeANDROID(EGLDisplay, EGLSurface, long)}.
 */
public final class EglCore {

    /** Android extension attribute marking an EGLConfig as recordable by MediaCodec. */
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;

    public EglCore() throws IOException {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) {
            throw new IOException("无法初始化 EGL 显示设备（EGL_NO_DISPLAY）");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            display = EGL14.EGL_NO_DISPLAY;
            throw new IOException("eglInitialize 失败: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }

        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, attribList, 0, configs, 0, configs.length, numConfigs, 0)
                || numConfigs[0] <= 0 || configs[0] == null) {
            release();
            throw new IOException("设备不支持可录制的 OpenGL ES 2.0 EGLConfig");
        }
        config = configs[0];

        int[] contextAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            int err = EGL14.eglGetError();
            release();
            throw new IOException("eglCreateContext 失败: 0x" + Integer.toHexString(err));
        }
    }

    public EGLSurface createWindowSurface(Surface surface) throws IOException {
        if (surface == null) {
            throw new IOException("编码器输入 Surface 为空");
        }
        int[] surfaceAttribs = {EGL14.EGL_NONE};
        EGLSurface eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, surfaceAttribs, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IOException("eglCreateWindowSurface 失败: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
        return eglSurface;
    }

    public void makeCurrent(EGLSurface eglSurface) throws IOException {
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            throw new IOException("eglMakeCurrent 失败: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    public void setPresentationTime(EGLSurface eglSurface, long nsecs) {
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, nsecs);
    }

    public boolean swapBuffers(EGLSurface eglSurface) {
        return EGL14.eglSwapBuffers(display, eglSurface);
    }

    public void releaseSurface(EGLSurface eglSurface) {
        if (display != EGL14.EGL_NO_DISPLAY && eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, eglSurface);
        }
    }

    public void release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context);
            }
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display);
        }
        display = EGL14.EGL_NO_DISPLAY;
        context = EGL14.EGL_NO_CONTEXT;
        config = null;
    }
}
