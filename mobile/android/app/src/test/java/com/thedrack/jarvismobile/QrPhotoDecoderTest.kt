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
            floatArrayOf(260f, 140f), // topo esquerdo
            floatArrayOf(660f, 190f), // topo direito
            floatArrayOf(720f, 740f), // base direita
            floatArrayOf(180f, 680f)  // base esquerda
        )
        val canvas = IntArray(w * h) { 0xFFC8B8B0.toInt() }
        // Projecao fisica e perspectiva (homografia), nao bilinear.
        val inverse = inverseHomography(corners)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val denom = inverse[6] * x + inverse[7] * y + 1.0
                val u = ((inverse[0] * x + inverse[1] * y + inverse[2]) /
                    denom).toFloat()
                val v = ((inverse[3] * x + inverse[4] * y + inverse[5]) /
                    denom).toFloat()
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

    /** Homografia inversa: canvas -> quadrado unitario do QR. */
    private fun inverseHomography(corners: Array<FloatArray>): DoubleArray {
        val unit = arrayOf(
            doubleArrayOf(0.0, 0.0), doubleArrayOf(1.0, 0.0),
            doubleArrayOf(1.0, 1.0), doubleArrayOf(0.0, 1.0)
        )
        val a = Array(8) { DoubleArray(8) }
        val b = DoubleArray(8)
        for (i in 0 until 4) {
            val x = corners[i][0].toDouble()
            val y = corners[i][1].toDouble()
            val (u, v) = unit[i]
            a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y)
            b[2 * i] = u
            a[2 * i + 1] =
                doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y)
            b[2 * i + 1] = v
        }
        for (col in 0 until 8) {
            var pivot = col
            for (row in col + 1 until 8) {
                if (kotlin.math.abs(a[row][col]) >
                    kotlin.math.abs(a[pivot][col])
                ) pivot = row
            }
            if (pivot != col) {
                val tmpRow = a[col]; a[col] = a[pivot]; a[pivot] = tmpRow
                val tmpB = b[col]; b[col] = b[pivot]; b[pivot] = tmpB
            }
            for (row in col + 1 until 8) {
                val factor = a[row][col] / a[col][col]
                for (k in col until 8) a[row][k] -= factor * a[col][k]
                b[row] -= factor * b[col]
            }
        }
        val result = DoubleArray(8)
        for (row in 7 downTo 0) {
            var sum = b[row]
            for (k in row + 1 until 8) sum -= a[row][k] * result[k]
            result[row] = sum / a[row][row]
        }
        return result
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
