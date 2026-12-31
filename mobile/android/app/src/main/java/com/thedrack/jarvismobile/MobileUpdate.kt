package com.thedrack.jarvismobile

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Atualização interna do Jarvis Mobile com um toque, igual ao Remote
 * (decisão do Comandante em 29/12/2026): o próprio app verifica a
 * release mais recente no GitHub, compara com o build instalado,
 * baixa o APK, confere tamanho e SHA-256 e abre o instalador do
 * Android. Depois do bootstrap, ninguém caça link de release.
 *
 * Fonte única e pública, sem token: as releases `mobile-build-NNN`
 * publicadas pelo workflow Android Mobile Build, asset
 * `jarvis-mobile.apk`. O versionCode do APK de release é o
 * run_number do workflow, o mesmo NNN da tag — por isso build
 * instalado e build da release são diretamente comparáveis.
 *
 * A lógica de decisão ([MobileUpdateLogic]) é pura e coberta por
 * testes JVM; rede/disco/instalador ficam em [MobileUpdater].
 * Toda falha declara o motivo exato; sucesso nunca é fingido.
 */

/** Oferta de atualização já validada a partir da release do GitHub. */
data class MobileUpdateOffer(
    val build: Int,
    val tag: String,
    val downloadUrl: String,
    val bytes: Long,
    /** SHA-256 hex minúsculo do asset, ou null se a API não trouxe digest. */
    val sha256: String?
)

/** Resultado do parse da release: oferta válida ou motivo exato da recusa. */
sealed class MobileReleaseParse {
    data class Ok(val offer: MobileUpdateOffer) : MobileReleaseParse()
    data class Rejected(val reason: String) : MobileReleaseParse()
}

object MobileUpdateLogic {
    const val REPO = "TheDrack/Jarvis_Xerife"
    // Lista (não /releases/latest): outra release qualquer marcada
    // como latest não pode quebrar a atualização do Mobile. Da lista
    // sai a release mobile-build-NNN de maior build.
    const val RELEASES_URL =
        "https://api.github.com/repos/$REPO/releases?per_page=30"
    const val ASSET_NAME = "jarvis-mobile.apk"

    // APK real tem ~86 MB; limites largos, mas finitos: oferta fora
    // disso é erro ou adulteração, não atualização.
    const val MIN_APK_BYTES = 1_000_000L
    const val MAX_APK_BYTES = 400L * 1024 * 1024

    private val TAG_PATTERN = Regex("^mobile-build-([0-9]{1,9})$")
    private val SHA256_PATTERN = Regex("^[0-9a-fA-F]{64}$")

    /** Build NNN de uma tag `mobile-build-NNN`, ou null se não for essa tag. */
    fun parseBuildFromTag(tag: String?): Int? {
        if (tag == null) return null
        val match = TAG_PATTERN.matchEntire(tag.trim()) ?: return null
        val build = match.groupValues[1].toIntOrNull() ?: return null
        return if (build > 0) build else null
    }

    fun expectedDownloadUrl(tag: String): String =
        "https://github.com/$REPO/releases/download/$tag/$ASSET_NAME"

    /**
     * Da lista de releases do GitHub, escolhe a `mobile-build-NNN`
     * publicada (nem draft nem prerelease) de maior build e a valida
     * por inteiro. Se a de maior build estiver malformada, recusa
     * declarando o motivo — nunca cai em silêncio para uma antiga.
     */
    fun parseLatestMobileRelease(json: String): MobileReleaseParse {
        val list = try {
            JSONArray(json)
        } catch (e: Exception) {
            return MobileReleaseParse.Rejected(
                "resposta do GitHub não é uma lista de releases válida " +
                    "(${e.javaClass.simpleName})"
            )
        }
        var best: JSONObject? = null
        var bestBuild = 0
        for (i in 0 until list.length()) {
            val candidate = list.optJSONObject(i) ?: continue
            if (candidate.optBoolean("draft", false) ||
                candidate.optBoolean("prerelease", false)
            ) {
                continue
            }
            val build = parseBuildFromTag(candidate.optString("tag_name", ""))
                ?: continue
            if (build > bestBuild) {
                bestBuild = build
                best = candidate
            }
        }
        val release = best
            ?: return MobileReleaseParse.Rejected(
                "nenhuma release mobile-build-NNN publicada nas " +
                    "releases recentes do GitHub"
            )
        return parseRelease(release)
    }

    /**
     * Valida uma release do Mobile: asset esperado, URL de download
     * exatamente a canônica da tag, tamanho plausível e digest
     * SHA-256 válido quando a API o fornece.
     */
    fun parseRelease(root: JSONObject): MobileReleaseParse {
        if (root.optBoolean("draft", false)) {
            return MobileReleaseParse.Rejected("release mais recente é rascunho (draft)")
        }
        if (root.optBoolean("prerelease", false)) {
            return MobileReleaseParse.Rejected("release mais recente é prerelease")
        }
        val tag = root.optString("tag_name", "")
        val build = parseBuildFromTag(tag)
            ?: return MobileReleaseParse.Rejected(
                "tag da release mais recente não é mobile-build-NNN: \"$tag\""
            )
        val assets = root.optJSONArray("assets")
        if (assets == null || assets.length() == 0) {
            return MobileReleaseParse.Rejected("release $tag sem assets")
        }
        var asset: JSONObject? = null
        for (i in 0 until assets.length()) {
            val candidate = assets.optJSONObject(i) ?: continue
            if (candidate.optString("name", "") == ASSET_NAME) {
                asset = candidate
                break
            }
        }
        val apk = asset
            ?: return MobileReleaseParse.Rejected(
                "release $tag sem asset $ASSET_NAME"
            )
        val url = apk.optString("browser_download_url", "")
        if (url != expectedDownloadUrl(tag)) {
            return MobileReleaseParse.Rejected(
                "URL de download fora do padrão esperado: \"$url\""
            )
        }
        val bytes = apk.optLong("size", 0L)
        if (bytes < MIN_APK_BYTES || bytes > MAX_APK_BYTES) {
            return MobileReleaseParse.Rejected(
                "tamanho do APK implausível na release $tag: $bytes bytes"
            )
        }
        val digest = apk.optString("digest", "")
        val sha256 = when {
            // Sem digest nao instala: tamanho sozinho nao prova o APK.
            digest.isEmpty() -> return MobileReleaseParse.Rejected(
                "release $tag sem digest sha256 do asset; atualização recusada"
            )
            digest.startsWith("sha256:") &&
                SHA256_PATTERN.matches(digest.removePrefix("sha256:")) ->
                digest.removePrefix("sha256:").lowercase()
            else -> return MobileReleaseParse.Rejected(
                "digest do asset não é sha256 válido: \"$digest\""
            )
        }
        return MobileReleaseParse.Ok(
            MobileUpdateOffer(
                build = build,
                tag = tag,
                downloadUrl = url,
                bytes = bytes,
                sha256 = sha256
            )
        )
    }

    fun isNewer(offer: MobileUpdateOffer, currentBuild: Int): Boolean =
        offer.build > currentBuild

    /**
     * Confere o arquivo baixado contra a oferta. Retorna null se
     * confere, ou o motivo exato da divergência.
     */
    fun verifyDownload(
        offer: MobileUpdateOffer,
        downloadedBytes: Long,
        downloadedSha256: String?
    ): String? {
        if (downloadedBytes != offer.bytes) {
            return "tamanho baixado $downloadedBytes bytes difere do " +
                "anunciado ${offer.bytes} bytes"
        }
        if (offer.sha256 == null) {
            return "release sem digest sha256; atualização recusada"
        }
        if (downloadedSha256 == null) {
            return "não foi possível calcular o SHA-256 do download"
        }
        if (!offer.sha256.equals(downloadedSha256, ignoreCase = true)) {
            return "SHA-256 baixado $downloadedSha256 difere do " +
                "digest da release ${offer.sha256}"
        }
        return null
    }

    /** Rótulo do botão de um toque, igual ao padrão do Remote. */
    fun buttonLabel(offer: MobileUpdateOffer?, currentBuild: Int): String =
        if (offer != null && isNewer(offer, currentBuild)) {
            "⬆ Atualizar Mobile para build ${offer.build}"
        } else {
            "Atualizar Mobile"
        }

    /** Estado declarado ao usuário: atual, disponível e o que fazer. */
    fun statusLabel(offer: MobileUpdateOffer, currentBuild: Int): String =
        if (isNewer(offer, currentBuild)) {
            "Build ${offer.build} disponível (você está no build " +
                "$currentBuild). Um toque baixa, confere e abre o " +
                "instalador do Android."
        } else {
            "Build $currentBuild já é o mais novo " +
                "(release mais recente: build ${offer.build})."
        }

    fun fileName(offer: MobileUpdateOffer): String =
        "jarvis-mobile-build-${offer.build}.apk"
}

/**
 * Rede, disco e instalador da atualização interna. Chamadas de rede
 * e disco são bloqueantes: rodar fora da thread principal.
 */
object MobileUpdater {
    const val INSTALL_STATUS_ACTION_SUFFIX = ".MOBILE_INSTALL_STATUS"

    fun currentBuild(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION") info.versionCode
        }
    } catch (t: Throwable) {
        0
    }

    fun currentVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0)
            .versionName ?: "?"
    } catch (t: Throwable) {
        "?"
    }

    /**
     * Busca a release mais recente (repositório público, sem token).
     * Lança [IllegalStateException] com o motivo exato em falha HTTP
     * ou release recusada pela lógica de validação.
     */
    fun fetchLatestOffer(): MobileUpdateOffer {
        val conn = openGet(MobileUpdateLogic.RELEASES_URL)
        try {
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val code = conn.responseCode
            if (code != 200) {
                val hint = if (code == 403 || code == 429) {
                    " (limite de leitura pública do GitHub; tente de novo em alguns minutos)"
                } else {
                    ""
                }
                throw IllegalStateException(
                    "GitHub respondeu HTTP $code ao verificar a release$hint"
                )
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            return when (val parsed = MobileUpdateLogic.parseLatestMobileRelease(body)) {
                is MobileReleaseParse.Ok -> parsed.offer
                is MobileReleaseParse.Rejected ->
                    throw IllegalStateException(parsed.reason)
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Baixa o APK da oferta para o cache, abortando se passar do
     * tamanho anunciado. Segue redirects só para hosts do GitHub.
     * Retorna o arquivo completo (ainda não conferido).
     */
    fun downloadApk(
        context: Context,
        offer: MobileUpdateOffer,
        onProgressPercent: (Int) -> Unit
    ): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("não foi possível criar a pasta de atualização")
        }
        val apk = File(dir, MobileUpdateLogic.fileName(offer))
        val part = File(dir, apk.name + ".part")
        var url = offer.downloadUrl
        var redirects = 0
        while (true) {
            val conn = openGet(url)
            conn.instanceFollowRedirects = false
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IllegalStateException(
                            "GitHub redirecionou (HTTP $code) sem destino"
                        )
                    if (++redirects > 5) {
                        throw IllegalStateException("redirects demais ao baixar o APK")
                    }
                    url = checkedRedirectUrl(location)
                    continue
                }
                if (code != 200) {
                    throw IllegalStateException("download do APK respondeu HTTP $code")
                }
                var done = 0L
                var lastPercent = -1
                conn.inputStream.use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            done += read
                            if (done > offer.bytes) {
                                throw IllegalStateException(
                                    "download maior que o anunciado " +
                                        "(${offer.bytes} bytes); abortado"
                                )
                            }
                            output.write(buffer, 0, read)
                            val percent = (done * 100 / offer.bytes).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgressPercent(percent)
                            }
                        }
                    }
                }
                if (apk.exists() && !apk.delete()) {
                    throw IllegalStateException("não foi possível substituir o APK anterior")
                }
                if (!part.renameTo(apk)) {
                    throw IllegalStateException("não foi possível finalizar o arquivo do APK")
                }
                return apk
            } catch (t: Throwable) {
                part.delete()
                throw t
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Redirect de download só para o próprio GitHub (asset assinado
     * mora em *.githubusercontent.com). Qualquer outro destino é
     * recusado com o motivo, nunca seguido em silêncio.
     */
    private fun checkedRedirectUrl(location: String): String {
        val parsed = try {
            URL(location)
        } catch (e: Exception) {
            throw IllegalStateException("redirect de download inválido: \"$location\"")
        }
        val host = parsed.host.lowercase()
        val allowed = host == "github.com" ||
            host.endsWith(".githubusercontent.com")
        if (parsed.protocol != "https" || !allowed) {
            throw IllegalStateException(
                "redirect de download para fora do GitHub recusado: " +
                    "${parsed.protocol}://$host"
            )
        }
        return location
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Confere que o APK baixado é mesmo o Jarvis Mobile do build
     * ofertado (pacote e versionCode dentro do arquivo), antes de
     * abrir o instalador. Retorna null se confere.
     */
    fun verifyApkIdentity(
        context: Context,
        apk: File,
        offer: MobileUpdateOffer
    ): String? {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: return "o arquivo baixado não é um APK legível pelo Android"
        if (info.packageName != context.packageName) {
            return "APK baixado é de outro pacote (${info.packageName}), " +
                "não ${context.packageName}"
        }
        val apkBuild = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION") info.versionCode
        }
        if (apkBuild != offer.build) {
            return "APK baixado é build $apkBuild, mas a release " +
                "anunciava build ${offer.build}"
        }
        return null
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 ||
            context.packageManager.canRequestPackageInstalls()

    /** Abre a tela do Android para autorizar instalar pelo Mobile. */
    fun openInstallPermissionSettings(context: Context): Boolean = try {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName)
        )
        context.startActivity(intent)
        true
    } catch (t: Throwable) {
        false
    }

    /**
     * Abre o instalador do Android via PackageInstaller, igual ao
     * Remote: a confirmação final é do Android, na tela dele.
     * O resultado chega no receiver de [registerInstallReceiver].
     */
    fun installApk(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        params.setAppPackageName(context.packageName)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("mobile", 0, apk.length()).use { output ->
                FileInputStream(apk).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                }
                session.fsync(output)
            }
            val status = Intent(context.packageName + INSTALL_STATUS_ACTION_SUFFIX)
            status.setPackage(context.packageName)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(
                context, sessionId, status, flags
            )
            session.commit(pending.intentSender)
        } finally {
            session.close()
        }
    }

    /**
     * Receiver do resultado do instalador (não exportado). Quem
     * chama desregistra com [unregisterInstallReceiver].
     */
    fun registerInstallReceiver(
        context: Context,
        onResult: (status: Int, message: String?, confirmIntent: Intent?) -> Unit
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                val status = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE
                )
                val message =
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                onResult(status, message, confirm)
            }
        }
        val filter = IntentFilter(context.packageName + INSTALL_STATUS_ACTION_SUFFIX)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        return receiver
    }

    fun unregisterInstallReceiver(context: Context, receiver: BroadcastReceiver?) {
        if (receiver == null) return
        try {
            context.unregisterReceiver(receiver)
        } catch (t: Throwable) {
            // Já desregistrado; nada a declarar ao usuário.
        }
    }

    private fun openGet(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "JarvisMobile")
        return conn
    }
}
