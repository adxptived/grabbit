#!/usr/bin/env bash
# Однократная смена ключа подписи Grabbit (S1). Запускать ЛОКАЛЬНО, на своём компьютере.
#
#   signing/rotate-key.sh /путь/к/старому/ytloader.jks
#
# 1) создаёт новый ключ grabbit-release.jks (вне репозитория, в ~/grabbit-signing/);
# 2) создаёт историю ключей signing/rotation.lineage (старый → новый), её можно коммитить —
#    в ней только сертификаты и подпись старого ключа, без закрытых ключей;
# 3) печатает, что положить в секреты GitHub.
# Нужны keytool (JDK 17+) и apksigner (Android SDK build-tools 30+).
set -euo pipefail
OLD=${1:?"укажите путь к старому ключу: signing/rotate-key.sh /путь/ytloader.jks"}
OLD_ALIAS=${OLD_ALIAS:-ytloader}
NEW_DIR=${NEW_DIR:-$HOME/grabbit-signing}
NEW=$NEW_DIR/grabbit-release.jks
NEW_ALIAS=${NEW_ALIAS:-grabbit}
APKSIGNER=${APKSIGNER:-$(ls -d "${ANDROID_HOME:?задайте ANDROID_HOME}"/build-tools/*/ | sort -V | tail -1)apksigner}
cd "$(dirname "$0")/.."

[ -f "$NEW" ] && { echo "Ключ $NEW уже есть — удалите его или задайте NEW_DIR"; exit 1; }
mkdir -p "$NEW_DIR" && chmod 700 "$NEW_DIR"

read -r -s -p "Пароль СТАРОГО ключа: " OLD_PASS; echo
read -r -s -p "Пароль НОВОГО ключа (не короче 12 символов): " NEW_PASS; echo
[ ${#NEW_PASS} -ge 12 ] || { echo "Слишком короткий пароль"; exit 1; }
export OLD_PASS NEW_PASS

keytool -genkeypair -keystore "$NEW" -storetype PKCS12 -alias "$NEW_ALIAS" \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Grabbit" \
  -storepass:env NEW_PASS -keypass:env NEW_PASS

"$APKSIGNER" rotate --out signing/rotation.lineage \
  --old-signer --ks "$OLD" --ks-key-alias "$OLD_ALIAS" --ks-pass env:OLD_PASS --key-pass env:OLD_PASS \
  --new-signer --ks "$NEW" --ks-key-alias "$NEW_ALIAS" --ks-pass env:NEW_PASS --key-pass env:NEW_PASS

"$APKSIGNER" lineage --in signing/rotation.lineage --print-certs | grep -E "SHA-256|Signer" || true

cat <<MSG

Готово.
  Новый ключ:      $NEW   (храните в менеджере паролей / сейфе, НЕ в репозитории)
  История ключей:  signing/rotation.lineage  (закоммитьте)

Секреты GitHub (Settings → Secrets and variables → Actions):
  KEYSTORE_BASE64   = вывод: base64 -w0 "$NEW"
  KEYSTORE_PASSWORD = пароль нового ключа
  KEY_ALIAS         = $NEW_ALIAS

Дальше — шаги 3–5 из SIGNING.md (удалить старый ключ из истории git).
MSG
