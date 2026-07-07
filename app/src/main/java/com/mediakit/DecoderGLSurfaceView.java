package com.mediakit;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.AttributeSet;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 解码显示用的 GLSurfaceView。
 *
 * 创建一个 GL_TEXTURE_EXTERNAL_OES 纹理 + 关联的 SurfaceTexture，
 * 解码器把帧渲染进该 SurfaceTexture，GL 线程每帧把 OES 纹理画到屏幕。
 * SurfaceTexture 就绪后通过 {@link OnSurfaceReady} 回调交给 Controller
 * 包装成 Surface 喂给解码器。
 */
public class DecoderGLSurfaceView extends GLSurfaceView {

    public interface OnSurfaceReady {
        void onSurfaceTextureReady(SurfaceTexture st);
    }

    private OESRenderer mRenderer;

    public DecoderGLSurfaceView(Context context) {
        super(context);
        init();
    }

    public DecoderGLSurfaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setEGLContextClientVersion(2);
    }

    /** 必须在 onResume 前调用，用于注入回调并创建 Renderer。 */
    public void setOnSurfaceReady(OnSurfaceReady cb) {
        if (mRenderer == null) {
            mRenderer = new OESRenderer(cb);
            setRenderer(mRenderer);
            setRenderMode(RENDERMODE_CONTINUOUSLY);
        }
    }

    static class OESRenderer implements Renderer {
        private static final String VERT =
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "uniform mat4 uSTMatrix;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "  gl_Position = aPosition;\n" +
            "  vTexCoord = (uSTMatrix * aTexCoord).xy;\n" +
            "}\n";
        private static final String FRAG =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES uTexture;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(uTexture, vTexCoord);\n" +
            "}\n";

        private final OnSurfaceReady cb;
        private int mProgram;
        private int mTexId;
        private SurfaceTexture mST;
        private final float[] mSTMatrix = new float[16];
        private FloatBuffer mPosBuf;
        private FloatBuffer mTcBuf;

        private static final float[] POS = { -1f,-1f, 1f,-1f, -1f,1f, 1f,1f };
        private static final float[] TC  = { 0f,0f,   1f,0f,   0f,1f,  1f,1f };

        OESRenderer(OnSurfaceReady cb) { this.cb = cb; }

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            mProgram = buildProgram();
            mPosBuf = toBuffer(POS);
            mTcBuf  = toBuffer(TC);

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            mTexId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            mST = new SurfaceTexture(mTexId);
            cb.onSurfaceTextureReady(mST);
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int w, int h) {
            GLES20.glViewport(0, 0, w, h);
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            if (mST == null) return;
            mST.updateTexImage();
            mST.getTransformMatrix(mSTMatrix);

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(mProgram);
            int aPos = GLES20.glGetAttribLocation(mProgram, "aPosition");
            int aTc  = GLES20.glGetAttribLocation(mProgram, "aTexCoord");
            int uST  = GLES20.glGetUniformLocation(mProgram, "uSTMatrix");
            int uTex = GLES20.glGetUniformLocation(mProgram, "uTexture");

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexId);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glUniformMatrix4fv(uST, 1, false, mSTMatrix, 0);

            mPosBuf.position(0);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, mPosBuf);
            mTcBuf.position(0);
            GLES20.glEnableVertexAttribArray(aTc);
            GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 8, mTcBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPos);
            GLES20.glDisableVertexAttribArray(aTc);
        }

        private static int buildProgram() {
            int vs = compile(GLES20.GL_VERTEX_SHADER, VERT);
            int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAG);
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            return p;
        }

        private static int compile(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            return s;
        }

        private static FloatBuffer toBuffer(float[] arr) {
            ByteBuffer bb = ByteBuffer.allocateDirect(arr.length * 4);
            bb.order(ByteOrder.nativeOrder());
            FloatBuffer fb = bb.asFloatBuffer();
            fb.put(arr);
            fb.position(0);
            return fb;
        }
    }
}
