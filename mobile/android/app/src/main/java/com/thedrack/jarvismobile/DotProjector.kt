package com.thedrack.jarvismobile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Canal LAN pareado DOT -> projetor (fatia nomeada em 29/12/2026).
 *
 * Reaproveita o protocolo que o Remote já usa. Desde 30/12/2026
 * este mesmo canal também carrega o controle remoto interno do
 * Mobile (RemoteControl.kt); o app Remote separado foi
 * descontinuado quando o controle interno ficou pronto:
 * descoberta UDP na porta 18766 (`{"action":"discover"}` responde só
 * identidade, sem token), pareamento de IA existente do Launcher
 * (`POST /pair/claim` com o código de 6 dígitos da tela do projetor,
 * token por cliente guardado só como hash lá) e comando de voz
 * determinístico do projetor (`POST /cmd` `voice_command`, escopo
 * navigate + escopo do comando; os escopos padrão do pareamento --
 * status/navigate/open/message -- cobrem mídia, sem power/capture).
 *
 * O token do DOT fica cifrado no Android Keystore neste aparelho,
 * nunca em log, chat ou registro de supervisão. Comando de mídia só
 * declara sucesso com `executed=true` do projetor (pós-condição);
 * qualquer outro desfecho declara o motivo exato: não pareado,
 * projetor não encontrado na rede, escopo negado, não reconhecido
 * ou falha de transporte -- nunca "tenta mais tarde" genérico.
 */
object DotProjectorContract {
    const val HTTP_PORT = 18765
    const val UDP_PORT = 18766
    const val SOURCE = "dot"
    const val CLIENT_NAME = "Jarvis Mobile DOT"

    data class Candidate(
        val ip: String,
        val deviceId: String,
        val name: String,
        val port: Int
    )

    /** Resposta de descoberta; null se não for um Jarvis Launcher. */
    fun parseDiscovery(fromIp: String, json: String): Candidate? {
        if (!isPrivateIpv4(fromIp)) return null
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.optString("app") != "jarvis-launcher") return null
        val deviceId = root.optString("device_id")
        if (deviceId.isBlank()) return null
        val port = root.optInt("port", HTTP_PORT)
        return Candidate(
            ip = fromIp,
            deviceId = deviceId,
            name = root.optString("name", "Jarvis Projetor"),
            port = if (port in 1024..65535) port else HTTP_PORT
        )
    }

    /**
     * Com device_id conhecido, só o mesmo projetor físico conta (IP
     * de DHCP muda; identidade não). Sem conhecido, candidato único
     * pode parear -- o código de 6 dígitos da tela é a prova.
     */
    fun choose(candidates: List<Candidate>, knownDeviceId: String?): Candidate? {
        if (!knownDeviceId.isNullOrBlank()) {
            return candidates.firstOrNull { it.deviceId == knownDeviceId }
        }
        val distinct = candidates.distinctBy { it.deviceId }
        return if (distinct.size == 1) distinct[0] else null
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168) ||
            octets[0] == 127
    }

    /** Broadcast /24 do IP local, ou null se não parseável. */
    fun subnetBroadcast(ip: String): String? {
        if (!isPrivateIpv4(ip)) return null
        val parts = ip.trim().split(".")
        return "${parts[0]}.${parts[1]}.${parts[2]}.255"
    }

    fun voiceCommandPayload(text: String, playlistUrl: String = ""): String {
        val payload = JSONObject()
            .put("action", "voice_command")
            .put("text", text)
            .put("source", SOURCE)
            // O DOT fala a resposta neste aparelho: um aparelho por vez,
            // sem fila de síntese do Remote no meio.
            .put("speak_reply", false)
        // "Músicas boas": o link mora no atalho do cliente, como no
        // Remote; sem ele o Launcher declara playlist_url_required.
        if (playlistUrl.isNotBlank()) payload.put("playlist_url", playlistUrl.trim())
        return payload.toString()
    }

    const val PAIRING_CODE_LENGTH = 6

    /**
     * Campo de código de pareamento (correção 30/12/2026): só
     * dígitos, no máximo 6. Colar "123 456" da tela agrupada do
     * projetor também entra; letra/espaço nunca apaga o que já
     * foi digitado.
     */
    fun sanitizePairingCode(input: String): String =
        input.filter { it.isDigit() }.take(PAIRING_CODE_LENGTH)

    /** Botão Parear só responde com o código completo. */
    fun isCompletePairingCode(code: String): Boolean =
        code.length == PAIRING_CODE_LENGTH && code.all { it.isDigit() }

    fun pairClaimPayload(code: String, function: String = "dot"): String =
        JSONObject()
            .put("code", code.trim())
            .put(
                "name",
                if (function == "remote") "Jarvis Mobile Controle"
                else CLIENT_NAME
            )
            .put("function", function)
            .put("device_name", "Celular")
            .toString()

    /** Pedido de autorizacao de funcao nova no mesmo dispositivo. */
    fun enrollPayload(function: String, pairedDeviceId: String = ""): String =
        JSONObject()
            .put("function", function)
            .put("device_name", "Celular")
            .put(
                "name",
                if (function == "remote") "Jarvis mobile remote"
                else "Jarvis $function"
            )
            .apply {
                if (pairedDeviceId.isNotBlank()) {
                    put("paired_device_id", pairedDeviceId.trim())
                }
            }
            .toString()

    /**
     * Motivo falavel do teste de canal quando o projetor nao
     * aceitou a credencial; null quando respondeu 2xx.
     */
    fun channelFailureReason(httpCode: Int, who: String): String? {
        if (httpCode in 200..299) return null
        if (httpCode == 401 || httpCode == 403) {
            return "O projetor recusou a credencial de $who (código " +
                "$httpCode). Ela pode ter sido revogada: reautorize no " +
                "painel Projetor."
        }
        return "O projetor respondeu com erro $httpCode ao teste de canal."
    }

    const val REMOTE_NOT_PAIRED_REASON =
        "Power/Sleep ainda não autorizados neste celular; em " +
            "Configurações do controle, toca em Autorizar Power/Sleep " +
            "(um toque, sem código) ou pareia com o código da tela " +
            "Conectar celular do projetor"

    sealed interface Outcome {
        /** Projetor executou: pós-condição é o executed=true dele. */
        data class Executed(val command: String, val replyText: String) : Outcome
        /** Parser do projetor não reconheceu: cérebro pode tentar. */
        data object NotRecognized : Outcome
        /** Não executou, com motivo falável exato. */
        data class Failed(val reason: String) : Outcome
    }

    /** Julga a resposta HTTP do voice_command sem fingir sucesso. */
    fun judgeVoiceReply(httpCode: Int, body: String): Outcome {
        val root = runCatching { JSONObject(body) }.getOrNull()
        // 403 com scope_denied:<escopo> e motivo exato, nao
        // "pareie de novo" generico (DOT 403, 31/12/2026).
        val error = root?.optString("error").orEmpty()
        if (error.startsWith("scope_denied")) {
            val need = error.substringAfter(":", "").ifBlank { "?" }
            return Outcome.Failed(
                "o projetor negou o escopo $need para o DOT; " +
                    "reautorize o DOT pelo celular no painel Projetor"
            )
        }
        if (httpCode == 401 || httpCode == 403) {
            return Outcome.Failed(
                "o projetor recusou o pareamento do DOT; pareie de novo " +
                    "no painel Projetor do Jarvis Mobile"
            )
        }
        if (root == null) {
            return Outcome.Failed("o projetor respondeu de um jeito que não entendi")
        }
        if (error == "rate_limited") {
            return Outcome.Failed("o projetor pediu para esperar um pouco entre comandos")
        }
        if (root.optBoolean("executed", false)) {
            return Outcome.Executed(
                command = root.optString("command", "voice_command"),
                replyText = root.optString("reply_text")
            )
        }
        if (!root.optBoolean("recognized", false)) return Outcome.NotRecognized
        val reply = root.optString("reply_text")
        return Outcome.Failed(
            if (reply.isNotBlank()) reply
            else "o projetor reconheceu, mas não executou o comando"
        )
    }

    const val NOT_PAIRED_REASON =
        "o DOT ainda não está pareado com o projetor; o pareamento é " +
            "no painel Projetor do Jarvis Mobile, com o código da tela dele"
    const val NOT_FOUND_REASON =
        "não encontrei o projetor nesta rede; ele pode estar desligado " +
            "ou em outra rede Wi-Fi"
}

/** Pareamento guardado: identidade em claro, token cifrado (Keystore). */
class DotProjectorStore(
    private val ctx: Context,
    private val prefix: String = "dot"
) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Pairing(
        val ip: String,
        val port: Int,
        val deviceId: String,
        val clientId: String,
        val token: String,
        val pairedDeviceId: String = ""
    )

    fun pairing(): Pairing? {
        val deviceId = prefs.getString(key("proj_device_id"), null) ?: return null
        val token = readToken() ?: return null
        return Pairing(
            ip = prefs.getString(key("proj_ip"), "") ?: "",
            port = prefs.getInt(key("proj_port"), DotProjectorContract.HTTP_PORT),
            deviceId = deviceId,
            clientId = prefs.getString(key("proj_client_id"), "") ?: "",
            token = token,
            pairedDeviceId = prefs.getString(key("proj_paired_device_id"), "") ?: ""
        )
    }

    fun isPaired(): Boolean = pairing() != null

    /** Link da playlist "músicas boas" (atalho do cliente). */
    fun playlistUrl(): String = prefs.getString(KEY_PLAYLIST, "") ?: ""

    fun savePlaylistUrl(url: String) {
        prefs.edit().putString(KEY_PLAYLIST, url.trim()).commit()
    }

    fun save(pairing: Pairing) {
        saveToken(pairing.token)
        prefs.edit()
            .putString(key("proj_ip"), pairing.ip)
            .putInt(key("proj_port"), pairing.port)
            .putString(key("proj_device_id"), pairing.deviceId)
            .putString(key("proj_client_id"), pairing.clientId)
            .putString(key("proj_paired_device_id"), pairing.pairedDeviceId)
            .commit()
    }

    /** IP de DHCP mudou: mesma identidade, endereço novo. */
    fun updateAddress(ip: String, port: Int) {
        prefs.edit().putString(key("proj_ip"), ip).putInt(key("proj_port"), port).commit()
    }

    fun clear() {
        prefs.edit()
            .remove(key("proj_ip")).remove(key("proj_port")).remove(key("proj_device_id"))
            .remove(key("proj_client_id")).remove(key("proj_paired_device_id"))
            .remove(key("proj_iv")).remove(key("proj_body"))
            .commit()
    }

    private fun saveToken(token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val body = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(key("proj_iv"), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(key("proj_body"), Base64.encodeToString(body, Base64.NO_WRAP))
            .commit()
    }

    private fun readToken(): String? {
        val iv = prefs.getString(key("proj_iv"), null) ?: return null
        val body = prefs.getString(key("proj_body"), null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, getOrCreateKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(body, Base64.NO_WRAP)), Charsets.UTF_8)
                .takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias(), null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias(),
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    // dot: chaves historicas dot_proj_*; remote: remote_proj_*.
    // Credencial por funcao, identidade/revogacao do dispositivo.
    private fun key(suffix: String): String = "${prefix}_$suffix"
    private fun alias(): String = "${prefix}_projector_token_key"

    companion object {
        private const val PREFS = "jarvis_session"
        private const val KEY_PLAYLIST = "dot_musicas_boas_url"
    }
}

/**
 * Cliente LAN do DOT. Bloqueante: chamar de thread de fundo.
 * Sem conexão mantida: cada comando é uma requisição, como o Remote.
 */
class DotProjectorClient(private val ctx: Context) {
    private val store = DotProjectorStore(ctx)
    // Funcao remote (controle interno + Power/Sleep, 30/12/2026):
    // credencial propria, mesmo dispositivo/revogacao. DOT nao
    // ganha power; quem executa Power/Sleep e esta funcao.
    private val remoteStore = DotProjectorStore(ctx, prefix = "remote")

    fun isPaired(): Boolean = store.isPaired()
    fun isRemotePaired(): Boolean = remoteStore.isPaired()

    /**
     * Boletim do /status?lite=1: último app aberto e recado da tela,
     * quando o projetor devolve. Null = sem resposta autenticada.
     */
    fun fetchBriefStatus(): Pair<String, String>? {
        val owner = if (remoteStore.isPaired()) remoteStore else store
        val pairing = owner.pairing() ?: return null
        val reply = httpGet(pairing.ip, pairing.port, "/status?lite=1", pairing.token)
            ?: return null
        if (reply.first !in 200..299) return null
        val root = runCatching { JSONObject(reply.second) }.getOrNull() ?: return null
        return root.optString("last_open_app") to root.optString("message")
    }

    /**
     * Controle interno funciona com qualquer das credenciais do
     * dispositivo (remote preferida, DOT de reserva): o status da
     * página do controle tem que refletir isso, senão declara
     * "sem pareamento" com botão funcionando (30/12/2026).
     */
    fun isAnyPaired(): Boolean = isRemotePaired() || isPaired()

    /**
     * Credencial de dono neste celular (token do QR em modo dono,
     * sem client_id). Só com ela o botão de atualizar o projetor
     * aparece; cliente escopado remote não tem maintenance e o
     * projetor recusaria de qualquer forma.
     */
    fun hasOwnerCredential(): Boolean =
        ProjectorUpdateLogic.hasOwnerCredential(
            remoteStore.pairing()?.clientId
        )

    /**
     * Atualização automática do projetor espelhada no Mobile
     * (31/12/2026): manda o Launcher verificar/instalar/voltar
     * sozinho pela credencial de dono. Devolve a mensagem já
     * julgada; instalação só é confirmada pelo health lá.
     */
    fun projectorUpdate(action: String): String {
        val pairing = remoteStore.pairing()
            ?: return "Controle ainda não pareado: pareie pelo QR " +
                "da tela do projetor para atualizar ele daqui."
        if (!hasOwnerCredential()) {
            return "Esta credencial é de cliente (escopo remote), " +
                "sem dono/manutenção: o projetor recusaria. " +
                "Pareie como dono pelo QR da tela dele ou use o " +
                "botão Atualização automática na Home do projetor."
        }
        return when (val result = postCmd(
            pairing, ProjectorUpdateLogic.payload(action),
            readTimeoutMs = 15_000, owner = remoteStore
        )) {
            is CmdResult.Reply ->
                ProjectorUpdateLogic.judgeReply(result.code, result.body)
            is CmdResult.TransportFailed ->
                "Atualização não chegou ao projetor: ${result.reason}."
        }
    }

    /** Descobre projetores Jarvis na LAN (identidade, sem token). */
    fun discover(timeoutMs: Int = 1_600): List<DotProjectorContract.Candidate> {
        val found = LinkedHashMap<String, DotProjectorContract.Candidate>()
        val targets = mutableSetOf("255.255.255.255")
        localIpv4()?.let { ip ->
            DotProjectorContract.subnetBroadcast(ip)?.let { targets.add(it) }
        }
        store.pairing()?.ip?.takeIf { it.isNotBlank() }?.let { targets.add(it) }
        val payload = """{"action":"discover"}""".toByteArray(Charsets.UTF_8)
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 350
                for (target in targets) {
                    runCatching {
                        socket.send(
                            DatagramPacket(
                                payload, payload.size,
                                InetAddress.getByName(target),
                                DotProjectorContract.UDP_PORT
                            )
                        )
                    }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: Exception) {
                        continue
                    }
                    val fromIp = packet.address?.hostAddress ?: continue
                    val body = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    DotProjectorContract.parseDiscovery(fromIp, body)?.let {
                        found[it.deviceId] = it
                    }
                }
            }
        }
        return found.values.toList()
    }

    sealed interface PairResult {
        data class Paired(
            val deviceId: String,
            /** QR tambem autorizou o DOT no mesmo toque. */
            val dotPaired: Boolean = false
        ) : PairResult
        data class Failed(val reason: String) : PairResult
    }

    /**
     * Pareia com o código de 6 dígitos da tela do projetor
     * (Configurações -> Conectar outra IA). O código é a prova de
     * presença; token novo nasce no projetor e só o hash fica lá.
     */
    fun pair(code: String, function: String = "dot"): PairResult {
        val clean = DotProjectorContract.sanitizePairingCode(code)
        if (!DotProjectorContract.isCompletePairingCode(clean)) {
            return PairResult.Failed("O código de pareamento tem 6 dígitos, como na tela do projetor.")
        }
        val candidates = discover()
        if (candidates.isEmpty()) {
            return PairResult.Failed(
                "Não encontrei o projetor nesta rede. Confira se ele está ligado " +
                    "e no mesmo Wi-Fi do celular."
            )
        }
        var lastError = "código inválido ou expirado; gere outro na tela do projetor"
        for (candidate in candidates) {
            val reply = httpPost(
                candidate.ip, candidate.port, "/pair/claim", null,
                DotProjectorContract.pairClaimPayload(clean, function)
            ) ?: continue
            val root = runCatching { JSONObject(reply.second) }.getOrNull() ?: continue
            if (reply.first in 200..299 && root.optBoolean("ok", false)) {
                val token = root.optString("token")
                if (token.isBlank()) continue
                (if (function == "remote") remoteStore else store).save(
                    DotProjectorStore.Pairing(
                        ip = candidate.ip,
                        port = candidate.port,
                        deviceId = root.optString("device_id", candidate.deviceId),
                        clientId = root.optString("client_id"),
                        token = token,
                        pairedDeviceId = root.optString("paired_device_id")
                    )
                )
                return PairResult.Paired(candidate.deviceId)
            }
            if (root.optString("error") == "invalid_or_expired_pairing_code") {
                lastError = "código inválido ou expirado; gere outro na tela do projetor"
            }
        }
        return PairResult.Failed("Não pareou: $lastError.")
    }

    /**
     * Conecta pelo QR lido na tela do projetor (migração do
     * Remote, 31/12/2026). Valida ANTES de salvar: QR velho ou de
     * outro aparelho não sobrescreve a configuração anterior.
     * - Cliente: código de uso único vira cliente escopado
     *   `remote` via /pair/claim (a chave-mestra nunca viaja).
     * - Dono: IP+token do QR; token só é guardado (cifrado, como
     *   os outros) depois de o projetor aceitar o status lite.
     * Token nunca aparece em mensagem, log ou UI.
     */
    fun connectFromQr(target: QrConnect.Target): PairResult {
        if (target.mode == QrConnect.Mode.CLIENT) {
            val reply = httpPost(
                target.ip, target.port, "/pair/claim", null,
                DotProjectorContract.pairClaimPayload(target.pairCode, "remote")
            ) ?: return PairResult.Failed(
                "Li o QR Code, mas o projetor não respondeu nesse " +
                    "endereço. Mesmo Wi-Fi? Ele pode ter mudado de IP: " +
                    "gere um QR novo na tela dele."
            )
            val root = runCatching { JSONObject(reply.second) }.getOrNull()
            if (reply.first !in 200..299 || root == null ||
                !root.optBoolean("ok", false) ||
                root.optString("token").isBlank()
            ) {
                return PairResult.Failed(
                    "Li o QR Code, mas o código venceu ou já foi usado. " +
                        "Ele se renova sozinho na tela do projetor: leia o novo."
                )
            }
            val deviceId = root.optString("device_id")
            if (deviceId.isBlank()) {
                return PairResult.Failed(
                    "O projetor aceitou o código, mas não declarou a " +
                        "identidade dele; não salvei nada. Tenta de novo."
                )
            }
            val remoteToken = root.optString("token")
            val remotePairedDeviceId = root.optString("paired_device_id")
            remoteStore.save(
                DotProjectorStore.Pairing(
                    ip = target.ip,
                    port = target.port,
                    deviceId = deviceId,
                    clientId = root.optString("client_id"),
                    token = remoteToken,
                    pairedDeviceId = remotePairedDeviceId
                )
            )
            // QR unificado (02/01/2027): nos dois modos o mesmo toque
            // autoriza o DOT. Se o projetor recusar, o controle fica
            // pareado e o painel oferece o botao de autorizar o DOT.
            val dotPaired = enrollDotWithToken(
                target.ip, target.port, deviceId, remoteToken,
                remotePairedDeviceId
            )
            return PairResult.Paired(deviceId, dotPaired)
        }
        // Modo dono: valida o token no projetor antes de guardar.
        val status = httpGet(
            target.ip, target.port, "/status?lite=1", target.token
        )
        if (status == null || status.first !in 200..299) {
            return PairResult.Failed(
                "Li o QR Code, mas o projetor não aceitou: ele pode " +
                    "estar antigo. No projetor, abra Home → 📷 Conectar " +
                    "celular para gerar um novo e leia de novo. A " +
                    "configuração anterior ficou intacta."
            )
        }
        val health = httpGet(target.ip, target.port, "/health", null)
        val deviceId = health?.let {
            runCatching { JSONObject(it.second) }.getOrNull()
                ?.optString("device_id")
        }.orEmpty()
        if (deviceId.isBlank()) {
            return PairResult.Failed(
                "O projetor aceitou, mas não declarou a identidade " +
                    "dele; não salvei nada. Tenta de novo."
            )
        }
        remoteStore.save(
            DotProjectorStore.Pairing(
                ip = target.ip,
                port = target.port,
                deviceId = deviceId,
                clientId = "",
                token = target.token,
                pairedDeviceId = ""
            )
        )
        // Modo dono: reutiliza o dispositivo do DOT que ja existir
        // neste celular para o mesmo projetor. Sem isso, o envio
        // com paired_device_id vazio podia criar outro dispositivo
        // e deixar tokens antigos vivos. Sem DOT anterior, o
        // projetor usa o dispositivo de dono (idempotente).
        val reuseDeviceId = store.pairing()
            ?.takeIf { it.deviceId == deviceId }
            ?.pairedDeviceId.orEmpty()
        val dotPaired = enrollDotWithToken(
            target.ip, target.port, deviceId, target.token, reuseDeviceId
        )
        return PairResult.Paired(deviceId, dotPaired)
    }

    /**
     * Autoriza a funcao DOT pela credencial de controle ja pareada
     * neste celular. Salva o token novo do DOT cifrado; falha nao
     * derruba o pareamento do controle.
     */
    private fun enrollDotWithToken(
        ip: String, port: Int, projectorDeviceId: String,
        controllerToken: String, pairedDeviceId: String
    ): Boolean {
        if (controllerToken.isBlank()) return false
        val reply = httpPost(
            ip, port, "/pair/device/enroll", controllerToken,
            DotProjectorContract.enrollPayload("dot", pairedDeviceId),
            readTimeoutMs = 8_000
        ) ?: return false
        val root = runCatching { JSONObject(reply.second) }.getOrNull()
            ?: return false
        if (reply.first !in 200..299 || !root.optBoolean("ok", false)) {
            return false
        }
        val token = root.optString("token")
        if (token.isBlank()) return false
        store.save(
            DotProjectorStore.Pairing(
                ip = ip,
                port = port,
                deviceId = root.optString("device_id")
                    .ifBlank { projectorDeviceId },
                clientId = root.optString("client_id"),
                token = token,
                pairedDeviceId = root.optString("paired_device_id")
            )
        )
        return true
    }

    /**
     * Recuperação sem controle físico (migração do Remote,
     * 31/12/2026): descobre o projetor na LAN e pede que ele
     * mostre o código/QR na tela dele (POST /pair/show-connect).
     * O código só aparece lá; a resposta não carrega credencial.
     * Devolve a mensagem falável já julgada, com a espera do rate
     * limit declarada quando for o caso.
     */
    fun requestRecoveryPairing(): String {
        val candidates = discover()
        if (candidates.isEmpty()) {
            return "Não achei o projetor na rede. Confira se ele está " +
                "ligado (luz azul) e no mesmo Wi-Fi do celular."
        }
        var lastFailure: String? = null
        for (candidate in candidates) {
            val reply = httpPost(
                candidate.ip, candidate.port, "/pair/show-connect",
                null, ShowConnect.payload(), readTimeoutMs = 8_000
            ) ?: continue
            val outcome = ShowConnect.judge(reply.first, reply.second)
            if (outcome is ShowConnect.Outcome.Failed) {
                lastFailure = ShowConnect.message(outcome)
                continue
            }
            return ShowConnect.message(outcome)
        }
        return lastFailure
            ?: "Não achei o projetor na rede. Confira luz azul e mesmo Wi-Fi."
    }

    /**
     * Atualiza o Launcher do projetor com o APK escolhido no
     * celular, só em modo dono (token do QR de dono guardado).
     * Upload com SHA-256 conferido dos dois lados e
     * update_jarvis; escopado recebe recusa declarada.
     */
    fun updateLauncher(apk: ByteArray): String {
        if (apk.isEmpty() || apk.size > OwnerLauncherUpdate.MAX_APK_BYTES) {
            return "Arquivo inválido para atualizar o projetor."
        }
        val pairing = remoteStore.pairing()
            ?: return "Controle ainda não pareado. Leia o QR Code " +
                "de dono na tela do projetor primeiro."
        if (!OwnerLauncherUpdate.isOwner(pairing.clientId)) {
            return "Este pareamento é de cliente escopado e não " +
                "instala. Para virar dono: no projetor, Home → " +
                "📷 Conectar celular, e leia o QR Code aqui no " +
                "Mobile (📷 Ler QR Code do projetor)."
        }
        val sha = OwnerLauncherUpdate.sha256Hex(apk)
        val upload = httpBinary(
            pairing.ip, pairing.port,
            OwnerLauncherUpdate.uploadPath(sha), pairing.token, apk
        ) ?: return "O APK não chegou ao projetor. Mesmo Wi-Fi? " +
            "Ele pode ter mudado de IP: teste o canal e tente de novo."
        val upRoot = runCatching { JSONObject(upload.second) }.getOrNull()
        if (upload.first !in 200..299 ||
            upRoot?.optBoolean("ok", false) != true
        ) {
            return OwnerLauncherUpdate.judge(upload.first, upload.second)
        }
        return when (val result = postCmd(
            pairing, OwnerLauncherUpdate.updatePayload(sha),
            readTimeoutMs = 30_000, owner = remoteStore
        )) {
            is CmdResult.Reply ->
                OwnerLauncherUpdate.judge(result.code, result.body)
            is CmdResult.TransportFailed ->
                "APK entregue, mas o comando de instalar não " +
                    "confirmou: ${result.reason}."
        }
    }

    private fun httpBinary(
        ip: String, port: Int, path: String, token: String,
        bytes: ByteArray
    ): Pair<Int, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$ip:$port$path").openConnection()
                as HttpURLConnection).apply {
                connectTimeout = 2_500
                readTimeout = 30_000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Jarvis-Token", token)
                setRequestProperty(
                    "Content-Type", "application/octet-stream"
                )
                setFixedLengthStreamingMode(bytes.size)
                outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream
                else conn.inputStream
            val body = stream?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() } ?: ""
            code to body
        } catch (_: Exception) {
            conn?.disconnect()
            null
        }
    }

    /**
     * Diagnóstico do Mobile para o projetor (companion_diagnostic,
     * migração do Remote): manual ou automático em falha de canal.
     * Escopo `remote` no Launcher — vai pela credencial do
     * controle, nunca pela do DOT. Corpo enxugado por contrato
     * (histórico ≤ 5.000 chars, cabe nos 8 KiB antigos), sem texto
     * de tela nem digitado. Devolve a mensagem falável.
     */
    fun sendDiagnostic(auto: Boolean, status: String): String {
        val pairing = remoteStore.pairing()
            ?: return "Diagnóstico não enviado: o controle ainda não " +
                "está pareado (o diagnóstico exige a credencial do " +
                "controle). Pareie pelo QR, pelo código da tela ou " +
                "pelo botão de recuperação."
        val payload = MobileDiagnostic.build(
            appVersion = appVersionName(),
            status = status,
            usage = MobileUsage.log.snapshot(System.currentTimeMillis()) +
                " " + MobileLatency.stats.summary(),
            history = MobileUsage.log.historyText(),
            auto = auto
        )
        return when (val result = postCmd(
            pairing, payload, readTimeoutMs = 8_000, owner = remoteStore
        )) {
            is CmdResult.Reply -> {
                val root = runCatching { JSONObject(result.body) }.getOrNull()
                if (result.code in 200..299 &&
                    root?.optBoolean("ok", false) == true
                ) {
                    "Diagnóstico recebido pelo projetor."
                } else {
                    val error = root?.optString("error").orEmpty()
                    "Diagnóstico recusado pelo projetor" +
                        if (error.isNotBlank()) ": $error." else "."
                }
            }
            is CmdResult.TransportFailed ->
                "Diagnóstico não chegou: ${result.reason}."
        }
    }

    private fun appVersionName(): String = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull().orEmpty().ifBlank { "desconhecida" }

    /**
     * Executa o comando de mídia no projetor. Falha de transporte no
     * endereço guardado redescobre pelo device_id e tenta uma vez no
     * endereço novo; timeout depois de enviar NÃO reexecuta (o
     * comando pode já ter rodado -- declarar, não duplicar).
     */
    fun voiceCommand(text: String): DotProjectorContract.Outcome {
        // Voz do controle funciona, DOT deu 403 (31/12/2026):
        // wake word usa o mesmo canal da pagina de controle
        // colada do Remote -- IP/token de dono guardados por ela
        // nas prefs "wifi" -- em vez do caminho paralelo escopado.
        val wifi = ctx.getSharedPreferences("wifi", Context.MODE_PRIVATE)
        val ownerIp = wifi.getString("ip", "").orEmpty().trim()
        val ownerToken = wifi.getString("token", "").orEmpty().trim()
        val payload0 = DotProjectorContract.voiceCommandPayload(
            text, store.playlistUrl()
        )
        if (ownerIp.isNotBlank() && ownerToken.isNotBlank()) {
            val owner = httpPost(
                ownerIp, DotProjectorContract.HTTP_PORT, "/cmd",
                ownerToken, payload0, readTimeoutMs = 12_000
            )
            if (owner != null && owner.first in 200..299) {
                return DotProjectorContract.judgeVoiceReply(
                    owner.first, owner.second
                )
            }
        }
        val pairing = store.pairing() ?: remoteStore.pairing()
            ?: return DotProjectorContract.Outcome.Failed(
                DotProjectorContract.NOT_PAIRED_REASON
            )
        val payload = DotProjectorContract.voiceCommandPayload(text, store.playlistUrl())
        val result = postCmd(pairing, payload, readTimeoutMs = 12_000)
        // DOT 403 (31/12/2026): credencial DOT antiga sem o escopo
        // exigido. A funcao remote deste mesmo celular ja foi
        // autorizada pelo dono e implica navigate/open/message;
        // reserva por ela, sem alargar escopo de ninguem. Power
        // continua fora: scope_denied:power nao cai aqui.
        if (result is CmdResult.Reply && result.code == 403 &&
            result.body.contains("scope_denied") &&
            !result.body.contains("scope_denied:power")
        ) {
            val remote = remoteStore.pairing()
            if (remote != null && remote.token != pairing.token) {
                val retry = postCmd(
                    remote, payload, readTimeoutMs = 12_000,
                    owner = remoteStore
                )
                if (retry is CmdResult.Reply) {
                    return DotProjectorContract.judgeVoiceReply(
                        retry.code, retry.body
                    )
                }
            }
        }
        return when (result) {
            is CmdResult.Reply ->
                DotProjectorContract.judgeVoiceReply(result.code, result.body)
            is CmdResult.TransportFailed ->
                DotProjectorContract.Outcome.Failed(result.reason)
        }
    }

    /**
     * Tecla do controle remoto interno (fatia 1, 30/12/2026):
     * mesmo canal LAN, mesmo pareamento por dispositivo e mesmo
     * protocolo `remote_key` do Remote/Launcher (escopo navigate,
     * já coberto). Comando direto, sem manter conexão e sem
     * Bluetooth no caminho: sucesso só com a pós-condição do
     * projetor julgada em [RemoteControlContract.judgeKeyReply].
     * Timeout depois de enviar NÃO reexecuta no mesmo endereço (a
     * tecla pode já ter andado); só tenta de novo se o projetor
     * mudou de IP e foi redescoberto pela identidade.
     */
    fun sendRemoteKey(key: RemoteKey): RemoteControlContract.Outcome {
        val pairing = remoteStore.pairing() ?: store.pairing()
            ?: return RemoteControlContract.Outcome.Failed(
                RemoteControlContract.NOT_PAIRED_REASON
            )
        val payload = RemoteControlContract.remoteKeyPayload(key)
        val startedMs = System.currentTimeMillis()
        val outcome = when (val result = postCmd(
            pairing, payload, readTimeoutMs = 3_000,
            owner = if (remoteStore.isPaired()) remoteStore else store
        )) {
            is CmdResult.Reply ->
                RemoteControlContract.judgeKeyReply(result.code, result.body, key)
            is CmdResult.TransportFailed ->
                RemoteControlContract.Outcome.Failed(result.reason)
        }
        if (outcome is RemoteControlContract.Outcome.Executed) {
            MobileLatency.record(
                LatencyStats.HTTP_KEY,
                System.currentTimeMillis() - startedMs
            )
        }
        return outcome
    }

    /**
     * Caminho rápido do botão (migração 31/12/2026, observação do
     * Comandante: o Remote antigo responde mais rápido): datagrama
     * UDP igual ao do Remote, IP cacheado, sem handshake e sem
     * esperar pós-condição. Só com a credencial do controle
     * (escopo remote, exigido pelo Launcher no UDP); sem ela
     * devolve false e quem chama usa o HTTP com pós-condição,
     * declarado. ACK = recebimento autenticado medido em ms,
     * nunca "executado". Sem ACK: redescobre pelo device_id e só
     * reenvia se o IP mudou (mesmo endereço nunca duplica a
     * tecla); persistindo, [onNoAck] declara o motivo.
     */
    fun sendFast(
        payloadJson: String,
        onAck: (Long, Boolean, String) -> Unit,
        onNoAck: (String) -> Unit
    ): Boolean {
        val pairing = remoteStore.pairing() ?: return false
        val action = runCatching { JSONObject(payloadJson) }
            .getOrNull()?.optString("action").orEmpty()
        if (!FastChannel.isUdpAction(action) ||
            FastChannel.isMoveAction(action)
        ) return false
        sendFastAttempt(pairing, payloadJson, onAck, onNoAck, rediscover = true)
        return true
    }

    private fun sendFastAttempt(
        pairing: DotProjectorStore.Pairing,
        payloadJson: String,
        onAck: (Long, Boolean, String) -> Unit,
        onNoAck: (String) -> Unit,
        rediscover: Boolean
    ) {
        val seq = MobileUdpChannel.send(
            pairing.ip, pairing.token, payloadJson
        ) { ms, ok, error ->
            if (ok) MobileLatency.record(LatencyStats.UDP_ACK, ms)
            onAck(ms, ok, error)
        }
        Thread {
            Thread.sleep(FastChannel.ACK_TIMEOUT_MS)
            if (!MobileUdpChannel.ackPending(seq)) return@Thread
            MobileUdpChannel.forgetAck(seq)
            if (rediscover) {
                val found = DotProjectorContract.choose(
                    discover(), pairing.deviceId
                )
                if (found != null &&
                    (found.ip != pairing.ip || found.port != pairing.port)
                ) {
                    remoteStore.updateAddress(found.ip, found.port)
                    sendFastAttempt(
                        pairing.copy(ip = found.ip, port = found.port),
                        payloadJson, onAck, onNoAck, rediscover = false
                    )
                    return@Thread
                }
            }
            onNoAck(
                "o projetor não confirmou o recebimento (sem ACK do " +
                    "canal rápido); ele pode estar desligado, em outra " +
                    "rede, ou o pareamento do controle foi revogado"
            )
        }.start()
    }

    /**
     * Movimento contínuo (touchpad/laser) pelo canal rápido,
     * latest-wins e sem esperar ACK, igual ao Remote. False sem
     * credencial do controle: quem chama cai para o HTTP.
     */
    fun sendFastMove(payloadJson: String): Boolean {
        val pairing = remoteStore.pairing() ?: return false
        val action = runCatching { JSONObject(payloadJson) }
            .getOrNull()?.optString("action").orEmpty()
        if (!FastChannel.isMoveAction(action)) return false
        MobileUdpChannel.send(pairing.ip, pairing.token, payloadJson)
        return true
    }

    fun playlistUrl(): String = store.playlistUrl()
    fun savePlaylistUrl(url: String) = store.savePlaylistUrl(url)

    /**
     * Ação LAN genérica do controle interno (laser, touchpad,
     * teclado, atalhos): mesmo canal, mesmo pareamento e escopos
     * já existentes (navigate/open). Sucesso só com ok=true do
     * projetor; motivo exato julgado em [RemoteControlContract].
     */
    fun sendAction(
        payload: String,
        readTimeoutMs: Int = 3_000
    ): RemoteControlContract.ActionOutcome {
        val pairing = remoteStore.pairing() ?: store.pairing()
            ?: return RemoteControlContract.ActionOutcome.Failed(
                RemoteControlContract.NOT_PAIRED_REASON
            )
        val startedMs = System.currentTimeMillis()
        val outcome = when (val result = postCmd(
            pairing, payload, readTimeoutMs,
            owner = if (remoteStore.isPaired()) remoteStore else store
        )) {
            is CmdResult.Reply ->
                RemoteControlContract.judgeActionReply(result.code, result.body)
            is CmdResult.TransportFailed ->
                RemoteControlContract.ActionOutcome.Failed(result.reason)
        }
        if (outcome is RemoteControlContract.ActionOutcome.Executed) {
            MobileLatency.record(
                LatencyStats.HTTP_ACTION,
                System.currentTimeMillis() - startedMs
            )
        }
        return outcome
    }

    /**
     * Power/Sleep: so pela credencial da funcao remote autorizada
     * com um toque (ou codigo Conectar celular). Sem ela, motivo
     * exato -- nunca cai para a credencial DOT, que nao tem power.
     */
    fun sendPowerAction(
        payload: String
    ): RemoteControlContract.ActionOutcome {
        val pairing = remoteStore.pairing()
            ?: return RemoteControlContract.ActionOutcome.Failed(
                DotProjectorContract.REMOTE_NOT_PAIRED_REASON
            )
        return when (val result = postCmd(
            pairing, payload, readTimeoutMs = 5_000, owner = remoteStore
        )) {
            is CmdResult.Reply ->
                RemoteControlContract.judgeActionReply(result.code, result.body)
            is CmdResult.TransportFailed ->
                RemoteControlContract.ActionOutcome.Failed(result.reason)
        }
    }

    /** Voz Power/Sleep confirmada: mesma credencial remote. */
    fun powerVoiceCommand(text: String): DotProjectorContract.Outcome {
        val pairing = remoteStore.pairing()
            ?: return DotProjectorContract.Outcome.Failed(
                DotProjectorContract.REMOTE_NOT_PAIRED_REASON
            )
        val payload = DotProjectorContract.voiceCommandPayload(text)
        return when (val result = postCmd(
            pairing, payload, readTimeoutMs = 12_000, owner = remoteStore
        )) {
            is CmdResult.Reply ->
                DotProjectorContract.judgeVoiceReply(result.code, result.body)
            is CmdResult.TransportFailed ->
                DotProjectorContract.Outcome.Failed(result.reason)
        }
    }

    /**
     * Catálogo de apps do projetor para os atalhos (GET /apps).
     * Mesma credencial do resto do controle (remote ou DOT) e
     * mesma redescoberta por device_id se o IP de DHCP mudou;
     * antes só lia a credencial DOT e atalhos vinham vazios com
     * só o controle pareado (30/12/2026).
     */
    fun fetchApps(): List<Pair<String, String>> {
        val owner = if (remoteStore.isPaired()) remoteStore else store
        val pairing = owner.pairing() ?: return emptyList()
        var reply = httpGet(pairing.ip, pairing.port, "/apps?lite=1", pairing.token)
        if (reply == null || reply.first !in 200..299) {
            val found = DotProjectorContract.choose(discover(), pairing.deviceId)
                ?: return emptyList()
            if (found.ip != pairing.ip || found.port != pairing.port) {
                owner.updateAddress(found.ip, found.port)
                reply = httpGet(found.ip, found.port, "/apps?lite=1", pairing.token)
            }
        }
        if (reply == null || reply.first !in 200..299) return emptyList()
        val root = runCatching { JSONObject(reply.second) }.getOrNull()
            ?: return emptyList()
        val apps = root.optJSONArray("apps") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until apps.length()) {
            val app = apps.optJSONObject(i) ?: continue
            val label = app.optString("label")
            val pkg = app.optString("package")
            if (label.isNotBlank() && pkg.isNotBlank()) out.add(label to pkg)
        }
        return out
    }

    private sealed interface CmdResult {
        data class Reply(val code: Int, val body: String) : CmdResult
        data class TransportFailed(val reason: String) : CmdResult
    }

    /**
     * POST /cmd com redescoberta por device_id quando o endereço
     * guardado não responde (IP de DHCP mudou). Nunca reexecuta no
     * mesmo endereço após falha de transporte.
     */
    private fun postCmd(
        pairing: DotProjectorStore.Pairing,
        payload: String,
        readTimeoutMs: Int,
        owner: DotProjectorStore = store
    ): CmdResult {
        val first = httpPost(
            pairing.ip, pairing.port, "/cmd", pairing.token, payload, readTimeoutMs
        )
        if (first != null) return CmdResult.Reply(first.first, first.second)
        val found = DotProjectorContract.choose(discover(), pairing.deviceId)
            ?: return CmdResult.TransportFailed(DotProjectorContract.NOT_FOUND_REASON)
        if (found.ip == pairing.ip && found.port == pairing.port) {
            return CmdResult.TransportFailed(
                "o projetor está na rede, mas não respondeu ao comando"
            )
        }
        owner.updateAddress(found.ip, found.port)
        val second = httpPost(
            found.ip, found.port, "/cmd", pairing.token, payload, readTimeoutMs
        ) ?: return CmdResult.TransportFailed(
            "o projetor mudou de endereço na rede e não respondeu ao comando"
        )
        return CmdResult.Reply(second.first, second.second)
    }

    /**
     * Prova de canal para a UI: status lite autenticado. Prova a
     * credencial que existir (DOT ou controle) e declara qual;
     * antes, só com o controle pareado, dizia "DOT não pareado"
     * mesmo com o canal vivo (30/12/2026).
     */
    /**
     * Pack de comandos direto do projetor na LAN (sem Render):
     * GET /command-pack com a credencial pareada que existir
     * (controle preferida, DOT de reserva), redescoberta por
     * device_id se o IP mudou. Null = fora da rede/sem pareamento.
     */
    fun fetchCommandPackBody(): String? {
        val owner = if (remoteStore.pairing() != null) remoteStore else store
        val pairing = owner.pairing() ?: return null
        val first = httpGet(pairing.ip, pairing.port, "/command-pack", pairing.token)
        if (first != null && first.first in 200..299) return first.second
        if (first != null) return null
        val found = DotProjectorContract.choose(discover(), pairing.deviceId)
            ?: return null
        owner.updateAddress(found.ip, found.port)
        val retry = httpGet(found.ip, found.port, "/command-pack", pairing.token)
        return if (retry != null && retry.first in 200..299) retry.second else null
    }

    fun testChannel(): String {
        // Controle primeiro (02/01/2027): e a credencial que o D-pad
        // e o Power/Sleep usam; DOT fica como segunda prova.
        val remotePairing = remoteStore.pairing()
        val owner = if (remotePairing != null) remoteStore else store
        val pairing = remotePairing ?: store.pairing()
            ?: return "Nenhum pareamento neste celular ainda: pareia " +
                "pelo celular (sem código) ou com o código da tela."
        val who = if (remotePairing != null) "controle" else "DOT"
        val reply = httpGet(pairing.ip, pairing.port, "/status?lite=1", pairing.token)
        if (reply != null) {
            DotProjectorContract.channelFailureReason(reply.first, who)?.let {
                return it
            }
            return "Canal com o projetor provado: ele respondeu à " +
                "credencial de $who."
        }
        val found = DotProjectorContract.choose(discover(), pairing.deviceId)
            ?: return "Projetor não encontrado nesta rede. Confira se ele " +
                "está ligado e no mesmo Wi-Fi do celular."
        owner.updateAddress(found.ip, found.port)
        val retry = httpGet(found.ip, found.port, "/status?lite=1", pairing.token)
        if (retry != null) {
            DotProjectorContract.channelFailureReason(retry.first, who)?.let {
                return "Achei o projetor em ${found.ip}, mas $it"
            }
            return "Canal com o projetor provado no endereço novo dele " +
                "(${found.ip})."
        }
        return "Achei o projetor em ${found.ip}, mas ele não respondeu ao " +
            "teste de canal."
    }

    /**
     * Resultado da autorizacao por dispositivo (Remote confirmou
     * com um toque). Token novo da funcao DOT, identidade do
     * celular; nenhum codigo foi digitado.
     */
    fun saveAuthorized(
        ip: String, port: Int, projectorDeviceId: String,
        pairedDeviceId: String, clientId: String, token: String,
        function: String = "dot"
    ): Boolean {
        if (ip.isBlank() || token.isBlank()) return false
        (if (function == "remote") remoteStore else store).save(
            DotProjectorStore.Pairing(
                ip = ip,
                port = if (port in 1024..65535) port else DotProjectorContract.HTTP_PORT,
                deviceId = projectorDeviceId,
                clientId = clientId,
                token = token,
                pairedDeviceId = pairedDeviceId
            )
        )
        return true
    }

    fun unpair() = store.clear()
    fun unpairRemote() = remoteStore.clear()

    private fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .firstOrNull { DotProjectorContract.isPrivateIpv4(it) && !it.startsWith("127.") }
    }.getOrNull()

    /** (código, corpo) ou null em falha de transporte. */
    private fun httpPost(
        ip: String, port: Int, path: String, token: String?, json: String,
        readTimeoutMs: Int = 12_000
    ): Pair<Int, String>? = http(ip, port, "POST", path, token, json, readTimeoutMs)

    private fun httpGet(
        ip: String, port: Int, path: String, token: String?
    ): Pair<Int, String>? = http(ip, port, "GET", path, token, null)

    private fun http(
        ip: String, port: Int, method: String, path: String,
        token: String?, json: String?, readTimeoutMs: Int = 12_000
    ): Pair<Int, String>? {
        if (ip.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$ip:$port$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500
                // Abrir mídia no projetor pode demorar (12 s); tecla
                // do controle tem teto curto (3 s). Teto falável,
                // não o "tenta mais tarde" de timeout curto.
                readTimeout = readTimeoutMs
                requestMethod = method
                if (!token.isNullOrBlank()) setRequestProperty("X-Jarvis-Token", token)
                if (json != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Connection", "keep-alive")
                    val bytes = json.toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            // Keep-alive (31/12/2026): corpo lido inteiro devolve a
            // conexao ao pool; disconnect() a cada tecla forcava
            // handshake TCP novo e era parte da lentidao vs Remote.
            code to body
        } catch (_: Exception) {
            conn?.disconnect()
            null
        }
    }
}
