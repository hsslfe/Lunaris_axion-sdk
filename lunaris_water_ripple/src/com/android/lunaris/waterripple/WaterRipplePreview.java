// SPDX-License-Identifier: Apache-2.0
package com.android.lunaris.waterripple;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Choreographer;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.TextureView;
import android.view.Window;

import static com.android.lunaris.waterripple.WaterRippleView.EFFECT_WATER;
import static com.android.lunaris.waterripple.WaterRippleView.EFFECT_WATERCOLOR;

/** Render the real unlock shaders inside the Settings hierarchy, including its clip and scale. */
public final class WaterRipplePreview extends TextureView implements TextureView.SurfaceTextureListener {
    private static final String TAG = "WaterRipplePreview";
    private final Window window;
    private final Bitmap scene;
    private final int mAnimation;
    private final boolean highRate;
    private final boolean wide;
    private final Runnable done;
    private Renderer renderer;
    private boolean cancelled;
    private float xFraction;
    private float yFraction;
    private boolean ready;
    private float durationScale = 1f;

    public WaterRipplePreview(Context context, Window window, Bitmap scene, int style,
            boolean highRate, boolean wide, Runnable done) {
        super(context);
        this.window = window;
        this.scene = scene;
        this.mAnimation = style;
        this.highRate = highRate;
        this.wide = wide && style == EFFECT_WATER;
        this.done = done;
        setOpaque(false);
        setSurfaceTextureListener(this);
    }

    public void play(int x, int y) {
        play(x, y, 100);
    }

    /** Scale the shader simulation and fade together, preserving the OS animator scale. */
    public void play(int x, int y, int durationPercent) {
        durationScale = durationPercent > 0 ? durationPercent / 100f : 1f;
        xFraction = x / (float) Math.max(1, getWidth());
        yFraction = y / (float) Math.max(1, getHeight());
        ready = true;
        if (isAvailable()) begin(getSurfaceTexture());
    }

    private void begin(SurfaceTexture texture) {
        if (cancelled || !ready || renderer != null || texture == null) return;
        renderer = new Renderer(texture);
        renderer.start();
    }

    public void cancel() {
        cancelled = true;
        if (renderer != null) renderer.stop();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) { begin(t); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {
        if (!cancelled) done.run();
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture t) {}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
        cancel();
        return true;
    }
    @Override protected void onDetachedFromWindow() {
        cancel();
        super.onDetachedFromWindow();
    }

    private final class Renderer implements Choreographer.FrameCallback {
        private final HandlerThread thread = new HandlerThread(TAG);
        private final int width = getWidth();
        private final int height = getHeight();
        private final long duration = Math.max(1L, Math.round((wide ? 1400f : 800f)
                * durationScale * ValueAnimator.getDurationScale()));
        private Handler worker;
        private Choreographer choreographer;
        private volatile boolean mStopped;
        private EGLDisplay mDisplay = EGL14.EGL_NO_DISPLAY;
        private EGLContext mContext = EGL14.EGL_NO_CONTEXT;
        private EGLSurface mEglSurface = EGL14.EGL_NO_SURFACE;
        private Surface mSurface;
        private long mNativeHandle;
        private long firstFrame;

        Renderer(SurfaceTexture texture) { mSurface = new Surface(texture); }

        void start() {
            thread.start();
            worker = new Handler(thread.getLooper());
            worker.post(this::initialize);
        }

        void stop() {
            if (mStopped) return;
            mStopped = true;
            worker.post(this::release);
        }

        private void initialize() {
            try {
                if (mStopped) return;
                initEgl();
                mNativeHandle = WaterRippleNative.create(width, height, xFraction, yFraction,
                        mAnimation, highRate, wide, mAnimation == EFFECT_WATER);
                require(mNativeHandle != 0);
                if (mAnimation == EFFECT_WATERCOLOR) {
                    uploadResource(1, R.drawable.watercolor_mask1);
                    uploadResource(2, R.drawable.watercolor_mask2);
                    uploadResource(3, R.drawable.watercolor_mask3);
                    uploadResource(4, R.drawable.watercolor_noise);
                    uploadResource(5, R.drawable.waterbrush_tube);
                } else {
                    uploadResource(1, R.drawable.water_ripple_reflection);
                }
                if (mStopped) return;
                if (scene != null) {
                    uploadScene(scene);
                } else {
                    copyWindow(0);
                }
            } catch (RuntimeException | LinkageError | OutOfMemoryError e) {
                fail(e);
            }
        }

        private void copyWindow(int attempt) {
            if (mStopped) return;
            int limit = mAnimation == EFFECT_WATER ? 2048 : 1024;
            float scale = Math.min(1f, limit / (float) Math.max(width, height));
            Bitmap pixels = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
            PixelCopy.request(window, pixels, result -> {
                try {
                    if (mStopped) return;
                    if (result == PixelCopy.ERROR_SOURCE_NO_DATA && attempt < 2) {
                        worker.postDelayed(() -> {
                            try {
                                copyWindow(attempt + 1);
                            } catch (RuntimeException | OutOfMemoryError error) {
                                fail(error);
                            }
                        }, 32);
                        return;
                    }
                    if (result != PixelCopy.SUCCESS) throw new IllegalStateException("PixelCopy " + result);
                    uploadScene(pixels);
                } catch (RuntimeException | LinkageError | OutOfMemoryError e) {
                    fail(e);
                } finally {
                    pixels.recycle();
                }
            }, worker);
        }

        private void uploadScene(Bitmap pixels) {
            require(WaterRippleNative.upload(mNativeHandle, 0, pixels));
            choreographer = Choreographer.getInstance();
            choreographer.postFrameCallback(this);
        }

        private void uploadResource(int slot, int resourceId) {
            if (mStopped) return;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeResource(getResources(), resourceId, options);
            if (bitmap == null) throw new IllegalStateException("Effect texture unavailable");
            try {
                require(WaterRippleNative.upload(mNativeHandle, slot, bitmap));
            } finally {
                bitmap.recycle();
            }
        }

        private void initEgl() {
            mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] versions = new int[2];
            require(EGL14.eglInitialize(mDisplay, versions, 0, versions, 1));
            int[] attributes = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            require(EGL14.eglChooseConfig(mDisplay, attributes, 0, configs, 0, 1, count, 0)
                    && count[0] > 0);
            mContext = EGL14.eglCreateContext(mDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            require(mContext != EGL14.EGL_NO_CONTEXT);
            mEglSurface = EGL14.eglCreateWindowSurface(mDisplay, configs[0], mSurface,
                    new int[] {EGL14.EGL_NONE}, 0);
            require(mEglSurface != EGL14.EGL_NO_SURFACE);
            require(EGL14.eglMakeCurrent(mDisplay, mEglSurface, mEglSurface, mContext));
        }
        @Override public void doFrame(long now) {
            if (mStopped) return;
            try {
                if (firstFrame == 0) firstFrame = now;
                long elapsed = now - firstFrame;
                float progress = Math.min(1f, elapsed / (duration * 1_000_000f));
                float opacity = Math.min(1f, (1f - progress) / .3f);
                require(WaterRippleNative.draw(mNativeHandle, elapsed, opacity, 800f / duration));
                require(EGL14.eglSwapBuffers(mDisplay, mEglSurface));
                if (progress < 1f) choreographer.postFrameCallback(this);
                else post(done);
            } catch (RuntimeException | LinkageError | OutOfMemoryError e) {
                fail(e);
            }
        }

        private void fail(Throwable error) {
            if (!mStopped) {
                Log.w(TAG, "Cannot render native unlock preview", error);
                post(done);
            }
        }

        private void require(boolean ok) {
            if (!ok) throw new IllegalStateException("Native renderer failed: " + EGL14.eglGetError());
        }

        private void release() {
            if (choreographer != null) choreographer.removeFrameCallback(this);
            if (mNativeHandle != 0) {
                WaterRippleNative.destroy(mNativeHandle);
                mNativeHandle = 0;
            }
            if (mDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (mEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(mDisplay, mEglSurface);
                    mEglSurface = EGL14.EGL_NO_SURFACE;
                }
                if (mContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(mDisplay, mContext);
                    mContext = EGL14.EGL_NO_CONTEXT;
                }
                EGL14.eglTerminate(mDisplay);
                EGL14.eglReleaseThread();
                mDisplay = EGL14.EGL_NO_DISPLAY;
            }
            if (mSurface != null) {
                mSurface.release();
                mSurface = null;
            }
            thread.quitSafely();
        }
    }
}
