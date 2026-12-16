package com.ahmed.reelscutterstudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

public class VideoRenderEngine {

    private static final int OUT_W = 1080;
    private static final int OUT_H = 1920;
    private static final int FPS = 30;
    private static final long SHRINK_TRIGGER_MS = 1400L;
    private static final long SHRINK_DURATION_MS = 900L;

    public interface ProgressCallback {
        void onProgress(float progress);
    }

    private static Typeface loadAssetFont(Context context, String assetPath, Typeface fallback) {
        try {
            return Typeface.createFromAsset(context.getAssets(), assetPath);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static ReelModels.RenderedClipResult renderCandidateToMp4(
            Context context,
            Uri videoUri,
            ReelModels.ReelCandidate candidate,
            ProgressCallback callback
    ) throws Exception {
        File workDir = new File(context.getCacheDir(), "reels_render_" + candidate.id);
        workDir.mkdirs();
        File rawVideoFile = new File(workDir, candidate.id + "_video_only.mp4");
        File outDir = new File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ReelsCutterStudio");
        outDir.mkdirs();
        File outFile = new File(outDir, candidate.id + "_1080x1920_30fps.mp4");

        // Load embedded Arabic typography (Kufi for headings & focal words, Naskh for Qur'an, Sans Arabic for body)
        Typeface kufiBold = loadAssetFont(context, "fonts/noto_kufi_bold.ttf", Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        Typeface naskhBold = loadAssetFont(context, "fonts/noto_naskh_bold.ttf", Typeface.create(Typeface.SERIF, Typeface.BOLD));
        Typeface sansArabicBold = loadAssetFont(context, "fonts/noto_sans_arabic_bold.ttf", Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        // Probe video dimensions & rotation once
        int probeW = 1080;
        int probeH = 1920;
        int rotationDeg = 0;
        MediaMetadataRetriever probeRetriever = new MediaMetadataRetriever();
        try {
            probeRetriever.setDataSource(context, videoUri);
            String wStr = probeRetriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = probeRetriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rStr = probeRetriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (wStr != null) probeW = Math.max(16, Integer.parseInt(wStr));
            if (hStr != null) probeH = Math.max(16, Integer.parseInt(hStr));
            if (rStr != null) rotationDeg = Integer.parseInt(rStr);
        } catch (Throwable ignored) {
        } finally {
            try { probeRetriever.release(); } catch (Throwable ignored) {}
        }

        int displayW = (rotationDeg == 90 || rotationDeg == 270) ? probeH : probeW;
        int displayH = (rotationDeg == 90 || rotationDeg == 270) ? probeW : probeH;

        // Fast sequential hardware decoder with automatic fallback to MediaMetadataRetriever
        SequentialHardwareDecoder fastDecoder = null;
        MediaMetadataRetriever fallbackRetriever = null;
        try {
            fastDecoder = new SequentialHardwareDecoder(context, videoUri, displayW, displayH, candidate.startMs, candidate.endMs);
        } catch (Throwable ignored) {
            if (fastDecoder != null) {
                fastDecoder.release();
                fastDecoder = null;
            }
            fallbackRetriever = new MediaMetadataRetriever();
            fallbackRetriever.setDataSource(context, videoUri);
        }

        long durationMs = Math.max(1500L, candidate.endMs - candidate.startMs);
        int totalFrames = Math.max(15, (int) ((durationMs / 1000.0) * FPS));

        // Pre-render static "النور الهادي" background once for instant per-frame blitting
        Bitmap staticBgBitmap = buildStaticBackgroundBitmap(candidate.id, kufiBold, sansArabicBold);

        MediaFormat encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OUT_W, OUT_H);
        encoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        encoderFormat.setInteger(MediaFormat.KEY_BIT_RATE, 6_500_000);
        encoderFormat.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        encoderFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface inputSurface = encoder.createInputSurface();
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(rawVideoFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int[] videoTrackIndex = new int[]{-1};
        boolean[] muxerStarted = new boolean[]{false};

        Paint speakerCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        speakerCardPaint.setColor(Color.parseColor("#EFE8DC"));

        Paint speakerBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        speakerBorderPaint.setColor(Color.parseColor("#C59B38"));
        speakerBorderPaint.setStrokeWidth(5f);
        speakerBorderPaint.setStyle(Paint.Style.STROKE);

        Paint bitmapDrawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

        Paint captionShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        captionShadowPaint.setColor(Color.argb(26, 18, 38, 32));

        Paint captionBoxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint captionBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        captionBorderPaint.setStrokeWidth(3.5f);
        captionBorderPaint.setStyle(Paint.Style.STROKE);

        Paint geomPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        geomPaint.setColor(Color.parseColor("#1B5E4B"));
        geomPaint.setStrokeWidth(4.5f);
        geomPaint.setStyle(Paint.Style.STROKE);

        Paint geomFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        geomFillPaint.setColor(Color.argb(28, 27, 94, 75));
        geomFillPaint.setStyle(Paint.Style.FILL);

        Paint geomAccentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        geomAccentPaint.setColor(Color.parseColor("#C59B38"));
        geomAccentPaint.setStyle(Paint.Style.FILL);

        Paint innerBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        innerBarPaint.setColor(Color.parseColor("#C59B38"));

        TextPaint captionTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        captionTextPaint.setTextSize(56f);

        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        boolean shrinkTriggered = false;

        try {
            for (int frameIndex = 0; frameIndex < totalFrames; frameIndex++) {
                long relMs = (frameIndex * 1000L) / FPS;
                long absTimeUs = (candidate.startMs + relMs) * 1000L;

                Bitmap sourceFrame;
                boolean ownsBitmap;
                if (fastDecoder != null) {
                    sourceFrame = fastDecoder.getFrameAtOrBefore(absTimeUs);
                    ownsBitmap = false; // Reused internal buffer inside SequentialHardwareDecoder
                } else {
                    sourceFrame = fallbackRetriever.getFrameAtTime(absTimeUs, MediaMetadataRetriever.OPTION_CLOSEST);
                    ownsBitmap = true;
                }

                Canvas canvas = null;
                try {
                    canvas = inputSurface.lockCanvas(null);
                } catch (Throwable ignored) {
                }

                if (canvas != null) {
                    try {
                        // 1. Blit pre-rendered Warm Editorial ("النور الهادي") background
                        canvas.drawBitmap(staticBgBitmap, 0f, 0f, null);

                        // 2. Speaker frame: smooth cubic ease-out shrink, then 100% STATIC (zero zoom oscillation)
                        float linearT = Math.max(0f, Math.min(1f, (relMs - SHRINK_TRIGGER_MS) / (float) SHRINK_DURATION_MS));
                        if (linearT > 0f) {
                            shrinkTriggered = true;
                        }
                        float shrinkEase = 1f - (float) Math.pow(1f - linearT, 3.0);

                        float baseLeft = 72f;
                        float baseTop = 175f;
                        float baseRight = OUT_W - 72f;
                        float baseBottom = 940f;

                        float targetLeft = OUT_W * 0.42f;
                        float targetTop = 210f;
                        float targetRight = OUT_W - 64f;
                        float targetBottom = 730f;

                        float boxLeft = baseLeft + (targetLeft - baseLeft) * shrinkEase;
                        float boxTop = baseTop + (targetTop - baseTop) * shrinkEase;
                        float boxRight = baseRight + (targetRight - baseRight) * shrinkEase;
                        float boxBottom = baseBottom + (targetBottom - baseBottom) * shrinkEase;

                        RectF speakerRect = new RectF(boxLeft, boxTop, boxRight, boxBottom);
                        canvas.drawRoundRect(speakerRect, 36f, 36f, speakerCardPaint);

                        if (sourceFrame != null && !sourceFrame.isRecycled()) {
                            int srcW = sourceFrame.getWidth();
                            int srcH = sourceFrame.getHeight();
                            float dstW = speakerRect.width();
                            float dstH = speakerRect.height();
                            float scale = Math.max(dstW / srcW, dstH / srcH);
                            float scaledW = srcW * scale;
                            float scaledH = srcH * scale;
                            float left = speakerRect.centerX() - (scaledW / 2f);
                            float top = speakerRect.centerY() - (scaledH / 2f);
                            RectF drawRect = new RectF(left, top, left + scaledW, top + scaledH);

                            canvas.save();
                            canvas.clipRect(speakerRect);
                            canvas.drawBitmap(sourceFrame, null, drawRect, bitmapDrawPaint);
                            canvas.restore();
                        }
                        canvas.drawRoundRect(speakerRect, 36f, 36f, speakerBorderPaint);

                        // 3. Active Caption Chunk & Scene-Adaptive Non-Emoji Geometric Animation
                        ReelModels.CaptionChunk activeChunk = null;
                        long absNow = candidate.startMs + relMs;
                        for (ReelModels.CaptionChunk c : candidate.chunks) {
                            if (absNow >= c.startMs && absNow <= c.endMs) {
                                activeChunk = c;
                                break;
                            }
                        }
                        if (activeChunk == null && !candidate.chunks.isEmpty()) {
                            activeChunk = candidate.chunks.get(candidate.chunks.size() - 1);
                        }

                        int sceneVariant = (activeChunk != null) ? activeChunk.sceneVariant : 0;
                        long chunkStartForScene = (activeChunk != null) ? activeChunk.startMs : candidate.startMs;
                        long chunkElapsedForScene = Math.max(0L, absNow - chunkStartForScene);
                        if (shrinkEase > 0.04f) {
                            drawMotionGraphicScene(
                                    canvas,
                                    OUT_W * 0.235f,
                                    470f,
                                    frameIndex,
                                    chunkElapsedForScene,
                                    sceneVariant,
                                    shrinkEase,
                                    kufiBold,
                                    geomPaint,
                                    geomFillPaint,
                                    geomAccentPaint
                            );
                        }

                        // 4. Caption Card with Fade + Pop Entrance & Mixed Arabic Typography
                        String captionStr = (activeChunk != null) ? activeChunk.text : candidate.captionText;
                        boolean isQuran = (activeChunk != null) && activeChunk.isQuran;
                        long chunkStart = (activeChunk != null) ? activeChunk.startMs : candidate.startMs;
                        long chunkEnd = (activeChunk != null) ? activeChunk.endMs : candidate.endMs;
                        long chunkElapsed = Math.max(0L, absNow - chunkStart);
                        long chunkDur = Math.max(400L, chunkEnd - chunkStart);

                        float entranceT = Math.min(1f, chunkElapsed / 210f);
                        float popEase = 1f - (float) Math.pow(1f - entranceT, 3.0);
                        int alpha = Math.max(30, Math.min(255, (int) (popEase * 255f)));
                        float slideY = (1f - popEase) * 22f;
                        float popScale = 0.94f + (0.06f * popEase);

                        RectF captionBox = new RectF(72f, 1020f, OUT_W - 72f, 1680f);

                        canvas.save();
                        canvas.translate(0f, slideY);
                        canvas.scale(popScale, popScale, captionBox.centerX(), captionBox.centerY());

                        RectF shadowBox = new RectF(captionBox.left + 6f, captionBox.top + 12f, captionBox.right + 6f, captionBox.bottom + 12f);
                        captionShadowPaint.setAlpha((int) (28 * popEase));
                        canvas.drawRoundRect(shadowBox, 32f, 32f, captionShadowPaint);

                        if (isQuran) {
                            captionBoxPaint.setColor(Color.parseColor("#1B5E4B"));
                            captionBorderPaint.setColor(Color.parseColor("#C59B38"));
                            captionTextPaint.setTypeface(naskhBold);
                            captionTextPaint.setTextSize(60f);
                            captionTextPaint.setColor(Color.parseColor("#FAF7F2"));
                        } else {
                            captionBoxPaint.setColor(Color.parseColor("#FAF7F2"));
                            captionBorderPaint.setColor(Color.parseColor("#1B5E4B"));
                            captionTextPaint.setTypeface(sansArabicBold);
                            captionTextPaint.setTextSize(56f);
                            captionTextPaint.setColor(Color.parseColor("#122620"));
                        }
                        captionBoxPaint.setAlpha(alpha);
                        captionBorderPaint.setAlpha(alpha);
                        captionTextPaint.setAlpha(alpha);

                        canvas.drawRoundRect(captionBox, 32f, 32f, captionBoxPaint);
                        canvas.drawRoundRect(captionBox, 32f, 32f, captionBorderPaint);

                        innerBarPaint.setAlpha(alpha);
                        canvas.drawRoundRect(
                                new RectF(captionBox.centerX() - 70f, captionBox.top + 28f, captionBox.centerX() + 70f, captionBox.top + 36f),
                                4f, 4f, innerBarPaint
                        );

                        CharSequence styledCaption = buildStyledCaptionSequence(
                                captionStr,
                                isQuran,
                                chunkElapsed,
                                chunkDur,
                                kufiBold,
                                naskhBold
                        );

                        int textWidth = Math.max(200, (int) (captionBox.width() - 84f));
                        StaticLayout staticLayout = StaticLayout.Builder
                                .obtain(styledCaption, 0, styledCaption.length(), captionTextPaint, textWidth)
                                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                                .setLineSpacing(16f, 1.18f)
                                .setIncludePad(false)
                                .build();

                        canvas.save();
                        float textY = captionBox.centerY() - (staticLayout.getHeight() / 2f) + 8f;
                        canvas.translate(captionBox.left + 42f, Math.max(captionBox.top + 48f, textY));
                        staticLayout.draw(canvas);
                        canvas.restore();

                        canvas.restore();
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas);
                    }
                }

                if (ownsBitmap && sourceFrame != null) {
                    sourceFrame.recycle();
                }

                drainEncoder(encoder, muxer, bufferInfo, false, videoTrackIndex, muxerStarted);
                if (callback != null) {
                    callback.onProgress(((frameIndex + 1) / (float) totalFrames) * 0.78f);
                }
            }

            encoder.signalEndOfInputStream();
            drainEncoder(encoder, muxer, bufferInfo, true, videoTrackIndex, muxerStarted);
        } finally {
            if (fastDecoder != null) fastDecoder.release();
            if (fallbackRetriever != null) {
                try { fallbackRetriever.release(); } catch (Throwable ignored) {}
            }
            if (!staticBgBitmap.isRecycled()) staticBgBitmap.recycle();
            try { inputSurface.release(); } catch (Throwable ignored) {}
            try { encoder.stop(); } catch (Throwable ignored) {}
            encoder.release();
            if (muxerStarted[0]) {
                try { muxer.stop(); } catch (Throwable ignored) {}
            }
            muxer.release();
        }

        // Mix original audio + real non-musical shrink cue PCM into final MP4
        boolean mixedWithSfx = false;
        if (shrinkTriggered) {
            mixedWithSfx = mixOriginalAudioWithSfxToMp4(
                    context,
                    videoUri,
                    rawVideoFile,
                    candidate.startMs,
                    candidate.endMs,
                    SHRINK_TRIGGER_MS,
                    outFile
            );
        }
        if (!mixedWithSfx) {
            muxOriginalAudioPassthrough(context, videoUri, rawVideoFile, candidate.startMs, candidate.endMs, outFile);
        }

        if (rawVideoFile.exists()) rawVideoFile.delete();

        String gallerySavedPath = saveRenderedVideoToGallery(context, outFile, candidate.id + "_1080x1920_30fps");
        if (callback != null) callback.onProgress(1f);

        String label = candidate.id + " • " + ReelModels.formatTime(candidate.startMs) + " - "
                + ReelModels.formatTime(candidate.endMs) + " (1080p 30fps • النور الهادي v1.0)";
        return new ReelModels.RenderedClipResult(
                candidate.id,
                label,
                gallerySavedPath != null ? gallerySavedPath : outFile.getAbsolutePath(),
                Math.max(1L, durationMs / 1000L)
        );
    }

    private static Bitmap buildStaticBackgroundBitmap(String clipId, Typeface kufiBold, Typeface sansArabicBold) {
        Bitmap bmp = Bitmap.createBitmap(OUT_W, OUT_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setShader(new LinearGradient(
                0f, 0f, 0f, OUT_H,
                Color.parseColor("#FAF7F2"),
                Color.parseColor("#EFE8DC"),
                Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0f, 0f, OUT_W, OUT_H, bgPaint);

        Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        gridPaint.setColor(Color.argb(22, 27, 94, 75));
        gridPaint.setStrokeWidth(2f);
        gridPaint.setStyle(Paint.Style.STROKE);
        for (float gx = 0f; gx <= OUT_W; gx += 120f) {
            canvas.drawLine(gx, 0f, gx, OUT_H, gridPaint);
        }
        for (float gy = 0f; gy <= OUT_H; gy += 120f) {
            canvas.drawLine(0f, gy, OUT_W, gy, gridPaint);
        }

        Paint stipplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        stipplePaint.setColor(Color.argb(32, 197, 155, 56));
        stipplePaint.setStyle(Paint.Style.FILL);
        for (int s = 0; s < 36; s++) {
            float sx = ((s * 293) % (OUT_W - 80)) + 40f;
            float sy = ((s * 509) % (OUT_H - 120)) + 60f;
            canvas.drawCircle(sx, sy, 3.2f, stipplePaint);
        }

        Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        badgePaint.setColor(Color.parseColor("#1B5E4B"));
        RectF headerPill = new RectF(72f, 76f, 340f, 134f);
        canvas.drawRoundRect(headerPill, 20f, 20f, badgePaint);

        TextPaint headerTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        headerTextPaint.setTypeface(kufiBold);
        headerTextPaint.setColor(Color.parseColor("#FAF7F2"));
        headerTextPaint.setTextSize(30f);
        canvas.drawText("النور الهادي", 112f, 114f, headerTextPaint);

        TextPaint subHeaderPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        subHeaderPaint.setTypeface(sansArabicBold);
        subHeaderPaint.setColor(Color.parseColor("#1B5E4B"));
        subHeaderPaint.setTextSize(28f);
        canvas.drawText(clipId, 366f, 114f, subHeaderPaint);

        return bmp;
    }

    /**
     * Hardware-accelerated sequential video frame decoder using MediaCodec + EGL14 + SurfaceTexture.
     * Decodes forward in a single pass instead of re-seeking from keyframes on every frame.
     */
    private static class SequentialHardwareDecoder implements SurfaceTexture.OnFrameAvailableListener {

        private static final String VERTEX_SHADER =
                "uniform mat4 uMVPMatrix;\n" +
                "uniform mat4 uSTMatrix;\n" +
                "attribute vec4 aPosition;\n" +
                "attribute vec4 aTextureCoord;\n" +
                "varying vec2 vTextureCoord;\n" +
                "void main() {\n" +
                "  gl_Position = uMVPMatrix * aPosition;\n" +
                "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n" +
                "}\n";

        private static final String FRAGMENT_SHADER =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTextureCoord;\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTexture, vTextureCoord);\n" +
                "}\n";

        private final MediaExtractor extractor;
        private final MediaCodec decoder;
        private final HandlerThread callbackThread;
        private final SurfaceTexture surfaceTexture;
        private final Surface decoderSurface;

        private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

        private int programId = 0;
        private int textureId = 0;
        private int uMVPMatrixHandle = 0;
        private int uSTMatrixHandle = 0;
        private int aPositionHandle = 0;
        private int aTextureHandle = 0;

        private final float[] mvpMatrix = new float[16];
        private final float[] stMatrix = new float[16];
        private final FloatBuffer quadVertices;

        private final int outW;
        private final int outH;
        private final long maxEndUs;
        private final ByteBuffer pixelBuffer;
        private final Bitmap reusableBitmap;

        private final Object frameSyncLock = new Object();
        private boolean frameAvailable = false;

        private boolean inputEos = false;
        private boolean outputEos = false;
        private long lastDecodedPtsUs = Long.MIN_VALUE;
        private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        SequentialHardwareDecoder(
                Context context,
                Uri videoUri,
                int displayW,
                int displayH,
                long startMs,
                long endMs
        ) throws Exception {
            // Downscale decode target to match speaker box resolution (max 720px) for fast GPU readback
            int maxDim = Math.max(displayW, displayH);
            float scale = maxDim > 720 ? (720f / maxDim) : 1f;
            this.outW = Math.max(64, (Math.round(displayW * scale) / 2) * 2);
            this.outH = Math.max(64, (Math.round(displayH * scale) / 2) * 2);
            this.maxEndUs = (endMs + 600L) * 1000L;

            this.pixelBuffer = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder());
            this.reusableBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);

            // Flip Y in MVP matrix so glReadPixels matches Android Bitmap top-down row order
            float[] quadData = new float[]{
                    -1.0f, -1.0f, 0f, 0f, 1f,
                     1.0f, -1.0f, 0f, 1f, 1f,
                    -1.0f,  1.0f, 0f, 0f, 0f,
                     1.0f,  1.0f, 0f, 1f, 0f
            };
            this.quadVertices = ByteBuffer.allocateDirect(quadData.length * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            this.quadVertices.put(quadData).position(0);
            Matrix.setIdentityM(mvpMatrix, 0);

            this.callbackThread = new HandlerThread("ReelsDecoderGL");
            this.callbackThread.start();
            Handler callbackHandler = new Handler(callbackThread.getLooper());

            initEglPbuffer(outW, outH);
            initGlShaderAndTexture();

            this.surfaceTexture = new SurfaceTexture(textureId);
            this.surfaceTexture.setOnFrameAvailableListener(this, callbackHandler);
            this.decoderSurface = new Surface(surfaceTexture);

            this.extractor = new MediaExtractor();
            this.extractor.setDataSource(context, videoUri, null);

            int videoTrack = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    format = fmt;
                    extractor.selectTrack(i);
                    break;
                }
            }
            if (videoTrack < 0 || format == null) {
                throw new IllegalStateException("No video track found");
            }

            long seekUs = Math.max(0L, startMs * 1000L);
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            String mime = format.getString(MediaFormat.KEY_MIME);
            this.decoder = MediaCodec.createDecoderByType(mime);
            this.decoder.configure(format, decoderSurface, null, 0);
            this.decoder.start();
        }

        @Override
        public void onFrameAvailable(SurfaceTexture st) {
            synchronized (frameSyncLock) {
                frameAvailable = true;
                frameSyncLock.notifyAll();
            }
        }

        Bitmap getFrameAtOrBefore(long targetTimeUs) {
            if (lastDecodedPtsUs >= targetTimeUs - 8_000L || outputEos) {
                return reusableBitmap;
            }

            int safetyIterations = 0;
            while (!outputEos && lastDecodedPtsUs < targetTimeUs - 8_000L && safetyIterations < 3000) {
                safetyIterations++;

                if (!inputEos) {
                    int inIndex = decoder.dequeueInputBuffer(5000L);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            long sampleTimeUs = extractor.getSampleTime();
                            if (sampleSize < 0 || sampleTimeUs > maxEndUs) {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputEos = true;
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, sampleSize, sampleTimeUs, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(bufferInfo, 5000L);
                if (outIndex >= 0) {
                    boolean isEos = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    long ptsUs = bufferInfo.presentationTimeUs;
                    boolean shouldRender = (bufferInfo.size > 0) && (ptsUs >= targetTimeUs - 16_000L || isEos);

                    if (shouldRender) {
                        synchronized (frameSyncLock) {
                            frameAvailable = false;
                        }
                        decoder.releaseOutputBuffer(outIndex, true);
                        if (awaitAndBlitToBitmap()) {
                            lastDecodedPtsUs = ptsUs;
                        }
                    } else {
                        // Drop intermediate frames directly in hardware without GPU readback
                        decoder.releaseOutputBuffer(outIndex, false);
                        if (bufferInfo.size > 0) {
                            lastDecodedPtsUs = ptsUs;
                        }
                    }

                    if (isEos) {
                        outputEos = true;
                    }
                }
            }

            return reusableBitmap;
        }

        private boolean awaitAndBlitToBitmap() {
            synchronized (frameSyncLock) {
                long deadline = System.currentTimeMillis() + 2000L;
                while (!frameAvailable) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        return false;
                    }
                    try {
                        frameSyncLock.wait(remaining);
                    } catch (InterruptedException ie) {
                        return false;
                    }
                }
                frameAvailable = false;
            }

            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(stMatrix);

            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glUseProgram(programId);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

            quadVertices.position(0);
            GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices);
            GLES20.glEnableVertexAttribArray(aPositionHandle);

            quadVertices.position(3);
            GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, quadVertices);
            GLES20.glEnableVertexAttribArray(aTextureHandle);

            GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mvpMatrix, 0);
            GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glFinish();

            pixelBuffer.rewind();
            GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer);
            pixelBuffer.rewind();
            reusableBitmap.copyPixelsFromBuffer(pixelBuffer);
            return true;
        }

        private void initEglPbuffer(int width, int height) {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1);

            int[] attribList = new int[]{
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0);

            int[] contextAttribs = new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0);

            int[] surfaceAttribs = new int[]{
                    EGL14.EGL_WIDTH, width,
                    EGL14.EGL_HEIGHT, height,
                    EGL14.EGL_NONE
            };
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfaceAttribs, 0);
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        }

        private void initGlShaderAndTexture() {
            int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
            programId = GLES20.glCreateProgram();
            GLES20.glAttachShader(programId, vs);
            GLES20.glAttachShader(programId, fs);
            GLES20.glLinkProgram(programId);

            aPositionHandle = GLES20.glGetAttribLocation(programId, "aPosition");
            aTextureHandle = GLES20.glGetAttribLocation(programId, "aTextureCoord");
            uMVPMatrixHandle = GLES20.glGetUniformLocation(programId, "uMVPMatrix");
            uSTMatrixHandle = GLES20.glGetUniformLocation(programId, "uSTMatrix");

            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            textureId = textures[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        private static int compileShader(int type, String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            return shader;
        }

        void release() {
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Throwable ignored) {}
            try { if (extractor != null) extractor.release(); } catch (Throwable ignored) {}
            try { if (decoderSurface != null) decoderSurface.release(); } catch (Throwable ignored) {}
            try { if (surfaceTexture != null) surfaceTexture.release(); } catch (Throwable ignored) {}
            try { if (callbackThread != null) callbackThread.quitSafely(); } catch (Throwable ignored) {}
            try {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                    EGL14.eglTerminate(eglDisplay);
                }
            } catch (Throwable ignored) {}
            try { if (reusableBitmap != null && !reusableBitmap.isRecycled()) reusableBitmap.recycle(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Applies word-level golden highlighting for Qur'anic verses and Kufi bold emphasis
     * on the key focal word for standard speech chunks.
     */
    private static CharSequence buildStyledCaptionSequence(
            String text,
            boolean isQuran,
            long chunkElapsedMs,
            long chunkDurMs,
            Typeface kufiBold,
            Typeface naskhBold
    ) {
        if (text == null || text.trim().isEmpty()) return "";
        SpannableString span = new SpannableString(text);
        List<int[]> wordBounds = new ArrayList<>();
        int len = text.length();
        int idx = 0;
        while (idx < len) {
            while (idx < len && Character.isWhitespace(text.charAt(idx))) idx++;
            if (idx >= len) break;
            int start = idx;
            while (idx < len && !Character.isWhitespace(text.charAt(idx))) idx++;
            wordBounds.add(new int[]{start, idx});
        }
        if (wordBounds.isEmpty()) return span;

        if (isQuran) {
            float progress = Math.max(0f, Math.min(0.999f, chunkElapsedMs / (float) Math.max(350L, chunkDurMs)));
            int activeWordIdx = Math.min(wordBounds.size() - 1, (int) (progress * wordBounds.size()));
            for (int w = 0; w < wordBounds.size(); w++) {
                int[] b = wordBounds.get(w);
                span.setSpan(new TypefaceSpan(naskhBold), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (w == activeWordIdx) {
                    span.setSpan(new ForegroundColorSpan(Color.parseColor("#F9D976")), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (w < activeWordIdx) {
                    span.setSpan(new ForegroundColorSpan(Color.parseColor("#EFE8DC")), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        } else {
            int bestIdx = 0;
            int bestLen = -1;
            for (int w = 0; w < wordBounds.size(); w++) {
                int[] b = wordBounds.get(w);
                int wLen = b[1] - b[0];
                if (wLen > bestLen) {
                    bestLen = wLen;
                    bestIdx = w;
                }
            }
            int[] best = wordBounds.get(bestIdx);
            span.setSpan(new TypefaceSpan(kufiBold), best[0], best[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(Color.parseColor("#1B5E4B")), best[0], best[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return span;
    }

    /**
     * Renders 10 custom, non-emoji vector motion-graphics scenes with keyframe entrance,
     * golden glow aura, ambient particles, and semantic illustration synchronized to speech.
     */
    private static void drawMotionGraphicScene(
            Canvas canvas,
            float cx,
            float cy,
            int frameIndex,
            long chunkElapsedMs,
            int variant,
            float visibilityEase,
            Typeface kufiBold,
            Paint strokePaint,
            Paint fillPaint,
            Paint accentPaint
    ) {
        // Smooth keyframe entrance per scene change (0 -> 1 in 280ms)
        float sceneEnterT = Math.min(1f, chunkElapsedMs / 280f);
        float sceneEase = 1f - (float) Math.pow(1f - sceneEnterT, 3.0);
        float masterAlpha = visibilityEase * (0.25f + 0.75f * sceneEase);

        int alpha = Math.max(20, Math.min(255, (int) (masterAlpha * 255f)));
        strokePaint.setAlpha(alpha);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        fillPaint.setAlpha((int) (34 * masterAlpha));
        accentPaint.setAlpha(alpha);

        Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        glowPaint.setStyle(Paint.Style.FILL);
        glowPaint.setColor(Color.argb((int) (36 * masterAlpha), 197, 155, 56));

        Paint thinGoldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        thinGoldPaint.setStyle(Paint.Style.STROKE);
        thinGoldPaint.setStrokeWidth(2.6f);
        thinGoldPaint.setStrokeCap(Paint.Cap.ROUND);
        thinGoldPaint.setColor(Color.argb((int) (210 * masterAlpha), 197, 155, 56));

        Paint cardStagePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        cardStagePaint.setStyle(Paint.Style.FILL);
        cardStagePaint.setColor(Color.argb((int) (175 * masterAlpha), 250, 247, 242));

        double t = frameIndex * 0.045;
        float floatY = (float) Math.sin(frameIndex * 0.07) * 7f;
        float scaleIn = 0.86f + 0.14f * sceneEase;

        canvas.save();
        canvas.translate(cx, cy + floatY);
        canvas.scale(scaleIn, scaleIn);

        // Editorial stage frame + soft golden radial aura
        canvas.drawCircle(0f, 0f, 148f, glowPaint);
        RectF stageCard = new RectF(-156f, -210f, 156f, 210f);
        canvas.drawRoundRect(stageCard, 34f, 34f, cardStagePaint);
        canvas.drawRoundRect(stageCard, 34f, 34f, thinGoldPaint);

        // Floating golden dust motes inside stage
        for (int p = 0; p < 7; p++) {
            float px = (float) Math.cos(t * 0.7 + p * 1.1) * (95f + (p % 3) * 18f);
            float py = (float) Math.sin(t * 0.9 + p * 1.5) * (135f + (p % 2) * 22f);
            float pr = 2.5f + (p % 3) * 1.2f;
            accentPaint.setAlpha((int) ((110 + 90 * Math.sin(t + p)) * masterAlpha));
            canvas.drawCircle(px, py, pr, accentPaint);
        }
        accentPaint.setAlpha(alpha);

        int mode = Math.abs(variant) % 10;
        switch (mode) {
            case 1: {
                // Rub-el-Hizb Octagonal Star + Rotating Celestial Rays (Qur'anic Verses)
                float pulse = 1f + 0.04f * (float) Math.sin(frameIndex * 0.09);
                canvas.scale(pulse, pulse);
                for (int r = 0; r < 12; r++) {
                    double ra = (r * Math.PI / 6.0) + t * 0.25;
                    canvas.drawLine(
                            (float) Math.cos(ra) * 116f, (float) Math.sin(ra) * 116f,
                            (float) Math.cos(ra) * 136f, (float) Math.sin(ra) * 136f,
                            thinGoldPaint
                    );
                }
                canvas.save();
                canvas.rotate((float) Math.toDegrees(t * 0.35));
                canvas.drawRect(-84f, -84f, 84f, 84f, fillPaint);
                canvas.drawRect(-84f, -84f, 84f, 84f, strokePaint);
                canvas.restore();

                canvas.save();
                canvas.rotate(45f - (float) Math.toDegrees(t * 0.35));
                canvas.drawRect(-84f, -84f, 84f, 84f, strokePaint);
                canvas.restore();

                canvas.drawCircle(0f, 0f, 36f, thinGoldPaint);
                canvas.drawCircle(0f, 0f, 11f, accentPaint);
                break;
            }
            case 2: {
                // Animated Hourglass & Orbiting Time Ring (Lifespan, Night of Decree, Urgency)
                canvas.drawCircle(0f, 0f, 126f, thinGoldPaint);
                float orbitA = (float) (t * 1.2);
                canvas.drawCircle((float) Math.cos(orbitA) * 126f, (float) Math.sin(orbitA) * 126f, 8f, accentPaint);

                // Top & bottom wooden caps
                canvas.drawRoundRect(new RectF(-76f, -104f, 76f, -90f), 6f, 6f, strokePaint);
                canvas.drawRoundRect(new RectF(-76f, 90f, 76f, 104f), 6f, 6f, strokePaint);

                // Glass bulb outline
                Path glass = new Path();
                glass.moveTo(-64f, -90f);
                glass.cubicTo(-64f, -35f, -14f, -14f, -10f, 0f);
                glass.cubicTo(-14f, 14f, -64f, 35f, -64f, 90f);
                glass.lineTo(64f, 90f);
                glass.cubicTo(64f, 35f, 14f, 14f, 10f, 0f);
                glass.cubicTo(14f, -14f, 64f, -35f, 64f, -90f);
                glass.close();
                canvas.drawPath(glass, fillPaint);
                canvas.drawPath(glass, strokePaint);

                // Animated golden sand flow
                float sandCycle = (float) ((frameIndex % 90) / 90.0);
                float topSandH = 52f * (1f - sandCycle);
                float botSandH = 54f * sandCycle;
                if (topSandH > 4f) {
                    Path topSand = new Path();
                    topSand.moveTo(-42f * (1f - sandCycle * 0.6f), -22f - topSandH);
                    topSand.lineTo(42f * (1f - sandCycle * 0.6f), -22f - topSandH);
                    topSand.lineTo(8f, -12f);
                    topSand.lineTo(-8f, -12f);
                    topSand.close();
                    canvas.drawPath(topSand, accentPaint);
                }
                // Falling sand stream
                canvas.drawLine(0f, -8f, 0f, 86f, thinGoldPaint);
                // Bottom sand mound
                Path botSand = new Path();
                botSand.moveTo(-54f, 88f);
                botSand.lineTo(54f, 88f);
                botSand.lineTo(0f, 88f - botSandH);
                botSand.close();
                canvas.drawPath(botSand, accentPaint);
                break;
            }
            case 3: {
                // Dynamic Golden Balance Scale (Deeds, Value, Comparison)
                float tiltDeg = (float) Math.sin(t * 1.1) * 11f;
                // Center pillar & base
                canvas.drawLine(0f, -95f, 0f, 95f, strokePaint);
                canvas.drawRoundRect(new RectF(-68f, 95f, 68f, 110f), 8f, 8f, strokePaint);
                canvas.drawCircle(0f, -98f, 11f, accentPaint);

                canvas.save();
                canvas.translate(0f, -72f);
                canvas.rotate(tiltDeg);
                canvas.drawLine(-96f, 0f, 96f, 0f, strokePaint);

                // Left pan (counter-rotated to stay horizontal)
                canvas.save();
                canvas.translate(-92f, 0f);
                canvas.rotate(-tiltDeg);
                canvas.drawLine(0f, 0f, -26f, 58f, thinGoldPaint);
                canvas.drawLine(0f, 0f, 26f, 58f, thinGoldPaint);
                canvas.drawArc(new RectF(-34f, 44f, 34f, 74f), 0f, 180f, true, fillPaint);
                canvas.drawArc(new RectF(-34f, 44f, 34f, 74f), 0f, 180f, false, strokePaint);
                canvas.drawCircle(0f, 46f, 12f, accentPaint);
                canvas.restore();

                // Right pan
                canvas.save();
                canvas.translate(92f, 0f);
                canvas.rotate(-tiltDeg);
                canvas.drawLine(0f, 0f, -26f, 58f, thinGoldPaint);
                canvas.drawLine(0f, 0f, 26f, 58f, thinGoldPaint);
                canvas.drawArc(new RectF(-34f, 44f, 34f, 74f), 0f, 180f, true, fillPaint);
                canvas.drawArc(new RectF(-34f, 44f, 34f, 74f), 0f, 180f, false, strokePaint);
                canvas.drawCircle(0f, 42f, 16f, accentPaint);
                canvas.restore();

                canvas.restore();
                break;
            }
            case 4: {
                // Luminous Hanging Lantern / Mihrab Light (Guidance, Ramadan, Dawn)
                float swayDeg = (float) Math.sin(t * 0.9) * 6f;
                canvas.save();
                canvas.translate(0f, -135f);
                canvas.rotate(swayDeg);

                canvas.drawLine(0f, 0f, 0f, 46f, thinGoldPaint);
                // Lantern dome
                Path dome = new Path();
                dome.moveTo(-42f, 82f);
                dome.quadraticCurveTo(0f, 36f, 42f, 82f);
                dome.close();
                canvas.drawPath(dome, strokePaint);
                canvas.drawCircle(0f, 46f, 8f, accentPaint);

                // Lantern body
                RectF body = new RectF(-46f, 82f, 46f, 186f);
                canvas.drawRoundRect(body, 14f, 14f, fillPaint);
                canvas.drawRoundRect(body, 14f, 14f, strokePaint);

                // Inner glowing flame
                float flamePulse = 1f + 0.12f * (float) Math.sin(frameIndex * 0.16);
                canvas.save();
                canvas.translate(0f, 136f);
                canvas.scale(flamePulse, flamePulse);
                Path flame = new Path();
                flame.moveTo(0f, -26f);
                flame.cubicTo(20f, -4f, 18f, 22f, 0f, 26f);
                flame.cubicTo(-18f, 22f, -20f, -4f, 0f, -26f);
                flame.close();
                canvas.drawPath(flame, accentPaint);
                canvas.restore();

                // Base finial
                canvas.drawLine(-34f, 186f, 34f, 186f, strokePaint);
                canvas.drawLine(0f, 186f, 0f, 212f, thinGoldPaint);
                canvas.drawCircle(0f, 216f, 6f, accentPaint);
                canvas.restore();
                break;
            }
            case 5: {
                // Ascending Editorial Steps + Rising Beacon (Action Plan, Salvation, Progress)
                float[] stepWidths = new float[]{64f, 108f, 152f, 196f};
                for (int s = 0; s < 4; s++) {
                    float stepDelay = s * 0.18f;
                    float st = Math.max(0f, Math.min(1f, (sceneEnterT - stepDelay) / 0.45f));
                    float sEase = 1f - (float) Math.pow(1f - st, 3.0);
                    float yTop = 64f - (s * 44f);
                    float w = stepWidths[s] * (0.4f + 0.6f * sEase);
                    RectF stepRect = new RectF(-w / 2f, yTop, w / 2f, yTop + 30f);
                    canvas.drawRoundRect(stepRect, 10f, 10f, fillPaint);
                    canvas.drawRoundRect(stepRect, 10f, 10f, strokePaint);
                }
                // Rising golden star/beacon above top step
                float hop = Math.abs((float) Math.sin(frameIndex * 0.09)) * 14f;
                canvas.drawCircle(0f, -106f - hop, 14f, accentPaint);
                canvas.drawCircle(0f, -106f - hop, 24f, thinGoldPaint);
                break;
            }
            case 6: {
                // Precision Reflection Compass + Expanding Ripple Waves (Questions & Contemplation)
                float ripple = (frameIndex % 60) / 60f;
                Paint ripplePaint = new Paint(thinGoldPaint);
                ripplePaint.setAlpha((int) ((1f - ripple) * 220f * masterAlpha));
                canvas.drawCircle(0f, 0f, 52f + ripple * 76f, ripplePaint);

                canvas.drawCircle(0f, 0f, 108f, fillPaint);
                canvas.drawCircle(0f, 0f, 108f, strokePaint);
                canvas.drawLine(0f, -124f, 0f, -92f, strokePaint);
                canvas.drawLine(0f, 92f, 0f, 124f, strokePaint);
                canvas.drawLine(-124f, 0f, -92f, 0f, strokePaint);
                canvas.drawLine(92f, 0f, 124f, 0f, strokePaint);

                canvas.save();
                canvas.rotate((float) (Math.sin(t * 1.1) * 38.0));
                Path needleN = new Path();
                needleN.moveTo(0f, -76f);
                needleN.lineTo(16f, 0f);
                needleN.lineTo(-16f, 0f);
                needleN.close();
                canvas.drawPath(needleN, accentPaint);

                Path needleS = new Path();
                needleS.moveTo(0f, 76f);
                needleS.lineTo(16f, 0f);
                needleS.lineTo(-16f, 0f);
                needleS.close();
                canvas.drawPath(needleS, strokePaint);
                canvas.restore();
                canvas.drawCircle(0f, 0f, 9f, accentPaint);
                break;
            }
            case 7: {
                // Open Illuminated Book + Rising Knowledge Rays (Knowledge, Surah, Teaching)
                for (int r = -2; r <= 2; r++) {
                    float rx = r * 32f;
                    float wave = (float) Math.sin(t * 1.4 + r) * 8f;
                    canvas.drawLine(rx * 0.5f, -34f, rx, -96f + wave, thinGoldPaint);
                }
                // Left page
                Path leftPage = new Path();
                leftPage.moveTo(0f, -18f);
                leftPage.quadraticCurveTo(-52f, -42f, -104f, -22f);
                leftPage.lineTo(-104f, 64f);
                leftPage.quadraticCurveTo(-52f, 44f, 0f, 68f);
                leftPage.close();
                canvas.drawPath(leftPage, fillPaint);
                canvas.drawPath(leftPage, strokePaint);

                // Right page
                Path rightPage = new Path();
                rightPage.moveTo(0f, -18f);
                rightPage.quadraticCurveTo(52f, -42f, 104f, -22f);
                rightPage.lineTo(104f, 64f);
                rightPage.quadraticCurveTo(52f, 44f, 0f, 68f);
                rightPage.close();
                canvas.drawPath(rightPage, fillPaint);
                canvas.drawPath(rightPage, strokePaint);

                canvas.drawLine(0f, -18f, 0f, 74f, accentPaint);
                canvas.drawCircle(0f, -108f, 10f, accentPaint);
                break;
            }
            case 8: {
                // Protective Islamic Arch & Shield Emblem (Salvation from Fire, Angels, Protection)
                Path shield = new Path();
                shield.moveTo(0f, -108f);
                shield.cubicTo(58f, -92f, 92f, -64f, 92f, -10f);
                shield.cubicTo(92f, 52f, 46f, 92f, 0f, 114f);
                shield.cubicTo(-46f, 92f, -92f, 52f, -92f, -10f);
                shield.cubicTo(-92f, -64f, -58f, -92f, 0f, -108f);
                shield.close();
                canvas.drawPath(shield, fillPaint);
                canvas.drawPath(shield, strokePaint);

                // Inner check / crescent-star emblem
                Path innerCheck = new Path();
                innerCheck.moveTo(-34f, 4f);
                innerCheck.lineTo(-8f, 30f);
                innerCheck.lineTo(40f, -24f);
                Paint boldGold = new Paint(strokePaint);
                boldGold.setColor(Color.argb(alpha, 197, 155, 56));
                boldGold.setStrokeWidth(7f);
                canvas.drawPath(innerCheck, boldGold);
                break;
            }
            case 9: {
                // Organic Heartbeat Wave & Radiating Calm Rings (Soul, Family, Mercy)
                float beat = 1f + 0.08f * (float) Math.pow(Math.max(0.0, Math.sin(frameIndex * 0.14)), 4.0);
                canvas.drawCircle(0f, 0f, 112f * beat, thinGoldPaint);
                canvas.drawCircle(0f, 0f, 84f, fillPaint);
                canvas.drawCircle(0f, 0f, 84f, strokePaint);

                // Smooth editorial ECG / calm wave path
                Path wave = new Path();
                wave.moveTo(-76f, 6f);
                wave.lineTo(-34f, 6f);
                wave.lineTo(-18f, -34f * beat);
                wave.lineTo(0f, 38f * beat);
                wave.lineTo(18f, -22f * beat);
                wave.lineTo(34f, 6f);
                wave.lineTo(76f, 6f);
                Paint waveGold = new Paint(strokePaint);
                waveGold.setColor(Color.argb(alpha, 197, 155, 56));
                waveGold.setStrokeWidth(6f);
                canvas.drawPath(wave, waveGold);
                break;
            }
            default: {
                // 0: Golden Astrolabe & Celestial Orbit (Editorial Wisdom)
                canvas.drawCircle(0f, 0f, 112f, fillPaint);
                canvas.drawCircle(0f, 0f, 112f, strokePaint);
                canvas.drawCircle(0f, 0f, 72f, thinGoldPaint);
                canvas.drawLine(-122f, 0f, 122f, 0f, thinGoldPaint);
                canvas.drawLine(0f, -122f, 0f, 122f, thinGoldPaint);
                float ox = (float) (Math.cos(t) * 92.0);
                float oy = (float) (Math.sin(t) * 92.0);
                canvas.drawCircle(ox, oy, 11f, accentPaint);
                canvas.drawCircle(0f, 0f, 9f, accentPaint);
                break;
            }
        }

        // Bottom subtle scene label pill inside the motion-graphics stage
        String sceneBadgeText = getSceneArabicLabel(mode);
        TextPaint badgeTxtPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        badgeTxtPaint.setTypeface(kufiBold);
        badgeTxtPaint.setTextSize(22f);
        badgeTxtPaint.setColor(Color.argb(alpha, 27, 94, 75));
        float tw = badgeTxtPaint.measureText(sceneBadgeText);
        canvas.drawText(sceneBadgeText, -tw / 2f, 182f, badgeTxtPaint);

        canvas.restore();
    }

    private static String getSceneArabicLabel(int mode) {
        switch (mode) {
            case 1: return "تدبر قرآني";
            case 2: return "قيمة الزمن";
            case 3: return "ميزان الأجر";
            case 4: return "نور وهداية";
            case 5: return "خطوات عملية";
            case 6: return "وقفة تأمل";
            case 7: return "إشراقة علم";
            case 8: return "وقاية ونجاة";
            case 9: return "حياة القلب";
            default: return "النور الهادي";
        }
    }

    /**
     * Decodes source audio PCM, mixes the non-musical shrink cue directly at shrinkOffsetMs,
     * re-encodes to AAC, and muxes into finalOutMp4. Includes strict stall watchdogs so it never hangs at 78%.
     */
    private static boolean mixOriginalAudioWithSfxToMp4(
            Context context,
            Uri videoUri,
            File videoOnlyMp4,
            long startMs,
            long endMs,
            long shrinkOffsetMs,
            File finalOutMp4
    ) {
        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = new MediaExtractor();
        MediaCodec audioDecoder = null;
        MediaCodec audioEncoder = null;
        MediaMuxer muxer = null;

        try {
            videoExtractor.setDataSource(videoOnlyMp4.getAbsolutePath());
            int vTrack = -1;
            for (int i = 0; i < videoExtractor.getTrackCount(); i++) {
                MediaFormat fmt = videoExtractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    videoExtractor.selectTrack(i);
                    break;
                }
            }
            if (vTrack < 0) return false;

            audioExtractor.setDataSource(context, videoUri, null);
            int aTrack = -1;
            MediaFormat inAudioFormat = null;
            for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
                MediaFormat fmt = audioExtractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                    inAudioFormat = fmt;
                    audioExtractor.selectTrack(i);
                    break;
                }
            }
            if (aTrack < 0 || inAudioFormat == null) {
                return false;
            }

            String inMime = inAudioFormat.getString(MediaFormat.KEY_MIME);
            int sampleRate = inAudioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inAudioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channelCount = inAudioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inAudioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int safeChannels = Math.max(1, Math.min(2, channelCount));

            short[] sfxPcm = SoundEffects.generateNonMusicalShrinkCuePcm(0.32f, sampleRate, safeChannels);
            long sfxStartFrame = (shrinkOffsetMs * sampleRate) / 1000L;

            audioDecoder = MediaCodec.createDecoderByType(inMime);
            audioDecoder.configure(inAudioFormat, null, null, 0);
            audioDecoder.start();

            MediaFormat outAudioFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    sampleRate,
                    safeChannels
            );
            outAudioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            outAudioFormat.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
            outAudioFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);

            audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audioEncoder.configure(outAudioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioEncoder.start();

            muxer = new MediaMuxer(finalOutMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outVTrack = muxer.addTrack(videoExtractor.getTrackFormat(vTrack));
            int outATrack = -1;
            boolean muxerStarted = false;

            long startUs = startMs * 1000L;
            long endUs = endMs * 1000L;
            audioExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);

            boolean extractorDone = false;
            boolean decoderDone = false;
            boolean encoderEosSent = false;
            boolean encoderDone = false;
            long totalDecodedFrames = 0L;
            long lastProgressMs = System.currentTimeMillis();

            MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();

            while (!encoderDone) {
                boolean madeProgress = false;

                // 1. Feed compressed audio packets to decoder
                if (!extractorDone) {
                    int inIdx = audioDecoder.dequeueInputBuffer(1000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = audioDecoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sampleSize = audioExtractor.readSampleData(inBuf, 0);
                            long sampleTimeUs = audioExtractor.getSampleTime();
                            if (sampleSize < 0 || sampleTimeUs > endUs) {
                                audioDecoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractorDone = true;
                            } else {
                                audioDecoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0);
                                audioExtractor.advance();
                            }
                            madeProgress = true;
                        }
                    }
                }

                // 2. Drain decoded PCM, mix SFX, and feed AAC encoder (draining encoder concurrently to avoid buffer deadlock)
                if (!decoderDone) {
                    int outIdx = audioDecoder.dequeueOutputBuffer(decInfo, 1000L);
                    if (outIdx >= 0) {
                        madeProgress = true;
                        ByteBuffer decBuf = audioDecoder.getOutputBuffer(outIdx);
                        boolean isEos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;

                        if (decBuf != null && decInfo.size > 0 && decInfo.presentationTimeUs >= startUs) {
                            decBuf.position(decInfo.offset);
                            decBuf.limit(decInfo.offset + decInfo.size);

                            byte[] pcmBytes = new byte[decInfo.size];
                            decBuf.get(pcmBytes);

                            int numShorts = pcmBytes.length / 2;
                            int frameCount = numShorts / safeChannels;
                            ByteBuffer shortView = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN);

                            for (int f = 0; f < frameCount; f++) {
                                long globalFrame = totalDecodedFrames + f;
                                long sfxRelFrame = globalFrame - sfxStartFrame;
                                if (sfxRelFrame >= 0 && (sfxRelFrame * safeChannels + (safeChannels - 1)) < sfxPcm.length) {
                                    for (int c = 0; c < safeChannels; c++) {
                                        int idx = (f * safeChannels + c) * 2;
                                        short orig = shortView.getShort(idx);
                                        short cue = sfxPcm[(int) (sfxRelFrame * safeChannels + c)];
                                        int sum = orig + cue;
                                        if (sum > Short.MAX_VALUE) sum = Short.MAX_VALUE;
                                        if (sum < Short.MIN_VALUE) sum = Short.MIN_VALUE;
                                        shortView.putShort(idx, (short) sum);
                                    }
                                }
                            }

                            long ptsUs = (totalDecodedFrames * 1_000_000L) / sampleRate;
                            totalDecodedFrames += frameCount;

                            int offset = 0;
                            int innerSpin = 0;
                            while (offset < pcmBytes.length && innerSpin < 500) {
                                innerSpin++;
                                int encInIdx = audioEncoder.dequeueInputBuffer(2000L);
                                if (encInIdx >= 0) {
                                    ByteBuffer encInBuf = audioEncoder.getInputBuffer(encInIdx);
                                    if (encInBuf != null) {
                                        encInBuf.clear();
                                        int chunk = Math.min(encInBuf.remaining(), pcmBytes.length - offset);
                                        encInBuf.put(pcmBytes, offset, chunk);
                                        long chunkPtsUs = ptsUs + (((offset / (2L * safeChannels)) * 1_000_000L) / sampleRate);
                                        audioEncoder.queueInputBuffer(encInIdx, 0, chunk, chunkPtsUs, 0);
                                        offset += chunk;
                                        innerSpin = 0;
                                    }
                                } else {
                                    // Drain encoder outputs immediately so input buffers free up!
                                    Object[] state = drainAudioEncoderStep(audioEncoder, muxer, encInfo, videoExtractor, outVTrack, outATrack, muxerStarted);
                                    outATrack = (Integer) state[0];
                                    muxerStarted = (Boolean) state[1];
                                    if ((Boolean) state[2]) encoderDone = true;
                                }
                            }
                            if (offset < pcmBytes.length) {
                                return false;
                            }
                        }

                        audioDecoder.releaseOutputBuffer(outIdx, false);
                        if (isEos) {
                            decoderDone = true;
                        }
                    }
                }

                // 3. Send EOS to encoder once decoder finishes
                if (decoderDone && !encoderEosSent) {
                    int encInIdx = audioEncoder.dequeueInputBuffer(2000L);
                    if (encInIdx >= 0) {
                        audioEncoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encoderEosSent = true;
                        madeProgress = true;
                    }
                }

                // 4. Always drain encoded AAC packets
                Object[] state = drainAudioEncoderStep(audioEncoder, muxer, encInfo, videoExtractor, outVTrack, outATrack, muxerStarted);
                outATrack = (Integer) state[0];
                muxerStarted = (Boolean) state[1];
                if ((Boolean) state[2]) {
                    encoderDone = true;
                    madeProgress = true;
                }
                if ((Boolean) state[3]) {
                    madeProgress = true;
                }

                if (madeProgress) {
                    lastProgressMs = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastProgressMs > 3000L) {
                    // Watchdog: abort audio mix cleanly after 3s stall so passthrough fallback finishes immediately
                    return false;
                }
            }

            return muxerStarted && finalOutMp4.exists() && finalOutMp4.length() > 1024L;
        } catch (Throwable ignored) {
            return false;
        } finally {
            try { videoExtractor.release(); } catch (Throwable ignored) {}
            try { audioExtractor.release(); } catch (Throwable ignored) {}
            try { if (audioDecoder != null) { audioDecoder.stop(); audioDecoder.release(); } } catch (Throwable ignored) {}
            try { if (audioEncoder != null) { audioEncoder.stop(); audioEncoder.release(); } } catch (Throwable ignored) {}
            try { if (muxer != null) { muxer.stop(); muxer.release(); } } catch (Throwable ignored) {}
        }
    }

    private static Object[] drainAudioEncoderStep(
            MediaCodec audioEncoder,
            MediaMuxer muxer,
            MediaCodec.BufferInfo encInfo,
            MediaExtractor videoExtractor,
            int outVTrack,
            int outATrack,
            boolean muxerStarted
    ) {
        boolean reachedEos = false;
        boolean activity = false;
        int encOutIdx = audioEncoder.dequeueOutputBuffer(encInfo, 1000L);
        if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            activity = true;
            if (!muxerStarted) {
                outATrack = muxer.addTrack(audioEncoder.getOutputFormat());
                muxer.start();
                muxerStarted = true;
                writeAllVideoSamples(videoExtractor, muxer, outVTrack);
            }
        } else if (encOutIdx >= 0) {
            activity = true;
            ByteBuffer encOutBuf = audioEncoder.getOutputBuffer(encOutIdx);
            if (encOutBuf != null && encInfo.size > 0 && muxerStarted && outATrack >= 0
                    && (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                encOutBuf.position(encInfo.offset);
                encOutBuf.limit(encInfo.offset + encInfo.size);
                muxer.writeSampleData(outATrack, encOutBuf, encInfo);
            }
            audioEncoder.releaseOutputBuffer(encOutIdx, false);
            if ((encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                reachedEos = true;
            }
        }
        return new Object[]{outATrack, muxerStarted, reachedEos, activity};
    }

    private static void writeAllVideoSamples(MediaExtractor videoExtractor, MediaMuxer muxer, int outVTrack) {
        ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int sampleSize = videoExtractor.readSampleData(buf, 0);
            if (sampleSize < 0) break;
            info.offset = 0;
            info.size = sampleSize;
            info.presentationTimeUs = videoExtractor.getSampleTime();
            info.flags = videoExtractor.getSampleFlags();
            muxer.writeSampleData(outVTrack, buf, info);
            videoExtractor.advance();
        }
    }

    private static void drainEncoder(
            MediaCodec encoder,
            MediaMuxer muxer,
            MediaCodec.BufferInfo bufferInfo,
            boolean endOfStream,
            int[] videoTrackIndex,
            boolean[] muxerStarted
    ) {
        int eosSpins = 0;
        while (true) {
            int outIndex = encoder.dequeueOutputBuffer(bufferInfo, endOfStream ? 5000L : 0L);
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break;
                eosSpins++;
                if (eosSpins > 300) break; // Never hang infinitely waiting for EOS
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrackIndex[0] = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                muxerStarted[0] = true;
            } else if (outIndex >= 0) {
                eosSpins = 0;
                ByteBuffer encodedData = encoder.getOutputBuffer(outIndex);
                if (encodedData != null && bufferInfo.size > 0 && muxerStarted[0] && videoTrackIndex[0] >= 0) {
                    encodedData.position(bufferInfo.offset);
                    encodedData.limit(bufferInfo.offset + bufferInfo.size);
                    muxer.writeSampleData(videoTrackIndex[0], encodedData, bufferInfo);
                }
                encoder.releaseOutputBuffer(outIndex, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
    }

    private static void muxOriginalAudioPassthrough(
            Context context,
            Uri videoUri,
            File videoOnlyMp4,
            long startMs,
            long endMs,
            File finalOutMp4
    ) {
        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            videoExtractor.setDataSource(videoOnlyMp4.getAbsolutePath());
            int vTrack = -1;
            for (int i = 0; i < videoExtractor.getTrackCount(); i++) {
                MediaFormat fmt = videoExtractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    videoExtractor.selectTrack(i);
                    break;
                }
            }

            audioExtractor.setDataSource(context, videoUri, null);
            int aTrack = -1;
            MediaFormat aFormat = null;
            for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
                MediaFormat fmt = audioExtractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                    aFormat = fmt;
                    audioExtractor.selectTrack(i);
                    break;
                }
            }

            muxer = new MediaMuxer(finalOutMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outVTrack = muxer.addTrack(videoExtractor.getTrackFormat(vTrack));
            int outATrack = (aTrack >= 0 && aFormat != null) ? muxer.addTrack(aFormat) : -1;
            muxer.start();

            writeAllVideoSamples(videoExtractor, muxer, outVTrack);

            if (aTrack >= 0 && outATrack >= 0) {
                ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long startUs = startMs * 1000L;
                long endUs = endMs * 1000L;
                audioExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                while (true) {
                    int sampleSize = audioExtractor.readSampleData(buf, 0);
                    if (sampleSize < 0) break;
                    long pts = audioExtractor.getSampleTime();
                    if (pts > endUs) break;
                    if (pts >= startUs) {
                        info.offset = 0;
                        info.size = sampleSize;
                        info.presentationTimeUs = Math.max(0L, pts - startUs);
                        info.flags = audioExtractor.getSampleFlags();
                        muxer.writeSampleData(outATrack, buf, info);
                    }
                    audioExtractor.advance();
                }
            }
        } catch (Throwable ignored) {
            copyFile(videoOnlyMp4, finalOutMp4);
        } finally {
            try { videoExtractor.release(); } catch (Throwable ignored) {}
            try { audioExtractor.release(); } catch (Throwable ignored) {}
            try { if (muxer != null) muxer.stop(); } catch (Throwable ignored) {}
            try { if (muxer != null) muxer.release(); } catch (Throwable ignored) {}
        }
    }

    private static void copyFile(File src, File dst) {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
        } catch (Throwable ignored) {}
    }

    private static String saveRenderedVideoToGallery(Context context, File renderedFile, String displayName) {
        if (!renderedFile.exists() || renderedFile.length() <= 0L) return null;
        try {
            String fileNameWithExt = displayName + ".mp4";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, fileNameWithExt);
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReelsCutterStudio");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);

                ContentResolver resolver = context.getContentResolver();
                Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                Uri itemUri = resolver.insert(collection, values);
                if (itemUri == null) return null;

                try (OutputStream out = resolver.openOutputStream(itemUri);
                     InputStream in = new FileInputStream(renderedFile)) {
                    if (out != null) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) {
                            out.write(buf, 0, len);
                        }
                    }
                }
                values.clear();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                resolver.update(itemUri, values, null, null);
                return Environment.DIRECTORY_MOVIES + "/ReelsCutterStudio/" + fileNameWithExt + " (المعرض)";
            } else {
                @SuppressWarnings("deprecation")
                File publicDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ReelsCutterStudio");
                publicDir.mkdirs();
                File publicDest = new File(publicDir, fileNameWithExt);
                copyFile(renderedFile, publicDest);
                MediaScannerConnection.scanFile(context, new String[]{publicDest.getAbsolutePath()}, new String[]{"video/mp4"}, null);
                return publicDest.getAbsolutePath();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }
}
