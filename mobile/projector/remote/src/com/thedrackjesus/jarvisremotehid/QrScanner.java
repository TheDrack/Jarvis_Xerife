package com.thedrackjesus.jarvisremotehid;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

/**
 * In-app QR scanner (v5.1): Camera2 preview + ZXing core
 * decoder vendored in libs/ (Apache-2.0, see
 * libs/ZXING-LICENSE.txt). No Play Services / ML Kit. Frames
 * are decoded on a background thread; the first decoded text
 * is delivered once and scanning stops. Caller owns the
 * CAMERA permission flow and the plain-language UI around it.
 */
final class QrScanner {
    interface Callback {
        void onQrText(String text);
        void onError(String message);
    }

    private final Context context;
    private final TextureView preview;
    private final Callback callback;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private volatile boolean running;
    private volatile boolean delivered;
    private volatile long lastDecodeMs;

    QrScanner(Context context, TextureView preview, Callback callback) {
        this.context = context;
        this.preview = preview;
        this.callback = callback;
    }

    void start() {
        if (running) return;
        running = true;
        delivered = false;
        thread = new HandlerThread("jarvis-qr-scanner");
        thread.start();
        handler = new Handler(thread.getLooper());
        if (preview.isAvailable()) {
            openCamera();
        } else {
            preview.setSurfaceTextureListener(
                    new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(
                        SurfaceTexture surface, int w, int h) {
                    openCamera();
                }
                @Override public void onSurfaceTextureSizeChanged(
                        SurfaceTexture surface, int w, int h) {}
                @Override public boolean onSurfaceTextureDestroyed(
                        SurfaceTexture surface) {
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(
                        SurfaceTexture surface) {}
            });
        }
    }

    void stop() {
        running = false;
        try {
            if (session != null) session.close();
        } catch (Throwable ignored) {}
        session = null;
        try {
            if (camera != null) camera.close();
        } catch (Throwable ignored) {}
        camera = null;
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {}
        reader = null;
        if (thread != null) thread.quitSafely();
        thread = null;
        handler = null;
    }

    private void fail(final String message) {
        if (!running) return;
        stop();
        preview.post(new Runnable() {
            @Override public void run() { callback.onError(message); }
        });
    }

    private void openCamera() {
        if (!running) return;
        try {
            CameraManager manager = (CameraManager) context
                    .getSystemService(Context.CAMERA_SERVICE);
            String cameraId = null;
            Size best = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars =
                        manager.getCameraCharacteristics(id);
                Integer facing = chars.get(
                        CameraCharacteristics.LENS_FACING);
                if (facing == null || facing
                        != CameraCharacteristics.LENS_FACING_BACK) {
                    continue;
                }
                cameraId = id;
                android.hardware.camera2.params.StreamConfigurationMap map =
                        chars.get(CameraCharacteristics
                                .SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    for (Size size : map.getOutputSizes(
                            ImageFormat.YUV_420_888)) {
                        if (size.getWidth() <= 1280
                                && size.getHeight() <= 960
                                && (best == null
                                        || size.getWidth()
                                                * size.getHeight()
                                                > best.getWidth()
                                                        * best.getHeight())) {
                            best = size;
                        }
                    }
                }
                break;
            }
            if (cameraId == null) {
                fail("Este celular não tem câmera traseira disponível.");
                return;
            }
            final int width = best == null ? 1280 : best.getWidth();
            final int height = best == null ? 720 : best.getHeight();
            reader = ImageReader.newInstance(width, height,
                    ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(
                    new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) {
                    Image image = null;
                    try {
                        image = r.acquireLatestImage();
                        if (image != null) decode(image);
                    } catch (Throwable ignored) {
                    } finally {
                        if (image != null) image.close();
                    }
                }
            }, handler);
            manager.openCamera(cameraId,
                    new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    camera = device;
                    startPreview(width, height);
                }
                @Override public void onDisconnected(
                        CameraDevice device) {
                    device.close();
                    if (camera == device) camera = null;
                }
                @Override public void onError(CameraDevice device,
                                              int error) {
                    device.close();
                    if (camera == device) camera = null;
                    fail("A câmera não abriu. Tente de novo.");
                }
            }, handler);
        } catch (SecurityException e) {
            fail("Sem permissão de câmera.");
        } catch (CameraAccessException | RuntimeException e) {
            fail("A câmera não abriu. Tente de novo.");
        }
    }

    private void startPreview(int width, int height) {
        if (!running || camera == null) return;
        try {
            SurfaceTexture texture = preview.getSurfaceTexture();
            if (texture == null) {
                fail("A câmera não abriu. Tente de novo.");
                return;
            }
            texture.setDefaultBufferSize(width, height);
            final Surface previewSurface = new Surface(texture);
            final Surface readerSurface = reader.getSurface();
            camera.createCaptureSession(
                    Arrays.asList(previewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(
                        CameraCaptureSession s) {
                    session = s;
                    try {
                        CaptureRequest.Builder builder = camera
                                .createCaptureRequest(
                                        CameraDevice.TEMPLATE_PREVIEW);
                        builder.addTarget(previewSurface);
                        builder.addTarget(readerSurface);
                        builder.set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest
                                        .CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        s.setRepeatingRequest(builder.build(), null,
                                handler);
                    } catch (Throwable e) {
                        fail("A câmera não abriu. Tente de novo.");
                    }
                }
                @Override public void onConfigureFailed(
                        CameraCaptureSession s) {
                    fail("A câmera não abriu. Tente de novo.");
                }
            }, handler);
        } catch (Throwable e) {
            fail("A câmera não abriu. Tente de novo.");
        }
    }

    private void decode(Image image) {
        if (!running || delivered) return;
        long now = System.currentTimeMillis();
        if (now - lastDecodeMs < 150L) return;
        lastDecodeMs = now;
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int width = image.getWidth();
            int height = image.getHeight();
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            // ZXing wants tight rows; repack when padded.
            if (rowStride != width) {
                byte[] tight = new byte[width * height];
                for (int y = 0; y < height; y++) {
                    System.arraycopy(data, y * rowStride, tight,
                            y * width, Math.min(width,
                                    data.length - y * rowStride));
                }
                data = tight;
            }
            String text = tryDecode(data, width, height);
            if (text == null) {
                // Phone is portrait, sensor is landscape: also try
                // the frame rotated, which is how the QR appears.
                PlanarYUVLuminanceSource source =
                        new PlanarYUVLuminanceSource(data, width, height,
                                0, 0, width, height, false);
                PlanarYUVLuminanceSource rotated =
                        (PlanarYUVLuminanceSource)
                                source.rotateCounterClockwise();
                text = tryDecode(rotated.getMatrix(),
                        rotated.getWidth(), rotated.getHeight());
            }
            if (text != null && !delivered) {
                delivered = true;
                final String found = text;
                stop();
                preview.post(new Runnable() {
                    @Override public void run() {
                        callback.onQrText(found);
                    }
                });
            }
        } catch (Throwable ignored) {
            // A blurry frame is normal; keep scanning.
        }
    }

    private String tryDecode(byte[] data, int width, int height) {
        try {
            PlanarYUVLuminanceSource source =
                    new PlanarYUVLuminanceSource(data, width, height,
                            0, 0, width, height, false);
            BinaryBitmap bitmap = new BinaryBitmap(
                    new HybridBinarizer(source));
            Map<DecodeHintType, Object> hints =
                    new EnumMap<>(DecodeHintType.class);
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            Result result = new QRCodeReader().decode(bitmap, hints);
            return result == null ? null : result.getText();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
