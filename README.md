# Alarma IoT: ESP32 (Wokwi) + MQTT + app Android

Sistema de alarma de movimiento. Un **ESP32 simulado en Wokwi** (sensor PIR, pulsador, 2 LED y buzzer) publica su estado por **MQTT sobre TLS** a un broker en la nube (**EMQX Cloud Serverless**). Una **app Android** (Kotlin + Jetpack Compose) muestra el estado en tiempo real y, si el usuario es administrador, **arma y desarma** el dispositivo con un solo botón. El login y los roles se gestionan con **Firebase Authentication y Cloud Firestore**.

Proyecto de la asignatura *Aplicaciones móviles para IoT* (INACAP). El prototipo de hardware es 100 % simulado.

## Estructura del repositorio

```
├── README.md
├── .gitignore
├── esp32-wokwi/      sketch.ino, diagram.json, libraries.txt, secrets.example.h
├── app-android/      proyecto de Android Studio (paquete com.contreras.alarma_iot)
└── docs/             firestore.rules e informe de factibilidad
```

## Cómo funciona

```
ESP32 (Wokwi) <--TLS 8883--> Broker EMQX <--TLS 8883--> App Android --HTTPS--> Firebase (Auth + Firestore)
```

Estados del dispositivo: `DESARMADO` -> `ARMANDO` (5 s) -> `ARMADO` -> `ALARMA` (al detectar movimiento).

| Elemento | Pin ESP32 |
|---|---|
| Sensor PIR | GPIO27 |
| Pulsador (INPUT_PULLUP) | GPIO12 |
| Buzzer | GPIO25 |
| LED rojo | GPIO26 |
| LED verde | GPIO33 |

### Tópicos MQTT (prefijo `iot_movimiento/alarma/`)

| Tópico | Sentido | Contenido |
|---|---|---|
| `estado` | ESP32 -> app | `{"estado":"ARMADO","ts":...}` |
| `alerta` | ESP32 -> app | `{"evento":"MOVIMIENTO","ts":...}` |
| `sensor` | ESP32 -> app | `{"pir":0,"estado":"ARMADO","ts":...}` (latido cada 15 s) |
| `online` | ESP32/broker -> app | `online` / `offline` (Last Will) |
| `cmd` | app -> ESP32 | `ARMAR`, `DESARMAR`, `SIRENA_ON`, `SIRENA_OFF`, `ESTADO` |

La comunicación es **bidireccional**: la app envía comandos en `cmd` (QoS 1) y el ESP32 confirma con un nuevo `estado`. Por el Monitor Serial de Wokwi se aceptan los mismos comandos, más `TEST_OFFLINE` (simula 30 s sin red para probar el búfer).

### Roles

- **admin**: ve el estado y puede armar/desarmar.
- **viewer**: solo lectura. El broker le prohíbe publicar en `iot_movimiento/alarma/#`.

## Configuración paso a paso

### 1. Broker EMQX Cloud Serverless
1. Crea un deployment Serverless y anota el **host** (puerto TLS **8883**).
2. En *Authentication* crea tres usuarios: `esp32`, `app-admin` y `app-viewer`.
3. En *Authorization (ACL)* niega la publicación (Publish) a `app-viewer` sobre `iot_movimiento/alarma/#`.

### 2. Firebase
1. Crea un proyecto, registra la app Android `com.contreras.alarma_iot` y descarga `google-services.json` a `app-android/app/` (**no se sube al repositorio**).
2. Authentication: activa **Correo/contraseña**.
3. Firestore: crea
   - `config/mqtt_admin` y `config/mqtt_viewer` con los campos `host`, `user` y `pass` (credenciales de EMQX de cada rol),
   - `users/<UID>` con `email` y `rol`.
4. Publica las reglas de `docs/firestore.rules`: cada usuario lee solo su propio documento, las cuentas nuevas se crean solo con rol `viewer` y `config/mqtt_admin` es solo para administradores.
5. Para crear el administrador: Authentication > Add user, copia su UID y crea `users/<UID>` con `rol = "admin"` (texto, en minúsculas).

### 3. ESP32 en Wokwi
1. Crea un proyecto ESP32 en Wokwi con `sketch.ino`, `diagram.json` y `libraries.txt` de `esp32-wokwi/`.
2. Copia `secrets.example.h` como `secrets.h` y completa host, usuario y clave de la cuenta `esp32`.
3. Inicia la simulación. El LED verde fijo indica `DESARMADO` y el Monitor Serial muestra la conexión MQTT.
4. `USAR_CA`: con `0` el tráfico va cifrado pero no se verifica al servidor; con `1` se verifica con el certificado raíz en `root_ca.h`.

### 4. App Android
1. Abre `app-android/` con Android Studio y espera la sincronización de Gradle.
2. Coloca `google-services.json` en `app-android/app/`.
3. Ejecuta en un emulador (probado en API 24 y API 29). `minSdk` 24.
4. Inicia sesión con el administrador (botón activo) o con un viewer (solo lectura).

## Pruebas (resumen)

| Prueba | Resultado esperado |
|---|---|
| Login con credenciales inválidas | Mensaje de error en español |
| Admin toca el botón en `DESARMADO` | Se envía `ARMAR`; Wokwi pasa a `ARMANDO` y luego `ARMADO` |
| Activar el PIR con el sistema `ARMADO` | `ALARMA`: buzzer, LED rojo intermitente y fondo rojo parpadeante en la app |
| Viewer intenta publicar con MQTTX | El broker rechaza la publicación |
| Reglas de Firestore (simulador) | Lectura de `config/mqtt_admin` denegada a quien no es admin |
| Apagar y encender el Wi-Fi del teléfono | La app reconecta sola |
| `TEST_OFFLINE` en Serial | Los eventos se guardan y se reenvían en orden al reconectar |

## Seguridad y resiliencia

- Credenciales fuera del repositorio (`secrets.h` y `google-services.json` están en `.gitignore`; solo hay plantillas con valores falsos).
- TLS en el puerto 8883, tráfico sin cifrar prohibido en la app, `allowBackup=false`.
- Credenciales de la app guardadas cifradas con Android Keystore (AES-GCM de 256 bits).
- Reconexión automática: ESP32 cada 5 s; app con espera exponencial (HiveMQ client). Búfer de 10 eventos en el ESP32 mientras no hay conexión.
- Last Will y vigilancia de 40 s para detectar un dispositivo caído.

## Limitaciones

- El hardware es una simulación en Wokwi; no hay mediciones reales de cobertura, latencia ni consumo.
- El búfer del ESP32 está en RAM: un reinicio lo borra.
- Con `USAR_CA = 0` no se verifica la identidad del broker.

## Enlaces

- Video demostrativo: **[PEGAR ENLACE]**
- Proyecto de Wokwi (copia con claves falsas): **[PEGAR ENLACE]**
- Informe: carpeta `docs/`
