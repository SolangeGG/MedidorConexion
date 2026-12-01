package com.tfi.medidorconexion

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

// Resultados de las pruebas contra el servidor
data class ResultadoPing(val promedioMs: Double, val jitterMs: Double)

private const val MUESTRAS_PING = 10
private const val DURACION_PRUEBA_SEG = 10
private const val DESCARTE_INICIAL_SEG = 1   // arranque lento de TCP: no se cuenta el primer segundo
private const val NANOS_POR_SEG = 1_000_000_000.0
private const val ESPERA_DESPERTAR_SEG = 70L
private const val CONEXIONES_SUBIDA = 3
private const val BLOQUE_MIN = 64 * 1024
private const val BLOQUE_INICIAL = 256 * 1024
private const val BLOQUE_MAX = 4 * 1024 * 1024

private val cliente = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .build()

// Velocidad (Mbps) = (bytes × 8) / (segundos × 1.000.000)
fun calcularMbps(bytes: Long, segundos: Double): Double =
    if (segundos <= 0) 0.0 else (bytes * 8) / (segundos * 1_000_000)

// Promedio de las muestras y jitter (variación media entre muestras consecutivas)
fun resumirPing(muestrasMs: List<Double>): ResultadoPing {
    val jitter = muestrasMs.zipWithNext { a, b -> abs(b - a) }.average()
    return ResultadoPing(muestrasMs.average(), if (jitter.isNaN()) 0.0 else jitter)
}

// Una respuesta de error (por ejemplo, el servidor caído) no es una medición: se corta la prueba
private fun Response.exigirExito(prueba: String) {
    if (!isSuccessful) error("El servidor respondió $code en la prueba de $prueba")
}

// 10 solicitudes breves a /ping; se mide el tiempo de ida y vuelta de cada una
suspend fun medirPing(urlBase: String = Servidor.URL_BASE): ResultadoPing = withContext(Dispatchers.IO) {
    val pedido = Request.Builder().url(urlBase + "ping").build()
    // Solicitud de calentamiento, que no se cuenta: abrir la conexión tarda más que un ping común
    // y subiría el promedio y el jitter. Se la espera más tiempo porque un servidor gratuito que
    // estaba sin uso puede tardar cerca de un minuto en despertar
    cliente.newBuilder().readTimeout(ESPERA_DESPERTAR_SEG, TimeUnit.SECONDS).build()
        .newCall(pedido).execute().use {
            it.exigirExito("ping")
            it.body?.bytes()
        }
    val muestras = mutableListOf<Double>()
    repeat(MUESTRAS_PING) {
        val inicio = System.nanoTime()
        cliente.newCall(pedido).execute().use {
            it.exigirExito("ping")
            it.body?.bytes()
        }
        muestras.add((System.nanoTime() - inicio) / 1_000_000.0)
    }
    resumirPing(muestras)
}

// Lee datos aleatorios de /descarga unos 10 s y devuelve Mbps (sin contar el primer segundo)
suspend fun medirDescarga(urlBase: String = Servidor.URL_BASE): Double = withContext(Dispatchers.IO) {
    val pedido = Request.Builder()
        .url(urlBase + "descarga?segundos=${DURACION_PRUEBA_SEG + DESCARTE_INICIAL_SEG + 2}")
        .build()
    val buffer = ByteArray(64 * 1024)
    var bytes = 0L
    var inicioMedicion = 0L
    val inicio = System.nanoTime()
    val fin = inicio + (DESCARTE_INICIAL_SEG + DURACION_PRUEBA_SEG) * NANOS_POR_SEG.toLong()

    cliente.newCall(pedido).execute().use { respuesta ->
        respuesta.exigirExito("descarga")
        val flujo = respuesta.body?.byteStream() ?: error("Respuesta vacía")
        while (true) {
            val ahora = System.nanoTime()
            if (ahora >= fin) break
            val leidos = flujo.read(buffer)
            if (leidos < 0) break
            if (inicioMedicion == 0L && ahora - inicio >= DESCARTE_INICIAL_SEG * NANOS_POR_SEG) {
                inicioMedicion = ahora
            } else if (inicioMedicion != 0L) {
                bytes += leidos
            }
        }
    }
    // Si el servidor deja de enviar mucho antes de tiempo, lo contado no representa la conexión
    val segundos = if (inicioMedicion == 0L) 0.0 else (System.nanoTime() - inicioMedicion) / NANOS_POR_SEG
    if (bytes == 0L || segundos < DURACION_PRUEBA_SEG / 2.0) error("La descarga se cortó antes de tiempo")
    calcularMbps(bytes, segundos)
}

// Un envío confirmado por el servidor: cuántos bytes llegaron y entre qué segundos de la prueba viajaron
data class Envio(val bytes: Long, val inicioSeg: Double, val finSeg: Double)

// Velocidad de subida entre los segundos `desde` y `hasta`: de cada envío se cuenta la parte
// proporcional al tiempo que cae dentro de ese intervalo
fun mbpsDeEnvios(envios: List<Envio>, desde: Double, hasta: Double): Double {
    val bytes = envios.sumOf { e ->
        val dentro = minOf(e.finSeg, hasta) - maxOf(e.inicioSeg, desde)
        if (dentro <= 0) 0.0 else e.bytes * dentro / (e.finSeg - e.inicioSeg)
    }
    return calcularMbps(bytes.toLong(), hasta - desde)
}

// Tamaño del próximo bloque: crece si el anterior viajó rápido y se achica si tardó mucho
fun siguienteBloque(actual: Int, segundos: Double): Int = when {
    segundos < 0.7 -> minOf(actual * 2, BLOQUE_MAX)
    segundos > 2.0 -> maxOf(actual / 2, BLOQUE_MIN)
    else -> actual
}

// Lo que informa /subida: los bytes que efectivamente recibió el servidor
private data class RespuestaSubida(@SerializedName("bytes_recibidos") val bytesRecibidos: Long?)

// Envía datos aleatorios a /subida unos 10 s y devuelve Mbps (sin contar el primer segundo).
// El celular solo sabe cuántos bytes entregó a su conexión, no cuántos llegaron: un solo envío largo
// puede quedar acumulado en el camino (pasa en Render). Por eso se envían bloques, por varias
// conexiones a la vez, y cada bloque se cuenta recién cuando el servidor confirma que le llegó.
suspend fun medirSubida(): Double = withContext(Dispatchers.IO) {
    val datos = Random.nextBytes(BLOQUE_MAX)
    val tipo = "application/octet-stream".toMediaType()
    val inicio = System.nanoTime()
    fun segundos() = (System.nanoTime() - inicio) / NANOS_POR_SEG
    val hasta = (DESCARTE_INICIAL_SEG + DURACION_PRUEBA_SEG).toDouble()

    val envios = List(CONEXIONES_SUBIDA) {
        async {
            val propios = mutableListOf<Envio>()
            var tamano = BLOQUE_INICIAL
            while (segundos() < hasta) {
                val pedido = Request.Builder().url(Servidor.URL_BASE + "subida")
                    .post(datos.toRequestBody(tipo, 0, tamano))
                    .build()
                val salida = segundos()
                val recibidos = cliente.newCall(pedido).execute().use { respuesta ->
                    if (!respuesta.isSuccessful) error("El servidor respondió ${respuesta.code} a la subida")
                    Gson().fromJson(respuesta.body?.string(), RespuestaSubida::class.java)?.bytesRecibidos
                        ?: error("Respuesta de subida sin datos")
                }
                val llegada = segundos()
                propios.add(Envio(recibidos, salida, llegada))
                tamano = siguienteBloque(tamano, llegada - salida)
            }
            propios
        }
    }.awaitAll().flatten()

    mbpsDeEnvios(envios, DESCARTE_INICIAL_SEG.toDouble(), hasta)
}
