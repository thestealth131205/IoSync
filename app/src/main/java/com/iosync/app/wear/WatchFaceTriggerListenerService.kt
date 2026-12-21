package com.iosync.app.wear

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.iosync.app.data.network.HomeAssistantClient
import com.iosync.app.data.network.IoSyncClient
import com.iosync.app.data.sleep.HealthySleep
import com.iosync.app.data.sync.IoSyncSyncService
import com.iosync.app.ui.viewmodel.MainViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import javax.inject.Inject

private const val TAG = "WFTriggerListener"
private const val PATH_NTP_OFFSET_FROM_WATCH = "/iosync/watchface/ntp_offset"
private const val KEY_NTP_OFFSET_MS          = "ntp_offset_ms"
private const val PATH_REQUEST_BATTERY       = "/iosync/phone/request_battery"
// Von der Uhr weitergeleiteter Befehl (JSON {id, value}), wenn ihr direkter HTTP-Weg scheitert
private const val PATH_RELAY_SET_STATE       = "/iosync/phone/set_state"
// Schlaf-/Wach-Status der Healthy-Uhr-App, vom Watchface weitergereicht (HealthySleepStateProvider)
private const val PATH_HEALTHY_SLEEP_STATE   = "/iosync/watch/healthy_sleep"
private const val KEY_SLEEPING               = "sleeping"
private const val KEY_CHANGED_AT             = "changed_at"
private const val KEY_SLEEP_START            = "sleep_start"
private const val KEY_SLEEP_END              = "sleep_end"

/**
 * Empfängt den von der Uhr selbst ermittelten NTP-Offset und legt ihn im DataStore ab.
 *
 * Ab v5 schaltet die Uhr ioBroker-Datenpunkte (Pillen, Slider) direkt am Adapter –
 * die früheren Trigger-Messages (Aktions-Pille, Seite-2-Pillen, Slider) und die
 * Refresh-Anforderung entfallen daher. Übrig bleibt der NTP-Offset, den die Uhr
 * weiterhin ans Handy meldet (zur Anzeige / Abgleich).
 *
 * Ab v5.3 zusätzlich: Schlaf-/Wach-Status der Healthy-Uhr-App → Home Assistant ([HealthySleep]).
 *
 * Ab v5.4.2: Befehls-Weiterleitung. Kommt die Uhr nicht direkt an HA/ioBroker (Handy
 * länger im Doze → BT-Internet-Proxy hängt), schickt sie den Befehl hierher und die App
 * führt ihn mit ihrer eigenen Netzwerkverbindung aus.
 */
@AndroidEntryPoint
class WatchFaceTriggerListenerService : WearableListenerService() {

    @Inject lateinit var dataStore: DataStore<Preferences>
    @Inject lateinit var wearDataLayerService: WearDataLayerService
    @Inject lateinit var homeAssistantClient: HomeAssistantClient
    @Inject lateinit var ioSyncClient: IoSyncClient

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        dataEvents.forEach { event ->
            if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == PATH_HEALTHY_SLEEP_STATE) {
                val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                val sleeping = dataMap.getBoolean(KEY_SLEEPING)
                Log.d(TAG, "Schlafstatus von Healthy empfangen: ${if (sleeping) "schläft" else "wach"}")
                // Blockierend speichern: der Dienst kann direkt nach onDataChanged beendet werden.
                runBlocking {
                    HealthySleep.onStateFromWatch(
                        context    = this@WatchFaceTriggerListenerService,
                        dataStore  = dataStore,
                        sleeping   = sleeping,
                        changedAt  = dataMap.getLong(KEY_CHANGED_AT, System.currentTimeMillis()),
                        sleepStart = dataMap.getLong(KEY_SLEEP_START, 0L).takeIf { it > 0 },
                        sleepEnd   = dataMap.getLong(KEY_SLEEP_END, 0L).takeIf { it > 0 }
                    )
                }
            } else if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == PATH_NTP_OFFSET_FROM_WATCH) {
                val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                val offsetMs = dataMap.getLong(KEY_NTP_OFFSET_MS, Long.MIN_VALUE)
                if (offsetMs != Long.MIN_VALUE) {
                    Log.d(TAG, "NTP-Offset von Uhr empfangen: $offsetMs ms")
                    // Blockierend: bei per Wear-Event gestartetem Prozess würde onDestroy
                    // einen asynchronen Schreibvorgang sonst abbrechen.
                    runBlocking {
                        dataStore.edit { prefs ->
                            prefs[MainViewModel.KEY_NTP_OFFSET_FROM_WATCH] = offsetMs
                        }
                    }
                }
            }
        }
        dataEvents.release()
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == PATH_RELAY_SET_STATE) {
            // Blockierend: der Dienst kann direkt nach onMessageReceived beendet werden.
            runBlocking { relaySetState(event.data) }
            return
        }
        if (event.path == PATH_REQUEST_BATTERY) {
            Log.d(TAG, "Akku-Anfrage von Uhr empfangen → sofortiger Akku-Push")
            // Direkt hier senden: Nach langem Doze ist der Akku-Loop des Sync-Service
            // eingeschlafen oder der Service beendet, und startForegroundService() aus dem
            // Hintergrund verbietet Android 12+ (ForegroundServiceStartNotAllowedException).
            runBlocking { pushBatteryDirect() }
            // Sync-Service wiederbeleben, falls erlaubt (z.B. Akku-Optimierung deaktiviert).
            try {
                IoSyncSyncService.syncNow(this)
            } catch (e: Exception) {
                Log.w(TAG, "Sync-Service konnte nicht aus dem Hintergrund starten: ${e.message}")
            }
        }
    }

    /** Führt einen von der Uhr weitergeleiteten Befehl über das aktive Backend aus. */
    private suspend fun relaySetState(data: ByteArray) {
        try {
            val json = JSONObject(String(data, Charsets.UTF_8))
            val id = json.getString("id")
            val value = json.getString("value")
            val prefs = dataStore.data.first()
            val haHost = prefs[MainViewModel.KEY_HA_HOST] ?: ""
            val result = if ((prefs[MainViewModel.KEY_USE_HOME_ASSISTANT] ?: false) && haHost.isNotBlank()) {
                homeAssistantClient.setState(
                    haHost,
                    prefs[MainViewModel.KEY_HA_PORT] ?: 8123,
                    prefs[MainViewModel.KEY_HA_USE_HTTPS] ?: false,
                    prefs[MainViewModel.KEY_HA_TOKEN] ?: "",
                    id, value
                )
            } else {
                val ioHost = prefs[MainViewModel.KEY_IOSYNC_HOST] ?: ""
                if (ioHost.isBlank()) return
                ioSyncClient.setState(
                    ioHost,
                    prefs[MainViewModel.KEY_IOSYNC_PORT] ?: 7443,
                    prefs[MainViewModel.KEY_IOSYNC_USE_HTTPS] ?: false,
                    prefs[MainViewModel.KEY_IOSYNC_USERNAME] ?: "",
                    prefs[MainViewModel.KEY_IOSYNC_PASSWORD] ?: "",
                    id, value
                )
            }
            result
                .onSuccess { Log.d(TAG, "Weitergeleiteter Befehl ausgeführt: $id=$value") }
                .onFailure { Log.w(TAG, "Weitergeleiteter Befehl fehlgeschlagen ($id): ${it.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "Weitergeleiteter Befehl ungültig: ${e.message}")
        }
    }

    private suspend fun pushBatteryDirect() {
        try {
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0 || scale <= 0) return
            val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            val showBattery = dataStore.data.first()[MainViewModel.KEY_WF_SHOW_PHONE_BATTERY] ?: false
            wearDataLayerService.syncPhoneBatteryToWear(level * 100 / scale, isCharging, showBattery)
        } catch (e: Exception) {
            Log.w(TAG, "Direkter Akku-Push fehlgeschlagen: ${e.message}")
        }
    }
}
