#!/usr/bin/env bash
# Publica a release que o botão "Atualização automática" do
# Launcher consome (31/12/2026): tag launcher-build-<versionCode>
# com jarvis-launcher.apk + jarvis-launcher-update.json
# (manifesto: package, versionCode, versionName, sha256, url).
#
# Por que daqui e não do CI: a chave de assinatura do Launcher
# vive fora do repo (~/workspace/.signing na VM). APK assinado
# com outra chave é recusado pelo Launcher instalado — por
# desenho. Publicar exige gh autenticado na conta dona do repo
# (VM/Termux); nenhum token passa pelo chat nem pelo repo.
#
# Uso: publish-launcher-release.sh [--dry-run]
set -euo pipefail
cd "$(dirname "$0")/../launcher"

DRY_RUN=0
[ "${1:-}" = "--dry-run" ] && DRY_RUN=1

VERSION_CODE="$(grep -o -- '--version-code [0-9]*' build.sh | grep -o '[0-9]*')"
VERSION_NAME="$(grep -o -- '--version-name [0-9.]*' build.sh | grep -o '[0-9.]*$')"
TAG="launcher-build-${VERSION_CODE}"
REPO="TheDrack/Jarvis_Xerife"
APK="jarvis-launcher.apk"
MANIFEST="jarvis-launcher-update.json"

[ -f "$APK" ] || { echo "APK não encontrado: rode build.sh antes" >&2; exit 1; }

SHA256="$(sha256sum "$APK" | cut -d' ' -f1)"
cat > "$MANIFEST" <<JSON
{"package":"com.thedrackjesus.jarvislauncher","versionCode":${VERSION_CODE},"versionName":"${VERSION_NAME}","sha256":"${SHA256}","url":"https://github.com/${REPO}/releases/download/${TAG}/${APK}"}
JSON
echo "tag=${TAG} versionName=${VERSION_NAME} sha256=${SHA256}"
cat "$MANIFEST"

if [ "$DRY_RUN" = "1" ]; then
  echo "dry-run: nada publicado"
  exit 0
fi

command -v gh >/dev/null || {
  echo "gh não encontrado: instale/autentique o GitHub CLI onde a chave de assinatura vive" >&2
  exit 1
}
if gh release view "$TAG" --repo "$REPO" >/dev/null 2>&1; then
  echo "release ${TAG} já existe: suba o versionCode em build.sh em vez de republicar" >&2
  exit 1
fi
gh release create "$TAG" "$APK" "$MANIFEST" \
  --repo "$REPO" \
  --title "Jarvis Launcher ${VERSION_NAME} (build ${VERSION_CODE})" \
  --notes "Atualização automática do Launcher do projetor: o botão na Home verifica, baixa, confere SHA-256/assinatura e instala. sha256=${SHA256}"
echo "publicada: https://github.com/${REPO}/releases/tag/${TAG}"
