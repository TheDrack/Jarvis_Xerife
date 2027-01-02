package com.thedrack.jarvismobile.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * v5.4 voice output service: owner of the phone TTS (pt-BR),
 * presence, projector queue polling and WAV synthesis/playback.
 * The HY320 has no TTS; this service synthesizes on the phone
 * and speaks on ONE device at a time: only the phone when it is
 * available (screen open, Remote foreground), only the
 * projector otherwise. Audio is never sent to the projector on
 * the phone route, and a failed projector route is reported,
 * never faked on a closed phone. See VoiceSpeech for the
 * protocol and every routing decision.
 *
 * A projector voice_stop reaches the phone route only through
 * stop_seq: this service watches it in every queue/presence/
 * done reply (400 ms queue poll while speaking, on its own
 * thread so synthesis never delays it) and stops the local
 * speech the moment it increments.
 *
 * Started only by the user: first voice use (mic tap / spoken
 * reply) or returning to the app after an update with voice
 * previously enabled. Never on a cold open, and it touches no
 * Bluetooth or sensor. Stopped from its notification action or
 * by long-pressing the mic button; the next voice use starts it
 * again. While it lives it holds a partial wake lock (like
 * HidService) so presence/queue polling survive the screen
 * closing -- that is the whole point of the fallback route.
 */
public class VoiceService extends Service {
    static final String ACTION_STOP_SERVICE =
            "com.thedrackjesus.jarvisremotehid.STOP_VOICE";
    private static final String PREFS = "voice";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAST_VERSION = "last_version_code";
    // Notificação única da voz: mesmo canal/ID do DOT.
    private static final int NOTIFICATION_ID = UnifiedVoice.NOTIF_ID;

    interface SpeakCallback {
        void onDone(VoiceSpeech.Route route, boolean ok,
                    String error);
    }

    interface UiListener {
        void onSpeechStarted(VoiceSpeech.Route route, String text,
                             boolean fromQueue);
        void onSpeechFinished(VoiceSpeech.Route route, boolean ok,
                              String error, boolean fromQueue);
    }

    private static volatile VoiceService instance;
    private static volatile boolean activityForeground;
    private static volatile UiListener uiListener;
    private static final AtomicInteger localSeq = new AtomicInteger();
    private static final List<Request> pendingBeforeStart =
            new ArrayList<>();

    private static final class Request {
        final String id;
        final String text;
        final String routeHint;
        final boolean forcePhone;
        final boolean fromQueue;
        final SpeakCallback callback;
        boolean finished;
        File wavFile;

        Request(String id, String text, String routeHint,
                boolean forcePhone, boolean fromQueue,
                SpeakCallback callback) {
            this.id = id;
            this.text = text;
            this.routeHint = routeHint;
            this.forcePhone = forcePhone;
            this.fromQueue = fromQueue;
            this.callback = callback;
        }
    }

    // ------------------------------------------------ static API

    /** User used voice: enable + start (idempotent). */
    static boolean startByUser(Context context) {
        try {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_ENABLED, true).apply();
            Intent svc = new Intent(context, VoiceService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * After an update the process was killed by the installer;
     * when the user returns to the app, revive voice only if it
     * was enabled before and the version actually changed. A
     * plain cold open never starts the service.
     */
    static void startAfterUpdateIfEnabled(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(
                    PREFS, MODE_PRIVATE);
            int version = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), 0).versionCode;
            int last = prefs.getInt(KEY_LAST_VERSION, 0);
            prefs.edit().putInt(KEY_LAST_VERSION, version).apply();
            if (last != 0 && last != version
                    && prefs.getBoolean(KEY_ENABLED, false)) {
                startByUser(context);
            }
        } catch (Throwable ignored) {}
    }

    /** User stopped voice (notification / long-press mic). */
    static void stopByUser(Context context) {
        try {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_ENABLED, false).apply();
        } catch (Throwable ignored) {}
        VoiceService svc = instance;
        if (svc != null) {
            svc.shutdownService();
        } else {
            try {
                context.stopService(
                        new Intent(context, VoiceService.class));
            } catch (Throwable ignored) {}
        }
    }

    static boolean isRunning() { return instance != null; }

    static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
    }

    static void setUiListener(UiListener listener) {
        uiListener = listener;
    }

    static void noteForeground(boolean foreground) {
        activityForeground = foreground;
        VoiceService svc = instance;
        if (svc != null) svc.presenceSoon();
    }

    /**
     * Speak a locally generated reply through the same exclusive
     * route as queued utterances (phone when available, else
     * projector). Starts the service: a spoken reply is voice
     * use.
     */
    static void speak(Context context, String text,
                      boolean forcePhone, SpeakCallback callback) {
        String capped = VoiceSpeech.capLocalText(text);
        String id = "remote-" + System.currentTimeMillis()
                + "-" + localSeq.incrementAndGet();
        Request req = new Request(id, capped, "", forcePhone,
                false, callback);
        VoiceService svc = instance;
        if (svc != null) {
            svc.enqueue(req);
            return;
        }
        synchronized (pendingBeforeStart) {
            pendingBeforeStart.add(req);
        }
        if (!startByUser(context)) {
            synchronized (pendingBeforeStart) {
                pendingBeforeStart.remove(req);
            }
            if (callback != null) {
                callback.onDone(VoiceSpeech.Route.PHONE, false,
                        "voice_service_unavailable");
            }
        }
    }

    /**
     * voice_stop: stop local playback/synthesis and the
     * projector's playback, drop pending utterances. Works even
     * when the service is not running (projector half only).
     */
    static void stopSpeech(final Context context) {
        VoiceService svc = instance;
        if (svc != null) {
            svc.stopCurrentSpeech();
        } else {
            new Thread(new Runnable() {
                @Override public void run() {
                    sendVoiceStop(context);
                }
            }).start();
        }
    }

    private static void sendVoiceStop(Context context) {
        try {
            SharedPreferences wifi = context.getSharedPreferences(
                    "wifi", MODE_PRIVATE);
            String token = wifi.getString("token", "");
            if (token == null || token.trim().isEmpty()) return;
            WifiChannel.requestJson(
                    wifi.getString("ip", "192.168.0.6"), token,
                    "POST", "/cmd", VoiceActions.voiceStopPayload(),
                    1200, 2000);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------- instance

    private final VoiceSpeech.Gate gate = new VoiceSpeech.Gate();
    private final VoiceSpeech.StopSeqTracker stopSeq =
            new VoiceSpeech.StopSeqTracker();
    private final Map<String, Request> requests = new HashMap<>();
    private final Handler mainHandler =
            new Handler(Looper.getMainLooper());
    private HandlerThread workerThread;
    private Handler work;
    /** Presence/queue polling (the stop_seq watch) runs apart
     *  from the speech worker: synthesis/sendAudio block that
     *  thread for seconds, and a voice_stop must be seen --
     *  and acted on -- while they do. */
    private HandlerThread watchThread;
    private Handler watch;
    private PowerManager.WakeLock wakeLock;
    private boolean screenReceiverOn;

    private TextToSpeech tts;
    /** 0 = initializing, 1 = ready, -1 = unavailable. */
    private volatile int ttsState;
    private final CountDownLatch ttsInitLatch =
            new CountDownLatch(1);
    private volatile String synthId;
    private volatile CountDownLatch synthLatch;
    private volatile boolean synthOk;

    private volatile Request active;
    /** Route the active utterance actually took (null idle). */
    private volatile VoiceSpeech.Route activeRoute;
    private volatile int generation;
    private volatile MediaPlayer player;
    private AudioFocusRequest focusRequest;

    private final BroadcastReceiver screenReceiver =
            new BroadcastReceiver() {
        @Override public void onReceive(Context context,
                                        Intent intent) {
            // Screen opened/closed changes the route of the next
            // utterance and the poll cadence: report at once.
            presenceSoon();
            pollSoon();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        startForegroundNotification(null);
        try {
            PowerManager pm = (PowerManager)
                    getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "JarvisRemote:voice");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {}
        workerThread = new HandlerThread("jarvis-voice");
        workerThread.start();
        work = new Handler(workerThread.getLooper());
        watchThread = new HandlerThread("jarvis-voice-watch");
        watchThread.start();
        watch = new Handler(watchThread.getLooper());
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            registerReceiver(screenReceiver, filter);
            screenReceiverOn = true;
        } catch (Throwable ignored) {}
        initTts();
        // First poll/presence establishes the stop_seq baseline
        // before any queued utterance can start speaking.
        presenceSoon();
        pollSoon();
        List<Request> pending;
        synchronized (pendingBeforeStart) {
            pending = new ArrayList<>(pendingBeforeStart);
            pendingBeforeStart.clear();
        }
        for (Request req : pending) enqueue(req);
    }

    @Override public int onStartCommand(Intent intent, int flags,
                                        int startId) {
        if (intent != null
                && ACTION_STOP_SERVICE.equals(intent.getAction())) {
            stopByUser(this);
            return START_NOT_STICKY;
        }
        boolean enabled = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
        if (!enabled) {
            // Sticky restart after the user stopped voice, or a
            // stray start: do not resurrect.
            shutdownService();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        generation++;
        stopPlayer();
        try {
            if (tts != null) tts.shutdown();
        } catch (Throwable ignored) {}
        tts = null;
        if (screenReceiverOn) {
            try { unregisterReceiver(screenReceiver); }
            catch (Throwable ignored) {}
            screenReceiverOn = false;
        }
        // Honest failure for anything still waiting; queued
        // utterances get no /voice/done from a dying process, so
        // the projector re-queues them and dedup acks later.
        List<Request> waiting;
        synchronized (requests) {
            waiting = new ArrayList<>(requests.values());
            requests.clear();
        }
        Request act = active;
        active = null;
        activeRoute = null;
        if (act != null && !waiting.contains(act)) waiting.add(act);
        for (Request req : waiting) {
            finishRequest(req, new VoiceSpeech.Outcome(
                    VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, ""), false,
                    "voice_service_stopped"), false);
        }
        if (work != null) work.removeCallbacksAndMessages(null);
        if (workerThread != null) workerThread.quitSafely();
        if (watch != null) watch.removeCallbacksAndMessages(null);
        if (watchThread != null) watchThread.quitSafely();
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void shutdownService() {
        try { stopForeground(true); } catch (Throwable ignored) {}
        stopSelf();
    }

    // ---------------------------------------------- notification

    private void startForegroundNotification(
            VoiceSpeech.Route route) {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        UnifiedVoice.NOTIF_CHANNEL, "DOT Jarvis",
                        NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
            Notification n = buildNotification(route);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n,
                        0x2 /* mediaPlayback */);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Throwable ignored) {}
    }

    private Notification buildNotification(VoiceSpeech.Route route) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, UnifiedVoice.NOTIF_CHANNEL)
                : new Notification.Builder(this);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23
                        ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent openApp = PendingIntent.getActivity(this, 3,
                new Intent(this, RemotePageActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                piFlags);
        // Botões do DOT, mantidos: Falar / Pausar / Parar.
        PendingIntent talk = dotAction(3, "DOT_TALK", piFlags);
        PendingIntent pause = dotAction(4, "DOT_PAUSE", piFlags);
        PendingIntent stop = dotAction(1, "DOT_STOP", piFlags);
        String transcript = UnifiedVoice.transcriptText();
        String text = !transcript.isEmpty() ? transcript
                : route == null
                ? "Voz ativa \u2014 toque para abrir"
                : "Falando: " + route.label;
        return b.setContentTitle("DOT Jarvis")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(
                        android.R.drawable.stat_sys_speakerphone)
                .setContentIntent(openApp)
                .addAction(new Notification.Action.Builder(
                        null, "Falar", talk).build())
                .addAction(new Notification.Action.Builder(
                        null, "Pausar", pause).build())
                .addAction(new Notification.Action.Builder(
                        null, "Parar", stop).build())
                .setOngoing(true)
                .build();
    }

    private PendingIntent dotAction(int requestCode, String suffix,
                                    int piFlags) {
        Intent intent = new Intent(
                "com.thedrack.jarvismobile." + suffix)
                .setClassName(getPackageName(),
                        "com.thedrack.jarvismobile.DotService");
        return PendingIntent.getService(this, requestCode, intent, piFlags);
    }

    private void updateNotification(VoiceSpeech.Route route) {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(route));
            }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------- TTS

    private void initTts() {
        try {
            tts = new TextToSpeech(this,
                    new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    boolean ready = false;
                    if (status == TextToSpeech.SUCCESS && tts != null) {
                        int lang = tts.setLanguage(
                                new Locale("pt", "BR"));
                        ready = lang != TextToSpeech.LANG_MISSING_DATA
                                && lang
                                        != TextToSpeech.LANG_NOT_SUPPORTED;
                        if (ready) {
                            tts.setOnUtteranceProgressListener(
                                    utteranceListener);
                        }
                    }
                    ttsState = ready ? 1 : -1;
                    ttsInitLatch.countDown();
                    HidMouseBridge.noteUsageEvent("voice_tts",
                            "ready=" + ready);
                    presenceSoon();
                }
            });
        } catch (Throwable t) {
            ttsState = -1;
            ttsInitLatch.countDown();
        }
    }

    private final UtteranceProgressListener utteranceListener =
            new UtteranceProgressListener() {
        @Override public void onStart(String utteranceId) {}
        @Override public void onDone(String utteranceId) {
            synthFinished(utteranceId, true);
        }
        @Override public void onError(String utteranceId) {
            synthFinished(utteranceId, false);
        }
        @Override public void onStop(String utteranceId,
                                     boolean interrupted) {
            synthFinished(utteranceId, false);
        }
    };

    private void synthFinished(String utteranceId, boolean ok) {
        if (utteranceId != null && utteranceId.equals(synthId)) {
            synthOk = ok;
            CountDownLatch latch = synthLatch;
            if (latch != null) latch.countDown();
        }
    }

    /** Blocking synthesis to WAV; call on the worker thread. */
    private File synthesize(Request req, int gen) {
        if (ttsState == 0) {
            try {
                ttsInitLatch.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
        }
        if (ttsState != 1 || tts == null) return null;
        File dir = new File(getCacheDir(), "voice");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File file = new File(dir,
                "utt-" + Math.abs(req.id.hashCode()) + ".wav");
        if (file.exists() && !file.delete()) return null;
        CountDownLatch latch = new CountDownLatch(1);
        synthId = req.id;
        synthOk = false;
        synthLatch = latch;
        int result;
        try {
            Bundle params = new Bundle();
            result = tts.synthesizeToFile(req.text, params, file,
                    req.id);
        } catch (Throwable t) {
            result = TextToSpeech.ERROR;
        }
        if (result == TextToSpeech.ERROR) return null;
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                try { tts.stop(); } catch (Throwable ignored) {}
                return null;
            }
        } catch (InterruptedException e) {
            return null;
        } finally {
            synthLatch = null;
            synthId = null;
        }
        if (!synthOk || gen != generation) return null;
        return file;
    }

    /** WAV header facts; duration -1 when unreadable. */
    private static final class WavInfo {
        boolean pcm16Mono;
        long durationMs = -1L;
    }

    private static WavInfo wavInfo(File file) {
        WavInfo info = new WavInfo();
        byte[] head = new byte[44];
        int read = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) break;
                read += n;
            }
        } catch (Throwable t) {
            return info;
        }
        if (read < 44
                || head[0] != 'R' || head[1] != 'I'
                || head[2] != 'F' || head[3] != 'F'
                || head[8] != 'W' || head[9] != 'A'
                || head[10] != 'V' || head[11] != 'E') {
            return info;
        }
        int audioFormat = u16(head, 20);
        int channels = u16(head, 22);
        int sampleRate = (int) u32(head, 24);
        int bits = u16(head, 34);
        info.pcm16Mono = audioFormat == 1 && channels == 1
                && bits == 16 && sampleRate > 0;
        if (sampleRate > 0 && channels > 0 && bits > 0) {
            long dataBytes = Math.max(0L, file.length() - 44L);
            info.durationMs = dataBytes * 1000L
                    / ((long) sampleRate * channels * (bits / 8));
        }
        return info;
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    // ------------------------------------------- presence / poll

    private boolean screenOn() {
        try {
            PowerManager pm = (PowerManager)
                    getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    private String projectorIp() {
        return getSharedPreferences("wifi", MODE_PRIVATE)
                .getString("ip", "192.168.0.6");
    }

    private String projectorToken() {
        String token = getSharedPreferences("wifi", MODE_PRIVATE)
                .getString("token", "");
        return token == null ? "" : token.trim();
    }

    private String remoteVersion() {
        try {
            String name = getPackageManager().getPackageInfo(
                    getPackageName(), 0).versionName;
            return name == null ? "" : name;
        } catch (Throwable t) {
            return "";
        }
    }

    // Presence/poll loops: exactly one instance each, however
    // often presenceSoon()/pollSoon() expedite them (screen,
    // foreground and speech-start all do). Expedite while a
    // run is in flight = run again immediately after it.
    private final Object loopLock = new Object();
    private boolean presenceScheduled;
    private boolean presenceRunning;
    private boolean presenceExpedite;
    private boolean pollScheduled;
    private boolean pollRunning;
    private boolean pollExpedite;

    private void presenceSoon() {
        if (watch == null) return;
        synchronized (loopLock) {
            if (presenceRunning) {
                presenceExpedite = true;
                return;
            }
            if (presenceScheduled) {
                watch.removeCallbacks(presenceRunnable);
            }
            presenceScheduled = true;
        }
        watch.post(presenceRunnable);
    }

    private void pollSoon() {
        if (watch == null) return;
        synchronized (loopLock) {
            if (pollRunning) {
                pollExpedite = true;
                return;
            }
            if (pollScheduled) {
                watch.removeCallbacks(pollRunnable);
            }
            pollScheduled = true;
        }
        watch.post(pollRunnable);
    }

    private final Runnable presenceRunnable = new Runnable() {
        @Override public void run() {
            synchronized (loopLock) {
                presenceScheduled = false;
                presenceRunning = true;
            }
            try {
                String token = projectorToken();
                if (!token.isEmpty()) {
                    WifiChannel.Result r = WifiChannel.requestJson(
                            projectorIp(), token,
                            "POST", "/voice/presence",
                            VoiceSpeech.presencePayload(screenOn(),
                                    activityForeground,
                                    ttsState == 1, remoteVersion()),
                            1500, 2500);
                    observeStopSeq(
                            VoiceSpeech.parseStopSeq(r.body),
                            "presence");
                }
            } catch (Throwable ignored) {}
            boolean expedite;
            synchronized (loopLock) {
                presenceRunning = false;
                expedite = presenceExpedite;
                presenceExpedite = false;
                presenceScheduled = watch != null;
            }
            if (watch != null) {
                watch.postDelayed(this, expedite ? 0L
                        : VoiceSpeech.PRESENCE_INTERVAL_MS);
            }
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override public void run() {
            synchronized (loopLock) {
                pollScheduled = false;
                pollRunning = true;
            }
            try {
                pollQueueOnce();
            } catch (Throwable ignored) {}
            // Cadence from the state after this poll: speech may
            // have started (short stop-watch) or finished.
            long nextMs = VoiceSpeech.pollIntervalMs(screenOn(),
                    activityForeground, active != null);
            boolean expedite;
            synchronized (loopLock) {
                pollRunning = false;
                expedite = pollExpedite;
                pollExpedite = false;
                pollScheduled = watch != null;
            }
            if (watch != null) {
                watch.postDelayed(this, expedite ? 0L : nextMs);
            }
        }
    };

    /**
     * One queue poll on the watch thread. Runs even while
     * speaking -- that is the point: on the phone route this
     * poll (400 ms cadence) is how a projector voice_stop
     * arrives, via stop_seq in the 200 body or the 204
     * X-Jarvis-Stop-Seq header. A queued utterance pulled
     * while busy waits in the local gate (the projector queue
     * caps at 4, the gate at 8); if the gate is somehow full
     * of local replies, observe stop_seq via presence instead
     * of pulling an utterance we would have to refuse.
     */
    private void pollQueueOnce() {
        String token = projectorToken();
        if (token.isEmpty()) return;
        boolean speaking = active != null;
        if (gate.pendingCount() >= VoiceSpeech.MAX_PENDING) {
            WifiChannel.Result r = WifiChannel.requestJson(
                    projectorIp(), token, "POST", "/voice/presence",
                    VoiceSpeech.presencePayload(screenOn(),
                            activityForeground, ttsState == 1,
                            remoteVersion()),
                    800, 1200);
            observeStopSeq(VoiceSpeech.parseStopSeq(r.body),
                    "presence_poll");
            return;
        }
        WifiChannel.Result r = WifiChannel.requestJson(
                projectorIp(), token, "GET", "/voice/queue", null,
                speaking ? 800 : 1500, speaking ? 1200 : 2500);
        if (r.code == 204) {
            observeStopSeq(VoiceSpeech.parseStopSeqHeader(
                    r.stopSeqHeader), "queue_204");
            return;
        }
        if (r.code != 200) {
            observeStopSeq(VoiceSpeech.parseStopSeq(r.body),
                    "queue_" + r.code);
            return;
        }
        // Observe BEFORE enqueueing the utterance in this same
        // reply: an interrupt speak increments stop_seq and
        // queues the new utterance together, and the new one
        // must survive the stop that clears the old speech.
        observeStopSeq(VoiceSpeech.parseStopSeq(r.body), "queue");
        VoiceSpeech.QueuedUtterance queued =
                VoiceSpeech.parseQueue(r.body);
        if (queued != null) {
            enqueue(new Request(queued.utteranceId, queued.text,
                    queued.routeHint, false, true, null));
        } else {
            HidMouseBridge.noteUsageEvent("voice_queue",
                    "unparsable_body");
        }
    }

    /**
     * Feed one stop_seq reading to the tracker and act on it.
     * Any thread. Baseline/reset/self-stop only register;
     * an external increment stops local speech immediately.
     */
    private void observeStopSeq(Long seq, String source) {
        if (seq == null) return;
        VoiceSpeech.StopObservation obs = stopSeq.observe(
                seq.longValue(), System.currentTimeMillis());
        switch (obs) {
            case BASELINE:
                HidMouseBridge.noteUsageEvent("voice_stop_seq",
                        "baseline=" + seq + " via=" + source);
                break;
            case RESET:
                HidMouseBridge.noteUsageEvent("voice_stop_seq",
                        "launcher_reset baseline=" + seq
                                + " via=" + source);
                break;
            case SELF_STOP:
                HidMouseBridge.noteUsageEvent("voice_stop_seq",
                        "self_stop_absorbed seq=" + seq
                                + " via=" + source);
                break;
            case STOP:
                HidMouseBridge.noteUsageEvent("voice_stop_seq",
                        "stop seq=" + seq + " via=" + source
                                + " active_route="
                                + (activeRoute == null ? "none"
                                        : activeRoute.wire));
                stopFromLauncher();
                break;
            default:
                break;
        }
    }

    /**
     * Projector voice_stop observed: silence the current local
     * speech at once (playback, synthesis, projector-route
     * hold) and drop pending utterances that came from the
     * Launcher. Locally generated pending replies survive --
     * the stop was aimed at the projector's queue, and the
     * active one already paid for it either way. No voice_stop
     * is sent back: the projector already stopped, and echoing
     * it would increment stop_seq again for nothing.
     */
    private void stopFromLauncher() {
        generation++;
        stopPlayer();
        try {
            if (tts != null) tts.stop();
        } catch (Throwable ignored) {}
        List<Request> waiting;
        synchronized (requests) {
            waiting = new ArrayList<>(requests.values());
        }
        int dropped = 0;
        for (Request req : waiting) {
            if (!req.fromQueue) continue;
            dropped++;
            finishRequest(req, new VoiceSpeech.Outcome(
                    VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, req.routeHint),
                    false, "stopped"), true);
        }
        Request act = active;
        if (act != null) {
            VoiceSpeech.Route route = activeRoute != null
                    ? activeRoute
                    : VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, act.routeHint);
            finishRequest(act, new VoiceSpeech.Outcome(route,
                    false, "stopped"), true);
        }
        HidMouseBridge.noteUsageEvent("voice_stopped_remote",
                "dropped_queued=" + dropped
                        + " active=" + (act != null));
        updateNotification(null);
    }

    // ---------------------------------------------------- speech

    private void enqueue(final Request req) {
        String invalid = VoiceSpeech.validateText(req.text);
        if (!invalid.isEmpty()) {
            VoiceSpeech.Outcome outcome = new VoiceSpeech.Outcome(
                    VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, req.routeHint),
                    false, invalid);
            finishRequest(req, outcome, true);
            return;
        }
        VoiceSpeech.Admission admission = gate.offer(req.id);
        if (admission == VoiceSpeech.Admission.DUPLICATE) {
            // Re-polled after a lost /voice/done: ack from memory
            // instead of speaking twice. Still active/pending:
            // the original finish will ack.
            VoiceSpeech.Outcome done = gate.finishedOutcome(req.id);
            if (req.fromQueue && done != null) {
                postDone(req.id, done);
            } else if (!req.fromQueue && req.callback != null) {
                req.callback.onDone(VoiceSpeech.decideRoute(
                        screenOn(), activityForeground, ""), false,
                        "duplicate_utterance");
            }
            return;
        }
        if (admission == VoiceSpeech.Admission.QUEUE_FULL) {
            finishRequest(req, new VoiceSpeech.Outcome(
                    VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, req.routeHint),
                    false, "queue_full"), true);
            return;
        }
        synchronized (requests) {
            requests.put(req.id, req);
        }
        if (work != null) work.post(processNext);
    }

    private final Runnable processNext = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            String id = gate.pollNext(now);
            if (id == null) {
                long wait = gate.retryAfterMs(now);
                if (wait > 0L && gate.isBusy() && work != null) {
                    work.postDelayed(this, wait);
                }
                return;
            }
            Request req;
            synchronized (requests) {
                req = requests.remove(id);
            }
            if (req == null) {
                gate.finish(id, new VoiceSpeech.Outcome(
                        VoiceSpeech.Route.PROJECTOR, false,
                        "request_lost"));
                work.post(this);
                return;
            }
            active = req;
            speakActive(req, generation);
        }
    };

    /** Worker thread: synthesize, route, start playback. */
    private void speakActive(final Request req, final int gen) {
        final VoiceSpeech.Route route = req.forcePhone
                ? VoiceSpeech.Route.PHONE
                : VoiceSpeech.decideRoute(screenOn(),
                        activityForeground, req.routeHint);
        activeRoute = route;
        // Speaking now: switch the queue poll to the short
        // stop-watch cadence at once, not at its next idle tick.
        pollSoon();
        updateNotification(route);
        notifyUiStarted(route, req);
        HidMouseBridge.noteUsageEvent("voice_route",
                "route=" + route.wire + " queue=" + req.fromQueue
                        + " chars=" + req.text.trim().length());

        File wav = synthesize(req, gen);
        if (gen != generation || req.finished) return;
        if (wav == null) {
            String error = ttsState != 1
                    ? "tts_unavailable" : "tts_synthesis_failed";
            finishRequest(req, VoiceSpeech.outcome(route, false,
                    false, error, error), true);
            return;
        }
        req.wavFile = wav;
        WavInfo info = wavInfo(wav);
        if (!info.pcm16Mono) {
            finishRequest(req, VoiceSpeech.outcome(route, false,
                    false, "tts_format_unsupported",
                    "tts_format_unsupported"), true);
            return;
        }
        final long durationMs = info.durationMs > 0L
                ? info.durationMs
                : VoiceActions.speechEstimateMs(req.text);
        // Watchdog: never wedge the single queue.
        if (work != null) {
            work.postDelayed(new Runnable() {
                @Override public void run() {
                    if (active == req && !req.finished) {
                        stopPlayer();
                        finishRequest(req, new VoiceSpeech.Outcome(
                                route, false, "speech_timeout"),
                                true);
                    }
                }
            }, durationMs + 20000L);
        }

        if (route == VoiceSpeech.Route.PHONE) {
            // A stop observed on the watch thread during
            // synthesis already finished this request; never
            // start audible playback for it.
            if (gen != generation || req.finished) return;
            // Phone only: no audio ever leaves for the projector
            // on this route.
            playLocal(req, gen, new PlayResult() {
                @Override public void done(boolean ok,
                                           String error) {
                    finishRequest(req, VoiceSpeech.outcome(route,
                            ok, false, error, ""), true);
                }
            });
            return;
        }

        if (route == VoiceSpeech.Route.PROJECTOR) {
            if (gen != generation || req.finished) return;
            String[] sendError = new String[1];
            boolean sent = sendAudio(req, wav, route, 0, sendError);
            if (gen != generation || req.finished) return;
            if (!sent) {
                finishRequest(req, VoiceSpeech.outcome(route,
                        false, false, "", sendError[0]), true);
                return;
            }
            // Hold the queue while the projector plays so the
            // next utterance never overlaps it.
            if (work != null) {
                work.postDelayed(new Runnable() {
                    @Override public void run() {
                        finishRequest(req, VoiceSpeech.outcome(
                                route, false, true, "", ""), true);
                    }
                }, durationMs + 150L);
            }
            return;
        }

    }

    private interface PlayResult {
        void done(boolean ok, String error);
    }

    /** MediaPlayer playback of the synthesized WAV (worker). */
    private void playLocal(final Request req, final int gen,
                           final PlayResult result) {
        stopPlayer();
        try {
            requestAudioFocus();
            final MediaPlayer mp = new MediaPlayer();
            player = mp;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(
                            AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(req.wavFile.getAbsolutePath());
            mp.setOnCompletionListener(
                    new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    if (player == mp) player = null;
                    abandonAudioFocus();
                    try { mp.release(); } catch (Throwable ignored) {}
                    if (gen == generation) result.done(true, "");
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p,
                                                 int what,
                                                 int extra) {
                    if (player == mp) player = null;
                    abandonAudioFocus();
                    try { mp.release(); } catch (Throwable ignored) {}
                    if (gen == generation) {
                        result.done(false, "local_playback_failed");
                    }
                    return true;
                }
            });
            mp.prepare();
            mp.start();
            // Stop landed between the generation check and
            // start (watch thread): silence it right away.
            if (gen != generation || req.finished) stopPlayer();
        } catch (Throwable t) {
            abandonAudioFocus();
            result.done(false, "local_playback_failed");
        }
    }

    private void stopPlayer() {
        MediaPlayer mp = player;
        player = null;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
        abandonAudioFocus();
    }

    private void requestAudioFocus() {
        try {
            AudioManager am = (AudioManager)
                    getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(
                                new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes
                                                .USAGE_MEDIA)
                                        .setContentType(AudioAttributes
                                                .CONTENT_TYPE_SPEECH)
                                        .build())
                        .build();
                am.requestAudioFocus(focusRequest);
            } else {
                am.requestAudioFocus(null,
                        AudioManager.STREAM_MUSIC,
                        AudioManager
                                .AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        } catch (Throwable ignored) {}
    }

    private void abandonAudioFocus() {
        try {
            AudioManager am = (AudioManager)
                    getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                am.abandonAudioFocusRequest(focusRequest);
                focusRequest = null;
            } else if (Build.VERSION.SDK_INT < 26) {
                am.abandonAudioFocus(null);
            }
        } catch (Throwable ignored) {}
    }

    /** POST /voice/audio; errorOut[0] gets the honest code. */
    private boolean sendAudio(Request req, File wav,
                              VoiceSpeech.Route route, int delayMs,
                              String[] errorOut) {
        String token = projectorToken();
        if (token.isEmpty()) {
            errorOut[0] = "projector_not_paired";
            return false;
        }
        byte[] bytes;
        try {
            bytes = new byte[(int) wav.length()];
            try (FileInputStream in = new FileInputStream(wav)) {
                int off = 0;
                while (off < bytes.length) {
                    int n = in.read(bytes, off, bytes.length - off);
                    if (n < 0) break;
                    off += n;
                }
                if (off != bytes.length) {
                    errorOut[0] = "wav_read_failed";
                    return false;
                }
            }
        } catch (Throwable t) {
            errorOut[0] = "wav_read_failed";
            return false;
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Jarvis-Utterance-Id", req.id);
        headers.put("X-Jarvis-Play-Delay-Ms",
                String.valueOf(Math.max(0, Math.min(
                        VoiceSpeech.MAX_PLAY_DELAY_MS, delayMs))));
        headers.put("X-Jarvis-Route", route.wire);
        WifiChannel.Result r = WifiChannel.requestRaw(
                projectorIp(), token, "POST", "/voice/audio", bytes,
                "audio/wav", headers, 2000, 8000);
        // No stop_seq in this reply today; observe anyway so a
        // future field is honored without another change. The
        // caller re-checks generation/finished right after.
        observeStopSeq(VoiceSpeech.parseStopSeq(r.body), "audio");
        if (!r.ok()) {
            errorOut[0] = !r.error.isEmpty()
                    ? "projector_unreachable"
                    : "projector_http_" + r.code;
            return false;
        }
        VoiceActions.Reply reply = VoiceActions.parseReply(r.body);
        if (reply.hasOk && !reply.ok) {
            errorOut[0] = !reply.error.isEmpty()
                    ? reply.error : "projector_refused_audio";
            return false;
        }
        errorOut[0] = "";
        return true;
    }

    private void postDone(final String utteranceId,
                          final VoiceSpeech.Outcome outcome) {
        Runnable send = new Runnable() {
            @Override public void run() {
                String token = projectorToken();
                if (token.isEmpty()) return;
                WifiChannel.Result r = WifiChannel.requestJson(
                        projectorIp(), token, "POST", "/voice/done",
                        VoiceSpeech.donePayload(utteranceId,
                                outcome.route, outcome.ok,
                                outcome.error),
                        1500, 2500);
                // The done reply carries stop_seq too: a stop
                // that landed while this utterance finished is
                // seen here, before the next pending one starts.
                observeStopSeq(VoiceSpeech.parseStopSeq(r.body),
                        "done");
                if (!r.ok()) {
                    // Projector re-queues; dedup acks from memory.
                    HidMouseBridge.noteUsageEvent("voice_done",
                            "ack_failed code=" + r.code);
                }
            }
        };
        if (work != null
                && Thread.currentThread() == workerThread) {
            send.run();
        } else if (work != null) {
            work.post(send);
        } else {
            new Thread(send).start();
        }
    }

    private void finishRequest(final Request req,
                               final VoiceSpeech.Outcome outcome,
                               boolean ackQueue) {
        synchronized (req) {
            if (req.finished) return;
            req.finished = true;
        }
        gate.finish(req.id, outcome);
        synchronized (requests) {
            requests.remove(req.id);
        }
        if (active == req) {
            active = null;
            activeRoute = null;
        }
        if (req.wavFile != null) {
            try { req.wavFile.delete(); } catch (Throwable ignored) {}
        }
        HidMouseBridge.noteUsageEvent("voice_done_local",
                "route=" + outcome.route.wire + " ok=" + outcome.ok
                        + (outcome.error.isEmpty() ? ""
                                : " error=" + outcome.error));
        updateNotification(null);
        if (ackQueue && req.fromQueue) postDone(req.id, outcome);
        if (req.callback != null) {
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    req.callback.onDone(outcome.route, outcome.ok,
                            outcome.error);
                }
            });
        }
        notifyUiFinished(outcome, req);
        if (work != null) work.post(processNext);
    }

    /** voice_stop for both sides + drop pending. Any thread. */
    private void stopCurrentSpeech() {
        generation++;
        stopPlayer();
        try {
            if (tts != null) tts.stop();
        } catch (Throwable ignored) {}
        List<Request> waiting;
        synchronized (requests) {
            waiting = new ArrayList<>(requests.values());
        }
        for (Request req : waiting) {
            finishRequest(req, new VoiceSpeech.Outcome(
                    VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, req.routeHint),
                    false, "stopped"), true);
        }
        Request act = active;
        if (act != null) {
            VoiceSpeech.Route route = activeRoute != null
                    ? activeRoute
                    : VoiceSpeech.decideRoute(screenOn(),
                            activityForeground, act.routeHint);
            finishRequest(act, new VoiceSpeech.Outcome(route,
                    false, "stopped"), true);
        }
        // Our own voice_stop increments stop_seq on the
        // projector; register the credit before it can land so
        // the echo is absorbed instead of re-stopping speech
        // started after this stop.
        stopSeq.noteSelfStop(System.currentTimeMillis());
        new Thread(new Runnable() {
            @Override public void run() {
                sendVoiceStopObserved();
            }
        }).start();
        updateNotification(null);
    }

    /** voice_stop to the projector, observing its stop_seq. */
    private void sendVoiceStopObserved() {
        String token = projectorToken();
        if (token.isEmpty()) {
            stopSeq.cancelSelfStop();
            return;
        }
        WifiChannel.Result r = WifiChannel.requestJson(
                projectorIp(), token, "POST", "/cmd",
                VoiceActions.voiceStopPayload(), 1200, 2000);
        if (VoiceSpeech.selfStopDefinitivelyFailed(r.error)) {
            stopSeq.cancelSelfStop();
            return;
        }
        observeStopSeq(VoiceSpeech.parseStopSeq(r.body),
                "voice_stop_reply");
    }

    private void notifyUiStarted(final VoiceSpeech.Route route,
                                 final Request req) {
        final UiListener listener = uiListener;
        if (listener == null) return;
        mainHandler.post(new Runnable() {
            @Override public void run() {
                listener.onSpeechStarted(route, req.text,
                        req.fromQueue);
            }
        });
    }

    private void notifyUiFinished(
            final VoiceSpeech.Outcome outcome, final Request req) {
        final UiListener listener = uiListener;
        if (listener == null) return;
        mainHandler.post(new Runnable() {
            @Override public void run() {
                listener.onSpeechFinished(outcome.route, outcome.ok,
                        outcome.error, req.fromQueue);
            }
        });
    }
}
