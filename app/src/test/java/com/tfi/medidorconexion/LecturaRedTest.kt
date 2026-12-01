package com.tfi.medidorconexion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LecturaRedTest {

    private val wifi = DatosRed(
        tipoConexion = "WIFI", nombreRed = "Casa", frecuenciaMhz = 5805, banda = "5 GHz",
        rssiDbm = -50, velocidadEnlaceMbps = 433
    )

    @Test
    fun valoresDesconocidos_quedanSinDato() {
        val limpia = limpiarDatos(wifi.copy(rssiDbm = -127, velocidadEnlaceMbps = -1, frecuenciaMhz = -1))
        assertNull(limpia.rssiDbm)
        assertNull(limpia.velocidadEnlaceMbps)
        assertNull(limpia.frecuenciaMhz)
        assertEquals(wifi, limpiarDatos(wifi))
    }

    @Test
    fun cambioDeConexion_seDetecta() {
        assertTrue(cambioLaConexion(wifi, DatosRed(tipoConexion = "MOVIL")))
        assertTrue(cambioLaConexion(wifi, wifi.copy(banda = "2,4 GHz")))
        assertTrue(cambioLaConexion(wifi, wifi.copy(nombreRed = "Otra")))
    }

    @Test
    fun variacionDeSenal_noEsCambioDeConexion() {
        assertFalse(cambioLaConexion(wifi, wifi.copy(rssiDbm = -65, velocidadEnlaceMbps = 200)))
        val movil = DatosRed(tipoConexion = "MOVIL", redMovil = "4G")
        assertFalse(cambioLaConexion(movil, movil.copy(redMovil = "5G")))
    }
}
