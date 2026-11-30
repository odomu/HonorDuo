/*
 * Copyright (C) 2026 yixing233 and HyperDuo contributors
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.model

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.view.View
import androidx.core.content.ContextCompat
import io.github.odomu.honorduo.hook.core.Refl
import io.github.odomu.honorduo.hook.core.SystemUiHook
import io.github.odomu.honorduo.hook.statusbar.ClockTicker
import io.github.odomu.honorduo.hook.tracker.BarVisibility
import io.github.odomu.honorduo.hook.tracker.BatteryPresence
import io.github.odomu.honorduo.hook.tracker.FpsTicker
import io.github.odomu.honorduo.hook.tracker.ScreenStateTracker
import io.github.odomu.honorduo.hook.tracker.WeatherManager
import io.github.odomu.honorduo.hook.tracker.WifiPresence
import io.github.odomu.honorduo.model.StatusState.Companion.SIMS_INTERVAL_MS
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.round

/**
 * Snapshot of everything the status glyph needs: battery level and charge state,
 * the Wi-Fi and mobile signal levels, and the ink MagicOS is drawing the status
 * bar icons in.
 *
 * Every reading comes from a public field or method of the host, so nothing
 * here guesses:
 *
 * - battery state from `HwBatteryManager`, the singleton
 *   `HwStatusBarBatteryView.onBatteryUpdate` itself reads, so the glyph and the
 *   native battery artwork can never disagree;
 * - ink supplied by the row's tint event, resolved at the visible glyph's position;
 * - Wi-Fi and mobile levels from the two `setIconForView` entry points, the one
 *   call every signal icon on this ROM goes through;
 * - per-SIM levels from telephony, because the icons name no SIM.
 */
internal class StatusState(val host: View) {

    @JvmField
    var level = -1

    @JvmField
    var charging = false

    @JvmField
    var quickCharging = false

    @JvmField
    var low = false

    @JvmField
    var powerSave = false

    /** The visible glyph's tint, supplied by its row rather than the hidden battery. */
    @JvmField
    var ink = 0

    @JvmField
    var wifiLevel = -1

    @JvmField
    var mobileLevel = -1

    @JvmField
    var wifiPresent = true

    @JvmField
    var mobileType = ""

    /** Per-card types by slot, each falling back to [mobileType] when empty. */
    @JvmField
    var slotTypes: Array<String> = arrayOf("", "")

    /** Per-SIM levels by slot; a fresh array each refresh, never mutated in place. */
    @JvmField
    var slotLevels = intArrayOf(-1, -1)

    /** How many of [slotLevels] carry a reading. */
    @JvmField
    var sims = 0

    /** Current Bluetooth headset battery level (0..100), or -1 if unavailable. */
    @JvmField
    var bluetoothBattery = -1

    /**
     * Re-reads every status value from the host. Cheap enough to call in onDraw.
     */
    fun refresh() {
        ensureHostFields(host.javaClass)
        ensureManager(host.javaClass.classLoader)

        val manager = manager()
        if (manager != null && mgrLevel != null) {
            level = Refl.getInt(mgrLevel, manager, level)
            charging = Refl.getBool(mgrCharging, manager, charging)
            powerSave = Refl.getBool(mgrPowerSave, manager, powerSave)
            quickCharging = Refl.getBool(mgrQuick, manager, false) ||
                    Refl.getBool(mgrSuperQuick, manager, false) ||
                    Refl.getBool(mgrTurbo, manager, false)
        } else {
            level = Refl.getInt(hostLevel, host, level)
            charging = Refl.getBool(hostCharging, host, charging)
            powerSave = Refl.getBool(hostPowerSave, host, powerSave)
        }
        low = level >= 0 && level <= ModuleConfig.appearance().lowThreshold

        resolvePending(resourcesOf(host))

        // One telephony poll is enough for every host, so it is rate-limited here rather than expressed as a background subscription no host owns.
        if (ModuleConfig.get().dualSim || ModuleConfig.appearance().drawsAnySimRow() ||
            ModuleConfig.appearance().stackedOut() || ModuleConfig.appearance().perfSignal || sMobileLevel < 0
        ) {
            sampleSimsIfDue()
        }

        wifiLevel = sWifiLevel
        mobileLevel = sMobileLevel
        wifiPresent = sWifiPresent
        // The radio is the answer; the icon name only refines it and is the fallback
        // when telephony has no reading for the card. Trusting the icon alone made the
        // capsule's type text vanish as soon as the ROM stopped drawing a type icon -
        // which is exactly what switching 5G off does on this build.
        val radioType = sSlotTypes.getOrNull(if (sDataSlot in 0 until SIM_SLOTS) sDataSlot else 0)
            ?.takeIf { it.isNotEmpty() } ?: sSlotTypes.firstOrNull { it.isNotEmpty() }
        mobileType = radioType ?: shownLabel(sMobileType)
        val types = sSlotTypes
        if (!slotTypes.contentEquals(types)) {
            slotTypes = types.copyOf()
        }

        val slots = sSlotLevels
        slotLevels[0] = slots[0]
        slotLevels[1] = slots[1]
        // A row exists for a slot that is in service, even while its level read has not
        // arrived yet. Counting only valid levels made the layout collapse to one row
        // right after a SIM was re-enabled - the other card's dots disappeared with it.
        sims = (if (slotHasRow(0, slots[0])) 1 else 0) + (if (slotHasRow(1, slots[1])) 1 else 0)

        // Single row, no answer from the icon chain: the row still means "the SIM
        // that carries data", and the sampler resolved exactly which one that is.
        if (mobileLevel < 0 && sDataSlot in 0 until SIM_SLOTS && slots[sDataSlot] >= 0) {
            mobileLevel = slots[sDataSlot]
        }
        bluetoothBattery = if (ModuleConfig.appearance().btBatteryMode > 0) sBluetoothBatteryLevel else -1

    }


    /** Current glyph foreground; previews may supply their own ink. */
    fun foreground(): Int = if (ink != 0) ink else DEFAULT_FOREGROUND


    companion object {

        /** Latest resolved signal levels; shared by every status host. */
        @Volatile
        @JvmField
        var sWifiLevel = -1

        @Volatile
        @JvmField
        var sMobileLevel = -1

        /** Latest Bluetooth headset battery level (0..100, or -1 if none). */
        @Volatile
        @JvmField
        var sBluetoothBatteryLevel = -1

        /**
         * Whether the status bar is showing a Wi-Fi indicator at all.
         *
         * The level alone is not enough: the icon chain only reports a level
         * while Wi-Fi is connected, so switching Wi-Fi off would leave the last
         * level behind and the arcs would never disappear.
         */
        @Volatile
        @JvmField
        var sWifiPresent = true

        /**
         * Mobile network type as the status bar itself renders it: "5G", "5GA",
         * "4G"... Empty when there is nothing to show.
         */
        @Volatile
        @JvmField
        var sMobileType = ""

        /**
         * Per-card types by slot.
         *
         * The icon hook sees each card's own type icon, and the card it sits in is the
         * slot, so the two can be recorded together - one table, one source, per card
         * rather than one value standing for both.
         */
        @Volatile
        private var sSlotTypes = arrayOf("", "")
        private var sRawTypes = arrayOf("", "")

        /**
         * The clock string the capsule arrangement draws: "19:41", or "9:41" where
         * the locale's own time format says so.
         *
         * Kept here rather than sampled in the renderer because the renderer
         * also serves the settings preview, which must not tick.
         */
        @Volatile
        @JvmField
        var sClockText = ""

        /** The date the settings preview stacks above its clock sample (preview only). */
        @Volatile
        @JvmField
        var sClockDate = ""

        /** The time the clock sheet's own sample draws; unlike [sClockText] it has seconds. */
        @Volatile
        @JvmField
        var sClockBarText = ""
        
        @Volatile
        @JvmField
        var sClockWeekday = ""

        @Volatile
        @JvmField
        var sClockLunar = ""
        @Volatile
        @JvmField
        var sWeather = ""

        @Volatile
        @JvmField
        var sDataActivity = 0

        /**
         * Joins the date and the weekday into the one line above the time.
         *
         * @return null when neither is on, which keeps the clock a single line.
         */
        @JvmStatic
        fun clockDateLine(date: String?, weekday: String?): String? {
            val d = date.orEmpty()
            val w = weekday.orEmpty()
            return when {
                d.isEmpty() -> w.takeIf { it.isNotEmpty() }
                w.isEmpty() -> d
                else -> "$d $w"
            }
        }

        /**
         * Whether an external power source is attached at all.
         *
         * Not the same question as [charging]: at 100 % the platform stops
         * pushing current, and a readout that vanished there would disappear
         * exactly where a user looks for it.
         */
        @Volatile
        @JvmField
        var sChargingAttached = false

        /**
         * The power going into the battery, in watts, or [POWER_UNKNOWN] until a
         * source answers. Defaults to "unknown" rather than 0: a module that never
         * managed to read the current must not print "0.0W" as if it had.
         */
        @Volatile
        @JvmField
        var sChargePowerW = POWER_UNKNOWN

        /** No temperature reading has arrived yet; draw nothing rather than "0". */
        const val TEMP_UNKNOWN = Int.MIN_VALUE

        /**
         * The platform would not say how much power is going in; draw nothing
         * rather than "0.0W". A NaN so that a comparison against it reads as "is a
         * reading".
         */
        const val POWER_UNKNOWN = Float.NaN

        /** The battery temperature in whole degrees Celsius, or [TEMP_UNKNOWN]. */
        @Volatile
        @JvmField
        var sBatteryTempC = TEMP_UNKNOWN

        /** No current reading has arrived; draw nothing rather than "0 mA". */
        const val CURRENT_UNKNOWN = Int.MIN_VALUE

        /**
         * The battery current in microamperes, signed as the platform reports it.
         *
         * Negative while the battery is discharging on this platform, positive while it
         * charges; the sign is kept so the readout can show the direction when the user
         * asks for it, and dropped at formatting time when they do not.
         */
        @Volatile
        @JvmField
        var sCurrentUa = CURRENT_UNKNOWN

        /**
         * The current as a piece of text, or null when it is unknown.
         *
         * The magnitude is what the reading is for, so the sign is dropped unless the user
         * asks to keep it; the unit is theirs too, because milliamps are what a phone's
         * currents are actually talked about in while amps stay readable past 1 A.
         */
        @JvmStatic
        fun currentText(unit: Int, positive: Boolean): String? {
            val raw = sCurrentUa
            if (raw == CURRENT_UNKNOWN) return null
            val absRaw = abs(raw)
            val milliamps = if (absRaw > 10_000) raw / 1_000f else raw.toFloat()
            val shown = if (positive) abs(milliamps) else milliamps
            return if (unit == Prefs.CURRENT_UNIT_A) {
                String.format(Locale.US, "%.2fA", shown / 1_000f)
            } else {
                "${round(shown).toInt()}mA"
            }
        }

        /** The battery voltage in millivolts, or [VOLTAGE_UNKNOWN] before it is read. */
        @Volatile
        @JvmField
        var sVoltageMv = VOLTAGE_UNKNOWN

        const val VOLTAGE_UNKNOWN = 0

        @JvmStatic
        fun voltageText(): String? {
            val mv = sVoltageMv
            if (mv <= 0) return null
            return String.format(Locale.US, "%.2fV", mv / 1_000f)
        }

        /** Cellular signal strength in dBm for the active data card, or [SIGNAL_DBM_UNKNOWN]. */
        @Volatile
        @JvmField
        var sSignalDbm = SIGNAL_DBM_UNKNOWN

        const val SIGNAL_DBM_UNKNOWN = 0

        @JvmStatic
        fun signalText(): String? {
            val dbm = sSignalDbm
            if (dbm in -140..-40) {
                return "${dbm}dBm"
            }
            val level = dataSimSignalLevel()
            if (level in 0..5) {
                return "${level}格"
            }
            return if (sMobileLevel in 0..5) "${sMobileLevel}格" else null
        }
        /**
         * The platform's thermal status, or [THERMAL_UNKNOWN] before it is read.
         *
         * A different question from [sBatteryTempC]: the battery warms up under
         * charge, while this is the framework's own throttling verdict on the SoC,
         * which it reaches from skin and junction sensors the module cannot see.
         */
        @Volatile
        @JvmField
        var sThermalStatus = THERMAL_UNKNOWN

        /**
         * Latched "the device is running hot" state, with one degree of hysteresis.
         *
         * A bare `temperature >= threshold` flips the ink twice whenever the reading
         * sits on the threshold: the platform reports tenths of a degree, this module
         * rounds to whole degrees, so 39.4 and 39.6 alternate 39 and 40. Latching it
         * keeps the hot ink on until the reading falls below `threshold - 1`.
         *
         * The platform's thermal status sets it as well, which covers a throttled SoC
         * whose battery has not caught up yet - the state a temperature readout exists
         * to warn about.
         */
        @Volatile
        @JvmField
        var sBatteryHot = false

        /** Degrees of hysteresis between the hot and the cool threshold. */
        const val HOT_HYSTERESIS_C = 1

        /** `PowerManager.THERMAL_STATUS_SEVERE`, from which the SoC is throttling. */
        const val THERMAL_STATUS_SEVERE = 4

        /** No thermal status has been read. */
        const val THERMAL_UNKNOWN = -1

        /**
         * Recomputes [sBatteryHot] from the temperature, the thermal status and the
         * user's threshold.
         *
         * @return true when the answer changed, so the caller knows to repaint.
         */
        @JvmStatic
        fun updateBatteryHot(threshold: Int): Boolean {
            val before = sBatteryHot
            val temperature = sBatteryTempC
            sBatteryHot = when {
                sThermalStatus >= THERMAL_STATUS_SEVERE -> true
                temperature == TEMP_UNKNOWN -> false
                temperature >= threshold -> true
                temperature <= threshold - HOT_HYSTERESIS_C -> false
                else -> sBatteryHot
            }
            return sBatteryHot != before
        }

        /** The display's current refresh rate in whole hertz, or 0 before it is read. */
        @Volatile
        @JvmField
        var sFps = 0

        /** How many SIM slots the reading covers. */
        const val SIM_SLOTS = 2

        /** Signal level per slot, or -1 where that slot has no reading. */
        @Volatile
        @JvmField
        var sSlotLevels = intArrayOf(-1, -1)

        /** Whether each card is in service; drives the no-service cross. */
        @Volatile
        @JvmField
        var sSlotInService = booleanArrayOf(true, true)

        /** The default-data SIM's slot, or -1 when unknown. */
        @Volatile
        @JvmField
        var sDataSlot = -1

        /**
         * Whether a card is in service in each slot.
         *
         * `activeSubscriptionInfoList` omits disabled subscriptions, so the slot index
         * stays valid while the card drops out. Drawing uses this only to render that
         * row as empty; the level sampling itself stays exactly as it was in 1.0.7.
         */
        @Volatile
        private var sSlotEnabled = booleanArrayOf(true, true)

        /** False until the first successful subscription read. */
        @Volatile
        private var sSlotKnown = false

        /** True when `slot` may be drawn as a live reading. */
        @JvmStatic
        fun slotEnabled(slot: Int): Boolean =
            slot !in 0 until SIM_SLOTS || !sSlotKnown || sSlotEnabled[slot]

        /**
         * Whether a placed SIM row exists this frame.
         *
         * A slot in service keeps its row even when the level has not been read yet:
         * otherwise a re-enabled card briefly counted as absent and the layout fell back
         * to one row, dropping the other card's dots as well.
         */
        @JvmStatic
        fun slotHasRow(slot: Int, level: Int): Boolean =
            // A real reading proves the card is there even if the enablement list is
            // briefly stale; otherwise a dual-SIM bar collapsed to one row.
            level >= 0 || (slotEnabled(slot) && sSlotKnown)

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val DEFAULT_FOREGROUND = WHITE

        private const val SIMS_INTERVAL_MS = 2_000L
        private const val PENDING_MAX = 8

        private const val C_IGNORE = -1
        private const val C_CLEAR = -2
        private const val C_TYPE = -3
        private const val C_WIFI_BASE = 100

        private val PENDING = ArrayList<Int>()
        private val CLASSIFIED = ConcurrentHashMap<Int, Int>()

        /**
         * The application context, captured from the first hooked view.
         *
         * Held weakly on purpose: this object is a process-wide singleton inside
         * SystemUI, and a strong `Context` field there is the leak the platform's own
         * lint warns about. The application is alive for the whole process regardless,
         * so the reference never actually clears in practice.
         */
        @Volatile
        private var sContextRef: WeakReference<Context>? = null

        @JvmStatic
        fun appContext(): Context? = sContextRef?.get()

        @Volatile
        private var sSimsDueAt = 0L

        /** One main-thread handler for repaints queued from a draw pass. */
        private val sMainHandler = Handler(Looper.getMainLooper())

        // Battery manager (com.android.systemui.battery.HwBatteryManager).
        private var mgrGetInstance: Method? = null
        private var mgrLevel: Field? = null
        private var mgrCharging: Field? = null
        private var mgrPowerSave: Field? = null
        private var mgrQuick: Field? = null
        private var mgrSuperQuick: Field? = null
        private var mgrTurbo: Field? = null
        private var mgrTried = false

        // Host fields, used when the singleton cannot be reached.
        private var hostLevel: Field? = null
        private var hostCharging: Field? = null
        private var hostPowerSave: Field? = null
        private var hostFieldsReady = false

        /**
         * Captures the context telephony needs, from a view the module already has.
         *
         * SystemUI is `android.uid.systemui` with READ_PRIVILEGED_PHONE_STATE,
         * and this module runs inside it, so the framework answers these calls
         * without the module's own manifest asking for anything.
         */
        @JvmStatic
        fun attachContext(context: Context?) {
            if (context == null || sContextRef != null) return
            try {
                val app = context.applicationContext ?: context
                sContextRef = WeakReference(app)
                WifiPresence.start(app)
                // The battery broadcast is not routed through the hooked views, so
                // it needs a receiver of its own.
                BatteryPresence.start(app)
                // The one reading with no event behind it: the clock is correct
                // until the minute rolls over, so it has to wake itself up.
                ClockTicker.start(app)
                WeatherManager.start(app)
                // The one reading with no event behind it either: the panel's refresh rate
                // moves on its own schedule, so it is sampled rather than pushed. The
                // ticker reports through this callback, so it never has to know what a new
                // rate repaints.
                FpsTicker.onSample = { fps ->
                    sFps = fps
                    SystemUiHook.invalidateHosts()
                }
                FpsTicker.start(app)
                startDataActivityListener(app)
                startDataActivitySampler(app)
            } catch (_: Throwable) {
                // Leave it null; the reading stays on the single-row fallback.
            }
        }

        /**
         * Records a signal icon resource id - the id every signal icon on this ROM
         * is applied through.
         *
         * Names look like `stat_sys_signal_five_3_small` (the five-bar layout),
         * `stat_sys_signal_3` (four-bar), `stat_sys_wifi_signal_2` or
         * `stat_sys_data_connected_5g` (the network type). Ids seen before a
         * Resources handle exists are buffered and resolved on the next draw.
         */
        @JvmStatic
        fun noteSignalIcon(res: Resources?, resId: Int) {
            if (resId == 0) return
            if (res == null) {
                synchronized(PENDING) {
                    if (PENDING.size >= PENDING_MAX) PENDING.removeAt(0)
                    PENDING.add(resId)
                }
                return
            }
            absorb(res, resId)
        }

        /** Records Wi-Fi presence and reports whether it changed. */
        @JvmStatic
        fun setWifiPresent(present: Boolean): Boolean {
            val resolved = WifiPresence.resolve(present, -1)
            if (sWifiPresent == resolved) return false
            sWifiPresent = resolved
            return true
        }

        /**
         * Records one card's type. Empty clears it.
         *
         * @param fromIcon `true` when the label was read off the card's own type icon,
         *   `false` when telephony reported it. Telephony decides the family and the
         *   icon may only refine it: Honor draws `stat_sys_data_connected_5g_cust_available`
         *   on an LTE cell whose carrier merely advertises NR as available, and taking
         *   that name at face value claimed a 5G network the card was not on. An icon
         *   whose family agrees with the radio still wins, which is what keeps "5GA"
         *   and "4G+" - refinements the radio has no word for.
         */
        @JvmStatic
        fun setSlotType(slot: Int, type: String?, fromIcon: Boolean = true) {
            if (slot !in 0 until SIM_SLOTS) return
            val next = type ?: ""
            if (fromIcon) {
                val radio = sRadioTypes[slot]
                if (radio.isNotEmpty() && !next.startsWith(radio)) return
            } else {
                val radios = sRadioTypes.copyOf()
                radios[slot] = next
                sRadioTypes = radios
            }
            val raw = sRawTypes
            if (raw[slot] == next) return
            val copy = raw.copyOf()
            copy[slot] = next
            sRawTypes = copy
            publishTypes()
        }

        /**
         * Re-derives the displayed labels from the raw ones.
         *
         * "5GA" is a name the ROM's icon carries, not a radio family: some users read
         * the trailing A as a separate standard and want plain "5G". The setting only
         * rewrites the label shown; the raw value stays so turning it back off restores
         * the original wording.
         */
        private fun publishTypes() {
            val raw = sRawTypes
            val shown = sSlotTypes.copyOf()
            var changed = false
            for (i in raw.indices) {
                val v = shownLabel(raw[i])
                if (shown[i] != v) {
                    shown[i] = v
                    changed = true
                }
            }
            if (changed) sSlotTypes = shown
        }

        /** The label as the setting wants it written: "5GA" or "5A". */
        private fun shownLabel(type: String): String =
            if (type == "5GA" && ModuleConfig.appearance().fiveGaStyle == Prefs.FIVE_GA_STYLE_A) "5A" else type

        /** Re-applies label-level settings after a config change. */
        @JvmStatic
        fun refreshTypeLabels() {
            publishTypes()
        }

        /**
         * What telephony last said about each card's family.
         *
         * Kept beside the published labels so the icon path can be checked against it:
         * the icon is the refinement, the radio is the answer.
         */
        private var sRadioTypes = arrayOf("", "")

        /** The type an icon id names, or null when it names none. Cached per id. */
        @JvmStatic
        fun typeOfIcon(res: Resources?, resId: Int): String? {
            if (res == null || resId <= 0) return null
            synchronized(TYPE_NAMES) {
                if (TYPE_NAMES.containsKey(resId)) {
                    return TYPE_NAMES[resId]?.ifEmpty { null }
                }
                val name = runCatching { res.getResourceEntryName(resId) }.getOrNull()
                val type = name?.let { typeOfName(it) }
                TYPE_NAMES[resId] = type ?: ""
                return type?.ifEmpty { null }
            }
        }

        /** Resource ids already classified as a type label; "" is "not a type". */
        private val TYPE_NAMES = HashMap<Int, String>()

        /** Records the network type label and reports whether it changed. */
        @JvmStatic
        fun setMobileType(type: String?): Boolean {
            val next = type ?: ""
            if (next == sMobileType) return false
            sMobileType = next
            return true
        }

        private fun ensureManager(cl: ClassLoader?) {
            if (mgrTried) return
            mgrTried = true
            val c =
                Refl.cls("com.android.systemui.battery.HwBatteryManager", cl ?: return) ?: return
            mgrGetInstance = Refl.method(c, "getInstance")
            mgrLevel = Refl.field(c, "mLevel")
            mgrCharging = Refl.field(c, "mIsCharging")
            mgrPowerSave = Refl.field(c, "mIsPowerSave")
            mgrQuick = Refl.field(c, "mIsQuickStatus")
            mgrSuperQuick = Refl.field(c, "mIsSuperQuickStatus")
            mgrTurbo = Refl.field(c, "mIsTurboCharging")
        }

        /**
         * The battery-manager singleton.
         *
         * `HwBatteryManager.getInstance()` is the object
         * `HwStatusBarBatteryView.onBatteryUpdate` reads its state from, so a glyph
         * fed from the same object cannot show a level the native battery
         * disagrees with.
         */
        private fun manager(): Any? = Refl.invoke(mgrGetInstance, Unit)

        private fun ensureHostFields(c: Class<*>) {
            if (hostFieldsReady) return
            hostLevel = Refl.field(c, "mLevel")
            hostCharging = Refl.field(c, "mIsCharging")
            hostPowerSave = Refl.field(c, "mIsPowerSave")
            hostFieldsReady = hostLevel != null
        }

        private fun resourcesOf(v: View): Resources? = try {
            v.resources
        } catch (_: Throwable) {
            null
        }

        /**
         * Re-reads the per-SIM levels at most once every [SIMS_INTERVAL_MS].
         *
         * Called from [refresh], which runs in onDraw: the guard is what keeps a
         * per-frame call from becoming a per-frame IPC.
         */
        private fun sampleSimsIfDue() {
            if (!ScreenStateTracker.isScreenOn || !BarVisibility.shown) return
            val now = SystemClock.elapsedRealtime()
            if (now < sSimsDueAt) return
            sSimsDueAt = now + SIMS_INTERVAL_MS
            sampleSims(appContext())
        }
        /**
         * Whether the ROM considers `slot` active, from the same call SystemUI uses.
         *
         * `HwTelephonyManager.getSubState(slot)`: 0 means the card was deactivated in
         * settings, non-zero means it is in service. Returns null where the class or
         * method is absent, so the active-subscription list remains the fallback.
         */
        private fun hwSlotActive(context: Context, slot: Int): Boolean? = runCatching {
            val cls = Refl.cls("com.hihonor.android.telephony.HwTelephonyManager", context.classLoader)
                ?: return null
            val getDefault = Refl.method(cls, "getDefault") ?: return null
            val manager = getDefault.invoke(null) ?: return null
            val subState = Refl.methodNamed(cls, "getSubState", 1) ?: return null
            (subState.invoke(manager, slot.toLong()) as? Int)?.let { it != 0 }
        }.getOrNull()

        /**
         * Reads one signal level per SIM slot straight from telephony.
         *
         * Why not the icons: `setIconForView` names neither a SIM nor a slot, so
         * the icons cannot say which SIM a level belongs to. The framework can, and
         * [SubscriptionInfo] is the one place that maps a subscription to its slot.
         *
         * Every step is defensive: a missing permission or a dead radio leaves that slot
         * at -1 and the caller falls back to a single row.
         */
        private fun sampleSims(source: Context?) {
            val context = source ?: return
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_PHONE_STATE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val levels = intArrayOf(-1, -1)
            val service = sSlotInService.copyOf()
            var dataSlot = -1
            var enabled = sSlotEnabled
            var known = sSlotKnown
            try {
                val subs = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                        as? SubscriptionManager
                val tel = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (subs == null || tel == null) return
                val dataSubId = SubscriptionManager.getDefaultDataSubscriptionId()
                val activeList = subs.activeSubscriptionInfoList
                // SystemUI itself decides "active" from HwTelephonyManager.getSubState,
                // not from the active-subscription list: a deactivated SIM can still be
                // listed there, and the list can be briefly empty while re-enabling.
                // Use the same source so our rows agree with the native icons.
                val hw0 = hwSlotActive(context, 0)
                val hw1 = hwSlotActive(context, 1)
                if (hw0 != null || hw1 != null) {
                    known = true
                    enabled = booleanArrayOf(hw0 ?: true, hw1 ?: true)
                } else {
                    known = activeList != null
                    enabled = booleanArrayOf(!known, !known)
                    activeList?.forEach { info ->
                        val slot = info.simSlotIndex
                        if (slot in 0 until SIM_SLOTS) enabled[slot] = true
                    }
                }
                activeList?.forEach { info ->
                    val subId = info.subscriptionId
                    val slot = info.simSlotIndex
                    if (subId == dataSubId) dataSlot = slot
                    if (slot in 0 until SIM_SLOTS) {
                        // One read per card per poll: getSignalStrength() is a binder call
                        // into the phone process, and the level and the dBm both come out
                        // of the same answer.
                        val card = tel.createForSubscriptionId(subId)
                        val ss = runCatching { card?.signalStrength }.getOrNull()
                        levels[slot] = ss?.level?.takeIf { it in 0..4 } ?: -1
                        val state = runCatching { card?.serviceState }.getOrNull()
                        service[slot] = state == null || state.state == ServiceState.STATE_IN_SERVICE
                        // The radio decides the family; the ROM's per-slot table only
                        // fills in when the radio cannot answer. The table keeps an NSA
                        // override after 5G is switched off, which showed up as a bar
                        // stuck on 5G while the card was on LTE.
                        val radio = typeOf(tel, subId) ?: romSlotType(slot, subId)
                        if (radio != null) {
                            setSlotType(slot, radio, fromIcon = false)
                        }
                        val dbm = runCatching {
                            ss?.cellSignalStrengths?.firstOrNull()?.dbm
                        }.getOrNull()
                        if (dbm != null && dbm in -140..-40) {
                            if (subId == dataSubId || sSignalDbm == SIGNAL_DBM_UNKNOWN) {
                                sSignalDbm = dbm
                            }
                        }
                    }
                }
                if (dataSlot !in 0 until SIM_SLOTS && !activeList.isNullOrEmpty()) {
                    dataSlot = activeList[0].simSlotIndex
                }
                if (dataSlot in 0 until SIM_SLOTS && levels[dataSlot] >= 0) {
                    sMobileLevel = levels[dataSlot]
                }
            } catch (_: Throwable) {
                // Retain previous sampled values on transient telephony exceptions
            }

            val enabledChanged = known != sSlotKnown || !enabled.contentEquals(sSlotEnabled)
            val serviceChanged = !service.contentEquals(sSlotInService)
            sSlotEnabled = enabled
            sSlotKnown = known
            sSlotInService = service
            val changed = !sSlotLevels.contentEquals(levels) || sDataSlot != dataSlot || enabledChanged || serviceChanged
            sSlotLevels = levels
            sDataSlot = dataSlot
            if (changed && BarVisibility.shown) {
                // This sampler is reached from GlyphView.onDraw. Repainting the hosts from
                // here would re-enter their refresh pass in the middle of the frame, so the
                // repaint is queued and the current frame finishes first.
                sMainHandler.post { SystemUiHook.invalidateHosts() }
            }
        }

        /**
         * The Wi-Fi level the glyph may ink this frame, or `-1` when there is nothing to
         * draw.
         *
         * Explicit rather than a default on the sizing functions: the status bar and the
         * settings preview size two different frames, and a default would silently size
         * one of them for the other's Wi-Fi state.
         */
        @JvmStatic
        fun wifiInkLevel(): Int = if (sWifiPresent) sWifiLevel else -1

        /**
         * Resolves the real-time signal strength level for the active mobile data SIM.
         */
        @JvmStatic
        fun dataSimSignalLevel(): Int {
            val slot = sDataSlot
            val levels = sSlotLevels
            if (slot in 0 until SIM_SLOTS && levels[slot] >= 0) {
                return levels[slot]
            }
            if (levels[0] >= 0) return levels[0]
            if (levels[1] >= 0) return levels[1]
            return sMobileLevel
        }

        /**
         * The 0..4 level the bar draws for one subscription, or -1.
         *
         * AOSP's `SignalStrength.getLevel()` answers 0..4 on every level count,
         * including MagicOS' five-bar layout, so it is the one reading that matches
         * the dot row regardless of how many bars the ROM draws.
         */
        /**
         * The network type of one subscription, in the module's own label vocabulary.
         *
         * Empty for an unknown or absent radio; the caller keeps whatever the icon
         * reported in that case.
         */
        /**
         * The network type the ROM itself is showing for one slot, or null.
         *
         * `HwSignalUtil.sCurrentNetWorkTypes[slot]` is the table SystemUI fills in
         * `HwMobileSignalController.notifyListeners` from `TelephonyDisplayInfo`, and
         * every per-card type icon is derived from it. Reading the same table means the
         * module cannot disagree with the bar about what a card is on - including the NSA
         * override, which `TelephonyManager.dataNetworkType` does not carry.
         *
         * @return the module's own label, or null when the ROM has not written that slot
         */
        private fun romSlotType(slot: Int, subId: Int): String? {
            val table = romTypeTable() ?: return null
            val perSlot = table.getOrNull(slot) as? Map<*, *> ?: return null
            val raw = perSlot[subId] as? Number ?: return null
            return labelOfNetworkType(raw.toInt())
        }

        /** The ROM's per-slot type table, resolved once. */
        private fun romTypeTable(): Array<*>? {
            if (romTried) return romTypes
            romTried = true
            romTypes = try {
                val loader = appContext()?.classLoader ?: return null
                val c = Refl.cls("com.android.systemui.utils.HwSignalUtil", loader)
                Refl.field(c, "sCurrentNetWorkTypes")?.get(null) as? Array<*>
            } catch (_: Throwable) {
                null
            }
            return romTypes
        }

        private var romTried = false
        private var romTypes: Array<*>? = null

        /**
         * The module's label for a raw `TelephonyManager` network type.
         *
         * The same families the status bar's own icons use: 20 is NR and is also what
         * the ROM stores for an NSA override, 19 is LTE carrier aggregation, which Honor
         * draws as "4G+".
         */
        private fun labelOfNetworkType(type: Int): String? = when (type) {
            20 -> "5G"
            19 -> "4G+"
            13, 14 -> "4G"
            3, 5, 6, 8, 9, 10, 12, 15, 17 -> "3G"
            1, 2, 4, 7, 11, 16 -> "2G"
            else -> null
        }

        private fun typeOf(tel: TelephonyManager, subId: Int): String? = try {
            val sub = tel.createForSubscriptionId(subId) ?: return null
            val dnt = sub.dataNetworkType
            @Suppress("DEPRECATION")
            val legacy = sub.networkType
            // After 5G is switched off, a per-subscription handle can keep reporting NR
            // (the NSA anchor is not refreshed) while the data subscription's global
            // reading has already dropped to LTE. The bar follows the global reading, so
            // any NR from a slot is treated as stale when the global one disagrees.
            val global = try {
                tel.dataNetworkType
            } catch (_: Throwable) {
                TelephonyManager.NETWORK_TYPE_UNKNOWN
            }
            val raw = when {
                dnt == TelephonyManager.NETWORK_TYPE_NR && global != TelephonyManager.NETWORK_TYPE_UNKNOWN &&
                    global != TelephonyManager.NETWORK_TYPE_NR -> global
                dnt != TelephonyManager.NETWORK_TYPE_UNKNOWN -> dnt
                global != TelephonyManager.NETWORK_TYPE_UNKNOWN -> global
                else -> legacy
            }
            labelOfNetworkType(raw)
        } catch (_: SecurityException) {
            // READ_PHONE_STATE can be revoked while the process lives; the icon-borne
            // label (when there is one) is still on screen, so fall through to it.
            null
        } catch (_: Throwable) {
            null
        }

        private var sDataActivityStarted = false
        private var sDataActivitySampler = false

        /**
         * Polls the modem's data-activity counter.
         *
         * The telephony callback is the precise source, but on this ROM it is delivered
         * to the default subscription only and silently stops when the data SIM changes
         * or a privileged listener is refused - which showed up as arrows that never lit.
         * This one-second poll is the fallback: cheap, and it keeps the state honest even
         * when the callback never arrives.
         */
        private fun startDataActivitySampler(context: Context) {
            if (sDataActivitySampler) return
            val tm = context.getSystemService(TelephonyManager::class.java) ?: return
            sDataActivitySampler = true
            val main = Handler(Looper.getMainLooper())
            val tick = object : Runnable {
                override fun run() {
                    try {
                        val method = tm.javaClass.getMethod("getDataActivity")
                        val direction = (method.invoke(tm) as? Number)?.toInt() ?: 0
                        if (sDataActivity != direction) {
                            sDataActivity = direction
                            SystemUiHook.invalidateHosts()
                        }
                    } catch (_: Throwable) {
                        // Hidden on some builds; the callback above still covers those.
                    }
                    main.postDelayed(this, DATA_ACTIVITY_POLL_MS)
                }
            }
            main.postDelayed(tick, DATA_ACTIVITY_POLL_MS)
        }

        private const val DATA_ACTIVITY_POLL_MS = 1000L

        private fun startDataActivityListener(context: Context) {
            if (sDataActivityStarted) return
            try {
                val tm = context.getSystemService(TelephonyManager::class.java) ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val executor = context.mainExecutor
                    tm.registerTelephonyCallback(
                        executor,
                        object : TelephonyCallback(),
                            TelephonyCallback.DataActivityListener {
                            override fun onDataActivity(direction: Int) {
                                if (sDataActivity != direction) {
                                    sDataActivity = direction
                                    SystemUiHook.invalidateHosts()
                                }
                            }
                        }
                    )
                    sDataActivityStarted = true
                }
            } catch (_: Throwable) {
            }
        }

        private fun resolvePending(res: Resources?) {
            if (res == null) return
            synchronized(PENDING) {
                if (PENDING.isEmpty()) return
                PENDING.forEach { absorb(res, it) }
                PENDING.clear()
            }
        }

        private fun absorb(res: Resources, resId: Int) {
            // Classification is a pure function of the resource id, and this runs on
            // the hot icon path, so it is cached.
            val code = CLASSIFIED[resId] ?: classify(res, resId).also { CLASSIFIED[resId] = it }
            when {
                code == C_IGNORE || code == C_TYPE -> Unit
                code == C_CLEAR -> sMobileLevel = 0
                code >= C_WIFI_BASE -> sWifiLevel = code - C_WIFI_BASE
                else -> sMobileLevel = code
            }
        }

        private fun classify(res: Resources, resId: Int): Int {
            val code = computeCode(res, resId)
            CLASSIFIED[resId] = code
            return code
        }

        private fun computeCode(res: Resources, resId: Int): Int {
            val name = try {
                res.getResourceEntryName(resId)
            } catch (_: Throwable) {
                return C_IGNORE
            } ?: return C_IGNORE
            if (name.contains("activity_inout")) {
                sDataActivity = 3
            } else if (name.contains("activity_in")) {
                sDataActivity = 1
            } else if (name.contains("activity_out")) {
                sDataActivity = 2
            }

            // A network-type icon is not a level, but it is the reading the glyph draws when it owns the label - so it is sampled here rather than from a second hook.
            typeOfName(name)?.let { type ->
                setMobileType(type)
                return C_TYPE
            }

            val wifi = name.startsWith("stat_sys_wifi_signal") ||
                    (name.startsWith("stat_sys_wifi2") && name.contains("_signal_"))
            if (!wifi && !name.startsWith("stat_sys_signal")) return C_IGNORE

            val value = parseLevel(name)
            if (value < 0) {
                // Decoration rather than a level change: keep the last level.
                return if (name == "stat_sys_signal_null" || name == "stat_sys_signal_flightmode") {
                    C_CLEAR
                } else {
                    C_IGNORE
                }
            }
            return if (wifi) C_WIFI_BASE + value else value
        }

        /**
         * The level an icon name carries, normalised to 0..4.
         *
         * MagicOS has two families on this ROM: `stat_sys_signal_N` (four bars) and
         * `stat_sys_signal_five_N[_small|_fully]` (five bars, the shape the stock bar
         * draws on a 5G phone). The glyph has four dots, so a five-bar level is scaled
         * rather than truncated - a full five bars must still read as full.
         */
        private fun parseLevel(name: String): Int {
            val parts = name.split("_")
            for (i in 0 until parts.size - 1) {
                if (parts[i] != "signal") continue
                val five = parts[i + 1] == "five"
                val raw = when {
                    five -> parts.getOrNull(i + 2)
                    else -> parts[i + 1]
                }
                if (raw == null || raw.length != 1 || raw[0] !in '0'..'9') return -1
                val max = if (five) 5 else 4
                val value = raw[0] - '0'
                if (value > max) return -1
                return if (max == 4) value else Math.round(value * 4f / max)
            }
            return -1
        }

        /**
         * The network type an icon name names, or `null` when it names none.
         *
         * MagicOS' own `MobileMappings` picks `stat_sys_data_connected_*` for the
         * connected state and `stat_sys_data_fully_connected_*` for the
         * fully-connected one; both families carry the same suffixes, so one table
         * covers them.
         */
        @JvmStatic
        fun typeOfName(name: String): String? {
            if (!name.startsWith("stat_sys_data_")) return null
            if (name.contains("disabled")) return ""
            // Roaming is drawn as its own marker; the type behind it is unchanged.
            if (name.contains("roam")) return null
            return when {
                name.contains("_5ga") -> "5GA"
                name.contains("_5point5g") -> "5.5G"
                name.contains("_4point5g") -> "4.5G"
                name.contains("_5g_plus") || name.contains("_5gplus") -> "5G+"
                name.contains("_5g") -> "5G"
                name.contains("_4gplus") || name.contains("_4g_plus") -> "4G+"
                name.contains("_4g") -> "4G"
                name.contains("_3gplus") || name.contains("_3g_plus") -> "3G+"
                name.contains("_3g") -> "3G"
                name.contains("_2g") -> "2G"
                name.contains("_hplus") -> "H+"
                name.endsWith("_h") -> "H"
                name.endsWith("_e") -> "E"
                name.endsWith("_g") || name.contains("_g_for_gsm_gprs") -> "G"
                name.contains("_1x") || name.contains("_cdma") -> "1X"
                else -> null
            }
        }
    }
}
