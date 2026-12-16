package com.contreras.alarma_iot

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Patterns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.firestore
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import com.hivemq.client.mqtt.mqtt3.Mqtt3Client
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.TrustManagerFactory

data class UiState(
    val cargando: Boolean = false,
    val error: String? = null,
    val errorMqtt: String? = null,
    val logueado: Boolean = false,
    val email: String = "",
    val rol: String = "viewer",
    val brokerConectado: Boolean = false,
    val dispositivoOnline: Boolean = false,
    val estado: String = "SIN DATOS",
    val pir: Boolean = false,
    val ultimaAlerta: String? = null,
    val log: List<String> = emptyList()
)

object SecureStore {
    private const val ALIAS = "alarma_mqtt_key"
    private const val PREFS = "secure_prefs"
    private const val CLAVE = "cfg"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun guardar(ctx: Context, texto: String) {
        runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            val cifrado = c.iv + c.doFinal(texto.toByteArray())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(CLAVE, Base64.encodeToString(cifrado, Base64.NO_WRAP)).apply()
        }
    }

    fun leer(ctx: Context): String? {
        val b64 = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CLAVE, null)
            ?: return null
        return runCatching {
            val todo = Base64.decode(b64, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, todo.copyOfRange(0, 12)))
            }
            String(c.doFinal(todo, 12, todo.size - 12))
        }.getOrNull()
    }

    fun borrar(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(CLAVE).apply()
    }
}

class MqttManager(private val context: Context) {

    private var client: Mqtt3AsyncClient? = null

    var onMensaje: ((String, String) -> Unit)? = null
    var onConexion: ((Boolean) -> Unit)? = null
    var onFallo: ((String) -> Unit)? = null


    private fun trustManagerOpcional(): TrustManagerFactory? {
        val id = context.resources.getIdentifier("emqx_ca", "raw", context.packageName)
        if (id == 0) return null
        return try {
            val cert = context.resources.openRawResource(id).use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("ca", cert)
            }
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(ks) }
        } catch (e: Exception) {
            null
        }
    }

    fun conectar(host: String, user: String, pass: String) {
        desconectar()
        val base = Mqtt3Client.builder()
            .identifier("app-" + UUID.randomUUID().toString().take(8))
            .serverHost(host)
            .serverPort(8883)
            .automaticReconnectWithDefaultConfig()
            .addConnectedListener {
                onConexion?.invoke(true)
                suscribir()
            }
            .addDisconnectedListener {
                onConexion?.invoke(false)
            }

        val tmf = trustManagerOpcional()
        val c = (if (tmf != null) {
            base.sslConfig().trustManagerFactory(tmf).applySslConfig()
        } else {
            base.sslWithDefaultConfig()
        }).buildAsync()
        client = c

        c.connectWith()
            .keepAlive(60)
            .simpleAuth()
            .username(user)
            .password(pass.toByteArray())
            .applySimpleAuth()
            .send()
            .whenComplete { _, ex ->
                if (ex != null) onFallo?.invoke(ex.message ?: ex.toString())
            }
    }

    private fun suscribir() {
        client?.subscribeWith()
            ?.topicFilter("iot_movimiento/alarma/#")
            ?.qos(MqttQos.AT_LEAST_ONCE)
            ?.callback { p ->
                onMensaje?.invoke(p.topic.toString(), String(p.payloadAsBytes))
            }
            ?.send()
    }

    fun enviar(cmd: String) {
        client?.publishWith()
            ?.topic("iot_movimiento/alarma/cmd")
            ?.payload(cmd.toByteArray())
            ?.qos(MqttQos.AT_LEAST_ONCE)
            ?.send()
    }

    fun desconectar() {
        runCatching { client?.disconnect() }
        client = null
    }
}


class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val appCtx: Context = app.applicationContext
    private val auth = Firebase.auth
    private val db = Firebase.firestore
    private val mqtt = MqttManager(appCtx)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val estadosValidos = setOf("DESARMADO", "ARMANDO", "ARMADO", "ALARMA")
    private var ultimoMensaje = 0L
    private var watchdog: Job? = null

    init {
        mqtt.onConexion = { ok ->
            if (_ui.value.logueado) {
                _ui.update { it.copy(brokerConectado = ok, errorMqtt = if (ok) null else it.errorMqtt) }
                log(if (ok) "Broker conectado" else "Broker desconectado")
                if (ok) {
                    viewModelScope.launch {
                        delay(1500)
                        // el admin pide el estado actual para no esperar al latido
                        if (_ui.value.rol == "admin") mqtt.enviar("ESTADO")
                    }
                }
            }
        }
        mqtt.onMensaje = { topic, texto -> procesarMensaje(topic, texto) }
        mqtt.onFallo = { msg ->
            _ui.update { it.copy(errorMqtt = "No se pudo conectar al broker: $msg") }
        }
        if (auth.currentUser != null) restaurarSesion()
    }

    fun iniciarSesion(email: String, pass: String) {
        if (!validar(email, pass)) return
        _ui.update { it.copy(cargando = true, error = null) }
        viewModelScope.launch {
            try {
                withTimeout(20_000) {
                    auth.signInWithEmailAndPassword(email.trim(), pass).await()
                    cargarPerfilYConectar()
                }
            } catch (e: Exception) {
                _ui.update { it.copy(cargando = false, error = traducir(e)) }
            }
        }
    }

    fun registrar(email: String, pass: String) {
        if (!validar(email, pass)) return
        _ui.update { it.copy(cargando = true, error = null) }
        viewModelScope.launch {
            try {
                withTimeout(20_000) {
                    val uid = auth.createUserWithEmailAndPassword(email.trim(), pass).await().user!!.uid
                    db.collection("users").document(uid)
                        .set(mapOf("email" to email.trim(), "rol" to "viewer")).await()
                    cargarPerfilYConectar()
                }
            } catch (e: Exception) {
                _ui.update { it.copy(cargando = false, error = traducir(e)) }
            }
        }
    }

    private fun restaurarSesion() {
        _ui.update { it.copy(cargando = true) }
        viewModelScope.launch {
            try {
                withTimeout(20_000) { cargarPerfilYConectar() }
            } catch (e: Exception) {
                // Sin internet: usa las credenciales cifradas guardadas en el telefono
                val cache = SecureStore.leer(appCtx)?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (cache != null) {
                    _ui.update {
                        it.copy(
                            cargando = false, logueado = true,
                            email = auth.currentUser?.email ?: "",
                            rol = cache.optString("rol", "viewer")
                        )
                    }
                    conectarMqtt(cache.optString("host"), cache.optString("user"), cache.optString("pass"))
                } else {
                    _ui.update { it.copy(cargando = false, error = traducir(e)) }
                }
            }
        }
    }

    private suspend fun cargarPerfilYConectar() {
        val user = auth.currentUser ?: throw IllegalStateException("Sin sesión")
        val rol = db.collection("users").document(user.uid).get().await().getString("rol") ?: "viewer"
        val cfg = db.collection("config")
            .document(if (rol == "admin") "mqtt_admin" else "mqtt_viewer").get().await()
        val host = cfg.getString("host") ?: throw IllegalStateException("Falta el campo host en Firestore (config)")
        val usr = cfg.getString("user") ?: throw IllegalStateException("Falta el campo user en Firestore (config)")
        val pwd = cfg.getString("pass") ?: throw IllegalStateException("Falta el campo pass en Firestore (config)")

        SecureStore.guardar(
            appCtx,
            JSONObject().put("rol", rol).put("host", host).put("user", usr).put("pass", pwd).toString()
        )
        _ui.update {
            it.copy(
                cargando = false, error = null, logueado = true,
                email = user.email ?: "", rol = rol, estado = "SIN DATOS"
            )
        }
        conectarMqtt(host.trim(), usr.trim(), pwd)
    }

    fun cerrarSesion() {
        watchdog?.cancel()
        mqtt.desconectar()
        SecureStore.borrar(appCtx)
        auth.signOut()
        _ui.value = UiState()
    }

    private fun conectarMqtt(host: String, user: String, pass: String) {
        ultimoMensaje = 0L
        _ui.update { it.copy(errorMqtt = null) }
        iniciarWatchdog()
        mqtt.conectar(host, user, pass)
    }

    fun comando(cmd: String) {
        val s = _ui.value
        if (s.rol == "admin" && s.brokerConectado) {
            mqtt.enviar(cmd)
            log("Comando enviado: $cmd")
        }
    }

    private fun procesarMensaje(topic: String, texto: String) {
        try {
            when (topic.substringAfterLast('/')) {
                "online" -> {
                    val on = texto.trim() == "online"
                    if (on) ultimoMensaje = System.currentTimeMillis()
                    _ui.update { it.copy(dispositivoOnline = on) }
                    log(if (on) "Dispositivo en línea" else "Dispositivo desconectado")
                }
                "estado" -> {
                    val e = JSONObject(texto).optString("estado")
                    if (e in estadosValidos) {
                        ultimoMensaje = System.currentTimeMillis()
                        _ui.update { it.copy(estado = e, dispositivoOnline = true) }
                        log("Estado: $e")
                    }
                }
                "sensor" -> {
                    val j = JSONObject(texto)
                    val e = j.optString("estado")
                    val pir = j.optInt("pir", 0) == 1
                    ultimoMensaje = System.currentTimeMillis()
                    _ui.update {
                        it.copy(
                            pir = pir, dispositivoOnline = true,
                            estado = if (e in estadosValidos) e else it.estado
                        )
                    }
                }
                "alerta" -> {
                    ultimoMensaje = System.currentTimeMillis()
                    _ui.update { it.copy(ultimaAlerta = hora()) }
                    log("ALERTA: movimiento detectado")
                }
                else -> Unit
            }
        } catch (e: Exception) {
        }
    }

    private fun iniciarWatchdog() {
        watchdog?.cancel()
        watchdog = viewModelScope.launch {
            while (isActive) {
                delay(5000)
                val s = _ui.value
                if (ultimoMensaje > 0 && s.dispositivoOnline &&
                    System.currentTimeMillis() - ultimoMensaje > 40_000
                ) {
                    _ui.update { it.copy(dispositivoOnline = false) }
                    log("Sin datos del dispositivo (más de 40 s)")
                }
            }
        }
    }


    private fun validar(email: String, pass: String): Boolean {
        val ok = Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches() && pass.length >= 6
        if (!ok) {
            _ui.update { it.copy(error = "Ingresa un correo válido y una contraseña de al menos 6 caracteres.") }
        }
        return ok
    }

    private fun hora(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private fun log(m: String) {
        _ui.update { it.copy(log = (listOf("${hora()}  $m") + it.log).take(10)) }
    }

    private fun traducir(e: Throwable): String = when (e) {
        is TimeoutCancellationException -> "Sin respuesta del servidor. Revisa tu internet."
        is FirebaseAuthWeakPasswordException -> "La contraseña es muy débil (mínimo 6 caracteres)."
        is FirebaseAuthUserCollisionException -> "Ese correo ya está registrado."
        is FirebaseAuthInvalidUserException, is FirebaseAuthInvalidCredentialsException ->
            "Correo o contraseña incorrectos."
        is FirebaseNetworkException -> "Sin conexión a internet."
        is FirebaseFirestoreException ->
            "Error de Firestore (${e.code}). Revisa las reglas y que existan users/<UID> y config/."
        else -> e.message ?: "Error desconocido"
    }

    override fun onCleared() {
        mqtt.desconectar()
        super.onCleared()
    }
}

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    if (ui.logueado) DashboardScreen(ui, vm) else LoginScreen(ui, vm)
}

@Composable
fun LoginScreen(ui: UiState, vm: AppViewModel) {
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Alarma IoT", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Inicia sesión para continuar",
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(40.dp))

        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Correo") },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Next
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = pass,
            onValueChange = { pass = it },
            label = { Text("Contraseña") },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done
            ),
            modifier = Modifier.fillMaxWidth()
        )

        ui.error?.let {
            Spacer(Modifier.height(12.dp))
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(28.dp))

        if (ui.cargando) {
            CircularProgressIndicator()
        } else {
            Button(
                onClick = { vm.iniciarSesion(email, pass) },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) { Text("Entrar", fontSize = 16.sp) }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { vm.registrar(email, pass) }) {
                Text("Crear cuenta")
            }
        }
    }
}

@Composable
private fun PuntoEstado(texto: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (ok) Color(0xFF2E7D32) else Color(0xFFC62828))
        )
        Spacer(Modifier.width(6.dp))
        Text(texto, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun DashboardScreen(ui: UiState, vm: AppViewModel) {
    val colorEstado = when (ui.estado) {
        "DESARMADO" -> Color(0xFF2E7D32)
        "ARMANDO" -> Color(0xFFF9A825)
        "ARMADO" -> Color(0xFFC62828)
        "ALARMA" -> Color(0xFF7F0000)
        else -> Color(0xFF616161)
    }

    val estaArmado = ui.estado in setOf("ARMADO", "ARMANDO", "ALARMA")
    val esAdmin = ui.rol == "admin"


    val colorNormal = MaterialTheme.colorScheme.surface
    val parpadeo = rememberInfiniteTransition(label = "parpadeo")
    val colorParpadeo by parpadeo.animateColor(
        initialValue = colorNormal,
        targetValue = Color(0xFFFF5252),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 450),
            repeatMode = RepeatMode.Reverse
        ),
        label = "colorParpadeo"
    )
    val fondo = if (ui.estado == "ALARMA") colorParpadeo else colorNormal

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(fondo)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Barra superior
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                ui.email,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { vm.cerrarSesion() }) { Text("Salir") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            PuntoEstado("Broker", ui.brokerConectado)
            PuntoEstado("Dispositivo", ui.dispositivoOnline)
        }

        ui.errorMqtt?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Button(
                onClick = { vm.comando(if (estaArmado) "DESARMAR" else "ARMAR") },
                enabled = esAdmin && ui.brokerConectado,
                shape = CircleShape,
                contentPadding = PaddingValues(0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorEstado,
                    contentColor = Color.White,
                    disabledContainerColor = colorEstado.copy(alpha = 0.55f),
                    disabledContentColor = Color.White
                ),
                modifier = Modifier.size(240.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        ui.estado,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    if (esAdmin) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (estaArmado) "Toca para desarmar" else "Toca para armar",
                            fontSize = 13.sp
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            Text(
                if (ui.pir) "Movimiento detectado" else "Sin movimiento",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            ui.ultimaAlerta?.let {
                Text(
                    "Última alerta: $it",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!esAdmin) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Solo lectura",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (ui.log.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                ui.log.take(3).forEach {
                    Text(
                        it,
                        fontSize = 12.sp,
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppRoot()
                }
            }
        }
    }
}