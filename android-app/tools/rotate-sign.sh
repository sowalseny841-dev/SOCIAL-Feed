#!/usr/bin/env bash
# Re-signe une APK avec rotation de clé (APK Signature Scheme v3) :
#   - Android 9 et plus : signée par la NOUVELLE clé, avec la preuve (lignée) que l'ancienne l'autorise.
#     Une fois cette version installée, le téléphone refuse toute APK signée seulement par l'ancienne clé.
#   - Android 8 et moins : signatures v1/v2 de l'ancienne clé (ces versions ne connaissent pas la rotation).
# Usage : rotate-sign.sh <apk> <ancien.jks> <alias ancien> <nouveau.p12> <alias nouveau>
# Mots de passe lus dans l'environnement (jamais en argument) : OLD_STORE_PW, OLD_KEY_PW, NEW_PW
set -euo pipefail
APK="$1" OLD_KS="$2" OLD_ALIAS="$3" NEW_KS="$4" NEW_ALIAS="$5"
: "${OLD_STORE_PW:?}" "${OLD_KEY_PW:?}" "${NEW_PW:?}"

BT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/build-tools"
SIGNER="$BT/$(ls "$BT" | sort -V | tail -1)/apksigner"
[ -x "$SIGNER" ] || { echo "apksigner introuvable"; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

"$SIGNER" rotate --out "$WORK/lineage.bin" \
  --old-signer --ks "$OLD_KS" --ks-key-alias "$OLD_ALIAS" --ks-pass env:OLD_STORE_PW --key-pass env:OLD_KEY_PW \
  --new-signer --ks "$NEW_KS" --ks-key-alias "$NEW_ALIAS" --ks-pass env:NEW_PW --key-pass env:NEW_PW

"$SIGNER" sign --in "$APK" --out "$WORK/signed.apk" --lineage "$WORK/lineage.bin" --rotation-min-sdk-version 28 \
  --ks "$OLD_KS" --ks-key-alias "$OLD_ALIAS" --ks-pass env:OLD_STORE_PW --key-pass env:OLD_KEY_PW \
  --next-signer --ks "$NEW_KS" --ks-key-alias "$NEW_ALIAS" --ks-pass env:NEW_PW --key-pass env:NEW_PW

# Vérification : la nouvelle clé doit signer l'APK pour Android 9+, et l'ancienne rester dans la lignée
NEW_SHA=$(keytool -exportcert -keystore "$NEW_KS" -storetype PKCS12 -alias "$NEW_ALIAS" -storepass:env NEW_PW \
  | sha256sum | cut -d' ' -f1)
OLD_SHA=$(keytool -exportcert -keystore "$OLD_KS" -alias "$OLD_ALIAS" -storepass:env OLD_STORE_PW \
  | sha256sum | cut -d' ' -f1)
OUT=$("$SIGNER" verify -v --print-certs --min-sdk-version 28 "$WORK/signed.apk")
echo "$OUT" | grep -q "Verified using v3 scheme (APK Signature Scheme v3): true" || { echo "v3 absente"; exit 1; }
echo "$OUT" | grep -qi "$NEW_SHA" || { echo "la nouvelle clé ne signe pas l'APK"; exit 1; }
"$SIGNER" lineage --in "$WORK/lineage.bin" --print-certs | grep -qi "$OLD_SHA" || { echo "lignée incomplète"; exit 1; }
"$SIGNER" verify --min-sdk-version 21 "$WORK/signed.apk" >/dev/null || { echo "APK refusée sur Android ancien"; exit 1; }

mv "$WORK/signed.apk" "$APK"
echo "Rotation OK : Android 9+ signé par la nouvelle clé ${NEW_SHA:0:16}…, ancienne clé ${OLD_SHA:0:16}… dans la lignée"
