# TKP Cast (`com.tkpverse.cast`)

Micro-app Android de un solo propósito para transmitir la pantalla del teléfono hacia **TKP Live** (LiveKit) usando el puente efímero de un solo uso de `tkpverse.com`.

- **Solo video de pantalla** (`H.264`, máx. `1280×720` respetando la relación de aspecto del teléfono, `30 FPS`, `simulcast = false`, `maxBitrate = 2.5 Mbps`). Sin cámara, micrófono ni audio.
- **Sin persistencia de credenciales:** el código y el token JWT viven solo en memoria RAM mientras se inicia la transmisión y nunca se guardan en `SharedPreferences` ni en logs.
- **Cierre limpio:** al pulsar **Detener**, al revocarse `MediaProjection` o si el servidor expulsa/desconecta al participante del slot, detiene la captura, cierra la sala, apaga el servicio y vuelve al inicio sin reconectar automáticamente.

## Instalación del APK en Android (orígenes desconocidos)

1. Descarga el APK (`app-release.apk` o `app-debug.apk`) en tu teléfono.
2. Ábrelo desde **Archivos** o la barra de descargas.
3. Si Android lo solicita, toca **Configuración** y habilita **Instalar apps desconocidas** para el navegador o explorador de archivos desde el que abres el APK.
4. Confirma la instalación y abre **TKP Cast** (o toca **Compartir pantalla (TKP Cast)** desde una sala en `tkpverse.com`).
5. Cuando transmitas en **Android 14+**, el sistema puede permitirte elegir **Una sola app** o **Toda la pantalla**.

## Exclusión de batería recomendada

Para evitar que el sistema corte el servicio en segundo plano durante un torneo o partida:

- **Xiaomi / Redmi / POCO (HyperOS / MIUI):**
  *Ajustes → Apps → Administrar apps → TKP Cast → Ahorro de batería → **Sin restricciones*** (y activa *Inicio automático* si aparece).
- **Samsung (One UI):**
  *Ajustes → Aplicaciones → TKP Cast → Batería → **Sin restricciones*** (y asegúrate de que no esté en *Apps en suspensión profunda*).
- **Otros Android:**
  *Ajustes → Apps → TKP Cast → Batería → **Sin restricciones***.

## Secretos de GitHub Actions (CI/CD)

El workflow [`.github/workflows/build.yml`](.github/workflows/build.yml) compila:
- **`assembleDebug`** en cada `push` a `main` (sube el APK como artefacto `tkp-cast-debug-apk`).
- **`assembleRelease`** firmado en cada tag `v*` o ejecución manual (`workflow_dispatch`), con `versionCode = github.run_number` (sube el artefacto `tkp-cast-release-apk` y, en tags `v*`, adjunta el APK al GitHub Release).

Configura estos **4 secretos** en *Settings → Secrets and variables → Actions*:

| Secreto | Descripción |
| :--- | :--- |
| `ANDROID_KEYSTORE_B64` | Contenido del keystore (`.jks` / `.keystore`) codificado en Base64 en una sola línea. |
| `KEY_ALIAS` | Alias de la llave privada dentro del keystore. |
| `KEY_PASSWORD` | Contraseña de la llave privada. |
| `STORE_PASSWORD` | Contraseña del keystore. |

Para generar `ANDROID_KEYSTORE_B64` en PowerShell (sin subir nunca el `.jks` al repositorio):

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("ruta\a\tkp-cast-release.jks"))
```

## Notas del Gradle Wrapper local

Este proyecto incluye `gradle/wrapper/gradle-wrapper.properties` fijado a Gradle `8.11.1` (compatible con AGP `8.9.0`, Kotlin `2.1.0`, JDK `17` y `compileSdk`/`targetSdk = 35`). En este equipo no había JDK ni Gradle instalados al crear el proyecto, por lo que no se generó un `gradle-wrapper.jar` binario localmente; el workflow de GitHub Actions instala Gradle `8.11.1` automáticamente (`gradle/actions/setup-gradle@v4`). Si deseas tener los scripts `./gradlew` locales en tu máquina, ejecuta una sola vez `gradle wrapper` teniendo JDK 17 y Gradle 8.11.1 instalados.
