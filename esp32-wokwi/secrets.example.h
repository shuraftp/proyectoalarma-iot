// PLANTILLA de credenciales. Valores falsos.
// 1) Copia este archivo con el nombre secrets.h (ese NO se sube a Git).
// 2) Reemplaza los valores por los de tu broker EMQX Cloud (cuenta "esp32").
#pragma once

#define MQTT_HOST "TU-BROKER.emqxsl.com"   // host del deployment de EMQX
#define MQTT_PORT 8883                     // MQTT sobre TLS
#define MQTT_USER "esp32"                  // usuario del dispositivo
#define MQTT_PASS "cambia_esta_clave"      // clave del usuario esp32
