package com.tfi.medidorconexion

import android.Manifest
import android.content.Context
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

// Complementa la lectura de InfoRed.kt: descarta valores que no son datos reales y reconoce
// el 5G que funciona apoyado en la red 4G
suspend fun leerRed(context: Context): DatosRed {
    val red = limpiarDatos(leerDatosRed(context))
    return if (red.redMovil == "4G" && es5GSobre4G(context)) red.copy(redMovil = "5G") else red
}

// Cuando Android no conoce un dato devuelve valores como -127 dBm o -1 Mbps: se tratan como "no disponible"
fun limpiarDatos(red: DatosRed): DatosRed = red.copy(
    rssiDbm = red.rssiDbm?.takeIf { it in -126..-1 },
    velocidadEnlaceMbps = red.velocidadEnlaceMbps?.takeIf { it > 0 },
    frecuenciaMhz = red.frecuenciaMhz?.takeIf { it > 0 },
    rsrpDbm = red.rsrpDbm?.takeIf { it in -160..-1 }
)

// Indica si entre dos lecturas se pasó a otro tipo de conexión, a otra red Wi-Fi o a otra banda
fun cambioLaConexion(antes: DatosRed, despues: DatosRed): Boolean =
    antes.tipoConexion != despues.tipoConexion ||
        (antes.tipoConexion == "WIFI" && (antes.nombreRed != despues.nombreRed || antes.banda != despues.banda))

// En el 5G "no autónomo" (apoyado en la red 4G) Android informa la red como 4G (LTE); el aviso de lo que
// se muestra en pantalla sí lo distingue. Existe desde Android 11
private suspend fun es5GSobre4G(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    if (!tienePermiso(context, Manifest.permission.READ_PHONE_STATE)) return false
    val telefonia = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    return try {
        // Android entrega el dato enseguida; si no llega, se queda con lo informado
        withTimeoutOrNull(1500) {
            val aviso = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                avisoDePantalla(context, telefonia)
            } else {
                avisoDePantallaAndroid11(telefonia)
            }
            aviso.overrideNetworkType in listOf(
                TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
                4, // OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE (Android 11)
                5  // OVERRIDE_NETWORK_TYPE_NR_ADVANCED (Android 12 en adelante)
            )
        } ?: false
    } catch (e: SecurityException) {
        false
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private suspend fun avisoDePantalla(context: Context, telefonia: TelephonyManager): TelephonyDisplayInfo =
    suspendCancellableCoroutine { espera ->
        val oyente = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                telefonia.unregisterTelephonyCallback(this)
                if (espera.isActive) espera.resume(info)
            }
        }
        telefonia.registerTelephonyCallback(context.mainExecutor, oyente)
        espera.invokeOnCancellation { telefonia.unregisterTelephonyCallback(oyente) }
    }

@Suppress("DEPRECATION")
@RequiresApi(Build.VERSION_CODES.R)
private suspend fun avisoDePantallaAndroid11(telefonia: TelephonyManager): TelephonyDisplayInfo =
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { espera ->
            val oyente = object : PhoneStateListener() {
                @Deprecated("Reemplazado en Android 12 por TelephonyCallback")
                override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                    telefonia.listen(this, LISTEN_NONE)
                    if (espera.isActive) espera.resume(info)
                }
            }
            telefonia.listen(oyente, PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED)
            espera.invokeOnCancellation { telefonia.listen(oyente, PhoneStateListener.LISTEN_NONE) }
        }
    }
