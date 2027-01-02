package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * Executor Android da atualizacao automatica do Launcher: rede,
 * disco, assinatura e instalador. A decisao (o que e oferta
 * valida, downgrade, hash, assinatura, quem instala sozinho,
 * health/rollback) vive em LauncherUpdate, logica pura testada.
 *
 * Contrato com quem usa (botao na Home, boot, Mobile via LAN):
 * toda falha declara o motivo exato no status e no banner da
 * Home; sucesso nunca e fingido — "instalado" so depois do
 * health da versao nova. Nada aqui toca token, clientes
 * pareados, modo dono/cliente ou a rota maintenance: atualizar
 * nao fecha a rota de dono.
 */
final class LauncherUpdater {
    private static final String PREFS = "jarvis_update";
    private static volatile boolean busy = false;
    private static volatile LauncherUpdate.Offer cachedOffer = null;

    interface Listener {
        void onUpdateState(String status);
    }

    private LauncherUpdater() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isBusy() {
        return busy;
    }

    static int currentVersionCode(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? (int) info.getLongVersionCode() : info.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    static String currentVersionName(Context ctx) {
        try {
            String name = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
            return name == null ? "?" : name;
        } catch (Exception e) {
            return "?";
        }
    }

    static String status(Context ctx) {
        String stored = prefs(ctx).getString("status", "");
        if (stored != null && !stored.isEmpty()) return stored;
        return LauncherUpdate.statusLabel(offer(ctx),
                currentVersionCode(ctx), currentVersionName(ctx));
    }

    /** Ultima oferta validada (memoria ou persistida), ou null. */
    static LauncherUpdate.Offer offer(Context ctx) {
        if (cachedOffer != null) return cachedOffer;
        SharedPreferences p = prefs(ctx);
        int code = p.getInt("offer_code", 0);
        if (code <= 0) return null;
        cachedOffer = new LauncherUpdate.Offer(code,
                p.getString("offer_name", "?"),
                p.getString("offer_tag", ""),
                p.getString("offer_url", ""),
                p.getLong("offer_bytes", 0L),
                p.getString("offer_sha256", ""));
        return cachedOffer;
    }

    static boolean rollbackOffered(Context ctx) {
        return prefs(ctx).getBoolean("rollback_offered", false)
                && previousApk(ctx) != null;
    }

    static int previousVersionCode(Context ctx) {
        return prefs(ctx).getInt("previous_code", 0);
    }

    private static File updatesDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File previousApk(Context ctx) {
        int code = previousVersionCode(ctx);
        if (code <= 0) return null;
        File f = new File(updatesDir(ctx),
                LauncherUpdate.previousFileName(code));
        return f.isFile() && f.length() > 0 ? f : null;
    }

    private static void declare(Context ctx, String status,
            Listener listener) {
        prefs(ctx).edit().putString("status", status)
                .putLong("status_ts", System.currentTimeMillis())
                .apply();
        State.log(ctx, "launcher_update " + status);
        if (listener != null) listener.onUpdateState(status);
    }

    /**
     * Verifica a release mais recente. Manual (botao/Mobile) sempre
     * verifica; ao ligar, respeita a janela e so avisa na Home
     * (banner), sem trazer a Home pra frente nem tirar video da
     * tela. Instala sozinha apenas dono/manutenção + Device Owner
     * (silencioso); cliente confirma com um OK no botao.
     */
    static void checkAsync(final Context ctx, final boolean manual,
            final Listener listener) {
        final Context app = ctx.getApplicationContext();
        if (busy) {
            if (listener != null) {
                listener.onUpdateState(status(app)
                        + " (verificação já em andamento)");
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (!manual && !LauncherUpdate.bootCheckDue(
                prefs(app).getLong("last_check_ms", 0L), now)) {
            return;
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    prefs(app).edit()
                            .putLong("last_check_ms",
                                    System.currentTimeMillis())
                            .apply();
                    LauncherUpdate.Offer offer = fetchOffer();
                    cachedOffer = offer;
                    prefs(app).edit()
                            .putInt("offer_code", offer.versionCode)
                            .putString("offer_name", offer.versionName)
                            .putString("offer_tag", offer.tag)
                            .putString("offer_url", offer.apkUrl)
                            .putLong("offer_bytes", offer.apkBytes)
                            .putString("offer_sha256", offer.sha256)
                            .apply();
                    int current = currentVersionCode(app);
                    String label = LauncherUpdate.statusLabel(offer,
                            current, currentVersionName(app));
                    declare(app, label, listener);
                    if (LauncherUpdate.isNewer(offer, current)) {
                        // Aviso na Home, sem roubar a tela de um video.
                        State.setMessage(app, label);
                        boolean auto = LauncherUpdate.autoInstallAllowed(
                                State.isOwnerMode(app),
                                AgentAccess.liveMaintenanceClient(app),
                                Tools.isDeviceOwner(app), true);
                        if (auto) {
                            busy = false;
                            installAsync(app, listener);
                            return;
                        }
                    }
                } catch (Exception e) {
                    String reason = e.getMessage() == null
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
                    declare(app, "Não consegui verificar a "
                            + "atualização: " + reason
                            + ". Toque em Atualização automática "
                            + "para tentar de novo.", listener);
                } finally {
                    busy = false;
                }
            }
        }, "launcher-update-check").start();
    }

    /**
     * Um OK (botao na Home ou Mobile com credencial dono/
     * manutenção): baixa, confere tamanho/SHA-256/pacote/
     * versionCode maior/assinatura, guarda o APK anterior para
     * rollback e instala pela sessao do PackageInstaller
     * (silencioso como Device Owner; senao o Android pede a
     * confirmacao oficial, um toque).
     */
    static void installAsync(final Context ctx,
            final Listener listener) {
        final Context app = ctx.getApplicationContext();
        if (busy) {
            if (listener != null) {
                listener.onUpdateState(status(app)
                        + " (atualização já em andamento)");
            }
            return;
        }
        final LauncherUpdate.Offer offer = offer(app);
        final int current = currentVersionCode(app);
        if (offer == null) {
            checkAsync(app, true, listener);
            return;
        }
        if (!LauncherUpdate.isNewer(offer, current)) {
            declare(app, LauncherUpdate.statusLabel(offer, current,
                    currentVersionName(app)), listener);
            return;
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (!Tools.canInstall(app)) {
                        declare(app, "Falta autorizar o Jarvis a "
                                + "instalar apps (Configurações do "
                                + "Android > Instalar apps desconhecidos "
                                + "> Jarvis). Nada foi instalado.",
                                listener);
                        return;
                    }
                    declare(app, "Baixando Launcher "
                            + offer.versionName + " (build "
                            + offer.versionCode + ")… 0%", listener);
                    File apk = downloadApk(app, offer, listener);
                    String sha = Tools.sha256(apk);
                    String mismatch = LauncherUpdate.verifyDownload(
                            offer, apk.length(), sha);
                    if (mismatch == null) {
                        mismatch = verifyApkIdentity(app, apk, offer,
                                current);
                    }
                    if (mismatch != null) {
                        apk.delete();
                        declare(app, "Download não conferiu: "
                                + mismatch + ". Nada foi instalado.",
                                listener);
                        State.setMessage(app, "Atualização recusada: "
                                + mismatch);
                        return;
                    }
                    savePreviousApk(app, current);
                    prefs(app).edit()
                            .putInt("pending_to", offer.versionCode)
                            .putInt("pending_from", current)
                            .putLong("pending_ts",
                                    System.currentTimeMillis())
                            .putBoolean("rollback_offered", false)
                            .apply();
                    boolean owner = Tools.isDeviceOwner(app);
                    int session = Tools.sessionInstall(app, apk);
                    if (session < 0) {
                        prefs(app).edit().remove("pending_to").apply();
                        declare(app, "O instalador do Android recusou "
                                + "abrir a sessão de instalação do "
                                + "Launcher " + offer.versionName
                                + ". Nada foi instalado; a rota de "
                                + "dono (maintenance) segue aberta.",
                                listener);
                        return;
                    }
                    declare(app, owner
                            ? "Launcher " + offer.versionName
                                    + " conferido (SHA-256 e assinatura) "
                                    + "e instalação silenciosa enviada "
                                    + "como Device Owner. Confirmo quando "
                                    + "a versão nova provar health."
                            : "Launcher " + offer.versionName
                                    + " conferido (SHA-256 e assinatura). "
                                    + "Confirme a instalação na tela "
                                    + "oficial do Android (um OK).",
                            listener);
                } catch (Exception e) {
                    String reason = e.getMessage() == null
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
                    declare(app, "Falha ao atualizar o Launcher: "
                            + reason + ". Nada foi instalado; toque "
                            + "em Atualização automática para tentar "
                            + "de novo.", listener);
                } finally {
                    busy = false;
                }
            }
        }, "launcher-update-install").start();
    }

    /**
     * Volta ao APK anterior guardado. Downgrade so o Android
     * aceita como Device Owner (flag de downgrade) ou pela rota
     * de dono (maintenance/Termux, pm install -d); se recusar,
     * declara o erro exato e a rota que resta — nunca finge.
     */
    static void rollbackAsync(final Context ctx,
            final Listener listener) {
        final Context app = ctx.getApplicationContext();
        if (busy) return;
        final File previous = previousApk(app);
        final int previousCode = previousVersionCode(app);
        if (previous == null) {
            declare(app, "Sem APK anterior guardado para voltar.",
                    listener);
            return;
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String mismatch = verifyRollbackIdentity(app,
                            previous, previousCode);
                    if (mismatch != null) {
                        declare(app, "Volta recusada: " + mismatch
                                + ". Nada foi instalado.", listener);
                        return;
                    }
                    int session = Tools.sessionInstallDowngrade(app,
                            previous);
                    if (session < 0) {
                        declare(app, "O Android recusou abrir a "
                                + "sessão de volta ao Launcher build "
                                + previousCode + " (downgrade). Rota "
                                + "que resta: dono/manutenção pelo "
                                + "Termux (pm install -d) com o APK "
                                + "anterior guardado no aparelho.",
                                listener);
                        return;
                    }
                    prefs(app).edit()
                            .putInt("pending_to", previousCode)
                            .putInt("pending_from",
                                    currentVersionCode(app))
                            .putLong("pending_ts",
                                    System.currentTimeMillis())
                            .putBoolean("rollback_offered", false)
                            .apply();
                    declare(app, Tools.isDeviceOwner(app)
                            ? "Volta ao Launcher build " + previousCode
                                    + " enviada como Device Owner. "
                                    + "Confirmo no health."
                            : "Volta ao Launcher build " + previousCode
                                    + " enviada; se o Android pedir, "
                                    + "confirme na tela oficial. "
                                    + "Downgrade sem Device Owner pode "
                                    + "ser recusado — o erro exato "
                                    + "aparece aqui.", listener);
                } catch (Exception e) {
                    String reason = e.getMessage() == null
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
                    declare(app, "Falha na volta ao Launcher "
                            + "anterior: " + reason, listener);
                } finally {
                    busy = false;
                }
            }
        }, "launcher-update-rollback").start();
    }

    /** Resultado da sessao do instalador (InstallResultReceiver). */
    static void onInstallResult(Context ctx, int status,
            String message) {
        Context app = ctx.getApplicationContext();
        SharedPreferences p = prefs(app);
        int pendingTo = p.getInt("pending_to", 0);
        if (pendingTo <= 0) return;
        if (status == android.content.pm.PackageInstaller
                .STATUS_SUCCESS) {
            declare(app, "Instalador confirmou o Launcher build "
                    + pendingTo + "; aguardando health da versão "
                    + "nova.", null);
        } else if (status == android.content.pm.PackageInstaller
                .STATUS_PENDING_USER_ACTION) {
            declare(app, "Aguardando o OK na tela oficial do "
                    + "Android para instalar o Launcher build "
                    + pendingTo + ".", null);
        } else {
            p.edit().putBoolean("rollback_offered",
                    previousApk(app) != null
                            && previousVersionCode(app)
                                    != currentVersionCode(app)).apply();
            String detail = message == null || message.isEmpty()
                    ? "status " + status : message;
            String text = "Instalador recusou o Launcher build "
                    + pendingTo + ": " + detail + "."
                    + (previousApk(app) != null
                            && previousVersionCode(app)
                                    != currentVersionCode(app)
                            ? " APK anterior (build "
                                    + previousVersionCode(app)
                                    + ") guardado: Ferramentas > "
                                    + "Voltar ao Launcher anterior."
                            : "");
            declare(app, text, null);
            State.setMessage(app, text);
        }
    }

    /**
     * Health provado pela versao nova (Home criada + servidor LAN
     * de pe, chamado pela MainActivity). Confirma a atualizacao e
     * limpa o pendente; o APK anterior continua guardado.
     */
    static void markHealthOk(Context ctx) {
        Context app = ctx.getApplicationContext();
        SharedPreferences p = prefs(app);
        int pendingTo = p.getInt("pending_to", 0);
        int current = currentVersionCode(app);
        int decision = LauncherUpdate.healthDecision(pendingTo,
                current, true, p.getLong("pending_ts", 0L),
                System.currentTimeMillis());
        if (decision == LauncherUpdate.HEALTH_CONFIRMED) {
            p.edit().remove("pending_to").remove("pending_from")
                    .remove("pending_ts")
                    .putBoolean("rollback_offered", false).apply();
            String text = "Launcher " + currentVersionName(app)
                    + " (build " + current + ") atualizado e "
                    + "saudável (Home + servidor LAN). APK anterior "
                    + "guardado para volta em Ferramentas.";
            declare(app, text, null);
            State.setMessage(app, text);
        } else {
            evaluateHealth(app, true);
        }
    }

    /** Sem health dentro da janela: declara e oferece a volta. */
    static void evaluateHealth(Context ctx, boolean healthOk) {
        Context app = ctx.getApplicationContext();
        SharedPreferences p = prefs(app);
        int pendingTo = p.getInt("pending_to", 0);
        if (pendingTo <= 0) return;
        int decision = LauncherUpdate.healthDecision(pendingTo,
                currentVersionCode(app), healthOk,
                p.getLong("pending_ts", 0L),
                System.currentTimeMillis());
        if (decision == LauncherUpdate.HEALTH_OFFER_ROLLBACK) {
            boolean hasPrevious = previousApk(app) != null
                    && previousVersionCode(app)
                            != currentVersionCode(app);
            p.edit().putBoolean("rollback_offered", hasPrevious)
                    .apply();
            String text = "Launcher build " + pendingTo
                    + " não provou health (Home + servidor LAN) "
                    + "dentro da janela."
                    + (hasPrevious
                            ? " Volta oferecida: Ferramentas > "
                                    + "Voltar ao Launcher anterior "
                                    + "(build "
                                    + previousVersionCode(app) + ")."
                            : " Sem APK anterior guardado; rota de "
                                    + "dono (maintenance) segue aberta.");
            declare(app, text, null);
            State.setMessage(app, text);
        }
    }

    /**
     * Ao ligar/atualizar: health pendente + verificacao imediata
     * (toda vez que o projetor liga, sem a janela de 6h).
     */
    static void onBoot(Context ctx) {
        Context app = ctx.getApplicationContext();
        evaluateHealth(app, false);
        checkAsync(app, true, null);
    }

    // ---- rede ----

    private static LauncherUpdate.Offer fetchOffer() throws Exception {
        String releases = httpGetText(LauncherUpdate.RELEASES_URL,
                4 * 1024 * 1024);
        LauncherUpdate.Result pending =
                LauncherUpdate.parseLatestRelease(releases);
        if (pending.error != null) {
            throw new IllegalStateException(pending.error);
        }
        String manifest = httpGetText(pending.manifestUrl,
                (int) LauncherUpdate.MAX_MANIFEST_BYTES);
        LauncherUpdate.Result result =
                LauncherUpdate.validateManifest(pending, manifest);
        if (result.error != null) {
            throw new IllegalStateException(result.error);
        }
        return result.offer;
    }

    private static String httpGetText(String url, int maxBytes)
            throws Exception {
        HttpURLConnection conn = openGet(url);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                String hint = code == 403 || code == 429
                        ? " (limite de leitura pública do GitHub; "
                                + "tente de novo em alguns minutos)"
                        : "";
                throw new IllegalStateException(
                        "GitHub respondeu HTTP " + code
                                + " ao verificar a atualização" + hint);
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > maxBytes) {
                        throw new IllegalStateException(
                                "resposta do GitHub maior que o "
                                        + "esperado; recusada");
                    }
                }
                return out.toString("UTF-8");
            } finally {
                in.close();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static File downloadApk(Context ctx,
            LauncherUpdate.Offer offer, Listener listener)
            throws Exception {
        File dir = updatesDir(ctx);
        File apk = new File(dir, LauncherUpdate.apkFileName(offer));
        File part = new File(dir, apk.getName() + ".part");
        String url = offer.apkUrl;
        int redirects = 0;
        while (true) {
            HttpURLConnection conn = openGet(url);
            conn.setInstanceFollowRedirects(false);
            try {
                int code = conn.getResponseCode();
                if (code >= 301 && code <= 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null) {
                        throw new IllegalStateException(
                                "GitHub redirecionou (HTTP " + code
                                        + ") sem destino");
                    }
                    if (++redirects > 5) {
                        throw new IllegalStateException(
                                "redirects demais ao baixar o APK");
                    }
                    url = checkedRedirectUrl(location);
                    continue;
                }
                if (code != 200) {
                    throw new IllegalStateException(
                            "download do APK respondeu HTTP " + code);
                }
                long done = 0L;
                int lastPercent = -1;
                InputStream in = conn.getInputStream();
                try {
                    FileOutputStream out = new FileOutputStream(part);
                    try {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            done += n;
                            if (done > offer.apkBytes) {
                                throw new IllegalStateException(
                                        "download maior que o "
                                                + "anunciado ("
                                                + offer.apkBytes
                                                + " bytes); abortado");
                            }
                            out.write(buf, 0, n);
                            int percent = (int) (done * 100
                                    / offer.apkBytes);
                            if (percent != lastPercent
                                    && percent % 10 == 0) {
                                lastPercent = percent;
                                declare(ctx, "Baixando Launcher "
                                        + offer.versionName + "… "
                                        + percent + "%", listener);
                            }
                        }
                    } finally {
                        out.close();
                    }
                } finally {
                    in.close();
                }
                if (apk.exists() && !apk.delete()) {
                    throw new IllegalStateException(
                            "não foi possível substituir o APK "
                                    + "anterior baixado");
                }
                if (!part.renameTo(apk)) {
                    throw new IllegalStateException(
                            "não foi possível finalizar o arquivo "
                                    + "do APK");
                }
                return apk;
            } catch (Exception e) {
                part.delete();
                throw e;
            } finally {
                conn.disconnect();
            }
        }
    }

    /** Redirect de download so para o proprio GitHub. */
    private static String checkedRedirectUrl(String location)
            throws Exception {
        URL parsed = new URL(location);
        String host = parsed.getHost().toLowerCase();
        boolean allowed = "github.com".equals(host)
                || host.endsWith(".githubusercontent.com");
        if (!"https".equals(parsed.getProtocol()) || !allowed) {
            throw new IllegalStateException(
                    "redirect de download para fora do GitHub "
                            + "recusado: " + parsed.getProtocol()
                            + "://" + host);
        }
        return location;
    }

    private static HttpURLConnection openGet(String url)
            throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "JarvisLauncher");
        conn.setRequestProperty("Accept",
                "application/vnd.github+json");
        return conn;
    }

    // ---- identidade/assinatura ----

    private static String verifyApkIdentity(Context ctx, File apk,
            LauncherUpdate.Offer offer, int current) {
        PackageInfo info = archiveInfo(ctx, apk);
        if (info == null) {
            return "o arquivo baixado não é um APK legível pelo "
                    + "Android";
        }
        int apkCode = Build.VERSION.SDK_INT >= 28
                ? (int) info.getLongVersionCode() : info.versionCode;
        return LauncherUpdate.verifyIdentity(offer, info.packageName,
                apkCode, certSha256(info), current,
                installedCertSha256(ctx));
    }

    private static String verifyRollbackIdentity(Context ctx, File apk,
            int expectedCode) {
        PackageInfo info = archiveInfo(ctx, apk);
        if (info == null) {
            return "o APK anterior guardado não é legível pelo "
                    + "Android";
        }
        if (!LauncherUpdate.PACKAGE.equals(info.packageName)) {
            return "APK anterior é de outro pacote ("
                    + info.packageName + ")";
        }
        int apkCode = Build.VERSION.SDK_INT >= 28
                ? (int) info.getLongVersionCode() : info.versionCode;
        if (apkCode != expectedCode) {
            return "APK anterior guardado é build " + apkCode
                    + ", esperado " + expectedCode;
        }
        return LauncherUpdate.verifySignature(certSha256(info),
                installedCertSha256(ctx));
    }

    private static PackageInfo archiveInfo(Context ctx, File apk) {
        int flags = Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;
        return ctx.getPackageManager()
                .getPackageArchiveInfo(apk.getAbsolutePath(), flags);
    }

    private static String installedCertSha256(Context ctx) {
        try {
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo info = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), flags);
            return certSha256(info);
        } catch (Exception e) {
            return null;
        }
    }

    /** SHA-256 hex do certificado de assinatura (primeiro signatário). */
    private static String certSha256(PackageInfo info) {
        try {
            Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28
                    && info.signingInfo != null) {
                sigs = info.signingInfo.getApkContentsSigners();
            }
            if ((sigs == null || sigs.length == 0)
                    && info.signatures != null) {
                sigs = info.signatures;
            }
            if (sigs == null || sigs.length == 0) return null;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Guarda copia do APK instalado antes de atualizar (rollback). */
    private static void savePreviousApk(Context ctx, int current)
            throws Exception {
        String source = ctx.getApplicationInfo().sourceDir;
        if (source == null) {
            throw new IllegalStateException(
                    "não achei o APK instalado para guardar a volta");
        }
        File target = new File(updatesDir(ctx),
                LauncherUpdate.previousFileName(current));
        File part = new File(updatesDir(ctx),
                target.getName() + ".part");
        InputStream in = new FileInputStream(new File(source));
        try {
            FileOutputStream out = new FileOutputStream(part);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        if (target.exists() && !target.delete()) {
            part.delete();
            throw new IllegalStateException(
                    "não foi possível guardar o APK anterior");
        }
        if (!part.renameTo(target)) {
            throw new IllegalStateException(
                    "não foi possível finalizar o APK anterior "
                            + "guardado");
        }
        prefs(ctx).edit().putInt("previous_code", current).apply();
    }
}
