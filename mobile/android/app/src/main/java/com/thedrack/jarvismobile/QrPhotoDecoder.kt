package com.thedrack.jarvismobile

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.detector.Detector
import java.util.EnumMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coletor de QR por foto (ordem do Comandante, 31/12/2026): o QR
 * projetado na parede nao leu ao vivo por inclinacao/keystone/
 * lampada. Aqui a foto (tirada ou da galeria) passa por correcoes
 * automaticas no proprio aparelho, sem upload:
 *  1. leitura direta (dois binarizadores, invertido, rotacoes);
 *  2. contraste esticado (projecao lavada) e leitura de novo;
 *  3. detector de cantos do ZXing + warp de perspectiva dos
 *     cantos detectados para um quadrado, e leitura do quadrado.
 * O texto decodificado segue o mesmo fluxo seguro do scanner ao
 * vivo (quem chama valida no projetor antes de guardar). Token
 * nunca vai para log/UI. Falha declara motivo e guia nova foto.
 */
object QrPhotoDecoder {

    sealed class Result {
        data class Found(val text: String, val method: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** pixels ARGB, linha a linha. */
    fun decode(pixels: IntArray, width: Int, height: Int): Result {
        if (width < 40 || height < 40 || pixels.size < width * height) {
            return Result.Failed(
                "Foto pequena demais para ler o QR Code. " +
                    "Tire outra foto, mais perto do código grande " +
                    "na tela do projetor."
            )
        }
        var gray = toGray(pixels, width, height)
        // Foto gigante so atrasa; 1600px no maior lado basta.
        val scaled = downscale(gray, width, height, 1600)
        gray = scaled.first
        val w = scaled.second
        val h = scaled.third

        tryAll(gray, w, h)?.let { return it }
        val stretched = contrastStretch(gray)
        tryAll(stretched, w, h)?.let {
            return Result.Found(it.text, "contraste+" + it.method)
        }
        warpAndDecode(gray, w, h)?.let { return it }
        warpAndDecode(stretched, w, h)?.let {
            return Result.Found(it.text, "contraste+" + it.method)
        }
        return Result.Failed(
            "Não consegui ler o QR Code dessa foto, mesmo " +
                "corrigindo ângulo e contraste. Tire outra foto: " +
                "apague a luz sobre a tela, chegue mais perto e " +
                "enquadre só o código grande, o mais reto que der."
        )
    }

    private fun tryAll(gray: ByteArray, w: Int, h: Int): Result.Found? {
        var current = gray
        var cw = w
        var ch = h
        for (rotation in 0..3) {
            decodeGray(current, cw, ch)?.let {
                return Result.Found(
                    it, if (rotation == 0) "direta" else "girada"
                )
            }
            val inverted = ByteArray(current.size) {
                (255 - (current[it].toInt() and 0xFF)).toByte()
            }
            decodeGray(inverted, cw, ch)?.let {
                return Result.Found(it, "invertida")
            }
            val rotated = rotate90(current, cw, ch)
            current = rotated.first
            cw = rotated.second
            ch = rotated.third
        }
        return null
    }

    private fun decodeGray(gray: ByteArray, w: Int, h: Int): String? {
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        hints[DecodeHintType.TRY_HARDER] = true
        for (makeBitmap in listOf<(LuminanceSource) -> BinaryBitmap>(
            { BinaryBitmap(HybridBinarizer(it)) },
            { BinaryBitmap(GlobalHistogramBinarizer(it)) }
        )) {
            try {
                val source = GraySource(gray, w, h)
                val text = QRCodeReader().decode(makeBitmap(source), hints)?.text
                if (!text.isNullOrBlank()) return text
            } catch (_: Throwable) {
                // tenta o proximo binarizador
            }
        }
        return null
    }

    /**
     * Detector de cantos + warp de perspectiva: os tres cantos
     * achados (finder patterns) e o quarto estimado viram um
     * quadrado amostrado bilinearmente, que o leitor le sem a
     * inclinacao da projecao.
     */
    private fun warpAndDecode(gray: ByteArray, w: Int, h: Int): Result.Found? {
        val matrix = try {
            BinaryBitmap(HybridBinarizer(GraySource(gray, w, h))).blackMatrix
        } catch (_: Throwable) {
            return null
        }
        val points = try {
            Detector(matrix).detect().points
        } catch (_: Throwable) {
            return null
        }
        if (points == null || points.size < 3) return null
        // Detector devolve [bottomLeft, topLeft, topRight] (+alignment).
        val bl = points[0]
        val tl = points[1]
        val tr = points[2]
        // Quarto canto estimado pelo paralelogramo dos tres.
        val brx = tr.x + (bl.x - tl.x)
        val bry = tr.y + (bl.y - tl.y)
        val corners = arrayOf(
            floatArrayOf(tl.x, tl.y),
            floatArrayOf(tr.x, tr.y),
            floatArrayOf(brx, bry),
            floatArrayOf(bl.x, bl.y)
        )
        // Margens para fora dos finder patterns (quiet zone +
        // borda): a estimativa do quarto canto erra conforme a
        // inclinacao, entao tenta varias margens e tamanhos.
        val cx = corners.map { it[0] }.average().toFloat()
        val cy = corners.map { it[1] }.average().toFloat()
        for (margin in listOf(1.18f, 1.0f, 1.35f, 1.5f)) {
            val expanded = Array(4) { i ->
                floatArrayOf(
                    cx + (corners[i][0] - cx) * margin,
                    cy + (corners[i][1] - cy) * margin
                )
            }
            for (size in listOf(640, 480, 900)) {
                val warped = ByteArray(size * size)
                for (y in 0 until size) {
                    val v = y.toFloat() / (size - 1)
                    for (x in 0 until size) {
                        val u = x.toFloat() / (size - 1)
                        val px = bilinear(expanded, u, v, 0)
                        val py = bilinear(expanded, u, v, 1)
                        warped[y * size + x] = sample(gray, w, h, px, py)
                    }
                }
                decodeGray(warped, size, size)?.let {
                    return Result.Found(it, "perspectiva")
                }
                val stretchedWarp = contrastStretch(warped)
                decodeGray(stretchedWarp, size, size)?.let {
                    return Result.Found(it, "perspectiva+contraste")
                }
            }
        }
        return null
    }

    private fun bilinear(
        corners: Array<FloatArray>, u: Float, v: Float, axis: Int
    ): Float {
        val top = corners[0][axis] + (corners[1][axis] - corners[0][axis]) * u
        val bottom = corners[3][axis] +
            (corners[2][axis] - corners[3][axis]) * u
        return top + (bottom - top) * v
    }

    private fun sample(
        gray: ByteArray, w: Int, h: Int, x: Float, y: Float
    ): Byte {
        val xi = x.roundToInt().coerceIn(0, w - 1)
        val yi = y.roundToInt().coerceIn(0, h - 1)
        return gray[yi * w + xi]
    }

    private fun toGray(pixels: IntArray, width: Int, height: Int): ByteArray {
        val gray = ByteArray(width * height)
        for (i in gray.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return gray
    }

    private fun downscale(
        gray: ByteArray, w: Int, h: Int, maxSide: Int
    ): Triple<ByteArray, Int, Int> {
        val biggest = max(w, h)
        if (biggest <= maxSide) return Triple(gray, w, h)
        val step = biggest.toFloat() / maxSide
        val nw = max(1, (w / step).roundToInt())
        val nh = max(1, (h / step).roundToInt())
        val out = ByteArray(nw * nh)
        for (y in 0 until nh) {
            for (x in 0 until nw) {
                val sx = min(w - 1, (x * step).roundToInt())
                val sy = min(h - 1, (y * step).roundToInt())
                out[y * nw + x] = gray[sy * w + sx]
            }
        }
        return Triple(out, nw, nh)
    }

    private fun contrastStretch(gray: ByteArray): ByteArray {
        var lo = 255
        var hi = 0
        for (value in gray) {
            val v = value.toInt() and 0xFF
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        if (hi - lo < 30) return gray
        val out = ByteArray(gray.size)
        for (i in gray.indices) {
            val v = gray[i].toInt() and 0xFF
            out[i] = (((v - lo) * 255) / (hi - lo)).coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun rotate90(
        gray: ByteArray, w: Int, h: Int
    ): Triple<ByteArray, Int, Int> {
        val out = ByteArray(gray.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                out[x * h + (h - 1 - y)] = gray[y * w + x]
            }
        }
        return Triple(out, h, w)
    }

    private class GraySource(
        private val gray: ByteArray, width: Int, height: Int
    ) : LuminanceSource(width, height) {
        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            val out = row?.takeIf { it.size >= width } ?: ByteArray(width)
            System.arraycopy(gray, y * width, out, 0, width)
            return out
        }

        override fun getMatrix(): ByteArray = gray
    }
}
