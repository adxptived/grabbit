#!/usr/bin/env bash
# Сверяет разрешения собранного APK с эталоном app/permissions.txt.
set -euo pipefail
APK=$(ls app/build/outputs/apk/release/*universal*.apk | head -1)
AAPT2=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)aapt2
"$AAPT2" dump permissions "$APK" | grep -oP "uses-permission: name='\K[^']+" | sort -u > actual.txt
grep -v '^#' app/permissions.txt | sed '/^\s*$/d' | sort -u > expected.txt
if diff -q expected.txt actual.txt >/dev/null; then
  echo "::notice::Разрешения APK совпадают с эталоном ($(wc -l < actual.txt) шт.)"
  exit 0
fi
comm -23 expected.txt actual.txt | while read -r p; do echo "::error::Пропало разрешение: $p — приложение может падать при запуске. Верните его в AndroidManifest.xml или уберите из app/permissions.txt"; done
comm -13 expected.txt actual.txt | while read -r p; do echo "::error::Новое разрешение: $p — если так и задумано, добавьте его в app/permissions.txt"; done
exit 1
