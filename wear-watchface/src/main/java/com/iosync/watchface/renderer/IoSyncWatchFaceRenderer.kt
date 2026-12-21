package com.iosync.watchface.renderer

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.BatteryManager
import android.util.Log
import android.view.SurfaceHolder
import androidx.wear.watchface.CanvasType
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.RenderParameters
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.TapEvent
import androidx.wear.watchface.TapType
import androidx.wear.watchface.WatchFace
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.style.CurrentUserStyleRepository
import androidx.wear.watchface.style.UserStyleSetting
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import androidx.wear.watchface.complications.rendering.CanvasComplicationDrawable
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import com.iosync.watchface.data.WatchDataSyncManager
import com.iosync.watchface.datalayer.SmartHomeStateCache
import com.iosync.watchface.datalayer.WatchFaceConfigCache
import com.iosync.watchface.health.HealthDataCache
import com.iosync.watchface.health.HealthSensorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import com.google.android.gms.wearable.PutDataMapRequest
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.hypot

private const val FRAME_PERIOD_MS_DEFAULT = 2L

// ── NTP-Offset Rücksendung (Uhr → App) ───────────────────────────────────────
private const val PATH_NTP_OFFSET_FROM_WATCH = "/iosync/watchface/ntp_offset"
private const val KEY_NTP_OFFSET_MS          = "ntp_offset_ms"
private const val FRAME_PERIOD_AMBIENT_MS = 60_000L

/**
 * Canvas-Renderer für das IoSync Watchface.
 *
 * Layout (aktiver Modus):
 *   - Zifferblatt-Striche (optional)
 *   - Digitale Uhrzeit HH:mm + ss (optional)
 *   - Wochentag (optional)
 *   - ioBroker-Datenpunkte: bis zu 2 Zeilen Text + Fortschrittsbalken für %-Werte (optional)
 *   - Handy-Akkustand oben links (optional)
 *   - 4 Komplikationsslots
 *
 * Alle Optionen sind vom Smartphone per Wearable Data Layer konfigurierbar.
 */
class IoSyncWatchFaceRenderer(
    private val context: Context,
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    private val complicationSlotsManager: ComplicationSlotsManager,
    currentUserStyleRepository: CurrentUserStyleRepository,
    canvasType: Int,
    val healthSensorManager: HealthSensorManager = HealthSensorManager(context)
) : Renderer.CanvasRenderer2<Renderer.SharedAssets>(
    surfaceHolder = surfaceHolder,
    currentUserStyleRepository = currentUserStyleRepository,
    watchState = watchState,
    canvasType = canvasType,
    interactiveDrawModeUpdateDelayMillis = FRAME_PERIOD_MS_DEFAULT,
    clearWithBackgroundTintBeforeRenderingHighlightLayer = false
), WatchFace.TapListener, DataClient.OnDataChangedListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density = context.resources.displayMetrics.density
    private val dataClient: DataClient = Wearable.getDataClient(context)
    // Persistenter Speicher für den NTP-Offset: überlebt Watchface-Neustarts, sodass
    // beim Aufwachen sofort der zuletzt bekannte Offset gilt (ohne Netz abzuwarten).
    private val ntpPrefs: android.content.SharedPreferences =
        context.getSharedPreferences(NTP_PREFS_NAME, Context.MODE_PRIVATE)

    private var accentColor: Int = Color.parseColor("#EAFF00")

    // ── Hintergrund ───────────────────────────────────────────────────────────
    private val backgroundPaint = Paint().apply {
        color = Color.BLACK
        isAntiAlias = false
    }
    private var backgroundBitmap: Bitmap? = null
    private var backgroundBitmapScaled: Bitmap? = null
    private var backgroundBitmapP2: Bitmap? = null
    private var backgroundBitmapP2Scaled: Bitmap? = null
    private var backgroundBitmapP3: Bitmap? = null
    private var backgroundBitmapP3Scaled: Bitmap? = null
    private val backgroundBitmapPaint = Paint().apply { isAntiAlias = true }

    // ── Hauptzeit HH:mm ───────────────────────────────────────────────────────
    private val timePaint = Paint().apply {
        color = Color.parseColor("#E8E8E8")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
    }

    // ── Sekunden ss ───────────────────────────────────────────────────────────
    private val secondsPaint = Paint().apply {
        color = Color.parseColor("#AEAEAE")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
    }

    // ── Wochentag ─────────────────────────────────────────────────────────────
    private val weekdayPaint = Paint().apply {
        color = Color.parseColor("#888888")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // ── Ambient-Modus ─────────────────────────────────────────────────────────
    private val ambientTimePaint = Paint().apply {
        color = Color.parseColor("#AAAAAA")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = false
        textAlign = Paint.Align.CENTER
    }

    // ── Zifferblatt-Striche ───────────────────────────────────────────────────
    private val tickPaint = Paint().apply {
        color = Color.parseColor("#333333")
        strokeWidth = 2f
        isAntiAlias = true
        style = Paint.Style.STROKE
    }
    private val accentTickPaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        strokeWidth = 3f
        isAntiAlias = true
        style = Paint.Style.STROKE
    }

    // ── ioBroker-Datenpunkt-Text ──────────────────────────────────────────────
    private val dpLabelPaint = Paint().apply {
        color = Color.parseColor("#666666")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val dpValuePaint = Paint().apply {
        color = Color.parseColor("#CCCCCC")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // ── Fortschrittsbalken ────────────────────────────────────────────────────
    private val progressBgPaint = Paint().apply {
        color = Color.parseColor("#2A2A2A")
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val progressFgPaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    // ── Sekundenring ──────────────────────────────────────────────────────────
    private val secondsRingBgPaint = Paint().apply {
        color = Color.parseColor("#1AFFFFFF")
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val secondsRingFgPaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    // Glow-Schein nach innen — wird pro Frame wiederverwendet
    private val secondsGlowPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }

    // ── Handy-Akku ────────────────────────────────────────────────────────────
    private val batteryPaint = Paint().apply {
        color = Color.parseColor("#4CAF50")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val batteryChargingPaint = Paint().apply {
        color = Color.parseColor("#4CAF50")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val phoneIconStrokePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val phoneScreenFillPaint = Paint().apply {
        color = Color.argb(55, 255, 255, 255)
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val overlayBgPaint = Paint().apply {
        color = Color.argb(160, 0, 0, 0)
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    // ── Akku-Ringe ────────────────────────────────────────────────────────────
    private val batteryRingBgPaint = Paint().apply {
        color = Color.argb(50, 255, 255, 255)
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val batteryRingFgPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val batteryPercentPaint = Paint().apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // ── 3D Skeuomorphismus / Eingetiefte Vertiefungen ─────────────────────────
    private val recessFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 12, 12)
        style = Paint.Style.FILL
    }
    private val recessInnerShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val recessRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(38, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.0f
    }
    private val recessTempRect = RectF()
    private val recessShadowAlphas = intArrayOf(55, 30, 14, 6)

    // ── Wetter-Kreis ──────────────────────────────────────────────────────────
    private val weatherCircleBgPaint = Paint().apply {
        color = Color.argb(140, 0, 0, 0)
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val weatherCircleStrokePaint = Paint().apply {
        color = Color.parseColor("#333333")
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val weatherTempPaint = Paint().apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val weatherIconPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    // ── Gesundheitsdaten ────────────────────────────────────────────────────
    private val healthLabelPaint = Paint().apply {
        color = Color.parseColor("#666666")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val healthValuePaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // ── Boden-Komplikationen (BC1 links, BC2 rechts) ──────────────────────────
    private val bcValuePaint = Paint().apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val bcLabelPaint = Paint().apply {
        color = Color.parseColor("#888888")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val bcRingBgPaint = Paint().apply {
        color = Color.argb(50, 255, 255, 255)
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bcRingFgPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    // ── Aktions-Pille ─────────────────────────────────────────────────────────
    private val pillFillPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val pillStrokePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val pillTextPaint = Paint().apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private var pillBounds = RectF()
    private var pillTapBounds = RectF()
    private var weatherTapBounds = RectF()
    private var lastTapTime = 0L
    private var pillPressed = false
    private var pillPressedAt = 0L
    private val PILL_PRESS_DURATION_MS = 300L

    // ── Stoppuhr ───────────────────────────────────────────────────────────────
    private enum class StopwatchMode { OFF, READY, RUNNING, STOPPED }
    private var stopwatchMode = StopwatchMode.OFF
    private var stopwatchAccumMs = 0L    // bereits gestoppte Zeit (vor letztem Start)
    private var stopwatchStartRt = 0L    // elapsedRealtime() beim letzten Start
    private var lastTimeTapTime = 0L
    private var pendingTimeTapJob: Job? = null

    private var timeTapBounds = RectF()        // Stunden/Minuten → Stoppuhr
    private var daySecondsTapBounds = RectF()  // Tages-Sekunden → Kalender-App
    private var bpmTapBounds = RectF()         // Puls → Health-App
    private var kcalTapBounds = RectF()        // Kalorien → Fitness-App
    private var slot4BarTapBounds = RectF()    // Slot-4-Balken → Page 3 (Klipper)

    private val stopwatchRingFgPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#00E5FF")
    }
    private val stopwatchRingBgPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = Color.argb(40, 0, 229, 255)
    }

    // ── Seite 2 / 3 ───────────────────────────────────────────────────────────
    private var currentPage = 0          // 0 = Hauptseite, 1 = Seite 2, 2 = Seite 3
    private var nineOClockTapBounds = RectF()
    private var twelveOClockTapBounds = RectF()
    // Langdruck auf die 9-Uhr-Zone (von jeder Seite aus) öffnet das
    // Heizungsplaner-Overlay; kurzer Tap/Doppeltap bleibt die bestehende
    // Seitenumschaltung (siehe onTapEvent).
    private var nineOClockDownAt = 0L
    private var page2LastTapTime = 0L
    private var page3LastTapTime = 0L
    private var page2Pill1LastTapTime = 0L
    private var page2Pill2LastTapTime = 0L
    private var page2Pill1Bounds = RectF()
    private var page2Pill2Bounds = RectF()
    private var page2Pill1TapBounds = RectF()
    private var page2Pill2TapBounds = RectF()
    private var page2SliderBounds = RectF()    // exakte Balken-Geometrie (für Wert-Mapping)
    private var page2SliderTapBounds = RectF() // großzügige Tap-Zone (Balken + Werte-Zahlen links)
    private var page2Pill1Pressed = false
    private var page2Pill1PressedAt = 0L
    private var page2Pill2Pressed = false
    private var page2Pill2PressedAt = 0L

    // ── Seite 2 – Farb-Streifen + RGB-Farbwahlrad-Overlay ────────────────────
    private var page2ColorStripBounds = RectF()    // Tap-Zone des Farb-Streifens (öffnet Rad)
    private var p2ColorWheelVisible = false         // true → Farbwahlrad-Overlay sichtbar
    private var p2ColorWheelCx = 0f                 // Mittelpunkt + Radius des Rades (für Tap-Mapping)
    private var p2ColorWheelCy = 0f
    private var p2ColorWheelRadius = 0f
    private var p2ColorSaveBounds = RectF()         // Tap-Zone des mittigen Save-Buttons
    private var p2ColorWheelSelected = Color.RED    // aktuell im Rad gewählte Farbe
    private var p2ColorWheelShader: Shader? = null  // gecachter Rad-Shader (radius-abhängig)
    private var p2ColorWheelShaderRadius = 0f
    // Weißton-Buttons (Kelvin) oben im Overlay: warm / neutral / kalt
    private var p2ColorTempWarmBounds    = RectF()
    private var p2ColorTempNeutralBounds = RectF()
    private var p2ColorTempColdBounds    = RectF()

    // ── Heizungsplaner-Overlay (Langdruck 9-Uhr, über jeder Seite) ───────────
    private var heatingOverlayVisible = false
    private var heatingMinusBounds = RectF()
    private var heatingPlusBounds = RectF()
    private var heatingModeOffBounds = RectF()
    private var heatingModeAutoBounds = RectF()
    private var heatingModeManualBounds = RectF()

    // ── Seite 3 Pille (6 Uhr, Klipper) ───────────────────────────────────────
    private var p3PillBounds = RectF()
    private var p3PillTapBounds = RectF()
    private var p3PillLastTapTime = 0L
    private var p3PillPressed = false
    private var p3PillPressedAt = 0L

    // ── Seite 3 – LED-Button + Chamber-Heater-Button ─────────────────────────
    private var p3LedBtnBounds   = RectF()
    private var p3HeatBtnBounds  = RectF()
    private var p3LedBtnPressed  = false
    private var p3HeatBtnPressed = false
    private var p3LedBtnPressedAt  = 0L
    private var p3HeatBtnPressedAt = 0L
    private var p3LedBtnLastTap  = 0L
    private var p3HeatBtnLastTap = 0L

    // ── Seite 3 – Lüfter-Kachel + Lüfter-Slider ──────────────────────────────
    private var p3FanTileBounds   = RectF()  // Tap-Zone der Lüfter-Kachel (öffnet Slider)
    private var p3FanSliderVisible = false   // true → Slider-Overlay sichtbar
    private var p3FanSliderBounds   = RectF() // exakte Balken-Geometrie (Wert-Mapping)
    private var p3FanSliderTapBounds = RectF() // großzügige Tap-Zone des Sliders

    private val page2PillFillPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val page2PillStrokePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val page2SlotLabelPaint = Paint().apply {
        color = Color.parseColor("#888888")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val page2SlotValuePaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // ── Config-Bestätigung (2 s Overlay) ───────────────────────────────────────
    private val confirmPaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    private val confirmBgPaint = Paint().apply {
        color = Color.argb(200, 0, 0, 0)
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    // Diagnose-Anzeige (selbst-versteckend): erscheint nur bei einem Verbindungsproblem.
    private val diagPaint = Paint().apply {
        color = Color.parseColor("#FF6B6B")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    companion object {
        private const val DOUBLE_TAP_MS   = 400L
        // Langdruck auf die 9-Uhr-Zone, der statt der Doppeltap-Seitenumschaltung
        // das Heizungsplaner-Overlay öffnet.
        private const val NINE_OCLOCK_LONG_PRESS_MS = 550L
        // NTP-Zeitkorrektur
        // Die Quarz-Drift einer Smartwatch verschiebt sich in wenigen Stunden nur um
        // wenige Millisekunden – eine seltene Hintergrund-Abfrage (6 h) genügt also
        // und schont Akku/Netz. Der zuletzt ermittelte Offset wird persistiert und
        // beim Aufwachen sofort wieder verwendet.
        private const val NTP_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L  // alle 6 h
        private const val NTP_TIMEOUT_MS          = 5000
        private const val NTP_EPOCH_OFFSET_SEC    = 2208988800L      // Sekunden zwischen 1900 und 1970
        private const val NTP_PREFS_NAME          = "iosync_ntp"
        private const val NTP_PREFS_KEY_OFFSET    = "ntp_offset_ms"
        private const val TAG_PILL        = "WatchFacePill"
        private const val CONFIRM_DURATION_MS = 2000L

        // Data Layer Pfade (gespiegelt aus WatchFaceDataListenerService)
        private const val PATH_WATCHFACE_CONFIG  = "/iosync/watchface/config"
        private const val PATH_WEATHER           = "/iosync/watchface/weather"
        private const val PATH_PHONE_BATTERY     = "/iosync/phone/battery"
        private const val PATH_CUSTOM_SLOTS      = "/iosync/watchface/custom_slots"
        private const val PATH_CUSTOM_SLOTS_P2   = "/iosync/watchface/custom_slots_p2"
        private const val PATH_CONFIG_P2         = "/iosync/watchface/config_p2"
        private const val PATH_CONNECTION_CONFIG = "/iosync/watchface/connection"
        private const val PATH_ACTION_PILL_STATE = "/iosync/watchface/action_pill_state"
        private const val PATH_P2_PILL_STATES    = "/iosync/watchface/p2_pill_states"
        private const val PATH_STATES            = "/iosync/smarthome/states"
        private const val PATH_REQUEST_BATTERY   = "/iosync/phone/request_battery"
        private const val PATH_PHONE_HEALTH      = "/iosync/watchface/phone_health"
        private const val KEY_PHONE_HEART_RATE     = "phone_heart_rate"
        private const val KEY_PHONE_SPO2           = "phone_spo2"
        private const val KEY_PHONE_CALORIES       = "phone_calories"
        private const val KEY_PHONE_SLEEP_MINUTES  = "phone_sleep_minutes"
        private const val KEY_SLEEP_FROM_PHONE     = "sleep_from_phone"
        private const val KEY_TIMESTAMP            = "timestamp"
    }

    // ── Formatter ─────────────────────────────────────────────────────────────
    private val timeFormatter    = DateTimeFormatter.ofPattern("HH:mm")
    private val secondsFormatter = DateTimeFormatter.ofPattern("ss")

    private fun weekdayShort(dt: ZonedDateTime): String = when (dt.dayOfWeek) {
        java.time.DayOfWeek.MONDAY    -> "MO"
        java.time.DayOfWeek.TUESDAY   -> "DI"
        java.time.DayOfWeek.WEDNESDAY -> "MI"
        java.time.DayOfWeek.THURSDAY  -> "DO"
        java.time.DayOfWeek.FRIDAY    -> "FR"
        java.time.DayOfWeek.SATURDAY  -> "SA"
        java.time.DayOfWeek.SUNDAY    -> "SO"
    }

    // ── Burn-in-Schutz ────────────────────────────────────────────────────────
    private var burnInOffsetX = 0f
    private var burnInOffsetY = 0f
    private var burnInFrame   = 0

    init {
        // DataClient-Listener registrieren für Echtzeit-Updates
        dataClient.addListener(this)

        // Bestehende Config aus dem Data Layer laden (beim Start)
        loadInitialConfig()

        // Verbindungs-Config aus SharedPreferences laden (Fallback, falls Data Layer
        // beim Start noch nicht verfügbar ist oder seit dem letzten App-Öffnen geleert
        // wurde). loadInitialConfig() überschreibt diese Werte sobald das Data Layer
        // antwortet – hier geht es nur darum, dass der SyncManager beim ersten
        // fetchLoop-Durchlauf bereits einen gültigen ioHost hat.
        com.iosync.watchface.datalayer.WatchConnectionPrefs.restore(context)

        // Daten-Orchestrator starten: die Uhr fragt ioBroker-Datenpunkte + Wetter
        // ab v5 selbst ab (statt sie vom Handy zu empfangen) und zeichnet bei jedem
        // Update neu.
        WatchDataSyncManager.start(context, invalidate = { invalidate() })

        scope.launch {
            currentUserStyleRepository.userStyle.collect { userStyle ->
                userStyle[UserStyleSetting.Id("color_style")]?.let { option ->
                    accentColor = when (String(option.id.value)) {
                        "white" -> Color.WHITE
                        "cyan"  -> Color.parseColor("#00BCD4")
                        else    -> Color.parseColor("#EAFF00")
                    }
                    accentTickPaint.color = accentColor
                }
                invalidate()
            }
        }

        // Puls wird periodisch über den MeasureClient gemessen (startHeartRate/stopHeartRate),
        // aber nur bei sichtbarem, nicht-ambientem Watchface. Zwischen den Messungen bleibt der
        // Sensor aus. Der Passive Listener registriert HEART_RATE_BPM bewusst NICHT mehr, da
        // passives HR-Monitoring den optischen Sensor dauerhaft aktiv hält (Akku-Drain).
        // Die Lifecycle-Steuerung (start/stop) erfolgt im Aktiv-Zustand-Collector weiter unten.

        // Bei jedem Aktiv-Werden (Handgelenk heben / Aufwachen aus Ambient) die
        // neuesten Data-Layer-Werte erneut einlesen. Der Renderer-Prozess kann im
        // Schlaf/Ambient-Zustand Live-Updates (onDataChanged) verpassen – dann blieben
        // z.B. die 4 Seite-2-Werte auf dem zuletzt empfangenen Stand „eingefroren".
        // Wichtig: auf den Aktiv-Zustand (visible && !ambient) reagieren, NICHT nur auf
        // isVisible – beim Ambient→Aktiv-Wechsel bleibt isVisible oft durchgehend true,
        // sodass ein reiner isVisible-Collector nicht erneut auslöst.
        scope.launch {
            combine(watchState.isVisible, watchState.isAmbient) { visible, ambient ->
                visible == true && ambient != true
            }.distinctUntilChanged().collect { active ->
                // Klipper-Abruf nur bei aktivem Display laufen lassen (Akku/Traffic sparen).
                WatchDataSyncManager.setDisplayActive(active)
                if (!active) {
                    // Ambient-Modus aktiviert → periodische Puls-Messung stoppen, damit
                    // der optische Sensor im Ambient garantiert aus bleibt (Akku sparen).
                    healthSensorManager.stopHeartRate()
                    // Ambient-Modus aktiviert → Seite 1 vorwählen, damit beim nächsten
                    // Aufwachen immer die Hauptseite angezeigt wird (nicht Seite 2 oder 3).
                    currentPage = 0
                    WatchDataSyncManager.setActivePage(0)
                }
                if (active) {
                    // Bei sichtbarem (nicht-ambient) Watchface den Puls periodisch
                    // messen: Sensor kurz an, EIN Wert, Sensor wieder aus. So bleibt
                    // der Sensor zwischen den Messungen aus (kein Dauer-Akkuverbrauch).
                    healthSensorManager.startHeartRate()
                    // Pillen beim Aufwachen deaktiviert anzeigen, bis frische Abrufe
                    // (ioBroker/Klipper) den echten Zustand bestätigen.
                    WatchFaceConfigCache.actionPillState = false
                    WatchFaceConfigCache.p3PillState = false
                    // 1. Zuletzt vom Handy gepushte Werte sofort aus dem Data Layer einlesen
                    loadInitialConfig()
                    // 2. Handy zusätzlich um einen frischen Abruf bitten (Wetter, alle
                    //    Akku-Stände, Button-States) – damit beim Display-Einschalten
                    //    nicht nur veraltete Cache-Werte, sondern aktuelle Daten erscheinen.
                    requestPhoneRefresh()
                }
            }
        }

        // Zuletzt persistierten NTP-Offset sofort wiederherstellen, damit das
        // Watchface direkt nach einem (Neu-)Start mit korrigierter Zeit zeichnet,
        // ohne auf die erste Netz-Abfrage zu warten.
        restoreNtpOffsetFromPrefs()

        // NTP-Zeitkorrektur: bei aktivierter Korrektur den Offset gegenüber der
        // Systemzeit selten (alle 6 h) im Hintergrund (IO-Thread, nie in der
        // Zeichenschleife) neu vom NTP-Server ermitteln.
        scope.launch(Dispatchers.IO) {
            while (true) {
                refreshNtpOffset()
                delay(NTP_REFRESH_INTERVAL_MS)
            }
        }
    }

    /**
     * Liest beim Watchface-Start die bestehende Konfiguration aus dem Data Layer,
     * damit Einstellungen auch nach einem Neustart erhalten bleiben.
     */
    private fun loadInitialConfig() {
        scope.launch(Dispatchers.IO) {
            try {
                val dataItems = dataClient.dataItems.await()
                dataItems.forEach { item ->
                    when (item.uri.path) {
                        PATH_WATCHFACE_CONFIG -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            WatchFaceConfigCache.updateFromDataMap(dataMap)
                            Log.d(TAG_PILL, "Initiale Watchface-Config aus Data Layer geladen")
                        }
                        PATH_WEATHER -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            WatchFaceConfigCache.weatherTemp = dataMap.getInt("weather_temp", 0)
                            dataMap.getString("weather_condition")?.let { WatchFaceConfigCache.weatherCondition = it }
                        }
                        PATH_PHONE_BATTERY -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            WatchFaceConfigCache.phoneBatteryLevel = dataMap.getInt("battery_level", -1)
                            WatchFaceConfigCache.phoneBatteryCharging = dataMap.getBoolean("is_charging", false)
                            if (dataMap.containsKey("show_phone_battery")) {
                                WatchFaceConfigCache.showPhoneBattery = dataMap.getBoolean("show_phone_battery", false)
                            }
                        }
                        PATH_CUSTOM_SLOTS -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            dataMap.getString("wf_custom_slot1_label")?.let { WatchFaceConfigCache.customSlot1Label = it }
                            dataMap.getString("wf_custom_slot1_value")?.let { WatchFaceConfigCache.customSlot1Value = it }
                            dataMap.getString("wf_custom_slot2_label")?.let { WatchFaceConfigCache.customSlot2Label = it }
                            dataMap.getString("wf_custom_slot2_value")?.let { WatchFaceConfigCache.customSlot2Value = it }
                            dataMap.getString("wf_custom_slot3_label")?.let { WatchFaceConfigCache.customSlot3Label = it }
                            dataMap.getString("wf_custom_slot3_value")?.let { WatchFaceConfigCache.customSlot3Value = it }
                            dataMap.getString("wf_custom_slot4_label")?.let { WatchFaceConfigCache.customSlot4Label = it }
                            dataMap.getString("wf_custom_slot4_value")?.let { WatchFaceConfigCache.customSlot4Value = it }
                            dataMap.getString("wf_custom_slot4_bar_color")?.let { WatchFaceConfigCache.customSlot4BarColor = it }
                            if (dataMap.containsKey("wf_custom_slot4_bar_min")) WatchFaceConfigCache.customSlot4BarMin = dataMap.getFloat("wf_custom_slot4_bar_min")
                            if (dataMap.containsKey("wf_custom_slot4_bar_max")) WatchFaceConfigCache.customSlot4BarMax = dataMap.getFloat("wf_custom_slot4_bar_max")
                            if (dataMap.containsKey("wf_custom_slot4_bar_is_slider")) WatchFaceConfigCache.customSlot4BarIsSlider = dataMap.getBoolean("wf_custom_slot4_bar_is_slider")
                        }
                        PATH_ACTION_PILL_STATE -> {
                            // Veralteten, vom Handy gepushten Pillen-Zustand beim Aufwachen
                            // NICHT wiederherstellen. In v5 ermittelt die Uhr den Zustand
                            // selbst per Datenpunkt-Abruf (resolveAll). Würde hier der alte
                            // Cache-Wert gesetzt, blitzte kurz „aktiv/true" auf, obwohl der
                            // Schalter nicht betätigt wurde.
                        }
                        PATH_CUSTOM_SLOTS_P2 -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            dataMap.getString("wf_p2_slot1_label")?.let { WatchFaceConfigCache.p2Slot1Label = it }
                            dataMap.getString("wf_p2_slot1_value")?.let { WatchFaceConfigCache.p2Slot1Value = it }
                            dataMap.getString("wf_p2_slot2_label")?.let { WatchFaceConfigCache.p2Slot2Label = it }
                            dataMap.getString("wf_p2_slot2_value")?.let { WatchFaceConfigCache.p2Slot2Value = it }
                            dataMap.getString("wf_p2_slot3_label")?.let { WatchFaceConfigCache.p2Slot3Label = it }
                            dataMap.getString("wf_p2_slot3_value")?.let { WatchFaceConfigCache.p2Slot3Value = it }
                            dataMap.getString("wf_p2_slot4_label")?.let { WatchFaceConfigCache.p2Slot4Label = it }
                            dataMap.getString("wf_p2_slot4_value")?.let { WatchFaceConfigCache.p2Slot4Value = it }
                            dataMap.getString("wf_p2_bar_value")?.let   { WatchFaceConfigCache.p2BarValue   = it }
                        }
                        PATH_CONFIG_P2 -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            WatchFaceConfigCache.updateP2ConfigFromDataMap(dataMap)
                            Log.d(TAG_PILL, "Initiale Seite-2-Konfig geladen")
                        }
                        PATH_CONNECTION_CONFIG -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            WatchFaceConfigCache.updateConnectionFromDataMap(dataMap)
                            Log.d(TAG_PILL, "Initiale Verbindungs-Konfig geladen")
                        }
                        PATH_STATES -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            dataMap.getString("states_json")?.let { SmartHomeStateCache.updateFromJson(it) }
                        }
                        PATH_PHONE_HEALTH -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            if (dataMap.containsKey(KEY_PHONE_HEART_RATE))    WatchFaceConfigCache.phoneHeartRate    = dataMap.getInt(KEY_PHONE_HEART_RATE)
                            if (dataMap.containsKey(KEY_PHONE_SPO2))          WatchFaceConfigCache.phoneSpO2         = dataMap.getInt(KEY_PHONE_SPO2)
                            if (dataMap.containsKey(KEY_PHONE_CALORIES))      WatchFaceConfigCache.phoneCalories     = dataMap.getInt(KEY_PHONE_CALORIES)
                            if (dataMap.containsKey(KEY_PHONE_SLEEP_MINUTES)) WatchFaceConfigCache.phoneSleepMinutes = dataMap.getInt(KEY_PHONE_SLEEP_MINUTES)
                            if (dataMap.containsKey(KEY_SLEEP_FROM_PHONE)) WatchFaceConfigCache.sleepFromPhone = dataMap.getBoolean(KEY_SLEEP_FROM_PHONE)
                            // Frische-Zeitstempel mitsetzen: ohne ihn gilt der initial geladene
                            // Wert als veraltet (phoneDataFresh = false) und der Health-Slot zeigt
                            // dauerhaft "--" – bis zufaellig ein Live-onDataChanged eintrifft.
                            // Den Sende-Zeitstempel des Data-Items verwenden, damit echt alte
                            // Werte (>30 min) weiterhin korrekt als "--" behandelt werden.
                            val ts = dataMap.getLong(KEY_TIMESTAMP, System.currentTimeMillis())
                            WatchFaceConfigCache.phoneHealthLastReceived = if (ts > 0) ts else System.currentTimeMillis()
                        }
                        PATH_P2_PILL_STATES -> {
                            val dataMap = DataMapItem.fromDataItem(item).dataMap
                            if (dataMap.containsKey("wf_p2_pill1_state")) WatchFaceConfigCache.p2Pill1State = dataMap.getBoolean("wf_p2_pill1_state")
                            if (dataMap.containsKey("wf_p2_pill2_state")) WatchFaceConfigCache.p2Pill2State = dataMap.getBoolean("wf_p2_pill2_state")
                        }
                    }
                }
                dataItems.release()
                // Beim Aufwachen den persistierten NTP-Offset wieder anwenden, falls
                // der flüchtige Cache nach einem Neustart noch 0 ist.
                restoreNtpOffsetFromPrefs()
                // Nach dem Laden der Config sofort Klipper abrufen (falls aktiviert),
                // damit nicht auf den nächsten Loop-Zyklus gewartet wird.
                if (WatchFaceConfigCache.klipperEnabled) WatchDataSyncManager.syncNow()
                // Nach dem (Neu-)Einlesen sofort neu zeichnen, damit aufgefrischte
                // Werte beim Aufwachen direkt sichtbar werden.
                invalidate()
            } catch (e: Exception) {
                Log.e(TAG_PILL, "Initiale Config konnte nicht geladen werden", e)
            }
        }
    }

    /**
     * Direkter DataClient-Listener — zuverlässiger als der manifest-registrierte
     * WearableListenerService, da er im selben Prozess wie der Renderer läuft.
     */
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        dataEvents.forEach { event ->
            if (event.type != DataEvent.TYPE_CHANGED) return@forEach
            val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
            when (event.dataItem.uri.path) {
                PATH_WATCHFACE_CONFIG -> {
                    Log.d(TAG_PILL, "Watchface-Config via DataClient-Listener empfangen")
                    WatchFaceConfigCache.updateFromDataMap(dataMap)
                    // NTP-Korrektur ggf. sofort (neu) ermitteln, statt bis zu 30 min zu warten
                    refreshNtpOffset()
                }
                PATH_WEATHER -> {
                    WatchFaceConfigCache.weatherTemp = dataMap.getInt("weather_temp", 0)
                    dataMap.getString("weather_condition")?.let { WatchFaceConfigCache.weatherCondition = it }
                }
                PATH_PHONE_BATTERY -> {
                    WatchFaceConfigCache.phoneBatteryLevel = dataMap.getInt("battery_level", -1)
                    WatchFaceConfigCache.phoneBatteryCharging = dataMap.getBoolean("is_charging", false)
                    if (dataMap.containsKey("show_phone_battery")) {
                        WatchFaceConfigCache.showPhoneBattery = dataMap.getBoolean("show_phone_battery", false)
                    }
                }
                PATH_CUSTOM_SLOTS -> {
                    dataMap.getString("wf_custom_slot1_label")?.let { WatchFaceConfigCache.customSlot1Label = it }
                    dataMap.getString("wf_custom_slot1_value")?.let { WatchFaceConfigCache.customSlot1Value = it }
                    dataMap.getString("wf_custom_slot2_label")?.let { WatchFaceConfigCache.customSlot2Label = it }
                    dataMap.getString("wf_custom_slot2_value")?.let { WatchFaceConfigCache.customSlot2Value = it }
                    dataMap.getString("wf_custom_slot3_label")?.let { WatchFaceConfigCache.customSlot3Label = it }
                    dataMap.getString("wf_custom_slot3_value")?.let { WatchFaceConfigCache.customSlot3Value = it }
                    dataMap.getString("wf_custom_slot4_label")?.let { WatchFaceConfigCache.customSlot4Label = it }
                    dataMap.getString("wf_custom_slot4_value")?.let { WatchFaceConfigCache.customSlot4Value = it }
                    dataMap.getString("wf_custom_slot4_bar_color")?.let { WatchFaceConfigCache.customSlot4BarColor = it }
                    if (dataMap.containsKey("wf_custom_slot4_bar_min")) WatchFaceConfigCache.customSlot4BarMin = dataMap.getFloat("wf_custom_slot4_bar_min")
                    if (dataMap.containsKey("wf_custom_slot4_bar_max")) WatchFaceConfigCache.customSlot4BarMax = dataMap.getFloat("wf_custom_slot4_bar_max")
                    if (dataMap.containsKey("wf_custom_slot4_bar_is_slider")) WatchFaceConfigCache.customSlot4BarIsSlider = dataMap.getBoolean("wf_custom_slot4_bar_is_slider")
                }
                PATH_ACTION_PILL_STATE -> {
                    // Kein Zustand mehr aus dem (veralteten) Handy-Push übernehmen –
                    // die Uhr ermittelt den Pillen-Zustand in v5 selbst per Abruf.
                }
                PATH_P2_PILL_STATES -> {
                    if (dataMap.containsKey("wf_p2_pill1_state")) WatchFaceConfigCache.p2Pill1State = dataMap.getBoolean("wf_p2_pill1_state")
                    if (dataMap.containsKey("wf_p2_pill2_state")) WatchFaceConfigCache.p2Pill2State = dataMap.getBoolean("wf_p2_pill2_state")
                }
                PATH_STATES -> {
                    dataMap.getString("states_json")?.let { SmartHomeStateCache.updateFromJson(it) }
                }
                PATH_PHONE_HEALTH -> {
                    val newHr   = if (dataMap.containsKey(KEY_PHONE_HEART_RATE)) dataMap.getInt(KEY_PHONE_HEART_RATE) else WatchFaceConfigCache.phoneHeartRate
                    val newSpO2 = if (dataMap.containsKey(KEY_PHONE_SPO2))       dataMap.getInt(KEY_PHONE_SPO2)       else WatchFaceConfigCache.phoneSpO2
                    val newKcal = if (dataMap.containsKey(KEY_PHONE_CALORIES))   dataMap.getInt(KEY_PHONE_CALORIES)   else WatchFaceConfigCache.phoneCalories
                    WatchFaceConfigCache.phoneHeartRate = newHr
                    WatchFaceConfigCache.phoneSpO2      = newSpO2
                    WatchFaceConfigCache.phoneCalories  = newKcal
                    if (dataMap.containsKey(KEY_PHONE_SLEEP_MINUTES)) WatchFaceConfigCache.phoneSleepMinutes = dataMap.getInt(KEY_PHONE_SLEEP_MINUTES)
                    if (dataMap.containsKey(KEY_SLEEP_FROM_PHONE)) WatchFaceConfigCache.sleepFromPhone = dataMap.getBoolean(KEY_SLEEP_FROM_PHONE)
                    // Immer als "frisch" markieren – 0 bedeutet "kein Messwert", nicht "offline"
                    WatchFaceConfigCache.phoneHealthLastReceived = System.currentTimeMillis()
                }
                PATH_CUSTOM_SLOTS_P2 -> {
                    dataMap.getString("wf_p2_slot1_label")?.let { WatchFaceConfigCache.p2Slot1Label = it }
                    dataMap.getString("wf_p2_slot1_value")?.let { WatchFaceConfigCache.p2Slot1Value = it }
                    dataMap.getString("wf_p2_slot2_label")?.let { WatchFaceConfigCache.p2Slot2Label = it }
                    dataMap.getString("wf_p2_slot2_value")?.let { WatchFaceConfigCache.p2Slot2Value = it }
                    dataMap.getString("wf_p2_slot3_label")?.let { WatchFaceConfigCache.p2Slot3Label = it }
                    dataMap.getString("wf_p2_slot3_value")?.let { WatchFaceConfigCache.p2Slot3Value = it }
                    dataMap.getString("wf_p2_slot4_label")?.let { WatchFaceConfigCache.p2Slot4Label = it }
                    dataMap.getString("wf_p2_slot4_value")?.let { WatchFaceConfigCache.p2Slot4Value = it }
                    dataMap.getString("wf_p2_bar_value")?.let   { WatchFaceConfigCache.p2BarValue   = it }
                }
                PATH_CONFIG_P2 -> {
                    WatchFaceConfigCache.updateP2ConfigFromDataMap(dataMap)
                }
                PATH_CONNECTION_CONFIG -> {
                    WatchFaceConfigCache.updateConnectionFromDataMap(dataMap)
                    // Neue Verbindungs-/Datenpunkt-Konfig → sofort frisch abrufen
                    WatchDataSyncManager.syncNow()
                }
            }
        }
        // Empfangene Updates sofort zeichnen — sonst bleiben neue Werte bei
        // Display-aus/Ambient unsichtbar, da dort kein Sekunden-invalidate läuft.
        invalidate()
    }

    override suspend fun createSharedAssets(): SharedAssets = object : SharedAssets {
        override fun onDestroy() {}
    }

    override fun render(
        canvas: Canvas,
        bounds: Rect,
        frameworkTime: ZonedDateTime,
        sharedAssets: SharedAssets
    ) {
        val isAmbient = renderParameters.drawMode == DrawMode.AMBIENT
        val config    = WatchFaceConfigCache

        // NTP-Zeitkorrektur: bei aktivierter Korrektur den ermittelten Offset auf
        // die Systemzeit aufaddieren, damit das Watchface die exakte Zeit zeigt.
        val zonedDateTime: ZonedDateTime =
            if (config.ntpEnabled && config.ntpOffsetMs != 0L)
                frameworkTime.plus(config.ntpOffsetMs, ChronoUnit.MILLIS)
            else frameworkTime

        canvas.drawRect(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(), backgroundPaint)

        if (!isAmbient) {
            val w = bounds.width()
            val h = bounds.height()
            if (currentPage == 1) {
                // Seite 2: eigenes Hintergrundbild
                if (backgroundBitmapP2Scaled?.width != w || backgroundBitmapP2Scaled?.height != h) {
                    if (backgroundBitmapP2 == null) {
                        backgroundBitmapP2 = BitmapFactory.decodeResource(context.resources, com.iosync.watchface.R.drawable.watchface_background_p2)
                    }
                    backgroundBitmapP2Scaled = backgroundBitmapP2?.let {
                        Bitmap.createScaledBitmap(it, w, h, true)
                    }
                }
                backgroundBitmapP2Scaled?.let { canvas.drawBitmap(it, 0f, 0f, backgroundBitmapPaint) }
            } else if (currentPage == 2) {
                // Seite 3: eigenes Hintergrundbild
                if (backgroundBitmapP3Scaled?.width != w || backgroundBitmapP3Scaled?.height != h) {
                    if (backgroundBitmapP3 == null) {
                        backgroundBitmapP3 = BitmapFactory.decodeResource(context.resources, com.iosync.watchface.R.drawable.watchface_background_p3)
                    }
                    backgroundBitmapP3Scaled = backgroundBitmapP3?.let {
                        Bitmap.createScaledBitmap(it, w, h, true)
                    }
                }
                backgroundBitmapP3Scaled?.let { canvas.drawBitmap(it, 0f, 0f, backgroundBitmapPaint) }
            } else if (config.showBackground) {
                // Seite 1: konfigurierbares Hintergrundbild
                if (backgroundBitmapScaled?.width != w || backgroundBitmapScaled?.height != h) {
                    if (backgroundBitmap == null) {
                        backgroundBitmap = BitmapFactory.decodeResource(context.resources, com.iosync.watchface.R.drawable.watchface_background)
                    }
                    backgroundBitmapScaled = backgroundBitmap?.let {
                        Bitmap.createScaledBitmap(it, w, h, true)
                    }
                }
                backgroundBitmapScaled?.let { canvas.drawBitmap(it, 0f, 0f, backgroundBitmapPaint) }
            }
        }

        val cx     = bounds.exactCenterX()
        val cy     = bounds.exactCenterY()
        val radius = minOf(cx, cy)

        // 9-Uhr-Tipp-Zone aktualisieren (linke Seite, mittlere Höhe)
        nineOClockTapBounds.set(0f, cy - radius * 0.28f, cx * 0.50f, cy + radius * 0.28f)
        // 12-Uhr-Tipp-Zone (obere Mitte, für Navigation Page 2↔3 und Page 3→1)
        twelveOClockTapBounds.set(cx - radius * 0.28f, 0f, cx + radius * 0.28f, cy * 0.50f)

        // Heizungsplaner-Overlay (Langdruck 9-Uhr) hat Vorrang vor allen Seiten –
        // über jeder Seite aufrufbar, legt sich wie das Farbwahlrad über alles.
        if (!isAmbient && heatingOverlayVisible) {
            drawHeatingOverlay(canvas, cx, cy, radius)
            return
        }

        // Seite 2 im aktiven Modus rendern (überspringt gesamte Seite-1-Logik)
        if (!isAmbient && currentPage == 1) {
            drawPage2(canvas, cx, cy, radius)
            return
        }

        // Seite 3 im aktiven Modus rendern
        if (!isAmbient && currentPage == 2) {
            drawPage3(canvas, cx, cy, radius)
            return
        }

        // Stoppuhr-Modus aktiv? (nur auf Seite 1, nicht im Ambient)
        val stopwatchActive = !isAmbient && currentPage == 0 && stopwatchMode != StopwatchMode.OFF
        val swElapsed = if (stopwatchActive) stopwatchElapsedMs() else 0L

        val timeStr      = if (stopwatchActive) formatStopwatchMain(swElapsed)
                           else timeFormatter.format(zonedDateTime)
        val timeFontSize = radius * 0.437f

        try {

        if (!isAmbient) {
            if (stopwatchActive) {
                drawStopwatchRing(canvas, bounds, swElapsed)
            } else if (config.showSecondsRing) {
                drawSecondsRing(canvas, bounds, zonedDateTime.second)
            }
        }

        if (!isAmbient && config.showTicks) {
            drawTickMarks(canvas, cx, cy, radius)
        }

        if (isAmbient) updateBurnInProtection()

        val bx = if (isAmbient) burnInOffsetX else 0f
        val by = if (isAmbient) burnInOffsetY else 0f

        if (isAmbient) {
            // Ambient-Modus: nur Uhrzeit MIT Sekunden + Wochentag-Abkürzung und Tageszahl.
            // Alles andere bleibt schwarz (kein Hintergrundbild, keine Komplikationen,
            // keine Ringe/Health/Wetter) um Energie zu sparen.
            ambientTimePaint.textAlign = Paint.Align.LEFT
            ambientTimePaint.textSize  = timeFontSize

            val secStr      = if (stopwatchActive) formatStopwatchCenti(swElapsed)
                              else secondsFormatter.format(zonedDateTime)
            val secFontSize = timeFontSize * 0.475f

            val timeWidth = ambientTimePaint.measureText(timeStr)
            ambientTimePaint.textSize = secFontSize
            val secWidth  = ambientTimePaint.measureText(secStr)
            ambientTimePaint.textSize = timeFontSize

            val gap          = radius * 0.025f
            val startX       = (cx + bx) - (timeWidth + gap + secWidth) / 2f
            val secX         = startX + timeWidth + gap
            val timeBaseline = (cy + by) + timeFontSize * 0.30f

            // Stunden:Minuten
            canvas.drawText(timeStr, startX, timeBaseline, ambientTimePaint)

            // Sekunden (kleiner, rechts neben der Zeit, oben ausgerichtet)
            val timeFm = ambientTimePaint.fontMetrics
            ambientTimePaint.textSize = secFontSize
            val secFm       = ambientTimePaint.fontMetrics
            val secBaseline = timeBaseline + timeFm.ascent - secFm.ascent
            canvas.drawText(secStr, secX, secBaseline, ambientTimePaint)

            // Datum "MO 15" (Wochentag-Abk. + Tageszahl) unterhalb der Sekunden
            val dateStr      = "${weekdayShort(zonedDateTime)} ${zonedDateTime.dayOfMonth}"
            val dateFontSize = secFontSize * 0.72f
            ambientTimePaint.textSize = dateFontSize
            val dateY = secBaseline + (secFm.descent - secFm.ascent) * 0.88f
            canvas.drawText(dateStr, secX, dateY, ambientTimePaint)

            // Paint für nachfolgende Frames/Modi zurücksetzen
            ambientTimePaint.textSize  = timeFontSize
            ambientTimePaint.textAlign = Paint.Align.CENTER
        } else {
            val timeColor = colorFromId(config.timeColorId)
            val dateColor = colorFromId(config.dateColorId)
            timePaint.color    = timeColor
            timePaint.textSize = timeFontSize

            // Uhr etwas nach links und oben verschoben
            val timeCx       = cx - radius * 0.04f
            val timeBaseline = cy + timeFontSize * 0.03f

            // weekdayBottomY wird je nach Layout (mit/ohne Sekunden) gesetzt
            val weekdayBottomY: Float

            if (config.showSeconds) {
                val secStr      = if (stopwatchActive) formatStopwatchCenti(swElapsed)
                                  else secondsFormatter.format(zonedDateTime)
                val secFontSize = timeFontSize * 0.475f
                secondsPaint.color    = if (config.secondsNumberColorId == "dim_time") dimColor(timeColor, 0.75f) else colorFromId(config.secondsNumberColorId)
                secondsPaint.textSize = secFontSize

                val timeWidth = timePaint.measureText(timeStr)
                val secWidth  = secondsPaint.measureText(secStr)
                val gap       = radius * 0.025f
                val startX    = timeCx - (timeWidth + gap + secWidth) / 2f
                val secX      = startX + timeWidth + gap

                canvas.drawText(timeStr, startX, timeBaseline, timePaint)

                val timeFm      = timePaint.fontMetrics
                val secFm       = secondsPaint.fontMetrics
                val secBaseline = timeBaseline + timeFm.ascent - secFm.ascent
                canvas.drawText(secStr, secX, secBaseline, secondsPaint)

                // Tipp-Zonen merken: Stunden/Minuten → Stoppuhr, Tages-Sekunden → Kalender
                val tapPadV = timeFontSize * 0.12f
                timeTapBounds.set(startX, timeBaseline + timeFm.ascent - tapPadV,
                    startX + timeWidth, timeBaseline + timeFm.descent + tapPadV)
                daySecondsTapBounds.set(secX - gap, secBaseline + secFm.ascent - tapPadV,
                    secX + secWidth + gap, secBaseline + secFm.descent + tapPadV)

                // Datum "MO DD" unterhalb der Sekunden, linksbündig mit Sekunden
                weekdayBottomY = if (config.showWeekday) {
                    val dateStr      = "${weekdayShort(zonedDateTime)} ${zonedDateTime.dayOfMonth}"
                    val dateFontSize = secFontSize * 0.72f
                    weekdayPaint.color     = dateColor
                    weekdayPaint.textSize  = dateFontSize
                    weekdayPaint.textAlign = Paint.Align.LEFT
                    val dateY = secBaseline + (secFm.descent - secFm.ascent) * 0.88f
                    canvas.drawText(dateStr, secX, dateY, weekdayPaint)
                    dateY + weekdayPaint.fontMetrics.descent
                } else {
                    secBaseline + secFm.descent
                }
            } else {
                val timeWidth = timePaint.measureText(timeStr)
                canvas.drawText(timeStr, timeCx - timeWidth / 2f, timeBaseline, timePaint)

                // Tipp-Zone Stunden/Minuten merken; ohne Sekunden keine Kalender-Zone
                val timeFm  = timePaint.fontMetrics
                val tapPadV = timeFontSize * 0.12f
                timeTapBounds.set(timeCx - timeWidth / 2f, timeBaseline + timeFm.ascent - tapPadV,
                    timeCx + timeWidth / 2f, timeBaseline + timeFm.descent + tapPadV)
                daySecondsTapBounds.setEmpty()

                // Ohne Sekunden: Datum zentriert unterhalb der Zeit
                weekdayBottomY = if (config.showWeekday) {
                    val dateStr      = "${weekdayShort(zonedDateTime)} ${zonedDateTime.dayOfMonth}"
                    val dateFontSize = timeFontSize * 0.252f
                    weekdayPaint.color     = dateColor
                    weekdayPaint.textSize  = dateFontSize
                    weekdayPaint.textAlign = Paint.Align.CENTER
                    val dateY = cy + timeFontSize * 0.03f + radius * 0.33f
                    canvas.drawText(dateStr, timeCx, dateY, weekdayPaint)
                    dateY + weekdayPaint.fontMetrics.descent
                } else {
                    cy + timeFontSize * 0.03f + radius * 0.18f
                }
            }

            // ioBroker-Datenpunkte (optional, vom Smartphone aktivierbar)
            if (config.showIoBrokerData) {
                drawIoBrokerData(canvas, cx, cy, radius, weekdayBottomY)
            }

            // Layout oben: Watch-Akku (links) — Wetter (Mitte) — Phone-Akku (rechts)
            val watchBatteryScale = config.watchBatteryTextScale / 100f
            val baseRingRadius = radius * 0.115f
            val ringRadius = baseRingRadius * watchBatteryScale
            val ringCy     = cy - radius * 0.64f
            val color1 = colorFromId(config.batteryRingColor1)
            val color2 = colorFromId(config.batteryRingColor2)
            // Watch-Akku links
            drawBatteryRing(canvas, cx - radius * 0.42f, ringCy, ringRadius,
                getWatchBatteryLevel(), color1, color2)
            // Phone-Akku rechts (gespiegelt)
            if (config.showPhoneBattery) {
                drawBatteryRing(canvas, cx + radius * 0.42f, ringCy, ringRadius,
                    config.phoneBatteryLevel, color1, color2)
            }

            // Wetter-Kreis oben mittig (unter 12-Uhr-Markierung)
            if (config.showWeather) {
                drawWeatherCircle(canvas, cx, cy, radius)
            }

            // Custom ioBroker-Slots (2 Datenpunkte unterhalb der Uhrzeit)
            if (config.showCustomSlots) {
                drawCustomSlots(canvas, cx, cy, radius, weekdayBottomY)
            }

            // Boden-Komplikationen (2 Kreistaschen unten: Puls + wählbare Metrik)
            drawBottomComplications(canvas, cx, cy, radius)

            // Schritte (links) und Schlafdauer (rechts, gespiegelt) oberhalb der Uhrzeit
            if (config.showSteps) {
                drawStepsAndSleep(canvas, cx, cy, radius)
            }

        }

        // Im Ambient bleibt alles außer Uhrzeit/Datum schwarz → Komplikationen
        // nur im aktiven Modus zeichnen (Energie sparen, OLED-Schwarzwert nutzen).
        if (!isAmbient) {
            drawComplications(canvas, zonedDateTime, isAmbient)
        }

        // Aktions-Pille nach Komplikationen — liegt visuell und taktil oben
        if (!isAmbient && config.actionPillEnabled) {
            drawActionPill(canvas, cx, cy, radius)
        }

        // Config-Bestätigung anzeigen (2 s nach Empfang)
        if (!isAmbient) {
            val elapsed = System.currentTimeMillis() - config.lastConfigReceivedAt
            if (elapsed in 0 until CONFIRM_DURATION_MS) {
                val alpha = ((1f - elapsed.toFloat() / CONFIRM_DURATION_MS) * 255).toInt()
                val text = "Config empfangen"
                confirmPaint.textSize = radius * 0.10f
                confirmPaint.alpha = alpha
                confirmBgPaint.alpha = (alpha * 0.78f).toInt()
                val textY = cy - radius * 0.72f
                val textBounds = Rect()
                confirmPaint.getTextBounds(text, 0, text.length, textBounds)
                val padH = radius * 0.06f
                val padV = radius * 0.03f
                canvas.drawRoundRect(
                    RectF(
                        cx - textBounds.width() / 2f - padH,
                        textY + textBounds.top - padV,
                        cx + textBounds.width() / 2f + padH,
                        textY + textBounds.bottom + padV
                    ),
                    radius * 0.03f, radius * 0.03f, confirmBgPaint
                )
                canvas.drawText(text, cx, textY, confirmPaint)
            }
        }

        // Diagnose-Anzeige (selbst-versteckend): nur sichtbar, wenn der Adapter
        // genutzt werden soll, aber etwas nicht stimmt. Sagt direkt, woran es liegt.
        if (!isAmbient && config.ioUseAdapter) {
            val diagText = when {
                config.ioHost.isBlank() ->
                    "Keine Verbindungs-Config"
                WatchDataSyncManager.lastFetchAt > 0L && !WatchDataSyncManager.lastFetchOk ->
                    WatchDataSyncManager.lastFetchError
                        .takeIf { it.isNotBlank() }
                        ?.let { "Fehler: ${it.take(40)}" }
                        ?: "Adapter nicht erreichbar"
                else -> null
            }
            if (diagText != null) {
                diagPaint.textSize = radius * 0.09f
                diagPaint.alpha = 255
                confirmBgPaint.alpha = 200
                val diagY = cy + radius * 0.86f
                val diagBounds = Rect()
                diagPaint.getTextBounds(diagText, 0, diagText.length, diagBounds)
                val padH = radius * 0.06f
                val padV = radius * 0.03f
                canvas.drawRoundRect(
                    RectF(
                        cx - diagBounds.width() / 2f - padH,
                        diagY + diagBounds.top - padV,
                        cx + diagBounds.width() / 2f + padH,
                        diagY + diagBounds.bottom + padV
                    ),
                    radius * 0.03f, radius * 0.03f, confirmBgPaint
                )
                canvas.drawText(diagText, cx, diagY, diagPaint)
            }
        }

        } catch (e: Exception) {
            // Fallback: Uhrzeit immer anzeigen, auch wenn andere Elemente crashen
            Log.e("WatchFaceRenderer", "Render-Fehler: ${e.message}", e)
            timePaint.color = Color.parseColor("#E8E8E8")
            timePaint.textSize = timeFontSize
            timePaint.textAlign = Paint.Align.CENTER
            canvas.drawText(timeStr, cx, cy + timeFontSize * 0.15f, timePaint)
            timePaint.textAlign = Paint.Align.LEFT
        }
    }

    /**
     * Zeichnet bis zu 2 ioBroker-Datenpunkte unterhalb des Wochentags.
     * Für %-Werte: horizontaler Fortschrittsbalken mit Farbkodierung.
     * Für alle anderen Werte: Textanzeige.
     */
    private fun drawIoBrokerData(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        startY: Float
    ) {
        val states = SmartHomeStateCache.displayStates()
        if (states.isEmpty()) return

        val scaleFactor = 1.0f
        val labelSize   = radius * 0.085f * scaleFactor
        val valueSize   = radius * 0.115f * scaleFactor
        val barHeight   = radius * 0.042f
        val barWidth    = radius * 0.68f
        val lineSpacing = radius * 0.055f
        // Untere Grenze: oberhalb des unteren Komplikations-Slots
        val maxY = cy + radius * 0.62f

        var yPos = startY + lineSpacing

        for (state in states) {
            if (yPos + valueSize + barHeight + lineSpacing > maxY) break

            // Datenpunkt-Name (Label)
            dpLabelPaint.textSize = labelSize
            canvas.drawText(state.displayLabel, cx, yPos, dpLabelPaint)
            yPos += labelSize * 1.15f

            if (state.isPercent && state.numericValue != null) {
                // ── Fortschrittsbalken für %-Werte ────────────────────────────
                val fraction  = (state.numericValue!! / 100f).coerceIn(0f, 1f)
                val barLeft   = cx - barWidth / 2f
                val barRight  = cx + barWidth / 2f
                val barCorner = barHeight / 2f

                canvas.drawRoundRect(
                    RectF(barLeft, yPos, barRight, yPos + barHeight),
                    barCorner, barCorner, progressBgPaint
                )

                if (fraction > 0f) {
                    progressFgPaint.color = when {
                        fraction < 0.25f -> Color.parseColor("#E53935")
                        fraction < 0.50f -> Color.parseColor("#FF9800")
                        else             -> Color.parseColor("#EAFF00")
                    }
                    val minFill = barLeft + barCorner * 2
                    canvas.drawRoundRect(
                        RectF(barLeft, yPos, (barLeft + barWidth * fraction).coerceAtLeast(minFill), yPos + barHeight),
                        barCorner, barCorner, progressFgPaint
                    )
                }

                dpValuePaint.textSize  = labelSize * 0.9f
                dpValuePaint.textAlign = Paint.Align.CENTER
                dpValuePaint.color     = Color.parseColor("#AAAAAA")
                canvas.drawText(state.displayValue, cx, yPos + barHeight + labelSize, dpValuePaint)
                yPos += barHeight + labelSize * 1.2f + lineSpacing * 0.4f

            } else {
                // ── Textwert ──────────────────────────────────────────────────
                dpValuePaint.textSize  = valueSize
                dpValuePaint.textAlign = Paint.Align.CENTER
                dpValuePaint.color     = Color.parseColor("#CCCCCC")
                canvas.drawText(state.displayValue, cx, yPos + valueSize * 0.85f, dpValuePaint)
                yPos += valueSize * 1.0f + lineSpacing * 0.3f
            }

            yPos += lineSpacing * 0.5f
        }
    }

    /**
     * Liest den aktuellen Akkustand der Uhr (0–100) via BatteryManager.
     * Gibt -1 zurück wenn der Wert nicht verfügbar ist.
     */
    private fun getWatchBatteryLevel(): Int = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level  = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale  = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level >= 0 && scale > 0) level * 100 / scale else -1
    } catch (e: Exception) { -1 }

    /**
     * Zeichnet einen kleinen Akku-Ring mit Prozentzahl mittig.
     * Hintergrundring (gedimmt) + Vordergrundring als Farbverlauf-Bogen von color1→color2.
     */
    private fun drawBatteryRing(
        canvas: Canvas,
        ringCx: Float,
        ringCy: Float,
        ringRadius: Float,
        level: Int,
        color1: Int,
        color2: Int
    ) {
        val strokeW = ringRadius * 0.20f * (WatchFaceConfigCache.batteryRingStrokeScale / 100f)
        batteryRingBgPaint.strokeWidth = strokeW
        batteryRingFgPaint.strokeWidth = strokeW

        // Vertiefungs-Effekt hinter dem Ring
        val recessR = ringRadius + strokeW * 1.6f
        drawEmbossedCircleRecess(canvas, ringCx, ringCy, recessR)

        val oval = RectF(
            ringCx - ringRadius, ringCy - ringRadius,
            ringCx + ringRadius, ringCy + ringRadius
        )

        // Hintergrundring (voller Kreis, gedimmt)
        canvas.drawArc(oval, -90f, 360f, false, batteryRingBgPaint)

        // Füll-Bogen mit Gradient (von 12 Uhr im Uhrzeigersinn)
        if (level > 0) {
            val sweepAngle = level / 100f * 360f
            // Warnstufen: nur die Startfarbe (von 0 an) wird ersetzt.
            // Priorität: die Warnstufe mit dem KLEINEREN Schwellwert (kritischer) hat Vorrang.
            // Liegt der Akkustand über ALLEN Schwellen, wird immer color1 (konfigurierte Farbe) angezeigt.
            val cfg = WatchFaceConfigCache
            val w1Active = cfg.batteryWarn1Threshold > 0 && level <= cfg.batteryWarn1Threshold
            val w2Active = cfg.batteryWarn2Threshold > 0 && level <= cfg.batteryWarn2Threshold
            val startColor = when {
                w1Active && w2Active -> {
                    // Beide aktiv → die mit dem kleineren Schwellwert gewinnt (kritischer)
                    if (cfg.batteryWarn1Threshold <= cfg.batteryWarn2Threshold)
                        colorFromId(cfg.batteryWarn1Color)
                    else
                        colorFromId(cfg.batteryWarn2Color)
                }
                w1Active -> colorFromId(cfg.batteryWarn1Color)
                w2Active -> colorFromId(cfg.batteryWarn2Color)
                else     -> color1  // über allen Schwellen → zurück zur konfigurierten Farbe
            }
            val shader = SweepGradient(ringCx, ringCy, intArrayOf(startColor, color2), null)
            val matrix = Matrix()
            matrix.postRotate(-90f, ringCx, ringCy)
            shader.setLocalMatrix(matrix)
            batteryRingFgPaint.shader = shader
            canvas.drawArc(oval, -90f, sweepAngle, false, batteryRingFgPaint)
            batteryRingFgPaint.shader = null
        }

        // Prozentzahl in der Mitte des Rings
        val text = if (level >= 0) "$level%" else "--"
        batteryPercentPaint.textSize = ringRadius * 0.88f
        val fm = batteryPercentPaint.fontMetrics
        canvas.drawText(text, ringCx, ringCy - (fm.ascent + fm.descent) / 2f, batteryPercentPaint)
    }

    /**
     * Zeichnet die Aktions-Pille bei 6 Uhr, oberhalb des unteren Komplikations-Slots.
     * Farbe: Cyan (true/aktiv) oder Rot (false/inaktiv), konfigurierbar via Android App.
     * Doppelklick sendet eine Message an die verbundene Android App.
     */
    private fun drawActionPill(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config   = WatchFaceConfigCache
        val halfW    = radius * 0.266f
        val halfH    = radius * 0.060f
        // Pille: klar unterhalb der Health-Daten, genug Abstand zum Notification-Dot
        val centerY  = cy + radius * 0.72f

        pillBounds.set(cx - halfW, centerY - halfH, cx + halfW, centerY + halfH)
        // Tapp-Zone: nach oben/unten/seitlich erweitert für einfaches Antippen
        val tapPad = radius * 0.06f
        pillTapBounds.set(
            pillBounds.left  - tapPad,
            pillBounds.top   - tapPad,
            pillBounds.right + tapPad,
            pillBounds.bottom + tapPad
        )

        // Gedrückt-Zustand nach PILL_PRESS_DURATION_MS automatisch zurücksetzen
        val isPressedNow = pillPressed && (System.currentTimeMillis() - pillPressedAt < PILL_PRESS_DURATION_MS)

        val stateColor = colorFromPillId(if (config.actionPillState) config.actionPillColorTrue else config.actionPillColorFalse)
        // Beim Drücken: Aktiv-Farbe (True-Farbe) aufleuchten, sonst Zustandsfarbe
        val activeColor = if (isPressedNow) colorFromPillId(config.actionPillColorTrue) else stateColor

        // Gefüllte Pille (beim Drücken voller, sonst leicht transparent)
        val fillAlpha = if (isPressedNow) 240 else 180
        pillFillPaint.color = Color.argb(
            fillAlpha,
            Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor)
        )
        canvas.drawRoundRect(pillBounds, halfH, halfH, pillFillPaint)

        // Rand in voller Farbe
        pillStrokePaint.color = activeColor
        canvas.drawRoundRect(pillBounds, halfH, halfH, pillStrokePaint)
    }

    private fun colorFromPillId(id: String): Int = when (id) {
        "cyan"        -> Color.parseColor("#00BCD4")
        "red"         -> Color.parseColor("#F44336")
        "green"       -> Color.parseColor("#4CAF50")
        "neon_yellow" -> Color.parseColor("#EAFF00")
        "orange"      -> Color.parseColor("#FF9800")
        "white"       -> Color.WHITE
        "purple"      -> Color.parseColor("#9C27B0")
        else          -> Color.parseColor("#00BCD4")
    }

    /**
     * Wandelt einen rohen Datenpunkt-Farbwert in ein ARGB-Int.
     * Unterstützt "FF0000", "#FF0000", "0xFF0000" sowie Dezimal-Ganzzahlen.
     * Bei ungültigem Wert wird Schwarz zurückgegeben.
     */
    private fun parseColorValue(raw: String): Int {
        val s = raw.trim()
        if (s.isEmpty()) return Color.BLACK
        val hex = s.removePrefix("#").removePrefix("0x").removePrefix("0X")
        // Reiner 6-/8-stelliger Hex-Wert
        hex.toLongOrNull(16)?.let { v ->
            val rgb = (v and 0xFFFFFF).toInt()
            return Color.rgb((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        }
        // Fallback: Dezimal-Ganzzahl (z.B. manche ioBroker-Adapter liefern int)
        s.toLongOrNull()?.let { v ->
            val rgb = (v and 0xFFFFFF).toInt()
            return Color.rgb((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        }
        return Color.BLACK
    }

    /** Formatiert ein ARGB-Int als 6-stelligen Hex-String ohne Präfix (z.B. "FF0000"). */
    private fun colorToHex(color: Int): String =
        String.format("%06X", color and 0xFFFFFF)

    /**
     * Fordert beim Display-Einschalten einen sofortigen Daten-Refresh an.
     * Ab v5 fragt die Uhr selbst (ioBroker-Slots/States, Wetter) – kein Handy nötig.
     * Zusätzlich wird das Handy per MessageClient um einen frischen Akku-Push gebeten,
     * damit der Handy-Akkustand nicht durch Doze-Pausen auf dem Stand von morgens früh
     * eingefroren bleibt.
     */
    private fun requestPhoneRefresh() {
        WatchDataSyncManager.syncNow()
        // Handy um frischen Akku-Push bitten, damit Doze-Pausen kompensiert werden.
        scope.launch(Dispatchers.IO) {
            try {
                val nodes = Wearable.getNodeClient(context).connectedNodes.await()
                nodes.forEach { node ->
                    Wearable.getMessageClient(context)
                        .sendMessage(node.id, PATH_REQUEST_BATTERY, byteArrayOf())
                        .await()
                }
            } catch (e: Exception) {
                Log.w("IoSyncRenderer", "Akku-Anfrage an Handy fehlgeschlagen: ${e.message}")
            }
        }
    }

    /** Schaltet die Aktions-Pille (Seite 1) direkt am ioBroker-Adapter. */
    private fun triggerPillAction() {
        WatchDataSyncManager.toggleActionPill()
    }

    /** Schaltet eine Seite-2-Pille (pill=1 → 7-Uhr, pill=2 → 5-Uhr) direkt am Adapter. */
    private fun triggerP2PillAction(pill: Int) {
        if (pill == 1) WatchDataSyncManager.toggleP2Pill1() else WatchDataSyncManager.toggleP2Pill2()
    }

    /** Schaltet die Seite-3-Pille (Klipper) direkt am Moonraker-Adapter. */
    private fun triggerP3PillAction() {
        WatchDataSyncManager.toggleP3Pill()
    }

    /** Schreibt den getippten Slider-Wert (Seite 2) direkt in den ioBroker-Datenpunkt. */
    private fun sendSliderValue(value: Int) {
        WatchDataSyncManager.setBarValue(value)
    }

    /** Sendet den aktuellen NTP-Offset via DataItem an die verbundene Android App. */
    private fun sendNtpOffsetToPhone(offsetMs: Long, server: String) {
        scope.launch {
            try {
                val request = PutDataMapRequest.create(PATH_NTP_OFFSET_FROM_WATCH).apply {
                    dataMap.putLong(KEY_NTP_OFFSET_MS, offsetMs)
                    dataMap.putString("ntp_server", server)
                    dataMap.putLong("timestamp", System.currentTimeMillis())
                }.asPutDataRequest().setUrgent()
                Wearable.getDataClient(context).putDataItem(request).await()
                Log.d(TAG_PILL, "NTP-Offset an App gesendet: $offsetMs ms ($server)")
            } catch (e: Exception) {
                Log.w(TAG_PILL, "NTP-Offset senden fehlgeschlagen: ${e.message}")
            }
        }
    }

    // ── Wetter-Kreis (oben mittig, unter 12-Uhr-Markierung) ──────────────────

    /**
     * Zeichnet einen kleinen Kreis oben mittig mit Wettersymbol und Temperatur.
     * Positioniert zwischen den beiden Akku-Ringen.
     */
    private fun drawWeatherCircle(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache
        val circleRadius = radius * 0.18f
        // Positions-Feinjustierung (dp-Offset aus der App-Konfig)
        val circleCx = cx + config.weatherOffsetX * density
        // nach oben verschoben, Steps-Anzeige liegt darunter direkt über der Uhrzeit
        val circleCy = cy - radius * 0.64f - 20f * density + config.weatherOffsetY * density

        // Tap-Bereich für Wetter-App-Start merken (etwas größer als der Kreis).
        // Seiten/oben großzügig, unten (Richtung kcal) klein, damit kcal nicht getroffen wird.
        val weatherTapPad = circleRadius * 0.40f
        val weatherTapPadBottom = circleRadius * 0.05f
        weatherTapBounds.set(
            circleCx - circleRadius - weatherTapPad,
            circleCy - circleRadius - weatherTapPad,
            circleCx + circleRadius + weatherTapPad,
            circleCy + circleRadius + weatherTapPadBottom
        )

        // Wettersymbol zeichnen
        val iconSize = circleRadius * 0.80f
        val iconCy = circleCy - circleRadius * 0.22f
        drawWeatherIcon(canvas, circleCx, iconCy, iconSize, config.weatherCondition)

        // Temperatur: aus OpenWeather oder aus ioBroker-Datenpunkt
        val weatherScale = config.weatherTextScale / 100f
        weatherTempPaint.textSize = circleRadius * 0.72f * weatherScale
        val displayTemp: String = if (config.weatherTempSource == "iobroker" && config.weatherIoBrokerId.isNotBlank()) {
            val state = SmartHomeStateCache.states.firstOrNull { it.id == config.weatherIoBrokerId }
            val rawVal = state?.value ?: config.weatherTemp.toString()
            val num = rawVal.toFloatOrNull()
            if (num != null) "${num.toInt()}°" else "$rawVal°"
        } else {
            "${config.weatherTemp}°"
        }
        canvas.drawText(displayTemp, circleCx, circleCy + circleRadius * 0.55f + 5f * density, weatherTempPaint)
    }

    /**
     * Zeichnet ein einfaches Wettersymbol mit Canvas-Primitiven.
     */
    private fun drawWeatherIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, condition: String) {
        when (condition) {
            "clear" -> {
                // Sonne: gelber Kreis + Strahlen
                weatherIconPaint.color = Color.parseColor("#FFD600")
                weatherIconPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, size * 0.35f, weatherIconPaint)
                weatherIconPaint.style = Paint.Style.STROKE
                weatherIconPaint.strokeWidth = size * 0.08f
                for (i in 0 until 8) {
                    val angle = Math.toRadians((i * 45).toDouble())
                    val cos = Math.cos(angle).toFloat()
                    val sin = Math.sin(angle).toFloat()
                    canvas.drawLine(
                        cx + size * 0.50f * cos, cy + size * 0.50f * sin,
                        cx + size * 0.75f * cos, cy + size * 0.75f * sin,
                        weatherIconPaint
                    )
                }
                weatherIconPaint.style = Paint.Style.FILL
            }
            "partly_cloudy" -> {
                // Kleine Sonne + Wolke davor
                weatherIconPaint.color = Color.parseColor("#FFD600")
                weatherIconPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx - size * 0.15f, cy - size * 0.15f, size * 0.25f, weatherIconPaint)
                drawCloudShape(canvas, cx + size * 0.1f, cy + size * 0.1f, size * 0.7f, Color.parseColor("#BBBBBB"))
            }
            "cloudy" -> {
                drawCloudShape(canvas, cx, cy, size, Color.parseColor("#999999"))
            }
            "rain" -> {
                drawCloudShape(canvas, cx, cy - size * 0.15f, size * 0.8f, Color.parseColor("#888888"))
                // Regentropfen
                weatherIconPaint.color = Color.parseColor("#42A5F5")
                weatherIconPaint.style = Paint.Style.STROKE
                weatherIconPaint.strokeWidth = size * 0.08f
                weatherIconPaint.strokeCap = Paint.Cap.ROUND
                for (i in -1..1) {
                    val dx = i * size * 0.25f
                    canvas.drawLine(cx + dx, cy + size * 0.25f, cx + dx - size * 0.05f, cy + size * 0.55f, weatherIconPaint)
                }
                weatherIconPaint.style = Paint.Style.FILL
            }
            "snow" -> {
                drawCloudShape(canvas, cx, cy - size * 0.15f, size * 0.8f, Color.parseColor("#AAAAAA"))
                // Schneepunkte
                weatherIconPaint.color = Color.WHITE
                weatherIconPaint.style = Paint.Style.FILL
                val dotR = size * 0.06f
                for (i in -1..1) {
                    canvas.drawCircle(cx + i * size * 0.25f, cy + size * 0.35f, dotR, weatherIconPaint)
                    canvas.drawCircle(cx + i * size * 0.20f + size * 0.10f, cy + size * 0.55f, dotR, weatherIconPaint)
                }
            }
            "frost" -> {
                // Eiskristall-Symbol
                weatherIconPaint.color = Color.parseColor("#80D8FF")
                weatherIconPaint.style = Paint.Style.STROKE
                weatherIconPaint.strokeWidth = size * 0.08f
                weatherIconPaint.strokeCap = Paint.Cap.ROUND
                for (i in 0 until 6) {
                    val angle = Math.toRadians((i * 60).toDouble())
                    val cos = Math.cos(angle).toFloat()
                    val sin = Math.sin(angle).toFloat()
                    canvas.drawLine(cx, cy, cx + size * 0.55f * cos, cy + size * 0.55f * sin, weatherIconPaint)
                }
                weatherIconPaint.style = Paint.Style.FILL
            }
            "thunderstorm" -> {
                drawCloudShape(canvas, cx, cy - size * 0.2f, size * 0.8f, Color.parseColor("#666666"))
                // Blitz
                weatherIconPaint.color = Color.parseColor("#FFD600")
                weatherIconPaint.style = Paint.Style.STROKE
                weatherIconPaint.strokeWidth = size * 0.10f
                weatherIconPaint.strokeCap = Paint.Cap.ROUND
                val path = android.graphics.Path()
                path.moveTo(cx + size * 0.05f, cy + size * 0.05f)
                path.lineTo(cx - size * 0.10f, cy + size * 0.35f)
                path.lineTo(cx + size * 0.10f, cy + size * 0.35f)
                path.lineTo(cx - size * 0.05f, cy + size * 0.65f)
                canvas.drawPath(path, weatherIconPaint)
                weatherIconPaint.style = Paint.Style.FILL
            }
            else -> {
                drawCloudShape(canvas, cx, cy, size, Color.parseColor("#999999"))
            }
        }
    }

    /** Zeichnet eine einfache Wolkenform aus überlappenden Kreisen. */
    private fun drawCloudShape(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        weatherIconPaint.color = color
        weatherIconPaint.style = Paint.Style.FILL
        val r = size * 0.22f
        canvas.drawCircle(cx - size * 0.20f, cy, r, weatherIconPaint)
        canvas.drawCircle(cx + size * 0.15f, cy, r, weatherIconPaint)
        canvas.drawCircle(cx - size * 0.05f, cy - r * 0.6f, r * 1.1f, weatherIconPaint)
        canvas.drawCircle(cx + size * 0.05f, cy + r * 0.2f, r * 0.8f, weatherIconPaint)
    }

    // ── Gesundheitsdaten ────────────────────────────────────────────────────────

    /**
     * Zeichnet Gesundheitswerte (Puls, SpO2, Kalorien) unterhalb der Uhrzeit.
     * Positioniert sich am unteren Rand des Zifferblatts.
     */
    // Label, Value, Color, IconType
    private data class HealthItem(val label: String, val value: String, val color: Int, val icon: String)

    /**
     * Liest den aktuellen Zahlenwert einer Komplikation aus dem angegebenen Slot.
     * @param slotIdStr Slot-ID als String ("" = keine Komplikation gewählt)
     * @return Ganzzahliger Wert oder null, wenn nichts gewählt/lesbar ist.
     */
    private fun readComplicationNumber(slotIdStr: String): Int? {
        val id = slotIdStr.toIntOrNull() ?: return null
        val slot = complicationSlotsManager.complicationSlots[id] ?: return null
        val data = slot.complicationData.value
        val now = java.time.Instant.now()
        val raw: CharSequence? = when (data) {
            is RangedValueComplicationData -> return data.value.toInt()
            is ShortTextComplicationData   -> data.text.getTextAt(context.resources, now)
            is LongTextComplicationData    -> data.text.getTextAt(context.resources, now)
            else -> null
        }
        val str = raw?.toString() ?: return null
        val num = Regex("-?\\d+([.,]\\d+)?").find(str)?.value?.replace(',', '.')?.toFloatOrNull() ?: return null
        return num.toInt()
    }

    /**
     * Formatiert einen Health-Wert passend zur Einheit der gewählten Metrik.
     * - "%"    → Prozentanzeige (SpO2)
     * - "kcal" → kompaktes K-Format ab 1000 (z. B. 2360 → 2K4)
     * - "°C"   → Wert kommt in Zehntel-Grad (366 → 36,6°)
     * - sonst  → reine Zahl
     * value <= 0 bedeutet "kein Messwert" → Platzhalter.
     */
    private fun formatHealthValue(value: Int, unit: String): String {
        if (value <= 0) return if (unit == "%") "--%" else "--"
        return when (unit) {
            "%"  -> "$value%"
            "°C" -> "${value / 10},${value % 10}°"
            "kcal" -> if (value < 1000) "$value" else {
                val rounded   = Math.ceil(value / 100.0).toInt() * 100
                val thousands = rounded / 1000
                val hundreds  = (rounded % 1000) / 100
                if (hundreds == 0) "${thousands}K" else "${thousands}K${hundreds}"
            }
            else -> "$value"
        }
    }

    /**
     * Zeichnet die beiden Boden-Komplikationen in die unteren Kreistaschen des Hintergrundbilds.
     * BC1 (links): Puls oder ioBroker-Datenpunkt.
     * BC2 (rechts): wählbare Metrik (kcal/oxygen/bloodpressure/training) oder ioBroker-Datenpunkt.
     * Beide haben einen konfigurierbaren Fortschrittsring (ein-/ausschaltbar, Farben, Min/Max).
     *
     * Positionen (relativ zum Uhrmittelpunkt) passend zu den Kreistaschen im Hintergrundbild:
     *   leftCx  = cx - radius * 0.52, compCy = cy + radius * 0.58
     *   rightCx = cx + radius * 0.52, compCy = cy + radius * 0.58
     */
    private fun drawBottomComplications(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache
        if (!config.showBottomComp) return

        // Positions-Feinjustierung (dp-Offset aus der App-Konfig); X spreizt die Ringe symmetrisch:
        // X− → aufeinander zu, X+ → weiter auseinander
        val compCy     = cy + radius * 0.58f - 7f + config.bottomCompOffsetY * density
        val leftCx     = cx - radius * 0.52f - 3f - config.bottomCompOffsetX * density
        val rightCx    = cx + radius * 0.52f + 3f + config.bottomCompOffsetX * density
        val compRadius = radius * 0.17f

        // ── BC1 (links) – Puls oder ioBroker ──────────────────────────────────
        val bc1NumValue: Float
        val bc1Text: String
        if (config.bc1UseIoBroker) {
            bc1Text     = config.bc1IoValue
            bc1NumValue = config.bc1IoValue.replace(',', '.').toFloatOrNull() ?: 0f
        } else {
            val hr = HealthDataCache.heartRate.takeIf { it > 0 }
                ?: healthSensorManager.heartRate.takeIf { it > 0 }
                ?: config.phoneHeartRate.takeIf {
                    it > 0 && (System.currentTimeMillis() - config.phoneHealthLastReceived) < 1_800_000L
                }
            bc1NumValue = hr?.toFloat() ?: 0f
            bc1Text     = if (hr != null && hr > 0) "$hr" else "--"
        }
        val (bc1Col1, bc1Col2) = applyRingThreshold(
            colorFromId(config.bc1RingColor1), colorFromId(config.bc1RingColor2),
            bc1NumValue, config.bc1RingThreshEnabled, config.bc1RingThreshValue,
            config.bc1RingThreshDir, config.bc1RingThreshTarget, config.bc1RingThreshColor
        )
        drawBottomComp(
            canvas, leftCx, compCy, compRadius,
            label       = config.bc1Label,
            valueText   = bc1Text,
            numValue    = bc1NumValue,
            valueColor  = colorFromId(config.bc1Color),
            ringEnabled = config.bc1RingEnabled,
            ringColor1  = bc1Col1,
            ringColor2  = bc1Col2,
            ringMin     = config.bc1RingMin,
            ringMax     = config.bc1RingMax,
            ringWidth   = config.bc1RingWidth,
            textScale   = config.bc1TextScale / 100f
        )

        // ── BC2 (rechts) – wählbare Metrik oder ioBroker ──────────────────────
        val bc2NumValue: Float
        val bc2Text: String
        if (config.bc2UseIoBroker) {
            bc2Text     = config.bc2IoValue
            bc2NumValue = config.bc2IoValue.replace(',', '.').toFloatOrNull() ?: 0f
        } else {
            val phoneDataFresh = (System.currentTimeMillis() - config.phoneHealthLastReceived) < 1_800_000L
            when (config.bc2Metric) {
                "kcal" -> {
                    val kcal = HealthDataCache.calories.takeIf { it > 0 }
                        ?: config.phoneCalories.takeIf { it > 0 && phoneDataFresh }
                    bc2NumValue = kcal?.toFloat() ?: 0f
                    bc2Text     = kcal?.toString() ?: "--"
                }
                "oxygen" -> {
                    val o2 = HealthDataCache.spO2.takeIf { it > 0 }
                        ?: healthSensorManager.spO2.takeIf { it > 0 }
                        ?: config.phoneSpO2.takeIf { it > 0 && phoneDataFresh }
                    bc2NumValue = o2?.toFloat() ?: 0f
                    bc2Text     = if (o2 != null && o2 > 0) "$o2%" else "--"
                }
                "klipper_progress" -> {
                    // Druck-Status in Prozent (Moonraker display_status.progress, 0.0–1.0).
                    // Wird unabhängig von Seite 3 per WebSocket gefüllt (bc2KlipperProgress).
                    val pct = (config.bc2KlipperProgress.coerceIn(0f, 1f) * 100f)
                    bc2NumValue = pct
                    bc2Text     = "${pct.toInt()}%"
                }
                else -> {
                    // "bloodpressure" und "training": kein lokaler Sensor → ioBroker-Quelle nutzen
                    bc2NumValue = 0f
                    bc2Text     = "--"
                }
            }
        }
        val (bc2Col1, bc2Col2) = applyRingThreshold(
            colorFromId(config.bc2RingColor1), colorFromId(config.bc2RingColor2),
            bc2NumValue, config.bc2RingThreshEnabled, config.bc2RingThreshValue,
            config.bc2RingThreshDir, config.bc2RingThreshTarget, config.bc2RingThreshColor
        )
        // Beim Druck-Status mappt der Ring fest 0–100 % auf 0–360°,
        // unabhängig von den (für andere Metriken gedachten) Min/Max-Einstellungen.
        val bc2IsKlipper = !config.bc2UseIoBroker && config.bc2Metric == "klipper_progress"
        drawBottomComp(
            canvas, rightCx, compCy, compRadius,
            label       = config.bc2Label,
            valueText   = bc2Text,
            numValue    = bc2NumValue,
            valueColor  = colorFromId(config.bc2Color),
            ringEnabled = config.bc2RingEnabled,
            ringColor1  = bc2Col1,
            ringColor2  = bc2Col2,
            ringMin     = if (bc2IsKlipper) 0f   else config.bc2RingMin,
            ringMax     = if (bc2IsKlipper) 100f else config.bc2RingMax,
            ringWidth   = config.bc2RingWidth,
            textScale   = config.bc2TextScale / 100f
        )
    }

    /**
     * Wendet den Schwellenwert-Farbumschlag auf die beiden Ring-Farben an.
     * Ist der Schwellenwert aktiv und (je nach Richtung) über- bzw. unterschritten,
     * wird die gewählte Zielfarbe (erste oder zweite Verlaufsfarbe) durch threshColor ersetzt.
     * Gibt das ggf. angepasste Farbpaar (color1, color2) zurück.
     */
    private fun applyRingThreshold(
        color1: Int, color2: Int,
        value: Float, enabled: Boolean, threshold: Float,
        dir: String, target: String, threshColorId: String
    ): Pair<Int, Int> {
        if (!enabled) return color1 to color2
        val triggered = if (dir == "below") value <= threshold else value >= threshold
        if (!triggered) return color1 to color2
        val tc = colorFromId(threshColorId)
        return if (target == "color1") tc to color2 else color1 to tc
    }

    /**
     * Zeichnet eine einzelne Boden-Komplikation:
     * 1) Skeuomorphische Vertiefung (3D-Recess) als Hintergrund
     * 2) Optionaler Fortschrittsring (Gradient, von ringMin bis ringMax)
     * 3) Wert-Text zentriert
     * 4) Label-Text darunter (klein, gedimmt)
     */
    private fun drawBottomComp(
        canvas: Canvas,
        compCx: Float, compCy: Float, compRadius: Float,
        label: String,
        valueText: String,
        numValue: Float,
        valueColor: Int,
        ringEnabled: Boolean,
        ringColor1: Int, ringColor2: Int,
        ringMin: Float, ringMax: Float,
        ringWidth: Int,
        textScale: Float = 1f
    ) {
        val strokeW = ringWidth * density

        // 3D-Vertiefungs-Kreis hinter dem Ring
        drawEmbossedCircleRecess(canvas, compCx, compCy, compRadius + strokeW * 1.6f)

        val oval = RectF(
            compCx - compRadius, compCy - compRadius,
            compCx + compRadius, compCy + compRadius
        )

        if (ringEnabled) {
            // Hintergrundring (voller Kreis, gedimmt)
            bcRingBgPaint.strokeWidth = strokeW
            canvas.drawArc(oval, -90f, 360f, false, bcRingBgPaint)

            // Füll-Bogen proportional zum Wert zwischen Min und Max
            val fraction = if (ringMax > ringMin) {
                ((numValue - ringMin) / (ringMax - ringMin)).coerceIn(0f, 1f)
            } else 0f

            if (fraction > 0f) {
                val sweepAngle = fraction * 360f
                val shader = SweepGradient(compCx, compCy, intArrayOf(ringColor1, ringColor2), null)
                val matrix = Matrix()
                matrix.postRotate(-90f, compCx, compCy)
                shader.setLocalMatrix(matrix)
                bcRingFgPaint.strokeWidth = strokeW
                bcRingFgPaint.shader = shader
                canvas.drawArc(oval, -90f, sweepAngle, false, bcRingFgPaint)
                bcRingFgPaint.shader = null
            }
        }

        // Wert-Text (z. B. "72" oder "--")
        bcValuePaint.color    = valueColor
        bcValuePaint.textSize = compRadius * 0.68f * textScale
        val fm     = bcValuePaint.fontMetrics
        val valueY = compCy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(valueText, compCx, valueY, bcValuePaint)

        // Label (z. B. "BPM" oder "KCAL")
        if (label.isNotBlank()) {
            bcLabelPaint.textSize = compRadius * 0.28f * textScale
            val labelY = valueY + bcValuePaint.fontMetrics.descent + compRadius * 0.16f
            canvas.drawText(label.take(6).uppercase(), compCx, labelY, bcLabelPaint)
        }
    }

    private fun drawHealthData(canvas: Canvas, cx: Float, cy: Float, radius: Float, bx: Float = 0f, by: Float = 0f) {
        val config = WatchFaceConfigCache
        // Tipp-Zonen zurücksetzen; werden nur gesetzt wenn das Element gezeichnet wird
        bpmTapBounds.setEmpty()
        kcalTapBounds.setEmpty()
        // Daten gelten als "frisch" wenn in den letzten 30 Minuten empfangen
        val phoneDataFresh = (System.currentTimeMillis() - config.phoneHealthLastReceived) < 1_800_000L
        val items = mutableListOf<HealthItem>()

        // Puls: Komplikation (falls gewählt) > Health Connect > lokaler Sensor
        if (config.showHeartRate) {
            val hr = readComplicationNumber(config.hrComplication)
                ?: if (config.hrSource == "healthconnect") {
                    if (phoneDataFresh) config.phoneHeartRate else 0
                } else {
                    healthSensorManager.heartRate
                }
            val hrText = if (hr > 0) "$hr" else "--"
            items.add(HealthItem("BPM", hrText, colorFromId(config.hrColor), "heart"))
        }

        // Kalorien: Komplikation (falls gewählt) > Phone Health Connect > Watch Health Connect > lokaler Sensor
        if (config.showCalories) {
            val kcal: Int? = readComplicationNumber(config.kcalComplication)
                ?: if (config.kcalSource == "healthconnect") {
                    if (phoneDataFresh) config.phoneCalories.takeIf { it > 0 } else null
                } else {
                    // "local": Watch-eigene HC-Daten (zuverlässiger als Passive Listener auf Mobvoi Atlas)
                    // Passive Listener als Fallback, falls HC keine Daten hat
                    HealthDataCache.calories.takeIf { it > 0 }
                        ?: healthSensorManager.calories.takeIf { it > 0 }
                }
            // Label + Format ergeben sich aus der vom Handy gewählten Metrik.
            val kcalText = if (kcal != null) formatHealthValue(kcal, config.kcalUnit) else "--"
            items.add(HealthItem(config.kcalLabel, kcalText, colorFromId(config.kcalColor), "flame"))
        }

        // SpO2: Komplikation (falls gewählt) > Health Connect > lokaler Sensor
        if (config.showOxygen) {
            val o2 = readComplicationNumber(config.oxygenComplication)
                ?: if (config.oxygenSource == "healthconnect") {
                    if (phoneDataFresh) config.phoneSpO2 else 0
                } else {
                    healthSensorManager.spO2
                }
            val o2Text = formatHealthValue(o2, config.oxygenUnit)
            items.add(HealthItem(config.oxygenLabel, o2Text, colorFromId(config.oxygenColor), "oxygen"))
        }

        if (items.isEmpty()) return

        val hrScale    = config.hrTextScale / 100f
        val kcalScale  = config.kcalTextScale / 100f
        val stepsScale = config.stepsTextScale / 100f

        // Abstände je nach Anzahl aktiver Health-Elemente anpassen:
        // 2 Elemente → weiter auseinander, 3 Elemente → äußere etwas näher zur Mitte
        val itemWidth = when (items.size) {
            2    -> radius * 1.00f
            3    -> radius * 0.72f
            else -> radius * 0.80f
        }
        val totalWidth = items.size * itemWidth
        val startX     = cx - totalWidth / 2f + itemWidth / 2f + bx
        val baseY      = cy + radius * 0.44f + by

        for ((index, item) in items.withIndex()) {
            val scaleFactor = when (item.icon) {
                "heart" -> hrScale
                "flame" -> kcalScale
                "steps" -> stepsScale
                else    -> 1f
            }
            val isSteps   = item.icon == "steps"
            val labelSize = radius * 0.070f * scaleFactor
            val valueSize = radius * 0.130f * scaleFactor
            val iconSize  = radius * 0.065f * scaleFactor

            val dp = context.resources.displayMetrics.density
            val x = startX + index * itemWidth + when (item.icon) {
                "heart" -> -5f * dp
                "flame" -> 5f * dp
                else    -> 0f
            }

            healthLabelPaint.textSize = labelSize
            healthValuePaint.textSize = valueSize

            if (isSteps) {
                // Schritte: Symbol + Zahl inline, versetzt
                val stepsValueSize = radius * 0.105f * scaleFactor
                val stepsOffsetX = 112f * dp
                val stepsOffsetY = 29f * dp

                healthValuePaint.textSize = stepsValueSize
                healthValuePaint.color    = item.color

                val valueWidth = healthValuePaint.measureText(item.value)
                val totalW = iconSize + iconSize * 0.35f + valueWidth
                val leftX = x - totalW / 2f + stepsOffsetX

                drawHealthIcon(canvas, leftX + iconSize / 2f, baseY + stepsOffsetY - iconSize * 0.15f, iconSize, "steps")

                healthValuePaint.textAlign = Paint.Align.LEFT
                canvas.drawText(item.value, leftX + iconSize + iconSize * 0.35f, baseY + stepsOffsetY + stepsValueSize * 0.35f, healthValuePaint)
                healthValuePaint.textAlign = Paint.Align.CENTER
            } else {
                val labelWidth      = healthLabelPaint.measureText(item.label)
                val iconGap         = iconSize * 0.35f
                val totalLabelWidth = iconSize + iconGap + labelWidth
                val labelStartX     = x - totalLabelWidth / 2f

                drawHealthIcon(canvas, labelStartX + iconSize / 2f, baseY - labelSize * 0.30f, iconSize, item.icon,
                    colorOverride = if (item.icon == "heart") item.color else null)

                healthLabelPaint.color     = Color.parseColor("#AAAAAA")
                healthLabelPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(item.label, labelStartX + iconSize + iconGap, baseY, healthLabelPaint)
                healthLabelPaint.textAlign = Paint.Align.CENTER

                healthValuePaint.color = item.color
                canvas.drawText(item.value, x, baseY + valueSize * 1.2f, healthValuePaint)

                // Tipp-Zone für Puls/Kalorien merken (Symbol + Label + Wert umschließen)
                if (item.icon == "heart" || item.icon == "flame") {
                    val valueWidth = healthValuePaint.measureText(item.value)
                    val pad   = radius * 0.04f
                    val left  = minOf(labelStartX, x - valueWidth / 2f) - pad
                    val right = maxOf(labelStartX + totalLabelWidth, x + valueWidth / 2f) + pad
                    val top    = baseY - labelSize - pad
                    val bottom = baseY + valueSize * 1.2f + valueSize * 0.4f + pad
                    if (item.icon == "heart") bpmTapBounds.set(left, top, right, bottom)
                    else kcalTapBounds.set(left, top, right, bottom)
                }
            }
        }
    }

    /**
     * Zeichnet Schritte oberhalb der Uhrzeit (zentriert).
     * Schlafdauer wurde auf Seite 2 verschoben.
     */
    private fun drawStepsAndSleep(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache
        val scale     = config.stepsTextScale / 100f
        val valueSize = radius * 0.130f * scale
        val iconSize  = radius * 0.090f * scale
        val gap       = iconSize * 0.45f
        // ~halbe Schrifthöhe weiter nach oben verschoben
        val rowY      = cy - radius * 0.30f - 5f * density - valueSize * 0.5f

        // Schritte: aus Komplikation (System-Schrittzähler) oder lokalem Sensor
        val steps = readComplicationNumber("6") ?: healthSensorManager.steps.takeIf { it > 0 }
        val stepsText = steps?.toString() ?: "--"

        healthValuePaint.textSize  = valueSize
        healthValuePaint.textAlign = Paint.Align.LEFT

        // ── Schritte (zentriert, da Schlaf auf Seite 2) ──────────────────
        healthValuePaint.color = colorFromId(config.stepsColor)
        val stepsW    = healthValuePaint.measureText(stepsText)
        val stepsLeft = cx - (iconSize + gap + stepsW) / 2f
        drawHealthIcon(canvas, stepsLeft + iconSize / 2f, rowY - valueSize * 0.30f, iconSize, "steps")
        canvas.drawText(stepsText, stepsLeft + iconSize + gap, rowY, healthValuePaint)

        healthValuePaint.textAlign = Paint.Align.CENTER
    }

    // Wiederverwendbarer Paint + Path für Health-Icons (keine Allocation pro Frame)
    private val healthIconPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }
    private val healthIconPath = android.graphics.Path()

    /** Zeichnet ein kleines Icon (Herz, Flamme, O2-Tropfen) für die Gesundheitsanzeige.
     *  colorOverride: optionale Farbe (z. B. für das Herz, das die Puls-Schriftfarbe trägt). */
    private fun drawHealthIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, type: String, colorOverride: Int? = null) {
        healthIconPath.reset()
        when (type) {
            "heart" -> {
                healthIconPaint.color = colorOverride ?: Color.parseColor("#AAAAAA")
                val s = size * 0.55f
                healthIconPath.moveTo(cx, cy + s * 0.6f)
                healthIconPath.cubicTo(cx - s * 1.3f, cy - s * 0.2f, cx - s * 0.6f, cy - s * 1.2f, cx, cy - s * 0.5f)
                healthIconPath.cubicTo(cx + s * 0.6f, cy - s * 1.2f, cx + s * 1.3f, cy - s * 0.2f, cx, cy + s * 0.6f)
                healthIconPath.close()
                canvas.drawPath(healthIconPath, healthIconPaint)
            }
            "flame" -> {
                healthIconPaint.color = Color.parseColor("#FF9800")
                val s = size * 0.55f
                healthIconPath.moveTo(cx, cy + s * 0.7f)
                healthIconPath.cubicTo(cx - s * 0.8f, cy + s * 0.1f, cx - s * 0.5f, cy - s * 0.6f, cx, cy - s * 0.9f)
                healthIconPath.cubicTo(cx + s * 0.5f, cy - s * 0.6f, cx + s * 0.8f, cy + s * 0.1f, cx, cy + s * 0.7f)
                healthIconPath.close()
                canvas.drawPath(healthIconPath, healthIconPaint)
            }
            "oxygen" -> {
                healthIconPaint.color = Color.parseColor("#AAAAAA")
                val s = size * 0.50f
                healthIconPath.moveTo(cx, cy - s * 0.9f)
                healthIconPath.cubicTo(cx - s * 0.8f, cy + s * 0.1f, cx - s * 0.6f, cy + s * 0.8f, cx, cy + s * 0.8f)
                healthIconPath.cubicTo(cx + s * 0.6f, cy + s * 0.8f, cx + s * 0.8f, cy + s * 0.1f, cx, cy - s * 0.9f)
                healthIconPath.close()
                canvas.drawPath(healthIconPath, healthIconPaint)
            }
            "steps" -> {
                // Zwei diagonale Striche als einfaches Schritt-Symbol
                healthIconPaint.color = Color.parseColor("#AAAAAA")
                healthIconPaint.style = Paint.Style.STROKE
                healthIconPaint.strokeWidth = size * 0.22f
                healthIconPaint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(cx - size * 0.55f, cy - size * 0.35f, cx - size * 0.10f, cy + size * 0.45f, healthIconPaint)
                canvas.drawLine(cx + size * 0.10f, cy - size * 0.35f, cx + size * 0.55f, cy + size * 0.45f, healthIconPaint)
                healthIconPaint.style = Paint.Style.FILL
            }
            "sleep" -> {
                // Sichelmond (Mondsichel) durch zwei überlappende Kreise + kleine z's
                healthIconPaint.color = Color.parseColor("#AAAAAA")
                healthIconPaint.style = Paint.Style.FILL
                val r = size * 0.62f
                // Voller Mondkreis
                canvas.drawCircle(cx, cy, r, healthIconPaint)
                // Ausschnitt: Hintergrundfarbe ausstanzen → Sichelform
                val prevColor = healthIconPaint.color
                healthIconPaint.color = Color.parseColor("#000000")
                canvas.drawCircle(cx + r * 0.45f, cy - r * 0.25f, r * 0.85f, healthIconPaint)
                healthIconPaint.color = prevColor
                // Kleine "z"-Striche oben rechts
                healthIconPaint.style = Paint.Style.STROKE
                healthIconPaint.strokeWidth = size * 0.10f
                healthIconPaint.strokeCap = Paint.Cap.ROUND
                val zx = cx + r * 0.75f
                val zy = cy - r * 0.85f
                val zs = size * 0.28f
                canvas.drawLine(zx - zs * 0.5f, zy - zs * 0.5f, zx + zs * 0.5f, zy - zs * 0.5f, healthIconPaint)
                canvas.drawLine(zx + zs * 0.5f, zy - zs * 0.5f, zx - zs * 0.5f, zy + zs * 0.5f, healthIconPaint)
                canvas.drawLine(zx - zs * 0.5f, zy + zs * 0.5f, zx + zs * 0.5f, zy + zs * 0.5f, healthIconPaint)
                healthIconPaint.style = Paint.Style.FILL
            }
        }
    }

    // ── Custom ioBroker-Slots ──────────────────────────────────────────────────

    private val customSlotLabelPaint = Paint().apply {
        color = Color.parseColor("#888888")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.RIGHT
    }
    private val customSlotValuePaint = Paint().apply {
        color = Color.parseColor("#EAFF00")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
    }

    /**
     * Zeichnet bis zu 4 ioBroker-Werte-Slots:
     * - Slot 4: horizontaler Balken direkt unter der Uhrzeit (wenn Label gesetzt)
     * - Slots 1/2/3: nebeneinander unterhalb des Balkens (Label grau, Wert Neon-Gelb)
     */
    private fun drawCustomSlots(canvas: Canvas, cx: Float, cy: Float, radius: Float, clockBottomY: Float) {
        val config = WatchFaceConfigCache
        // Slot-Wertfarbe aus Konfiguration anwenden
        customSlotValuePaint.color = colorFromId(config.slotColor)

        val dp7 = 7f * context.resources.displayMetrics.density
        val gap = radius * 0.035f
        var nextY = clockBottomY + dp7

        // ── Slot 4: Balken-Graph ───────────────────────────────────────────
        slot4BarTapBounds.setEmpty()
        if (config.customSlot4Label.isNotBlank()) {
            val slot4Scale = config.slot4TextScale / 100f
            val barW     = radius * 0.88f
            val barH     = radius * 0.055f
            val barLeft  = cx - barW / 2f
            val barRight = cx + barW / 2f
            val barCorner = barH / 2f
            // Balken (mit Beschriftung) um seine eigene Höhe nach unten verschieben
            nextY += barH
            // Tap-Zone für Klipper-Tap → Page 3 merken
            slot4BarTapBounds.set(barLeft, nextY, barRight, nextY + barH)

            val minVal = config.customSlot4BarMin
            val maxVal = config.customSlot4BarMax

            // Klipper-Override: wenn Klipper aktiviert ist und der Drucker gerade druckt,
            // wird der konfigurierte Klipper-Wert anstelle des ioBroker-Werts angezeigt.
            val useKlipperOverride = config.customSlot4UseKlipper && config.klipperEnabled && config.klipperIsActive
            val (curValRaw, barColor) = if (useKlipperOverride) {
                val klipperFloat = when (config.customSlot4KlipperSource) {
                    "nozzle_temp"  -> config.klipperNozzleTemp
                    "bed_temp"     -> config.klipperBedTemp
                    "chamber_temp" -> config.klipperChamberTemp
                    "fan"          -> config.klipperFanPercent
                    "speed"        -> config.klipperSpeedMms
                    else           -> config.klipperPrintProgress * 100f   // "progress"
                }
                Pair("%.1f".format(klipperFloat), colorFromPillId(config.customSlot4KlipperColorActive))
            } else {
                var c = colorFromPillId(config.customSlot4BarColor)
                val raw = config.customSlot4Value
                val fv = raw.replace(',', '.').toFloatOrNull() ?: minVal
                // Warnstufen: Balkenfarbe wechselt bei Unterschreiten der Schwelle (absoluter
                // Wert). NaN = deaktiviert; Stufe 2 hat Vorrang.
                if (!config.slot4Warn1Value.isNaN() && fv <= config.slot4Warn1Value) c = colorFromPillId(config.slot4Warn1Color)
                if (!config.slot4Warn2Value.isNaN() && fv <= config.slot4Warn2Value) c = colorFromPillId(config.slot4Warn2Color)
                Pair(raw, c)
            }
            val curVal = curValRaw.replace(',', '.').toFloatOrNull() ?: minVal
            val fraction = if (maxVal > minVal) ((curVal - minVal) / (maxVal - minVal)).coerceIn(0f, 1f) else 0f

            // Hintergrund
            canvas.drawRoundRect(
                RectF(barLeft, nextY, barRight, nextY + barH),
                barCorner, barCorner, progressBgPaint
            )
            // Füllung bzw. Slider-Knopf
            val fillPaint = Paint().apply {
                color = barColor
                isAntiAlias = true
                style = Paint.Style.FILL
            }
            if (config.customSlot4BarIsSlider) {
                // Slider: gefüllte Strecke (links → Thumb) + Knopf im gleichen Design
                val barCy = nextY + barH / 2f
                val thumbX = (barLeft + barW * fraction).coerceIn(barLeft, barRight)
                if (thumbX > barLeft + barCorner) {
                    canvas.drawRoundRect(
                        RectF(barLeft, nextY, thumbX, nextY + barH),
                        barCorner, barCorner, fillPaint
                    )
                }
                val thumbR = barH * 0.95f
                canvas.drawCircle(thumbX, barCy, thumbR, fillPaint)
                canvas.drawCircle(thumbX, barCy, thumbR * 0.5f, progressBgPaint)
            } else if (fraction > 0f) {
                val minFill = barLeft + barCorner * 2
                canvas.drawRoundRect(
                    RectF(barLeft, nextY, (barLeft + barW * fraction).coerceAtLeast(minFill), nextY + barH),
                    barCorner, barCorner, fillPaint
                )
            }

            // Label + Wert als kleine Überschrift (optional)
            if (config.customSlot4BarShowLabel) {
                val labelSize = radius * 0.072f * slot4Scale
                customSlotLabelPaint.textSize = labelSize
                customSlotLabelPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(config.customSlot4Label.take(3).uppercase(), barLeft, nextY - labelSize * 0.18f, customSlotLabelPaint)
                customSlotValuePaint.textSize = labelSize
                customSlotValuePaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(curValRaw, barRight, nextY - labelSize * 0.18f, customSlotValuePaint)
            }

            nextY += barH + 3f * context.resources.displayMetrics.density
        }

        // Werte-Slots (mit Beschriftung) um ~eine Schrifthöhe nach unten verschieben
        nextY += radius * 0.10f

        // ── Slots 1 / 2 / 3 nebeneinander (dynamisch zentriert) ─────────
        // Abstand zwischen Slot-Mittelpunkten skaliert mit max. Schriftgröße
        val maxSlotScale = listOfNotNull(
            if (config.customSlot1Label.isNotBlank()) config.slot1TextScale / 100f else null,
            if (config.customSlot2Label.isNotBlank()) config.slot2TextScale / 100f else null,
            if (config.customSlot3Label.isNotBlank()) config.slot3TextScale / 100f else null
        ).maxOrNull() ?: 1f
        val slotSpacing = radius * 0.33f * maxSlotScale

        fun drawSlot(label: String, value: String, slotCx: Float, slotScale: Float) {
            val fontSize = radius * 0.10f * slotScale
            customSlotLabelPaint.textSize = fontSize
            customSlotValuePaint.textSize = fontSize
            val fm = customSlotValuePaint.fontMetrics
            val slotY = nextY - fm.ascent
            val labelText = label.take(3).uppercase()
            // Abstand skaliert mit Schriftgröße, damit Beschriftung bei größerer Schrift mitläuft
            val scaledGap = fontSize * 0.55f
            customSlotLabelPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(labelText, slotCx - scaledGap / 2f, slotY, customSlotLabelPaint)
            customSlotValuePaint.textAlign = Paint.Align.LEFT
            canvas.drawText(value, slotCx + scaledGap / 2f, slotY, customSlotValuePaint)
        }

        // Nur aktive Slots sammeln
        data class SlotData(val label: String, val value: String, val scale: Float)
        val activeSlots = mutableListOf<SlotData>()
        if (config.customSlot1Label.isNotBlank()) activeSlots.add(SlotData(config.customSlot1Label, config.customSlot1Value, config.slot1TextScale / 100f))
        if (config.customSlot2Label.isNotBlank()) activeSlots.add(SlotData(config.customSlot2Label, config.customSlot2Value, config.slot2TextScale / 100f))
        if (config.customSlot3Label.isNotBlank()) activeSlots.add(SlotData(config.customSlot3Label, config.customSlot3Value, config.slot3TextScale / 100f))

        // Dynamisch zentrieren: egal welche/wieviele Slots aktiv sind
        val count = activeSlots.size
        if (count > 0) {
            val totalWidth = (count - 1) * slotSpacing
            val startX = cx - totalWidth / 2f
            for ((i, slot) in activeSlots.withIndex()) {
                drawSlot(slot.label, slot.value, startX + i * slotSpacing, slot.scale)
            }
        }
    }

    // ── Hilfsmethoden ─────────────────────────────────────────────────────────

    private fun colorFromId(id: String): Int = when (id) {
        "white"       -> Color.WHITE
        "neon_yellow" -> Color.parseColor("#EAFF00")
        "cyan"        -> Color.parseColor("#00BCD4")
        "red"         -> Color.parseColor("#F44336")
        "orange"      -> Color.parseColor("#FF9800")
        "purple"      -> Color.parseColor("#9C27B0")
        "green"       -> Color.parseColor("#4CAF50")
        else          -> Color.parseColor("#E8E8E8")
    }

    private fun dimColor(color: Int, factor: Float): Int {
        val r = (((color shr 16) and 0xFF) * factor).toInt().coerceIn(0, 255)
        val g = (((color shr 8)  and 0xFF) * factor).toInt().coerceIn(0, 255)
        val b = ((color          and 0xFF) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    // ── 3D Vertiefungs-Helfer ─────────────────────────────────────────────────

    /**
     * Zeichnet eine skeuomorphische Vertiefung (eingestanzter Panel-Look).
     * Schichten: 1) Dunkle Basis  2) Innenschatten-Strokes  3) Heller Rand-Reflex
     * Alle Paints sind Klassen-Member → keine Allokation pro Frame.
     */
    private fun drawEmbossedRecess(canvas: Canvas, rect: RectF, cornerRadius: Float) {
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, recessFillPaint)
        for ((i, alpha) in recessShadowAlphas.withIndex()) {
            val inset = i * 3.2f
            val cr = (cornerRadius - inset).coerceAtLeast(2f)
            recessInnerShadowPaint.color = Color.argb(alpha, 0, 0, 0)
            recessInnerShadowPaint.strokeWidth = 5f
            recessTempRect.set(
                rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset
            )
            canvas.drawRoundRect(recessTempRect, cr, cr, recessInnerShadowPaint)
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, recessRimPaint)
    }

    /**
     * Zeichnet einen Vertiefungs-Kreis (quadratische RectF → vollständiger Radius als Eckenradius).
     */
    private fun drawEmbossedCircleRecess(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        recessTempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        drawEmbossedRecess(canvas, recessTempRect, radius)
    }

    /**
     * Zeichnet einen Sekundenring am äußeren Rand des Zifferblatts.
     * Jede Sekunde füllt 6° (360° / 60 s), Startpunkt ist 12 Uhr (−90°).
     * Ringbreite und -farbe werden aus WatchFaceConfigCache gelesen.
     *
     * Glow-Effekt: Im gefüllten Bereich strahlt ein nach innen wachsender Schein
     * in der Ringfarbe — er wächst mit den Sekunden mit und endet exakt am selben
     * Winkel wie der sichtbare Bogen.
     */
    private fun drawSecondsRing(canvas: Canvas, bounds: Rect, seconds: Int) {
        val config = WatchFaceConfigCache
        val ringWidthPx = config.secondsRingWidth * density
        val inset = ringWidthPx / 2f
        val oval = RectF(
            bounds.left  + inset,
            bounds.top   + inset,
            bounds.right - inset,
            bounds.bottom - inset
        )

        // Hintergrund-Track (voller Kreis, sehr transparent)
        secondsRingBgPaint.strokeWidth = ringWidthPx
        canvas.drawArc(oval, -90f, 360f, false, secondsRingBgPaint)

        val sweepAngle = seconds / 60f * 360f
        if (sweepAngle > 0f) {
            val ringColor = colorFromId(config.secondsRingColorId)
            val r = Color.red(ringColor)
            val g = Color.green(ringColor)
            val b = Color.blue(ringColor)

            // ── Glow-Schein nach innen ─────────────────────────────────────
            // Schein startet am inneren Rand des Rings und strahlt ~18 % des
            // Radius nach innen. Jede Schicht wird mit BUTT-Cap gezeichnet
            // damit der Schein exakt am selben Winkel endet wie der Ring.
            // glowFactor 0.0 = kein Schein, 1.0 = maximale Breite
            val glowFactor = config.secondsGlowWidth / 100f
            val glowSteps = 10
            val glowDepth = minOf(bounds.width(), bounds.height()) * 0.09f * glowFactor
            val layerWidth = (glowDepth / glowSteps) * 2.2f
            secondsGlowPaint.strokeWidth = layerWidth

            if (glowFactor > 0f) for (step in 0 until glowSteps) {
                val t = step.toFloat() / glowSteps   // 0 = dicht am Ring, 1 = weiter innen
                // Quadratische Abschwächung: hell am Ring, schnell transparent nach innen
                val alpha = ((1f - t) * (1f - t) * 140).toInt()
                if (alpha < 3) continue

                // Inset: innerer Rand des Rings + schrittweise nach innen
                val glowInset = ringWidthPx + glowDepth * t
                val glowOval = RectF(
                    bounds.left  + glowInset,
                    bounds.top   + glowInset,
                    bounds.right - glowInset,
                    bounds.bottom - glowInset
                )
                secondsGlowPaint.color = Color.argb(alpha, r, g, b)
                canvas.drawArc(glowOval, -90f, sweepAngle, false, secondsGlowPaint)
            }

            // ── Haupt-Arc (auf dem Glow, damit er scharf bleibt) ──────────
            secondsRingFgPaint.color = ringColor
            secondsRingFgPaint.strokeWidth = ringWidthPx
            canvas.drawArc(oval, -90f, sweepAngle, false, secondsRingFgPaint)
        }
    }

    private fun drawTickMarks(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val tickRadius = radius * 0.92f
        for (i in 0 until 60) {
            val angle       = Math.toRadians((i * 6 - 90).toDouble())
            val cos         = Math.cos(angle).toFloat()
            val sin         = Math.sin(angle).toFloat()
            val isHour      = i % 5 == 0
            val innerRadius = if (isHour) tickRadius - radius * 0.10f else tickRadius - radius * 0.05f
            val paint       = if (isHour) accentTickPaint else tickPaint
            canvas.drawLine(
                cx + innerRadius * cos, cy + innerRadius * sin,
                cx + tickRadius  * cos, cy + tickRadius  * sin,
                paint
            )
        }
    }

    private fun drawComplications(
        canvas: Canvas,
        zonedDateTime: ZonedDateTime,
        isAmbient: Boolean
    ) {
        // Sunrise/Sunset-Komplikation (Slot 2 = links): Schriftgröße + Farbe aus Config anwenden
        val sunriseScale = WatchFaceConfigCache.sunriseTextScale / 100f
        val sunriseArgb  = colorFromId(WatchFaceConfigCache.sunriseColor)
        complicationSlotsManager.complicationSlots[2]?.let { slot ->
            (slot.renderer as? CanvasComplicationDrawable)?.drawable?.activeStyle?.apply {
                textSize     = (30f * sunriseScale).toInt().coerceAtLeast(8)
                titleSize    = (22f * sunriseScale).toInt().coerceAtLeast(6)
                textColor = sunriseArgb
            }
        }
        // Slot 6 (Schritte) wird nicht mehr nativ gerendert – die Schritte werden
        // zusammen mit der Schlafdauer eigens gezeichnet (drawStepsAndSleep). Der Slot
        // bleibt aktiv, damit der System-Schrittzähler weiter Daten liefert.
        complicationSlotsManager.complicationSlots.forEach { (id, slot) ->
            if (id == 6) return@forEach
            // Slot 2 = Sonnenauf-/-untergang: nur zeichnen, wenn in der App aktiviert
            if (id == 2 && !WatchFaceConfigCache.showSunrise) return@forEach
            if (slot.enabled) slot.render(canvas, zonedDateTime, renderParameters)
        }
    }

    override fun renderHighlightLayer(
        canvas: Canvas,
        bounds: Rect,
        zonedDateTime: ZonedDateTime,
        sharedAssets: SharedAssets
    ) {
        complicationSlotsManager.complicationSlots.forEach { (_, slot) ->
            if (slot.enabled) slot.renderHighlightLayer(canvas, zonedDateTime, renderParameters)
        }
    }

    override fun onTapEvent(
        tapType: Int,
        tapEvent: TapEvent,
        complicationSlot: androidx.wear.watchface.ComplicationSlot?
    ) {
        val x = tapEvent.xPos.toFloat()
        val y = tapEvent.yPos.toFloat()
        val config = WatchFaceConfigCache

        // ── Heizungsplaner-Overlay hat Priorität, solange es sichtbar ist ──────
        if (heatingOverlayVisible) {
            if (tapType == TapType.UP) {
                when {
                    heatingMinusBounds.contains(x, y) -> WatchDataSyncManager.adjustHeatingTarget(-config.heatingStep)
                    heatingPlusBounds.contains(x, y)   -> WatchDataSyncManager.adjustHeatingTarget(config.heatingStep)
                    heatingModeOffBounds.contains(x, y)    -> WatchDataSyncManager.setHeatingMode("off")
                    heatingModeAutoBounds.contains(x, y)   -> WatchDataSyncManager.setHeatingMode("auto")
                    heatingModeManualBounds.contains(x, y) -> WatchDataSyncManager.setHeatingMode("heat")
                    else -> heatingOverlayVisible = false  // Tap außerhalb aller Buttons = schließen
                }
                invalidate()
            }
            return
        }

        // ── RGB-Farbwahlrad-Overlay hat Priorität, solange es sichtbar ist ──
        if (p2ColorWheelVisible) {
            if (tapType == TapType.DOWN) {
                // Weißton-Buttons (Kelvin) oben: schreiben in den konfigurierten Datenpunkt
                if (!p2ColorTempWarmBounds.isEmpty && p2ColorTempWarmBounds.contains(x, y)) {
                    WatchDataSyncManager.setColorTempValue(config.conP2ColorTempWarm)
                    p2ColorWheelVisible = false
                    invalidate()
                } else if (!p2ColorTempNeutralBounds.isEmpty && p2ColorTempNeutralBounds.contains(x, y)) {
                    WatchDataSyncManager.setColorTempValue(config.conP2ColorTempNeutral)
                    p2ColorWheelVisible = false
                    invalidate()
                } else if (!p2ColorTempColdBounds.isEmpty && p2ColorTempColdBounds.contains(x, y)) {
                    WatchDataSyncManager.setColorTempValue(config.conP2ColorTempCold)
                    p2ColorWheelVisible = false
                    invalidate()
                } else if (!p2ColorSaveBounds.isEmpty && p2ColorSaveBounds.contains(x, y)) {
                    // Save: aktuell gewählte Farbe in den Datenpunkt schreiben
                    WatchDataSyncManager.setColorValue(colorToHex(p2ColorWheelSelected))
                    p2ColorWheelVisible = false
                    invalidate()
                } else {
                    val dist = hypot(x - p2ColorWheelCx, y - p2ColorWheelCy)
                    if (dist <= p2ColorWheelRadius) {
                        // Auf dem Rad: Farbton (Winkel) + Sättigung (Radius) ableiten
                        val angle = (Math.toDegrees(
                            atan2((y - p2ColorWheelCy).toDouble(), (x - p2ColorWheelCx).toDouble())
                        ).toFloat() + 360f) % 360f
                        val sat = (dist / p2ColorWheelRadius).coerceIn(0f, 1f)
                        p2ColorWheelSelected = Color.HSVToColor(floatArrayOf(angle, sat, 1f))
                        invalidate()
                    } else {
                        // Außerhalb von Rad und Button = Abbrechen
                        p2ColorWheelVisible = false
                        invalidate()
                    }
                }
            }
            return
        }

        // ── Seite 2: Farb-Streifen antippen öffnet das Farbwahlrad ──────────
        // (vor der 9-Uhr-Navigation, da der Streifen in deren Zone liegt)
        if (currentPage == 1 && !page2ColorStripBounds.isEmpty && page2ColorStripBounds.contains(x, y)) {
            if (tapType == TapType.UP) {
                p2ColorWheelSelected = parseColorValue(config.p2ColorValue)
                p2ColorWheelVisible = true
                invalidate()
            }
            return
        }

        // ── 9-Uhr: Doppeltipp wechselt Seite 1↔2 (nicht auf Seite 3); ein
        // Langdruck öffnet von JEDER Seite aus das Heizungsplaner-Overlay ──────
        if (nineOClockTapBounds.contains(x, y)) {
            if (tapType == TapType.DOWN) {
                nineOClockDownAt = System.currentTimeMillis()
            } else if (tapType == TapType.UP) {
                val heldMs = System.currentTimeMillis() - nineOClockDownAt
                if (heldMs >= NINE_OCLOCK_LONG_PRESS_MS && config.heatingEnabled) {
                    page2LastTapTime = 0L
                    heatingOverlayVisible = true
                    WatchDataSyncManager.syncNow()
                    invalidate()
                    return
                }
                if (currentPage != 2) {
                    val now = System.currentTimeMillis()
                    if (now - page2LastTapTime <= DOUBLE_TAP_MS) {
                        currentPage = 1 - currentPage
                        page2LastTapTime = 0L
                        WatchDataSyncManager.setActivePage(currentPage)
                        // Beim Wechsel auf Seite 2 die aktuellsten Data-Layer-Werte
                        // nachladen, damit die 4 Werte sofort frisch sind – auch wenn
                        // zwischenzeitliche onDataChanged-Updates verpasst wurden.
                        if (currentPage == 1) loadInitialConfig()
                        invalidate()
                    } else {
                        page2LastTapTime = now
                    }
                }
            }
            return
        }

        // ── 12-Uhr Doppeltipp: Seite 2 → Seite 3, Seite 3 → Seite 1 ────────
        if (twelveOClockTapBounds.contains(x, y) && (currentPage == 1 || currentPage == 2)) {
            if (tapType == TapType.UP) {
                val now = System.currentTimeMillis()
                if (now - page3LastTapTime <= DOUBLE_TAP_MS) {
                    page3LastTapTime = 0L
                    currentPage = if (currentPage == 1) 2 else 0
                    WatchDataSyncManager.setActivePage(currentPage)
                    invalidate()
                } else {
                    page3LastTapTime = now
                }
            }
            return
        }

        // ── Seite 2: Slider – Tippen springt zur getippten Position ─────────
        // Bewusst kein Ziehen (Drag), da das die Schnelleinstellungen / die
        // Benachrichtigungsleiste der Uhr herunterziehen würde. Stattdessen:
        // an die getippte Höhe springen. Reagiert auf DOWN (sofortiges Springen
        // schon beim Berühren) – ein nachfolgendes UP/CANCEL wird ignoriert,
        // damit der Wert nicht doppelt gesendet wird.
        if (currentPage == 1 && config.p2BarIsSlider && !page2SliderTapBounds.isEmpty) {
            if (page2SliderTapBounds.contains(x, y)) {
                if (tapType == TapType.DOWN) {
                    val frac = ((page2SliderBounds.bottom - y) /
                        (page2SliderBounds.bottom - page2SliderBounds.top)).coerceIn(0f, 1f)
                    val value = Math.round(config.p2BarMin + frac * (config.p2BarMax - config.p2BarMin))
                    // Optimistisch lokal aktualisieren für sofortiges Feedback
                    config.p2BarValue = value.toString()
                    invalidate()
                    sendSliderValue(value)
                }
                return
            }
        }

        // ── Seite 2: Pillen (Doppeltipp wie Seite-1-Pille) ──────────────────
        if (currentPage == 1) {
            // Visuelles Feedback: beim Berühren in der gewählten Farbe aufleuchten
            if (tapType == TapType.DOWN) {
                if (!page2Pill1TapBounds.isEmpty && page2Pill1TapBounds.contains(x, y)) {
                    page2Pill1Pressed = true
                    page2Pill1PressedAt = System.currentTimeMillis()
                    invalidate()
                    return
                } else if (!page2Pill2TapBounds.isEmpty && page2Pill2TapBounds.contains(x, y)) {
                    page2Pill2Pressed = true
                    page2Pill2PressedAt = System.currentTimeMillis()
                    invalidate()
                    return
                }
            }
            if (tapType == TapType.UP) {
                page2Pill1Pressed = false
                page2Pill2Pressed = false
                val now = System.currentTimeMillis()
                if (!page2Pill1TapBounds.isEmpty && page2Pill1TapBounds.contains(x, y)) {
                    if (now - page2Pill1LastTapTime <= DOUBLE_TAP_MS) {
                        page2Pill1LastTapTime = 0L
                        triggerP2PillAction(1)
                    } else {
                        page2Pill1LastTapTime = now
                        page2Pill2LastTapTime = 0L
                    }
                } else if (!page2Pill2TapBounds.isEmpty && page2Pill2TapBounds.contains(x, y)) {
                    if (now - page2Pill2LastTapTime <= DOUBLE_TAP_MS) {
                        page2Pill2LastTapTime = 0L
                        triggerP2PillAction(2)
                    } else {
                        page2Pill2LastTapTime = now
                        page2Pill1LastTapTime = 0L
                    }
                } else {
                    page2Pill1LastTapTime = 0L
                    page2Pill2LastTapTime = 0L
                }
                invalidate()
            }
            return
        }

        // ── Seite 3: Klipper-Buttons + P3-Pille ──────────────────────────────
        if (currentPage == 2) {
            val cfg = WatchFaceConfigCache

            // ── Lüfter-Slider hat Priorität, solange er sichtbar ist ────────
            if (p3FanSliderVisible) {
                if (tapType == TapType.DOWN) {
                    if (p3FanSliderTapBounds.contains(x, y)) {
                        // Wert aus getippter X-Position ableiten, senden, sofort schließen
                        val frac = ((x - p3FanSliderBounds.left) /
                            (p3FanSliderBounds.right - p3FanSliderBounds.left)).coerceIn(0f, 1f)
                        val value = Math.round(frac * 100f)
                        WatchDataSyncManager.setKlipperFan(value)
                    }
                    // Jeder Tap (auch außerhalb = Abbrechen) schließt den Slider
                    p3FanSliderVisible = false
                    invalidate()
                }
                return
            }

            // ── Lüfter-Kachel: einfacher Tap öffnet den Slider ──────────────
            if (!p3FanTileBounds.isEmpty && p3FanTileBounds.contains(x, y)) {
                if (tapType == TapType.UP) {
                    p3FanSliderVisible = true
                    invalidate()
                }
                return
            }

            // LED-Button (einfacher Tap)
            if (!p3LedBtnBounds.isEmpty) {
                if (tapType == TapType.DOWN && p3LedBtnBounds.contains(x, y)) {
                    p3LedBtnPressed = true; p3LedBtnPressedAt = System.currentTimeMillis()
                    invalidate(); return
                }
                if (tapType == TapType.UP) {
                    val wasPressed = p3LedBtnPressed
                    p3LedBtnPressed = false
                    if (wasPressed && p3LedBtnBounds.contains(x, y)) {
                        val now = System.currentTimeMillis()
                        if (now - p3LedBtnLastTap <= DOUBLE_TAP_MS) {
                            p3LedBtnLastTap = 0L
                            WatchDataSyncManager.toggleKlipperLed()
                        } else { p3LedBtnLastTap = now }
                    } else { p3LedBtnLastTap = 0L }
                    invalidate()
                    if (p3LedBtnBounds.contains(x, y)) return
                }
            }
            // Chamber-Heater-Button (einfacher Tap)
            if (!p3HeatBtnBounds.isEmpty) {
                if (tapType == TapType.DOWN && p3HeatBtnBounds.contains(x, y)) {
                    p3HeatBtnPressed = true; p3HeatBtnPressedAt = System.currentTimeMillis()
                    invalidate(); return
                }
                if (tapType == TapType.UP) {
                    val wasPressed = p3HeatBtnPressed
                    p3HeatBtnPressed = false
                    if (wasPressed && p3HeatBtnBounds.contains(x, y)) {
                        val now = System.currentTimeMillis()
                        if (now - p3HeatBtnLastTap <= DOUBLE_TAP_MS) {
                            p3HeatBtnLastTap = 0L
                            WatchDataSyncManager.toggleKlipperChamberHeat()
                        } else { p3HeatBtnLastTap = now }
                    } else { p3HeatBtnLastTap = 0L }
                    invalidate()
                    if (p3HeatBtnBounds.contains(x, y)) return
                }
            }
            // P3-Pille (6 Uhr)
            if (cfg.p3PillEnabled && !p3PillTapBounds.isEmpty) {
                if (tapType == TapType.DOWN && p3PillTapBounds.contains(x, y)) {
                    p3PillPressed = true
                    p3PillPressedAt = System.currentTimeMillis()
                    invalidate()
                    return
                }
                if (tapType == TapType.UP) {
                    p3PillPressed = false
                    if (p3PillTapBounds.contains(x, y)) {
                        val now = System.currentTimeMillis()
                        if (now - p3PillLastTapTime <= DOUBLE_TAP_MS) {
                            p3PillLastTapTime = 0L
                            triggerP3PillAction()
                        } else {
                            p3PillLastTapTime = now
                        }
                    } else {
                        p3PillLastTapTime = 0L
                    }
                    invalidate()
                }
            }
            return
        }

        // ── Slot-4-Balken: Tipp → Page 3 wenn Klipper aktiv und druckt ──────
        if (tapType == TapType.UP && currentPage == 0 &&
            config.klipperEnabled && config.klipperIsActive &&
            !slot4BarTapBounds.isEmpty && slot4BarTapBounds.contains(x, y)) {
            currentPage = 2
            WatchDataSyncManager.setActivePage(2)
            invalidate()
            return
        }

        // ── Wetter-Anzeige: tippen öffnet die Wetter-App ─────────────────────
        if (tapType == TapType.UP && config.showWeather && weatherTapBounds.contains(x, y)) {
            openWeatherApp()
            return
        }

        // ── Puls: tippen öffnet die Health-/Puls-App ─────────────────────────
        if (tapType == TapType.UP && !bpmTapBounds.isEmpty && bpmTapBounds.contains(x, y)) {
            openHeartApp()
            return
        }

        // ── Kalorien: tippen öffnet die Fitness-App ──────────────────────────
        if (tapType == TapType.UP && !kcalTapBounds.isEmpty && kcalTapBounds.contains(x, y)) {
            openCaloriesApp()
            return
        }

        // ── Tages-Sekunden: tippen öffnet die Kalender-App ───────────────────
        if (tapType == TapType.UP && !daySecondsTapBounds.isEmpty && daySecondsTapBounds.contains(x, y)) {
            openCalendarApp()
            return
        }

        // ── Stunden/Minuten: Doppeltipp = Stoppuhr-Modus, Einzeltipp = Start/Stop
        if (tapType == TapType.UP && !timeTapBounds.isEmpty && timeTapBounds.contains(x, y)) {
            handleTimeZoneTap()
            return
        }

        // ── Aktions-Pille ────────────────────────────────────────────────────
        if (!config.actionPillEnabled) return

        if (tapType == TapType.DOWN && pillTapBounds.contains(x, y)) {
            // Visuelles Feedback: Pille leuchtet in Aktiv-Farbe auf
            pillPressed = true
            pillPressedAt = System.currentTimeMillis()
            invalidate()
            return
        }

        if (tapType != TapType.UP) return
        if (!pillTapBounds.contains(x, y)) {
            pillPressed = false
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastTapTime <= DOUBLE_TAP_MS) {
            lastTapTime = 0L
            triggerPillAction()
        } else {
            lastTapTime = now
        }
        pillPressed = false
    }

    /**
     * Öffnet die auf der Uhr installierte Wetter-App.
     * Probiert zuerst bekannte Wetter-Pakete, sonst die erste startbare App,
     * deren Paketname "weather" enthält.
     */
    private fun openWeatherApp() {
        val pm = context.packageManager

        fun launch(pkg: String): Boolean {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG_PILL, "Wetter-App-Start fehlgeschlagen ($pkg): ${e.message}")
                false
            }
        }

        val knownPackages = listOf(
            "com.mobvoi.companion.weather",
            "com.mobvoi.wear.weather",
            "com.google.android.apps.weather",
            "com.google.android.gms.weather"
        )
        for (pkg in knownPackages) {
            if (launch(pkg)) return
        }

        // Fallback: erste startbare App mit "weather" im Paketnamen
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidate = pm.queryIntentActivities(mainIntent, 0)
            .firstOrNull { it.activityInfo.packageName.contains("weather", ignoreCase = true) }
        if (candidate != null) {
            launch(candidate.activityInfo.packageName)
        } else {
            Log.w(TAG_PILL, "Keine Wetter-App auf der Uhr gefunden")
        }
    }

    /**
     * Versucht eine App zu starten: zuerst über bekannte Paketnamen, dann optional
     * über eine Kategorie-Intent (z.B. CATEGORY_APP_CALENDAR), zuletzt über die erste
     * startbare App, deren Paketname einen der Hinweise enthält.
     */
    private fun launchAppByHints(
        knownPackages: List<String>,
        nameHints: List<String>,
        categoryIntent: Intent? = null
    ) {
        val pm = context.packageManager

        fun launch(pkg: String): Boolean {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG_PILL, "App-Start fehlgeschlagen ($pkg): ${e.message}")
                false
            }
        }

        for (pkg in knownPackages) {
            if (launch(pkg)) return
        }

        if (categoryIntent != null) {
            categoryIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(categoryIntent)
                return
            } catch (e: Exception) {
                Log.w(TAG_PILL, "Kategorie-Intent fehlgeschlagen: ${e.message}")
            }
        }

        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidate = pm.queryIntentActivities(mainIntent, 0)
            .firstOrNull { ri -> nameHints.any { ri.activityInfo.packageName.contains(it, ignoreCase = true) } }
        if (candidate != null) {
            launch(candidate.activityInfo.packageName)
        } else {
            Log.w(TAG_PILL, "Keine passende App gefunden (Hinweise: $nameHints)")
        }
    }

    /** Öffnet die Puls-/Health-App auf der Uhr (Mobvoi TicHealth/TicCare, sonst Fitness). */
    private fun openHeartApp() = launchAppByHints(
        knownPackages = listOf(
            "com.mobvoi.wear.health", "com.mobvoi.ticwear.health", "com.mobvoi.health",
            "com.google.android.apps.fitness", "com.google.android.wearable.fitness"
        ),
        nameHints = listOf("heart", "puls", "tichealth", "ticcare", "health")
    )

    /** Öffnet die Kalorien-/Fitness-App auf der Uhr. */
    private fun openCaloriesApp() = launchAppByHints(
        knownPackages = listOf(
            "com.google.android.apps.fitness", "com.google.android.wearable.fitness",
            "com.mobvoi.wear.health", "com.mobvoi.ticwear.health"
        ),
        nameHints = listOf("fitness", "workout", "exercise", "tichealth", "ticcare", "health")
    )

    /** Öffnet die Kalender-App auf der Uhr. */
    private fun openCalendarApp() = launchAppByHints(
        knownPackages = listOf(
            "com.google.android.calendar", "com.google.android.wearable.calendar"
        ),
        nameHints = listOf("calendar", "kalender"),
        categoryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
    )

    // ── Stoppuhr-Logik ───────────────────────────────────────────────────────────

    /** Aktuell verstrichene Stoppuhr-Zeit in Millisekunden. */
    // ── NTP-Zeitkorrektur ────────────────────────────────────────────────────
    @Volatile private var ntpQueryRunning = false

    /**
     * Ermittelt den Zeit-Offset gegenüber der Systemzeit per NTP und legt ihn im
     * [WatchFaceConfigCache] ab. Läuft auf einem IO-Thread, schlägt still fehl
     * (z. B. ohne Netzwerk) und behält dann den letzten bekannten Offset bei.
     */
    private fun refreshNtpOffset() {
        if (!WatchFaceConfigCache.ntpEnabled) {
            WatchFaceConfigCache.ntpOffsetMs = 0L
            return
        }
        if (ntpQueryRunning) return
        ntpQueryRunning = true
        scope.launch(Dispatchers.IO) {
            try {
                val server = WatchFaceConfigCache.ntpServer.ifBlank { "pool.ntp.org" }
                val offset = queryNtpOffset(server)
                if (offset != null && WatchFaceConfigCache.ntpEnabled) {
                    // Mit dem alten Offset vergleichen: ist er identisch, wird nichts
                    // weiter getan – die Zeit läuft einfach mit dem bestehenden Offset
                    // weiter (kein Persistieren, kein Neuzeichnen nötig).
                    if (offset != WatchFaceConfigCache.ntpOffsetMs) {
                        WatchFaceConfigCache.ntpOffsetMs = offset
                        // Offset dauerhaft sichern, damit er einen Neustart übersteht.
                        ntpPrefs.edit().putLong(NTP_PREFS_KEY_OFFSET, offset).apply()
                        // Offset an die App zurücksenden (zur Anzeige in den Einstellungen)
                        sendNtpOffsetToPhone(offset, server)
                        invalidate()
                    }
                    Log.d(TAG_PILL, "NTP-Offset ($server): $offset ms")
                }
            } catch (e: Exception) {
                Log.w(TAG_PILL, "NTP-Abfrage fehlgeschlagen: ${e.message}")
            } finally {
                ntpQueryRunning = false
            }
        }
    }

    /**
     * Stellt den zuletzt persistierten NTP-Offset wieder her, sofern die Korrektur
     * aktiv ist und im flüchtigen Cache noch kein Offset steht (z. B. direkt nach
     * einem Watchface-Neustart). So gilt beim Aufwachen sofort die korrigierte Zeit.
     */
    private fun restoreNtpOffsetFromPrefs() {
        if (WatchFaceConfigCache.ntpEnabled && WatchFaceConfigCache.ntpOffsetMs == 0L) {
            val stored = ntpPrefs.getLong(NTP_PREFS_KEY_OFFSET, 0L)
            if (stored != 0L) {
                WatchFaceConfigCache.ntpOffsetMs = stored
                Log.d(TAG_PILL, "NTP-Offset aus Speicher wiederhergestellt: $stored ms")
            }
        }
    }

    /**
     * Minimaler SNTP-Client (RFC 4330). Sendet eine UDP-Anfrage an Port 123 und
     * berechnet den Offset über die halbe Round-Trip-Zeit:
     *   Offset = ((T2 - T1) + (T3 - T4)) / 2
     * mit T1/T4 = lokale Sende-/Empfangszeit, T2/T3 = Server-Empfangs-/Sendezeit.
     * Gibt den Offset in Millisekunden zurück oder null bei Fehler.
     */
    private fun queryNtpOffset(host: String): Long? {
        return try {
            val address = java.net.InetAddress.getByName(host)
            java.net.DatagramSocket().use { socket ->
                socket.soTimeout = NTP_TIMEOUT_MS
                val buf = ByteArray(48)
                buf[0] = 0x1B  // LI = 0, Version = 3, Mode = 3 (Client)
                val t1 = System.currentTimeMillis()
                writeNtpTimestamp(buf, 40, t1)  // Transmit Timestamp (Originate beim Server)
                socket.send(java.net.DatagramPacket(buf, buf.size, address, 123))
                val response = java.net.DatagramPacket(buf, buf.size)
                socket.receive(response)
                val t4 = System.currentTimeMillis()
                val t2 = readNtpTimestamp(buf, 32)  // Receive Timestamp
                val t3 = readNtpTimestamp(buf, 40)  // Transmit Timestamp
                ((t2 - t1) + (t3 - t4)) / 2
            }
        } catch (e: Exception) {
            Log.w(TAG_PILL, "NTP-Abfrage ($host) fehlgeschlagen: ${e.message}")
            null
        }
    }

    /** Liest einen 64-Bit-NTP-Zeitstempel (Sekunden seit 1900) als Millis seit 1970. */
    private fun readNtpTimestamp(buf: ByteArray, offset: Int): Long {
        var seconds = 0L
        var fraction = 0L
        for (i in 0 until 4) seconds  = (seconds  shl 8) or (buf[offset + i].toLong() and 0xff)
        for (i in 0 until 4) fraction = (fraction shl 8) or (buf[offset + 4 + i].toLong() and 0xff)
        return (seconds - NTP_EPOCH_OFFSET_SEC) * 1000L + (fraction * 1000L) / 0x100000000L
    }

    /** Schreibt Millis seit 1970 als 64-Bit-NTP-Zeitstempel (big-endian). */
    private fun writeNtpTimestamp(buf: ByteArray, offset: Int, millis: Long) {
        val seconds  = millis / 1000L + NTP_EPOCH_OFFSET_SEC
        val fraction = ((millis % 1000L) * 0x100000000L) / 1000L
        for (i in 0 until 4) buf[offset + i]     = ((seconds  shr (24 - i * 8)) and 0xff).toByte()
        for (i in 0 until 4) buf[offset + 4 + i] = ((fraction shr (24 - i * 8)) and 0xff).toByte()
    }

    private fun stopwatchElapsedMs(): Long = when (stopwatchMode) {
        StopwatchMode.RUNNING -> stopwatchAccumMs + (android.os.SystemClock.elapsedRealtime() - stopwatchStartRt)
        StopwatchMode.STOPPED -> stopwatchAccumMs
        else -> 0L
    }

    /** Doppeltipp auf Stunden/Minuten: Stoppuhr-Modus betreten (Reset auf 0) bzw. verlassen. */
    private fun onStopwatchDoubleTap() {
        if (stopwatchMode == StopwatchMode.OFF) {
            stopwatchAccumMs = 0L
            stopwatchStartRt = 0L
            stopwatchMode = StopwatchMode.READY
        } else {
            stopwatchMode = StopwatchMode.OFF
        }
        invalidate()
    }

    /** Einzeltipp auf Stunden/Minuten im Stoppuhr-Modus: starten / stoppen / fortsetzen. */
    private fun onStopwatchSingleTap() {
        when (stopwatchMode) {
            StopwatchMode.READY -> {
                stopwatchAccumMs = 0L
                stopwatchStartRt = android.os.SystemClock.elapsedRealtime()
                stopwatchMode = StopwatchMode.RUNNING
            }
            StopwatchMode.RUNNING -> {
                stopwatchAccumMs += android.os.SystemClock.elapsedRealtime() - stopwatchStartRt
                stopwatchMode = StopwatchMode.STOPPED
            }
            StopwatchMode.STOPPED -> {
                stopwatchStartRt = android.os.SystemClock.elapsedRealtime()
                stopwatchMode = StopwatchMode.RUNNING
            }
            StopwatchMode.OFF -> {}
        }
        invalidate()
    }

    /**
     * Verarbeitet einen Tipp im Stunden/Minuten-Bereich und unterscheidet Einzel- von
     * Doppeltipp. Ein Einzeltipp-Effekt wird um DOUBLE_TAP_MS verzögert, damit ein
     * folgender Tipp ihn noch zum Doppeltipp zusammenfassen kann.
     */
    private fun handleTimeZoneTap() {
        val now = System.currentTimeMillis()
        if (now - lastTimeTapTime <= DOUBLE_TAP_MS) {
            lastTimeTapTime = 0L
            pendingTimeTapJob?.cancel()
            pendingTimeTapJob = null
            onStopwatchDoubleTap()
        } else {
            lastTimeTapTime = now
            pendingTimeTapJob?.cancel()
            pendingTimeTapJob = scope.launch {
                delay(DOUBLE_TAP_MS)
                lastTimeTapTime = 0L
                if (stopwatchMode != StopwatchMode.OFF) {
                    // Stoppuhr aktiv → Einzeltipp steuert Stoppuhr (Start/Stop)
                    onStopwatchSingleTap()
                } else {
                    // Normalmodus → Einzeltipp wechselt direkt zu Page 3
                    currentPage = 2
                    WatchDataSyncManager.setActivePage(2)
                    invalidate()
                }
            }
        }
    }

    /** Hauptanzeige der Stoppuhr: "MM:SS" (Stunden-Slot = Minuten, Minuten-Slot = Sekunden). */
    private fun formatStopwatchMain(elapsedMs: Long): String {
        val totalSec = elapsedMs / 1000
        val minutes  = (totalSec / 60) % 100
        val seconds  = totalSec % 60
        return "%02d:%02d".format(minutes, seconds)
    }

    /** Sekunden-Slot der Stoppuhr: Hundertstelsekunden (Millisekunden-Darstellung). */
    private fun formatStopwatchCenti(elapsedMs: Long): String =
        "%02d".format((elapsedMs % 1000) / 10)

    /** Zeichnet den Sekundenring im Stoppuhr-Modus (Cyan, 360° = 1 Sekunde). */
    private fun drawStopwatchRing(canvas: Canvas, bounds: Rect, elapsedMs: Long) {
        val config = WatchFaceConfigCache
        val ringWidthPx = config.secondsRingWidth * density
        val inset = ringWidthPx / 2f
        val oval = RectF(
            bounds.left  + inset,
            bounds.top   + inset,
            bounds.right - inset,
            bounds.bottom - inset
        )
        stopwatchRingBgPaint.strokeWidth = ringWidthPx
        canvas.drawArc(oval, -90f, 360f, false, stopwatchRingBgPaint)

        // 360° pro Sekunde → Bruchteil der laufenden Sekunde
        val sweepAngle = (elapsedMs % 1000) / 1000f * 360f
        if (sweepAngle > 0f) {
            stopwatchRingFgPaint.strokeWidth = ringWidthPx
            canvas.drawArc(oval, -90f, sweepAngle, false, stopwatchRingFgPaint)
        }
    }

    // ── Seite 2 ────────────────────────────────────────────────────────────────

    /**
     * Zeichnet die gesamte zweite Watchface-Seite.
     * Aufruf durch render() wenn currentPage == 1 und nicht Ambient.
     * Enthält:
     *   - Touch-Overlay (transparent → stark transparentes Weiß beim Berühren)
     *   - 4 ioBroker-Slots (2×2 Gitter, obere Hälfte)
     *   - 2 halbe Aktions-Pillen bei 7 Uhr und 5 Uhr
     */
    private fun drawPage2(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        // Schlafdauer (oben, über den Slots)
        drawPage2Sleep(canvas, cx, cy, radius)

        // 4 ioBroker-Slots (Mitte, 2 × 2 Gitter)
        drawPage2IoBrokerSlots(canvas, cx, cy, radius)

        // Vertikaler Balken (rechts, wenn Label gesetzt)
        if (WatchFaceConfigCache.p2BarLabel.isNotBlank()) {
            drawPage2VerticalBar(canvas, cx, cy, radius)
        } else {
            page2SliderBounds.setEmpty()
            page2SliderTapBounds.setEmpty()
        }

        // Farb-Streifen (links, wenn ein Farb-Datenpunkt konfiguriert ist)
        if (WatchFaceConfigCache.conP2ColorId.isNotBlank()) {
            drawPage2ColorStrip(canvas, cx, cy, radius)
        } else {
            page2ColorStripBounds.setEmpty()
        }

        // 2 halbe Pillen (7 Uhr und 5 Uhr)
        drawPage2Pills(canvas, cx, cy, radius)

        // RGB-Farbwahlrad-Overlay (über allem) – zuletzt gezeichnet, daher obenauf
        if (p2ColorWheelVisible) {
            drawColorWheelOverlay(canvas, cx, cy, radius)
        } else {
            p2ColorSaveBounds.setEmpty()
            p2ColorTempWarmBounds.setEmpty()
            p2ColorTempNeutralBounds.setEmpty()
            p2ColorTempColdBounds.setEmpty()
        }
    }

    /**
     * Zeichnet einen vertikalen Farb-Streifen links auf Seite 2, der die aktuelle
     * Farbe des konfigurierten ioBroker-Datenpunkts anzeigt. Tippen öffnet das
     * RGB-Farbwahlrad-Overlay.
     */
    private fun drawPage2ColorStrip(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config  = WatchFaceConfigCache
        val stripW  = radius * 0.16f
        val stripH  = radius * 0.62f
        val stripCx = cx - radius * 0.76f
        val top     = cy - stripH / 2f
        val bot     = cy + stripH / 2f
        val corner  = stripW * 0.45f
        val rect    = RectF(stripCx - stripW / 2f, top, stripCx + stripW / 2f, bot)

        val fillPaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.FILL
            color = parseColorValue(config.p2ColorValue)
        }
        canvas.drawRoundRect(rect, corner, corner, fillPaint)
        val strokePaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = radius * 0.012f; color = Color.parseColor("#66FFFFFF")
        }
        canvas.drawRoundRect(rect, corner, corner, strokePaint)

        // Großzügige Tap-Zone (weg vom Bildschirmrand, wo System-Wischgesten liegen)
        page2ColorStripBounds.set(
            rect.left - radius * 0.04f, top - radius * 0.06f,
            rect.right + radius * 0.22f, bot + radius * 0.06f
        )
    }

    /**
     * Zeichnet das RGB-Farbwahlrad-Overlay über dem gesamten Watchface.
     * Tippen auf das Rad wählt Farbton (Winkel) + Sättigung (Radius); der mittige
     * Save-Button zeigt die aktuelle Auswahl und schreibt sie beim Tippen in den
     * Datenpunkt. Ein Tap außerhalb von Rad und Button schließt das Overlay.
     */
    private fun drawColorWheelOverlay(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        // Abdunkelnder Hintergrund (gesamtes Zifferblatt)
        val dimPaint = Paint().apply { isAntiAlias = true; color = Color.argb(210, 0, 0, 0) }
        canvas.drawRect(0f, 0f, cx * 2f, cy * 2f, dimPaint)

        val wheelR = radius * 0.82f
        p2ColorWheelCx = cx
        p2ColorWheelCy = cy
        p2ColorWheelRadius = wheelR

        // Rad-Shader (Farbton als Sweep, Sättigung als radialer Weiß-Verlauf) cachen
        if (p2ColorWheelShader == null || p2ColorWheelShaderRadius != wheelR) {
            val hueColors = IntArray(13) { i ->
                Color.HSVToColor(floatArrayOf((i * 30f) % 360f, 1f, 1f))
            }
            val hueShader = SweepGradient(cx, cy, hueColors, null)
            val satShader = RadialGradient(
                cx, cy, wheelR,
                Color.WHITE, Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP
            )
            p2ColorWheelShader = ComposeShader(hueShader, satShader, PorterDuff.Mode.SRC_OVER)
            p2ColorWheelShaderRadius = wheelR
        }
        val wheelPaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.FILL; shader = p2ColorWheelShader
        }
        canvas.drawCircle(cx, cy, wheelR, wheelPaint)

        // Save-Button (mittig) – zeigt die aktuell gewählte Farbe
        val btnR = wheelR * 0.32f
        val btnFill = Paint().apply {
            isAntiAlias = true; style = Paint.Style.FILL; color = p2ColorWheelSelected
        }
        canvas.drawCircle(cx, cy, btnR, btnFill)
        val btnStroke = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = radius * 0.02f; color = Color.WHITE
        }
        canvas.drawCircle(cx, cy, btnR, btnStroke)

        // Kontrastreiche Beschriftung je nach Helligkeit der gewählten Farbe
        val lum = (0.299f * Color.red(p2ColorWheelSelected) +
                   0.587f * Color.green(p2ColorWheelSelected) +
                   0.114f * Color.blue(p2ColorWheelSelected)) / 255f
        val txtColor = if (lum > 0.6f) Color.BLACK else Color.WHITE
        val savePaint = Paint().apply {
            isAntiAlias = true; color = txtColor
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = btnR * 0.42f; textAlign = Paint.Align.CENTER
        }
        val fm = savePaint.fontMetrics
        canvas.drawText("SAVE", cx, cy - btnR * 0.18f - (fm.ascent + fm.descent) / 2f, savePaint)
        val hexPaint = Paint().apply {
            isAntiAlias = true; color = txtColor
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = btnR * 0.30f; textAlign = Paint.Align.CENTER
        }
        canvas.drawText("#${colorToHex(p2ColorWheelSelected)}", cx, cy + btnR * 0.45f, hexPaint)

        p2ColorSaveBounds.set(cx - btnR, cy - btnR, cx + btnR, cy + btnR)

        // Weißton-Buttons (Kelvin) im Bogen um den Save-Button – nur wenn ein Datenpunkt konfiguriert ist
        if (WatchFaceConfigCache.conP2ColorTempId.isNotBlank()) {
            val tBtnR  = wheelR * 0.17f
            // Bogen knapp um den Save-Button herum (0 rad = senkrecht nach oben)
            val arcR   = btnR + tBtnR + wheelR * 0.05f
            val spread = Math.toRadians(58.0)
            fun arcX(theta: Double) = cx + (arcR * Math.sin(theta)).toFloat()
            fun arcY(theta: Double) = cy - (arcR * Math.cos(theta)).toFloat()
            // links warmweiß, Mitte (oben) neutralweiß, rechts kaltweiß
            drawColorTempButton(canvas, arcX(-spread), arcY(-spread), tBtnR,
                Color.rgb(255, 200, 140), WatchFaceConfigCache.conP2ColorTempWarm, p2ColorTempWarmBounds)
            drawColorTempButton(canvas, arcX(0.0), arcY(0.0), tBtnR,
                Color.WHITE, WatchFaceConfigCache.conP2ColorTempNeutral, p2ColorTempNeutralBounds)
            drawColorTempButton(canvas, arcX(spread), arcY(spread), tBtnR,
                Color.rgb(200, 225, 255), WatchFaceConfigCache.conP2ColorTempCold, p2ColorTempColdBounds)
        } else {
            p2ColorTempWarmBounds.setEmpty()
            p2ColorTempNeutralBounds.setEmpty()
            p2ColorTempColdBounds.setEmpty()
        }
    }

    /**
     * Zeichnet einen runden Weißton-Button (warm/neutral/kalt) mit dem zu
     * schreibenden Kelvin-Wert als Beschriftung und füllt seine Tap-Bounds.
     */
    private fun drawColorTempButton(
        canvas: Canvas, bx: Float, by: Float, r: Float,
        fill: Int, kelvin: String, bounds: RectF
    ) {
        val fillPaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.FILL; color = fill
        }
        canvas.drawCircle(bx, by, r, fillPaint)
        val strokePaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = r * 0.10f; color = Color.parseColor("#99000000")
        }
        canvas.drawCircle(bx, by, r, strokePaint)
        val txtPaint = Paint().apply {
            isAntiAlias = true; color = Color.BLACK
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = r * 0.50f; textAlign = Paint.Align.CENTER
        }
        val fm = txtPaint.fontMetrics
        canvas.drawText(kelvin, bx, by - (fm.ascent + fm.descent) / 2f, txtPaint)
        bounds.set(bx - r, by - r, bx + r, by + r)
    }

    /**
     * Zeichnet das Heizungsplaner-Overlay (Langdruck auf die 9-Uhr-Zone, von
     * jeder Seite aus aufrufbar) – spiegelt die Home-Assistant-SmartHeating-
     * Planer-Kachel: oben groß die Soll-Temperatur mit +/- Buttons links/rechts,
     * darunter die Ist-Temperatur, darunter die Modus-Buttons Aus/Auto/Manuell.
     * Ein Tap außerhalb aller Buttons schließt das Overlay (siehe onTapEvent).
     */
    private fun drawHeatingOverlay(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache

        val dimPaint = Paint().apply { isAntiAlias = true; color = Color.argb(225, 0, 0, 0) }
        canvas.drawRect(0f, 0f, cx * 2f, cy * 2f, dimPaint)

        // Titel (optional, oberes Drittel)
        if (config.heatingLabel.isNotBlank()) {
            val titlePaint = Paint().apply {
                isAntiAlias = true; color = Color.parseColor("#AAAAAA")
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                textSize = radius * 0.11f; textAlign = Paint.Align.CENTER
            }
            canvas.drawText(config.heatingLabel.uppercase(), cx, cy - radius * 0.62f, titlePaint)
        }

        // ── Soll-Temperatur groß, mittig, mit +/- Buttons links/rechts ───────
        val targetY = cy - radius * 0.22f
        val btnR = radius * 0.22f
        val minusCx = cx - radius * 0.52f
        val plusCx  = cx + radius * 0.52f

        fun drawRoundButton(bx: Float, by: Float, label: String) {
            val fillPaint = Paint().apply {
                isAntiAlias = true; style = Paint.Style.FILL; color = Color.parseColor("#2A2A2A")
            }
            canvas.drawCircle(bx, by, btnR, fillPaint)
            val strokePaint = Paint().apply {
                isAntiAlias = true; style = Paint.Style.STROKE
                strokeWidth = radius * 0.015f; color = Color.parseColor("#EAFF00")
            }
            canvas.drawCircle(bx, by, btnR, strokePaint)
            val txtPaint = Paint().apply {
                isAntiAlias = true; color = Color.parseColor("#EAFF00")
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = btnR * 0.9f; textAlign = Paint.Align.CENTER
            }
            val fm = txtPaint.fontMetrics
            canvas.drawText(label, bx, by - (fm.ascent + fm.descent) / 2f, txtPaint)
        }
        drawRoundButton(minusCx, targetY, "–")
        drawRoundButton(plusCx, targetY, "+")
        heatingMinusBounds.set(minusCx - btnR, targetY - btnR, minusCx + btnR, targetY + btnR)
        heatingPlusBounds.set(plusCx - btnR, targetY - btnR, plusCx + btnR, targetY + btnR)

        val targetText = if (config.heatingTargetValue.isNaN()) "--°"
            else "${formatHeatingTemp(config.heatingTargetValue)}°"
        val targetPaint = Paint().apply {
            isAntiAlias = true; color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = radius * 0.46f; textAlign = Paint.Align.CENTER
        }
        val targetFm = targetPaint.fontMetrics
        canvas.drawText(targetText, cx, targetY - (targetFm.ascent + targetFm.descent) / 2f, targetPaint)

        // ── Ist-Temperatur ────────────────────────────────────────────────────
        val currentText = if (config.heatingCurrentValue.isNaN()) "Ist: --°"
            else "Ist: ${formatHeatingTemp(config.heatingCurrentValue)}°"
        val currentPaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#CCCCCC")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = radius * 0.15f; textAlign = Paint.Align.CENTER
        }
        val currentY = targetY + radius * 0.34f
        canvas.drawText(currentText, cx, currentY, currentPaint)

        // ── Modus-Buttons: Aus / Auto / Manuell ─────────────────────────────
        val modeY = currentY + radius * 0.34f
        val modeW = radius * 0.46f
        val modeH = radius * 0.24f
        val modeGap = radius * 0.06f
        val totalW = modeW * 3f + modeGap * 2f
        val startX = cx - totalW / 2f

        fun drawModeButton(index: Int, label: String, mode: String, bounds: RectF) {
            val left = startX + index * (modeW + modeGap)
            val rect = RectF(left, modeY - modeH / 2f, left + modeW, modeY + modeH / 2f)
            val active = config.heatingMode == mode
            val fillPaint = Paint().apply {
                isAntiAlias = true; style = Paint.Style.FILL
                color = if (active) Color.parseColor("#EAFF00") else Color.parseColor("#2A2A2A")
            }
            canvas.drawRoundRect(rect, modeH * 0.3f, modeH * 0.3f, fillPaint)
            val txtPaint = Paint().apply {
                isAntiAlias = true
                color = if (active) Color.parseColor("#1A1A00") else Color.parseColor("#DDDDDD")
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = modeH * 0.42f; textAlign = Paint.Align.CENTER
            }
            val fm = txtPaint.fontMetrics
            canvas.drawText(label, rect.centerX(), rect.centerY() - (fm.ascent + fm.descent) / 2f, txtPaint)
            bounds.set(rect)
        }
        drawModeButton(0, "Aus", "off", heatingModeOffBounds)
        drawModeButton(1, "Auto", "auto", heatingModeAutoBounds)
        drawModeButton(2, "Manuell", "heat", heatingModeManualBounds)
    }

    /** Formatiert eine Heizungs-Temperatur ohne überflüssige Nachkommastelle (z.B. "21" statt "21.0", aber "21.5"). */
    private fun formatHeatingTemp(value: Float): String =
        if (value % 1f == 0f) value.toInt().toString() else String.format(Locale.US, "%.1f", value)

    /**
     * Zeichnet 4 ioBroker-Slots auf Seite 2 in einem 2×2 Gitter.
     * Obere Hälfte des Zifferblatts, über den Pillen.
     */
    private fun drawPage2IoBrokerSlots(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache
        val baseLabelSize = radius * 0.072f
        val baseValueSize = radius * 0.100f
        val colOffset = radius * 0.30f
        // Alle 4 Slots etwas nach links und oben verschieben
        val xShift = radius * 0.06f
        val yShift = radius * 0.06f

        // Zeile 1: oberer Bereich; Zeile 2: knapp unterhalb der Mitte
        val row1Y = cy - radius * 0.20f - yShift
        val row2Y = cy + radius * 0.22f - yShift

        data class P2Slot(val label: String, val value: String, val slotCx: Float, val baseY: Float, val textScale: Float)
        val slots = listOf(
            P2Slot(config.p2Slot1Label, config.p2Slot1Value, cx - colOffset - xShift, row1Y, config.p2Slot1TextScale / 100f),
            P2Slot(config.p2Slot2Label, config.p2Slot2Value, cx + colOffset - xShift, row1Y, config.p2Slot2TextScale / 100f),
            P2Slot(config.p2Slot3Label, config.p2Slot3Value, cx - colOffset - xShift, row2Y, config.p2Slot3TextScale / 100f),
            P2Slot(config.p2Slot4Label, config.p2Slot4Value, cx + colOffset - xShift, row2Y, config.p2Slot4TextScale / 100f)
        )

        for (slot in slots) {
            val labelSize = baseLabelSize * slot.textScale
            val valueSize = baseValueSize * slot.textScale

            // Label (grau, klein)
            val labelText = if (slot.label.isBlank()) "---" else slot.label.take(6).uppercase()
            page2SlotLabelPaint.textSize = labelSize
            canvas.drawText(labelText, slot.slotCx, slot.baseY, page2SlotLabelPaint)

            // Wert (Neon-Gelb, größer)
            page2SlotValuePaint.textSize = valueSize
            canvas.drawText(slot.value, slot.slotCx, slot.baseY + valueSize * 1.15f, page2SlotValuePaint)
        }
    }

    /**
     * Zeichnet zwei halbe Aktions-Pillen auf Seite 2:
     *   - Pille bei 7 Uhr (unten links, ca. 210° von 12 Uhr)
     *   - Pille bei 5 Uhr (unten rechts, ca. 150° von 12 Uhr)
     * Halbbreite = 50 % der Seite-1-Pille; gleiche Höhe.
     * Farbe aus p2PillColorTrue/False (unabhängig von Seite-1-Pille konfigurierbar).
     */
    private fun drawPage2Pills(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config  = WatchFaceConfigCache
        val halfW   = radius * 0.200f
        val halfH   = radius * 0.095f
        val tapPad  = halfH * 1.5f

        val dist   = radius * 0.69f
        val pill7X = cx - dist * 0.50f
        val pill7Y = cy + dist * 0.866f
        val pill5X = cx + dist * 0.50f
        val pill5Y = cy + dist * 0.866f

        val pillTextSize = halfH * 1.1f
        val now = System.currentTimeMillis()

        // Pille 1 (7 Uhr) – unabhängige Konfiguration
        if (config.p2PillEnabled) {
            val c1True  = if (config.p2PillColorTrue.isNotBlank())  config.p2PillColorTrue  else "cyan"
            val c1False = if (config.p2PillColorFalse.isNotBlank()) config.p2PillColorFalse else "red"
            // Beim Antippen kurz in der gewählten Farbe (True-Farbe) aufleuchten
            val pressed1 = page2Pill1Pressed && (now - page2Pill1PressedAt < PILL_PRESS_DURATION_MS)
            val sc1 = colorFromPillId(if (pressed1 || config.p2Pill1State) c1True else c1False)
            page2PillFillPaint.color   = Color.argb(if (pressed1) 255 else 180, Color.red(sc1), Color.green(sc1), Color.blue(sc1))
            page2PillStrokePaint.color = sc1
            page2Pill1Bounds.set(pill7X - halfW, pill7Y - halfH, pill7X + halfW, pill7Y + halfH)
            page2Pill1TapBounds.set(pill7X - halfW - tapPad, pill7Y - halfH - tapPad, pill7X + halfW + tapPad, pill7Y + halfH + tapPad)
            canvas.drawRoundRect(page2Pill1Bounds, halfH, halfH, page2PillFillPaint)
            canvas.drawRoundRect(page2Pill1Bounds, halfH, halfH, page2PillStrokePaint)
            pillTextPaint.color    = Color.WHITE
            pillTextPaint.textSize = pillTextSize
            val fm1 = pillTextPaint.fontMetrics
            canvas.drawText(if (config.p2Pill1State) "AN" else "AUS", pill7X, pill7Y - (fm1.ascent + fm1.descent) / 2f, pillTextPaint)
        } else {
            page2Pill1TapBounds.setEmpty()
        }

        // Pille 2 (5 Uhr) – unabhängige Konfiguration
        if (config.p2Pill2Enabled) {
            val c2True  = if (config.p2Pill2ColorTrue.isNotBlank())  config.p2Pill2ColorTrue  else "cyan"
            val c2False = if (config.p2Pill2ColorFalse.isNotBlank()) config.p2Pill2ColorFalse else "red"
            // Beim Antippen kurz in der gewählten Farbe (True-Farbe) aufleuchten
            val pressed2 = page2Pill2Pressed && (now - page2Pill2PressedAt < PILL_PRESS_DURATION_MS)
            val sc2 = colorFromPillId(if (pressed2 || config.p2Pill2State) c2True else c2False)
            page2PillFillPaint.color   = Color.argb(if (pressed2) 255 else 180, Color.red(sc2), Color.green(sc2), Color.blue(sc2))
            page2PillStrokePaint.color = sc2
            page2Pill2Bounds.set(pill5X - halfW, pill5Y - halfH, pill5X + halfW, pill5Y + halfH)
            page2Pill2TapBounds.set(pill5X - halfW - tapPad, pill5Y - halfH - tapPad, pill5X + halfW + tapPad, pill5Y + halfH + tapPad)
            canvas.drawRoundRect(page2Pill2Bounds, halfH, halfH, page2PillFillPaint)
            canvas.drawRoundRect(page2Pill2Bounds, halfH, halfH, page2PillStrokePaint)
            pillTextPaint.color    = Color.WHITE
            pillTextPaint.textSize = pillTextSize
            val fm2 = pillTextPaint.fontMetrics
            canvas.drawText(if (config.p2Pill2State) "AN" else "AUS", pill5X, pill5Y - (fm2.ascent + fm2.descent) / 2f, pillTextPaint)
        } else {
            page2Pill2TapBounds.setEmpty()
        }
    }

    /**
     * Zeichnet die Schlafdauer auf Seite 2 (oben, über den Slots).
     */
    private fun drawPage2Sleep(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config    = WatchFaceConfigCache
        val scale     = config.sleepTextScale / 100f
        val valueSize = radius * 0.115f * scale
        val iconSize  = radius * 0.085f * scale
        val gap       = iconSize * 0.40f
        val rowY      = cy - radius * 0.62f

        // Schlaf kommt vom Handy (z. B. Healthy mit Oura Ring): die eigene Health-Connect-Abfrage der
        // Uhr bleibt dort ohnehin immer leer (siehe WearHealthConnectManager), config.phoneSleepMinutes
        // hat Vorrang. Sonst wie bisher: lokaler Health Connect (Watch) vor Phone-Wert.
        val sleepMin  = if (config.sleepFromPhone) config.phoneSleepMinutes
            else if (HealthDataCache.sleepMinutes > 0) HealthDataCache.sleepMinutes
            else config.phoneSleepMinutes
        val sleepText = if (sleepMin > 0) "${sleepMin / 60}h ${sleepMin % 60}m" else "--"

        healthValuePaint.color     = colorFromId(config.sleepColor)
        healthValuePaint.textSize  = valueSize
        healthValuePaint.textAlign = Paint.Align.LEFT

        val textW     = healthValuePaint.measureText(sleepText)
        val totalW    = iconSize + gap + textW
        val startX    = cx - totalW / 2f

        drawHealthIcon(canvas, startX + iconSize / 2f, rowY - valueSize * 0.25f, iconSize, "sleep")
        canvas.drawText(sleepText, startX + iconSize + gap, rowY, healthValuePaint)
        healthValuePaint.textAlign = Paint.Align.CENTER
    }

    /**
     * Zeichnet einen vertikalen Balken-Graph auf Seite 2 (rechts, mittig).
     * Beschriftung links: Label (oben) und Min/Max (oben/unten), Wert (Mitte).
     * Identisches Warnstufen-System wie Slot 4 auf Seite 1.
     */
    private fun drawPage2VerticalBar(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache
        val scale    = config.p2BarTextScale / 100f
        val barW     = radius * 0.18f
        val barH     = radius * 0.68f
        val barCx    = cx + radius * 0.74f
        val barTop   = cy - barH / 2f
        val barBot   = cy + barH / 2f
        val barCorner = barW * 0.18f

        // Im Slider-Modus die Balken-Geometrie für Wert-Mapping merken
        // sowie eine großzügige Tap-Zone, die auch die Werte-Zahlen links vom
        // Balken einschließt – so tippt man bequem mittiger (weg vom Bildschirm-
        // rand, wo die System-Wischgesten liegen) auf die gewünschte Höhe.
        if (config.p2BarIsSlider) {
            page2SliderBounds.set(barCx - barW / 2f, barTop, barCx + barW / 2f, barBot)
            page2SliderTapBounds.set(
                barCx - barW / 2f - radius * 0.35f,
                barTop - radius * 0.04f,
                barCx + barW / 2f + radius * 0.10f,
                barBot + radius * 0.04f
            )
        } else {
            page2SliderBounds.setEmpty()
            page2SliderTapBounds.setEmpty()
        }

        val minVal = config.p2BarMin
        val maxVal = config.p2BarMax
        val curVal = config.p2BarValue.replace(',', '.').toFloatOrNull() ?: minVal
        val fraction = if (maxVal > minVal) ((curVal - minVal) / (maxVal - minVal)).coerceIn(0f, 1f) else 0f

        // Warnstufen
        var barColor = colorFromPillId(config.p2BarColor)
        if (!config.p2BarWarn1Value.isNaN() && curVal <= config.p2BarWarn1Value) {
            barColor = colorFromPillId(config.p2BarWarn1Color)
        }
        if (!config.p2BarWarn2Value.isNaN() && curVal <= config.p2BarWarn2Value) {
            barColor = colorFromPillId(config.p2BarWarn2Color)
        }

        // Hintergrund
        canvas.drawRoundRect(RectF(barCx - barW / 2f, barTop, barCx + barW / 2f, barBot),
            barCorner, barCorner, progressBgPaint)

        // Füllung (von unten nach oben) bzw. Slider-Knopf
        val fillPaint = Paint().apply {
            color = barColor; isAntiAlias = true; style = Paint.Style.FILL
        }
        if (config.p2BarIsSlider) {
            // Slider: gefüllte Strecke (unten → Thumb) + Knopf im gleichen Design
            val thumbY = (barBot - barH * fraction).coerceIn(barTop, barBot)
            if (thumbY < barBot - barCorner) {
                canvas.drawRoundRect(
                    RectF(barCx - barW / 2f, thumbY, barCx + barW / 2f, barBot),
                    barCorner, barCorner, fillPaint
                )
            }
            val thumbR = barW * 0.62f
            canvas.drawCircle(barCx, thumbY, thumbR, fillPaint)
            canvas.drawCircle(barCx, thumbY, thumbR * 0.5f, progressBgPaint)
        } else if (fraction > 0f) {
            val fillTop = barBot - barH * fraction
            val minFill = barBot - barCorner * 2
            canvas.drawRoundRect(
                RectF(barCx - barW / 2f, fillTop.coerceAtMost(minFill), barCx + barW / 2f, barBot),
                barCorner, barCorner, fillPaint
            )
        }

        if (config.p2BarShowLabel) {
            val labelSize = radius * 0.068f * scale
            val valueSize = radius * 0.090f * scale

            // Label (oben links vom Balken)
            page2SlotLabelPaint.textSize = labelSize
            page2SlotLabelPaint.textAlign = Paint.Align.RIGHT
            val labelText = config.p2BarLabel.take(6).uppercase()
            canvas.drawText(labelText, barCx - barW / 2f - radius * 0.04f, barTop + labelSize, page2SlotLabelPaint)

            // Max-Wert (oben links)
            page2SlotValuePaint.textSize = labelSize * 0.85f
            page2SlotValuePaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(maxVal.toInt().toString(), barCx - barW / 2f - radius * 0.04f,
                barTop + labelSize * 2.2f, page2SlotValuePaint)

            // Min-Wert (unten links)
            canvas.drawText(minVal.toInt().toString(), barCx - barW / 2f - radius * 0.04f,
                barBot, page2SlotValuePaint)

            // Aktueller Wert (Mitte links)
            page2SlotValuePaint.textSize = valueSize
            canvas.drawText(config.p2BarValue, barCx - barW / 2f - radius * 0.04f,
                cy + valueSize * 0.4f, page2SlotValuePaint)

            page2SlotLabelPaint.textAlign = Paint.Align.CENTER
            page2SlotValuePaint.textAlign = Paint.Align.CENTER
        }
    }

    // ── Seite 3 ────────────────────────────────────────────────────────────────

    /**
     * Zeichnet die dritte Watchface-Seite (Klipper 3D-Drucker).
     * Layout:
     *   - Seiten-Indikator (3 Punkte oben)
     *   - Fortschrittsring bei 12 Uhr mit %-Wert
     *   - Nozzle / Bed / Chamber Temperaturen
     *   - Tempo- + Lüfter-Kachel (links) + LED-Button + Heater-Button (rechts)
     *   - P3-Pille bei 6 Uhr
     */
    private fun drawPage3(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val config = WatchFaceConfigCache

        // ── Seiten-Indikator ──────────────────────────────────────────────────
        val indicatorPaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#555555"); style = Paint.Style.FILL
        }
        val activePaint = Paint().apply {
            isAntiAlias = true; color = accentColor; style = Paint.Style.FILL
        }
        val dotR      = radius * 0.025f
        val dotY      = cy - radius * 0.87f
        val dotSpacing = radius * 0.07f
        canvas.drawCircle(cx - dotSpacing, dotY, dotR, indicatorPaint)
        canvas.drawCircle(cx,              dotY, dotR, indicatorPaint)
        canvas.drawCircle(cx + dotSpacing, dotY, dotR * 1.4f, activePaint)

        // ── Fortschrittsring (12 Uhr) ─────────────────────────────────────────
        val ringCy     = cy - radius * 0.52f
        val ringRadius = radius * 0.22f
        val progress   = config.klipperPrintProgress.coerceIn(0f, 1f)
        val ringBgPaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = radius * 0.045f; color = Color.parseColor("#2A2A2A")
        }
        val ringFgPaint = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = radius * 0.045f; color = accentColor
            strokeCap = Paint.Cap.ROUND
        }
        val ringRect = RectF(cx - ringRadius, ringCy - ringRadius, cx + ringRadius, ringCy + ringRadius)
        canvas.drawArc(ringRect, -90f, 360f, false, ringBgPaint)
        if (progress > 0f) canvas.drawArc(ringRect, -90f, 360f * progress, false, ringFgPaint)
        // Prozent-Text in der Ringmitte
        val pctPaint = Paint().apply {
            isAntiAlias = true; color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = ringRadius * 0.70f; textAlign = Paint.Align.CENTER
        }
        val pctStr = "${(progress * 100).toInt()}%"
        val pctTextY = ringCy - (pctPaint.descent() + pctPaint.ascent()) / 2f
        canvas.drawText(pctStr, cx, pctTextY, pctPaint)

        // ── Temperatur-Anzeigen ────────────────────────────────────────────────
        val fontScale = WatchFaceConfigCache.p3FontScale / 100f
        val tempLabelPaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#888888")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = radius * 0.068f * fontScale; textAlign = Paint.Align.CENTER
        }
        val tempValuePaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#E8E8E8")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = radius * 0.090f * fontScale; textAlign = Paint.Align.CENTER
        }
        val tempRowY1 = cy - radius * 0.22f
        val tempRowY2 = cy - radius * 0.22f + radius * 0.16f
        val tempRowY3 = cy - radius * 0.22f + radius * 0.32f

        fun drawTemp(label: String, current: Float, target: Float, tx: Float, ty: Float) {
            canvas.drawText(label, tx, ty, tempLabelPaint)
            val valStr = if (target > 0f) "${current.toInt()}°/${target.toInt()}°" else "${current.toInt()}°"
            canvas.drawText(valStr, tx, ty + radius * 0.11f, tempValuePaint)
        }

        // Nozzle (links), Bed (rechts), Chamber (Mitte darunter)
        val colL = cx - radius * 0.30f
        val colR = cx + radius * 0.30f
        drawTemp("Nozzle", config.klipperNozzleTemp, config.klipperNozzleTarget, colL, tempRowY1)
        drawTemp("Bed",    config.klipperBedTemp,    config.klipperBedTarget,    colR, tempRowY1)
        // Chamber centered in second row
        drawTemp("Chamber", config.klipperChamberTemp, 0f, cx, tempRowY2)

        // ── Kachel-Geometrie (links: Tempo/Lüfter, rechts: LED/Heater) ────────
        // Kacheln füllen den Raum bis kurz vor den runden Display-Rand aus.
        val tileW   = radius * 0.76f
        val tileH   = radius * 0.265f
        val tileCx  = cx + radius * 0.40f
        val leftTileCx = cx - radius * 0.40f
        val ledTileCy  = cy + radius * 0.20f
        val heatTileCy = cy + radius * 0.475f

        // ── Tempo-Kachel + Lüfter-Kachel (links, gestapelt) ───────────────────
        // Info-Kacheln im selben Stil wie LED/Heater, zeigen reine Werte an.
        drawP3InfoTile(canvas, leftTileCx, ledTileCy, tileW, tileH, "Tempo",
                       "${config.klipperSpeedMms.toInt()} mm/s",
                       Color.parseColor("#EAFF00"), "speed", 0f)
        // Lüfter-Rad dreht sich abhängig vom %-Wert (10 Stufen), wenn aktiv.
        val fanPct = config.klipperFanPercent
        val fanLevel = when {
            fanPct < 1f  -> 0
            fanPct < 20f -> 1
            else         -> (fanPct / 10f).toInt().coerceAtMost(10)  // 20-29→2 … 90-99→9 … 100→10
        }
        // Drehgeschwindigkeit: 30°/s pro Stufe → bei 100 % (Stufe 10) max. 300°/s.
        val fanAngle = if (fanLevel > 0)
            (System.currentTimeMillis() / 1000f * fanLevel * 30f) % 360f else 0f
        drawP3InfoTile(canvas, leftTileCx, heatTileCy, tileW, tileH, "Lüfter",
                       "${fanPct.toInt()} %",
                       Color.parseColor("#4FC3F7"), "fan", fanAngle)
        p3FanTileBounds.set(leftTileCx - tileW / 2f, heatTileCy - tileH / 2f,
                            leftTileCx + tileW / 2f, heatTileCy + tileH / 2f)

        val ledIsOn = config.klipperLedState
        val ledPressed = p3LedBtnPressed && (System.currentTimeMillis() - p3LedBtnPressedAt < PILL_PRESS_DURATION_MS)
        drawP3Tile(canvas, tileCx, ledTileCy, tileW, tileH, config.klipperLedLabel.ifBlank { "Led" }, ledIsOn, ledPressed,
                   Color.parseColor("#FFC400"), "lamp")
        p3LedBtnBounds.set(tileCx - tileW / 2f, ledTileCy - tileH / 2f, tileCx + tileW / 2f, ledTileCy + tileH / 2f)

        val heatIsOn = config.klipperChamberHeatState
        val heatPressed = p3HeatBtnPressed && (System.currentTimeMillis() - p3HeatBtnPressedAt < PILL_PRESS_DURATION_MS)
        drawP3Tile(canvas, tileCx, heatTileCy, tileW, tileH, config.klipperHeatLabel.ifBlank { "Heater" }, heatIsOn, heatPressed,
                   Color.parseColor("#FF4500"), "flame")
        p3HeatBtnBounds.set(tileCx - tileW / 2f, heatTileCy - tileH / 2f, tileCx + tileW / 2f, heatTileCy + tileH / 2f)

        // Hinweis: Die 6-Uhr-Pille wird auf Seite 3 NICHT mehr gezeichnet
        // (gehörte optisch zur Seite-1-Pille). Tap-Bounds leeren.
        p3PillTapBounds.setEmpty()

        // ── Lüfter-Slider-Overlay (über allem) ────────────────────────────────
        if (p3FanSliderVisible) drawFanSlider(canvas, cx, cy, radius, fanPct)
        else { p3FanSliderBounds.setEmpty(); p3FanSliderTapBounds.setEmpty() }
    }

    /**
     * Zeichnet das Lüfter-Slider-Overlay (horizontaler Balken, 0–100 %).
     * Tippen springt zur getippten Position; danach verschwindet der Slider sofort.
     */
    private fun drawFanSlider(canvas: Canvas, cx: Float, cy: Float, radius: Float, fanPct: Float) {
        // Abdunkelnder Hintergrund
        val dimPaint = Paint().apply { isAntiAlias = true; color = Color.argb(190, 0, 0, 0) }
        canvas.drawRect(0f, 0f, cx * 2f, cy * 2f, dimPaint)

        // Panel
        val panelW = radius * 1.5f
        val panelH = radius * 0.46f
        val panelRect = RectF(cx - panelW / 2f, cy - panelH / 2f, cx + panelW / 2f, cy + panelH / 2f)
        val panelPaint = Paint().apply { isAntiAlias = true; color = Color.parseColor("#26262B") }
        canvas.drawRoundRect(panelRect, panelH * 0.30f, panelH * 0.30f, panelPaint)

        // Titel + Prozent
        val titlePaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#999999")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = radius * 0.075f; textAlign = Paint.Align.CENTER
        }
        canvas.drawText("Lüfter", cx, panelRect.top + radius * 0.115f, titlePaint)
        val pctPaint = Paint().apply {
            isAntiAlias = true; color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = radius * 0.10f; textAlign = Paint.Align.CENTER
        }
        canvas.drawText("${fanPct.toInt()} %", cx, panelRect.top + radius * 0.225f, pctPaint)

        // Balken (horizontal)
        val barH   = radius * 0.085f
        val barL   = cx - panelW / 2f + radius * 0.13f
        val barR   = cx + panelW / 2f - radius * 0.13f
        val barCy  = panelRect.bottom - radius * 0.13f
        val barTop = barCy - barH / 2f
        val barBot = barCy + barH / 2f
        val trackPaint = Paint().apply { isAntiAlias = true; color = Color.parseColor("#3A3A3F") }
        canvas.drawRoundRect(RectF(barL, barTop, barR, barBot), barH / 2f, barH / 2f, trackPaint)
        val frac = (fanPct / 100f).coerceIn(0f, 1f)
        val knobX = barL + frac * (barR - barL)
        val fillPaint = Paint().apply { isAntiAlias = true; color = accentColor }
        if (frac > 0f) canvas.drawRoundRect(RectF(barL, barTop, knobX, barBot), barH / 2f, barH / 2f, fillPaint)
        // Knopf
        val knobPaint = Paint().apply { isAntiAlias = true; color = Color.WHITE }
        canvas.drawCircle(knobX.coerceIn(barL, barR), barCy, barH * 0.78f, knobPaint)

        p3FanSliderBounds.set(barL, barTop, barR, barBot)
        // Großzügige Tap-Zone (gesamte Balken-Zeile)
        p3FanSliderTapBounds.set(barL - radius * 0.06f, barTop - radius * 0.10f,
                                 barR + radius * 0.06f, barBot + radius * 0.10f)
    }

    /** Zeichnet eine Seite-3-Kachel (LED/Heater) im Stil der App-„Energiegeräte". */
    private fun drawP3Tile(
        canvas: Canvas, tileCx: Float, tileCy: Float, tileW: Float, tileH: Float,
        label: String, isOn: Boolean, pressed: Boolean, onColor: Int, iconType: String
    ) {
        val rect = RectF(tileCx - tileW / 2f, tileCy - tileH / 2f, tileCx + tileW / 2f, tileCy + tileH / 2f)
        val corner = tileH * 0.42f
        pillFillPaint.color = if (pressed) Color.parseColor("#3A3A3A") else Color.parseColor("#26262B")
        canvas.drawRoundRect(rect, corner, corner, pillFillPaint)

        val fontScale = WatchFaceConfigCache.p3FontScale / 100f
        val textX = rect.left + tileH * 0.45f
        val labelPaint = Paint().apply {
            isAntiAlias = true; color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = tileH * 0.34f * fontScale; textAlign = Paint.Align.LEFT
        }
        val statusPaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#999999")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = tileH * 0.28f * fontScale; textAlign = Paint.Align.LEFT
        }
        canvas.drawText(label, textX, tileCy - tileH * 0.06f, labelPaint)
        canvas.drawText(if (isOn) "An" else "Aus", textX, tileCy + tileH * 0.30f, statusPaint)

        val iconCx = rect.right - tileH * 0.62f
        val iconR  = tileH * 0.30f
        val iconColor = if (isOn) onColor else Color.parseColor("#666666")
        if (iconType == "lamp") drawSunIcon(canvas, iconCx, tileCy, iconR, iconColor, isOn)
        else drawFlameIcon(canvas, iconCx, tileCy, iconR, iconColor, isOn)
    }

    /** Zeichnet eine Seite-3-Info-Kachel (reine Wert-Anzeige, kein Tap). */
    private fun drawP3InfoTile(
        canvas: Canvas, tileCx: Float, tileCy: Float, tileW: Float, tileH: Float,
        label: String, valueText: String, iconColor: Int, iconType: String, iconAngle: Float = 0f
    ) {
        val rect = RectF(tileCx - tileW / 2f, tileCy - tileH / 2f, tileCx + tileW / 2f, tileCy + tileH / 2f)
        val corner = tileH * 0.42f
        pillFillPaint.color = Color.parseColor("#26262B")
        canvas.drawRoundRect(rect, corner, corner, pillFillPaint)

        val fontScale = WatchFaceConfigCache.p3FontScale / 100f
        val textX = rect.left + tileH * 0.45f
        val labelPaint = Paint().apply {
            isAntiAlias = true; color = Color.parseColor("#999999")
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = tileH * 0.28f * fontScale; textAlign = Paint.Align.LEFT
        }
        val valuePaint = Paint().apply {
            isAntiAlias = true; color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = tileH * 0.34f * fontScale; textAlign = Paint.Align.LEFT
        }
        canvas.drawText(label, textX, tileCy - tileH * 0.06f, labelPaint)
        canvas.drawText(valueText, textX, tileCy + tileH * 0.30f, valuePaint)

        val iconCx = rect.right - tileH * 0.62f
        val iconR  = tileH * 0.30f
        if (iconType == "fan") drawFanIcon(canvas, iconCx, tileCy, iconR, iconColor, iconAngle)
        else drawSpeedIcon(canvas, iconCx, tileCy, iconR, iconColor)
    }

    /** Lüfter-/Propeller-Symbol. Dreht sich um [angle] Grad (z.B. animiert). */
    private fun drawFanIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, angle: Float = 0f) {
        if (angle != 0f) { canvas.save(); canvas.rotate(angle, cx, cy) }
        val p = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL; this.color = color }
        for (i in 0 until 3) {
            val a = Math.toRadians((i * 120).toDouble())
            val path = android.graphics.Path()
            path.moveTo(cx, cy)
            val bx = cx + (r * 1.05f) * Math.cos(a).toFloat()
            val by = cy + (r * 1.05f) * Math.sin(a).toFloat()
            val c1a = a - 0.55
            val c2a = a + 0.55
            path.cubicTo(
                cx + (r * 0.85f) * Math.cos(c1a).toFloat(), cy + (r * 0.85f) * Math.sin(c1a).toFloat(),
                bx, by,
                cx + (r * 0.85f) * Math.cos(c2a).toFloat(), cy + (r * 0.85f) * Math.sin(c2a).toFloat()
            )
            path.close()
            canvas.drawPath(path, p)
        }
        p.color = Color.parseColor("#26262B")
        canvas.drawCircle(cx, cy, r * 0.22f, p)
        p.color = color
        p.style = Paint.Style.STROKE
        p.strokeWidth = r * 0.14f
        canvas.drawCircle(cx, cy, r * 0.22f, p)
        if (angle != 0f) canvas.restore()
    }

    /** Tacho-/Geschwindigkeitssymbol. */
    private fun drawSpeedIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val p = Paint().apply {
            isAntiAlias = true; style = Paint.Style.STROKE
            strokeWidth = r * 0.18f; strokeCap = Paint.Cap.ROUND; this.color = color
        }
        val arc = RectF(cx - r, cy - r * 0.6f, cx + r, cy + r * 1.4f)
        canvas.drawArc(arc, 180f, 180f, false, p)
        // Zeiger
        val na = Math.toRadians(230.0)
        canvas.drawLine(cx, cy + r * 0.4f,
            cx + (r * 0.9f) * Math.cos(na).toFloat(),
            cy + r * 0.4f + (r * 0.9f) * Math.sin(na).toFloat(), p)
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy + r * 0.4f, r * 0.16f, p)
    }

    /** Sonnen-/Lampensymbol – leuchtet bei „An", grau bei „Aus". */
    private fun drawSunIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, glow: Boolean) {
        val p = Paint().apply { isAntiAlias = true }
        if (glow) {
            p.style = Paint.Style.FILL
            for (i in 3 downTo 1) {
                p.color = Color.argb(38, Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawCircle(cx, cy, r * (0.7f + i * 0.28f), p)
            }
        }
        p.color = color
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, r * 0.46f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = r * 0.16f
        p.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 8) {
            val a = Math.toRadians((i * 45).toDouble())
            val sx = cx + (r * 0.72f) * Math.cos(a).toFloat()
            val sy = cy + (r * 0.72f) * Math.sin(a).toFloat()
            val ex = cx + (r * 1.05f) * Math.cos(a).toFloat()
            val ey = cy + (r * 1.05f) * Math.sin(a).toFloat()
            canvas.drawLine(sx, sy, ex, ey, p)
        }
    }

    /** Flammensymbol – leuchtet bei „An", grau bei „Aus". */
    private fun drawFlameIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, glow: Boolean) {
        val p = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
        if (glow) {
            p.color = Color.argb(50, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawCircle(cx, cy, r * 1.3f, p)
        }
        // Äußere Flamme: Spitze oben, Seiten bauchig, gerundete Basis
        p.color = color
        val outer = android.graphics.Path().apply {
            moveTo(cx, cy - r)                                            // Spitze oben
            cubicTo(cx + r * 0.9f, cy - r * 0.3f,                       // rechts-oben-Bogen
                    cx + r * 0.8f, cy + r * 0.45f,
                    cx + r * 0.45f, cy + r * 0.82f)                      // rechte Basis
            quadTo(cx, cy + r, cx - r * 0.45f, cy + r * 0.82f)          // Basisrundung
            cubicTo(cx - r * 0.8f, cy + r * 0.45f,                      // links-Bogen
                    cx - r * 0.9f, cy - r * 0.3f,
                    cx, cy - r)                                            // zurück zur Spitze
            close()
        }
        canvas.drawPath(outer, p)
        // Innere Flamme: semi-transparentes Highlight
        val innerAlpha = if (glow) 150 else 55
        p.color = Color.argb(innerAlpha, 255, 255, 180)
        val inner = android.graphics.Path().apply {
            moveTo(cx, cy - r * 0.32f)                                   // innere Spitze
            cubicTo(cx + r * 0.33f, cy - r * 0.02f,
                    cx + r * 0.28f, cy + r * 0.48f,
                    cx, cy + r * 0.62f)                                   // innere Basis
            cubicTo(cx - r * 0.28f, cy + r * 0.48f,
                    cx - r * 0.33f, cy - r * 0.02f,
                    cx, cy - r * 0.32f)
            close()
        }
        canvas.drawPath(inner, p)
    }

    override fun onDestroy() {
        dataClient.removeListener(this)
        healthSensorManager.stop()
        WatchDataSyncManager.stop()
        scope.cancel()
        super.onDestroy()
    }

    fun updateBurnInProtection() {
        burnInFrame   = (burnInFrame + 1) % 4
        burnInOffsetX = when (burnInFrame) { 0 -> -4f; 1 -> 4f; 2 -> -4f; else -> 4f }
        burnInOffsetY = when (burnInFrame) { 0 -> -4f; 1 -> -4f; 2 -> 4f; else -> 4f }
    }
}
