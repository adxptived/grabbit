#!/usr/bin/env bash
# Переподписывает release APK новым ключом вместе с историей ключей (signing/rotation.lineage).
# Android 9+ (APK Signature Scheme v3) по этой истории принимает обновление поверх версий,
# подписанных старым ключом. Как создать историю — SIGNING.md.
set -euo pipefail
LINEAGE=signing/rotation.lineage
APKSIGNER=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)apksigner
ALIAS=${KEY_ALIAS:-ytloader}
export KEY_PASS=${KEY_PASSWORD:-$KEYSTORE_PASSWORD}
shopt -s nullglob
apks=(app/build/outputs/apk/release/*.apk)
[ ${#apks[@]} -gt 0 ] || { echo "::error::Нет release APK для переподписи"; exit 1; }
for f in "${apks[@]}"; do
  "$APKSIGNER" sign --ks "$KEYSTORE_FILE" --ks-key-alias "$ALIAS" \
    --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEY_PASS \
    --lineage "$LINEAGE" --rotation-min-sdk-version 28 \
    --in "$f" --out "$f.rotated"
  mv "$f.rotated" "$f"
  rm -f "$f.idsig"
  "$APKSIGNER" verify --min-sdk-version 24 "$f"
done
"$APKSIGNER" verify --print-certs -v "${apks[0]}" | grep -E "Verified using|Number of signers|certificate SHA-256" | head -12
echo "::notice::APK переподписаны с историей ключей ($LINEAGE)"
