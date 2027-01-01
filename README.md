# TKP Cast (`com.tkpverse.cast`)

Micro-app Android para transmitir pantalla o narrar partidas en cabina hacia **TKP Live** (LiveKit) usando el puente efímero de un solo uso de `tkpverse.com`.

## Modos soportados

- **Jugador (`player`) — flujo original intacto:** solo video de pantalla (`H.264`, máx. `1280×720` respetando relación de aspecto, `30 FPS`, `simulcast = false`, `maxBitrate = 2.5 Mbps`). Sin cámara, micrófono ni audio (`autoSubscribe = false`, `foregroundServiceType = mediaProjection`).
- **Caster (`caster`):** cámara inicial `1280×720 @ 30 FPS` (`H.264`, `simulcast = false`, `maxBitrate = 1.4 Mbps`) + micrófono (`AEC` / `NS` / `AGC`, `64 kbps`), cambio de cámara frontal/trasera en vivo, visualización del feed principal del juego con control de volumen local y enrutamiento prioritario para audífonos con cable / USB-C / Bluetooth (`foregroundServiceType = camera|microphone`, sin `MediaProjection`).
- **Co-Caster (`co_caster`):** únicamente micrófono (`AEC` / `NS` / `AGC`, `64 kbps`), visualización del feed principal del juego con control de volumen local y enrutamiento prioritario para audífonos (`foregroundServiceType = microphone`, sin video ni `MediaProjection`).

- **Sin persistencia de credenciales:** el código y el token JWT viven solo en memoria RAM mientras se inicia la transmisión y nunca se guardan en `SharedPreferences` ni en logs.
- **Cierre limpio:** al pulsar **Detener / Desconectar**, al revocarse `MediaProjection` o si el servidor expulsa/desconecta al participante del slot, detiene la captura, cierra la sala, restaura el `AudioManager`, apaga el servicio y vuelve al inicio sin reconectar automáticamente.

## Contrato con TKPverse / OBS (Fase 1)

El endpoint `POST https://tkpverse.com/api/livekit/cast-exchange` **no cambia su request** (`{"code": "<codigo>"}`) para no romper validaciones estrictas existentes.

### Deep link opcional
- Compatibilidad existente: `tkpcast://join?code=<codigo>`
- Preselección de modo opcional: `tkpcast://join?code=<codigo>&mode=player|caster|co_caster`

### Nombres de pista publicados en LiveKit
| Modo | Pista de video | Pista de audio | `Track.Source` |
| :--- | :--- | :--- | :--- |
| Jugador (`player`) | `screen_share` | *(ninguna)* | `SCREEN_SHARE` |
| Caster (`caster`) | `caster_camera` | `caster_mic` | `CAMERA` / `MICROPHONE` |
| Co-Caster (`co_caster`) | *(ninguna)* | `co_caster_mic` | `MICROPHONE` |

### Recomendación para el backend al generar el token LiveKit
Si `cast-exchange` desea diferenciar roles explícitamente para TKPverse web / OBS, puede devolver opcionalmente `role`, `mode` y `metadata` en la respuesta JSON (la app los lee sin fallar si están ausentes) y emitir el JWT de LiveKit con:
- **Jugador:** `canPublishSources: ["screen_share"]`, `metadata: '{"role":"player"}'`
- **Caster:** `canSubscribe: true`, `canPublishSources: ["camera","microphone"]`, `metadata: '{"role":"caster"}'`
- **Co-Caster:** `canSubscribe: true`, `canPublishSources: ["microphone"]`, `metadata: '{"role":"co_caster"}'`

> Nota: `canSubscribe: true` es necesario en los tokens de Caster y Co-Caster para que la cabina reciba el video y el audio principal de la partida.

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
