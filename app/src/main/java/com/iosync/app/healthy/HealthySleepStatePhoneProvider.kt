package com.iosync.app.healthy

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.core.DataStore
import com.iosync.app.data.sleep.HealthySleep
import com.iosync.app.wear.WearDataLayerService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit

private const val TAG = "HealthySleepStatePhone"

private const val HEALTHY_PACKAGE = "de.letheapp.healthy"

/** SHA-256 des Release-Zertifikats von Healthy (CN=Healthy, O=letheapp) — gleich wie beim Watchface-Provider. */
private val HEALTHY_CERT_SHA256: ByteArray =
    "8F9DF927F469A1CD4CD34890D5AB1E56297EE26D1394E8812A36AAFBED5A673B"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private const val METHOD_SLEEP_STATE = "sleepState"

// Schlüssel des Aufrufs — gleich in Healthy (app/oura/OuraIoSyncBridge).
private const val EXTRA_SLEEPING = "sleeping"
private const val EXTRA_CHANGED_AT = "changedAt"
private const val EXTRA_SLEEP_START = "sleepStart"
private const val EXTRA_SLEEP_END = "sleepEnd"
private const val RESULT_OK = "ok"
private const val RESULT_ERROR = "error"

/**
 * Empfängt den Schlaf-/Wach-Status direkt von der Healthy-App auf demselben Handy — für Nutzer,
 * die statt der Healthy-Uhr einen Oura Ring als Schlafquelle gewählt haben. Dessen Schlafauswertung
 * läuft komplett auf dem Ring; Healthy erfährt davon erst beim nächsten Bluetooth-Abgleich, meldet
 * den Status also rückwirkend, nicht in dem Moment, in dem man tatsächlich einschläft.
 *
 * Healthy und IoSync haben verschiedene Paket-IDs und Signaturen, der Data Layer verbindet sie
 * nicht — deshalb ruft Healthy diesen Provider auf dem Handy direkt auf (ContentResolver.call), so
 * wie es die Healthy-Uhr-App bereits beim Watchface tut ([HealthySleepStateProvider]). Angenommen
 * wird nur, was nachweislich von Healthy kommt (Paketname + Signatur).
 *
 * Reicht die Dauer der letzten Nacht zusätzlich per Data Layer an die Uhr weiter
 * ([WearDataLayerService.syncHealthySleepFromRingToWear]): Der Ring hat die Daten nie ins eigene
 * Health Connect der Uhr geschrieben, eine eigene Abfrage dort liefert deshalb nie etwas — die Uhr
 * zeigt stattdessen diesen vom Handy übernommenen Wert.
 */
class HealthySleepStatePhoneProvider : ContentProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun dataStore(): DataStore<Preferences>
        fun wearDataLayerService(): WearDataLayerService
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method != METHOD_SLEEP_STATE) return failure("Unbekannte Methode $method")
        val ctx = context ?: return failure("Kein Context")
        val caller = callingPackage
        if (caller != HEALTHY_PACKAGE || !isHealthy(ctx, caller)) {
            Log.w(TAG, "Schlafstatus von $caller abgelehnt")
            return failure("Absender nicht Healthy")
        }
        if (extras == null || !extras.containsKey(EXTRA_SLEEPING)) return failure("Kein Status")

        val sleeping = extras.getBoolean(EXTRA_SLEEPING)
        val changedAt = extras.getLong(EXTRA_CHANGED_AT, System.currentTimeMillis())
        val sleepStart = extras.getLong(EXTRA_SLEEP_START, 0L).takeIf { it > 0 }
        val sleepEnd = extras.getLong(EXTRA_SLEEP_END, 0L).takeIf { it > 0 }
        Log.d(TAG, "Healthy meldet direkt (Handy): ${if (sleeping) "schläft" else "wach"}")

        return try {
            val deps = EntryPointAccessors.fromApplication(ctx.applicationContext, Dependencies::class.java)
            runBlocking {
                HealthySleep.onStateFromWatch(
                    context = ctx.applicationContext,
                    dataStore = deps.dataStore(),
                    sleeping = sleeping,
                    changedAt = changedAt,
                    sleepStart = sleepStart,
                    sleepEnd = sleepEnd,
                )
                // Nur die "wach"-Meldung trägt eine fertige Nacht (sleepStart UND sleepEnd); die
                // vorangehende "schläft"-Meldung für dieselbe Nacht liefert sleepEnd noch nicht —
                // dann nur die Markierung setzen, ohne die zuletzt gezeigte Dauer zu überschreiben.
                val minutes = if (sleepStart != null && sleepEnd != null) {
                    TimeUnit.MILLISECONDS.toMinutes(sleepEnd - sleepStart).toInt()
                } else {
                    null
                }
                runCatching { deps.wearDataLayerService().syncHealthySleepFromRingToWear(minutes) }
                    .onFailure { Log.w(TAG, "Schlaf nicht an die Uhr weitergereicht", it) }
            }
            Bundle().apply { putBoolean(RESULT_OK, true) }
        } catch (e: Exception) {
            Log.w(TAG, "Schlafstatus nicht übernommen", e)
            failure(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun isHealthy(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.hasSigningCertificate(pkg, HEALTHY_CERT_SHA256, PackageManager.CERT_INPUT_SHA256)
    }.getOrDefault(false)

    private fun failure(message: String) = Bundle().apply {
        putBoolean(RESULT_OK, false)
        putString(RESULT_ERROR, message)
    }

    // Nur call() wird genutzt — keine Tabellen.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
