package com.thedrack.jarvismobile

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.EnumMap

/**
 * Scanner QR dentro do Mobile (migração 31/12/2026): porte do
 * QrScanner.java do Remote — Camera2 + ZXing core 3.5.3 (mesma
 * versão, Apache-2.0), sem Play Services/ML Kit. Frames decodam em
 * thread de fundo; o primeiro texto lido é entregue uma vez e a
 * leitura para. Quem chama é dono da permissão de câmera (pedida
 * na hora, negada declara motivo) e da UI em linguagem simples.
 * O texto do QR (que pode carregar token) nunca vai para log/UI.
 */
class MobileQrScanner(
    private val context: Context,
    private val preview: TextureView,
    private val onQrText: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    @Volatile
    private var running = false

    @Volatile
    private var delivered = false

    @Volatile
    private var lastDecodeMs = 0L

    fun start() {
        if (running) return
        running = true
        delivered = false
        val t = HandlerThread("jarvis-mobile-qr-scanner")
        t.start()
        thread = t
        handler = Handler(t.looper)
        if (preview.isAvailable) {
            openCamera()
        } else {
            preview.surfaceTextureListener =
                object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture, width: Int, height: Int
                    ) = openCamera()

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture, width: Int, height: Int
                    ) = Unit

                    override fun onSurfaceTextureDestroyed(
                        surface: SurfaceTexture
                    ): Boolean = true

                    override fun onSurfaceTextureUpdated(
                        surface: SurfaceTexture
                    ) = Unit
                }
        }
    }

    fun stop() {
        running = false
        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        runCatching { reader?.close() }
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun fail(message: String) {
        if (!running) return
        stop()
        preview.post { onError(message) }
    }

    private fun openCamera() {
        if (!running) return
        try {
            val manager = context.getSystemService(
                Context.CAMERA_SERVICE
            ) as CameraManager
            var cameraId: String? = null
            var best: Size? = null
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == null ||
                    facing != CameraCharacteristics.LENS_FACING_BACK
                ) continue
                cameraId = id
                val map = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )
                if (map != null) {
                    for (size in map.getOutputSizes(ImageFormat.YUV_420_888)) {
                        if (size.width <= 1280 && size.height <= 960 &&
                            (best == null ||
                                size.width * size.height >
                                best.width * best.height)
                        ) {
                            best = size
                        }
                    }
                }
                break
            }
            if (cameraId == null) {
                fail("Este celular não tem câmera traseira disponível.")
                return
            }
            val width = best?.width ?: 1280
            val height = best?.height ?: 720
            val imageReader = ImageReader.newInstance(
                width, height, ImageFormat.YUV_420_888, 2
            )
            reader = imageReader
            imageReader.setOnImageAvailableListener({ r ->
                var image: Image? = null
                try {
                    image = r.acquireLatestImage()
                    if (image != null) decode(image)
                } catch (_: Throwable) {
                } finally {
                    image?.close()
                }
            }, handler)
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        startPreview(width, height)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (camera == device) camera = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (camera == device) camera = null
                        fail("A câmera não abriu. Tente de novo.")
                    }
                },
                handler
            )
        } catch (_: SecurityException) {
            fail("Sem permissão de câmera.")
        } catch (_: CameraAccessException) {
            fail("A câmera não abriu. Tente de novo.")
        } catch (_: RuntimeException) {
            fail("A câmera não abriu. Tente de novo.")
        }
    }

    private fun startPreview(width: Int, height: Int) {
        val device = camera
        if (!running || device == null) return
        try {
            val texture = preview.surfaceTexture
            if (texture == null) {
                fail("A câmera não abriu. Tente de novo.")
                return
            }
            texture.setDefaultBufferSize(width, height)
            val previewSurface = Surface(texture)
            val readerSurface = reader?.surface
            if (readerSurface == null) {
                fail("A câmera não abriu. Tente de novo.")
                return
            }
            device.createCaptureSession(
                listOf(previewSurface, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val builder = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_PREVIEW
                            )
                            builder.addTarget(previewSurface)
                            builder.addTarget(readerSurface)
                            builder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )
                            s.setRepeatingRequest(builder.build(), null, handler)
                        } catch (_: Throwable) {
                            fail("A câmera não abriu. Tente de novo.")
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        fail("A câmera não abriu. Tente de novo.")
                    }
                },
                handler
            )
        } catch (_: Throwable) {
            fail("A câmera não abriu. Tente de novo.")
        }
    }

    private fun decode(image: Image) {
        if (!running || delivered) return
        val now = System.currentTimeMillis()
        if (now - lastDecodeMs < 150L) return
        lastDecodeMs = now
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            var data = ByteArray(buffer.remaining())
            buffer.get(data)
            // ZXing quer linhas justas; reempacota quando há padding.
            if (rowStride != width) {
                val tight = ByteArray(width * height)
                for (y in 0 until height) {
                    System.arraycopy(
                        data, y * rowStride, tight, y * width,
                        minOf(width, data.size - y * rowStride)
                    )
                }
                data = tight
            }
            var text = tryDecode(data, width, height)
            if (text == null) {
                // Celular em pé, sensor deitado: tenta o frame
                // girado, que é como o QR aparece.
                val source = PlanarYUVLuminanceSource(
                    data, width, height, 0, 0, width, height, false
                )
                val rotated = source.rotateCounterClockwise()
                    as PlanarYUVLuminanceSource
                text = tryDecode(rotated.matrix, rotated.width, rotated.height)
            }
            if (text != null && !delivered) {
                delivered = true
                val found = text
                stop()
                preview.post { onQrText(found) }
            }
        } catch (_: Throwable) {
            // Frame borrado é normal; continua lendo.
        }
    }

    private fun tryDecode(data: ByteArray, width: Int, height: Int): String? {
        return try {
            val source = PlanarYUVLuminanceSource(
                data, width, height, 0, 0, width, height, false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
            hints[DecodeHintType.TRY_HARDER] = true
            QRCodeReader().decode(bitmap, hints)?.text
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Caixa do scanner em Compose: preview Camera2 via AndroidView,
 * instrução em linguagem simples e botão de cancelar. Permissão
 * de câmera é pedida por quem chama, antes de mostrar isto.
 */
@Composable
fun QrScannerBox(
    onQrText: (String) -> Unit,
    onError: (String) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val preview = remember { TextureView(context) }
    val disposed = remember { booleanArrayOf(false) }
    val scannerRef = remember { arrayOfNulls<MobileQrScanner>(1) }
    val scanner = remember {
        MobileQrScanner(
            context, preview,
            onQrText = { text ->
                onQrText(text)
                // QR invalido mantem a caixa aberta (quem chama
                // declara o motivo): religa a camera para outra
                // leitura, igual ao Remote. QR valido fecha a
                // caixa e o dispose cancela este reinicio.
                android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed({
                        if (!disposed[0]) scannerRef[0]?.start()
                    }, 600)
            },
            onError = onError
        )
    }
    scannerRef[0] = scanner
    DisposableEffect(Unit) {
        disposed[0] = false
        scanner.start()
        onDispose {
            disposed[0] = true
            scanner.stop()
        }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(
            "Aponte a câmera para o QR Code na tela do projetor " +
                "(Home → 📷 Conectar celular). A leitura começa sozinha.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Muted
        )
        Box(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                .border(
                    1.dp,
                    JarvisColors.Mint.copy(alpha = 0.55f),
                    RoundedCornerShape(2.dp)
                )
                .padding(1.dp)
        ) {
            AndroidView(
                factory = { preview },
                modifier = Modifier.fillMaxWidth().height(280.dp)
            )
        }
        Text(
            "Se o QR não aparecer, limpe a lente e aproxime a tela do projetor.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Dim,
            modifier = Modifier.padding(top = 6.dp)
        )
        HudButton(
            label = "Cancelar leitura",
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
}
