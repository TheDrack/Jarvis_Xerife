package com.thedrackjesus.jarvislauncher;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Canal adicional de acessibilidade do HY320 (paridade MuseDive,
 * 30/12/2026). Acessibilidade nao e proibicao: se a build permitir
 * habilitar este servico (helper shell escreve Settings.Secure
 * preservando os servicos existentes, com read-back e volta), ele
 * entra com os mesmos gates do Mobile. Se nao permitir, o status
 * declara o limite e os comandos internos seguem o canal principal.
 *
 * Gates: app proibido/sensivel nunca lido nem tocado, kill-switch
 * desliga o servico, senha nunca lida, screenshot so sob demanda e
 * so devolvido na resposta (nada gravado/retido), trace sem conteudo.
 */
public class JarvisAccessibilityService extends AccessibilityService {
    private static volatile JarvisAccessibilityService instance;
    private static volatile String foregroundPackage = "";
    private static final int MAX_NODES = 300;
    private static final int MAX_DEPTH = 12;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        State.a11yTrace(this, "service", "connected", 0);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null
                || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg == null || pkg.length() == 0) return;
        foregroundPackage = pkg.toString();
        if (State.a11yKillSwitchPackages(this)
                .contains(AccessibilityGuard.normalizePackage(foregroundPackage))) {
            State.setA11yPaused(this, true);
            State.a11yTrace(this, "kill_switch", "service_disabled", 0);
            disableSelf();
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    static boolean isConnected() {
        return instance != null;
    }

    static String foregroundPackage() {
        return foregroundPackage;
    }

    /** Stop real: pausa persistida + servico desligado. */
    static void stopAutomation(android.content.Context ctx) {
        State.setA11yPaused(ctx, true);
        State.a11yTrace(ctx, "stop", "stopped_by_owner", 0);
        JarvisAccessibilityService service = instance;
        if (service != null) service.disableSelf();
    }

    private Set<String> visiblePackages() {
        Set<String> packages = new LinkedHashSet<String>();
        if (!foregroundPackage.isEmpty()) packages.add(foregroundPackage);
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    AccessibilityNodeInfo root = window.getRoot();
                    if (root == null) continue;
                    try {
                        CharSequence pkg = root.getPackageName();
                        if (pkg != null && pkg.length() > 0) {
                            packages.add(pkg.toString());
                        }
                    } finally {
                        root.recycle();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (packages.isEmpty()) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                try {
                    CharSequence pkg = root.getPackageName();
                    if (pkg != null && pkg.length() > 0) {
                        packages.add(pkg.toString());
                    }
                } finally {
                    root.recycle();
                }
            }
        }
        // HUD/box proprio sobre outro app nao bloqueia o app de baixo;
        // sozinho, o proprio app continua bloqueado.
        if (packages.size() > 1) packages.remove(getPackageName());
        return packages;
    }

    private int guardDecision(boolean escapeAction) {
        Set<String> blocked = State.a11yBlockedPackages(this);
        Set<String> kill = State.a11yKillSwitchPackages(this);
        boolean paused = State.a11yPaused(this);
        int worst = AccessibilityGuard.ALLOW;
        Set<String> visible = visiblePackages();
        if (visible.isEmpty()) visible.add("");
        for (String pkg : visible) {
            int decision = AccessibilityGuard.decide(
                    pkg, getPackageName(), blocked, kill, paused, escapeAction);
            if (decision == AccessibilityGuard.KILL_SWITCH) return decision;
            if (decision != AccessibilityGuard.ALLOW) worst = decision;
        }
        return worst;
    }

    private JSONObject refuseIfGuarded(boolean escapeAction) throws Exception {
        int decision = guardDecision(escapeAction);
        if (decision == AccessibilityGuard.ALLOW) return null;
        if (decision == AccessibilityGuard.KILL_SWITCH) {
            State.setA11yPaused(this, true);
            disableSelf();
        }
        JSONObject out = new JSONObject();
        out.put("ok", false);
        out.put("available", false);
        out.put("error", AccessibilityGuard.errorFor(decision));
        return out;
    }

    static JSONObject statusJson(android.content.Context ctx) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("a11y_connected", isConnected());
        out.put("a11y_paused", State.a11yPaused(ctx));
        out.put("a11y_blocked_packages_count",
                State.a11yBlockedPackages(ctx).size());
        out.put("a11y_kill_switch_packages_count",
                State.a11yKillSwitchPackages(ctx).size());
        out.put("a11y_screenshot_retention", "none_returned_only");
        out.put("a11y_sensitive_label_confirmation", true);
        // Sem prova fisica com o projetor ligado, isto e so o estado
        // do servico; habilitar de verdade e o passo nomeado no doc.
        out.put("a11y_physical_proof", isConnected()
                ? "service_connected" : "pending_projector_on");
        JSONArray trace = new JSONArray();
        String tail = State.a11yTraceTail(ctx, 50);
        if (!tail.isEmpty()) {
            for (String line : tail.split("\n")) {
                String[] parts = line.split("\\|");
                if (parts.length != 4) continue;
                JSONObject entry = new JSONObject();
                entry.put("at_ms", Long.parseLong(parts[0]));
                entry.put("command", parts[1]);
                entry.put("result", parts[2]);
                entry.put("duration_ms", Long.parseLong(parts[3]));
                trace.put(entry);
            }
        }
        out.put("a11y_trace", trace);
        return out;
    }

    static JSONObject snapshot() throws Exception {
        JarvisAccessibilityService service = instance;
        if (service == null) return unavailable();
        return service.snapshotInner();
    }

    private JSONObject snapshotInner() throws Exception {
        JSONObject refused = refuseIfGuarded(false);
        if (refused != null) return refused;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("available", false);
            out.put("error", "no_active_window");
            return out;
        }
        try {
            JSONArray nodes = new JSONArray();
            int[] count = new int[]{0};
            appendNode(root, nodes, 0, count);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("available", true);
            CharSequence pkg = root.getPackageName();
            out.put("window_package", pkg == null ? "" : pkg.toString());
            out.put("node_count", count[0]);
            out.put("truncated", count[0] >= MAX_NODES);
            out.put("nodes", nodes);
            return out;
        } finally {
            root.recycle();
        }
    }

    private void appendNode(AccessibilityNodeInfo node, JSONArray output,
                            int depth, int[] count) throws Exception {
        if (depth > MAX_DEPTH || count[0] >= MAX_NODES) return;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        JSONObject item = new JSONObject();
        item.put("index", count[0]++);
        item.put("text", node.isPassword() ? ""
                : truncate(node.getText(), 500));
        item.put("content_description", node.isPassword() ? ""
                : truncate(node.getContentDescription(), 500));
        item.put("password", node.isPassword());
        item.put("view_id", truncate(node.getViewIdResourceName(), 300));
        item.put("class_name", truncate(node.getClassName(), 200));
        JSONObject boundsJson = new JSONObject();
        boundsJson.put("left", bounds.left);
        boundsJson.put("top", bounds.top);
        boundsJson.put("right", bounds.right);
        boundsJson.put("bottom", bounds.bottom);
        item.put("bounds", boundsJson);
        item.put("clickable", node.isClickable());
        item.put("editable", node.isEditable());
        item.put("focusable", node.isFocusable());
        item.put("enabled", node.isEnabled());
        item.put("selected", node.isSelected());
        item.put("depth", depth);
        output.put(item);
        for (int i = 0; i < node.getChildCount(); i++) {
            if (count[0] >= MAX_NODES) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            appendNode(child, output, depth + 1, count);
            child.recycle();
        }
    }

    private static String truncate(CharSequence value, int max) {
        if (value == null) return "";
        String text = value.toString();
        return text.length() <= max ? text : text.substring(0, max);
    }

    static JSONObject screenshot() throws Exception {
        JarvisAccessibilityService service = instance;
        if (service == null) return unavailable();
        return service.screenshotInner();
    }

    private JSONObject screenshotInner() throws Exception {
        JSONObject refused = refuseIfGuarded(false);
        if (refused != null) return refused;
        if (Build.VERSION.SDK_INT < 30) {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("available", false);
            out.put("error", "requires_android_11");
            return out;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] encoded = new String[]{null};
        final String[] failure = new String[]{"capture_failed"};
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
                new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        try {
                            Bitmap bitmap = Bitmap.wrapHardwareBuffer(
                                    result.getHardwareBuffer(),
                                    result.getColorSpace());
                            if (bitmap == null) {
                                failure[0] = "bitmap_unavailable";
                            } else {
                                float scale = Math.min(1f, 1280f
                                        / Math.max(bitmap.getWidth(),
                                        bitmap.getHeight()));
                                Bitmap output = scale < 1f
                                        ? Bitmap.createScaledBitmap(bitmap,
                                        Math.max(1, (int) (bitmap.getWidth() * scale)),
                                        Math.max(1, (int) (bitmap.getHeight() * scale)),
                                        true)
                                        : bitmap;
                                ByteArrayOutputStream bytes =
                                        new ByteArrayOutputStream();
                                output.compress(Bitmap.CompressFormat.JPEG, 72, bytes);
                                encoded[0] = Base64.encodeToString(
                                        bytes.toByteArray(), Base64.NO_WRAP);
                                if (output != bitmap) output.recycle();
                                bitmap.recycle();
                            }
                            result.getHardwareBuffer().close();
                        } catch (Exception e) {
                            failure[0] = "encode_failed";
                        } finally {
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        failure[0] = "android_screenshot_error_" + errorCode;
                        latch.countDown();
                    }
                });
        if (!latch.await(8, TimeUnit.SECONDS)) {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("available", false);
            out.put("error", "capture_timeout");
            return out;
        }
        JSONObject out = new JSONObject();
        if (encoded[0] != null) {
            out.put("ok", true);
            out.put("available", true);
            out.put("mime_type", "image/jpeg");
            out.put("width_limit", 1280);
            out.put("retention", "none_returned_only");
            out.put("image_base64", encoded[0]);
        } else {
            out.put("ok", false);
            out.put("available", false);
            out.put("error", failure[0]);
        }
        return out;
    }

    private static JSONObject unavailable() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", false);
        out.put("available", false);
        out.put("error", "accessibility_not_connected");
        out.put("physical_proof", "pending_projector_on");
        return out;
    }

    /**
     * Acao tipada. Rotulo sensivel e detectado aqui e devolvido ao
     * LanServer, que exige aprovacao por digest para IA pareada
     * (dono com token permanente ja e a aprovacao humana).
     */
    static JSONObject action(JSONObject req, boolean sensitiveApproved)
            throws Exception {
        JarvisAccessibilityService service = instance;
        if (service == null) return unavailable();
        return service.actionInner(req, sensitiveApproved);
    }

    private JSONObject actionInner(JSONObject req, boolean sensitiveApproved)
            throws Exception {
        String action = req.optString("action", "");
        boolean escape = "back".equals(action) || "home".equals(action)
                || "recents".equals(action);
        JSONObject refused = refuseIfGuarded(escape);
        if (refused != null) return refused;

        String sensitiveTarget = sensitiveTarget(req, action);
        if (sensitiveTarget != null && !sensitiveApproved) {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("error", "confirmation_required");
            out.put("sensitive_target", sensitiveTarget);
            return out;
        }

        boolean success;
        if ("back".equals(action)) {
            success = performGlobalAction(GLOBAL_ACTION_BACK);
        } else if ("home".equals(action)) {
            success = performGlobalAction(GLOBAL_ACTION_HOME);
        } else if ("recents".equals(action)) {
            success = performGlobalAction(GLOBAL_ACTION_RECENTS);
        } else if ("tap".equals(action)) {
            float x = (float) req.optDouble("x", Double.NaN);
            float y = (float) req.optDouble("y", Double.NaN);
            success = Float.isFinite(x) && Float.isFinite(y)
                    && x >= 0 && x <= 10000 && y >= 0 && y <= 10000
                    && dispatchTap(x, y);
        } else if ("swipe".equals(action)) {
            float x1 = (float) req.optDouble("x1", Double.NaN);
            float y1 = (float) req.optDouble("y1", Double.NaN);
            float x2 = (float) req.optDouble("x2", Double.NaN);
            float y2 = (float) req.optDouble("y2", Double.NaN);
            long duration = Math.max(80L,
                    Math.min(1500L, req.optLong("duration_ms", 350L)));
            success = Float.isFinite(x1) && Float.isFinite(y1)
                    && Float.isFinite(x2) && Float.isFinite(y2)
                    && dispatchSwipe(x1, y1, x2, y2, duration);
        } else if ("click_text".equals(action)) {
            final String text = req.optString("text", "");
            AccessibilityNodeInfo node = text.isEmpty() || text.length() > 500
                    ? null
                    : findNode(new NodePredicate() {
                        @Override
                        public boolean test(AccessibilityNodeInfo candidate) {
                            CharSequence value = candidate.getText();
                            return !candidate.isPassword() && value != null
                                    && text.equals(value.toString());
                        }
                    });
            success = node != null && clickNode(node);
        } else if ("click_view_id".equals(action)) {
            final String viewId = req.optString("view_id", "");
            AccessibilityNodeInfo node = viewId.isEmpty() || viewId.length() > 300
                    ? null
                    : findNode(new NodePredicate() {
                        @Override
                        public boolean test(AccessibilityNodeInfo candidate) {
                            return viewId.equals(candidate.getViewIdResourceName());
                        }
                    });
            success = node != null && clickNode(node);
        } else if ("click_index".equals(action)) {
            int index = req.optInt("index", -1);
            AccessibilityNodeInfo node = index >= 0 && index < MAX_NODES
                    ? findNodeByIndex(index) : null;
            success = node != null && clickNode(node);
        } else if ("set_text".equals(action)) {
            final String viewId = req.optString("view_id", "");
            final String text = req.optString("text", "");
            AccessibilityNodeInfo node = viewId.isEmpty()
                    || viewId.length() > 300 || text.length() > 2000
                    ? null
                    : findNode(new NodePredicate() {
                        @Override
                        public boolean test(AccessibilityNodeInfo candidate) {
                            return viewId.equals(candidate.getViewIdResourceName())
                                    && candidate.isEditable()
                                    && !candidate.isPassword();
                        }
                    });
            success = setText(node, text);
        } else if ("set_text_index".equals(action)) {
            int index = req.optInt("index", -1);
            String text = req.optString("text", "");
            AccessibilityNodeInfo node = index >= 0 && index < MAX_NODES
                    && text.length() <= 12000 ? findNodeByIndex(index) : null;
            if (node != null && (!node.isEditable() || node.isPassword())) {
                node.recycle();
                node = null;
            }
            success = setText(node, text);
        } else {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("error", "unsupported_action");
            return out;
        }
        JSONObject out = new JSONObject();
        out.put("ok", success);
        out.put("action", action);
        // Sucesso so com pos-condicao declarada: gesto despachado nao
        // prova efeito no app; quem chama relê o snapshot.
        out.put("confirmed", false);
        out.put("postcondition", "reread_snapshot");
        if (!success) out.put("error", "action_failed");
        return out;
    }

    private String sensitiveTarget(JSONObject req, String action) {
        if ("click_text".equals(action)) {
            String text = req.optString("text", "");
            return AccessibilityGuard.isSensitiveLabel(text) ? text : null;
        }
        if ("click_view_id".equals(action)) {
            String viewId = req.optString("view_id", "");
            String folded = viewId.toLowerCase(java.util.Locale.US);
            String[] markers = {"send", "enviar", "pay", "pagar", "delete",
                    "apagar", "excluir"};
            for (String marker : markers) {
                if (folded.contains(marker)) return viewId;
            }
            return null;
        }
        if ("click_index".equals(action)) {
            int index = req.optInt("index", -1);
            if (index < 0 || index >= MAX_NODES) return null;
            AccessibilityNodeInfo node = findNodeByIndex(index);
            if (node == null) return null;
            try {
                CharSequence label = node.getText();
                if (label == null) label = node.getContentDescription();
                String text = label == null ? "" : label.toString();
                return AccessibilityGuard.isSensitiveLabel(text) ? text : null;
            } finally {
                node.recycle();
            }
        }
        return null;
    }

    private interface NodePredicate {
        boolean test(AccessibilityNodeInfo node);
    }

    private AccessibilityNodeInfo findNode(NodePredicate predicate) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        try {
            return search(root, predicate, 0);
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo search(AccessibilityNodeInfo node,
                                         NodePredicate predicate, int depth) {
        if (depth > MAX_DEPTH) return null;
        if (predicate.test(node)) return AccessibilityNodeInfo.obtain(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo found = search(child, predicate, depth + 1);
            child.recycle();
            if (found != null) return found;
        }
        return null;
    }

    private AccessibilityNodeInfo findNodeByIndex(int targetIndex) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        int[] count = new int[]{0};
        try {
            return searchByIndex(root, targetIndex, 0, count);
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo searchByIndex(AccessibilityNodeInfo node,
                                                int targetIndex, int depth,
                                                int[] count) {
        if (depth > MAX_DEPTH || count[0] >= MAX_NODES) return null;
        int current = count[0]++;
        if (current == targetIndex) return AccessibilityNodeInfo.obtain(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            if (count[0] >= MAX_NODES) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo found =
                    searchByIndex(child, targetIndex, depth + 1, count);
            child.recycle();
            if (found != null) return found;
        }
        return null;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        try {
            for (int i = 0; i <= MAX_DEPTH; i++) {
                if (current == null) return false;
                if (current.isClickable()) {
                    return current.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK);
                }
                AccessibilityNodeInfo parent = current.getParent();
                if (current != node) current.recycle();
                current = parent;
            }
            return false;
        } finally {
            if (current != null && current != node) current.recycle();
            node.recycle();
        }
    }

    private boolean setText(AccessibilityNodeInfo node, String text) {
        if (node == null) return false;
        try {
            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text);
            return node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } finally {
            node.recycle();
        }
    }

    private boolean dispatchTap(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 80))
                .build();
        return dispatchGesture(gesture, null, null);
    }

    private boolean dispatchSwipe(float x1, float y1, float x2, float y2,
                                  long duration) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(
                        path, 0, duration))
                .build();
        return dispatchGesture(gesture, null, null);
    }
}
