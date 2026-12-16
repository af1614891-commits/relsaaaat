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

        // Pre-render standard warm editorial background and Quran emerald grid background
        Bitmap standardBgBitmap = buildStandardBackgroundBitmap(kufiBold);
        Bitmap quranBgBitmap = buildQuranGreenGridBackgroundBitmap(kufiBold);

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
                        boolean isQuranFrame = false;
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
                        isQuranFrame = (activeChunk != null) && activeChunk.isQuran;

                        // 1. Dynamic background: Emerald Green + Square Grid for Quran verses, Warm Cream + Grid otherwise
                        canvas.drawBitmap(isQuranFrame ? quranBgBitmap : standardBgBitmap, 0f, 0f, null);

                        // Top-center dynamic Lecture Title & Bottom-center Speaker Name
                        drawTopLectureTitleAndBottomSpeaker(
                                canvas,
                                candidate.lectureTitle,
                                candidate.speakerName,
                                isQuranFrame,
                                kufiBold,
                                sansArabicBold
                        );

                        // 2. Speaker frame: smooth cubic ease-out shrink, then 100% STATIC (zero zoom oscillation)
                        float linearT = Math.max(0f, Math.min(1f, (relMs - SHRINK_TRIGGER_MS) / (float) SHRINK_DURATION_MS));
                        if (linearT > 0f) {
                            shrinkTriggered = true;
                        }
                        float shrinkEase = 1f - (float) Math.pow(1f - linearT, 3.0);

                        float baseLeft = 72f;
                        float baseTop = 195f;
                        float baseRight = OUT_W - 72f;
                        float baseBottom = 940f;

                        float targetLeft = OUT_W * 0.42f;
                        float targetTop = 220f;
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

                        // 3. Scene-Adaptive Non-Emoji Motion Graphics synchronized to speech meaning
                        int sceneVariant = (activeChunk != null) ? activeChunk.sceneVariant : 0;
                        long chunkStartForScene = (activeChunk != null) ? activeChunk.startMs : candidate.startMs;
                        long chunkElapsedForScene = Math.max(0L, absNow - chunkStartForScene);
                        if (shrinkEase > 0.04f) {
                            drawMotionGraphicScene(
                                    canvas,
                                    OUT_W * 0.235f,
                                    475f,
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

                        // 4. Caption Card with Mixed Arabic Typography & Spoken-Word Highlight Box
                        String captionStr = (activeChunk != null) ? activeChunk.text : candidate.captionText;
                        boolean isQuran = isQuranFrame;
                        long chunkStart = (activeChunk != null) ? activeChunk.startMs : candidate.startMs;
                        long chunkEnd = (activeChunk != null) ? activeChunk.endMs : candidate.endMs;
                        long chunkElapsed = Math.max(0L, absNow - chunkStart);
                        long chunkDur = Math.max(400L, chunkEnd - chunkStart);

                        float entranceT = Math.min(1f, chunkElapsed / 200f);
                        float popEase = 1f - (float) Math.pow(1f - entranceT, 3.0);
                        int alpha = Math.max(35, Math.min(255, (int) (popEase * 255f)));
                        float slideY = (1f - popEase) * 18f;
                        float popScale = 0.95f + (0.05f * popEase);

                        RectF captionBox = new RectF(72f, 1020f, OUT_W - 72f, 1650f);

                        canvas.save();
                        canvas.translate(0f, slideY);
                        canvas.scale(popScale, popScale, captionBox.centerX(), captionBox.centerY());

                        RectF shadowBox = new RectF(captionBox.left + 6f, captionBox.top + 12f, captionBox.right + 6f, captionBox.bottom + 12f);
                        captionShadowPaint.setAlpha((int) (32 * popEase));
                        canvas.drawRoundRect(shadowBox, 32f, 32f, captionShadowPaint);

                        if (isQuran) {
                            captionBoxPaint.setColor(Color.parseColor("#0F4C3A"));
                            captionBorderPaint.setColor(Color.parseColor("#E5B94C"));
                            captionTextPaint.setTypeface(naskhBold);
                            captionTextPaint.setTextSize(62f);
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
                                new RectF(captionBox.centerX() - 72f, captionBox.top + 24f, captionBox.centerX() + 72f, captionBox.top + 32f),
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
                                .setLineSpacing(18f, 1.22f)
                                .setIncludePad(false)
                                .build();

                        float textX = captionBox.left + 42f;
                        float textY = Math.max(captionBox.top + 48f, captionBox.centerY() - (staticLayout.getHeight() / 2f) + 6f);

                        // Draw animated highlight box right around the word currently being spoken
                        drawActiveWordBox(
                                canvas,
                                staticLayout,
                                captionStr,
                                isQuran,
                                chunkElapsed,
                                chunkDur,
                                textX,
                                textY,
                                alpha
                        );

                        canvas.save();
                        canvas.translate(textX, textY);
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
            if (!standardBgBitmap.isRecycled()) standardBgBitmap.recycle();
            if (!quranBgBitmap.isRecycled()) quranBgBitmap.recycle();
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

    private static Bitmap buildStandardBackgroundBitmap(Typeface kufiBold) {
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
        gridPaint.setColor(Color.argb(24, 27, 94, 75));
        gridPaint.setStrokeWidth(2f);
        gridPaint.setStyle(Paint.Style.STROKE);
        for (float gx = 0f; gx <= OUT_W; gx += 120f) {
            canvas.drawLine(gx, 0f, gx, OUT_H, gridPaint);
        }
        for (float gy = 0f; gy <= OUT_H; gy += 120f) {
            canvas.drawLine(0f, gy, OUT_W, gy, gridPaint);
        }

        Paint stipplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        stipplePaint.setColor(Color.argb(30, 197, 155, 56));
        stipplePaint.setStyle(Paint.Style.FILL);
        for (int s = 0; s < 32; s++) {
            float sx = ((s * 293) % (OUT_W - 80)) + 40f;
            float sy = ((s * 509) % (OUT_H - 120)) + 60f;
            canvas.drawCircle(sx, sy, 3f, stipplePaint);
        }

        return bmp;
    }

    private static Bitmap buildQuranGreenGridBackgroundBitmap(Typeface kufiBold) {
        Bitmap bmp = Bitmap.createBitmap(OUT_W, OUT_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setShader(new LinearGradient(
                0f, 0f, 0f, OUT_H,
                Color.parseColor("#134E3D"),
                Color.parseColor("#0B3529"),
                Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0f, 0f, OUT_W, OUT_H, bgPaint);

        // Crisp square grid on green Quran screen
        Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        gridPaint.setColor(Color.argb(42, 249, 217, 118));
        gridPaint.setStrokeWidth(2.2f);
        gridPaint.setStyle(Paint.Style.STROKE);
        for (float gx = 0f; gx <= OUT_W; gx += 120f) {
            canvas.drawLine(gx, 0f, gx, OUT_H, gridPaint);
        }
        for (float gy = 0f; gy <= OUT_H; gy += 120f) {
            canvas.drawLine(0f, gy, OUT_W, gy, gridPaint);
        }

        Paint frameBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        frameBorder.setColor(Color.argb(90, 229, 185, 76));
        frameBorder.setStrokeWidth(4f);
        frameBorder.setStyle(Paint.Style.STROKE);
        canvas.drawRoundRect(new RectF(28f, 28f, OUT_W - 28f, OUT_H - 28f), 44f, 44f, frameBorder);

        return bmp;
    }

    private static void drawTopLectureTitleAndBottomSpeaker(
            Canvas canvas,
            String lectureTitle,
            String speakerName,
            boolean isQuranFrame,
            Typeface kufiBold,
            Typeface sansArabicBold
    ) {
        String titleStr = (lectureTitle == null || lectureTitle.trim().isEmpty())
                ? ReelModels.DEFAULT_LECTURE_TITLE : lectureTitle.trim();
        String speakerStr = (speakerName == null || speakerName.trim().isEmpty())
                ? ReelModels.DEFAULT_SPEAKER_NAME : speakerName.trim();

        // Top-center lecture title banner
        TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setTypeface(kufiBold);
        titlePaint.setTextSize(34f);
        titlePaint.setColor(isQuranFrame ? Color.parseColor("#F9D976") : Color.parseColor("#FAF7F2"));

        float measuredTitle = Math.min(OUT_W - 140f, titlePaint.measureText(titleStr));
        float pillW = Math.max(360f, measuredTitle + 72f);
        float pillLeft = (OUT_W - pillW) / 2f;
        RectF topPill = new RectF(pillLeft, 64f, pillLeft + pillW, 136f);

        Paint topPillBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        topPillBg.setColor(isQuranFrame ? Color.parseColor("#082920") : Color.parseColor("#1B5E4B"));
        canvas.drawRoundRect(topPill, 26f, 26f, topPillBg);

        Paint topPillStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        topPillStroke.setColor(Color.parseColor("#C59B38"));
        topPillStroke.setStrokeWidth(3f);
        topPillStroke.setStyle(Paint.Style.STROKE);
        canvas.drawRoundRect(topPill, 26f, 26f, topPillStroke);

        StaticLayout titleLayout = StaticLayout.Builder
                .obtain(titleStr, 0, titleStr.length(), titlePaint, Math.max(200, (int) (pillW - 36f)))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(1)
                .build();
        canvas.save();
        canvas.translate(topPill.left + 18f, topPill.centerY() - (titleLayout.getHeight() / 2f));
        titleLayout.draw(canvas);
        canvas.restore();

        // Bottom-center speaker name ("د / أحمد يحيى إسماعيل")
        TextPaint speakerPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        speakerPaint.setTypeface(sansArabicBold);
        speakerPaint.setTextSize(34f);
        speakerPaint.setColor(isQuranFrame ? Color.parseColor("#FAF7F2") : Color.parseColor("#1B5E4B"));

        float spW = Math.min(OUT_W - 120f, speakerPaint.measureText(speakerStr));
        float spPillW = Math.max(340f, spW + 64f);
        float spLeft = (OUT_W - spPillW) / 2f;
        RectF bottomPill = new RectF(spLeft, OUT_H - 156f, spLeft + spPillW, OUT_H - 86f);

        Paint spBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        spBg.setColor(isQuranFrame ? Color.argb(180, 11, 53, 41) : Color.argb(225, 239, 232, 220));
        canvas.drawRoundRect(bottomPill, 24f, 24f, spBg);

        Paint spBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        spBorder.setColor(Color.parseColor("#C59B38"));
        spBorder.setStrokeWidth(2.5f);
        spBorder.setStyle(Paint.Style.STROKE);
        canvas.drawRoundRect(bottomPill, 24f, 24f, spBorder);

        float spTextX = bottomPill.centerX() - (Math.min(spW, spPillW - 24f) / 2f);
        float spTextY = bottomPill.centerY() - ((speakerPaint.descent() + speakerPaint.ascent()) / 2f);
        canvas.drawText(speakerStr, spTextX, spTextY, speakerPaint);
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
    private static List<int[]> extractWordBounds(String text) {
        List<int[]> wordBounds = new ArrayList<>();
        if (text == null) return wordBounds;
        int len = text.length();
        int idx = 0;
        while (idx < len) {
            while (idx < len && Character.isWhitespace(text.charAt(idx))) idx++;
            if (idx >= len) break;
            int start = idx;
            while (idx < len && !Character.isWhitespace(text.charAt(idx))) idx++;
            wordBounds.add(new int[]{start, idx});
        }
        return wordBounds;
    }

    private static int computeActiveWordIndex(List<int[]> wordBounds, long chunkElapsedMs, long chunkDurMs) {
        if (wordBounds == null || wordBounds.isEmpty()) return 0;
        float progress = Math.max(0f, Math.min(0.999f, chunkElapsedMs / (float) Math.max(350L, chunkDurMs)));
        return Math.min(wordBounds.size() - 1, (int) (progress * wordBounds.size()));
    }

    private static void drawActiveWordBox(
            Canvas canvas,
            StaticLayout layout,
            String text,
            boolean isQuran,
            long chunkElapsedMs,
            long chunkDurMs,
            float textX,
            float textY,
            int alpha
    ) {
        List<int[]> bounds = extractWordBounds(text);
        if (bounds.isEmpty() || layout == null || layout.getLineCount() == 0) return;
        int activeIdx = computeActiveWordIndex(bounds, chunkElapsedMs, chunkDurMs);
        int[] wb = bounds.get(activeIdx);

        int startLine = layout.getLineForOffset(wb[0]);
        int endLine = layout.getLineForOffset(Math.max(wb[0], wb[1] - 1));
        if (startLine != endLine) {
            endLine = startLine;
        }

        float pStart = layout.getPrimaryHorizontal(wb[0]);
        float pEnd = layout.getPrimaryHorizontal(wb[1]);
        float minX = Math.min(pStart, pEnd);
        float maxX = Math.max(pStart, pEnd);
        if (Math.abs(maxX - minX) < 12f) {
            maxX = minX + 64f;
        }

        float lineTop = textY + layout.getLineTop(startLine);
        float lineBottom = textY + layout.getLineBottom(startLine);
        float padX = 14f;
        float padY = 6f;

        RectF box = new RectF(
                textX + minX - padX,
                lineTop - padY,
                textX + maxX + padX,
                lineBottom + padY
        );

        Paint fillBox = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint strokeBox = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokeBox.setStyle(Paint.Style.STROKE);
        strokeBox.setStrokeWidth(3.5f);

        if (isQuran) {
            fillBox.setColor(Color.argb((int) (alpha * 0.34f), 249, 217, 118));
            strokeBox.setColor(Color.argb(alpha, 249, 217, 118));
        } else {
            fillBox.setColor(Color.argb((int) (alpha * 0.20f), 27, 94, 75));
            strokeBox.setColor(Color.argb(alpha, 197, 155, 56));
        }
        fillBox.setStyle(Paint.Style.FILL);
        canvas.drawRoundRect(box, 16f, 16f, fillBox);
        canvas.drawRoundRect(box, 16f, 16f, strokeBox);
    }

    /**
     * Applies word-by-word spoken highlighting & mixed Arabic fonts for both standard speech and Qur'anic verses.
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
        List<int[]> wordBounds = extractWordBounds(text);
        if (wordBounds.isEmpty()) return span;

        int activeWordIdx = computeActiveWordIndex(wordBounds, chunkElapsedMs, chunkDurMs);

        if (isQuran) {
            for (int w = 0; w < wordBounds.size(); w++) {
                int[] b = wordBounds.get(w);
                span.setSpan(new TypefaceSpan(naskhBold), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (w == activeWordIdx) {
                    span.setSpan(new ForegroundColorSpan(Color.parseColor("#FFE082")), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    span.setSpan(new ForegroundColorSpan(Color.parseColor("#FAF7F2")), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        } else {
            span.setSpan(new ForegroundColorSpan(Color.parseColor("#122620")), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            for (int w = 0; w < wordBounds.size(); w++) {
                int[] b = wordBounds.get(w);
                if (w == activeWordIdx) {
                    span.setSpan(new TypefaceSpan(kufiBold), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    span.setSpan(new ForegroundColorSpan(Color.parseColor("#1B5E4B")), b[0], b[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        return span;
    }

    /**
     * Renders 10 custom, non-emoji vector motion-graphics scenes synchronized to speech context.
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
        float sceneEnterT = Math.min(1f, chunkElapsedMs / 260f);
        float sceneEase = 1f - (float) Math.pow(1f - sceneEnterT, 3.0);
        float masterAlpha = visibilityEase * (0.28f + 0.72f * sceneEase);

        int alpha = Math.max(24, Math.min(255, (int) (masterAlpha * 255f)));
        strokePaint.setAlpha(alpha);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        fillPaint.setAlpha((int) (36 * masterAlpha));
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
        cardStagePaint.setColor(Color.argb((int) (185 * masterAlpha), 250, 247, 242));

        double t = frameIndex * 0.045;
        float floatY = (float) Math.sin(frameIndex * 0.07) * 6f;
        float scaleIn = 0.88f + 0.12f * sceneEase;

        canvas.save();
        canvas.translate(cx, cy + floatY);
        canvas.scale(scaleIn, scaleIn);

        canvas.drawCircle(0f, 0f, 144f, glowPaint);
        RectF stageCard = new RectF(-156f, -210f, 156f, 210f);
        canvas.drawRoundRect(stageCard, 34f, 34f, cardStagePaint);
        canvas.drawRoundRect(stageCard, 34f, 34f, thinGoldPaint);

        for (int p = 0; p < 6; p++) {
            float angle = (float) (t * 0.55 + p * (Math.PI / 3.0));
            float rad = 118f + (float) Math.sin(t * 1.4 + p) * 10f;
            float px = (float) Math.cos(angle) * rad;
            float py = (float) Math.sin(angle) * rad;
            canvas.drawCircle(px, py, 3.8f, glowPaint);
        }

        int mode = ((variant % 10) + 10) % 10;
        switch (mode) {
            case 1: {
                canvas.drawCircle(0f, 0f, 114f, glowPaint);
                for (int r = 0; r < 12; r++) {
                    double ang = (r * Math.PI / 6.0) + (t * 0.22);
                    float x1 = (float) Math.cos(ang) * 76f;
                    float y1 = (float) Math.sin(ang) * 76f;
                    float x2 = (float) Math.cos(ang) * 124f;
                    float y2 = (float) Math.sin(ang) * 124f;
                    canvas.drawLine(x1, y1, x2, y2, thinGoldPaint);
                }
                RectF sq1 = new RectF(-62f, -62f, 62f, 62f);
                canvas.drawRect(sq1, fillPaint);
                canvas.drawRect(sq1, strokePaint);
                canvas.save();
                canvas.rotate(45f);
                canvas.drawRect(sq1, strokePaint);
                canvas.restore();
                canvas.drawCircle(0f, 0f, 14f, accentPaint);
                break;
            }
            case 2: {
                float flow = (float) ((Math.sin(t * 1.3) + 1.0) * 0.5);
                canvas.drawLine(-66f, -84f, 66f, -84f, strokePaint);
                canvas.drawLine(-66f, 84f, 66f, 84f, strokePaint);
                Path hg = new Path();
                hg.moveTo(-54f, -84f);
                hg.lineTo(54f, -84f);
                hg.lineTo(10f, 0f);
                hg.lineTo(54f, 84f);
                hg.lineTo(-54f, 84f);
                hg.lineTo(-10f, 0f);
                hg.close();
                canvas.drawPath(hg, fillPaint);
                canvas.drawPath(hg, strokePaint);
                float topSandH = 52f * (1f - flow * 0.7f);
                canvas.drawRect(-30f, -76f + (52f - topSandH), 30f, -24f, accentPaint);
                float botSandH = 14f + 46f * flow;
                canvas.drawRect(-38f, 78f - botSandH, 38f, 78f, accentPaint);
                canvas.drawLine(0f, 0f, 0f, 72f, thinGoldPaint);
                break;
            }
            case 3: {
                float tilt = (float) Math.sin(t * 1.6) * 8f;
                canvas.drawLine(0f, -92f, 0f, 88f, strokePaint);
                Path base = new Path();
                base.moveTo(-56f, 88f);
                base.lineTo(56f, 88f);
                base.lineTo(36f, 72f);
                base.lineTo(-36f, 72f);
                base.close();
                canvas.drawPath(base, strokePaint);
                canvas.save();
                canvas.rotate(tilt, 0f, -62f);
                canvas.drawLine(-92f, -62f, 92f, -62f, strokePaint);
                canvas.drawCircle(0f, -62f, 9f, accentPaint);
                canvas.drawLine(-74f, -62f, -94f, -6f, thinGoldPaint);
                canvas.drawLine(-74f, -62f, -54f, -6f, thinGoldPaint);
                canvas.drawArc(new RectF(-98f, -20f, -50f, 12f), 0f, 180f, true, fillPaint);
                canvas.drawArc(new RectF(-98f, -20f, -50f, 12f), 0f, 180f, true, strokePaint);
                canvas.drawLine(74f, -62f, 54f, -6f, thinGoldPaint);
                canvas.drawLine(74f, -62f, 94f, -6f, thinGoldPaint);
                canvas.drawArc(new RectF(50f, -20f, 98f, 12f), 0f, 180f, true, fillPaint);
                canvas.drawArc(new RectF(50f, -20f, 98f, 12f), 0f, 180f, true, strokePaint);
                canvas.restore();
                break;
            }
            case 4: {
                float pulse = 1f + 0.08f * (float) Math.sin(t * 2.2);
                canvas.drawCircle(0f, -8f, 96f * pulse, glowPaint);
                for (int k = 0; k < 8; k++) {
                    double a = k * (Math.PI / 4.0) + t * 0.4;
                    float x1 = (float) Math.cos(a) * 56f;
                    float y1 = -8f + (float) Math.sin(a) * 56f;
                    float x2 = (float) Math.cos(a) * 86f;
                    float y2 = -8f + (float) Math.sin(a) * 86f;
                    canvas.drawLine(x1, y1, x2, y2, thinGoldPaint);
                }
                canvas.drawCircle(0f, -8f, 38f, accentPaint);
                canvas.drawCircle(0f, -8f, 44f, strokePaint);
                break;
            }
            case 5: {
                float stepClimb = (float) ((Math.sin(t * 1.5) + 1.0) * 0.5);
                for (int s = 0; s < 4; s++) {
                    float sx = -78f + s * 42f;
                    float sy = 64f - s * 36f;
                    RectF stepRect = new RectF(sx, sy, sx + 48f, sy + 20f);
                    canvas.drawRect(stepRect, (s == 3) ? accentPaint : fillPaint);
                    canvas.drawRect(stepRect, strokePaint);
                }
                float markerX = -54f + stepClimb * 126f;
                float markerY = 46f - stepClimb * 108f;
                canvas.drawCircle(markerX, markerY, 12f, accentPaint);
                canvas.drawCircle(markerX, markerY, 12f, strokePaint);
                break;
            }
            case 6: {
                float ripple = (frameIndex % 45) / 45f;
                canvas.drawCircle(0f, 0f, 32f + ripple * 86f, thinGoldPaint);
                canvas.drawCircle(0f, 0f, 52f, strokePaint);
                canvas.drawCircle(0f, 0f, 12f, accentPaint);
                break;
            }
            case 7: {
                Path leftPage = new Path();
                leftPage.moveTo(-8f, -54f);
                leftPage.quadTo(-48f, -68f, -88f, -48f);
                leftPage.lineTo(-88f, 54f);
                leftPage.quadTo(-48f, 36f, -8f, 50f);
                leftPage.close();
                Path rightPage = new Path();
                rightPage.moveTo(8f, -54f);
                rightPage.quadTo(48f, -68f, 88f, -48f);
                rightPage.lineTo(88f, 54f);
                rightPage.quadTo(48f, 36f, 8f, 50f);
                rightPage.close();
                canvas.drawPath(leftPage, fillPaint);
                canvas.drawPath(leftPage, strokePaint);
                canvas.drawPath(rightPage, fillPaint);
                canvas.drawPath(rightPage, strokePaint);
                canvas.drawLine(0f, -62f, 0f, 58f, accentPaint);
                break;
            }
            case 8: {
                Path shield = new Path();
                shield.moveTo(0f, -84f);
                shield.lineTo(68f, -54f);
                shield.lineTo(56f, 24f);
                shield.quadTo(34f, 72f, 0f, 92f);
                shield.quadTo(-34f, 72f, -56f, 24f);
                shield.lineTo(-68f, -54f);
                shield.close();
                canvas.drawPath(shield, fillPaint);
                canvas.drawPath(shield, strokePaint);
                canvas.drawCircle(0f, 4f, 18f, accentPaint);
                break;
            }
            case 9: {
                float beat = 1f + 0.08f * (float) Math.pow(Math.max(0.0, Math.sin(frameIndex * 0.14)), 4.0);
                canvas.drawCircle(0f, 0f, 112f * beat, thinGoldPaint);
                canvas.drawCircle(0f, 0f, 84f, fillPaint);
                canvas.drawCircle(0f, 0f, 84f, strokePaint);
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
            default: return "سياق المحاضرة";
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