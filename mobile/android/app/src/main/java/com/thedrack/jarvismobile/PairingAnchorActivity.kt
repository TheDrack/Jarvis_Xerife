package com.thedrack.jarvismobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Âncora de pareamento do Jarvis Mobile (app oficial).
 *
 * Dois modos:
 * - Com extra [EXTRA_GRANT_JSON] (intent [ACTION_PAIRING_ANCHOR_REQUEST]
 *   lançada pela CLI do Termux): valida o grant, mostra diálogo de
 *   confirmação de um toque (perfil, capacidades, teto absoluto) e, ao
 *   confirmar, assina os bytes canônicos com a chave EC do Android Keystore
 *   ([PairingAnchorKey]) e grava a resposta via MediaStore em
 *   Download/jarvis-pairing-grant.json. Recusar grava
 *   {"error":"recusado","nonce":...} no mesmo arquivo, para a CLI detectar
 *   sem esperar timeout. Grant inválido não assina nem grava arquivo: só
 *   mostra o motivo. O segredo nunca chega aqui — o grant só traz o SHA-256
 *   dele, e a tela mostra no máximo um prefixo curto desse hash.
 * - Sem o extra: tela da âncora para enrollment — fingerprint SHA-256 e
 *   chave pública copiável, para pin no repositório. Abrir a tela gera a
 *   chave no Keystore se ela ainda não existir.
 *
 * A activity é exportada porque a CLI (outro app) precisa lançá-la. Qualquer
 * app local pode pedir uma assinatura; o gate é a confirmação explícita do
 * operador neste diálogo — confira perfil/capacidades antes de confirmar.
 * O shell/CLI não tem capacidade de emitir grant assinado sem este toque.
 */
class PairingAnchorActivity : ComponentActivity() {

    private var requestPresent by mutableStateOf(false)
    private var grantJson by mutableStateOf<String?>(null)
    private var resultMessage by mutableStateOf<String?>(null)
    private var busy by mutableStateOf(false)

    private val executor = Executors.newSingleThreadExecutor()
    private var pendingLegacyAction: (() -> String)? = null

    private val legacyStoragePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingLegacyAction
            pendingLegacyAction = null
            if (granted && action != null) {
                runGuarded(action)
            } else {
                resultMessage =
                    "Sem permissão de armazenamento (Android 8–9) não foi possível gravar " +
                        "a resposta em ${PairingGrantFileWriter.DISPLAY_PATH}. " +
                        "Nenhuma assinatura foi entregue."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyIntent(intent)
        setContent {
            JarvisTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    PairingAnchorScreen(
                        requestPresent = requestPresent,
                        grantJson = grantJson,
                        resultMessage = resultMessage,
                        busy = busy,
                        onConfirm = ::confirmPairing,
                        onRefuse = ::refusePairing,
                        onClose = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun applyIntent(intent: Intent?) {
        requestPresent = intent?.hasExtra(EXTRA_GRANT_JSON) == true
        grantJson = intent?.getStringExtra(EXTRA_GRANT_JSON)
        resultMessage = null
        busy = false
    }

    private fun confirmPairing(rawGrantJson: String) {
        runGuarded {
            // Revalida no instante da assinatura: um diálogo aberto além do
            // prazo de pareamento não assina grant vencido.
            val grant = PairingGrantContract.parseAndValidate(rawGrantJson, Instant.now())
            val signature = PairingAnchorKey.sign(grant.canonicalBytes())
            val publicKeyDer = PairingAnchorKey.publicKeyDer()
            val response = PairingGrantContract.signedResponseJson(
                grant = grant,
                signatureB64Url = PairingGrantContract.base64UrlNoPadding(signature),
                publicKeyB64Url = PairingGrantContract.base64UrlNoPadding(publicKeyDer)
            )
            PairingGrantFileWriter.write(this, response)
            "Grant assinado e gravado em ${PairingGrantFileWriter.DISPLAY_PATH}. " +
                "Volte ao Termux para concluir o pareamento."
        }
    }

    private fun refusePairing(grant: PairingGrant) {
        runGuarded {
            PairingGrantFileWriter.write(
                this,
                PairingGrantContract.refusalJson(grant.nonce)
            )
            "Pareamento recusado. A recusa foi registrada em " +
                "${PairingGrantFileWriter.DISPLAY_PATH} para a CLI detectar; " +
                "nada foi assinado."
        }
    }

    /** Executa [action] fora da UI thread, com trava contra toque duplo. */
    private fun runGuarded(action: () -> String) {
        if (busy) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingLegacyAction = action
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        busy = true
        executor.execute {
            try {
                val message = action()
                runOnUiThread {
                    busy = false
                    resultMessage = message
                    setResult(RESULT_OK)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    busy = false
                    resultMessage =
                        "Falha: ${error.message ?: error.javaClass.simpleName}. " +
                            "Nenhuma assinatura foi entregue."
                }
            }
        }
    }

    companion object {
        const val ACTION_PAIRING_ANCHOR_REQUEST =
            "com.thedrack.jarvismobile.PAIRING_ANCHOR_REQUEST"
        const val EXTRA_GRANT_JSON = "grant_json"
    }
}

@Composable
private fun PairingAnchorScreen(
    requestPresent: Boolean,
    grantJson: String?,
    resultMessage: String?,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onRefuse: (PairingGrant) -> Unit,
    onClose: () -> Unit
) {
    when {
        resultMessage != null -> MessageScreen(
            title = "Âncora de pareamento",
            message = resultMessage,
            onClose = onClose
        )
        !requestPresent -> AnchorEnrollmentScreen(onClose = onClose)
        grantJson == null -> MessageScreen(
            title = "Solicitação inválida",
            message = "A solicitação chegou sem o extra grant_json em texto. " +
                "Nada foi assinado e nenhum arquivo foi gravado.",
            onClose = onClose
        )
        else -> {
            // grantJson != null aqui (ramo anterior); orEmpty só para o tipo.
            val rawGrantJson = grantJson.orEmpty()
            val parsed = remember(rawGrantJson) {
                runCatching {
                    PairingGrantContract.parseAndValidate(rawGrantJson, Instant.now())
                }
            }
            val grant = parsed.getOrNull()
            if (grant == null) {
                val reason = parsed.exceptionOrNull()?.message ?: "grant malformado"
                MessageScreen(
                    title = "Solicitação recusada",
                    message = "Grant inválido: $reason. " +
                        "Nada foi assinado e nenhum arquivo foi gravado.",
                    onClose = onClose
                )
            } else {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "Âncora de pareamento",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text("Solicitação de pareamento recebida da CLI. Confira e confirme com um toque.")
                }
                PairingConfirmationDialog(
                    grant = grant,
                    busy = busy,
                    onConfirm = { onConfirm(rawGrantJson) },
                    onRefuse = { onRefuse(grant) }
                )
            }
        }
    }
}

@Composable
private fun PairingConfirmationDialog(
    grant: PairingGrant,
    busy: Boolean,
    onConfirm: () -> Unit,
    onRefuse: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { /* escolha explícita: Confirmar ou Recusar */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        ),
        containerColor = JarvisColors.Panel,
        titleContentColor = JarvisColors.Ink,
        textContentColor = JarvisColors.Ink,
        title = { Text("Confirmar pareamento?", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Perfil: ${grant.profile}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Capacidades:\n" + if (grant.capabilities.isEmpty()) {
                        "• (nenhuma)"
                    } else {
                        grant.capabilities.joinToString("\n") { "• $it" }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text("Pareamento até: ${formatInstant(grant.pairingExpiresAt)}", style = MaterialTheme.typography.bodySmall)
                Text("Teto absoluto: ${formatInstant(grant.absoluteExpiresAt)}", style = MaterialTheme.typography.bodySmall)
                Text(
                    "Hash do segredo: ${grant.secretHashPrefix()}… " +
                        "(o segredo em si não passa por este app)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                HudNotice(
                    "Confirme só se você acabou de gerar este código no Termux. " +
                        "Confirmar assina o grant com a chave da âncora neste aparelho."
                )
            }
        },
        confirmButton = {
            HudButton(
                label = if (busy) "Assinando…" else "Confirmar",
                onClick = onConfirm,
                enabled = !busy,
                primary = true
            )
        },
        dismissButton = {
            HudButton(
                label = "Recusar",
                onClick = onRefuse,
                enabled = !busy,
                tone = JarvisColors.Red
            )
        }
    )
}

@Composable
private fun AnchorEnrollmentScreen(onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val anchor = remember {
        runCatching {
            val publicKeyDer = PairingAnchorKey.publicKeyDer()
            PairingGrantContract.fingerprintSha256(publicKeyDer) to
                PairingGrantContract.base64UrlNoPadding(publicKeyDer)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HudLabel("Âncora de pareamento", tag = "LOCAL")
        HudPanel("Chave da âncora neste aparelho", tag = "KEYSTORE") {
            Text(
                "O Jarvis Mobile é o app oficial e a âncora de pareamento: a CLI do " +
                    "Termux gera o código, mas só este app assina o grant, com chave EC " +
                    "não exportável no Android Keystore, após a sua confirmação.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted
            )
            val loaded = anchor.getOrNull()
            if (loaded == null) {
                val reason = anchor.exceptionOrNull()?.message ?: "erro desconhecido"
                HudNotice(
                    "Não foi possível carregar a chave da âncora: $reason",
                    tone = JarvisColors.Red,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                val (fingerprint, publicKeyB64Url) = loaded
                Text(
                    "Fingerprint SHA-256 da chave pública",
                    style = MaterialTheme.typography.titleSmall,
                    color = JarvisColors.Ink,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(JarvisColors.Bg, RoundedCornerShape(2.dp))
                        .padding(10.dp)
                ) {
                    SelectionContainer {
                        Text(
                            fingerprint,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Ink
                        )
                    }
                }
                HudButton(
                    label = "Copiar fingerprint",
                    onClick = { clipboard.setText(AnnotatedString(fingerprint)) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                Text(
                    "Chave pública (SubjectPublicKeyInfo DER, base64url sem padding) " +
                        "para enrollment/pin no repositório",
                    style = MaterialTheme.typography.titleSmall,
                    color = JarvisColors.Ink,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(JarvisColors.Bg, RoundedCornerShape(2.dp))
                        .padding(10.dp)
                ) {
                    SelectionContainer {
                        Text(
                            publicKeyB64Url,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Ink
                        )
                    }
                }
                HudButton(
                    label = "Copiar chave pública",
                    onClick = { clipboard.setText(AnnotatedString(publicKeyB64Url)) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                Text(
                    "Confira o fingerprint ao registrar o pin. Se o app for " +
                        "reinstalado ou o aparelho trocado, uma nova chave é gerada e " +
                        "o enrollment precisa ser refeito.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.Muted,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
        HudButton(
            label = "Fechar",
            onClick = onClose,
            primary = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MessageScreen(title: String, message: String, onClose: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HudLabel(title, tag = "ÂNCORA")
        HudPanel(title, tag = "RESULTADO") {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = JarvisColors.Ink
            )
        }
        HudButton(
            label = "Fechar",
            onClick = onClose,
            primary = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun formatInstant(instant: Instant): String {
    val zone = ZoneId.systemDefault()
    val formatter = DateTimeFormatter
        .ofPattern("dd/MM/yyyy HH:mm", Locale("pt", "BR"))
        .withZone(zone)
    return "${formatter.format(instant)} (${zone.id})"
}
