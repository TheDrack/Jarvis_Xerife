package com.thedrack.jarvismobile

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.background
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.thedrack.jarvismobile.remote.DeviceAuthorizeActivity
import org.json.JSONObject
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var vault: TokenVault
    private var speech: TextToSpeech? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val speechReady = mutableStateOf(false)
    private val appUsageAccessGranted = mutableStateOf(false)
    private lateinit var voice: VoiceInput
    private lateinit var googleSignInLauncher: ActivityResultLauncher<Intent>
    private var pendingGoogleResult: ((String?) -> Unit)? = null
    private lateinit var vpnConsentLauncher: ActivityResultLauncher<Intent>
    private var pendingVpnConsentResult: ((String) -> Unit)? = null

    // Atualização interna de um toque (igual ao Remote): estado
    // declarado na aba Início, sem caçar link de release.
    private val mobileUpdateStatus = mutableStateOf("Verificando atualização…")
    private val mobileUpdateBusy = mutableStateOf(false)
    private val mobileUpdateButton = mutableStateOf("Atualizar Mobile")
    private var mobileUpdateOffer: MobileUpdateOffer? = null
    // Deep link de conexao (jarvisremote://connect ou
    // jarvismobile://connect) vindo da pagina de setup do QR:
    // guardado ate a tela consumir no mesmo fluxo do scanner.
    // O conteudo carrega credencial: nunca logar nem exibir.
    private val pendingConnectText = mutableStateOf<String?>(null)
    private var mobileInstallReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vault = TokenVault(this)
        voice = VoiceInput(this)
        appUsageAccessGranted.value = AppUsageStatsCollector.hasUsageAccess(this)
        googleSignInLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingGoogleResult
            pendingGoogleResult = null
            if (result.resultCode != RESULT_OK) {
                callback?.invoke("Login Google cancelado.")
            } else {
                try {
                    val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                    val idToken = task.getResult(ApiException::class.java).idToken
                    if (idToken.isNullOrBlank()) callback?.invoke("O Google não retornou ID token. Confira o OAuth Web Client ID.")
                    else exchangeGoogleToken(idToken, callback)
                } catch (error: Exception) {
                    callback?.invoke("Falha no login Google: " + (error.message ?: error.javaClass.simpleName))
                }
            }
        }
        vpnConsentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingVpnConsentResult
            pendingVpnConsentResult = null
            if (result.resultCode == RESULT_OK) {
                startJarvisVpnService()
                callback?.invoke("Autorização VPN concedida. Solicitação de inicialização enviada; verifique a notificação do Jarvis.")
            } else {
                callback?.invoke("Autorização da VPN cancelada. Nenhum túnel foi iniciado.")
            }
        }
        speech = TextToSpeech(this) { status ->
            speechReady.value = status == TextToSpeech.SUCCESS
            if (status == TextToSpeech.SUCCESS) speech?.language = Locale("pt", "BR")
        }
        setContent {
            JarvisTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = JarvisColors.Void) {
                    JarvisMobileScreen(
                        initialBaseUrl = getSharedPreferences("jarvis_session", MODE_PRIVATE)
                            .getString("api_base_url", BuildConfig.DEFAULT_API_BASE_URL) ?: BuildConfig.DEFAULT_API_BASE_URL,
                        isLoggedInInitially = vault.read() != null && vault.readRefreshToken() != null,
                        speechReady = speechReady.value,
                        presenceInitiallyActive = BridgeService.isRunning,
                        usageAccessInitiallyGranted = appUsageAccessGranted.value,
                        voice = voice,
                        onLogin = ::login,
                        onGoogleSignIn = ::startGoogleSignIn,
                        onLogout = ::logout,
                        onStartPresence = ::startPresence,
                        onStopPresence = ::stopPresence,
                        onStartVpn = ::requestJarvisVpn,
                        onStopVpn = ::stopJarvisVpn,
                        onLocationSharingChanged = ::setLocationSharing,
                        onSpeak = { speak("Jarvis Mobile ativo. Canal de voz local funcionando.") },
                        onSendChat = ::sendChat,
                        onFetchStatus = ::fetchStatus,
                        onSpeakReply = ::speak,
                        mobileUpdateStatus = mobileUpdateStatus.value,
                        mobileUpdateBusy = mobileUpdateBusy.value,
                        mobileUpdateButton = mobileUpdateButton.value,
                        mobileCurrentBuild = MobileUpdater.currentBuild(this),
                        mobileCurrentVersion = MobileUpdater.currentVersionName(this),
                        onMobileUpdate = ::onMobileUpdateClicked,
                        pendingConnectText = pendingConnectText.value,
                        onPendingConnectConsumed = {
                            pendingConnectText.value = null
                        }
                    )
                }
            }
        }
        handleVpnResumeIntent(intent)
        handleConnectIntent(intent)
        mobileInstallReceiver = MobileUpdater.registerInstallReceiver(this) {
                status, message, confirmIntent ->
            onMobileInstallResult(status, message, confirmIntent)
        }
        checkMobileUpdate(manual = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleVpnResumeIntent(intent)
        handleConnectIntent(intent)
    }

    /**
     * Rota provada pelo leitor de QR do Google (31/12/2026): o QR
     * abre o link interno de setup, cuja pagina redireciona para
     * jarvisremote://connect. Registrar esse esquema faz o Mobile
     * receber dono/cliente no lugar do Remote antigo. O texto vai
     * para o mesmo onScannedQr do scanner, que valida no projetor
     * antes de guardar no cofre e declara dono ou cliente.
     */
    private fun handleConnectIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "jarvisremote" &&
            data.scheme != "jarvismobile"
        ) return
        pendingConnectText.value = data.toString()
        // Nao repetir a credencial se a activity recriar.
        intent.data = null
    }

    /**
     * Um toque: se já há build novo conhecido, baixa/confere/instala;
     * senão verifica a release mais recente e declara o estado.
     */
    private fun onMobileUpdateClicked() {
        val offer = mobileUpdateOffer
        if (offer != null &&
            MobileUpdateLogic.isNewer(offer, MobileUpdater.currentBuild(this))
        ) {
            startMobileUpdate(offer)
        } else {
            checkMobileUpdate(manual = true)
        }
    }

    private fun checkMobileUpdate(manual: Boolean) {
        if (mobileUpdateBusy.value) return
        mobileUpdateBusy.value = true
        if (manual) mobileUpdateStatus.value = "Verificando atualização…"
        Thread {
            try {
                val offer = MobileUpdater.fetchLatestOffer()
                runOnUiThread {
                    mobileUpdateOffer = offer
                    val current = MobileUpdater.currentBuild(this)
                    mobileUpdateButton.value =
                        MobileUpdateLogic.buttonLabel(offer, current)
                    mobileUpdateStatus.value =
                        MobileUpdateLogic.statusLabel(offer, current)
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    mobileUpdateStatus.value =
                        "Não consegui verificar a atualização: " +
                            (t.message ?: t.javaClass.simpleName) +
                            ". Toque em Atualizar Mobile para tentar de novo."
                }
            } finally {
                runOnUiThread { mobileUpdateBusy.value = false }
            }
        }.start()
    }

    private fun startMobileUpdate(offer: MobileUpdateOffer) {
        if (mobileUpdateBusy.value) return
        if (!MobileUpdater.canInstall(this)) {
            mobileUpdateStatus.value =
                "Autorize instalar pelo Jarvis Mobile na tela do Android " +
                    "e toque em Atualizar Mobile de novo."
            if (!MobileUpdater.openInstallPermissionSettings(this)) {
                mobileUpdateStatus.value =
                    "Abra Configurações > Apps > Jarvis Mobile > " +
                        "Instalar apps desconhecidos, autorize e toque " +
                        "em Atualizar Mobile de novo."
            }
            return
        }
        mobileUpdateBusy.value = true
        mobileUpdateStatus.value = "Baixando build ${offer.build}… 0%"
        Thread {
            try {
                val apk = MobileUpdater.downloadApk(this, offer) { percent ->
                    runOnUiThread {
                        mobileUpdateStatus.value =
                            "Baixando build ${offer.build}… $percent%"
                    }
                }
                val sha = if (offer.sha256 != null) {
                    MobileUpdater.sha256Hex(apk)
                } else {
                    null
                }
                val mismatch = MobileUpdateLogic.verifyDownload(
                    offer, apk.length(), sha
                ) ?: MobileUpdater.verifyApkIdentity(this, apk, offer)
                if (mismatch != null) {
                    apk.delete()
                    runOnUiThread {
                        mobileUpdateStatus.value =
                            "Download não conferiu: $mismatch. " +
                                "Nada foi instalado; toque em Atualizar " +
                                "Mobile para tentar de novo."
                    }
                    return@Thread
                }
                runOnUiThread {
                    mobileUpdateStatus.value =
                        "Build ${offer.build} baixado e conferido " +
                            "(tamanho" +
                            (if (offer.sha256 != null) " e SHA-256" else "") +
                            "). Abrindo o instalador do Android…"
                }
                MobileUpdater.installApk(this, apk)
            } catch (t: Throwable) {
                runOnUiThread {
                    mobileUpdateStatus.value =
                        "Falha ao atualizar: " +
                            (t.message ?: t.javaClass.simpleName) +
                            ". Toque em Atualizar Mobile para tentar de novo."
                }
            } finally {
                runOnUiThread { mobileUpdateBusy.value = false }
            }
        }.start()
    }

    private fun onMobileInstallResult(
        status: Int,
        message: String?,
        confirmIntent: Intent?
    ) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(confirmIntent)
                } else {
                    mobileUpdateStatus.value =
                        "O instalador pediu confirmação, mas não trouxe a " +
                            "tela de confirmação. Toque em Atualizar " +
                            "Mobile para tentar de novo."
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                mobileUpdateStatus.value = "Mobile atualizado."
                Toast.makeText(this, "Mobile atualizado", Toast.LENGTH_LONG).show()
            }
            else -> {
                mobileUpdateStatus.value =
                    "Instalador recusou" +
                        (if (message.isNullOrBlank()) " (status $status)" else ": $message") +
                        ". Toque em Atualizar Mobile para tentar de novo."
            }
        }
    }

    private fun handleVpnResumeIntent(intent: Intent?) {
        if (intent?.action != ACTION_RESUME_JARVIS_VPN) return
        intent.action = null
        requestJarvisVpn { message ->
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!this::vault.isInitialized) return
        appUsageAccessGranted.value = AppUsageStatsCollector.hasUsageAccess(this)
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        if (prefs.getBoolean("location_sharing_enabled", false)) {
            if (hasLocationPermission() && hasBackgroundLocationPermission()) {
                setLocationSharing(true)
            } else {
                prefs.edit().putBoolean("location_sharing_enabled", false).apply()
                stopService(Intent(this, LocationTrackingService::class.java))
            }
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun requestJarvisVpn(result: (String) -> Unit) {
        if (!HevRuntimeCompatibility.isSupported(Build.VERSION.SDK_INT)) {
            result("A VPN própria exige Android 10 ou superior (API 29). A coleta agregada continua disponível nesta versão do Android.")
            return
        }
        if (JarvisVpnService.isRunning) {
            result("A VPN Jarvis já está ativa.")
            return
        }
        val preferences = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        val modePreference = VpnModePreference.fromWireValue(
            preferences.getString("vpn_mode_preference", VpnModePreference.AUTO.wireValue)
        )
        if (modePreference == VpnModePreference.TAILSCALE) {
            result("Modo TAILSCALE selecionado: a VPN Jarvis permanece bloqueada.")
            return
        }
        val externalVpnActive = VpnStateDetector.detect(
            this, jarvisVpnActive = JarvisVpnService.isRunning
        ).externalVpnActive
        if (externalVpnActive && modePreference == VpnModePreference.AUTO) {
            result("Uma VPN externa está ativa. AUTO preserva o provedor atual; selecione JARVIS para solicitar uma troca manual.")
            return
        }
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            pendingVpnConsentResult = result
            vpnConsentLauncher.launch(permissionIntent)
        } else {
            startJarvisVpnService()
            result("Solicitação de inicialização enviada. O serviço verificará a VPN ativa e o motor nativo.")
        }
    }

    private fun startJarvisVpnService() {
        getSharedPreferences("jarvis_session", MODE_PRIVATE).edit()
            .putBoolean("vpn_external_handoff_active", false)
            .putBoolean("vpn_resume_prompt_pending", false)
            .apply()
        val intent = Intent(this, JarvisVpnService::class.java).setAction(JarvisVpnService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ContextCompat.startForegroundService(this, intent)
        else startService(intent)
    }

    private fun stopJarvisVpn() {
        startService(Intent(this, JarvisVpnService::class.java).setAction(JarvisVpnService.ACTION_STOP))
    }

    private fun setLocationSharing(enabled: Boolean) {
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        val allowed = LocationSharingPolicy.isAuthorized(
            userOptIn = enabled,
            foregroundPermissionGranted = hasLocationPermission(),
            backgroundPermissionGranted = hasBackgroundLocationPermission(),
            authenticated = !vault.readRefreshToken().isNullOrBlank()
        )
        prefs.edit().putBoolean("location_sharing_enabled", allowed).apply()
        val serviceIntent = Intent(this, LocationTrackingService::class.java)
        if (!allowed) {
            stopService(serviceIntent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
    }

    private fun login(baseUrl: String, username: String, password: String, result: (String?) -> Unit) {
        executor.execute {
            var connection: HttpURLConnection? = null
            val outcome = try {
                val normalized = baseUrl.trim().trimEnd('/')
                require(normalized.startsWith("https://")) { "Use uma URL HTTPS." }
                connection = (URL(normalized + "/v1/mobile/session/login").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val body = JSONObject()
                    .put("username", username)
                    .put("password", password)
                    .put("device_id", getOrCreateDeviceId())
                    .toString()
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    when (code) {
                        401 -> "Credenciais inválidas. Confira o e-mail/usuário e a senha."
                        404 -> "A API publicada ainda não contém o login móvel (HTTP 404). O servidor precisa ser atualizado."
                        503 -> "O servidor está sem o armazenamento seguro de sessões configurado (HTTP 503)."
                        else -> "Login recusado pelo servidor (HTTP " + code + ")."
                    }
                } else {
                    val payload = JSONObject(response)
                    val token = payload.optString("access_token")
                    val refreshToken = payload.optString("refresh_token")
                    if (token.isBlank() || refreshToken.isBlank()) "Resposta de sessão móvel incompleta."
                    else {
                        vault.save(token, refreshToken)
                        EnvironmentObservationPublisher.publish(applicationContext, getOrCreateDeviceId(), BridgeService.isRunning)
                        getSharedPreferences("jarvis_session", MODE_PRIVATE).edit()
                            .putString("api_base_url", normalized).apply()
                        null
                    }
                }
            } catch (error: Exception) {
                "Falha de conexão/login: " + (error.message ?: error.javaClass.simpleName)
            } finally {
                connection?.disconnect()
            }
            runOnUiThread {
                result(outcome)
            }
        }
    }

    private fun startGoogleSignIn(result: (String?) -> Unit) {
        val clientId = BuildConfig.GOOGLE_WEB_CLIENT_ID
        if (clientId.isBlank()) {
            result("Login Google ainda não configurado: defina GOOGLE_WEB_CLIENT_ID no build Android.")
            return
        }
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestIdToken(clientId)
            .build()
        pendingGoogleResult = result
        googleSignInLauncher.launch(GoogleSignIn.getClient(this, options).signInIntent)
    }

    private fun exchangeGoogleToken(idToken: String, result: ((String?) -> Unit)?) {
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        val baseUrl = prefs.getString("api_base_url", BuildConfig.DEFAULT_API_BASE_URL)
            ?: BuildConfig.DEFAULT_API_BASE_URL
        executor.execute {
            var connection: HttpURLConnection? = null
            val outcome = try {
                val normalized = baseUrl.trim().trimEnd('/')
                require(normalized.startsWith("https://")) { "Use uma URL HTTPS." }
                connection = (URL(normalized + "/v1/mobile/session/google").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val body = JSONObject()
                    .put("id_token", idToken)
                    .put("device_id", getOrCreateDeviceId())
                    .toString()
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = try { JSONObject(response).optString("detail") } catch (_: Exception) { "" }
                    when (code) {
                        401 -> "Token Google inválido ou expirado."
                        403 -> detail.ifBlank { "Esta conta Google ainda não está vinculada a uma conta Jarvis existente." }
                        404 -> "A API publicada ainda não contém o login Google (HTTP 404)."
                        503 -> detail.ifBlank { "Login Google não configurado no servidor (HTTP 503)." }
                        else -> detail.ifBlank { "Login Google recusado pelo servidor (HTTP $code)." }
                    }
                } else {
                    val payload = JSONObject(response)
                    val token = payload.optString("access_token")
                    val refreshToken = payload.optString("refresh_token")
                    if (token.isBlank() || refreshToken.isBlank()) "Resposta de sessão móvel incompleta."
                    else {
                        vault.save(token, refreshToken)
                        prefs.edit().putString("api_base_url", normalized).apply()

                        null
                    }
                }
            } catch (error: Exception) {
                "Falha de conexão/login Google: " + (error.message ?: error.javaClass.simpleName)
            } finally {
                connection?.disconnect()
            }
            runOnUiThread {
                result?.invoke(outcome)
            }
        }
    }

    private fun getOrCreateDeviceId(): String {
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        return prefs.getString("bridge_device_id", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("bridge_device_id", it).apply()
        }
    }

    private fun logout() {
        val refreshToken = vault.readRefreshToken()
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        val deviceId = prefs.getString("bridge_device_id", null)
        val baseUrl = prefs.getString("api_base_url", BuildConfig.DEFAULT_API_BASE_URL)
            ?: BuildConfig.DEFAULT_API_BASE_URL
        stopPresence()
        prefs.edit().putBoolean("app_usage_sharing_enabled", false).apply()
        executor.execute {
            try {
                if (!refreshToken.isNullOrBlank()) MobilePushClient.revokeDeviceNow(applicationContext)
                // Push revocation may refresh/rotate the session; revoke with the latest token.
                val currentRefreshToken = vault.readRefreshToken() ?: refreshToken
                if (!currentRefreshToken.isNullOrBlank() && !deviceId.isNullOrBlank() && baseUrl.startsWith("https://")) {
                    val connection = (URL(baseUrl.trimEnd('/') + "/v1/mobile/session/revoke")
                        .openConnection() as HttpURLConnection)
                    try {
                        connection.requestMethod = "POST"
                        connection.connectTimeout = 5000
                        connection.readTimeout = 5000
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        val body = JSONObject()
                            .put("refresh_token", currentRefreshToken)
                            .put("device_id", deviceId)
                            .toString()
                        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        connection.responseCode
                    } finally {
                        connection.disconnect()
                    }
                }
            } catch (_: Exception) {
                // Local logout must still complete when the phone is offline.
            } finally {
                vault.clear()
            }
        }
    }

    private fun startPresence() {
        val accessToken = vault.read() ?: return
        val prefs = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        prefs.edit().putBoolean("presence_enabled", true).apply()
        val baseUrl = prefs.getString("api_base_url", BuildConfig.DEFAULT_API_BASE_URL)
            ?: BuildConfig.DEFAULT_API_BASE_URL
        val intent = Intent(this, BridgeService::class.java)
            .putExtra(BridgeService.EXTRA_BASE_URL, baseUrl)
            .putExtra(BridgeService.EXTRA_TOKEN, accessToken)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }

    private fun stopPresence() {
        getSharedPreferences("jarvis_session", MODE_PRIVATE).edit()
            .putBoolean("presence_enabled", false).apply()
        stopService(Intent(this, BridgeService::class.java))
    }

    private fun speak(text: String) {
        speech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-mobile-local-tts")
    }

    /** Envia texto ao núcleo em segundo plano e devolve a resposta na thread de UI. */
    private fun sendChat(text: String, onReply: (ChatReply) -> Unit) {
        executor.execute {
            val reply = try {
                JarvisApi.sendMessage(applicationContext, text)
            } catch (error: IllegalArgumentException) {
                ChatReply(false, "", error.message)
            }
            runOnUiThread { onReply(reply) }
        }
    }

    private fun fetchStatus(onStatus: (JarvisStatus?) -> Unit) {
        executor.execute {
            val status = JarvisApi.fetchStatus(applicationContext)
            runOnUiThread { onStatus(status) }
        }
    }

    override fun onDestroy() {
        MobileUpdater.unregisterInstallReceiver(this, mobileInstallReceiver)
        mobileInstallReceiver = null
        speech?.stop()
        speech?.shutdown()
        voice.release()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_RESUME_JARVIS_VPN = "com.thedrack.jarvismobile.vpn.RESUME_AFTER_EXTERNAL"
    }
}

@Composable
private fun JarvisMobileScreen(
    initialBaseUrl: String,
    isLoggedInInitially: Boolean,
    speechReady: Boolean,
    presenceInitiallyActive: Boolean,
    usageAccessInitiallyGranted: Boolean,
    voice: VoiceInput,
    onLogin: (String, String, String, (String?) -> Unit) -> Unit,
    onGoogleSignIn: ((String?) -> Unit) -> Unit,
    onLogout: () -> Unit,
    onStartPresence: () -> Unit,
    onStopPresence: () -> Unit,
    onStartVpn: ((String) -> Unit) -> Unit,
    onStopVpn: () -> Unit,
    onLocationSharingChanged: (Boolean) -> Unit,
    onSpeak: () -> Unit,
    onSendChat: (String, (ChatReply) -> Unit) -> Unit,
    onFetchStatus: ((JarvisStatus?) -> Unit) -> Unit,
    onSpeakReply: (String) -> Unit,
    mobileUpdateStatus: String,
    mobileUpdateBusy: Boolean,
    mobileUpdateButton: String,
    mobileCurrentBuild: Int,
    mobileCurrentVersion: String,
    onMobileUpdate: () -> Unit,
    pendingConnectText: String? = null,
    onPendingConnectConsumed: () -> Unit = {}
) {
    var baseUrl by remember { mutableStateOf(initialBaseUrl) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var loggedIn by remember { mutableStateOf(isLoggedInInitially) }
    var presenceActive by remember { mutableStateOf(presenceInitiallyActive) }
    var appUsageAccessGranted by remember { mutableStateOf(usageAccessInitiallyGranted) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Entre e ative a presença para receber eventos do Jarvis.") }
    var page by remember { mutableStateOf(JarvisPages.HOME) }
    var messages by remember { mutableStateOf(listOf<ChatMessage>()) }
    var nextId by remember { mutableStateOf(1L) }
    var draft by remember { mutableStateOf("") }
    var chatBusy by remember { mutableStateOf(false) }
    var listening by remember { mutableStateOf(false) }
    var chatNotice by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<JarvisStatus?>(null) }
    val context = LocalContext.current
    var hudUrl by remember {
        mutableStateOf(
            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                .getString("hud_url", "") ?: ""
        )
    }
    var locationSharingEnabled by remember {
        mutableStateOf(context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).getBoolean("location_sharing_enabled", false))
    }
    var appUsageSharingEnabled by remember {
        mutableStateOf(context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).getBoolean("app_usage_sharing_enabled", false))
    }
    var vpnFlowSharingEnabled by remember {
        mutableStateOf(context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).getBoolean("vpn_flow_sharing_enabled", false))
    }
    var vpnPayloadMetadataEnabled by remember {
        val preferences = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        mutableStateOf(
            preferences.getBoolean("vpn_flow_sharing_enabled", false) &&
                preferences.getBoolean("vpn_payload_metadata_enabled", false)
        )
    }
    var appUsagePackageFilter by remember {
        mutableStateOf(context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
            .getString("app_usage_package_filter", "") ?: "")
    }
    var vpnModePreference by remember {
        mutableStateOf(VpnModePreference.fromWireValue(
            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                .getString("vpn_mode_preference", VpnModePreference.AUTO.wireValue)
        ))
    }
    var gamerOn by remember { mutableStateOf(GamerModeController.isOn(context)) }
    var gamerMessage by remember { mutableStateOf<String?>(null) }
    val dotStore = remember { DotVoiceStore(context) }
    var dotConsent by remember { mutableStateOf(dotStore.state().consentGiven) }
    var dotListening by remember { mutableStateOf(DotService.isListening(context)) }
    var dotPairCode by rememberSaveable { mutableStateOf("") }
    var dotPairStatus by remember {
        mutableStateOf(
            if (DotProjectorStore(context).isPaired()) {
                "DOT pareado com o projetor: comando de mídia executa nele."
            } else {
                "DOT ainda não pareado: mídia por voz não executa no projetor."
            }
        )
    }
    // Pareamento por dispositivo: o controle do proprio Jarvis
    // Mobile ja pareado neste celular autoriza o DOT e Power/Sleep
    // com um toque; sem codigo de 6 digitos.
    val dotAuthorizeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val saved = result.resultCode == android.app.Activity.RESULT_OK &&
            data != null && DotProjectorClient(context).saveAuthorized(
                ip = data.getStringExtra("ip") ?: "",
                port = data.getIntExtra("port", DotProjectorContract.HTTP_PORT),
                projectorDeviceId = data.getStringExtra("projector_device_id") ?: "",
                pairedDeviceId = data.getStringExtra("paired_device_id") ?: "",
                clientId = data.getStringExtra("client_id") ?: "",
                token = data.getStringExtra("token") ?: "",
                function = data.getStringExtra("function") ?: "dot"
            )
        dotPairStatus = if (saved &&
            data?.getStringExtra("function") == "remote"
        ) {
            "Power/Sleep autorizados com um toque. Prova: botão Sleep " +
                "na página do controle (blank reversível)."
        } else if (saved) {
            "DOT pareado pelo celular, sem código. Prova: Hey Jarvis, coloca desenho."
        } else {
            "Pareamento pelo celular não concluído. O código da tela do projetor continua como alternativa."
        }
    }
    val dotMicLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            DotService.start(context)
            dotListening = true
        } else {
            dotListening = false
            message = "Sem permissão de microfone o DOT não escuta a wake word."
        }
    }
    var showAccessibility by remember { mutableStateOf(false) }
    // Migracao Remote->Mobile (31/12/2026): scanner QR, recuperacao
    // sem controle e diagnostico, na tela de pareamento.
    var showQrScanner by remember { mutableStateOf(false) }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrScanner = true
        } else {
            dotPairStatus = "Sem permissão de câmera não dá para ler " +
                "o QR Code aqui dentro. O código digitado e o botão " +
                "\"Sem controle?\" continuam funcionando."
        }
    }
    fun onScannedQr(text: String) {
        val target = QrConnect.parse(text)
        if (target == null) {
            dotPairStatus = "Esse QR Code não é do projetor Jarvis. " +
                "Aponte para o código grande na tela do projetor " +
                "(Home → 📷 Conectar celular)."
            return // scanner continua aberto para outra leitura
        }
        showQrScanner = false
        dotPairStatus = "QR Code lido ✓ Conectando…"
        Thread {
            val result = DotProjectorClient(context).connectFromQr(target)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dotPairStatus = when (result) {
                    is DotProjectorClient.PairResult.Paired -> {
                        val control = if (target.mode == QrConnect.Mode.CLIENT) {
                            "Controle pareado pelo QR Code (modo " +
                                "cliente, credencial escopada)."
                        } else {
                            "Controle conectado pelo QR Code (modo " +
                                "dono)."
                        }
                        if (result.dotPaired) {
                            control + " DOT autorizado no mesmo toque. " +
                                "Prova: D-pad no controle e Hey Jarvis, coloca desenho."
                        } else {
                            control + " O DOT não foi autorizado agora: " +
                                "toque em Parear DOT pelo celular. " +
                                "Prova: D-pad na página do controle."
                        }
                    }
                    is DotProjectorClient.PairResult.Failed -> result.reason
                }
            }
        }.start()
    }
    val launcherApkPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            dotPairStatus = "Nenhum APK escolhido; nada foi enviado."
        } else {
            dotPairStatus = "Enviando o APK do Launcher ao projetor…"
            Thread {
                val bytes = runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.use { it.readBytes() }
                }.getOrNull()
                val message = if (bytes == null) {
                    "Não consegui ler esse arquivo no celular."
                } else {
                    DotProjectorClient(context).updateLauncher(bytes)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    dotPairStatus = message
                }
            }.start()
        }
    }
    // Deep link da pagina de setup: mesmo fluxo seguro do scanner.
    LaunchedEffect(pendingConnectText) {
        val text = pendingConnectText ?: return@LaunchedEffect
        onPendingConnectConsumed()
        page = JarvisPages.DOT
        onScannedQr(text)
    }
    // Coletor de QR por foto (31/12/2026): QR projetado inclinado
    // nao leu ao vivo. Foto tirada ou da galeria passa por
    // correcao automatica de angulo/contraste no aparelho, sem
    // upload; temporario apagado apos a leitura. O texto lido
    // segue o mesmo onScannedQr seguro do scanner ao vivo.
    fun decodeQrPhoto(uri: Uri, tempFile: File?) {
        dotPairStatus = "Corrigindo ângulo e contraste da foto…"
        Thread {
            val result = try {
                val bitmap = context.contentResolver.openInputStream(uri)
                    ?.use { BitmapFactory.decodeStream(it) }
                if (bitmap == null) {
                    QrPhotoDecoder.Result.Failed(
                        "Não consegui abrir essa foto. Tire outra " +
                            "foto do código grande na tela do projetor."
                    )
                } else {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(
                        pixels, 0, bitmap.width, 0, 0,
                        bitmap.width, bitmap.height
                    )
                    QrPhotoDecoder.decode(pixels, bitmap.width, bitmap.height)
                }
            } catch (_: Throwable) {
                QrPhotoDecoder.Result.Failed(
                    "Não consegui abrir essa foto. Tire outra " +
                        "foto do código grande na tela do projetor."
                )
            } finally {
                tempFile?.delete()
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                when (result) {
                    is QrPhotoDecoder.Result.Found -> onScannedQr(result.text)
                    is QrPhotoDecoder.Result.Failed ->
                        dotPairStatus = result.reason
                }
            }
        }.start()
    }
    val qrPhotoGallery = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            dotPairStatus = "Nenhuma foto escolhida; nada foi lido."
        } else {
            decodeQrPhoto(uri, null)
        }
    }
    var qrPhotoTemp by remember { mutableStateOf<File?>(null) }
    val qrPhotoCamera = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        val temp = qrPhotoTemp
        qrPhotoTemp = null
        if (saved && temp != null) {
            decodeQrPhoto(Uri.fromFile(temp), temp)
        } else {
            temp?.delete()
            dotPairStatus = "Foto não tirada; nada foi lido. " +
                "O código digitado continua funcionando."
        }
    }
    fun takeQrPhoto() {
        try {
            val dir = File(context.cacheDir, "qr-photo")
            dir.mkdirs()
            val temp = File(dir, "qr-${System.currentTimeMillis()}.jpg")
            qrPhotoTemp = temp
            val uri = FileProvider.getUriForFile(
                context, "com.thedrack.jarvismobile.qrphoto", temp
            )
            qrPhotoCamera.launch(uri)
        } catch (_: Throwable) {
            dotPairStatus = "A câmera não abriu para a foto. " +
                "Use a foto da galeria ou o código digitado."
        }
    }
    fun requestRecoveryPairing() {
        dotPairStatus = "Procurando o projetor na rede…"
        Thread {
            val message = DotProjectorClient(context).requestRecoveryPairing()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dotPairStatus = message
            }
        }.start()
    }
    fun sendDiagnosticManual() {
        dotPairStatus = "Enviando diagnóstico ao projetor…"
        Thread {
            val message = DotProjectorClient(context).sendDiagnostic(
                auto = false, status = dotPairStatus
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dotPairStatus = message
            }
        }.start()
    }

    fun newId(): Long {
        val id = nextId
        nextId = id + 1
        return id
    }

    LaunchedEffect(loggedIn) {
        if (loggedIn) onFetchStatus { status = it }
    }
    LaunchedEffect(usageAccessInitiallyGranted) {
        appUsageAccessGranted = usageAccessInitiallyGranted
    }
    val usageAccessSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        appUsageAccessGranted = AppUsageStatsCollector.hasUsageAccess(context)
        message = if (appUsageAccessGranted) {
            "Usage Access concedido. A coleta agregada por aplicativo está habilitada."
        } else {
            "Usage Access não concedido. O consentimento fica salvo, mas nenhum tráfego será coletado."
        }
    }

    val startListening: () -> Unit = {
        listening = true
        chatNotice = null
        voice.listen(
            onPartialText = { draft = it },
            onFinalText = { draft = it; listening = false },
            onFailure = { listening = false; chatNotice = it }
        )
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startListening() else chatNotice = "Sem permissão de microfone; use o teclado."
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onStartPresence()
            presenceActive = true
            message = "Presença ativada; o Jarvis pode enviar avisos e voz em segundo plano."
        } else {
            presenceActive = false
            message = "A permissão de notificações é necessária para a presença em segundo plano."
        }
    }

    val backgroundLocationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val prefs = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        if (granted && (
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            )
        ) {
            locationSharingEnabled = true
            prefs.edit().putBoolean("location_sharing_enabled", true).apply()
            onLocationSharingChanged(true)
            message = "Compartilhamento contínuo ativado. A notificação do Android indica quando a localização está ativa."
        } else {
            locationSharingEnabled = false
            prefs.edit().putBoolean("location_sharing_enabled", false).apply()
            onLocationSharingChanged(false)
            message = "Para continuar em segundo plano, permita localização 'o tempo todo' nas configurações do Android."
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (!granted) {
            locationSharingEnabled = false
            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).edit().putBoolean("location_sharing_enabled", false).apply()
            onLocationSharingChanged(false)
            message = "Permissão de localização negada; nenhum dado será enviado."
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            message = "Para localização em segundo plano, conceda agora a permissão 'o tempo todo' do Android."
            backgroundLocationPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            locationSharingEnabled = true
            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).edit().putBoolean("location_sharing_enabled", true).apply()
            onLocationSharingChanged(true)
            message = "Compartilhamento contínuo ativado. A notificação do Android indica quando a localização está ativa."
        }
    }

    fun onMicPressed() {
        if (listening) {
            voice.stop()
            listening = false
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * Parear com o código digitado: mesmo caminho do botão e da
     * tecla Done do teclado numérico. Só dispara com 6 dígitos;
     * sucesso limpa o campo, falha declara o motivo exato.
     */
    fun pairWithCode(function: String) {
        if (!DotProjectorContract.isCompletePairingCode(dotPairCode)) {
            dotPairStatus =
                "Digita os 6 dígitos do código da tela do projetor."
            return
        }
        val code = dotPairCode
        dotPairStatus = "Procurando o projetor na rede…"
        Thread {
            val result = DotProjectorClient(context).pair(code, function = function)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dotPairStatus = when (result) {
                    is DotProjectorClient.PairResult.Paired -> {
                        dotPairCode = ""
                        if (function == "remote") {
                            "Controle + Power/Sleep pareados com o código da tela Conectar celular."
                        } else {
                            "DOT pareado com o projetor. Prova: Hey Jarvis, coloca desenho."
                        }
                    }
                    is DotProjectorClient.PairResult.Failed -> result.reason
                }
            }
        }.start()
    }

    fun sendDraft() {
        val text = draft.trim()
        if (text.isEmpty() || chatBusy) return
        messages = messages + ChatMessage(newId(), fromUser = true, text = text)
        draft = ""
        chatBusy = true
        chatNotice = null
        onSendChat(text) { reply ->
            chatBusy = false
            if (reply.success) {
                messages = messages + ChatMessage(newId(), fromUser = false, text = reply.text)
                onSpeakReply(reply.text)
            } else {
                messages = messages + ChatMessage(
                    newId(),
                    fromUser = false,
                    text = reply.error ?: "Falha ao falar com o Jarvis.",
                    isError = true
                )
            }
        }
    }

    val statusLine = when {
        status != null -> {
            val s = status!!
            "Jarvis ${s.appName} ${s.version} · " + if (s.isActive) "ativo" else "inativo"
        }
        loggedIn -> "Consultando o Jarvis…"
        else -> "Entre para conversar."
    }

    Column(modifier = Modifier.fillMaxSize().imePadding().background(JarvisColors.Void)) {
        if (page != JarvisPages.CONTROLE) {
            val systemActive = loggedIn && status?.isActive == true
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(JarvisColors.Bg, JarvisColors.Void)
                        )
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                JarvisOrb(active = systemActive, diameter = 46.dp)
                Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(
                        "J.A.R.V.I.S.",
                        style = MaterialTheme.typography.titleLarge,
                        color = JarvisColors.Ink
                    )
                    Text(
                        statusLine.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (systemActive) JarvisColors.Mint else JarvisColors.Muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                HudPill(
                    label = when {
                        !loggedIn -> "Entrar"
                        presenceActive -> "Presença"
                        else -> "Sem presença"
                    },
                    color = when {
                        !loggedIn -> JarvisColors.Amber
                        presenceActive -> JarvisColors.Mint
                        else -> JarvisColors.Muted
                    }
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                JarvisColors.Mint.copy(alpha = 0.5f),
                                JarvisColors.Line.copy(alpha = 0f)
                            )
                        )
                    )
            )
        }
        // Launcher de tela inicial (padrão multiplataforma, 30/12/2026):
        // ferramentas à mostra na Home; barra de baixo só com
        // botões de configuração por área (docs/REMOTE_NO_MOBILE.md).
        if (page == JarvisPages.HOME) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Espelho da atualização automática do projetor
                // (31/12/2026): só aparece com credencial de dono
                // neste celular; cliente escopado não vê nem manda.
                val projectorClient = remember {
                    DotProjectorClient(context)
                }
                if (projectorClient.hasOwnerCredential()) {
                    var projectorUpdateStatus by remember {
                        mutableStateOf(
                            "Manda o projetor verificar, baixar, " +
                                "conferir e instalar sozinho."
                        )
                    }
                    var projectorUpdateBusy by remember {
                        mutableStateOf(false)
                    }
                    fun projectorUpdate(action: String) {
                        if (projectorUpdateBusy) return
                        projectorUpdateBusy = true
                        projectorUpdateStatus =
                            "Falando com o projetor…"
                        Thread {
                            val reply =
                                projectorClient.projectorUpdate(action)
                            android.os.Handler(
                                android.os.Looper.getMainLooper()
                            ).post {
                                projectorUpdateStatus = reply
                                projectorUpdateBusy = false
                            }
                        }.start()
                    }
                    HudPanel(
                        "Atualização do projetor", tag = "UPDATE"
                    ) {
                        Text(
                            projectorUpdateStatus,
                            style = MaterialTheme.typography.bodySmall
                        )
                        HudButton(
                            label = ProjectorUpdateLogic.buttonLabel(
                                false, null
                            ),
                            onClick = {
                                projectorUpdate(
                                    ProjectorUpdateLogic.ACTION_INSTALL
                                )
                            },
                            enabled = !projectorUpdateBusy,
                            primary = true,
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 10.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HudButton(
                                label = "Verificar",
                                onClick = {
                                    projectorUpdate(
                                        ProjectorUpdateLogic.ACTION_CHECK
                                    )
                                },
                                enabled = !projectorUpdateBusy,
                                modifier = Modifier.weight(1f)
                            )
                            HudButton(
                                label = "Launcher anterior",
                                onClick = {
                                    projectorUpdate(
                                        ProjectorUpdateLogic.ACTION_ROLLBACK
                                    )
                                },
                                enabled = !projectorUpdateBusy,
                                tone = JarvisColors.Amber,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
                HomeLauncherGrid(
                    onOpenPage = { page = it }
                )
                HudPanel(
                    "Atualização do Mobile",
                    tag = "UPDATE",
                    trailing = {
                        HudPill(
                            label = "build $mobileCurrentBuild",
                            color = JarvisColors.Muted
                        )
                    }
                ) {
                    Text(
                        "Versão instalada: $mobileCurrentVersion.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                    Text(
                        mobileUpdateStatus,
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                    HudButton(
                        label = mobileUpdateButton,
                        onClick = onMobileUpdate,
                        enabled = !mobileUpdateBusy,
                        primary = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                }
                Spacer(modifier = Modifier.padding(bottom = 16.dp))
            }
        } else if (page == JarvisPages.CFG_VOZ ||
            page == JarvisPages.DOT
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HudLabel("Configuração · voz e registro", tag = "CONFIG")
                HudPanel("DOT · falar sem abrir tela", tag = "VOZ") {
                    Text(
                        when {
                            !dotStore.state().wakeEngineReady ->
                                "Modelos de wake word ausentes neste APK; escuta não é fingida."
                            dotListening ->
                                "Ouvindo \"Hey Jarvis\" no aparelho: nenhum áudio sai " +
                                    "do celular antes da wake word."
                            else ->
                                "Motor local pronto. Ligue para falar sem abrir tela."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Escuta da wake word")
                            Text(
                                "Serviço com notificação visível; tile Jarvis DOT " +
                                    "pausa e retoma com um toque.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = dotListening,
                            onCheckedChange = { on ->
                                if (on) {
                                    if (ContextCompat.checkSelfPermission(
                                            context, Manifest.permission.RECORD_AUDIO
                                        ) == PackageManager.PERMISSION_GRANTED
                                    ) {
                                        DotService.start(context)
                                        dotListening = true
                                    } else {
                                        dotMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                } else {
                                    DotService.stop(context)
                                    dotListening = false
                                }
                            }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Registro de comandos acessível ao Muse")
                            Text(
                                "Só texto redigido, com consentimento. Revogar apaga a fila. " +
                                    "Entradas locais: ${dotStore.state().logEntries}.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = dotConsent,
                            onCheckedChange = { given ->
                                dotConsent = given
                                dotStore.setConsent(given)
                            }
                        )
                    }
                    val assistant = AssistantStore(context)
                    var followUpOn by remember { mutableStateOf(assistant.followUpEnabled()) }
                    var childModeOn by remember { mutableStateOf(assistant.childMode()) }
                    var assistantTick by remember { mutableStateOf(0) }
                    var aliasInput by remember { mutableStateOf("") }
                    var aliasValue by remember { mutableStateOf("") }
                    var macroInput by remember { mutableStateOf("") }
                    var macroSteps by remember { mutableStateOf("") }
                    var routineTime by remember { mutableStateOf("") }
                    var routineMacro by remember { mutableStateOf("") }
                    var voiceTestStatus by remember { mutableStateOf("") }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Continuar a conversa sem repetir Hey Jarvis")
                            Text(
                                "Depois da resposta ele ouve por alguns segundos. " +
                                    "Teto de ${VoiceFollowUp.MAX_CHAIN} turnos; \"para\" encerra.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = followUpOn,
                            onCheckedChange = { on ->
                                followUpOn = on
                                assistant.setFollowUpEnabled(on)
                            }
                        )
                    }
                    // Modo maos livres: ultima conversa em linhas curtas,
                    // sem animacao; atualiza enquanto esta tela existe.
                    var handsFree by remember {
                        mutableStateOf(
                            com.thedrack.jarvismobile.remote.UnifiedVoice.transcriptText()
                        )
                    }
                    LaunchedEffect(dotListening, assistantTick) {
                        while (true) {
                            handsFree =
                                com.thedrack.jarvismobile.remote.UnifiedVoice.transcriptText()
                            kotlinx.coroutines.delay(1000)
                        }
                    }
                    if (handsFree.isNotBlank()) {
                        Text(
                            "Mãos livres · última conversa",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        handsFree.split("\n").forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (line.startsWith("Jarvis:")) {
                                    JarvisColors.Mint
                                } else {
                                    JarvisColors.Ink
                                }
                            )
                        }
                    }
                    val aliases = remember(assistantTick) { assistant.aliases() }
                    val macros = remember(assistantTick) {
                        VoiceMacros.all(assistant.macros())
                    }
                    val unknowns = remember(assistantTick) {
                        assistant.unknownCommands()
                    }
                    Text(
                        "Memória local e atalhos",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Text(
                        "Ensinar: \"quando eu disser sala, faça coloca desenho\". " +
                            "Macros: \"grava modo X\" até \"fim da gravação\"; " +
                            "use \"modo X\". Nada sai do aparelho.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                    if (aliases.isEmpty()) {
                        Text(
                            "Nenhum apelido guardado.",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Muted,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    aliases.forEach { (alias, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "$alias → $value",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            HudButton(
                                label = "Remover",
                                onClick = {
                                    assistant.forgetAlias(alias)
                                    assistantTick += 1
                                }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudTextField(
                            value = aliasInput,
                            onValueChange = { aliasInput = it },
                            label = "Apelido ou frase",
                            modifier = Modifier.weight(1f)
                        )
                        HudTextField(
                            value = aliasValue,
                            onValueChange = { aliasValue = it },
                            label = "Comando",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    HudButton(
                        label = "Salvar apelido",
                        onClick = {
                            if (aliasInput.isNotBlank() && aliasValue.isNotBlank()) {
                                assistant.rememberAlias(aliasInput, aliasValue)
                                aliasInput = ""
                                aliasValue = ""
                                assistantTick += 1
                            }
                        },
                        enabled = aliasInput.isNotBlank() && aliasValue.isNotBlank(),
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Text(
                        "Macros: " + macros.joinToString(", ") { it.name },
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Ink,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    val savedMacros = macros.filter { m ->
                        VoiceMacros.builtin().none { it.name == m.name }
                    }
                    savedMacros.forEach { macro ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${macro.name}: ${macro.steps.joinToString(" ; ")}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            HudButton(
                                label = "Remover",
                                onClick = {
                                    assistant.forgetMacro(macro.name)
                                    assistantTick += 1
                                }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudTextField(
                            value = macroInput,
                            onValueChange = { macroInput = it },
                            label = "Macro (ex.: modo desenho)",
                            modifier = Modifier.weight(1f)
                        )
                        HudTextField(
                            value = macroSteps,
                            onValueChange = { macroSteps = it },
                            label = "Passos (; ou espera 2)",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    HudButton(
                        label = "Salvar macro",
                        onClick = {
                            val steps = VoiceMacros.parseSteps(macroSteps)
                            if (macroInput.isNotBlank() && steps.isNotEmpty()) {
                                assistant.saveMacro(macroInput, steps)
                                macroInput = ""
                                macroSteps = ""
                                assistantTick += 1
                            }
                        },
                        enabled = macroInput.isNotBlank() &&
                            VoiceMacros.parseSteps(macroSteps).isNotEmpty(),
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    if (unknowns.isNotEmpty()) {
                        Text(
                            "Não reconhecidos pelo projetor (ensine com " +
                                "\"quando eu disser ...\")",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Amber,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                        unknowns.forEach { phrase ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    phrase,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                HudButton(
                                    label = "Remover",
                                    onClick = {
                                        assistant.removeUnknown(phrase)
                                        assistantTick += 1
                                    }
                                )
                            }
                        }
                    }
                    // Rotinas por horario: so disparam com o DOT ligado.
                    val routines = remember(assistantTick) { assistant.routines() }
                    Text(
                        "Rotinas por horário (só com o DOT ligado)",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    routines.forEach { routine ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${routine.time} → ${routine.macro}" +
                                    if (routine.enabled) "" else " (desligada)",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            HudButton(
                                label = if (routine.enabled) "Desligar" else "Ligar",
                                onClick = {
                                    assistant.setRoutineEnabled(
                                        routine.time, !routine.enabled
                                    )
                                    assistantTick += 1
                                }
                            )
                            HudButton(
                                label = "Remover",
                                onClick = {
                                    assistant.removeRoutine(routine.time)
                                    assistantTick += 1
                                }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudTextField(
                            value = routineTime,
                            onValueChange = { routineTime = it },
                            label = "Hora (HH:mm)",
                            modifier = Modifier.weight(1f)
                        )
                        HudTextField(
                            value = routineMacro,
                            onValueChange = { routineMacro = it },
                            label = "Macro (ex.: modo músicas)",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    HudButton(
                        label = "Salvar rotina",
                        onClick = {
                            val time = VoiceRoutines.validTime(routineTime)
                            if (time != null && routineMacro.isNotBlank()) {
                                assistant.saveRoutine(time, routineMacro)
                                routineTime = ""
                                routineMacro = ""
                                assistantTick += 1
                            }
                        },
                        enabled = VoiceRoutines.validTime(routineTime) != null &&
                            routineMacro.isNotBlank(),
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Modo criança no assistente")
                            Text(
                                "Só volume, mídia e controle. Sensível, cérebro e " +
                                    "mudança de memória são recusados.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = childModeOn,
                            onCheckedChange = { on ->
                                childModeOn = on
                                assistant.setChildMode(on)
                            }
                        )
                    }
                    // Historico navegavel: repetir ou salvar como macro.
                    val history = remember(dotConsent, assistantTick) {
                        dotStore.entries().takeLast(10).reversed()
                            .map { it.substringBefore("\t") }
                            .filter { it.isNotBlank() }
                    }
                    if (history.isNotEmpty()) {
                        Text(
                            "Histórico · repetir ou salvar atalho",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        history.forEach { phrase ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    phrase,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                HudButton(
                                    label = "Repetir",
                                    onClick = {
                                        DotService.repeat(context, phrase)
                                    }
                                )
                                HudButton(
                                    label = "Salvar atalho",
                                    onClick = {
                                        val name = "modo atalho " +
                                            (assistant.macros().size + 1)
                                        assistant.saveMacro(name, listOf(phrase))
                                        assistantTick += 1
                                    }
                                )
                            }
                        }
                    }
                    HudButton(
                        label = "Testar voz neste aparelho",
                        onClick = {
                            if (ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.RECORD_AUDIO
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                voiceTestStatus = "Permissão de microfone necessária."
                            } else {
                                voiceTestStatus = "Preparando teste…"
                                var tts: android.speech.tts.TextToSpeech? = null
                                tts = android.speech.tts.TextToSpeech(context) { status ->
                                    if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                                        tts?.language = Locale("pt", "BR")
                                        tts?.speak(
                                            "Teste de voz do Jarvis Mobile.",
                                            android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                                            null, "selftest"
                                        )
                                        android.os.Handler(
                                            android.os.Looper.getMainLooper()
                                        ).postDelayed({
                                            runCatching { tts?.shutdown() }
                                            val input = VoiceInput(context)
                                            if (!input.available) {
                                                voiceTestStatus = VoiceSelfTest.resultMessage(
                                                    "",
                                                    "Reconhecimento de voz indisponível neste aparelho."
                                                )
                                            } else {
                                                voiceTestStatus = "Ouvindo… diga algo."
                                                input.listen(
                                                    {},
                                                    { heard ->
                                                        voiceTestStatus = VoiceSelfTest.resultMessage(heard, null)
                                                        input.release()
                                                    },
                                                    { err ->
                                                        voiceTestStatus = VoiceSelfTest.resultMessage("", err)
                                                        input.release()
                                                    }
                                                )
                                            }
                                        }, 2800)
                                    } else {
                                        voiceTestStatus = "TextToSpeech indisponível neste aparelho."
                                    }
                                }
                            }
                        },
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    if (voiceTestStatus.isNotBlank()) {
                        Text(
                            voiceTestStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Ink,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    HudButton(
                        label = "Falar agora na Conversa",
                        onClick = { page = JarvisPages.CONVERSA },
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    // Details do DOT: registro tres lados visivel no
                    // aparelho (antes so a contagem aparecia).
                    val dotEntries = remember(dotConsent) {
                        dotStore.entries().takeLast(10).reversed()
                    }
                    if (dotEntries.isNotEmpty()) {
                        Text(
                            "Últimos comandos (falou · entendeu · respondeu)",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        dotEntries.forEach { entry ->
                            Text(
                                entry.replace("\t", " · "),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.padding(bottom = 16.dp))
            }
        } else if (page == JarvisPages.GAMER) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HudPanel("Modo Gamer · jogar sem travar", tag = "JOGO") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(if (gamerOn) "Ligado" else "Desligado")
                            Text(
                                "Pausa processos próprios, rádio Wi-Fi sem dormir e " +
                                    "Não Perturbe exceto ligações, se concedido.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = gamerOn,
                            onCheckedChange = { on ->
                                val controller = GamerModeController(context)
                                val result = if (on) controller.turnOn() else controller.turnOff()
                                gamerOn = result.on
                                gamerMessage = (result.applied +
                                    result.skipped.map { "pulado: ${it.first} (${it.second})" })
                                    .joinToString(" · ")
                            }
                        )
                    }
                    gamerMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
                Spacer(modifier = Modifier.padding(bottom = 16.dp))
            }
        } else if (page == JarvisPages.CFG_CONTROLE) {
            val projectorClient = remember { DotProjectorClient(context) }
            val anyPaired = projectorClient.isAnyPaired()
            val remotePaired = projectorClient.isRemotePaired()
            val authorizeRemote: (String) -> Unit = { function ->
                try {
                    dotAuthorizeLauncher.launch(
                        Intent(context, DeviceAuthorizeActivity::class.java)
                            .putExtra("function", function)
                    )
                } catch (e: Exception) {
                    dotPairStatus = "Não consegui abrir a autorização " +
                        "neste aparelho. Use o código de 6 dígitos abaixo."
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HudLabel("Configuração · controle remoto", tag = "CONFIG")
                HudPanel("Controle remoto interno", tag = "ABRIR") {
                    Text(
                        "O controle mora neste app, na página do controle. " +
                            "O Remote separado foi descontinuado.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                    HudButton(
                        label = "Abrir página do controle",
                        onClick = { page = JarvisPages.CONTROLE },
                        primary = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                }
                HudPanel(
                    "Projetor · HY320",
                    tag = "CASA",
                    trailing = {
                        HudPill(
                            label = if (anyPaired) "pareado" else "sem pareamento",
                            color = if (anyPaired) JarvisColors.Mint else JarvisColors.Amber
                        )
                    }
                ) {
                    Text(
                        dotPairStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Ink
                    )
                    Text(
                        "Pareamento por dispositivo: um celular já pareado autoriza " +
                            "o DOT com um toque, sem código. O código da tela do " +
                            "projetor fica como alternativa.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    HudButton(
                        label = "Parear DOT pelo celular (sem código)",
                        onClick = { authorizeRemote("dot") },
                        primary = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                    HudButton(
                        label = "Autorizar Power/Sleep no celular",
                        onClick = { authorizeRemote("remote") },
                        tone = JarvisColors.Amber,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Text(
                        if (remotePaired) {
                            "Power/Sleep: autorizados neste celular."
                        } else {
                            "Power/Sleep: ainda não autorizados. DOT continua sem power."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (remotePaired) JarvisColors.Mint else JarvisColors.Muted,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Text(
                        "Alternativa: código de 6 dígitos da tela do projetor",
                        style = MaterialTheme.typography.titleSmall,
                        color = JarvisColors.Ink,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    HudTextField(
                        value = dotPairCode,
                        onValueChange = {
                            dotPairCode = DotProjectorContract.sanitizePairingCode(it)
                        },
                        label = "Código do projetor",
                        placeholder = "000000",
                        supportingText = if (DotProjectorContract.isCompletePairingCode(dotPairCode)) {
                            "Código completo: toque em Parear."
                        } else {
                            "6 dígitos da tela do projetor (${dotPairCode.length}/6)."
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { pairWithCode("dot") }
                        ),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "Parear DOT",
                            onClick = { pairWithCode("dot") },
                            enabled = DotProjectorContract.isCompletePairingCode(dotPairCode),
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = "Parear controle",
                            onClick = { pairWithCode("remote") },
                            enabled = DotProjectorContract.isCompletePairingCode(dotPairCode),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        "Parear controle também libera Power/Sleep no projetor.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Text(
                        "Ou leia o QR Code da tela do projetor",
                        style = MaterialTheme.typography.titleSmall,
                        color = JarvisColors.Ink,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "📷 Ler QR ao vivo",
                            onClick = {
                                if (ContextCompat.checkSelfPermission(
                                        context, Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    showQrScanner = true
                                } else {
                                    dotPairStatus = "Vou pedir a câmera: é só " +
                                        "para ler o QR Code do projetor, " +
                                        "aqui dentro do app."
                                    cameraPermissionLauncher.launch(
                                        Manifest.permission.CAMERA
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = "📷 QR por foto (câmera)",
                            onClick = { takeQrPhoto() },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (showQrScanner) {
                        QrScannerBox(
                            onQrText = { onScannedQr(it) },
                            onError = { message ->
                                showQrScanner = false
                                dotPairStatus = message +
                                    " Toque em 📷 Ler QR ao vivo para tentar de novo."
                            },
                            onCancel = { showQrScanner = false }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "🖼 Foto da galeria",
                            onClick = { qrPhotoGallery.launch("image/*") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        "QR inclinado na parede? Use QR por foto ou a foto da " +
                            "galeria: o app corrige ângulo e contraste sozinho, " +
                            "aqui no celular, sem enviar a foto.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    HudButton(
                        label = "Sem controle? Pedir pareamento ao projetor",
                        onClick = { requestRecoveryPairing() },
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                }
                HudPanel("Diagnóstico e manutenção", tag = "MANUT") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "Testar canal",
                            onClick = {
                                dotPairStatus = "Testando o canal com o projetor…"
                                Thread {
                                    val status = DotProjectorClient(context).testChannel()
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        dotPairStatus = status
                                    }
                                }.start()
                            },
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = "Enviar diagnóstico",
                            onClick = { sendDiagnosticManual() },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    HudButton(
                        label = "Tutorial do controle (ajuda)",
                        onClick = {
                            context.getSharedPreferences(
                                "jarvis_session", Context.MODE_PRIVATE
                            ).edit()
                                .putBoolean("tutorial_open_requested", true)
                                .apply()
                            page = JarvisPages.CONTROLE
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    HudButton(
                        label = "Atualizar projetor (dono): escolher APK do Launcher",
                        onClick = {
                            launcherApkPicker.launch(
                                "application/vnd.android.package-archive"
                            )
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                // Trace de execucao + latencia medida: a prova de
                // que o controle interno executou (ou nao) e a
                // velocidade, sem conteudo de tela/digitado.
                HudPanel("Monitor do controle", tag = "TRACE") {
                    Text(
                        "Trace recente (comando · canal · resultado · ms)",
                        style = MaterialTheme.typography.titleSmall,
                        color = JarvisColors.Ink
                    )
                    val recentTrace = ControlTraceStore(context)
                        .entries().take(5)
                    Text(
                        if (recentTrace.isEmpty()) {
                            "Nenhum comando do controle interno registrado " +
                                "ainda neste aparelho."
                        } else {
                            recentTrace.joinToString("\n") { entry ->
                                "${entry.command} · ${entry.channel} · " +
                                    "${entry.result} · ${entry.durationMs} ms"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (recentTrace.isEmpty()) JarvisColors.Dim else JarvisColors.Ink,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Text(
                        MobileLatency.stats.summary() + ". Sincronização " +
                            "do trace para a supervisão: " +
                            if (DotVoiceStore(context).consentGiven()) {
                                "ligada (mesmo consentimento do registro DOT)."
                            } else {
                                "desligada (consentimento do registro DOT " +
                                    "desligado; trace fica só neste aparelho)."
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                Spacer(modifier = Modifier.padding(bottom = 16.dp))
            }
        } else if (page == JarvisPages.CFG_CONEXAO) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HudLabel("Configuração · conexão", tag = "CONFIG")
                HudPanel(
                    "Agentes e presença",
                    tag = "CORE",
                    trailing = {
                        HudPill(
                            label = if (presenceActive) "presença ativa" else "presença inativa",
                            color = if (presenceActive) JarvisColors.Mint else JarvisColors.Muted
                        )
                    }
                ) {
                    Text(
                        statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Ink
                    )
                    Text(
                        if (presenceActive) {
                            "Presença em segundo plano ativa: o Jarvis pode enviar avisos e voz."
                        } else {
                            "Presença em segundo plano inativa."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    HudButton(
                        label = if (!loggedIn) "Entrar no Jarvis" else "Abrir sessão e privacidade",
                        onClick = { page = JarvisPages.CFG_SESSAO },
                        primary = !loggedIn,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                }
                HudPanel("Endereço do núcleo", tag = "API") {
                    Text(
                        "O login usa o endereço HTTPS salvo. O Mundo (HUD) usa " +
                            "o endereço próprio, configurado na página Mundo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                }
                Spacer(modifier = Modifier.padding(bottom = 16.dp))
            }
        } else if (page == JarvisPages.CONTROLE) {
            // Página específica do controle: código do Remote colado
            // dentro do Mobile (31/12/2026), mesmo desenho/posição/
            // tamanho aprovados, sem reescrever o que já funciona.
            LaunchedEffect(Unit) {
                context.startActivity(
                    Intent(context, com.thedrack.jarvismobile.remote.RemotePageActivity::class.java)
                )
                page = JarvisPages.HOME
            }
        } else if (page == JarvisPages.MUNDO) {
            Column(modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
                JarvisHudScreen(
                    initialUrl = hudUrl,
                    onUrlChange = { value ->
                        hudUrl = value
                        context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                            .edit().putString("hud_url", value).apply()
                    },
                    onClose = { page = JarvisPages.HOME }
                )

            }
        } else if (loggedIn && page == JarvisPages.CONVERSA) {
            ChatPanel(
                modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 12.dp),
                messages = messages,
                draft = draft,
                busy = chatBusy,
                listening = listening,
                voiceAvailable = voice.available,
                statusLine = statusLine,
                notice = chatNotice,
                onDraftChange = { draft = it },
                onSend = ::sendDraft,
                onMic = ::onMicPressed
            )
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                HudLabel("Sessão, presença e avançado", tag = "CONFIG")
                HudPanel("Pareamento e acesso local", tag = "LOCAL") {
                    Text(
                        "Chaves e permissões que ficam só neste aparelho.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "Âncora de pareamento",
                            onClick = {
                                context.startActivity(Intent(context, PairingAnchorActivity::class.java))
                            },
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = if (showAccessibility) "Ocultar acessibilidade" else "Acessibilidade",
                            onClick = { showAccessibility = !showAccessibility },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (showAccessibility) {
                        AccessibilitySetupPanel(context)
                    }
                }
                HudPanel(
                    "Voz local",
                    tag = "VOZ",
                    trailing = {
                        HudPill(
                            label = if (speechReady) "pronta" else "iniciando",
                            color = if (speechReady) JarvisColors.Mint else JarvisColors.Amber
                        )
                    }
                ) {
                    Text(
                        if (speechReady) {
                            "O aparelho fala as respostas da conversa em português."
                        } else {
                            "Inicializando o mecanismo de voz do Android…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                    HudButton(
                        label = "Testar voz",
                        onClick = onSpeak,
                        enabled = speechReady,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                if (!loggedIn) {
                    HudPanel("Entrar no Jarvis", tag = "LOGIN") {
                        HudTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = "API HTTPS",
                            modifier = Modifier.fillMaxWidth()
                        )
                        HudTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = "Usuário",
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        HudTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = "Senha (não será salva)",
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        HudButton(
                            label = if (busy) "Conectando…" else "Entrar no Jarvis",
                            onClick = {
                                busy = true
                                message = "Autenticando…"
                                onLogin(baseUrl, username, password) { error ->
                                    busy = false
                                    password = ""
                                    loggedIn = error == null
                                    message = error ?: "Autenticado. Token protegido pelo Android Keystore."
                                }
                            },
                            enabled = !busy && username.isNotBlank() && password.isNotBlank(),
                            primary = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                        )
                        HudButton(
                            label = "Continuar com Google",
                            onClick = {
                                busy = true
                                message = "Abrindo login Google…"
                                onGoogleSignIn { error ->
                                    busy = false
                                    loggedIn = error == null
                                    message = error ?: "Autenticado com Google. Token protegido pelo Android Keystore."
                                }
                            },
                            enabled = !busy && BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank(),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isBlank()) {
                            Text(
                                "Login Google aguardando configuração do OAuth Web Client ID no build.",
                                modifier = Modifier.padding(top = 6.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisColors.Muted
                            )
                        }
                    }
                } else {
                    HudPanel(
                        "Sessão",
                        tag = "LOGIN",
                        trailing = { HudPill("autenticado", JarvisColors.Mint) }
                    ) {
                        Text(
                            "Sessão autenticada neste dispositivo. Token protegido pelo Android Keystore.",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Muted
                        )
                    }
                    HudPanel(
                        "Presença em segundo plano",
                        tag = "PRESENÇA",
                        trailing = {
                            HudPill(
                                label = if (presenceActive) "ativa" else "inativa",
                                color = if (presenceActive) JarvisColors.Mint else JarvisColors.Muted
                            )
                        }
                    ) {
                        Text(
                            "A presença recebe eventos do Jarvis e mantém uma notificação fixa " +
                                "enquanto está ligada.",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.Muted
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HudButton(
                                label = "Ativar presença",
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= 33 &&
                                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        onStartPresence()
                                        presenceActive = true
                                        message = "Presença ativada; verifique a notificação persistente."
                                    }
                                },
                                enabled = !presenceActive,
                                primary = true,
                                modifier = Modifier.weight(1f)
                            )
                            HudButton(
                                label = "Parar presença",
                                onClick = { onStopPresence(); presenceActive = false; message = "Presença interrompida." },
                                enabled = presenceActive,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    HudPanel("Privacidade e coleta", tag = "DADOS") {
                        HudSwitchRow(
                            title = "Compartilhar localização",
                            description = "Opcional. Com permissão 'o tempo todo', continua em segundo plano; uma notificação persistente indica a coleta.",
                            checked = locationSharingEnabled,
                            onCheckedChange = { enabled ->
                                if (!enabled) {
                                    locationSharingEnabled = false
                                    context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).edit().putBoolean("location_sharing_enabled", false).apply()
                                    onLocationSharingChanged(false)
                                    message = "Compartilhamento de localização interrompido."
                                } else if (
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        message = "Conceda localização 'o tempo todo' para permitir a coleta em segundo plano."
                                        backgroundLocationPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                                    } else {
                                        locationSharingEnabled = true
                                        context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE).edit().putBoolean("location_sharing_enabled", true).apply()
                                        onLocationSharingChanged(true)
                                        message = "Compartilhamento contínuo ativado."
                                    }
                                } else {
                                    locationPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                                }
                            }
                        )
                        Text(
                            "Política dinâmica de VPN",
                            modifier = Modifier.padding(top = 12.dp),
                            style = MaterialTheme.typography.titleSmall,
                            color = JarvisColors.Ink
                        )
                    Text(
                        when (vpnModePreference) {
                            VpnModePreference.AUTO ->
                                "AUTO: preserva uma VPN externa e bloqueia o início do Jarvis enquanto ela estiver ativa. Para solicitar uma troca manual, selecione JARVIS."
                            VpnModePreference.JARVIS ->
                                "JARVIS: permite iniciar manualmente a VPN própria. Se outra VPN estiver ativa, o Android controla a troca e pode revogar o provedor anterior."
                            VpnModePreference.TAILSCALE ->
                                "TAILSCALE: bloqueia o início da VPN Jarvis e aguarda uma VPN externa. O Android não revela qual app controla o túnel; no cliente Tailscale oficial, a coleta permanece agregada."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HudButton(
                            label = if (vpnModePreference == VpnModePreference.AUTO) "✓ AUTO" else "AUTO",
                            onClick = {
                                vpnModePreference = VpnModePreference.AUTO
                                context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                    .edit().putString("vpn_mode_preference", vpnModePreference.wireValue).apply()
                            },
                            enabled = vpnModePreference != VpnModePreference.AUTO,
                            tone = if (vpnModePreference == VpnModePreference.AUTO) JarvisColors.Mint else JarvisColors.Muted,
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = if (vpnModePreference == VpnModePreference.JARVIS) "✓ JARVIS" else "JARVIS",
                            onClick = {
                                vpnModePreference = VpnModePreference.JARVIS
                                context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                    .edit().putString("vpn_mode_preference", vpnModePreference.wireValue).apply()
                            },
                            enabled = vpnModePreference != VpnModePreference.JARVIS,
                            tone = if (vpnModePreference == VpnModePreference.JARVIS) JarvisColors.Mint else JarvisColors.Muted,
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = if (vpnModePreference == VpnModePreference.TAILSCALE) "✓ TAILSCALE" else "TAILSCALE",
                            onClick = {
                                vpnModePreference = VpnModePreference.TAILSCALE
                                context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                    .edit().putString("vpn_mode_preference", vpnModePreference.wireValue).apply()
                                if (JarvisVpnService.isRunning) {
                                    onStopVpn()
                                    message = "VPN Jarvis encerrando. Ative Tailscale para assumir o túnel."
                                } else {
                                    message = "Modo TAILSCALE selecionado. A coleta será agregada enquanto a VPN externa estiver ativa."
                                }
                            },
                            enabled = vpnModePreference != VpnModePreference.TAILSCALE,
                            tone = if (vpnModePreference == VpnModePreference.TAILSCALE) JarvisColors.Mint else JarvisColors.Muted,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudButton(
                            label = "Iniciar VPN Jarvis",
                            onClick = { onStartVpn { message = it } },
                            enabled = vpnModePreference != VpnModePreference.TAILSCALE,
                            primary = true,
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            label = "Desativar VPN",
                            onClick = {
                                onStopVpn()
                                message = "Solicitação de encerramento da VPN enviada."
                            },
                            tone = JarvisColors.Red,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        "A VPN própria usa Hev tun2socks e um proxy SOCKS5 local. AUTO preserva uma VPN externa; JARVIS solicita a troca pelo fluxo de consentimento do Android, que revoga o provedor anterior.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    HudSwitchRow(
                        title = "Identificação por fluxo — VPN Jarvis",
                        description = "Opcional. Registra protocolo, IPs, portas, UID/pacote e contadores por conexão. Não registra conteúdo. Só funciona com a VPN Jarvis ativa. Desativar interrompe imediatamente; ativar exige reinício se a VPN já estiver rodando sem coleta.",
                        checked = vpnFlowSharingEnabled,
                        onCheckedChange = { enabled ->
                            vpnFlowSharingEnabled = enabled
                            val preferences = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                            preferences.edit()
                                .putBoolean("vpn_flow_sharing_enabled", enabled)
                                // A change to the parent flow consent requires a fresh, separate protocol opt-in.
                                .putBoolean("vpn_payload_metadata_enabled", false)
                                .apply()
                            vpnPayloadMetadataEnabled = false
                            JarvisVpnService.updatePayloadMetadataConsent(false)
                            val appliedToRunningVpn = JarvisVpnService.updateFlowMetadataConsent(enabled)
                            message = when {
                                !enabled && appliedToRunningVpn ->
                                    "Coleta de metadados por fluxo interrompida imediatamente."
                                !enabled ->
                                    "Metadados por fluxo desativados."
                                appliedToRunningVpn ->
                                    "Metadados por fluxo ativados na VPN em execução."
                                else ->
                                    "Preferência salva. Inicie ou reinicie a VPN Jarvis para aplicar."
                            }
                        },
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    HudSwitchRow(
                        title = "Inspeção passiva de protocolos",
                        description = "Consentimento separado. Extrai nomes DNS, Host HTTP e SNI TLS quando visíveis. Não armazena corpos, mensagens, cookies ou credenciais e não descriptografa TLS. Exige identificação por fluxo e VPN Jarvis ativa.",
                        checked = vpnPayloadMetadataEnabled,
                        enabled = vpnFlowSharingEnabled,
                        onCheckedChange = { enabled ->
                            vpnPayloadMetadataEnabled = enabled
                            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                .edit().putBoolean("vpn_payload_metadata_enabled", enabled).apply()
                            val appliedToRunningVpn = JarvisVpnService.updatePayloadMetadataConsent(enabled)
                            message = when {
                                !enabled && appliedToRunningVpn ->
                                    "Inspeção passiva de protocolos desativada; metadados existentes foram limpos."
                                !enabled ->
                                    "Inspeção passiva de protocolos desativada."
                                appliedToRunningVpn ->
                                    "Inspeção passiva ativada na VPN Jarvis."
                                else ->
                                    "Preferência salva. Inicie ou reinicie a VPN Jarvis com identificação por fluxo ativa."
                            }
                        },
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    HudSwitchRow(
                        title = "Estatísticas de tráfego por aplicativo",
                        description = if (appUsageAccessGranted) {
                            "Usage Access concedido. Envia contadores RX/TX agregados por UID, sem conteúdo ou destinos."
                        } else {
                            "Opcional. Exige consentimento e autorização especial manual nas configurações do Android."
                        },
                        checked = appUsageSharingEnabled,
                        onCheckedChange = { enabled ->
                            appUsageSharingEnabled = enabled
                            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                .edit().putBoolean("app_usage_sharing_enabled", enabled).apply()
                            if (enabled) {
                                message = "Consentimento salvo. Conceda Usage Access na próxima tela; sem essa autorização a coleta permanece inativa."
                                usageAccessSettingsLauncher.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                            } else {
                                message = "Coleta de tráfego por aplicativo desativada."
                            }
                        },
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    if (appUsageSharingEnabled || vpnFlowSharingEnabled) {
                        Text(
                            "Filtro de aplicativos",
                            modifier = Modifier.padding(top = 12.dp),
                            style = MaterialTheme.typography.titleSmall,
                            color = JarvisColors.Ink
                        )
                        HudTextField(
                            value = appUsagePackageFilter,
                            onValueChange = { value ->
                                appUsagePackageFilter = value
                                context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                    .edit().putString("app_usage_package_filter", value).apply()
                            },
                            label = "Nomes dos pacotes",
                            placeholder = "com.instagram.android, com.google.android.youtube",
                            supportingText = "Separe por vírgula ou linha. Vazio = todos os apps. Aplica-se ao túnel Jarvis e às estatísticas por UID.",
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        )
                    }
                    if (appUsageSharingEnabled && !appUsageAccessGranted) {
                        HudButton(
                            label = "Abrir Usage Access",
                            onClick = { usageAccessSettingsLauncher.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                    }
                }
                HudPanel("Encerrar sessão", tag = "SAIR") {
                    Text(
                        "Sair revoga a sessão deste aparelho, para a presença e limpa a conversa da memória.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted
                    )
                    HudButton(
                        label = "Sair",
                        onClick = {
                            onStopPresence()
                            onLogout()
                            presenceActive = false
                            loggedIn = false
                            messages = emptyList()
                            draft = ""
                            appUsageSharingEnabled = false
                            context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
                                .edit().putBoolean("app_usage_sharing_enabled", false).apply()
                            status = null
                            page = JarvisPages.HOME
                            message = "Sessão encerrada."
                        },
                        tone = JarvisColors.Red,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
                }
                HudNotice(
                    message,
                    tone = JarvisColors.Aqua,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        NavigationBar(containerColor = JarvisColors.Bg) {
            JarvisSettingsBar.entries().forEach { entry ->
                NavigationBarItem(
                    selected = page == entry.page ||
                        (entry.page == JarvisPages.CFG_VOZ &&
                            page == JarvisPages.DOT),
                    onClick = { page = entry.page },
                    icon = { Text(entry.glyph, color = JarvisColors.Mint) },
                    label = { Text(entry.label) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = JarvisColors.Mint,
                        selectedTextColor = JarvisColors.Mint,
                        unselectedIconColor = JarvisColors.Muted,
                        unselectedTextColor = JarvisColors.Muted,
                        indicatorColor = JarvisColors.Panel
                    )
                )
            }
        }
    }
}
