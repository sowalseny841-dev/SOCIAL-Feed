package com.socialfeed.app.calls

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Sortie du son pendant un appel, comme WhatsApp : oreillette Bluetooth ou casque filaire dès
 * qu'ils sont branchés, sinon écouteur du téléphone ; le haut-parleur quand on le demande.
 * Suit les branchements pendant l'appel (casque retiré → écouteur).
 */
class CallAudio(context: Context, private val onChange: (String) -> Unit = {}) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var speaker = false
    private var sco = false
    private val handler = Handler(Looper.getMainLooper())

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { route(speaker) }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { route(speaker) }
    }

    fun start() { runCatching { audio?.registerAudioDeviceCallback(callback, handler) } }

    /** Casque ou oreillette branché(e) ? (pas d'écran éteint contre l'oreille dans ce cas) */
    val headset: Boolean get() = current().let { it == "bluetooth" || it == "casque" }

    private fun outputs(): List<Int> =
        audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map { it.type } ?: emptyList()

    private fun current(): String {
        val o = outputs()
        return when {
            speaker -> "haut-parleur"
            o.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= 31 && it == AudioDeviceInfo.TYPE_BLE_HEADSET) } -> "bluetooth"
            o.any { it == AudioDeviceInfo.TYPE_WIRED_HEADSET || it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it == AudioDeviceInfo.TYPE_USB_HEADSET } -> "casque"
            else -> "écouteur"
        }
    }

    /** Choisit la sortie ; renvoie son nom (haut-parleur, bluetooth, casque, écouteur). */
    fun route(speakerOn: Boolean): String {
        speaker = speakerOn
        val a = audio ?: return "écouteur"
        val target = current()
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val wanted = when (target) {
                    "haut-parleur" -> listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    "bluetooth" -> listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
                    "casque" -> listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
                    else -> listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
                }
                val dev = a.availableCommunicationDevices.firstOrNull { it.type in wanted }
                if (dev != null) a.setCommunicationDevice(dev) else a.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                when (target) {
                    "bluetooth" -> {
                        a.isSpeakerphoneOn = false
                        if (!sco) { a.startBluetoothSco(); a.isBluetoothScoOn = true; sco = true }
                        Unit
                    }
                    else -> {
                        if (sco) { a.isBluetoothScoOn = false; a.stopBluetoothSco(); sco = false }
                        a.isSpeakerphoneOn = target == "haut-parleur"
                    }
                }
            }
        }.onFailure { Log.w("Calls", "sortie du son : ${it.message}") }
        Log.i("Calls", "son de l'appel : $target")
        onChange(target)
        return target
    }

    fun stop() {
        runCatching { audio?.unregisterAudioDeviceCallback(callback) }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) audio?.clearCommunicationDevice()
            else if (sco) {
                @Suppress("DEPRECATION") audio?.isBluetoothScoOn = false
                @Suppress("DEPRECATION") audio?.stopBluetoothSco()
                sco = false
            }
            Unit
        }
    }
}
