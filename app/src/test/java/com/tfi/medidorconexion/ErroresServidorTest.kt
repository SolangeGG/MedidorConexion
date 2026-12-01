package com.tfi.medidorconexion

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

// Un servidor de mentira que contesta siempre lo mismo, para comprobar que un error no se toma como medición
class ErroresServidorTest {

    private fun conRespuesta(estado: String, cuerpo: String, prueba: suspend (String) -> Unit): Throwable? {
        val servidor = ServerSocket(0)
        thread(isDaemon = true) {
            try {
                while (true) servidor.accept().use { conexion ->
                    val entrada = conexion.getInputStream().bufferedReader()
                    while (!entrada.readLine().isNullOrEmpty()) Unit
                    conexion.getOutputStream().write(
                        ("HTTP/1.1 $estado\r\nContent-Length: ${cuerpo.length}\r\nConnection: close\r\n\r\n$cuerpo")
                            .toByteArray()
                    )
                }
            } catch (e: Exception) {
                // el servidor se cerró al terminar el test
            }
        }
        return servidor.use {
            runCatching { runBlocking { prueba("http://127.0.0.1:${servidor.localPort}/") } }.exceptionOrNull()
        }
    }

    @Test
    fun ping_conServidorCaido_noDaResultado() {
        val error = conRespuesta("503 Service Unavailable", "caido") { medirPing(it) }
        assertTrue(error?.message.orEmpty().contains("503"))
    }

    @Test
    fun descarga_conServidorCaido_noDaResultado() {
        val error = conRespuesta("502 Bad Gateway", "caido") { medirDescarga(it) }
        assertTrue(error?.message.orEmpty().contains("502"))
    }

    @Test
    fun descarga_queSeCortaEnseguida_noDaResultado() {
        val error = conRespuesta("200 OK", "pocos datos") { medirDescarga(it) }
        assertTrue(error?.message.orEmpty().contains("se cortó"))
    }
}
