package com.thedrack.jarvismobile

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Coletor de QR por foto: imagem sintetica inclinada/keystone
 * (projecao na parede) tem que ler com correcao automatica;
 * imagem ilegivel declara falha com guia de nova foto.
 */
class QrPhotoDecoderTest {

    private fun qrPixels(text: String, size: Int): IntArray {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                pixels[y * size + x] =
                    if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return pixels
    }

    /** Cola o QR num canvas maior com perspectiva/keystone e luz lavada. */
    private fun projectedPhoto(text: String): Triple<IntArray, Int, Int> {
        val qrSize = 480
        val qr = qrPixels(text, qrSize)
        val w = 900
        val h = 900
        // Cantos do QR no canvas: topo estreito, base larga e
        // inclinado, como projecao keystone fotografada de lado.
        val corners = arrayOf(
            floatArrayOf(300f, 120f), // topo esquerdo
            floatArrayOf(640f, 200f), // topo direito
            floatArrayOf(760f, 760f), // base direita
            floatArrayOf(140f, 640f)  // base esquerda
        )
        val canvas = IntArray(w * h) { 0xFFC8B8B0.toInt() }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val uv = inverseBilinear(corners, x.toFloat(), y.toFloat())
                    ?: continue
                val (u, v) = uv
                if (u < 0f || u > 1f || v < 0f || v > 1f) continue
                val sx = (u * (qrSize - 1)).roundToInt()
                val sy = (v * (qrSize - 1)).roundToInt()
                // Projecao lavada: preto vira cinza, branco vira rosa.
                canvas[y * w + x] =
                    if (qr[sy * qrSize + sx] == 0xFF000000.toInt()) {
                        0xFF5A4A4A.toInt()
                    } else {
                        0xFFF2E4DC.toInt()
                    }
            }
        }
        return Triple(canvas, w, h)
    }

    private fun inverseBilinear(
        corners: Array<FloatArray>, x: Float, y: Float
    ): Pair<Float, Float>? {
        // Newton simples sobre o mapeamento bilinear.
        var u = 0.5f
        var v = 0.5f
        repeat(24) {
            val px = bilinear(corners, u, v, 0)
            val py = bilinear(corners, u, v, 1)
            val ex = x - px
            val ey = y - py
            if (kotlin.math.abs(ex) < 0.5f && kotlin.math.abs(ey) < 0.5f) {
                return u to v
            }
            val dux = bilinear(corners, u + 0.01f, v, 0) - px
            val duy = bilinear(corners, u + 0.01f, v, 1) - py
            val dvx = bilinear(corners, u, v + 0.01f, 0) - px
            val dvy = bilinear(corners, u, v + 0.01f, 1) - py
            val det = dux * dvy - duy * dvx
            if (kotlin.math.abs(det) < 0.0001f) return null
            u += 0.01f * (ex * dvy - ey * dvx) / det
            v += 0.01f * (ey * dux - ex * duy) / det
        }
        return u to v
    }

    private fun bilinear(
        corners: Array<FloatArray>, u: Float, v: Float, axis: Int
    ): Float {
        val top = corners[0][axis] + (corners[1][axis] - corners[0][axis]) * u
        val bottom = corners[3][axis] +
            (corners[2][axis] - corners[3][axis]) * u
        return top + (bottom - top) * v
    }

    @Test
    fun fotoInclinadaKeystoneLeComCorrecao() {
        val text = "jarvis-connect://192.168.0.3:18765?mode=client&code=000000"
        val (pixels, w, h) = projectedPhoto(text)
        val result = QrPhotoDecoder.decode(pixels, w, h)
        assertTrue("esperava Found, veio $result", result is QrPhotoDecoder.Result.Found)
        assertEquals(text, (result as QrPhotoDecoder.Result.Found).text)
    }

    @Test
    fun fotoRetaTambemLe() {
        val text = "jarvis-connect://192.168.0.3:18765?mode=client&code=111111"
        val pixels = qrPixels(text, 480)
        val result = QrPhotoDecoder.decode(pixels, 480, 480)
        assertTrue(result is QrPhotoDecoder.Result.Found)
        assertEquals(text, (result as QrPhotoDecoder.Result.Found).text)
    }

    @Test
    fun fotoIlegivelDeclaraFalhaComGuia() {
        val random = Random(42)
        val w = 600
        val h = 600
        val noise = IntArray(w * h) {
            val v = random.nextInt(90, 170)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val result = QrPhotoDecoder.decode(noise, w, h)
        assertTrue(result is QrPhotoDecoder.Result.Failed)
        val reason = (result as QrPhotoDecoder.Result.Failed).reason
        assertTrue(reason.contains("outra foto"))
    }
}
