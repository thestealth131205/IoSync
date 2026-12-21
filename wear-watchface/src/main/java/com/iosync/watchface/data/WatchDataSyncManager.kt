package com.iosync.watchface.data

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import com.iosync.watchface.datalayer.CachedState
import com.iosync.watchface.datalayer.SmartHomeStateCache
import com.iosync.watchface.datalayer.WatchFaceConfigCache
import com.iosync.watchface.health.HealthDataCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.Locale
import kotlin.random.Random

private const val TAG = "WatchDataSyncManager"

/**
 * Zentraler Daten-Orchestrator auf der Uhr (ab v5).
 *
 * Früher pollte das Handy alle Werte und schickte sie per Data Layer an die Uhr.
 * Jetzt fragt die Uhr selbst:
 *  - die ioBroker-Datenpunkte (Slots, Pillen, Balken, Wetter-/Schlaf-Quelle)
 *    über den IoSync-Adapter ([WatchIoSyncClient])
 *  - das Wetter direkt über OpenWeather ([WatchWeatherService])
 * und schreibt Befehle (Pillen/Slider) direkt via setState an den Adapter.
 *
 * Health-Daten liegen ohnehin schon lokal (HealthDataCache); sie werden in die
 * vom Renderer gelesenen `phone*`-Felder gespiegelt, damit die bestehende
 * Renderer-Logik (Quelle "healthconnect") unverändert weiterläuft.
 *
 * Das Handy überträgt nur noch die Verbindungs-/Datenpunkt-Konfiguration
 * (siehe [WatchFaceConfigCache.updateConnectionFromDataMap]).
 *
 * Die Werte landen in [WatchFaceConfigCache] / [SmartHomeStateCache]; nach jedem
 * Update wird [invalidate] aufgerufen, damit der Renderer neu zeichnet.
 */
object WatchDataSyncManager {

    // Idle-Drosselung des Klipper-Pollings: steht der Drucker still, wird das
    // eingestellte Druck-Intervall mit diesem Faktor gestreckt (mind. KLIPPER_IDLE_MIN_SEC).
    private const val KLIPPER_IDLE_FACTOR = 4
    private const val KLIPPER_IDLE_MIN_SEC = 60

    // Mindest-Intervall des Klipper-Pollings WÄHREND eines aktiven Drucks (im Mittel).
    // Drucker und Uhr teilen sich EINE Bluetooth-Companion-Leitung; pollt die Uhr im
    // Sekundentakt, verdrängt sie den niedrig-prioren Handy-Akku-Push. 15 s im Mittel
    // entlasten die Leitung deutlich, ohne den Druckfortschritt spürbar zu verzögern.
    private const val KLIPPER_ACTIVE_MIN_SEC = 15

    // Akku-Sparen im Ambient-Modus: Im Ambient zeigt das Watchface nur Uhr + Wetter.
    // Datenpunkt-/Health-/Push-Abrufe pausieren, das Wetter-Intervall wird verdoppelt.
    private const val AMBIENT_INTERVAL_FACTOR = 2

    // Maximaler Aufschub des Push-Debounce: auch bei Dauer-Events wird spätestens nach
    // dieser Zeit garantiert ein runFetch ausgelöst.
    private const val PUSH_MAX_WAIT_MS = 1_000L
    // Während eines Drucks feuert der SSE-Stream im Sekundentakt (Drucker spiegelt
    // laufend Temperaturen/Fortschritt nach ioBroker). Die für die Uhr relevanten Slots
    // ändern sich dabei kaum → den erzwungenen runFetch auf max. alle 5 s bündeln, um die
    // BT-Leitung für den Handy-Akku-Push freizuhalten (Traffic entzerren).
    private const val PUSH_MAX_WAIT_PRINTING_MS = 5_000L

    // Befehls-Weiterleitung übers Handy: Schlägt der direkte HTTP-Befehl fehl (typisch,
    // wenn das Handy länger im Doze liegt und der Bluetooth-Internet-Proxy hängt), geht
    // der Befehl per MessageClient ans Handy, das ihn selbst an HA/ioBroker schickt.
    // Die Data-Layer-Nachricht weckt die App auch aus dem Doze.
    private const val PATH_RELAY_SET_STATE = "/iosync/phone/set_state"

    private var scope: CoroutineScope? = null
    private var fetchJob: Job? = null
    private var weatherJob: Job? = null
    private var healthJob: Job? = null
    private var pushJob: Job? = null
    private var pushDebounceJob: Job? = null
    // Zeitpunkt des letzten über den Push ausgelösten runFetch (für die Max-Wait-Garantie).
    @Volatile private var lastPushFetchAt = 0L
    private var klipperJob: Job? = null
    private var klipperProgressJob: Job? = null

    private var invalidate: (() -> Unit)? = null
    private var appContext: Context? = null
    private val fetchMutex = Mutex()

    @Volatile private var running = false
    @Volatile private var pushSignature = ""
    @Volatile private var klipperWsSignature = ""

    // Klipper-Abruf nur bei aktivem (eingeschaltetem) Display – spart Akku/Traffic,
    // wenn das Watchface aus oder im Ambient-Modus ist.
    @Volatile private var displayActive = true

    // Aktuelle Seite des Renderers (0=Haupt, 1=Seite2, 2=Seite3/Klipper).
    // Klipper-Daten werden nur bei Seite 3 abgerufen.
    @Volatile private var activePage = 0

    // Diagnose-Status (für die selbst-versteckende Diagnose-Anzeige im Renderer).
    @Volatile var lastFetchOk = false
    @Volatile var lastFetchError = ""
    @Volatile var lastFetchAt = 0L

    // ── Backend-Auswahl (IoSync Adapter vs. Home Assistant) ───────────────────
    // Home Assistant hat Vorrang, wenn aktiviert; sonst wird wie bisher der
    // IoSync-Adapter genutzt. Beide liefern dieselben generischen [CachedState]s,
    // sodass resolveAll() unverändert bleibt.

    private fun backendConfigured(c: WatchFaceConfigCache): Boolean =
        if (c.useHomeAssistant) c.haHost.isNotBlank() else c.ioUseAdapter && c.ioHost.isNotBlank()

    private suspend fun backendFetch(c: WatchFaceConfigCache): Result<List<CachedState>> =
        if (c.useHomeAssistant) WatchHomeAssistantClient.fetchDataPoints(c.haHost, c.haPort, c.haUseHttps, c.haToken)
        else WatchIoSyncClient.fetchDataPoints(c.ioHost, c.ioPort, c.ioUseHttps, c.ioUsername, c.ioPassword)

    private suspend fun directSetState(c: WatchFaceConfigCache, id: String, value: String, maxAttempts: Int): Result<Unit> =
        if (c.useHomeAssistant) WatchHomeAssistantClient.setState(c.haHost, c.haPort, c.haUseHttps, c.haToken, id, value, maxAttempts)
        else WatchIoSyncClient.setState(c.ioHost, c.ioPort, c.ioUseHttps, c.ioUsername, c.ioPassword, id, value, maxAttempts)

    /**
     * Befehl schreiben: erst ein direkter Versuch von der Uhr, bei Fehlschlag sofort
     * Weiterleitung übers Handy ([relaySetStateViaPhone]). Ist kein Handy verbunden
     * (Uhr nur im WLAN), wird direkt weiter wiederholt.
     * Alle Befehle senden absolute Werte (kein relatives Umschalten), ein doppelt
     * ankommender Befehl richtet daher keinen Schaden an.
     */
    private suspend fun backendSetState(c: WatchFaceConfigCache, id: String, value: String): Result<Unit> {
        val direct = directSetState(c, id, value, maxAttempts = 1)
        if (direct.isSuccess) return direct
        if (relaySetStateViaPhone(id, value)) return Result.success(Unit)
        return directSetState(c, id, value, maxAttempts = 2)
    }

    /** Schickt den Befehl ans Handy. true = mindestens ein Handy hat die Nachricht erhalten. */
    private suspend fun relaySetStateViaPhone(id: String, value: String): Boolean {
        val ctx = appContext ?: return false
        return try {
            val payload = JSONObject().apply { put("id", id); put("value", value) }
                .toString().toByteArray(Charsets.UTF_8)
            val nodes = Wearable.getNodeClient(ctx).connectedNodes.await()
            var delivered = false
            nodes.forEach { node ->
                runCatching {
                    Wearable.getMessageClient(ctx).sendMessage(node.id, PATH_RELAY_SET_STATE, payload).await()
                }.onSuccess { delivered = true }
            }
            if (delivered) Log.d(TAG, "Befehl $id=$value übers Handy weitergeleitet")
            delivered
        } catch (e: Exception) {
            Log.w(TAG, "Weiterleitung übers Handy fehlgeschlagen: ${e.message}")
            false
        }
    }

    fun start(context: Context, invalidate: () -> Unit) {
        if (running) return
        running = true
        this.invalidate = invalidate
        appContext = context.applicationContext
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        fetchJob   = s.launch { fetchLoop() }
        weatherJob = s.launch { weatherLoop() }
        healthJob  = s.launch { healthMirrorLoop() }
        pushJob    = s.launch { pushLoop() }
        klipperJob = s.launch { klipperLoop() }
        klipperProgressJob = s.launch { klipperProgressLoop() }
        Log.d(TAG, "WatchDataSyncManager gestartet")
    }

    fun stop() {
        running = false
        WatchIoSyncPushClient.stop()
        WatchKlipperProgressSocket.stop()
        pushSignature = ""
        klipperWsSignature = ""
        scope?.let { sc ->
            fetchJob?.cancel(); weatherJob?.cancel(); healthJob?.cancel()
            pushJob?.cancel(); pushDebounceJob?.cancel(); klipperJob?.cancel()
            klipperProgressJob?.cancel()
        }
        scope = null
    }

    /**
     * Display-Zustand melden. Bei ausgeschaltetem/ambient Display ruht der
     * Klipper-Abruf; beim Einschalten wird sofort einmal frisch abgerufen ([syncNow]).
     */
    fun setDisplayActive(active: Boolean) {
        val wasActive = displayActive
        displayActive = active
        // Beim Aufwachen (Ambient → Aktiv) sofort alle im Ambient pausierten
        // Abrufe nachholen, statt auf den nächsten Loop-Zyklus zu warten.
        if (active && !wasActive) syncNow()
    }

    /**
     * Aktive Seite melden (0=Haupt, 1=Seite2, 2=Seite3/Klipper).
     * Klipper-Daten werden nur abgerufen, wenn Seite 3 sichtbar ist.
     */
    fun setActivePage(page: Int) {
        val prev = activePage
        activePage = page
        // Beim Wechsel AUF Seite 3 sofort einmal abrufen, statt auf den nächsten
        // klipperLoop-Zyklus zu warten (der bei stillstehendem Drucker bis zu
        // KLIPPER_IDLE_MIN_SEC schläft → sonst „eingefrorene" Werte beim Öffnen).
        if (page == 2 && prev != 2 && displayActive) {
            scope?.launch { runKlipperFetch() }
        }
    }

    /** Sofortiger Einmal-Abruf (z.B. wenn das Display aktiviert wird). */
    fun syncNow() {
        scope?.launch {
            runFetch()
            runWeather()
            if (activePage == 2) runKlipperFetch()
        }
    }

    // ── Datenpunkt-Abruf ──────────────────────────────────────────────────────

    private suspend fun fetchLoop() {
        while (running) {
            try {
                val base = WatchFaceConfigCache.slotIntervalSec.coerceAtLeast(10)
                // Im Ambient-Modus sind Slots/Pillen/Balken nicht sichtbar → Abruf pausieren.
                if (displayActive) {
                    // Läuft der Echtzeit-Push und hat er innerhalb des Intervalls bereits
                    // frisch abgerufen, den periodischen Abruf überspringen → kein doppelter
                    // BT-Verkehr (relevant während eines Drucks, wenn der Push oft feuert).
                    val pushFresh = pushSignature.isNotEmpty() &&
                        System.currentTimeMillis() - lastPushFetchAt < base * 1_000L
                    if (!pushFresh) runFetch()
                }
                val interval = if (displayActive) base else base * AMBIENT_INTERVAL_FACTOR
                delay(withJitter(interval * 1_000L, 0.2))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "fetchLoop Ausnahme, Neuversuch in 30s: ${e.message}", e)
                delay(30_000L)
            }
        }
    }

    private suspend fun runFetch() {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c)) return
        fetchMutex.withLock {
            backendFetch(c).onSuccess { states ->
                resolveAll(states)
                lastFetchOk = true
                lastFetchError = ""
                lastFetchAt = System.currentTimeMillis()
                invalidate?.invoke()
            }.onFailure { e ->
                lastFetchOk = false
                lastFetchError = e.message ?: "Abruf fehlgeschlagen"
                lastFetchAt = System.currentTimeMillis()
                Log.e(TAG, "Datenpunkt-Abruf fehlgeschlagen: ${e.message}", e)
                invalidate?.invoke()
            }
        }
    }

    /** Alle datenpunktabhängigen Werte aus der abgerufenen Liste auflösen. */
    private fun resolveAll(states: List<CachedState>) {
        val c = WatchFaceConfigCache
        fun valueOf(id: String): String? =
            if (id.isBlank()) null else states.firstOrNull { it.id == id }?.value
        fun boolOf(id: String, current: Boolean): Boolean {
            val v = valueOf(id) ?: return current
            return v == "true" || v == "1"
        }

        // Volle Zustandsliste (Seite-1-Datenanzeige; Auswahl in SmartHomeStateCache.displayStates)
        if (c.showIoBrokerData) {
            SmartHomeStateCache.updateFromCachedStates(states)
        }

        // Seite-1 Custom-Slots
        if (c.showCustomSlots) {
            c.customSlot1Value = formatSlotValue(valueOf(c.conSlot1Id))
            c.customSlot2Value = formatSlotValue(valueOf(c.conSlot2Id))
            c.customSlot3Value = formatSlotValue(valueOf(c.conSlot3Id))
            c.customSlot4Value = formatSlotValue(valueOf(c.conSlot4Id))
        }

        // Seite-2 Slots + Balken
        c.p2Slot1Value = formatSlotValue(valueOf(c.conP2Slot1Id))
        c.p2Slot2Value = formatSlotValue(valueOf(c.conP2Slot2Id))
        c.p2Slot3Value = formatSlotValue(valueOf(c.conP2Slot3Id))
        c.p2Slot4Value = formatSlotValue(valueOf(c.conP2Slot4Id))
        if (c.conP2BarId.isNotBlank()) c.p2BarValue = formatSlotValue(valueOf(c.conP2BarId))
        // Farb-Streifen: rohen Hex-Wert NICHT formatieren (formatSlotValue würde ihn kürzen)
        if (c.conP2ColorId.isNotBlank()) valueOf(c.conP2ColorId)?.let { c.p2ColorValue = it }

        // Pillen-Status (aus Datenpunktwert)
        if (c.actionPillEnabled && c.actionPillIoBrokerId.isNotBlank()) {
            c.actionPillState = boolOf(c.actionPillIoBrokerId, c.actionPillState)
        }
        if (c.p2PillEnabled && c.p2PillIoBrokerId.isNotBlank()) {
            c.p2Pill1State = boolOf(c.p2PillIoBrokerId, c.p2Pill1State)
        }
        if (c.p2Pill2Enabled && c.p2Pill2IoBrokerId.isNotBlank()) {
            c.p2Pill2State = boolOf(c.p2Pill2IoBrokerId, c.p2Pill2State)
        }

        // Wetter-Temperatur aus ioBroker
        if (c.showWeather && c.weatherTempSource == "iobroker" && c.weatherIoBrokerId.isNotBlank()) {
            valueOf(c.weatherIoBrokerId)?.toDoubleOrNull()?.let {
                c.weatherTemp = it.toInt()
                c.weatherCondition = "clear"
            }
        }

        // Schlafdauer aus ioBroker
        if (c.sleepSource == "iobroker" && c.conSleepId.isNotBlank()) {
            valueOf(c.conSleepId)?.toDoubleOrNull()?.toInt()?.let {
                if (it > 0) c.phoneSleepMinutes = it
            }
        }

        // Boden-Komplikation 1 (ioBroker-Quelle)
        if (c.bc1UseIoBroker && c.conBc1Id.isNotBlank()) {
            c.bc1IoValue = formatSlotValue(valueOf(c.conBc1Id))
        }
        // Boden-Komplikation 2 (ioBroker-Quelle)
        if (c.bc2UseIoBroker && c.conBc2Id.isNotBlank()) {
            c.bc2IoValue = formatSlotValue(valueOf(c.conBc2Id))
        }

        // Heizungsplaner (9-Uhr-Overlay): Soll-/Ist-Temperatur + Modus
        if (c.heatingEnabled) {
            if (c.heatingTargetId.isNotBlank()) {
                valueOf(c.heatingTargetId)?.toFloatOrNull()?.let { c.heatingTargetValue = it }
            }
            if (c.heatingCurrentId.isNotBlank()) {
                valueOf(c.heatingCurrentId)?.toFloatOrNull()?.let { c.heatingCurrentValue = it }
            }
            if (c.heatingModeId.isNotBlank()) {
                valueOf(c.heatingModeId)?.let { c.heatingMode = it }
            }
        }
    }

    private fun formatSlotValue(value: String?): String {
        if (value == null) return "--"
        val num = value.toDoubleOrNull() ?: return value.take(6)
        return String.format(Locale.US, "%.1f", num)
    }

    // ── Wetter (OpenWeather direkt auf der Uhr) ───────────────────────────────

    private suspend fun weatherLoop() {
        while (running) {
            // Wetter wird auch im Ambient gezeigt → läuft weiter, dort aber mit
            // verdoppeltem Intervall (Akku sparen).
            var base = WatchFaceConfigCache.weatherIntervalSec.coerceAtLeast(60)
            if (!displayActive) base *= AMBIENT_INTERVAL_FACTOR
            var nextDelay = base * 1_000L
            try {
                if (!runWeather()) nextDelay = 60_000L
                delay(nextDelay)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "weatherLoop Ausnahme, Neuversuch in 60s: ${e.message}", e)
                delay(60_000L)
            }
        }
    }

    /** @return true bei Erfolg/übersprungen, false bei fehlgeschlagenem Abruf (kürzerer Retry). */
    private suspend fun runWeather(): Boolean {
        val c = WatchFaceConfigCache
        if (!c.showWeather || c.weatherTempSource != "openweather") return true
        if (!c.weatherUseFixed || c.weatherLat.isNaN() || c.weatherLon.isNaN()) return true
        var ok = true
        WatchWeatherService.fetchWeather(c.weatherLat, c.weatherLon)
            .onSuccess {
                c.weatherTemp = it.temperature
                c.weatherCondition = it.condition
                invalidate?.invoke()
            }
            .onFailure {
                Log.w(TAG, "Wetter-Abruf fehlgeschlagen: ${it.message}")
                ok = false
            }
        return ok
    }

    // ── Health-Spiegelung (lokale Sensoren → phone*-Felder) ───────────────────

    private suspend fun healthMirrorLoop() {
        var lastSeenHrTimestamp = 0L
        while (running) {
            try {
                // Health-Werte sind im Ambient nicht sichtbar → Spiegelung pausieren
                // und im Ambient mit verdoppeltem Intervall prüfen.
                if (!displayActive) {
                    delay(30_000L * AMBIENT_INTERVAL_FACTOR)
                    continue
                }
                val c = WatchFaceConfigCache
                var needsInvalidate = false

                // Herzfrequenz: nur bei neu eingetroffenen Werten (Passive Listener ~alle 10 min).
                // MeasureClient (kontinuierliche Messung) ist deaktiviert → kein Akku-Drain.
                val hrTs = HealthDataCache.lastHeartRateTimestamp
                if (hrTs != lastSeenHrTimestamp) {
                    lastSeenHrTimestamp = hrTs
                    c.phoneHeartRate = HealthDataCache.heartRate
                    needsInvalidate = true
                }

                // Kalorien, SpO2, Schlaf: ändern sich selten, trotzdem regelmäßig synchron halten.
                val newCal  = HealthDataCache.calories
                val newSpO2 = HealthDataCache.spO2
                if (c.phoneCalories != newCal || c.phoneSpO2 != newSpO2) {
                    c.phoneCalories = newCal
                    c.phoneSpO2     = newSpO2
                    needsInvalidate = true
                }
                if (c.sleepSource != "iobroker") {
                    val newSleep = HealthDataCache.sleepMinutes
                    if (c.phoneSleepMinutes != newSleep) {
                        c.phoneSleepMinutes = newSleep
                        needsInvalidate = true
                    }
                }

                if (needsInvalidate) {
                    c.phoneHealthLastReceived = System.currentTimeMillis()
                    invalidate?.invoke()
                }

                delay(30_000L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "healthMirrorLoop Ausnahme, Neuversuch in 30s: ${e.message}", e)
                delay(30_000L)
            }
        }
    }

    // ── Echtzeit-Push (optional, SSE vom Adapter) ─────────────────────────────

    private suspend fun pushLoop() {
        while (running) {
            try {
                val c = WatchFaceConfigCache
                // Echtzeit-Push hält das Funkmodul wach → im Ambient-Modus stoppen.
                // Nur für den IoSync-Adapter (SSE); Home Assistant pollt (noch) ohne Push.
                if (displayActive && !c.useHomeAssistant && c.ioUseAdapter && c.ioUsePush && c.ioHost.isNotBlank()) {
                    val sig = "${c.ioHost}|${c.ioPort}|${c.ioUseHttps}|${c.ioUsername}|${c.ioPassword}"
                    if (sig != pushSignature) {
                        pushSignature = sig
                        WatchIoSyncPushClient.start(
                            c.ioHost, c.ioPort, c.ioUseHttps, c.ioUsername, c.ioPassword,
                            onEvent = { onPushEventDebounced() }
                        )
                    }
                } else {
                    WatchIoSyncPushClient.stop()
                    pushSignature = ""
                }
                delay(60_000L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "pushLoop Ausnahme, Neuversuch in 30s: ${e.message}", e)
                delay(30_000L)
            }
        }
    }

    @Synchronized
    private fun onPushEventDebounced() {
        // Trailing-Debounce (150 ms Ruhe nach dem letzten Event) MIT Max-Wait-Garantie:
        // Während eines Drucks spiegelt der Drucker laufend wechselnde Datenpunkte nach
        // ioBroker → der SSE-Stream feuert schneller als 150 ms und der reine Debounce
        // würde nie auslaufen ("eingefrorene" Werte). Liegt der letzte Push-Fetch länger
        // als PUSH_MAX_WAIT_MS zurück, wird der wartende Job NICHT mehr zurückgesetzt,
        // sodass spätestens nach ~1 s garantiert ein runFetch läuft.
        val now = System.currentTimeMillis()
        // Während eines Drucks die SSE-Flut stärker bündeln (5 s statt 1 s), damit der
        // erzwungene Abruf die BT-Leitung nicht dauernd belegt.
        val maxWait = if (WatchFaceConfigCache.klipperIsActive)
            PUSH_MAX_WAIT_PRINTING_MS else PUSH_MAX_WAIT_MS
        if (pushDebounceJob?.isActive == true && now - lastPushFetchAt < maxWait) {
            pushDebounceJob?.cancel()
        }
        if (pushDebounceJob?.isActive == true) return
        pushDebounceJob = scope?.launch {
            delay(150L)
            lastPushFetchAt = System.currentTimeMillis()
            runFetch()
        }
    }

    // ── Befehle (setState direkt an den Adapter) ──────────────────────────────

    /** Aktions-Pille (Seite 1) schalten. */
    fun toggleActionPill() {
        val c = WatchFaceConfigCache
        sendPillCommand(
            id = c.actionPillIoBrokerId,
            valueMode = c.actionPillValueMode,
            fixedValue = c.actionPillFixedValue,
            currentState = c.actionPillState,
            applyState = { c.actionPillState = it }
        )
    }

    /** Seite-2-Pille 1 schalten. */
    fun toggleP2Pill1() {
        val c = WatchFaceConfigCache
        sendPillCommand(
            id = c.p2PillIoBrokerId,
            valueMode = c.p2PillValueMode,
            fixedValue = c.p2PillFixedValue,
            currentState = c.p2Pill1State,
            applyState = { c.p2Pill1State = it }
        )
    }

    /** Seite-2-Pille 2 schalten. */
    fun toggleP2Pill2() {
        val c = WatchFaceConfigCache
        sendPillCommand(
            id = c.p2Pill2IoBrokerId,
            valueMode = c.p2Pill2ValueMode,
            fixedValue = c.p2Pill2FixedValue,
            currentState = c.p2Pill2State,
            applyState = { c.p2Pill2State = it }
        )
    }

    /** Slider-/Balken-Wert (Seite 2) in den ioBroker-Datenpunkt schreiben. */
    fun setBarValue(value: Int) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || c.conP2BarId.isBlank()) return
        c.p2BarValue = value.toString()
        invalidate?.invoke()
        scope?.launch {
            backendSetState(c, c.conP2BarId, value.toString())
        }
    }

    /** Farb-Wert (Seite 2, RGB-Hex wie "FF0000") in den ioBroker-Datenpunkt schreiben. */
    fun setColorValue(hex: String) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || c.conP2ColorId.isBlank()) return
        // Optimistisch lokal aktualisieren für sofortiges Feedback
        c.p2ColorValue = hex
        invalidate?.invoke()
        scope?.launch {
            backendSetState(c, c.conP2ColorId, hex)
                .onFailure { Log.e(TAG, "setColorValue($hex) fehlgeschlagen: ${it.message}") }
        }
    }

    /** Weißton-Wert (Kelvin, z.B. "3300") in den konfigurierten Datenpunkt/Entity schreiben. */
    fun setColorTempValue(kelvin: String) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || c.conP2ColorTempId.isBlank()) return
        scope?.launch {
            backendSetState(c, c.conP2ColorTempId, kelvin)
                .onFailure { Log.e(TAG, "setColorTempValue($kelvin) fehlgeschlagen: ${it.message}") }
        }
    }

    /**
     * Soll-Temperatur des Heizungsplaners (9-Uhr-Overlay) um [delta] °C ändern
     * (+/- Buttons). Schreibt optimistisch lokal, dann an den konfigurierten
     * Datenpunkt/Entity (iosync- oder HA-Backend, wie bei jedem anderen Slot).
     */
    fun adjustHeatingTarget(delta: Float) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || c.heatingTargetId.isBlank()) return
        val base = if (c.heatingTargetValue.isNaN()) (c.heatingMin + c.heatingMax) / 2f else c.heatingTargetValue
        val newValue = (base + delta).coerceIn(c.heatingMin, c.heatingMax)
        c.heatingTargetValue = newValue
        invalidate?.invoke()
        val formatted = if (newValue % 1f == 0f) newValue.toInt().toString()
            else String.format(Locale.US, "%.1f", newValue)
        scope?.launch {
            backendSetState(c, c.heatingTargetId, formatted)
                .onFailure { Log.e(TAG, "adjustHeatingTarget($formatted) fehlgeschlagen: ${it.message}") }
        }
    }

    /** Betriebsmodus des Heizungsplaners setzen ("off" | "auto" | "heat"). */
    fun setHeatingMode(mode: String) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || c.heatingModeId.isBlank()) return
        val previous = c.heatingMode
        c.heatingMode = mode
        invalidate?.invoke()
        scope?.launch {
            backendSetState(c, c.heatingModeId, mode)
                .onFailure {
                    Log.e(TAG, "setHeatingMode($mode) fehlgeschlagen: ${it.message}")
                    c.heatingMode = previous
                    invalidate?.invoke()
                }
        }
    }

    /** LED-Button (Seite 3) schalten. Unterstützt G-Code und Moonraker Power-API (Tasmota). */
    fun toggleKlipperLed() {
        val c = WatchFaceConfigCache
        if (c.klipperHost.isBlank()) return
        val newState = !c.klipperLedState
        c.klipperLedState = newState
        invalidate?.invoke()
        scope?.launch {
            if (c.klipperLedType == "tasmota_power") {
                if (c.klipperLedPowerDevice.isBlank()) { c.klipperLedState = !newState; invalidate?.invoke(); return@launch }
                WatchKlipperClient.setPowerDevice(c.klipperHost, c.klipperPort, c.klipperLedPowerDevice, newState, c.klipperApiKey)
                    .onFailure {
                        Log.e(TAG, "LED-Power-API fehlgeschlagen: ${it.message}")
                        c.klipperLedState = !newState
                        invalidate?.invoke()
                    }
            } else {
                val gcode = if (newState) c.klipperLedGcodeOn else c.klipperLedGcodeOff
                if (gcode.isBlank()) { c.klipperLedState = !newState; invalidate?.invoke(); return@launch }
                WatchKlipperClient.sendGcode(c.klipperHost, c.klipperPort, gcode, c.klipperApiKey)
                    .onFailure {
                        Log.e(TAG, "Klipper-LED-G-Code fehlgeschlagen: ${it.message}")
                        c.klipperLedState = !newState
                        invalidate?.invoke()
                    }
            }
        }
    }

    /** Chamber-Heater-Button (Seite 3) schalten. */
    fun toggleKlipperChamberHeat() {
        val c = WatchFaceConfigCache
        if (c.klipperHost.isBlank()) return
        val gcode = if (c.klipperHeatType == "heater_generic") {
            val target = if (c.klipperChamberHeatState) 0 else c.klipperHeatTargetTemp
            "SET_HEATER_TEMPERATURE HEATER=${c.klipperHeatHeaterName} TARGET=$target"
        } else {
            if (c.klipperChamberHeatState) c.klipperChamberHeatGcodeOff else c.klipperChamberHeatGcodeOn
        }
        if (gcode.isBlank()) return
        val newState = !c.klipperChamberHeatState
        c.klipperChamberHeatState = newState
        invalidate?.invoke()
        scope?.launch {
            WatchKlipperClient.sendGcode(c.klipperHost, c.klipperPort, gcode, c.klipperApiKey)
                .onFailure {
                    Log.e(TAG, "Klipper-Heater-G-Code fehlgeschlagen: ${it.message}")
                    c.klipperChamberHeatState = !newState
                    invalidate?.invoke()
                }
        }
    }

    /** Bauteil-Lüfter (Seite 3) auf [percent] % setzen (M106 S0–255). */
    fun setKlipperFan(percent: Int) {
        val c = WatchFaceConfigCache
        if (c.klipperHost.isBlank()) return
        val pct = percent.coerceIn(0, 100)
        val sVal = Math.round(pct * 255f / 100f)
        // Optimistisches UI-Update
        c.klipperFanPercent = pct.toFloat()
        invalidate?.invoke()
        scope?.launch {
            WatchKlipperClient.sendGcode(c.klipperHost, c.klipperPort, "M106 S$sVal", c.klipperApiKey)
                .onFailure { Log.e(TAG, "Klipper-Lüfter-G-Code fehlgeschlagen: ${it.message}") }
        }
    }

    /** Seite-3-Pille (Klipper) schalten. */
    fun toggleP3Pill() {
        val c = WatchFaceConfigCache
        if (c.klipperHost.isBlank()) return
        val gcode = if (c.p3PillState) c.p3PillGcodeOff else c.p3PillGcodeOn
        if (gcode.isBlank()) return
        val newState = !c.p3PillState
        // Optimistisches UI-Update
        c.p3PillState = newState
        invalidate?.invoke()
        scope?.launch {
            WatchKlipperClient.sendGcode(c.klipperHost, c.klipperPort, gcode, c.klipperApiKey)
                .onFailure {
                    Log.e(TAG, "Klipper-G-Code fehlgeschlagen: ${it.message}")
                    // Rollback
                    c.p3PillState = !newState
                    invalidate?.invoke()
                }
        }
    }

    // ── Klipper-Abruf (Seite 3 Pille) ────────────────────────────────────────

    private suspend fun klipperLoop() {
        while (running) {
            try {
                // Klipper-Daten nur abrufen wenn Display aktiv UND Seite 3 sichtbar.
                if (displayActive && activePage == 2) runKlipperFetch()
                // Während eines aktiven Drucks mindestens KLIPPER_ACTIVE_MIN_SEC (15 s)
                // pollen – nicht im Sekundentakt –, um die gemeinsame BT-Leitung für den
                // Handy-Akku-Push freizuhalten. Steht der Drucker still, noch deutlich
                // seltener (Faktor 4, mind. 60 s).
                val baseInterval = WatchFaceConfigCache.klipperIntervalSec.coerceAtLeast(3)
                val interval = if (WatchFaceConfigCache.klipperIsActive) {
                    baseInterval.coerceAtLeast(KLIPPER_ACTIVE_MIN_SEC)
                } else {
                    (baseInterval * KLIPPER_IDLE_FACTOR).coerceAtLeast(KLIPPER_IDLE_MIN_SEC)
                }
                // ±20 % Jitter (im Mittel = interval), damit der Klipper-Abruf nicht
                // dauerhaft mit Datenpunkt-/Wetter-Abruf zusammenfällt.
                delay(withJitter(interval * 1_000L, 0.2))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "klipperLoop Ausnahme, Neuversuch in 30s: ${e.message}", e)
                delay(30_000L)
            }
        }
    }

    private suspend fun runKlipperFetch() {
        val c = WatchFaceConfigCache
        if (!c.klipperEnabled || c.klipperHost.isBlank()) return

        var changed = false

        // ── Alle Printer-Objekte in EINER kombinierten HTTP-Anfrage ───────────
        // (Druckdaten, Chamber-Target, P3-Pille, G-Code-LED – alles zusammen)
        val ledObjForCombined = if (c.klipperLedType != "tasmota_power") c.klipperLedObject else ""
        val ledFieldForCombined = if (c.klipperLedType != "tasmota_power") c.klipperLedField else ""

        WatchKlipperClient.queryCombined(
            host          = c.klipperHost,
            port          = c.klipperPort,
            chamberObject = c.klipperChamberObject,
            p3PillObject  = if (c.p3PillEnabled) c.p3PillObject else "",
            p3PillField   = if (c.p3PillEnabled) c.p3PillField else "",
            ledObject     = ledObjForCombined,
            ledField      = ledFieldForCombined,
            apiKey        = c.klipperApiKey
        ).onSuccess { data ->
            c.klipperIsActive      = data.isActive
            c.klipperPrintProgress = data.progress
            c.klipperNozzleTemp    = data.nozzleTemp
            c.klipperNozzleTarget  = data.nozzleTarget
            c.klipperBedTemp       = data.bedTemp
            c.klipperBedTarget     = data.bedTarget
            c.klipperChamberTemp   = data.chamberTemp
            c.klipperSpeedMms      = data.speedMms
            c.klipperFanPercent    = data.fanPercent
            changed = true

            // Chamber-Heater-Status direkt aus derselben Antwort
            if (c.klipperChamberObject.isNotBlank()) {
                val on = data.chamberHeatTarget > 0f
                if (c.klipperChamberHeatState != on) { c.klipperChamberHeatState = on; }
            }

            // P3-Pille
            data.p3PillValue?.let { raw ->
                val state = raw == "true" || raw == "1" || raw == "1.0"
                if (c.p3PillState != state) c.p3PillState = state
            }

            // G-Code-LED (nicht Tasmota)
            data.ledValue?.let { raw ->
                val state = raw == "true" || raw == "1" || raw == "1.0" ||
                            raw.toDoubleOrNull()?.let { it > 0 } == true
                if (c.klipperLedState != state) c.klipperLedState = state
            }
        }.onFailure {
            Log.w(TAG, "Klipper-Kombiniert-Abruf fehlgeschlagen: ${it.message}")
        }

        // ── Tasmota Power-Device: eigener Endpunkt, bleibt separate Anfrage ──
        if (c.klipperLedType == "tasmota_power" && c.klipperLedPowerDevice.isNotBlank()) {
            WatchKlipperClient.queryPowerDeviceStatus(c.klipperHost, c.klipperPort, c.klipperLedPowerDevice, c.klipperApiKey)
                .onSuccess { state ->
                    if (c.klipperLedState != state) { c.klipperLedState = state; changed = true }
                }.onFailure { Log.w(TAG, "LED-Power-Status fehlgeschlagen: ${it.message}") }
        }

        if (changed) invalidate?.invoke()
    }

    // ── Klipper-Druckfortschritt für Seite-1-Komplikation (WebSocket) ─────────
    //
    // Unabhängig vom Seite-3-Polling: sobald die rechte Boden-Komplikation auf
    // "klipper_progress" steht und ein Klipper-Host konfiguriert ist, wird ein
    // eigener Moonraker-WebSocket geöffnet, der NUR display_status.progress
    // abonniert. Im Ambient-Modus (Display aus) wird er geschlossen (Akku sparen).
    private suspend fun klipperProgressLoop() {
        while (running) {
            try {
                val c = WatchFaceConfigCache
                val want = displayActive &&
                    !c.bc2UseIoBroker &&
                    c.bc2Metric == "klipper_progress" &&
                    c.klipperHost.isNotBlank()
                if (want) {
                    val sig = "${c.klipperHost}|${c.klipperPort}|${c.klipperApiKey}"
                    if (sig != klipperWsSignature) {
                        klipperWsSignature = sig
                        WatchKlipperProgressSocket.start(c.klipperHost, c.klipperPort, c.klipperApiKey) { progress ->
                            if (c.bc2KlipperProgress != progress) {
                                c.bc2KlipperProgress = progress
                                invalidate?.invoke()
                            }
                        }
                    }
                } else {
                    WatchKlipperProgressSocket.stop()
                    klipperWsSignature = ""
                }
                delay(30_000L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "klipperProgressLoop Ausnahme, Neuversuch in 30s: ${e.message}", e)
                delay(30_000L)
            }
        }
    }

    /**
     * Streut [ms] zufällig um ±[fraction] (Mittelwert bleibt [ms]). Verhindert, dass
     * Klipper-, Datenpunkt- und Wetter-Abruf während eines Drucks im selben Moment
     * auf die gemeinsame BT-Leitung gehen (Traffic entzerren).
     */
    private fun withJitter(ms: Long, fraction: Double): Long {
        val delta = (ms * fraction).toLong()
        if (delta <= 0) return ms
        return ms - delta + Random.nextLong(2 * delta + 1)
    }

    private fun sendPillCommand(
        id: String,
        valueMode: String,
        fixedValue: String,
        currentState: Boolean,
        applyState: (Boolean) -> Unit
    ) {
        val c = WatchFaceConfigCache
        if (!backendConfigured(c) || id.isBlank()) return
        val valueToSend = when (valueMode) {
            "true"   -> "true"
            "false"  -> "false"
            "fixed"  -> fixedValue
            "toggle" -> if (currentState) "false" else "true"
            else     -> return
        }
        val newState = when (valueMode) {
            "toggle" -> !currentState
            "true"   -> true
            "false"  -> false
            else     -> currentState
        }
        // Optimistisches UI-Update; bei Fehlschlag zurücksetzen.
        applyState(newState)
        invalidate?.invoke()
        scope?.launch {
            backendSetState(c, id, valueToSend).onFailure {
                Log.e(TAG, "Pillen-Befehl fehlgeschlagen: ${it.message}")
                applyState(currentState)
                invalidate?.invoke()
            }
        }
    }
}
