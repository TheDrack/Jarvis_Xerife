package com.thedrack.jarvismobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.widget.Toast
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Explicitly user-started local VPN. It is intentionally not auto-started by
 * AUTO mode until device-level transition and connectivity tests are complete.
 */
class JarvisVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var socksProxy: LocalSocks5Proxy? = null
    private var engine: HevTunnelEngine? = null
    private var hevTransport: ParcelFileDescriptor? = null
    private var packetRelay: TunPacketRelay? = null
    private var flowCollector: FlowAttributionCollector? = null
    private var flowMetadataServer: VpnFlowMetadataServer? = null
    private val stopping = AtomicBoolean(false)
    private val startupRequested = AtomicBoolean(false)
    private val cleanupQueued = AtomicBoolean(false)
    private val startupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "JarvisVpnWorker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineWatchdog = object : Runnable {
        override fun run() {
            if (stopping.get() || tun == null) return
            if (engine?.isRunning() != true || socksProxy?.isRunning() != true || (packetRelay != null && packetRelay?.isRunning != true)) {
                Log.e(TAG, "Hev worker exited; closing TUN to restore normal network routing")
                stopTunnel()
                return
            }
            mainHandler.postDelayed(this, ENGINE_WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            return START_NOT_STICKY
        }
        if (isRunning || !startupRequested.compareAndSet(false, true)) return START_STICKY

        stopping.set(false)
        try {
            // Android requires a foreground notification promptly after startForegroundService().
            // Keep this lifecycle operation on the service's main thread; all socket, proxy,
            // TUN setup and native-engine initialization work runs on startupExecutor.
            startVpnForeground()
        } catch (error: Exception) {
            startupRequested.set(false)
            Log.e(TAG, "Could not promote Jarvis VPN service to foreground", error)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        startupExecutor.execute {
            try {
                startTunnel()
                startupRequested.set(false)
                if (!stopping.get()) {
                    mainHandler.post {
                        if (stopping.get() || !isRunning) return@post
                        getSystemService(NotificationManager::class.java)?.notify(
                            NOTIFICATION_ID,
                            buildNotification(
                                if (flowCollector != null) "VPN Jarvis ativa — fluxos identificados por aplicativo"
                                else "VPN Jarvis ativa — encaminhamento agregado; metadados por fluxo desativados"
                            )
                        )
                        mainHandler.removeCallbacks(engineWatchdog)
                        mainHandler.postDelayed(engineWatchdog, ENGINE_WATCHDOG_INTERVAL_MS)
                    }
                }
            } catch (error: LinkageError) {
                startupRequested.set(false)
                Log.e(TAG, "Hev native library could not be loaded", error)
                reportStartupFailure("VPN Jarvis: biblioteca nativa indisponível.")
            } catch (error: Exception) {
                startupRequested.set(false)
                Log.e(TAG, "Jarvis VPN failed to start", error)
                reportStartupFailure(
                    "VPN Jarvis não iniciou: " + (error.message ?: error.javaClass.simpleName)
                )
            }
        }
        return START_STICKY
    }

    private fun startTunnel() {
        check(!stopping.get()) { "Jarvis VPN startup was cancelled" }
        check(HevRuntimeCompatibility.isSupported(Build.VERSION.SDK_INT)) {
            "Jarvis VPN requires Android API ${HevRuntimeCompatibility.MIN_ANDROID_API} or newer"
        }
        val preferences = getSharedPreferences("jarvis_session", MODE_PRIVATE)
        val modePreference = VpnModePreference.fromWireValue(
            preferences.getString("vpn_mode_preference", VpnModePreference.AUTO.wireValue)
        )
        check(modePreference != VpnModePreference.TAILSCALE) {
            "TAILSCALE mode is selected; Jarvis VPN startup is disabled."
        }
        check(VpnService.prepare(this) == null) {
            "VPN permission has not been granted by the user"
        }
        val runtime = VpnStateDetector.detect(this)
        check(!runtime.externalVpnActive || modePreference == VpnModePreference.JARVIS) {
            "An external VPN is active. AUTO preserves it; select JARVIS to explicitly request replacement."
        }

        val socksUsername = newSocksCredential()
        val socksPassword = newSocksCredential()
        val proxy = LocalSocks5Proxy(this, socksUsername, socksPassword)
        val socksPort = proxy.start()
        socksProxy = proxy
        proxy.selfTest()
        check(!stopping.get()) { "Jarvis VPN startup was cancelled" }

        val builder = Builder()
            .setSession("Jarvis Network Monitor")
            .setMtu(TUN_MTU)
            .setBlocking(false)
            .addAddress(TUN_IPV4, 30)
            .addAddress(TUN_IPV6, 126)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(DNS_IPV4)

        val selectedPackages = VpnPackageFilter.parse(
            getSharedPreferences("jarvis_session", MODE_PRIVATE)
                .getString("app_usage_package_filter", "")
                .orEmpty()
        )
        if (selectedPackages.isEmpty()) {
            builder.addDisallowedApplication(packageName)
        } else {
            require(!selectedPackages.contains(packageName)) {
                "Jarvis itself cannot be included in its own VPN capture filter"
            }
            val missing = selectedPackages.filter {
                runCatching { packageManager.getApplicationInfo(it, 0) }.isFailure
            }
            require(missing.isEmpty()) {
                "Selected packages are not installed: ${missing.joinToString()}"
            }
            selectedPackages.forEach(builder::addAllowedApplication)
        }

        check(!stopping.get()) { "Jarvis VPN startup was cancelled" }
        val descriptor = checkNotNull(builder.establish()) {
            "Android refused to establish the VPN interface"
        }
        tun = descriptor

        val flowSharingEnabled = preferences.getBoolean("vpn_flow_sharing_enabled", false)
        val collector = if (flowSharingEnabled) {
            createAndroidFlowAttributionCollector(
                applicationContext,
                payloadMetadataEnabled = preferences.getBoolean("vpn_payload_metadata_enabled", false)
            )
        } else null
        flowCollector = collector
        val transport = collector?.let {
            TunPacketRelay.create(descriptor, it) { error ->
                Log.e(TAG, "Packet observer relay failed; restoring normal routing", error)
                mainHandler.post { stopTunnel() }
            }
        }
        hevTransport = transport?.hevDescriptor
        packetRelay = transport?.relay

        check(!stopping.get()) { "Jarvis VPN startup was cancelled" }
        val nativeEngine = HevTunnelEngine(applicationContext)
        engine = nativeEngine
        val tunnelFd = transport?.hevDescriptor?.fd ?: descriptor.fd
        check(nativeEngine.start(tunnelFd, socksUsername, socksPassword, socksPort)) {
            "Hev tun2socks failed to initialize"
        }
        check(nativeEngine.isRunning()) {
            "Hev tun2socks did not enter the running state"
        }
        transport?.relay?.start()
        activeEngine = nativeEngine
        activeFlowCollector = collector
        isRunning = true
        runCatching {
            val metadataServer = VpnFlowMetadataServer(
                authorizer = { authorization ->
                    AccessibilityBridgeCredentials.isAuthorized(applicationContext, authorization)
                },
                snapshotProvider = { NetworkFlowSnapshotJson.build(applicationContext) }
            )
            metadataServer.start()
            flowMetadataServer = metadataServer
        }.onFailure {
            Log.w(TAG, "VPN flow metadata bridge could not start", it)
        }
    }

    private fun startVpnForeground() {
        val notification = buildNotification("Iniciando VPN Jarvis…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onRevoke() {
        // Android may invoke onRevoke from a binder thread; service/notification teardown
        // is serialized onto the main looper.
        mainHandler.post { stopTunnel() }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun reportStartupFailure(message: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
        stopTunnel()
    }

    /**
     * Stop requests are serialized behind startup on the same worker. This prevents
     * teardown from racing with socket creation, TUN establishment or Hev startup.
     */
    private fun stopTunnel() {
        if (!stopping.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(engineWatchdog)
        if (!cleanupQueued.compareAndSet(false, true)) return

        startupExecutor.execute {
            cleanupTunnelResources()
            mainHandler.post {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                cleanupQueued.set(false)
                startupRequested.set(false)
                stopSelf()
            }
        }
    }

    /** Must only be called from startupExecutor. */
    private fun cleanupTunnelResources() {
        runCatching { engine?.stop() }
            .onFailure { Log.w(TAG, "Hev shutdown reported an error", it) }
        engine = null
        runCatching { packetRelay?.close() }
            .onFailure { Log.w(TAG, "TUN packet relay shutdown reported an error", it) }
        packetRelay = null
        runCatching { hevTransport?.close() }
        hevTransport = null
        runCatching { flowMetadataServer?.close() }
        flowMetadataServer = null
        activeEngine = null
        activeFlowCollector = null
        isRunning = false
        runCatching { flowCollector?.clear() }
        flowCollector = null
        runCatching { tun?.close() }
        tun = null
        runCatching { socksProxy?.close() }
        socksProxy = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Jarvis VPN",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Estado do encaminhamento de rede do Jarvis"
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, JarvisVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Jarvis Network Monitor")
            .setContentText(status)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Desativar", stopIntent)
            .build()
    }

    companion object {
        @Volatile var isRunning: Boolean = false
            private set
        @Volatile private var activeEngine: HevTunnelEngine? = null
        @Volatile private var activeFlowCollector: FlowAttributionCollector? = null

        internal fun currentStats(): HevTunnelStats {
            if (!isRunning) return HevTunnelStats.ZERO
            return runCatching { activeEngine?.stats() ?: HevTunnelStats.ZERO }
                .getOrDefault(HevTunnelStats.ZERO)
        }

        internal fun currentFlows(): List<NetworkFlowSnapshot> {
            if (!isRunning) return emptyList()
            return runCatching { activeFlowCollector?.snapshot() ?: emptyList() }
                .getOrDefault(emptyList())
        }

        internal fun updateFlowMetadataConsent(enabled: Boolean): Boolean {
            val collector = activeFlowCollector ?: return false
            if (!enabled) collector.setPayloadMetadataEnabled(false)
            collector.setEnabled(enabled)
            return true
        }

        internal fun updatePayloadMetadataConsent(enabled: Boolean): Boolean {
            val collector = activeFlowCollector ?: return false
            collector.setPayloadMetadataEnabled(enabled)
            return true
        }

        const val ACTION_START = "com.thedrack.jarvismobile.vpn.START"
        const val ACTION_STOP = "com.thedrack.jarvismobile.vpn.STOP"
        private const val TAG = "JarvisVpnService"
        private const val CHANNEL_ID = "jarvis_vpn"
        private const val NOTIFICATION_ID = 4208
        private const val TUN_MTU = 1500
        private const val TUN_IPV4 = "198.18.0.1"
        private const val TUN_IPV6 = "fc00::1"
        private const val DNS_IPV4 = "1.1.1.1"
        private const val ENGINE_WATCHDOG_INTERVAL_MS = 1_000L
        private fun newSocksCredential(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
        }

    }
}
