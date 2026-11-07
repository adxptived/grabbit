# Подпись Grabbit

С версии 5.7.1 в репозитории **нет** ключа подписи, а в `app/build.gradle.kts` — паролей по умолчанию.

| Сборка | Чем подписывается | Application ID |
| --- | --- | --- |
| release | ключом из окружения `KEYSTORE_FILE` + `KEYSTORE_PASSWORD` (в CI — из секретов) | `com.ytloader.app` |
| debug | стандартным debug-ключом Android SDK (`~/.android/debug.keystore`) | `com.ytloader.app.debug` — ставится рядом с релизной |

Без ключа `assembleRelease` останавливается с ошибкой «Нет ключа подписи релиза». CI проверяет это отдельным шагом,
а также падает, если в репозиторий снова попадёт файл `*.jks` / `*.keystore` / `*.p12`.

## Почему старый ключ нужно сменить

Файл `keystore/ytloader.jks` и пароль к нему лежали в репозитории. Любой, у кого была копия кода, может подписать
APK, который Android примет как обновление Grabbit. Проверка SHA-256 в приложении от этого не защищает.
**Старый ключ считаем скомпрометированным.**

## Смена ключа — один раз

1. **Новый ключ и история ключей** (локально, нужен старый `ytloader.jks`):

   ```bash
   export ANDROID_HOME=~/Android/Sdk
   signing/rotate-key.sh /путь/к/ytloader.jks
   ```

   Скрипт создаст `~/grabbit-signing/grabbit-release.jks` (вне репозитория) и `signing/rotation.lineage` —
   историю «старый ключ → новый», подписанную старым ключом. В ней нет закрытых ключей, её нужно закоммитить.

2. **Секреты GitHub** (Settings → Secrets and variables → Actions):
   - `KEYSTORE_BASE64` — `base64 -w0 ~/grabbit-signing/grabbit-release.jks`
   - `KEYSTORE_PASSWORD` — пароль нового ключа
   - `KEY_ALIAS` — `grabbit` (алиас нового ключа)

   После этого локальную копию нового ключа храните только в менеджере паролей/сейфе.

3. **Удалить старый ключ из истории git** (переписывает историю — предупредите всех, кто клонировал репозиторий):

   ```bash
   pip install git-filter-repo
   git filter-repo --invert-paths --path keystore/ytloader.jks
   git push --force --all && git push --force --tags
   ```

   Затем попросите GitHub Support очистить кэш старых коммитов (или пересоздайте репозиторий), а все копии
   репозитория — переклонировать.

4. **Ротация при сборке.** Когда в репозитории есть `signing/rotation.lineage`, CI после сборки переподписывает
   APK (`.github/scripts/apply_lineage.sh`): APK Signature Scheme v3 с историей ключей и
   `--rotation-min-sdk-version 28`.
   - **Android 9 и новее** — обновление ставится поверх старой версии, данные сохраняются.
   - **Android 7–8** (minSdk 24) — APK подписан уже новым ключом, поэтому старую версию нужно удалить и поставить
     новую (история загрузок и настройки при этом сбросятся). Напишите об этом в заметках к релизу.

5. Проверка готового APK:

   ```bash
   apksigner verify --print-certs -v Grabbit-5.x-arm64-v8a.apk
   ```

   Должны быть «Verified using v3 scheme: true» и сертификат нового ключа.

## Локальная release-сборка

```bash
export KEYSTORE_FILE=~/grabbit-signing/grabbit-release.jks
export KEYSTORE_PASSWORD='…'
export KEY_ALIAS=grabbit
./gradlew :app:assembleRelease
```
