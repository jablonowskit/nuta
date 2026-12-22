package app.nuta.android

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * Trzyma procesor i Wi-Fi przy życiu także MIĘDZY utworami. Gdy dźwięk leci, usypianiu zapobiega
 * system audio, ale przy zmianie utworu player stoi, a my przez kilka sekund rozwiązujemy adres
 * strumienia w sieci — przy zablokowanym telefonie procesor mógł wtedy zasnąć i kolejka stawała
 * (zgłoszone 22.12.2026). `ExoPlayer.setWakeMode` tego nie załatwia: zwalnia blokadę przy pauzie
 * i w stanach ENDED/IDLE, czyli dokładnie w tej przerwie (sprawdzone w źródłach Media3 1.10.1).
 */
class PlaybackWakeLock(context: Context) {
    private val cpu = context.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nuta:playback")
        ?.apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION") // następca (LOW_LATENCY) działa tylko przy włączonym ekranie
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nuta:playback")
        ?.apply { setReferenceCounted(false) }

    // Bez limitu czasu: zwalnia Media3AudioPlayer po pauzie, końcu kolejki, błędzie i przy zamknięciu playera.
    @Suppress("WakelockTimeout")
    @Synchronized
    fun acquire() {
        cpu?.acquire()
        wifi?.acquire()
    }

    @Synchronized
    fun release() {
        if (cpu?.isHeld == true) cpu.release()
        if (wifi?.isHeld == true) wifi.release()
    }
}
