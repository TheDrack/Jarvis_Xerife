package com.thedrackjesus.jarvislauncher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Screen capture by MediaProjection, only after the user's explicit
 * consent dialog on the projector. No hidden capture: the session ends
 * when the user stops it, when Android revokes it, or when the process
 * dies. Frames are served on the LAN only, behind the Jarvis token, for
 * perception diff/crop. The consent result is never persisted.
 */
final class CaptureManager {
    static final int REQUEST_CODE = 731;
    private static MediaProjection projection;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread thread;
    private static volatile Bitmap lastBitmap;
    private static volatile byte[] lastJpeg;
    private static volatile long lastEncodedTs;
    private static volatile int lastHash;
    private static volatile long lastFrameTs;
    private static volatile String lastError = "";
    // TTL da sessao consentida: captura nao fica aberta para sempre.
    // 2h cobre filme/desenho longo; depois exige novo consentimento.
    static final long SESSION_TTL_MS = 2L * 60L * 60L * 1000L;
    private static volatile long sessionStartedTs;
    private static volatile long sessionExpiresTs;

    private CaptureManager() {}

    static Intent consentIntent(Context ctx) {
        MediaProjectionManager manager = (MediaProjectionManager)
                ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        return manager.createScreenCaptureIntent();
    }

    static synchronized boolean isActive() {
        if (projection != null && sessionExpiresTs > 0
                && System.currentTimeMillis() > sessionExpiresTs) {
            stopLocked();
            lastError = "capture_session_expired";
            return false;
        }
        return projection != null;
    }

    static synchronized long sessionExpiresTs() {
        return projection == null ? 0L : sessionExpiresTs;
    }

    static synchronized long lastFrameTs() {
        return lastFrameTs;
    }

    static synchronized String lastError() {
        return lastError;
    }

    /** PNG is encoded on demand only; per-frame PNG was the main
     *  capture bottleneck on this low-RAM projector (measured
     *  2026-12-18: ~0.4 fps MJPEG while playing video). */
    static byte[] lastPng() {
        if (!isActive()) return null;
        Bitmap b = lastBitmap;
        if (b == null) return null;
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        synchronized (CaptureManager.class) {
            if (lastBitmap == null) return null;
            lastBitmap.compress(Bitmap.CompressFormat.PNG, 90, png);
        }
        return png.toByteArray();
    }

    static synchronized byte[] lastJpeg() {
        return isActive() ? lastJpeg : null;
    }

    /** Copia reduzida do ultimo frame para percepcao leve no proprio
     *  aparelho (ex.: detector de anuncio). Quem chama recicla. */
    static Bitmap latestBitmapCopy() {
        synchronized (CaptureManager.class) {
            if (lastBitmap == null) return null;
            return Bitmap.createScaledBitmap(lastBitmap, 512, 300, true);
        }
    }

    static synchronized int lastHash() {
        return lastHash;
    }

    /**
     * ObservationRef do frame atual (id + hash anti-TOCTOU), ou null
     * sem captura consentida/sem frame. Null = degradar com registro
     * e seguir sem travar botao nem navegacao.
     *
     * Sem checagem de idade do frame: em tela parada o ImageReader nao
     * gera frame novo, e o ultimo frame continua sendo a tela atual.
     * Fingerprint tolerante a ruido (amostra 48x27 em cinza quantizado,
     * mesmo desenho do PC): hash exato do JPEG mudaria com qualquer
     * pixel de preview e o gate nunca estabilizaria.
     */
    static synchronized ObservationRef observationRef(String observationId,
                                                      String kind) {
        if (projection == null || lastBitmap == null) return null;
        Bitmap small = Bitmap.createScaledBitmap(lastBitmap, 48, 27, true);
        try {
            byte[] quantized = new byte[48 * 27];
            int i = 0;
            for (int y = 0; y < 27; y++) {
                for (int x = 0; x < 48; x++) {
                    int p = small.getPixel(x, y);
                    int gray = (((p >> 16) & 0xff) * 3
                            + ((p >> 8) & 0xff) * 6 + (p & 0xff)) / 10;
                    quantized[i++] = (byte) (gray / 16);
                }
            }
            return ObservationRef.of(observationId,
                    ObservationRef.sha256Hex(quantized), kind);
        } finally {
            if (small != lastBitmap) small.recycle();
        }
    }

    static synchronized boolean start(Activity activity, int resultCode, Intent data) {
        stopLocked();
        try {
            MediaProjectionManager manager = (MediaProjectionManager)
                    activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = manager.getMediaProjection(resultCode, data);
            if (projection == null) {
                lastError = "projection_null";
                return false;
            }
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    synchronized (CaptureManager.class) {
                        stopLocked();
                    }
                }
            }, null);

            DisplayMetrics metrics = new DisplayMetrics();
            WindowManager wm = (WindowManager)
                    activity.getSystemService(Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(metrics);
            int width = Math.max(320, Math.min(1024, metrics.widthPixels));
            int height = Math.max(240, Math.min(600, metrics.heightPixels));
            int density = metrics.densityDpi;

            thread = new HandlerThread("jarvis-capture");
            thread.start();
            Handler handler = new Handler(thread.getLooper());
            reader = ImageReader.newInstance(width, height,
                    PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(
                    new ImageReader.OnImageAvailableListener() {
                        @Override
                        public void onImageAvailable(ImageReader r) {
                            Image image = null;
                            try {
                                image = r.acquireLatestImage();
                                if (image == null) return;
                                long now = System.currentTimeMillis();
                                if (now - lastEncodedTs < 100L) return;
                                lastEncodedTs = now;
                                Bitmap frame = toBitmap(image);
                                if (frame != null) {
                                    Bitmap scaled = Bitmap.createScaledBitmap(
                                            frame, 640, 375, true);
                                    ByteArrayOutputStream jpeg =
                                            new ByteArrayOutputStream();
                                    scaled.compress(
                                            Bitmap.CompressFormat.JPEG, 62, jpeg);
                                    if (scaled != frame) scaled.recycle();
                                    byte[] bytes = jpeg.toByteArray();
                                    synchronized (CaptureManager.class) {
                                        Bitmap old = lastBitmap;
                                        lastBitmap = frame;
                                        lastJpeg = bytes;
                                        lastHash = java.util.Arrays.hashCode(bytes);
                                        lastFrameTs = now;
                                        if (old != null && old != frame) old.recycle();
                                    }
                                }
                            } catch (Exception e) {
                                lastError = e.getClass().getSimpleName();
                            } finally {
                                if (image != null) image.close();
                            }
                        }
                    }, handler);
            display = projection.createVirtualDisplay(
                    "jarvis-capture", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);
            lastError = "";
            sessionStartedTs = System.currentTimeMillis();
            sessionExpiresTs = sessionStartedTs + SESSION_TTL_MS;
            return display != null;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName();
            stopLocked();
            return false;
        }
    }

    static synchronized void stop() {
        stopLocked();
    }

    private static void stopLocked() {
        try {
            if (display != null) display.release();
        } catch (Exception ignored) {
        }
        display = null;
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        reader = null;
        try {
            if (projection != null) projection.stop();
        } catch (Exception ignored) {
        }
        projection = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        if (lastBitmap != null) lastBitmap.recycle();
        lastBitmap = null;
        lastJpeg = null;
        lastHash = 0;
        lastFrameTs = 0L;
        sessionStartedTs = 0L;
        sessionExpiresTs = 0L;
    }

    private static Bitmap toBitmap(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowPadding = rowStride - pixelStride * width;
        Bitmap bitmap = Bitmap.createBitmap(
                width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
        bitmap.copyPixelsFromBuffer(buffer);
        Bitmap cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height);
        if (cropped != bitmap) bitmap.recycle();
        return cropped;
    }
}
