package com.thedrack.jarvismobile

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.BaseColumns
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Transporte de volta para a CLI: grava a resposta (grant assinado ou recusa)
 * via MediaStore em Download/[FILE_NAME], onde o Termux lê com o acesso ao
 * armazenamento compartilhado. O arquivo contém grant + assinatura + chave
 * pública (ou o erro de recusa) — nenhum segredo: o grant só carrega o
 * SHA-256 do código de pareamento.
 *
 * Sobrescreve a resposta anterior do próprio app para a CLI nunca ler uma
 * resposta velha como se fosse a atual. Se um arquivo de mesmo nome criado
 * por outro app/instalação impedir a sobrescrita, o Android pode criar uma
 * cópia numerada ("jarvis-pairing-grant (1).json") — limitação declarada no
 * README; a validação física confirma o comportamento no aparelho.
 *
 * As constantes de coluna são referenciadas pela interface que as declara
 * ([BaseColumns._ID], [MediaStore.MediaColumns]): o Kotlin não resolve
 * estáticos Java herdados pela subclasse (MediaStore.Downloads.DISPLAY_NAME
 * é "unresolved reference"), diferente do Java.
 */
object PairingGrantFileWriter {
    const val FILE_NAME = "jarvis-pairing-grant.json"
    const val DISPLAY_PATH = "Download/$FILE_NAME"

    /** Grava [json] (UTF-8) e retorna o caminho de exibição. Lança em falha. */
    fun write(context: Context, json: String): String {
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeViaDownloadsCollection(context, bytes)
        } else {
            writeViaLegacyFilesCollection(context, bytes)
        }
        return DISPLAY_PATH
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeViaDownloadsCollection(context: Context, bytes: ByteArray) {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        // Remove respostas anteriores do próprio app (as únicas visíveis sem
        // permissão ampla no armazenamento com escopo).
        resolver.query(
            collection,
            arrayOf(BaseColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(FILE_NAME),
            null
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            while (cursor.moveToNext()) {
                val uri = Uri.withAppendedPath(collection, cursor.getLong(idColumn).toString())
                resolver.delete(uri, null, null)
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore recusou criar $DISPLAY_PATH")
        try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("MediaStore não abriu $DISPLAY_PATH para escrita")
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, published, null, null)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    /**
     * Android 8–9 (API 26–28): sem coleção Downloads; usa MediaStore.Files com
     * caminho público. Exige WRITE_EXTERNAL_STORAGE (declarada com
     * maxSdkVersion=28 e pedida em runtime pela activity).
     */
    @Suppress("DEPRECATION")
    private fun writeViaLegacyFilesCollection(context: Context, bytes: ByteArray) {
        val resolver = context.contentResolver
        val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadDir.exists()) downloadDir.mkdirs()
        val target = File(downloadDir, FILE_NAME)

        val collection = MediaStore.Files.getContentUri("external")
        resolver.delete(
            collection,
            "${MediaStore.MediaColumns.DATA} = ?",
            arrayOf(target.absolutePath)
        )
        if (target.exists()) target.delete()

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DATA, target.absolutePath)
            put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore recusou criar $DISPLAY_PATH")
        try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("MediaStore não abriu $DISPLAY_PATH para escrita")
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }
}
