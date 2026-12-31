package cn.xianhua.pocketkit.media.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import cn.xianhua.pocketkit.media.Cancel;

/**
 * OpenGL ES 2.0 renderer that binds a {@link MediaCodec} decoder's {@link SurfaceTexture} via
 * {@code GL_TEXTURE_EXTERNAL_OES}, applies crop/rotation/flip/aspect transforms, optionally
 * composites a Canvas-rasterized subtitle {@link Bitmap} texture, and draws into the encoder's
 * EGL window surface.
 */
public final class SurfaceTextureRenderer implements SurfaceTexture.OnFrameAvailableListener {

    private static final String VERTEX_SHADER =
            "uniform mat4 uMvpMatrix;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "attribute vec4 aPosition;\n"
                    + "attribute vec2 aTexCoord;\n"
                    + "varying vec2 vVideoTexCoord;\n"
                    + "varying vec2 vScreenCoord;\n"
                    + "void main() {\n"
                    + "  gl_Position = uMvpMatrix * aPosition;\n"
                    + "  vec4 tc = uTexMatrix * vec4(aTexCoord, 0.0, 1.0);\n"
                    + "  vVideoTexCoord = tc.xy;\n"
                    + "  vScreenCoord = aTexCoord;\n"
                    + "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "uniform samplerExternalOES sVideoTex;\n"
                    + "uniform sampler2D sSubtitleTex;\n"
                    + "uniform int uHasSubtitle;\n"
                    + "varying vec2 vVideoTexCoord;\n"
                    + "varying vec2 vScreenCoord;\n"
                    + "void main() {\n"
                    + "  vec4 videoColor = texture2D(sVideoTex, vVideoTexCoord);\n"
                    + "  if (uHasSubtitle != 0) {\n"
                    + "    vec2 subUv = vec2(vScreenCoord.x, 1.0 - vScreenCoord.y);\n"
                    + "    vec4 subColor = texture2D(sSubtitleTex, subUv);\n"
                    + "    gl_FragColor = vec4(mix(videoColor.rgb, subColor.rgb, subColor.a), 1.0);\n"
                    + "  } else {\n"
                    + "    gl_FragColor = vec4(videoColor.rgb, 1.0);\n"
                    + "  }\n"
                    + "}\n";

    // Fullscreen triangle strip: (x, y, u, v)
    private static final float[] QUAD_DATA = {
            -1.0f, -1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 1.0f
    };

    private static final int STRIDE_BYTES = 4 * 4;

    private final int outputWidth;
    private final int outputHeight;
    private final FloatBuffer quadBuffer;
    private final float[] stMatrix = new float[16];
    private final Object frameSync = new Object();
    private boolean frameAvailable = false;

    private HandlerThread callbackThread;
    private SurfaceTexture surfaceTexture;
    private Surface decoderSurface;

    private int program = 0;
    private int videoTextureId = 0;
    private int subtitleTextureId = 0;

    private int aPositionLoc;
    private int aTexCoordLoc;
    private int uMvpMatrixLoc;
    private int uTexMatrixLoc;
    private int sVideoTexLoc;
    private int sSubtitleTexLoc;
    private int uHasSubtitleLoc;

    private String lastUploadedSubtitle = null;
    private boolean subtitleVisible = false;

    public SurfaceTextureRenderer(int outputWidth, int outputHeight) throws IOException {
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;

        quadBuffer = ByteBuffer.allocateDirect(QUAD_DATA.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        quadBuffer.put(QUAD_DATA).position(0);

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMvpMatrix");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        sVideoTexLoc = GLES20.glGetUniformLocation(program, "sVideoTex");
        sSubtitleTexLoc = GLES20.glGetUniformLocation(program, "sSubtitleTex");
        uHasSubtitleLoc = GLES20.glGetUniformLocation(program, "uHasSubtitle");

        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        videoTextureId = textures[0];
        subtitleTextureId = textures[1];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, subtitleTextureId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);

        callbackThread = new HandlerThread("pk-gl-frame-cb");
        callbackThread.start();
        Handler callbackHandler = new Handler(callbackThread.getLooper());

        surfaceTexture = new SurfaceTexture(videoTextureId);
        surfaceTexture.setOnFrameAvailableListener(this, callbackHandler);
        decoderSurface = new Surface(surfaceTexture);
    }

    /** Returns the Surface to pass into {@code decoder.configure(format, surface, null, 0)} BEFORE {@code start()}. */
    public Surface getDecoderSurface() {
        return decoderSurface;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        synchronized (frameSync) {
            frameAvailable = true;
            frameSync.notifyAll();
        }
    }

    /** Waits for the decoder's rendered frame to arrive on the SurfaceTexture, checking cancellation. */
    public void awaitNewImage(Cancel cancel) throws IOException {
        final long deadlineMs = System.currentTimeMillis() + 5000L;
        synchronized (frameSync) {
            while (!frameAvailable) {
                if (cancel != null) {
                    cancel.check();
                }
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0L) {
                    throw new IOException("等待视频解码帧超时（SurfaceTexture 未收到新画面）");
                }
                try {
                    frameSync.wait(Math.min(50L, remaining));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待解码帧时被中断", ie);
                }
            }
            frameAvailable = false;
        }
        surfaceTexture.updateTexImage();
        surfaceTexture.getTransformMatrix(stMatrix);
    }

    /**
     * Updates the secondary 2D subtitle texture only when {@code activeSubtitle} changes.
     */
    public void updateSubtitle(String activeSubtitle) {
        if (Objects.equals(activeSubtitle, lastUploadedSubtitle)) {
            return;
        }
        lastUploadedSubtitle = activeSubtitle;
        if (activeSubtitle == null || activeSubtitle.isEmpty()) {
            subtitleVisible = false;
            return;
        }
        Bitmap bitmap = renderSubtitleBitmap(activeSubtitle, outputWidth, outputHeight);
        try {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, subtitleTextureId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            subtitleVisible = true;
        } finally {
            bitmap.recycle();
        }
    }

    /** Draws the current SurfaceTexture frame into the bound EGLSurface. */
    public void drawFrame(float[] mvpMatrix, float[] userTexMatrix) {
        GLES20.glViewport(0, 0, outputWidth, outputHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(program);

        float[] finalTexMatrix = VideoTransformMath.multiply(stMatrix, userTexMatrix);
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, finalTexMatrix, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId);
        GLES20.glUniform1i(sVideoTexLoc, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, subtitleTextureId);
        GLES20.glUniform1i(sSubtitleTexLoc, 1);
        GLES20.glUniform1i(uHasSubtitleLoc, subtitleVisible ? 1 : 0);

        quadBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, quadBuffer);

        quadBuffer.position(2);
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, quadBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
    }

    public void release() {
        if (decoderSurface != null) {
            decoderSurface.release();
            decoderSurface = null;
        }
        if (surfaceTexture != null) {
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if (callbackThread != null) {
            callbackThread.quitSafely();
            callbackThread = null;
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        if (videoTextureId != 0 || subtitleTextureId != 0) {
            int[] ids = {videoTextureId, subtitleTextureId};
            GLES20.glDeleteTextures(2, ids, 0);
            videoTextureId = 0;
            subtitleTextureId = 0;
        }
    }

    /** Rasterizes multi-line subtitle text with stroke outline and semi-transparent background box. */
    private static Bitmap renderSubtitleBitmap(String text, int width, int height) {
        Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.TRANSPARENT);

        float textSize = Math.max(20f, Math.min(width, height) * 0.052f);
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setColor(Color.WHITE);
        fillPaint.setTextSize(textSize);
        fillPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        fillPaint.setTextAlign(Paint.Align.CENTER);

        Paint strokePaint = new Paint(fillPaint);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(2f, textSize * 0.12f));
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setColor(Color.BLACK);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(Color.argb(155, 0, 0, 0));

        float maxTextWidth = width * 0.86f;
        List<String> lines = wrapText(text, fillPaint, maxTextWidth);
        Paint.FontMetrics fm = fillPaint.getFontMetrics();
        float lineHeight = (fm.descent - fm.ascent) * 1.15f;
        float totalTextHeight = lineHeight * lines.size();

        float maxLineW = 0f;
        for (String l : lines) {
            maxLineW = Math.max(maxLineW, fillPaint.measureText(l));
        }

        float padX = textSize * 0.55f;
        float padY = textSize * 0.30f;
        float bottomMargin = height * 0.06f;
        float boxBottom = height - bottomMargin;
        float boxTop = Math.max(padY, boxBottom - totalTextHeight - padY * 2f);
        float centerX = width * 0.5f;
        float boxHalfW = Math.min(width * 0.48f, maxLineW * 0.5f + padX);

        RectF bgRect = new RectF(centerX - boxHalfW, boxTop, centerX + boxHalfW, boxBottom);
        canvas.drawRoundRect(bgRect, textSize * 0.3f, textSize * 0.3f, bgPaint);

        float baselineY = boxTop + padY - fm.ascent;
        for (String l : lines) {
            canvas.drawText(l, centerX, baselineY, strokePaint);
            canvas.drawText(l, centerX, baselineY, fillPaint);
            baselineY += lineHeight;
        }
        return bmp;
    }

    private static List<String> wrapText(String text, Paint paint, float maxWidth) {
        List<String> out = new ArrayList<>();
        String[] rawLines = text.split("\n", -1);
        for (String raw : rawLines) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (paint.measureText(trimmed) <= maxWidth) {
                out.add(trimmed);
                continue;
            }
            StringBuilder current = new StringBuilder();
            for (int i = 0; i < trimmed.length(); i++) {
                char ch = trimmed.charAt(i);
                if (current.length() > 0 && paint.measureText(current.toString() + ch) > maxWidth) {
                    out.add(current.toString());
                    current.setLength(0);
                }
                current.append(ch);
            }
            if (current.length() > 0) {
                out.add(current.toString());
            }
        }
        return out;
    }

    private static int createProgram(String vertexSrc, String fragmentSrc) throws IOException {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc);
        int prog = GLES20.glCreateProgram();
        if (prog == 0) {
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            throw new IOException("glCreateProgram 失败");
        }
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linkStatus[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new IOException("OpenGL 着色器链接失败: " + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src) throws IOException {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            throw new IOException("glCreateShader 失败");
        }
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IOException("OpenGL 着色器编译失败: " + log);
        }
        return shader;
    }
}
