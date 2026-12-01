package com.tfi.medidorconexion

import org.junit.Assert.assertEquals
import org.junit.Test

class PruebasRedTest {

    @Test
    fun velocidad_ejemploDelInforme() {
        // 56.250.000 bytes en 9 s = 50 Mbps
        assertEquals(50.0, calcularMbps(56_250_000, 9.0), 0.001)
    }

    @Test
    fun velocidad_conTiempoCero_esCero() {
        assertEquals(0.0, calcularMbps(1000, 0.0), 0.0)
    }

    @Test
    fun ping_promedioYJitter() {
        val r = resumirPing(listOf(20.0, 30.0, 20.0, 30.0))
        assertEquals(25.0, r.promedioMs, 0.001)
        assertEquals(10.0, r.jitterMs, 0.001)
    }

    @Test
    fun fecha_seConvierteDeUtcALaHoraLocal() {
        val tucuman = java.time.ZoneId.of("America/Argentina/Tucuman")
        assertEquals("28/10/2026 21:10", formatearFecha("2026-10-29T00:10:00.000Z", tucuman))
    }

    @Test
    fun fecha_invalida_sedevuelveTalCual() {
        assertEquals("hola", formatearFecha("hola"))
    }

    @Test
    fun subida_cuentaSoloLoQueCaeEnElIntervalo() {
        // El primer envío viaja medio antes y medio después del segundo 1: se cuenta la mitad
        val envios = listOf(Envio(2_000_000, 0.0, 2.0), Envio(4_000_000, 2.0, 5.0))
        // (1.000.000 + 4.000.000) bytes en 4 s = 10 Mbps
        assertEquals(10.0, mbpsDeEnvios(envios, 1.0, 5.0), 0.001)
        assertEquals(0.0, mbpsDeEnvios(emptyList(), 1.0, 5.0), 0.0)
    }

    @Test
    fun subida_elBloqueSeAjustaALaVelocidad() {
        assertEquals(512 * 1024, siguienteBloque(256 * 1024, 0.2))
        assertEquals(128 * 1024, siguienteBloque(256 * 1024, 3.0))
        assertEquals(256 * 1024, siguienteBloque(256 * 1024, 1.0))
    }

    @Test
    fun cantidadDeMediciones_enSingularOPlural() {
        assertEquals("1 medición", contarMediciones(1))
        assertEquals("0 mediciones", contarMediciones(0))
        assertEquals("3 mediciones", contarMediciones(3))
    }

    @Test
    fun ping_unaSolaMuestra_jitterCero() {
        assertEquals(0.0, resumirPing(listOf(42.0)).jitterMs, 0.0)
    }
}
