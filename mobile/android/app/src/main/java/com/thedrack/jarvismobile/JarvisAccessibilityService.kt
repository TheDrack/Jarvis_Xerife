package com.thedrack.jarvismobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Explicitly user-enabled Android UI automation endpoint.
 *
 * The HTTP listener is bound to IPv4 loopback only. Termux reaches it from the
 * same device; every request requires the per-installation pairing bearer token.
 *
 * Paridade MuseDive com gates mais duros (30/12/2026): app proibido ou
 * sensível nunca é lido/tocado, kill-switch desliga o serviço, rótulo
 * sensível exige confirmação do dono amarrada por digest, trace sem
 * conteúdo de tela e Stop que desliga de verdade ([AccessibilityGuard]).
 * Screenshot só sob demanda e só devolvido na resposta: nada é gravado
 * nem retido no aparelho.
 */
class JarvisAccessibilityService : AccessibilityService() {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var listenerThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var foregroundPackage: String = ""
    private data class PendingConfirmation(val digest: String, val expiresAtMs: Long, @Volatile var approved: Boolean = false)
    private val pendingConfirmations = ConcurrentHashMap<String, PendingConfirmation>()
    private var avatarView: Button? = null
    private var avatarParams: WindowManager.LayoutParams? = null
    private val confirmationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra(EXTRA_CONFIRMATION_ID) ?: return
            val pending = pendingConfirmations[id] ?: return
            if (intent.action == ACTION_CONFIRM_APPROVE) {
                pending.approved = true
                AccessibilityGuard.recordTrace(this@JarvisAccessibilityService, "confirmation", "approved_by_owner", 0)
            } else {
                pendingConfirmations.remove(id)
                AccessibilityGuard.recordTrace(this@JarvisAccessibilityService, "confirmation", "rejected_by_owner", 0)
            }
            getSystemService(NotificationManager::class.java)?.cancel(CONFIRM_NOTIF_ID)
        }
    }
    private val clientExecutor = ThreadPoolExecutor(
        2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8)
    ) { runnable -> Thread(runnable, "jarvis-accessibility-client").apply { isDaemon = true } }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isEnabled = true
        instance = this
        val filter = IntentFilter().apply {
            addAction(ACTION_CONFIRM_APPROVE)
            addAction(ACTION_CONFIRM_REJECT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(confirmationReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(confirmationReceiver, filter)
        }
        startLoopbackServer()
        refreshAvatar()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty()) return
        foregroundPackage = pkg
        // Kill-switch: app marcado pelo dono derruba o serviço ao
        // aparecer, antes de qualquer leitura ou toque.
        if (AccessibilityGuard.normalizePackage(pkg) in AccessibilityGuard.killSwitchPackages(this)) {
            AccessibilityGuard.setPaused(this, true)
            AccessibilityGuard.recordTrace(this, "kill_switch", "service_disabled", 0)
            removeAvatar()
            disableSelf()
        }
    }
    override fun onInterrupt() = Unit

    private fun startLoopbackServer() {
        if (server?.isClosed == false) return
        listenerThread = Thread({
            try {
                val socketServer = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                server = socketServer
                while (!socketServer.isClosed) {
                    val client = try { socketServer.accept() } catch (_: Exception) { break }
                    try {
                        clientExecutor.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        client.close()
                    }
                }
            } catch (error: Exception) {
                android.util.Log.e(TAG, "Local accessibility listener failed: " + error.javaClass.simpleName)
            }
        }, "jarvis-accessibility-http").apply { isDaemon = true; start() }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 5000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            try {
                val requestLine = readLine(input, 4096) ?: return
                val parts = requestLine.split(" ")
                if (parts.size != 3 || parts[2] != "HTTP/1.1") {
                    writeResponse(output, 400, JSONObject().put("error", "bad_request"))
                    return
                }
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input, 8192) ?: return
                    if (line.isEmpty()) break
                    val separator = line.indexOf(':')
                    if (separator > 0) headers[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
                if (!AccessibilityBridgeCredentials.isAuthorized(this, headers["authorization"])) {
                    writeResponse(output, 401, JSONObject().put("error", "unauthorized"))
                    return
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length !in 0..MAX_BODY_BYTES) {
                    writeResponse(output, 413, JSONObject().put("error", "body_too_large"))
                    return
                }
                val body = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(body, offset, length - offset)
                    if (count < 0) throw IllegalArgumentException("incomplete_body")
                    offset += count
                }
                val result = route(parts[0], parts[1], if (length > 0) JSONObject(String(body, Charsets.UTF_8)) else JSONObject())
                writeResponse(output, 200, result)
            } catch (error: IllegalArgumentException) {
                writeResponse(output, 400, JSONObject().put("error", "invalid_request"))
            } catch (error: Exception) {
                writeResponse(output, 500, JSONObject().put("error", "internal_error"))
            }
        }
    }

    private fun route(method: String, path: String, body: JSONObject): JSONObject {
        val started = System.currentTimeMillis()
        val command = when (path) {
            "/healthz" -> "health"
            "/v1/snapshot" -> "snapshot"
            "/v1/screenshot" -> "screenshot"
            "/v1/details" -> "details"
            "/v1/network/flows" -> "network_flows"
            "/v1/apps/launch" -> "launch_app"
            "/v1/action" -> "action." + body.optString("action").ifEmpty { "unknown" }
            else -> "unknown_route"
        }
        val result = routeInner(method, path, body)
        val code = result.optString("error").ifEmpty {
            when {
                result.optBoolean("success", false) -> "ok"
                result.optBoolean("available", false) -> "ok"
                path == "/healthz" || path == "/v1/details" -> "ok"
                else -> "refused"
            }
        }
        AccessibilityGuard.recordTrace(this, command, code, System.currentTimeMillis() - started)
        return result
    }

    private fun routeInner(method: String, path: String, body: JSONObject): JSONObject {
        if (method == "GET" && path == "/healthz") {
            return JSONObject().put("status", "ready").put("service", "jarvis-accessibility")
                .put("android_api", Build.VERSION.SDK_INT)
                .put("screenshot_supported", Build.VERSION.SDK_INT >= 30)
                .put("paused", AccessibilityGuard.isPaused(this))
                .put("screenshot_retention", "none_returned_only")
        }
        if (method == "GET" && path == "/v1/details") return details()
        if (method == "GET" && path == "/v1/snapshot") return onMain { snapshot() }
        if (method == "GET" && path == "/v1/network/flows") {
            if (AccessibilityGuard.isPaused(this)) {
                return JSONObject().put("available", false).put("error", "paused_by_owner")
            }
            return networkFlows()
        }
        if (method == "GET" && path == "/v1/screenshot") return screenshot()
        if (method == "POST" && path == "/v1/apps/launch") return onMain { launchApp(body) }
        if (method == "POST" && path == "/v1/action") return onMain { performAction(body) }
        return JSONObject().put("error", "not_found")
    }

    /** Details estilo MuseDive: estado + trace sem conteúdo de tela. */
    private fun details(): JSONObject {
        val trace = JSONArray()
        for (entry in AccessibilityGuard.trace(this).take(50)) {
            trace.put(JSONObject().put("at_ms", entry.atMs)
                .put("command", entry.command).put("result", entry.result)
                .put("duration_ms", entry.durationMs))
        }
        return JSONObject().put("available", true)
            .put("paused", AccessibilityGuard.isPaused(this))
            .put("avatar_showing", avatarView != null)
            .put("blocked_packages_count", AccessibilityGuard.blockedPackages(this).size)
            .put("kill_switch_packages_count", AccessibilityGuard.killSwitchPackages(this).size)
            .put("sensitive_label_confirmation", true)
            .put("screenshot_retention", "none_returned_only")
            .put("trace", trace)
    }

    private fun visiblePackages(): List<String> {
        val packages = linkedSetOf<String>()
        if (foregroundPackage.isNotEmpty()) packages.add(foregroundPackage)
        try {
            for (window in windows.orEmpty()) {
                val root = window.root ?: continue
                try {
                    root.packageName?.toString()?.takeIf { it.isNotEmpty() }
                        ?.let { packages.add(it) }
                } finally {
                    root.recycle()
                }
            }
        } catch (_: Exception) {
        }
        if (packages.isEmpty()) {
            rootInActiveWindow?.let { root ->
                try {
                    root.packageName?.toString()?.takeIf { it.isNotEmpty() }
                        ?.let { packages.add(it) }
                } finally {
                    root.recycle()
                }
            }
        }
        // Avatar/HUD próprio é janela nossa sobre outro app: não pode
        // bloquear a leitura do app de baixo. Sozinho, o próprio app
        // continua bloqueado.
        if (packages.size > 1) packages.remove(packageName)
        return packages.toList()
    }

    /** Pior decisão entre todas as janelas visíveis (split-screen incluso). */
    private fun guardDecision(escapeAction: Boolean = false): AccessibilityGuard.Decision {
        val blocked = AccessibilityGuard.blockedPackages(this)
        val kill = AccessibilityGuard.killSwitchPackages(this)
        val paused = AccessibilityGuard.isPaused(this)
        var worst = AccessibilityGuard.Decision.ALLOW
        for (pkg in visiblePackages().ifEmpty { listOf("") }) {
            val decision = AccessibilityGuard.decide(pkg, packageName, blocked, kill, paused, escapeAction)
            when (decision) {
                AccessibilityGuard.Decision.KILL_SWITCH -> return decision
                AccessibilityGuard.Decision.BLOCKED_BY_OWNER,
                AccessibilityGuard.Decision.BLOCKED_SENSITIVE,
                AccessibilityGuard.Decision.PAUSED -> worst = decision
                AccessibilityGuard.Decision.ALLOW -> Unit
            }
        }
        return worst
    }

    private fun guardError(decision: AccessibilityGuard.Decision): String = when (decision) {
        AccessibilityGuard.Decision.KILL_SWITCH -> "kill_switch_app_foreground"
        AccessibilityGuard.Decision.BLOCKED_BY_OWNER -> "blocked_by_owner"
        AccessibilityGuard.Decision.BLOCKED_SENSITIVE -> "blocked_sensitive_app"
        AccessibilityGuard.Decision.PAUSED -> "paused_by_owner"
        AccessibilityGuard.Decision.ALLOW -> ""
    }

    private fun refuseIfGuarded(escapeAction: Boolean = false): JSONObject? {
        val decision = guardDecision(escapeAction)
        if (decision == AccessibilityGuard.Decision.KILL_SWITCH) {
            AccessibilityGuard.setPaused(this, true)
            removeAvatar()
            disableSelf()
        }
        return if (decision == AccessibilityGuard.Decision.ALLOW) null
        else JSONObject().put("success", false).put("available", false)
            .put("error", guardError(decision))
    }

    /**
     * Confirmação do dono para rótulo sensível: primeira chamada cria o
     * pedido e notifica; só executa depois do toque em Aprovar e com o
     * mesmo comando/alvo/app (digest), uma única vez.
     */
    private fun requireConfirmation(body: JSONObject, action: String, target: String): JSONObject? {
        val pkg = visiblePackages().firstOrNull().orEmpty()
        val digest = AccessibilityGuard.confirmationDigest(action, target, pkg)
        val presentedId = body.optString("confirmation_id")
        if (presentedId.isNotEmpty()) {
            val pending = pendingConfirmations[presentedId]
            if (pending != null && pending.approved &&
                AccessibilityGuard.confirmationValid(pending.digest, action, target, pkg, pending.expiresAtMs, System.currentTimeMillis())
            ) {
                pendingConfirmations.remove(presentedId)
                return null
            }
            return JSONObject().put("success", false)
                .put("error", "confirmation_pending_or_invalid")
                .put("confirmation_id", presentedId)
        }
        val id = UUID.randomUUID().toString()
        val expires = System.currentTimeMillis() + AccessibilityGuard.CONFIRM_TTL_MS
        pendingConfirmations[id] = PendingConfirmation(digest, expires)
        notifyConfirmation(action, target, id)
        return JSONObject().put("success", false)
            .put("error", "confirmation_required")
            .put("confirmation_id", id)
            .put("expires_at_ms", expires)
    }

    private fun notifyConfirmation(action: String, target: String, id: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CONFIRM_CHANNEL, "Jarvis confirmação", NotificationManager.IMPORTANCE_HIGH)
        )
        fun pendingIntent(requestCode: Int, intentAction: String): PendingIntent {
            val intent = Intent(intentAction).setPackage(packageName)
                .putExtra(EXTRA_CONFIRMATION_ID, id)
            return PendingIntent.getBroadcast(
                this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notification = Notification.Builder(this, CONFIRM_CHANNEL)
            .setContentTitle("Jarvis pede confirmação")
            .setContentText("Ação sensível: $action em \"$target\". Aprovar só se foi você que pediu.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Aprovar", pendingIntent(1, ACTION_CONFIRM_APPROVE)).build())
            .addAction(Notification.Action.Builder(null, "Recusar", pendingIntent(2, ACTION_CONFIRM_REJECT)).build())
            .build()
        manager.notify(CONFIRM_NOTIF_ID, notification)
    }

    /** Avatar flutuante de voz (overlay de acessibilidade, sem permissão extra). */
    fun refreshAvatar() {
        mainHandler.post {
            if (!AccessibilityGuard.showAvatar(this)) {
                removeAvatar()
                return@post
            }
            if (avatarView != null) return@post
            val windowManager = getSystemService(WindowManager::class.java) ?: return@post
            val density = resources.displayMetrics.density
            val size = (56 * density).toInt()
            val button = Button(this).apply {
                text = "J"
                contentDescription = "Jarvis: toque para falar, segure para esconder"
                setOnLongClickListener {
                    AccessibilityGuard.setShowAvatar(this@JarvisAccessibilityService, false)
                    removeAvatar()
                    true
                }
            }
            val params = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (16 * density).toInt()
                y = (160 * density).toInt()
            }
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startX = params.x; startY = params.y; moved = false
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 24) moved = true
                        if (moved) {
                            params.x = startX + dx
                            params.y = startY + dy
                            runCatching { windowManager.updateViewLayout(button, params) }
                        }
                        moved
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            DotService.talk(this)
                            true
                        } else {
                            true
                        }
                    }
                    else -> false
                }
            }
            runCatching {
                windowManager.addView(button, params)
                avatarView = button
                avatarParams = params
            }
        }
    }

    private fun removeAvatar() {
        val view = avatarView ?: return
        avatarView = null
        avatarParams = null
        mainHandler.post {
            runCatching { getSystemService(WindowManager::class.java)?.removeView(view) }
        }
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var value: T? = null
        var failure: Throwable? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            try { value = block() } catch (error: Throwable) { failure = error } finally { latch.countDown() }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("main_thread_timeout")
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun networkFlows(): JSONObject = NetworkFlowSnapshotJson.build(applicationContext)

    private fun snapshot(): JSONObject {
        refuseIfGuarded()?.let { return it }
        val root = rootInActiveWindow
            ?: return JSONObject().put("available", false).put("reason", "no_active_window")
        try {
            val nodes = JSONArray()
            val count = intArrayOf(0)
            appendNode(root, nodes, 0, count)
            return JSONObject().put("available", true).put("window_package", root.packageName?.toString().orEmpty())
                .put("node_count", count[0]).put("truncated", count[0] >= MAX_NODES).put("nodes", nodes)
        } finally {
            root.recycle()
        }
    }

    private fun appendNode(node: AccessibilityNodeInfo, output: JSONArray, depth: Int, count: IntArray) {
        if (depth > MAX_DEPTH || count[0] >= MAX_NODES) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        output.put(JSONObject()
            .put("index", count[0]++)
            .put("text", if (node.isPassword) "" else node.text?.toString()?.take(500).orEmpty())
            .put("content_description", if (node.isPassword) "" else node.contentDescription?.toString()?.take(500).orEmpty())
            .put("password", node.isPassword)
            .put("view_id", node.viewIdResourceName?.take(300).orEmpty())
            .put("class_name", node.className?.toString()?.take(200).orEmpty())
            .put("bounds", JSONObject().put("left", bounds.left).put("top", bounds.top)
                .put("right", bounds.right).put("bottom", bounds.bottom))
            .put("clickable", node.isClickable).put("editable", node.isEditable)
            .put("focusable", node.isFocusable).put("enabled", node.isEnabled)
            .put("selected", node.isSelected).put("depth", depth))
        for (index in 0 until node.childCount) {
            if (count[0] >= MAX_NODES) break
            node.getChild(index)?.let { child ->
                appendNode(child, output, depth + 1, count)
                child.recycle()
            }
        }
    }

    private fun screenshot(): JSONObject {
        refuseIfGuarded()?.let { return it }
        if (Build.VERSION.SDK_INT < 30) return JSONObject().put("available", false).put("reason", "requires_android_11")
        val latch = CountDownLatch(1)
        var encoded: String? = null
        var failure = "capture_failed"
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val bitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    if (bitmap == null) failure = "bitmap_unavailable" else {
                        val scale = minOf(1f, 1280f / maxOf(bitmap.width, bitmap.height))
                        val outputBitmap = if (scale < 1f) Bitmap.createScaledBitmap(
                            bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                            (bitmap.height * scale).toInt().coerceAtLeast(1), true
                        ) else bitmap
                        val bytes = java.io.ByteArrayOutputStream()
                        outputBitmap.compress(Bitmap.CompressFormat.JPEG, 72, bytes)
                        encoded = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
                        if (outputBitmap !== bitmap) outputBitmap.recycle()
                        bitmap.recycle()
                    }
                    result.hardwareBuffer.close()
                } catch (_: Exception) { failure = "encode_failed" } finally { latch.countDown() }
            }
            override fun onFailure(errorCode: Int) {
                failure = "android_screenshot_error_$errorCode"
                latch.countDown()
            }
        })
        if (!latch.await(8, TimeUnit.SECONDS)) return JSONObject().put("available", false).put("reason", "capture_timeout")
        return if (encoded != null) JSONObject().put("available", true).put("mime_type", "image/jpeg")
            .put("width_limit", 1280).put("image_base64", encoded)
        else JSONObject().put("available", false).put("reason", failure)
    }

    private fun launchApp(body: JSONObject): JSONObject {
        val packageName = body.optString("package_name")
        if (AccessibilityGuard.isPaused(this)) {
            return JSONObject().put("success", false).put("error", "paused_by_owner")
        }
        if (packageName in AccessibilityGuard.blockedPackages(this) ||
            packageName in AccessibilityGuard.killSwitchPackages(this) ||
            AccessibilityGuard.looksSensitivePackage(packageName)
        ) {
            return JSONObject().put("success", false).put("error", "blocked_by_owner")
        }
        if (packageName !in ALLOWED_LLM_PACKAGES) {
            return JSONObject().put("success", false).put("error", "app_not_allowlisted")
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return JSONObject().put("success", false).put("error", "app_not_installed")
        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launchIntent)
            JSONObject().put("success", true).put("package_name", packageName)
        } catch (_: Exception) {
            JSONObject().put("success", false).put("error", "app_launch_failed")
        }
    }

    private fun performAction(body: JSONObject): JSONObject {
        val action = body.optString("action")
        val escape = action in setOf("back", "home", "recents")
        refuseIfGuarded(escape)?.let { return it }
        // Rótulo sensível nunca executa direto (o MuseDive não bloqueia;
        // aqui o dono confirma na notificação, digest do comando exato).
        val sensitiveTarget: String? = when (action) {
            "click_text" -> body.optString("text")
                .takeIf { AccessibilityGuard.isSensitiveLabel(it) }
            "click_view_id" -> body.optString("view_id")
                .takeIf { id ->
                    val folded = id.lowercase()
                    listOf("send", "enviar", "pay", "pagar", "delete", "apagar", "excluir")
                        .any { folded.contains(it) }
                }
            "click_index" -> {
                val index = body.optInt("index", -1)
                val node = if (index in 0 until MAX_NODES) findNodeByIndex(index) else null
                val label = try {
                    node?.text?.toString() ?: node?.contentDescription?.toString()
                } finally {
                    node?.recycle()
                }
                label?.takeIf { AccessibilityGuard.isSensitiveLabel(it) }
            }
            else -> null
        }
        if (sensitiveTarget != null) {
            requireConfirmation(body, action, sensitiveTarget)?.let { return it }
        }
        val success = when (action) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "tap" -> {
                val x = body.optDouble("x", Double.NaN).toFloat()
                val y = body.optDouble("y", Double.NaN).toFloat()
                if (!x.isFinite() || !y.isFinite() || x !in 0f..10000f || y !in 0f..10000f) false else dispatchTap(x, y)
            }
            "swipe" -> {
                val x1 = body.optDouble("x1", Double.NaN).toFloat()
                val y1 = body.optDouble("y1", Double.NaN).toFloat()
                val x2 = body.optDouble("x2", Double.NaN).toFloat()
                val y2 = body.optDouble("y2", Double.NaN).toFloat()
                val duration = body.optLong("duration_ms", 350L).coerceIn(80L, 1500L)
                if (listOf(x1, y1, x2, y2).any { !it.isFinite() || it !in 0f..10000f }) false
                else dispatchSwipe(x1, y1, x2, y2, duration)
            }
            "click_text" -> {
                val text = body.optString("text")
                if (text.isBlank() || text.length > 500) false
                else findNode { !it.isPassword && it.text?.toString() == text }?.let { clickNode(it) } ?: false
            }
            "click_view_id" -> {
                val viewId = body.optString("view_id")
                if (viewId.isBlank() || viewId.length > 300) false
                else findNode { it.viewIdResourceName == viewId }?.let { clickNode(it) } ?: false
            }
            "click_index" -> {
                val index = body.optInt("index", -1)
                if (!isAllowedLlmForeground() || index !in 0 until MAX_NODES) false
                else findNodeByIndex(index)?.let { clickNode(it) } ?: false
            }
            "set_text_index" -> {
                val index = body.optInt("index", -1)
                val text = body.optString("text")
                if (!isAllowedLlmForeground() || index !in 0 until MAX_NODES || text.length > 12000) false
                else {
                    val target = findNodeByIndex(index)
                    try {
                        target?.takeIf { it.isEditable && !it.isPassword }?.performAction(
                            AccessibilityNodeInfo.ACTION_SET_TEXT,
                            Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                            }
                        ) ?: false
                    } finally {
                        target?.recycle()
                    }
                }
            }
            "set_text" -> {
                val viewId = body.optString("view_id")
                val text = body.optString("text")
                if (viewId.isBlank() || viewId.length > 300 || text.length > 2000) false
                else {
                    val target = findNode { it.viewIdResourceName == viewId && it.isEditable && !it.isPassword }
                    target?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }) ?: false
                }
            }
            else -> return JSONObject().put("success", false).put("error", "unsupported_action")
        }
        return JSONObject().put("success", success).put("action", action)
    }

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > MAX_DEPTH) return null
            if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val found = search(child, depth + 1)
                child.recycle()
                if (found != null) return found
            }
            return null
        }
        return try {
            search(root, 0)
        } finally {
            root.recycle()
        }
    }

    private fun isAllowedLlmForeground(): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            root.packageName?.toString() in ALLOWED_LLM_PACKAGES
        } finally {
            root.recycle()
        }
    }

    private fun findNodeByIndex(targetIndex: Int): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val count = intArrayOf(0)
        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > MAX_DEPTH || count[0] >= MAX_NODES) return null
            val currentIndex = count[0]++
            if (currentIndex == targetIndex) return AccessibilityNodeInfo.obtain(node)
            for (index in 0 until node.childCount) {
                if (count[0] >= MAX_NODES) break
                val child = node.getChild(index) ?: continue
                val found = search(child, depth + 1)
                child.recycle()
                if (found != null) return found
            }
            return null
        }
        return try { search(root, 0) } finally { root.recycle() }
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        try {
            repeat(MAX_DEPTH + 1) {
                val candidate = current ?: return false
                if (candidate.isClickable) return candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val parent = candidate.parent
                if (candidate !== node) candidate.recycle()
                current = parent
            }
            return false
        } finally {
            current?.let { if (it !== node) it.recycle() }
            node.recycle()
        }
    }

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder().addStroke(
            GestureDescription.StrokeDescription(path, 0, 80)
        ).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder().addStroke(
            GestureDescription.StrokeDescription(path, 0, duration)
        ).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= limit) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (value == 10) break
            if (value != 13) bytes.write(value)
        }
        if (bytes.size() > limit) throw IllegalArgumentException("header_too_large")
        return bytes.toString("UTF-8")
    }

    private fun writeResponse(output: BufferedOutputStream, status: Int, payload: JSONObject) {
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 413 -> "Payload Too Large"; else -> "Internal Server Error" }
        val header = "HTTP/1.1 $status $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    override fun onDestroy() {
        isEnabled = false
        if (instance === this) instance = null
        runCatching { unregisterReceiver(confirmationReceiver) }
        removeAvatar()
        try { server?.close() } catch (_: Exception) { }
        server = null
        listenerThread?.interrupt()
        listenerThread = null
        clientExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val PORT = 18766
        private const val TAG = "JarvisAccessibility"
        private const val MAX_BODY_BYTES = 64 * 1024
        private val ALLOWED_LLM_PACKAGES = setOf(
            "com.openai.chatgpt",
            "com.anthropic.claude",
            "com.google.android.apps.bard",
            "ai.x.grok",
            "ai.qwenlm.chat.android",
        )
        private const val MAX_NODES = 300
        private const val MAX_DEPTH = 12
        @Volatile var isEnabled: Boolean = false
            private set
        @Volatile private var instance: JarvisAccessibilityService? = null
        private const val CONFIRM_CHANNEL = "jarvis_confirmation"
        private const val CONFIRM_NOTIF_ID = 18767
        private const val ACTION_CONFIRM_APPROVE =
            "com.thedrack.jarvismobile.ACCESSIBILITY_CONFIRM_APPROVE"
        private const val ACTION_CONFIRM_REJECT =
            "com.thedrack.jarvismobile.ACCESSIBILITY_CONFIRM_REJECT"
        private const val EXTRA_CONFIRMATION_ID = "confirmation_id"

        fun refreshAvatar(context: Context) {
            instance?.refreshAvatar()
        }

        /** Stop real: pausa persistida + serviço desligado + avatar fora. */
        fun stopAutomation(context: Context) {
            AccessibilityGuard.setPaused(context, true)
            AccessibilityGuard.recordTrace(context, "stop", "stopped_by_owner", 0)
            instance?.let { service ->
                service.removeAvatar()
                service.disableSelf()
            }
        }
    }
}
