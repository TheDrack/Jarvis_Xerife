package com.thedrackjesus.jarvislauncher;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Atualizacao automatica do Launcher (requisito do Comandante,
 * 31/12/2026: "o launcher precisa do botão de atualização
 * automática, se vc não consegue acessar diretamente"). Baixar APK
 * na mao no projetor e friccao inaceitavel: o proprio Launcher
 * verifica a release, baixa, confere e instala.
 *
 * Fonte unica e publica, sem token, igual ao canal do Mobile:
 * releases `launcher-build-NNN` do repo TheDrack/Jarvis_Xerife,
 * com dois assets obrigatorios:
 *   - jarvis-launcher.apk (o APK assinado com a chave do Launcher)
 *   - jarvis-launcher-update.json (manifesto: package, versionCode,
 *     versionName, sha256 e url canonica do APK)
 * O digest sha256 que a API do GitHub publica para o asset tem que
 * bater com o manifesto e com o arquivo baixado; qualquer
 * divergencia recusa a atualizacao declarando o motivo exato.
 * Downgrade, hash errado e assinatura diferente sao recusados
 * aqui (logica) e de novo no instalador (Android).
 *
 * Logica pura, sem Android e sem org.json (o parse e por campos
 * nomeados, fail-closed): testavel em JVM. Rede/disco/instalador
 * ficam em LauncherUpdater.
 */
final class LauncherUpdate {
    static final String REPO = "TheDrack/Jarvis_Xerife";
    // Lista (nao /releases/latest): release de outro produto marcada
    // como latest nao pode quebrar a atualizacao do Launcher.
    static final String RELEASES_URL =
            "https://api.github.com/repos/" + REPO + "/releases?per_page=30";
    static final String APK_ASSET = "jarvis-launcher.apk";
    static final String MANIFEST_ASSET = "jarvis-launcher-update.json";
    static final String PACKAGE = "com.thedrackjesus.jarvislauncher";

    // APK real tem ~0,6 MB; limites largos, mas finitos: oferta fora
    // disso e erro ou adulteracao, nao atualizacao.
    static final long MIN_APK_BYTES = 100_000L;
    static final long MAX_APK_BYTES = 50L * 1024 * 1024;
    static final long MAX_MANIFEST_BYTES = 64L * 1024;

    /** Janela para a versao nova provar health apos instalar. */
    static final long HEALTH_WINDOW_MS = 10L * 60L * 1000L;
    /** Verificacao ao ligar no maximo uma vez por janela. */
    static final long BOOT_CHECK_MIN_INTERVAL_MS = 6L * 60L * 60L * 1000L;

    private static final Pattern TAG_PATTERN =
            Pattern.compile("^launcher-build-([0-9]{1,9})$");
    private static final Pattern SHA256_PATTERN =
            Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern TAG_FIELD = Pattern.compile(
            "\"tag_name\"\\s*:\\s*\"([^\"]*)\"");

    private LauncherUpdate() {}

    /** Oferta validada a partir da release + manifesto. */
    static final class Offer {
        final int versionCode;
        final String versionName;
        final String tag;
        final String apkUrl;
        final long apkBytes;
        final String sha256;

        Offer(int versionCode, String versionName, String tag,
                String apkUrl, long apkBytes, String sha256) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.tag = tag;
            this.apkUrl = apkUrl;
            this.apkBytes = apkBytes;
            this.sha256 = sha256;
        }
    }

    /** Resultado: oferta valida ou motivo exato da recusa. */
    static final class Result {
        final Offer offer;
        final String error;
        /** URL do manifesto a baixar (antes de validar a oferta). */
        final String manifestUrl;
        final int manifestVersionCode;
        final String manifestTag;
        final String manifestApkUrl;
        final long manifestApkBytes;
        final String manifestDigest;

        private Result(Offer offer, String error, String manifestUrl,
                int code, String tag, String apkUrl, long bytes,
                String digest) {
            this.offer = offer;
            this.error = error;
            this.manifestUrl = manifestUrl;
            this.manifestVersionCode = code;
            this.manifestTag = tag;
            this.manifestApkUrl = apkUrl;
            this.manifestApkBytes = bytes;
            this.manifestDigest = digest;
        }

        static Result rejected(String error) {
            return new Result(null, error, null, 0, null, null, 0, null);
        }

        static Result needsManifest(String manifestUrl, int code,
                String tag, String apkUrl, long bytes, String digest) {
            return new Result(null, null, manifestUrl, code, tag,
                    apkUrl, bytes, digest);
        }

        static Result ok(Offer offer) {
            return new Result(offer, null, null, offer.versionCode,
                    offer.tag, offer.apkUrl, offer.apkBytes, offer.sha256);
        }
    }

    static int parseBuildFromTag(String tag) {
        if (tag == null) return 0;
        Matcher m = TAG_PATTERN.matcher(tag.trim());
        if (!m.matches()) return 0;
        try {
            int build = Integer.parseInt(m.group(1));
            return build > 0 ? build : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String expectedApkUrl(String tag) {
        return "https://github.com/" + REPO + "/releases/download/"
                + tag + "/" + APK_ASSET;
    }

    static String expectedManifestUrl(String tag) {
        return "https://github.com/" + REPO + "/releases/download/"
                + tag + "/" + MANIFEST_ASSET;
    }

    /**
     * Da lista de releases, escolhe a `launcher-build-NNN` publicada
     * (nem draft nem prerelease) de maior versionCode e valida os
     * assets. Se a de maior build estiver malformada, recusa
     * declarando o motivo — nunca cai em silencio para uma antiga.
     * Retorna needsManifest: a oferta so fecha depois do manifesto.
     */
    static Result parseLatestRelease(String json) {
        if (json == null || json.trim().isEmpty()
                || json.trim().charAt(0) != '[') {
            return Result.rejected(
                    "resposta do GitHub não é uma lista de releases válida");
        }
        Matcher tags = TAG_FIELD.matcher(json);
        int bestBuild = 0;
        int bestStart = -1;
        int bestEnd = json.length();
        String bestTag = null;
        while (tags.find()) {
            String tag = tags.group(1);
            int build = parseBuildFromTag(tag);
            if (build <= 0) continue;
            if (bestStart >= 0 && bestEnd == json.length()) {
                // Segmento da melhor ate aqui termina nesta tag so se
                // ela for a proxima release depois da melhor; o
                // recorte final abaixo usa a proxima tag qualquer.
            }
            if (build > bestBuild) {
                bestBuild = build;
                bestTag = tag;
                bestStart = tags.start();
                bestEnd = json.length();
            }
        }
        if (bestTag == null) {
            return Result.rejected("nenhuma release launcher-build-NNN "
                    + "publicada nas releases recentes do GitHub");
        }
        // Segmento = da tag escolhida ate a proxima tag_name (proxima
        // release) ou o fim. Assets/autor nao tem tag_name.
        Matcher next = TAG_FIELD.matcher(json);
        next.region(bestStart + 1, json.length());
        if (next.find()) bestEnd = next.start();
        String segment = json.substring(bestStart, bestEnd);

        if (boolField(segment, "draft")) {
            return Result.rejected(
                    "release " + bestTag + " é rascunho (draft)");
        }
        if (boolField(segment, "prerelease")) {
            return Result.rejected(
                    "release " + bestTag + " é prerelease");
        }
        String apkBlock = assetBlock(segment, APK_ASSET);
        if (apkBlock == null) {
            return Result.rejected(
                    "release " + bestTag + " sem asset " + APK_ASSET);
        }
        String manifestBlock = assetBlock(segment, MANIFEST_ASSET);
        if (manifestBlock == null) {
            return Result.rejected("release " + bestTag + " sem asset "
                    + MANIFEST_ASSET + " (manifesto obrigatório)");
        }
        String apkUrl = stringField(apkBlock, "browser_download_url");
        if (!expectedApkUrl(bestTag).equals(apkUrl)) {
            return Result.rejected(
                    "URL do APK fora do padrão esperado: \"" + apkUrl + "\"");
        }
        String manifestUrl =
                stringField(manifestBlock, "browser_download_url");
        if (!expectedManifestUrl(bestTag).equals(manifestUrl)) {
            return Result.rejected("URL do manifesto fora do padrão "
                    + "esperado: \"" + manifestUrl + "\"");
        }
        long bytes = longField(apkBlock, "size");
        if (bytes < MIN_APK_BYTES || bytes > MAX_APK_BYTES) {
            return Result.rejected("tamanho do APK implausível na "
                    + "release " + bestTag + ": " + bytes + " bytes");
        }
        long manifestBytes = longField(manifestBlock, "size");
        if (manifestBytes <= 0 || manifestBytes > MAX_MANIFEST_BYTES) {
            return Result.rejected("tamanho do manifesto implausível "
                    + "na release " + bestTag + ": " + manifestBytes
                    + " bytes");
        }
        String digest = stringField(apkBlock, "digest");
        String sha = null;
        if (digest != null && digest.startsWith("sha256:")
                && SHA256_PATTERN.matcher(
                        digest.substring("sha256:".length())).matches()) {
            sha = digest.substring("sha256:".length()).toLowerCase();
        }
        if (sha == null) {
            // Sem digest nao instala: tamanho sozinho nao prova o APK.
            return Result.rejected("release " + bestTag
                    + " sem digest sha256 do APK; atualização recusada");
        }
        return Result.needsManifest(manifestUrl, bestBuild, bestTag,
                apkUrl, bytes, sha);
    }

    /**
     * Fecha a oferta com o manifesto baixado: pacote, versionCode
     * igual ao da tag, sha256 igual ao digest do GitHub e URL
     * canonica. Qualquer divergencia recusa com o motivo exato.
     */
    static Result validateManifest(Result pending, String manifestJson) {
        if (pending == null || pending.manifestUrl == null) {
            return Result.rejected("oferta sem manifesto pendente");
        }
        if (manifestJson == null || manifestJson.trim().isEmpty()) {
            return Result.rejected("manifesto de atualização vazio");
        }
        String pkg = stringField(manifestJson, "package");
        if (!PACKAGE.equals(pkg)) {
            return Result.rejected("manifesto é de outro pacote (\""
                    + pkg + "\"), não " + PACKAGE);
        }
        long code = longField(manifestJson, "versionCode");
        if (code != pending.manifestVersionCode) {
            return Result.rejected("manifesto anuncia versionCode "
                    + code + ", mas a tag " + pending.manifestTag
                    + " é o build " + pending.manifestVersionCode);
        }
        String sha = stringField(manifestJson, "sha256");
        if (sha == null || !SHA256_PATTERN.matcher(sha).matches()) {
            return Result.rejected(
                    "manifesto sem sha256 válido: \"" + sha + "\"");
        }
        if (!sha.equalsIgnoreCase(pending.manifestDigest)) {
            return Result.rejected("sha256 do manifesto " + sha
                    + " difere do digest da release "
                    + pending.manifestDigest);
        }
        String url = stringField(manifestJson, "url");
        if (!pending.manifestApkUrl.equals(url)) {
            return Result.rejected("url do manifesto fora do padrão "
                    + "esperado: \"" + url + "\"");
        }
        String name = stringField(manifestJson, "versionName");
        if (name == null || name.trim().isEmpty()
                || name.length() > 32) {
            return Result.rejected(
                    "manifesto sem versionName válido: \"" + name + "\"");
        }
        return Result.ok(new Offer(pending.manifestVersionCode,
                name.trim(), pending.manifestTag, pending.manifestApkUrl,
                pending.manifestApkBytes, sha.toLowerCase()));
    }

    static boolean isNewer(Offer offer, int currentVersionCode) {
        return offer != null && offer.versionCode > currentVersionCode;
    }

    /**
     * Confere o arquivo baixado contra a oferta. Null = confere;
     * senao o motivo exato (tamanho ou hash).
     */
    static String verifyDownload(Offer offer, long downloadedBytes,
            String downloadedSha256) {
        if (offer == null) return "sem oferta de atualização";
        if (downloadedBytes != offer.apkBytes) {
            return "tamanho baixado " + downloadedBytes
                    + " bytes difere do anunciado " + offer.apkBytes
                    + " bytes";
        }
        if (downloadedSha256 == null) {
            return "não foi possível calcular o SHA-256 do download";
        }
        if (!offer.sha256.equalsIgnoreCase(downloadedSha256)) {
            return "SHA-256 baixado " + downloadedSha256
                    + " difere do manifesto " + offer.sha256;
        }
        return null;
    }

    /**
     * Identidade do APK baixado antes de instalar: mesmo pacote,
     * versionCode exatamente o ofertado e maior que o instalado
     * (downgrade recusado) e mesma assinatura do instalado.
     * Certificados entram como SHA-256 hex do certificado.
     * Null = confere; senao o motivo exato.
     */
    static String verifyIdentity(Offer offer, String apkPackage,
            int apkVersionCode, String apkCertSha256,
            int currentVersionCode, String currentCertSha256) {
        if (offer == null) return "sem oferta de atualização";
        if (!PACKAGE.equals(apkPackage)) {
            return "APK baixado é de outro pacote (" + apkPackage
                    + "), não " + PACKAGE;
        }
        if (apkVersionCode != offer.versionCode) {
            return "APK baixado é versionCode " + apkVersionCode
                    + ", mas a release anunciava " + offer.versionCode;
        }
        if (apkVersionCode <= currentVersionCode) {
            return "downgrade recusado: APK é versionCode "
                    + apkVersionCode + " e o instalado já é "
                    + currentVersionCode;
        }
        return verifySignature(apkCertSha256, currentCertSha256);
    }

    /** Assinatura diferente da instalada recusa, sempre. */
    static String verifySignature(String apkCertSha256,
            String currentCertSha256) {
        if (currentCertSha256 == null || currentCertSha256.isEmpty()) {
            return "não foi possível ler a assinatura do Launcher "
                    + "instalado; atualização recusada";
        }
        if (apkCertSha256 == null || apkCertSha256.isEmpty()) {
            return "APK baixado sem assinatura legível; "
                    + "atualização recusada";
        }
        if (!currentCertSha256.equalsIgnoreCase(apkCertSha256)) {
            return "assinatura do APK baixado difere da assinatura "
                    + "do Launcher instalado; atualização recusada";
        }
        return null;
    }

    /**
     * Instalar sozinha (sem toque) so em modo dono ou com
     * credencial maintenance viva E como Device Owner, quando a
     * instalacao e silenciosa e nao tira video da tela. Sem Device
     * Owner o Android pediria confirmacao na tela: nesse caso so
     * avisa na Home e o botao (um OK) instala. Cliente nunca
     * instala sozinho.
     */
    static boolean autoInstallAllowed(boolean ownerMode,
            boolean maintenanceLive, boolean deviceOwner,
            boolean newerAvailable) {
        return newerAvailable && deviceOwner
                && (ownerMode || maintenanceLive);
    }

    static boolean bootCheckDue(long lastCheckMs, long nowMs) {
        return lastCheckMs <= 0L
                || nowMs - lastCheckMs >= BOOT_CHECK_MIN_INTERVAL_MS;
    }

    // Health pos-atualizacao e rollback.
    static final int HEALTH_NONE = 0;
    static final int HEALTH_WAIT = 1;
    static final int HEALTH_CONFIRMED = 2;
    static final int HEALTH_OFFER_ROLLBACK = 3;

    /**
     * Depois de instalar, a versao nova tem que provar health
     * (Home criada + servidor LAN de pe) dentro da janela. Provou:
     * confirma e limpa o pendente. Nao provou e a janela venceu (ou
     * a versao instalada nao e a esperada): declara e oferece a
     * volta ao APK anterior guardado. Nunca fecha a rota de dono:
     * rollback e oferta na tela, nao acao silenciosa.
     */
    static int healthDecision(int pendingToVersionCode,
            int currentVersionCode, boolean healthOk,
            long installedAtMs, long nowMs) {
        if (pendingToVersionCode <= 0) return HEALTH_NONE;
        if (currentVersionCode != pendingToVersionCode) {
            // Instalacao nao pegou (ou voltou): oferece a volta so
            // se a janela ja venceu, senao ainda pode estar no meio.
            return nowMs - installedAtMs >= HEALTH_WINDOW_MS
                    ? HEALTH_OFFER_ROLLBACK : HEALTH_WAIT;
        }
        if (healthOk) return HEALTH_CONFIRMED;
        return nowMs - installedAtMs >= HEALTH_WINDOW_MS
                ? HEALTH_OFFER_ROLLBACK : HEALTH_WAIT;
    }

    /** Rotulo do botao visivel na Home (controle fisico alcanca). */
    static String buttonLabel(Offer offer, int currentVersionCode,
            boolean busy) {
        if (busy) return "Atualização automática…";
        if (isNewer(offer, currentVersionCode)) {
            return "⬆ Atualização automática " + offer.versionName;
        }
        return "Atualização automática";
    }

    /** Estado declarado: atual, disponivel e o que o toque faz. */
    static String statusLabel(Offer offer, int currentVersionCode,
            String currentVersionName) {
        if (offer == null) {
            return "Atualização automática: ainda não verificado "
                    + "(instalado: " + currentVersionName + ", build "
                    + currentVersionCode + ").";
        }
        if (isNewer(offer, currentVersionCode)) {
            return "Atualização disponível: Launcher "
                    + offer.versionName + " (build " + offer.versionCode
                    + "); instalado: " + currentVersionName + " (build "
                    + currentVersionCode + "). Um OK no botão "
                    + "Atualização automática baixa, confere assinatura "
                    + "e SHA-256 e instala.";
        }
        return "Launcher " + currentVersionName + " (build "
                + currentVersionCode + ") já é o mais novo (release "
                + "mais recente: build " + offer.versionCode + ").";
    }

    static String apkFileName(Offer offer) {
        return "jarvis-launcher-build-" + offer.versionCode + ".apk";
    }

    static String previousFileName(int versionCode) {
        return "jarvis-launcher-previous-" + versionCode + ".apk";
    }

    // ---- parse por campos nomeados (fail-closed) ----

    /**
     * Bloco do asset com esse nome dentro do segmento da release:
     * do `"name": "<asset>"` ate o proximo `"name":` de asset ou o
     * fim do segmento. Os campos usados (browser_download_url,
     * size, digest) vivem dentro do objeto do asset.
     */
    private static String assetBlock(String segment, String assetName) {
        Pattern nameField = Pattern.compile(
                "\"name\"\\s*:\\s*\"" + Pattern.quote(assetName) + "\"");
        Matcher m = nameField.matcher(segment);
        if (!m.find()) return null;
        int start = m.start();
        Matcher nextName = Pattern.compile("\"name\"\\s*:")
                .matcher(segment);
        nextName.region(m.end(), segment.length());
        int end = nextName.find() ? nextName.start() : segment.length();
        return segment.substring(start, end);
    }

    private static String stringField(String json, String field) {
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]*)\"")
                .matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static long longField(String json, String field) {
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?[0-9]+)")
                .matcher(json);
        if (!m.find()) return -1L;
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static boolean boolField(String json, String field) {
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*(true|false)")
                .matcher(json);
        return m.find() && "true".equals(m.group(1));
    }
}
