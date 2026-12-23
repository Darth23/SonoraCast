# Referencia del Protocolo DLNA / UPnP en SonoraCast

Este documento detalla los mensajes de red, endpoints HTTP y estructuras XML implementadas por SonoraCast para garantizar interoperabilidad con VLC y Control Points UPnP AV 1.0.

---

## 1. Descubrimiento SSDP (UDP `239.255.255.250:1900`)

Al arrancar, `SsdpServer` envía ráfagas `NOTIFY * HTTP/1.1` (`NTS: ssdp:alive`) y repite el anuncio cada 5 minutos para los cinco tipos de notificación requeridos:

1. `upnp:rootdevice`
2. `uuid:<device-uuid>`
3. `urn:schemas-upnp-org:device:MediaServer:1`
4. `urn:schemas-upnp-org:service:ContentDirectory:1`
5. `urn:schemas-upnp-org:service:ConnectionManager:1`

### Respuesta a `M-SEARCH`

Cuando un cliente como VLC envía un paquete `M-SEARCH * HTTP/1.1` con cabecera `ST: ssdp:all` o alguno de los URNs anteriores, SonoraCast responde por UDP unicast con un retardo aleatorio controlado (`MX`):

```http
HTTP/1.1 200 OK
CACHE-CONTROL: max-age=1800
DATE: Sun, 13 Dec 2026 18:00:00 GMT
EXT:
LOCATION: http://192.168.1.50:8200/description.xml
SERVER: Android/15 UPnP/1.0 SonoraCast/1.0
ST: urn:schemas-upnp-org:device:MediaServer:1
USN: uuid:<device-uuid>::urn:schemas-upnp-org:device:MediaServer:1
BOOTID.UPNP.ORG: 1
CONFIGID.UPNP.ORG: 1
```

---

## 2. Endpoints HTTP (`DlnaHttpServer`)

Puerto por defecto: **`8200`** (persistido en DataStore; actualmente de solo lectura en la UI).

| Método | Ruta | Descripción |
| :--- | :--- | :--- |
| `GET` / `HEAD` | `/description.xml` | Descriptor XML del dispositivo `MediaServer:1` (`DMS-1.50`) |
| `GET` / `HEAD` | `/scpd/ContentDirectory.xml` | Descripción de acciones y variables de `ContentDirectory:1` |
| `GET` / `HEAD` | `/scpd/ConnectionManager.xml` | Descripción de acciones y variables de `ConnectionManager:1` |
| `POST` | `/control/ContentDirectory` | Endpoint SOAP para `Browse`, `Search` y capacidades |
| `POST` | `/control/ConnectionManager` | Endpoint SOAP para `GetProtocolInfo` y estado de conexión |
| `GET` / `HEAD` | `/media/{id}.{ext}` | Streaming de audio con soporte `Range` (`200 OK` / `206 Partial Content`) |
| `GET` / `HEAD` | `/art/{albumId}` | Carátula del álbum (`image/jpeg` en Android 10+; JPEG/PNG/WebP en versiones anteriores) |

---

## 3. Formato DIDL-Lite generado en `Browse`

Ejemplo de respuesta XML (escapada dentro de `<Result>` en la envolvente SOAP):

```xml
<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
           xmlns:dc="http://purl.org/dc/elements/1.1/"
           xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"
           xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/">
  <item id="track_101" parentID="all_tracks" restricted="1">
    <dc:title>Bohemian Rhapsody</dc:title>
    <dc:creator>Queen</dc:creator>
    <upnp:class>object.item.audioItem.musicTrack</upnp:class>
    <upnp:artist>Queen</upnp:artist>
    <upnp:album>A Night at the Opera</upnp:album>
    <upnp:genre>Rock</upnp:genre>
    <upnp:originalTrackNumber>11</upnp:originalTrackNumber>
    <upnp:albumArtURI dlna:profileID="JPEG_TN">http://192.168.1.50:8200/art/55</upnp:albumArtURI>
    <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
         duration="0:05:54"
         size="8500000">http://192.168.1.50:8200/media/101.mp3</res>
  </item>
</DIDL-Lite>
```

### Cabeceras DLNA en streaming de audio

- `Accept-Ranges: bytes`
- `transferMode.dlna.org: Streaming`
- `contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000`

---

## 4. Solución de problemas habituales en red local

- **El servidor no aparece en VLC**:
  - Comprueba que ambos dispositivos estén en la misma red Wi-Fi y que el router no tenga activado **AP Isolation / Aislamiento de clientes** ni bloquee tráfico multicast IGMP (`239.255.255.250:1900`).
  - Verifica en la pestaña **Red** dentro de SonoraCast si aparecen tramas `M-SEARCH`. Si usas una VPN activa en el móvil o PC, desactívala temporalmente.
- **El audio se detiene al apagar la pantalla**:
  - Excluye la app de restricciones agresivas de ahorro de batería del fabricante si el sistema mata el `ForegroundService`.
- **La biblioteca aparece vacía**:
  - Asegúrate de haber concedido el permiso de audio (`READ_MEDIA_AUDIO` o `READ_EXTERNAL_STORAGE`) y pulsa **Escanear** tras copiar archivos al dispositivo.
