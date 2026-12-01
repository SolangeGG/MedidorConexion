package com.tfi.medidorconexion

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

// La medición en curso y su resultado. Vive aparte de las pantallas: cambiar de pestaña, volver atrás
// o girar el celular no la interrumpe.
class MedidorViewModel(application: Application) : AndroidViewModel(application) {
    var midiendo by mutableStateOf(false)
        private set
    var etapa by mutableStateOf("")
        private set
    var resultado by mutableStateOf<ResultadoMedicion?>(null)
        private set

    // Cuántas mediciones se guardaron: al cambiar, se vuelve a leer el historial
    var guardadas by mutableIntStateOf(0)
        private set

    fun medir() = trabajar {
        resultado = null
        medirYEnviar(getApplication()) { etapa = it }
    }

    // Vuelve a enviar una medición que se hizo pero no se pudo guardar
    fun reintentarGuardado() {
        val actual = resultado ?: return
        val pendiente = actual.sinGuardar ?: return
        trabajar {
            etapa = "Enviando los resultados al servidor..."
            guardar(actual, pendiente)
        }
    }

    // Las pruebas tardan unos 30 segundos, por eso se hacen "en segundo plano"; de a una por vez
    private fun trabajar(tarea: suspend () -> ResultadoMedicion) {
        if (midiendo) return
        midiendo = true
        viewModelScope.launch {
            val terminada = tarea()
            resultado = terminada
            if (terminada.exito) guardadas++
            midiendo = false
        }
    }
}
