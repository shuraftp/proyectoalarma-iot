/*
 * Alarma de movimiento IoT - ESP32 (Wokwi)
 * - MQTT sobre TLS (HiveMQ Cloud, puerto 8883) con usuario/clave y Last Will
 * - Comandos por MQTT y por Serial (misma funcion: procesarComando)
 * - Estados publicados como texto/JSON
 * - Buffer offline de 10 eventos
 * - Publicacion al cambiar de estado + latido cada 15 s
 *
 * Mensajes que publica el ESP32:
 *   iot_movimiento/alarma/estado  {"estado":"ARMADO","ts":1767000000}
 *   iot_movimiento/alarma/alerta  {"evento":"MOVIMIENTO","ts":1767000000}
 *   iot_movimiento/alarma/sensor  {"pir":0,"estado":"ARMADO","ts":1767000000}   (latido)
 *   iot_movimiento/alarma/online  online | offline
 * Comandos que acepta (topic .../cmd o monitor Serial):
 *   ARMAR, DESARMAR, SIRENA_ON, SIRENA_OFF, ESTADO
 *   TEST_OFFLINE (solo por Serial: simula 30 s sin MQTT)
 */
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <PubSubClient.h>
#include <time.h>
#include "secrets.h"            // MQTT_HOST, MQTT_PORT, MQTT_USER, MQTT_PASS

// ---------------- Opciones ----------------
#define USAR_CA 0               // 0 = sin verificar certificado (pruebas)
                                // 1 = verificar con root_ca.h (ver guia, paso 1.10)
#define HEARTBEAT_MS 15000UL    // latido cada 15 s

#if USAR_CA
  #include "root_ca.h"
#endif

// ---------------- WiFi ----------------
const char* WIFI_SSID = "Wokwi-GUEST";
const char* WIFI_PASS = "";

// ---------------- Topics ----------------
const char* TOPIC_ESTADO = "iot_movimiento/alarma/estado";
const char* TOPIC_ALERTA = "iot_movimiento/alarma/alerta";
const char* TOPIC_CMD    = "iot_movimiento/alarma/cmd";
const char* TOPIC_SENSOR = "iot_movimiento/alarma/sensor";
const char* TOPIC_ONLINE = "iot_movimiento/alarma/online";

// ---------------- Pines ----------------
#define PIN_PIR    27
#define PIN_BTN    12
#define PIN_BUZZER 25
#define PIN_ROJO   26
#define PIN_VERDE  33

// ---------------- Estados ----------------
enum Estado { DESARMADO, ARMANDO, ARMADO, ALARMA };
const char* NOMBRES[] = { "DESARMADO", "ARMANDO", "ARMADO", "ALARMA" };
Estado estado = DESARMADO;

WiFiClientSecure espClient;
PubSubClient client(espClient);

unsigned long tArmando = 0, tParpadeo = 0;
bool parpadeo = false;
unsigned long offlineHasta = 0;   // para TEST_OFFLINE

// =====================================================
//  Buffer offline (guarda hasta 10 eventos sin conexion)
// =====================================================
#define MAX_BUF 10
struct EventoPendiente {
  const char* topic;
  char payload[110];
};
EventoPendiente bufferEv[MAX_BUF];
int nBuf = 0;

void quitarPrimero() {
  for (int i = 1; i < nBuf; i++) bufferEv[i - 1] = bufferEv[i];
  nBuf--;
}

void guardarEnBuffer(const char* topic, const char* payload) {
  if (nBuf == MAX_BUF) quitarPrimero();      // lleno: descarta el mas antiguo
  bufferEv[nBuf].topic = topic;
  strncpy(bufferEv[nBuf].payload, payload, sizeof(bufferEv[nBuf].payload) - 1);
  bufferEv[nBuf].payload[sizeof(bufferEv[nBuf].payload) - 1] = '\0';
  nBuf++;
  Serial.printf("[buffer] guardado (%d/%d)\n", nBuf, MAX_BUF);
}

void enviarOGuardar(const char* topic, const char* payload) {
  if (client.connected() && client.publish(topic, payload)) {
    Serial.printf("[mqtt] %s -> %s\n", topic, payload);
  } else {
    guardarEnBuffer(topic, payload);
  }
}

void vaciarBuffer() {
  while (nBuf > 0 && client.connected()) {
    if (!client.publish(bufferEv[0].topic, bufferEv[0].payload)) break;
    Serial.printf("[buffer] reenviado: %s\n", bufferEv[0].payload);
    quitarPrimero();
  }
}

// =====================================================
//  Hora (NTP) y mensajes
// =====================================================
unsigned long epochSegundos() {
  time_t ahora = time(nullptr);
  return (ahora > 1700000000L) ? (unsigned long)ahora : 0UL;   // 0 = sin hora valida
}

void sincronizarHora() {
  configTime(0, 0, "pool.ntp.org", "time.nist.gov");
  unsigned long t0 = millis();
  while (epochSegundos() == 0 && millis() - t0 < 10000UL) delay(200);
  Serial.println(epochSegundos() ? "Hora sincronizada (NTP)" : "Sin hora NTP (ts = 0)");
}

void publicarEstadoActual() {
  char buf[100];
  snprintf(buf, sizeof(buf), "{\"estado\":\"%s\",\"ts\":%lu}", NOMBRES[estado], epochSegundos());
  enviarOGuardar(TOPIC_ESTADO, buf);
}

void publicarAlerta() {
  char buf[100];
  snprintf(buf, sizeof(buf), "{\"evento\":\"MOVIMIENTO\",\"ts\":%lu}", epochSegundos());
  enviarOGuardar(TOPIC_ALERTA, buf);
}

void publicarSensor() {
  if (!client.connected()) return;           // el latido no se guarda: seria un dato viejo
  char buf[110];
  snprintf(buf, sizeof(buf), "{\"pir\":%d,\"estado\":\"%s\",\"ts\":%lu}",
           digitalRead(PIN_PIR), NOMBRES[estado], epochSegundos());
  client.publish(TOPIC_SENSOR, buf);
}

// =====================================================
//  Estados
// =====================================================
void aplicarEstado(Estado e) {               // solo cambia salidas (no publica)
  estado = e;
  noTone(PIN_BUZZER);
  digitalWrite(PIN_ROJO, LOW);
  digitalWrite(PIN_VERDE, LOW);
  switch (e) {
    case DESARMADO: digitalWrite(PIN_VERDE, HIGH); break;
    case ARMANDO:   tArmando = millis();           break;
    case ARMADO:    digitalWrite(PIN_ROJO, HIGH);  break;
    case ALARMA:                                   break;
  }
  Serial.printf("[estado] %s\n", NOMBRES[e]);
}

void cambiarEstado(Estado e) {               // cambia salidas y publica
  aplicarEstado(e);
  publicarEstadoActual();
  if (e == ALARMA) publicarAlerta();
}

// =====================================================
//  Comandos (MQTT y Serial usan la misma funcion)
// =====================================================
void procesarComando(String msg, bool desdeSerial) {
  msg.trim();
  msg.toUpperCase();
  Serial.printf("[cmd] %s (%s)\n", msg.c_str(), desdeSerial ? "serial" : "mqtt");

  if (msg == "ARMAR") {
    if (estado == DESARMADO) cambiarEstado(ARMANDO);
  } else if (msg == "DESARMAR") {
    cambiarEstado(DESARMADO);
  } else if (msg == "SIRENA_ON") {
    cambiarEstado(ALARMA);
  } else if (msg == "SIRENA_OFF") {
    if (estado == ALARMA) cambiarEstado(ARMADO);
  } else if (msg == "ESTADO") {
    publicarEstadoActual();
  } else if (msg == "TEST_OFFLINE" && desdeSerial) {
    Serial.println("[test] simulando 30 s sin MQTT");
    if (client.connected()) {
      client.publish(TOPIC_ONLINE, "offline");
      client.disconnect();
    }
    offlineHasta = millis() + 30000UL;
  } else {
    Serial.println("[cmd] comando desconocido");
  }
}

void callback(char* topic, byte* payload, unsigned int len) {
  if (len == 0 || len > 32) return;          // ignora mensajes vacios o demasiado largos
  String msg;
  for (unsigned int i = 0; i < len; i++) msg += (char)payload[i];
  procesarComando(msg, false);
}

void leerSerial() {
  if (Serial.available()) {
    String s = Serial.readStringUntil('\n');
    s.trim();
    if (s.length() > 0) procesarComando(s, true);
  }
}

// =====================================================
//  Conexiones
// =====================================================
void conectarWiFi() {
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  Serial.print("Conectando WiFi");
  while (WiFi.status() != WL_CONNECTED) { delay(500); Serial.print("."); }
  Serial.println("\nWiFi conectado");
}

bool conectarMQTT() {
  String id = "esp32-" + String(random(0xffff), HEX);
  Serial.print("Conectando MQTT...");
  // usuario, clave y Last Will ("offline" si el ESP32 se cae sin avisar)
  bool ok = client.connect(id.c_str(), MQTT_USER, MQTT_PASS,
                           TOPIC_ONLINE, 1, false, "offline");
  if (!ok) {
    Serial.printf(" fallo, rc=%d\n", client.state());
    return false;
  }
  Serial.println(" conectado");
  client.subscribe(TOPIC_CMD, 1);
  client.publish(TOPIC_ONLINE, "online");
  vaciarBuffer();                            // primero lo pendiente (en orden)...
  publicarEstadoActual();                    // ...y luego el estado actual
  return true;
}

void mantenerConexion() {
  static unsigned long tIntento = 0;

  if (WiFi.status() != WL_CONNECTED) {
    if (millis() - tIntento > 5000) {
      tIntento = millis();
      Serial.println("WiFi caido, reintentando...");
      WiFi.reconnect();
    }
    return;
  }
  if (offlineHasta != 0 && millis() < offlineHasta) return;   // modo prueba sin MQTT

  if (client.connected()) {
    client.loop();
  } else if (millis() - tIntento > 5000) {
    tIntento = millis();
    conectarMQTT();
  }
}

// =====================================================
//  Boton fisico (antirrebote)
// =====================================================
void revisarBoton() {
  static bool lecturaAnterior = HIGH;
  static bool estable = HIGH;
  static unsigned long tCambio = 0;

  bool lectura = digitalRead(PIN_BTN);
  if (lectura != lecturaAnterior) {
    tCambio = millis();
    lecturaAnterior = lectura;
  }

  if (millis() - tCambio > 30 && lectura != estable) {
    estable = lectura;
    if (estable == LOW) {
      if (estado == DESARMADO) {
        Serial.println("[boton] activando alarma...");
        cambiarEstado(ARMANDO);
      } else if (estado == ALARMA) {
        Serial.println("[boton] alarma silenciada y desactivada");
        cambiarEstado(DESARMADO);
      } else {
        Serial.println("[boton] desactivando alarma...");
        cambiarEstado(DESARMADO);
      }
    }
  }
}

// =====================================================
//  Latido y cambios del PIR (en vez de publicar cada 3 s)
// =====================================================
void tareasPeriodicas() {
  static unsigned long tLatido = 0;
  static int pirAnterior = -1;

  int pir = digitalRead(PIN_PIR);
  if (pir != pirAnterior) {                  // el PIR cambio: avisar ya
    pirAnterior = pir;
    publicarSensor();
    tLatido = millis();
  }
  if (millis() - tLatido > HEARTBEAT_MS) {   // latido cada 15 s
    tLatido = millis();
    publicarSensor();
  }
}

// =====================================================
//  Maquina de estados (LEDs y sirena)
// =====================================================
void maquinaEstados() {
  switch (estado) {
    case ARMANDO:
      if (millis() - tParpadeo > 300) {      // LED verde parpadea
        tParpadeo = millis();
        parpadeo = !parpadeo;
        digitalWrite(PIN_VERDE, parpadeo);
      }
      if (millis() - tArmando > 5000) cambiarEstado(ARMADO);
      break;

    case ARMADO:
      if (digitalRead(PIN_PIR) == HIGH) cambiarEstado(ALARMA);
      break;

    case ALARMA:
      if (millis() - tParpadeo > 250) {      // LED rojo + sirena
        tParpadeo = millis();
        parpadeo = !parpadeo;
        digitalWrite(PIN_ROJO, parpadeo);
        if (parpadeo) tone(PIN_BUZZER, 1500); else tone(PIN_BUZZER, 900);
      }
      break;

    default: break;
  }
}

// =====================================================
void setup() {
  Serial.begin(115200);
  Serial.setTimeout(100);
  pinMode(PIN_PIR, INPUT);
  pinMode(PIN_BTN, INPUT_PULLUP);
  pinMode(PIN_BUZZER, OUTPUT);
  pinMode(PIN_ROJO, OUTPUT);
  pinMode(PIN_VERDE, OUTPUT);

  conectarWiFi();
  sincronizarHora();

#if USAR_CA
  espClient.setCACert(root_ca);              // verifica el certificado del broker
#else
  espClient.setInsecure();                   // cifra, pero NO verifica quien es el broker
#endif

  client.setServer(MQTT_HOST, MQTT_PORT);
  client.setCallback(callback);
  client.setBufferSize(512);
  client.setKeepAlive(30);

  aplicarEstado(DESARMADO);                  // LED verde; se publica al conectar
  conectarMQTT();
}

void loop() {
  mantenerConexion();
  leerSerial();
  revisarBoton();
  tareasPeriodicas();
  maquinaEstados();
  delay(10);
}