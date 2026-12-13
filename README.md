# SonoraCast

Servidor de medios **DLNA / UPnP AV (`MediaServer:1`)** nativo para Android desarrollado en **Kotlin** y **Jetpack Compose**, diseñado para exponer tu biblioteca de música local en la red Wi-Fi doméstica y reproducirla desde clientes como **VLC**, televisores inteligentes u otros reproductores UPnP sin acceso root ni servicios en la nube.

---

## Características principales

- **Descubrimiento SSDP nativo (`239.255.255.250:1900`)**:
  - Anuncios multicast periódicos (`ssdp:alive`) y despedida ordenada (`ssdp:byebye`).
  - Respuestas unicast a peticiones `M-SEARCH` para `ssdp:all`, `upnp:rootdevice`, `MediaServer:1`, `ContentDirectory:1` y `ConnectionManager:1`.
  - Gestión automática de `WifiManager.MulticastLock` y `WifiLock` desde un `ForegroundService`.
- **Descriptores UPnP AV 1.0 / DLNA 1.50**:
  - Publicación de `/description.xml` (`DMS-1.50`) y documentos SCPD para `ContentDirectory:1` y `ConnectionManager:1`.
- **Exploración `ContentDirectory` con metadatos DIDL-Lite**:
  - Jerarquía virtual navegable: **Todas las canciones**, **Artistas**, **Álbumes** y **Géneros**.
  - Soporte para acciones SOAP `Browse` (`BrowseMetadata` y `BrowseDirectChildren`), `Search`, `GetSearchCapabilities`, `GetSortCapabilities` y `GetSystemUpdateID`.
  - Metadatos completos por pista: título, artista, álbum, género, número de pista, duración (`H:MM:SS`), tamaño, MIME/protocolInfo DLNA y carátula (`/art/{albumId}`).
- **Negociación `ConnectionManager`**:
  - Implementación de `GetProtocolInfo`, `GetCurrentConnectionIDs` y `GetCurrentConnectionInfo` para formatos `audio/mpeg`, `audio/mp4`, `audio/aac`, `audio/flac`, `audio/ogg` y `audio/wav`.
- **Servidor HTTP embebido con soporte de `Range`**:
  - Streaming de audio vía `ServerSocket` y corrutinas desde `ContentResolver` con respuestas `206 Partial Content` y `Accept-Ranges: bytes` para adelantar o retroceder pistas en VLC.
- **Interfaz Studio en Jetpack Compose (Material 3)**:
  - Estado en tiempo real (`ACTIVO` / `INACTIVO` / `STREAM`), IP local, URL del descriptor, nombre de servidor persistente con DataStore, explorador interno de biblioteca, registro en vivo de tramas SSDP/SOAP/HTTP y guía integrada para VLC.

---

## Arquitectura del proyecto

```text
app/src/main/java/com/example/
├── MainActivity.kt                        # Punto de entrada Compose (Edge-to-Edge)
├── data/
│   ├── media/
│   │   └── MediaStoreAudioScanner.kt      # Indexador local de audio vía MediaStore
│   ├── model/
│   │   ├── MediaModels.kt                 # AudioTrack, MediaNode, ServerStatus, DlnaLogEntry
│   │   └── MusicLibrary.kt                # Árbol UPnP (0 -> all_tracks, artists, albums, genres)
│   └── prefs/
│       └── ServerPreferencesRepository.kt # Persistencia DataStore (nombre, puerto, UUID)
├── dlna/
│   ├── connection/
│   │   └── ConnectionManagerHandler.kt    # Servicio UPnP ConnectionManager:1
│   ├── content/
│   │   ├── ContentDirectoryHandler.kt     # Acciones SOAP Browse / Search
│   │   └── DidlLiteBuilder.kt             # Generador de XML DIDL-Lite
│   ├── http/
│   │   └── DlnaHttpServer.kt              # Servidor HTTP/1.1 + Range streaming + SOAP router
│   ├── network/
│   │   └── NetworkAddressProvider.kt      # Resolución de IPv4 e interfaz Wi-Fi activa
│   ├── ssdp/
│   │   └── SsdpServer.kt                  # Socket multicast SSDP (NOTIFY / M-SEARCH)
│   └── xml/
│       ├── SoapParser.kt                  # Parser SOAP seguro (DocumentBuilderFactory)
│       └── UpnpDescriptors.kt             # Device Description XML y SCPDs
├── service/
│   ├── DlnaMediaService.kt                # ForegroundService (mediaPlayback) + MulticastLock
│   └── DlnaServerCoordinator.kt           # Orquestador singleton del ciclo de vida del servidor
└── ui/
    ├── MainViewModel.kt                   # Estado reactivo StateFlow y navegación de carpetas
    ├── SonoraCastScreen.kt                # Pantalla principal, biblioteca, logs y guía VLC
    └── theme/                             # Color.kt, Type.kt, Theme.kt (fuentes locales)
```

Consulta la documentación extendida en:
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Diseño de capas, concurrencia y flujo de datos.
- [`docs/UPNP_PROTOCOL.md`](docs/UPNP_PROTOCOL.md) — Endpoints HTTP, tramas SSDP/SOAP/DIDL-Lite y solución de problemas.

---

## Requisitos y permisos

- **Android**: 8.0 (API 26) o superior (`targetSdk` 36).
- **Red**: Wi-Fi local (ambos dispositivos en la misma subred LAN, sin aislamiento de clientes AP).
- **Permisos declarados** en `app/src/main/AndroidManifest.xml`:
  - `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`
  - `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `WAKE_LOCK`
  - `READ_MEDIA_AUDIO` (Android 13+) / `READ_EXTERNAL_STORAGE` (Android 8.0–12L, `maxSdkVersion="32"`)
  - `POST_NOTIFICATIONS` (Android 13+ para la notificación persistente del servicio)

---

## Compilación y pruebas

1. Clona el repositorio y ábrelo en **Android Studio** o usa el wrapper de Gradle desde la raíz:

```bash
# Compilar APK de depuración
./gradlew :app:assembleDebug

# Ejecutar las pruebas unitarias del stack DLNA/UPnP
./gradlew :app:testDebugUnitTest --tests "com.example.DlnaProtocolTest" --tests "com.example.ExampleUnitTest"
```

---

## Verificación rápida con VLC

1. Conecta el dispositivo Android con **SonoraCast** y el dispositivo cliente (PC, Smart TV u otro móvil con **VLC**) a la misma red Wi-Fi.
2. Abre **SonoraCast**, concede el permiso de lectura de audio y pulsa **Iniciar servidor DLNA**.
3. Verifica que el indicador cambie a **ACTIVO** y muestra la IP local (por ejemplo, `192.168.1.50:8200`).
4. En **VLC**, ve a **Red local** → **Universal Plug and Play (UPnP)**.
5. Selecciona **SonoraCast Música** (o el nombre personalizado que hayas configurado), navega por las carpetas y reproduce cualquier pista.

---

## Contribuir

Lee [`CONTRIBUTING.md`](CONTRIBUTING.md) antes de abrir un Pull Request o reportar incidencias.
