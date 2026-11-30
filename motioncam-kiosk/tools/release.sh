#!/usr/bin/env bash
# One command for a release: builds the APK with YOUR keystore, writes release/update.json, and
# prints the git commands that publish both (the app's "update from the internet" reads them).
# Usage: KEYSTORE=/mnt/c/z4/z4motioncam.keystore KS_PASS=... tools/release.sh <versionCode> <versionName> ["notes"]
#   e.g.  tools/release.sh 18 1.17 "暗証番号で監視を切り替え、再起動の自動化ほか"
# The keystore must be the one the installed apps were signed with; any other key cannot update them.
# Nothing is committed or pushed here. APK_DIR=dir writes somewhere other than release/ (for a trial run).
set -euo pipefail
cd "$(dirname "$0")/.."
CODE=${1:?usage: $0 <versionCode> <versionName> [notes]}
NAME=${2:?versionName}
NOTES=${3:-}
[ -n "${KEYSTORE:-}" ] && [ -s "$KEYSTORE" ] || { echo "KEYSTORE=（鍵ファイルのパス）を指定してください。更新に使う鍵は、今入っているアプリと同じものです" >&2; exit 1; }
[ -n "${KS_PASS:-}" ] || { echo "KS_PASS=（鍵のパスワード）を指定してください" >&2; exit 1; }
DIR=${APK_DIR:-release}
mkdir -p "$DIR"
APK="$DIR/motioncam-kiosk-$NAME.apk"
APK_NAME="$APK" VERSION_CODE="$CODE" VERSION_NAME="$NAME" ./build-apk.sh
./make-update-manifest.sh "$APK" "$CODE" "$NAME" "$NOTES"
echo
echo "できました: $APK と $DIR/update.json"
echo "公開するには（古い APK は残して構いません）:"
echo "  git add $APK $DIR/update.json && git commit -m 'Release $NAME' && git push"
