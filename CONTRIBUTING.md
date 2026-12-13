# Guía de contribución

¡Gracias por contribuir a **SonoraCast**!

## Flujo de trabajo

1. Haz un *fork* del repositorio y crea una rama descriptiva a partir de `main`:
   ```bash
   git checkout -b feat/mi-mejora
   ```
2. Mantén la separación por capas (`data/`, `dlna/`, `service/`, `ui/`) y evita añadir dependencias externas innecesarias o servicios en la nube.
3. Añade o actualiza pruebas unitarias en `app/src/test/java/com/example/` cuando modifiques el parser SOAP, el generador DIDL-Lite, las cabeceras SSDP o el servidor HTTP.

## Verificación antes de abrir un Pull Request

Ejecuta la compilación y las pruebas unitarias localmente:

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest --tests "com.example.DlnaProtocolTest" --tests "com.example.ExampleUnitTest"
```

## Convenciones de código

- Kotlin idiomático con Jetpack Compose y Material 3.
- Respetar el manejo seguro de XML (escape con `XmlEscaper` y parser sin entidades externas).
- Incluir `Modifier.testTag(...)` y `contentDescription` en nuevos elementos interactivos de UI.
