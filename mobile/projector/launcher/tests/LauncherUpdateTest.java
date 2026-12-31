package com.thedrackjesus.jarvislauncher;

/** Testes JVM puros da atualizacao automatica do Launcher. */
public final class LauncherUpdateTest {
    private static final String SHA =
            "0123456789abcdef0123456789abcdef"
                    + "0123456789abcdef0123456789abcdef";
    private static final String OTHER_SHA =
            "fedcba9876543210fedcba9876543210"
                    + "fedcba9876543210fedcba9876543210";

    public static void main(String[] args) {
        testParseLatestPicksHighestLauncherBuild();
        testParseRejectsMalformed();
        testManifestValidation();
        testVerifyDownloadAndIdentity();
        testAutoInstallPolicy();
        testHealthDecision();
        testLabels();
        System.out.println("LauncherUpdateTest OK");
    }

    private static String release(String tag, boolean draft,
            boolean prerelease, String apkUrl, long apkBytes,
            String digest, boolean withManifest) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"tag_name\":\"").append(tag).append("\",")
                .append("\"draft\":").append(draft).append(",")
                .append("\"prerelease\":").append(prerelease).append(",")
                .append("\"assets\":[")
                .append("{\"name\":\"jarvis-launcher.apk\",")
                .append("\"browser_download_url\":\"").append(apkUrl)
                .append("\",\"size\":").append(apkBytes).append(",")
                .append("\"digest\":\"").append(digest).append("\"}");
        if (withManifest) {
            sb.append(",{\"name\":\"jarvis-launcher-update.json\",")
                    .append("\"browser_download_url\":\"")
                    .append(LauncherUpdate.expectedManifestUrl(tag))
                    .append("\",\"size\":220}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String goodRelease(int build) {
        String tag = "launcher-build-" + build;
        return release(tag, false, false,
                LauncherUpdate.expectedApkUrl(tag), 650_000L,
                "sha256:" + SHA, true);
    }

    private static String manifest(int code, String sha) {
        return "{\"package\":\"com.thedrackjesus.jarvislauncher\","
                + "\"versionCode\":" + code + ","
                + "\"versionName\":\"4.90\","
                + "\"sha256\":\"" + sha + "\","
                + "\"url\":\"" + LauncherUpdate.expectedApkUrl(
                        "launcher-build-" + code) + "\"}";
    }

    private static void testParseLatestPicksHighestLauncherBuild() {
        String json = "["
                + "{\"tag_name\":\"mobile-build-400\",\"draft\":false,"
                + "\"prerelease\":false,\"assets\":[]},"
                + goodRelease(95) + ","
                + goodRelease(97) + ","
                + goodRelease(96) + "]";
        LauncherUpdate.Result r = LauncherUpdate.parseLatestRelease(json);
        check(r.error == null, "parse ok: " + r.error);
        check(r.manifestVersionCode == 97, "maior build vence");
        check("launcher-build-97".equals(r.manifestTag), "tag");
        check(SHA.equals(r.manifestDigest), "digest");
        check(LauncherUpdate.expectedManifestUrl("launcher-build-97")
                .equals(r.manifestUrl), "url manifesto");
    }

    private static void testParseRejectsMalformed() {
        check(LauncherUpdate.parseLatestRelease("não é json").error
                != null, "lixo recusado");
        check(LauncherUpdate.parseLatestRelease("[]").error != null,
                "sem release recusado");
        String draft = "[" + release("launcher-build-95", true, false,
                LauncherUpdate.expectedApkUrl("launcher-build-95"),
                650_000L, "sha256:" + SHA, true) + "]";
        check(LauncherUpdate.parseLatestRelease(draft).error
                .contains("rascunho"), "draft recusado");
        String pre = "[" + release("launcher-build-95", false, true,
                LauncherUpdate.expectedApkUrl("launcher-build-95"),
                650_000L, "sha256:" + SHA, true) + "]";
        check(LauncherUpdate.parseLatestRelease(pre).error
                .contains("prerelease"), "prerelease recusado");
        String badUrl = "[" + release("launcher-build-95", false, false,
                "https://exemplo.invalid/jarvis-launcher.apk",
                650_000L, "sha256:" + SHA, true) + "]";
        check(LauncherUpdate.parseLatestRelease(badUrl).error
                .contains("fora do padrão"), "url fora recusada");
        String noDigest = "[" + release("launcher-build-95", false,
                false, LauncherUpdate.expectedApkUrl("launcher-build-95"),
                650_000L, "", true) + "]";
        check(LauncherUpdate.parseLatestRelease(noDigest).error
                .contains("sem digest"), "sem digest recusado");
        String noManifest = "[" + release("launcher-build-95", false,
                false, LauncherUpdate.expectedApkUrl("launcher-build-95"),
                650_000L, "sha256:" + SHA, false) + "]";
        check(LauncherUpdate.parseLatestRelease(noManifest).error
                .contains("manifesto"), "sem manifesto recusado");
        String tiny = "[" + release("launcher-build-95", false, false,
                LauncherUpdate.expectedApkUrl("launcher-build-95"),
                10L, "sha256:" + SHA, true) + "]";
        check(LauncherUpdate.parseLatestRelease(tiny).error
                .contains("implausível"), "tamanho implausível recusado");
        // Maior build malformada nao cai em silencio para a antiga.
        String mixed = "[" + goodRelease(95) + "," + noDigest
                .substring(1, noDigest.length() - 1)
                .replace("launcher-build-95", "launcher-build-99")
                + "]";
        check(LauncherUpdate.parseLatestRelease(mixed).error != null,
                "maior malformada recusa, sem fallback silencioso");
    }

    private static LauncherUpdate.Offer offer95() {
        LauncherUpdate.Result pending = LauncherUpdate.parseLatestRelease(
                "[" + goodRelease(95) + "]");
        LauncherUpdate.Result ok = LauncherUpdate.validateManifest(
                pending, manifest(95, SHA));
        check(ok.error == null, "manifesto ok: " + ok.error);
        return ok.offer;
    }

    private static void testManifestValidation() {
        LauncherUpdate.Offer offer = offer95();
        check(offer.versionCode == 95, "versionCode do manifesto");
        check("4.90".equals(offer.versionName), "versionName");
        check(SHA.equals(offer.sha256), "sha do manifesto");

        LauncherUpdate.Result pending = LauncherUpdate.parseLatestRelease(
                "[" + goodRelease(95) + "]");
        check(LauncherUpdate.validateManifest(pending,
                manifest(94, SHA)).error.contains("versionCode"),
                "versionCode divergente recusado");
        check(LauncherUpdate.validateManifest(pending,
                manifest(95, OTHER_SHA)).error.contains("difere"),
                "sha divergente do digest recusado");
        check(LauncherUpdate.validateManifest(pending,
                manifest(95, SHA).replace(
                        "com.thedrackjesus.jarvislauncher",
                        "com.outro.app")).error.contains("outro pacote"),
                "pacote divergente recusado");
        check(LauncherUpdate.validateManifest(pending,
                manifest(95, SHA).replace(
                        LauncherUpdate.expectedApkUrl("launcher-build-95"),
                        "https://exemplo.invalid/x.apk")).error
                .contains("fora do padrão"), "url divergente recusada");
    }

    private static void testVerifyDownloadAndIdentity() {
        LauncherUpdate.Offer offer = offer95();
        check(LauncherUpdate.verifyDownload(offer, 650_000L, SHA)
                == null, "download confere");
        check(LauncherUpdate.verifyDownload(offer, 1L, SHA)
                .contains("tamanho"), "tamanho errado recusado");
        check(LauncherUpdate.verifyDownload(offer, 650_000L, OTHER_SHA)
                .contains("SHA-256"), "hash errado recusado");

        String cert = OTHER_SHA;
        check(LauncherUpdate.verifyIdentity(offer,
                LauncherUpdate.PACKAGE, 95, cert, 94, cert) == null,
                "identidade confere");
        check(LauncherUpdate.verifyIdentity(offer,
                LauncherUpdate.PACKAGE, 95, cert, 95, cert)
                .contains("downgrade"), "downgrade/igual recusado");
        check(LauncherUpdate.verifyIdentity(offer,
                LauncherUpdate.PACKAGE, 95, cert, 96, cert)
                .contains("downgrade"), "downgrade recusado");
        check(LauncherUpdate.verifyIdentity(offer,
                LauncherUpdate.PACKAGE, 95, SHA, 94, cert)
                .contains("assinatura"), "assinatura diferente recusada");
        check(LauncherUpdate.verifyIdentity(offer, "com.outro.app",
                95, cert, 94, cert).contains("outro pacote"),
                "pacote diferente recusado");
        check(LauncherUpdate.verifyIdentity(offer,
                LauncherUpdate.PACKAGE, 96, cert, 94, cert)
                .contains("versionCode"), "versionCode divergente");
        check(LauncherUpdate.verifySignature(null, cert) != null,
                "sem assinatura recusado");
        check(LauncherUpdate.verifySignature(cert, null) != null,
                "sem assinatura instalada recusado");
    }

    private static void testAutoInstallPolicy() {
        // Dono/manutenção + Device Owner + novo = instala sozinho.
        check(LauncherUpdate.autoInstallAllowed(true, false, true, true),
                "dono+DO instala sozinho");
        check(LauncherUpdate.autoInstallAllowed(false, true, true, true),
                "maintenance+DO instala sozinho");
        // Cliente nunca instala sozinho.
        check(!LauncherUpdate.autoInstallAllowed(false, false, true, true),
                "cliente não instala sozinho");
        // Sem Device Owner pediria confirmação na tela: só avisa.
        check(!LauncherUpdate.autoInstallAllowed(true, false, false, true),
                "sem DO não instala sozinho (não tira vídeo da tela)");
        check(!LauncherUpdate.autoInstallAllowed(true, false, true, false),
                "sem versão nova não instala");
        check(LauncherUpdate.bootCheckDue(0L, 1_000L), "primeira verifica");
        check(!LauncherUpdate.bootCheckDue(1_000L, 2_000L),
                "janela respeitada");
        check(LauncherUpdate.bootCheckDue(1_000L,
                1_000L + LauncherUpdate.BOOT_CHECK_MIN_INTERVAL_MS),
                "janela vencida verifica");
    }

    private static void testHealthDecision() {
        long t0 = 1_000_000L;
        check(LauncherUpdate.healthDecision(0, 94, false, t0, t0)
                == LauncherUpdate.HEALTH_NONE, "sem pendente");
        check(LauncherUpdate.healthDecision(95, 95, true, t0, t0)
                == LauncherUpdate.HEALTH_CONFIRMED, "health confirma");
        check(LauncherUpdate.healthDecision(95, 95, false, t0, t0)
                == LauncherUpdate.HEALTH_WAIT, "dentro da janela espera");
        check(LauncherUpdate.healthDecision(95, 95, false, t0,
                t0 + LauncherUpdate.HEALTH_WINDOW_MS)
                == LauncherUpdate.HEALTH_OFFER_ROLLBACK,
                "sem health oferece volta");
        check(LauncherUpdate.healthDecision(95, 94, false, t0,
                t0 + LauncherUpdate.HEALTH_WINDOW_MS)
                == LauncherUpdate.HEALTH_OFFER_ROLLBACK,
                "instalação não pegou oferece volta");
    }

    private static void testLabels() {
        LauncherUpdate.Offer offer = offer95();
        check("Atualização automática".equals(
                LauncherUpdate.buttonLabel(null, 94, false)), "rótulo base");
        check(LauncherUpdate.buttonLabel(offer, 94, false)
                .contains("4.90"), "rótulo com versão nova");
        check(LauncherUpdate.buttonLabel(offer, 95, false)
                .equals("Atualização automática"), "atual sem seta");
        check(LauncherUpdate.statusLabel(offer, 94, "4.89")
                .contains("disponível"), "status disponível");
        check(LauncherUpdate.statusLabel(offer, 95, "4.90")
                .contains("mais novo"), "status atual");
        check(LauncherUpdate.isNewer(offer, 94), "novo é maior");
        check(!LauncherUpdate.isNewer(offer, 95), "igual não é novo");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
