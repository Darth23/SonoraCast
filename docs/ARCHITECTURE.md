# Arquitectura de SonoraCast

SonoraCast implementa un stack **UPnP AV MediaServer:1 / DLNA 1.50** completamente autónomo en Kotlin puro sobre APIs estándar de Android, sin depender de librerías externas heredadas ni servidores en la nube.

---

## 1. Visión general por capas

```text
+-----------------------------------------------------------------------+
|                           Capa de Presentación                        |
|   MainActivity -> SonoraCastScreen -> MainViewModel (StateFlow)       |
+-----------------------------------+-----------------------------------+
                                    |
                                    v
+-----------------------------------------------------------------------+
|                       Orquestación y Ciclo de Vida                    |
|   DlnaMediaService (ForegroundService + MulticastLock + WifiLock)     |
|   DlnaServerCoordinator (Singleton con Mutex y estado compartido)     |
+--------+--------------------------+--------------------------+--------+
         |                          |                          |
         v                          v                          v
+------------------+    +------------------------+    +-----------------+
|   Capa Media     |    |   Capa Red / SSDP      |    |   Capa HTTP     |
| MediaStoreAudio  |    | SsdpServer             |    | DlnaHttpServer  |
| Scanner          |    | Multicast 239.255.     |    | (ServerSocket)  |
| MusicLibrary     |    | 255.250:1900           |    |                 |
+------------------+    +------------------------+    +--------+--------+
                                                               |
                        +--------------------------------------+
                        |
                        v
+-----------------------------------------------------------------------+
|                     Capa Servicios UPnP y XML                         |
|  - UpnpDescriptors (/description.xml, /scpd/*.xml)                    |
|  - SoapParser (DocumentBuilderFactory con protección XXE)             |
|  - ContentDirectoryHandler + DidlLiteBuilder                          |
|  - ConnectionManagerHandler                                           |
+-----------------------------------------------------------------------+
```

---

## 2. Flujo de inicio y ciclo de vida

1. **Disparo desde UI (`MainViewModel.toggleServer`)**:
   - Llama a `DlnaMediaService.start(context)` mediante `ContextCompat.startForegroundService`.
2. **Servicio en primer plano (`DlnaMediaService`)**:
   - Invoca `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)` de inmediato.
   - Adquiere `WifiManager.MulticastLock` (`SonoraCast_SSDP_Lock`) para evitar que el driver Wi-Fi descarte paquetes UDP multicast entrantes.
   - Adquiere `WifiManager.WifiLock` para mantener baja latencia durante streaming con pantalla apagada.
3. **Coordinador (`DlnaServerCoordinator`)**:
   - Protege arranque y parada con un `Mutex` (`lifecycleMutex`).
   - Carga o genera un UUID persistente (`device_uuid`) y la configuración (`server_name`, `http_port`) desde Jetpack DataStore (`ServerPreferencesRepository`).
   - Escanea la biblioteca local si aún no ha sido indexada (`MediaStoreAudioScanner`).
   - Resuelve la dirección IPv4 e interfaz activa (`NetworkAddressProvider`).
   - Arranca `DlnaHttpServer` en el puerto `8200` y `SsdpServer` en `239.255.255.250:1900`.
4. **Detención ordenada**:
   - Puede iniciarse desde la UI o desde la acción **Detener** de la notificación persistente.
   - `SsdpServer.stop()` emite ráfagas `ssdp:byebye` antes de cerrar el `MulticastSocket` y liberar los locks de red.

---

## 3. Modelo de biblioteca virtual (`MusicLibrary`)

`MediaStoreAudioScanner` consulta `MediaStore.Audio.Media.EXTERNAL_CONTENT_URI` filtrando `IS_MUSIC != 0 AND DURATION > 0` y construye un árbol inmutable indexado en memoria para respuestas O(1):

```text
0 (Biblioteca Musical)
├── all_tracks      -> Todas las canciones (track_<id>)
├── artists         -> artist_<hash> -> pistas agrupadas por artista
├── albums          -> album_<albumId>_<hash> -> pistas ordenadas por número de pista
└── genres          -> genre_<hash> -> pistas agrupadas por género
```

- Los ObjectIDs de pistas siguen el formato `track_<mediaStoreId>`.
- Las URLs de streaming expuestas en DIDL-Lite tienen el formato `http://<ip>:<puerto>/media/<id>.<ext>`.
- Las carátulas se exponen como `http://<ip>:<puerto>/art/<albumId>` y se sirven mediante `ContentResolver.loadThumbnail` (Android 10+) o consulta al URI de `albumart` en versiones anteriores.

---

## 4. Concurrencia y rendimiento

- **Lectura de archivos**: `DlnaHttpServer` abre `AssetFileDescriptor` vía `ContentResolver.openAssetFileDescriptor(uri, "r")`, respetando Scoped Storage en Android 10+ sin requerir rutas de archivo directas.
- **Streaming por bloques**: Copia en búfer de 64 KB sobre `Dispatchers.IO`, atendiendo peticiones HTTP concurrentes en corrutinas independientes.
- **Soporte de búsqueda (Seek)**: Calcula rangos de bytes exactos en `DlnaHttpServer.parseByteRange`, devolviendo `HTTP/1.1 206 Partial Content` cuando VLC solicita desplazamientos temporales.
