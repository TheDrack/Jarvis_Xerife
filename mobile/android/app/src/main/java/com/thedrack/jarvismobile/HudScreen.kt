package com.thedrack.jarvismobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat

/**
 * Endereço do HUD servido pelo núcleo local.
 *
 * O núcleo Jarvis Desktop serve a mesma página do HUD (`/`) em HTTP simples na
 * porta 8777, na rede local ou no Tailscale. [normalize] aceita o endereço com
 * ou sem esquema, descarta caminho/consulta e devolve apenas origem + porta.
 */
object HudTarget {
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            trimmed.contains("://") -> return null
            else -> "http://$trimmed"
        }
        val url = try {
            java.net.URI(withScheme).toURL()
        } catch (error: Exception) {
            return null
        }
        val host = url.host ?: return null
        if (host.isBlank()) return null
        val protocol = url.protocol.lowercase()
        if (protocol != "http" && protocol != "https") return null
        val port = if (url.port > 0) ":${url.port}" else ""
        return "$protocol://$host$port"
    }

    /**
     * Mundo filtrado: a mesma página servida, com `?view=mobile` para o HUD
     * esconder a bagunça migrada do desktop (camadas militares, câmeras,
     * telemetria detalhada) e mostrar briefing, clima, eventos e fontes.
     */
    fun mobileUrl(origin: String): String = origin.trimEnd('/') + "/?view=mobile"

    /**
     * Compares WebView origins by scheme, host and effective port.
     *
     * WebView geolocation permissions are origin-scoped. A string-prefix
     * comparison can accept a different origin and must not be used here.
     */
    fun isSameOrigin(candidate: String?, expected: String?): Boolean {
        if (candidate.isNullOrBlank() || expected.isNullOrBlank()) return false

        val candidateUri = try {
            java.net.URI(candidate)
        } catch (error: Exception) {
            return false
        }
        val expectedUri = try {
            java.net.URI(expected)
        } catch (error: Exception) {
            return false
        }

        val candidateScheme = candidateUri.scheme?.lowercase() ?: return false
        val expectedScheme = expectedUri.scheme?.lowercase() ?: return false
        if (candidateScheme !in setOf("http", "https") || candidateScheme != expectedScheme) {
            return false
        }

        if (candidateUri.rawUserInfo != null || expectedUri.rawUserInfo != null) return false
        if (candidateUri.rawQuery != null || candidateUri.rawFragment != null) return false
        if (expectedUri.rawQuery != null || expectedUri.rawFragment != null) return false
        if (candidateUri.rawPath !in listOf("", "/") || expectedUri.rawPath !in listOf("", "/")) {
            return false
        }

        val candidateHost = candidateUri.host?.lowercase() ?: return false
        val expectedHost = expectedUri.host?.lowercase() ?: return false
        return candidateHost == expectedHost &&
            effectivePort(candidateUri) == effectivePort(expectedUri)
    }

    private fun effectivePort(uri: java.net.URI): Int {
        if (uri.port >= 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }
}

/**
 * Página HUD do Jarvis dentro do aplicativo.
 *
 * A página é a mesma servida ao app desktop (`app/static/jarvis-desktop.html`),
 * portanto briefing, globo, câmeras e Universal Intelligence aparecem sem uma
 * segunda implementação. Nada é injetado: o pareamento acontece no próprio HUD
 * com o código de seis dígitos exibido no Jarvis Desktop, e o token fica no
 * `sessionStorage` do WebView.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun JarvisHudScreen(
    initialUrl: String,
    onUrlChange: (String) -> Unit,
    onClose: () -> Unit
) {
    var draft by remember { mutableStateOf(initialUrl) }
    var target by remember { mutableStateOf(HudTarget.normalize(initialUrl)) }
    var error by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val context = LocalContext.current
    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    // O HUD pede a localização do aparelho para ancorar clima e manchetes regionais.
    LaunchedEffect(Unit) {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
        }
    }

    BackHandler {
        val view = webView
        if (view != null && view.canGoBack()) view.goBack() else onClose()
    }

    Column(modifier = Modifier.fillMaxSize().background(JarvisColors.Void)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(JarvisColors.Bg)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    draft,
                    { draft = it },
                    label = { Text("Mundo · núcleo") },
                    placeholder = { Text("http://IP:8777") },
                    singleLine = true,
                    shape = RoundedCornerShape(2.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = JarvisColors.Mint,
                        unfocusedBorderColor = JarvisColors.Line,
                        focusedContainerColor = JarvisColors.Panel,
                        unfocusedContainerColor = JarvisColors.Panel,
                        cursorColor = JarvisColors.Mint
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val normalized = HudTarget.normalize(draft)
                        if (normalized == null) {
                            error = "Endereço inválido. Use http://IP:8777."
                        } else {
                            error = null
                            target = normalized
                            onUrlChange(normalized)
                        }
                    },
                    modifier = Modifier.padding(start = 8.dp)
                ) { Text("Abrir") }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        error = "Procurando o núcleo nesta rede…"
                        discoverHudCore(
                            context,
                            onFound = { found ->
                                draft = found
                                target = HudTarget.normalize(found)
                                onUrlChange(found)
                                error = null
                            },
                            onNotFound = {
                                error = "Núcleo não descoberto nesta rede. " +
                                    "Informe o endereço manualmente ou abra o Jarvis Desktop."
                            }
                        )
                    }
                ) { Text("Descobrir na rede") }
                Spacer(Modifier.weight(1f))
                Button(onClick = onClose) { Text("Voltar") }
            }
        }
        error?.let {
            Text(
                it,
                color = JarvisColors.Amber,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
        val url = target
        if (url == null) {
            Text(
                "Informe o endereço do Jarvis Desktop nesta rede (LAN ou Tailscale), por exemplo http://192.168.0.15:8777, " +
                    "e pareie este telefone com o código de seis dígitos exibido no rodapé do HUD.",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        setBackgroundColor(Color.parseColor("#01060c"))
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.setGeolocationEnabled(true)
                        settings.mediaPlaybackRequiresUserGesture = true
                        webViewClient = WebViewClient()
                        // Só o próprio HUD recebe permissão de geolocalização.
                        webChromeClient = object : WebChromeClient() {
                            override fun onGeolocationPermissionsShowPrompt(
                                origin: String?,
                                callback: GeolocationPermissions.Callback?
                            ) {
                                val trusted = HudTarget.isSameOrigin(origin, url)
                                callback?.invoke(origin, trusted, false)
                            }
                        }
                        loadUrl(HudTarget.mobileUrl(url))
                        webView = this
                    }
                }
            )
        }
    }
}

/**
 * Descoberta automática do núcleo na LAN via mDNS/NSD: procura serviço
 * `_jarvis._tcp` e, na falta, `_http._tcp` na porta 8777 do HUD.
 * Sem resultado, declara e mantém o campo manual em Avançado — nunca
 * inventa endereço.
 */
fun discoverHudCore(
    context: android.content.Context,
    onFound: (String) -> Unit,
    onNotFound: () -> Unit
) {
    val nsd = context.getSystemService(android.net.nsd.NsdManager::class.java)
    if (nsd == null) {
        onNotFound()
        return
    }
    var done = false
    fun finish(found: String?) {
        if (done) return
        done = true
        if (found != null) onFound(found) else onNotFound()
    }
    val listener = object : android.net.nsd.NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) =
            finish(null)
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onServiceLost(serviceInfo: android.net.nsd.NsdServiceInfo?) {}
        override fun onServiceFound(serviceInfo: android.net.nsd.NsdServiceInfo?) {
            if (serviceInfo == null || done) return
            nsd.resolveService(
                serviceInfo,
                object : android.net.nsd.NsdManager.ResolveListener {
                    override fun onResolveFailed(
                        info: android.net.nsd.NsdServiceInfo?,
                        errorCode: Int
                    ) = Unit

                    override fun onServiceResolved(info: android.net.nsd.NsdServiceInfo?) {
                        val host = info?.host?.hostAddress ?: return
                        val port = info.port
                        if (port == 8777 || info.serviceType?.contains("jarvis") == true) {
                            finish("http://$host:$port")
                        }
                    }
                }
            )
        }
    }
    runCatching {
        nsd.discoverServices(
            "_jarvis._tcp",
            android.net.nsd.NsdManager.PROTOCOL_DNS_SD,
            listener
        )
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { nsd.stopServiceDiscovery(listener) }
            finish(null)
        }, 6000)
    }.onFailure { finish(null) }
}
