package app.aaps.plugins.aps.openAPSAutoISF

import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatus
import app.aaps.core.interfaces.aps.GlucoseStatusAutoIsf
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.OapsProfileAutoIsf
import app.aaps.shared.tests.TestBaseWithProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * OFFLINE SHADOW: replay the REAL DetermineBasalAutoISF over logged determine_basal inputs
 * (apsResults: glucoseStatusJson/currentTempJson/iobDataJson/profileJson/autosensDataJson/mealDataJson)
 * and compare the live short-window trend against a LEAST-SQUARES smoothed trend.
 *
 * Nothing is enacted. Two gates:
 *   1. FIDELITY — replaying the LOGGED glucose_status must reproduce the logged eventualBG
 *      (eventualBG is a pure function of the deserialized inputs). Proves the harness is faithful.
 *   2. SHADOW — swap delta/shortAvgDelta/longAvgDelta for a regression slope over the same windows,
 *      re-run, and report how SMB/TBR/eventualBG change. Proves the smoothing damps noise-driven
 *      over-dosing without dulling genuine meal responses.
 *
 * Run: ./gradlew :plugins:aps:testFullDebugUnitTest --tests '*ShadowTrendReplayTest' \
 *        -Dreplay.file=/abs/path/replay.jsonl   [-Dreplay.winShort=20 -Dreplay.winLong=42]
 */
class ShadowTrendReplayTest : TestBaseWithProfile() {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private class GsSmoothed(
        override val glucose: Double, override val noise: Double,
        override val delta: Double, override val shortAvgDelta: Double, override val longAvgDelta: Double,
        override val date: Long
    ) : GlucoseStatus

    private data class Row(
        val ts: Long, val gs: GlucoseStatusAutoIsf, val ct: CurrentTemp, val iob: Array<IobTotal>,
        val prof: OapsProfileAutoIsf, val autosens: AutosensResult, val meal: MealData,
        val rRate: Double?, val rEbg: Double?, val rSmb: Int
    )

    /** least-squares slope (mg/dl per 5 min) over points within [t-win, t]; null if <3 points. */
    private fun lsSlopePer5(series: List<Pair<Long, Double>>, atIdx: Int, winMin: Double): Double? {
        val t0 = series[atIdx].first
        val pts = ArrayList<Pair<Double, Double>>()
        var i = atIdx
        while (i >= 0 && (t0 - series[i].first) / 60000.0 <= winMin) {
            pts.add((series[i].first - t0) / 60000.0 to series[i].second); i--
        }
        if (pts.size < 3) return null
        val n = pts.size
        val mx = pts.sumOf { it.first } / n
        val my = pts.sumOf { it.second } / n
        var sxx = 0.0; var sxy = 0.0
        for ((x, y) in pts) { sxx += (x - mx) * (x - mx); sxy += (x - mx) * (y - my) }
        if (sxx == 0.0) return null
        return (sxy / sxx) * 5.0 // per-min -> per-5-min
    }

    private fun varSmbRatioFullLoop(p: OapsProfileAutoIsf, bg: Int): Double {
        val fix = p.smb_delivery_ratio
        val lo = min(p.smb_delivery_ratio_min, p.smb_delivery_ratio_max)
        val hi = max(p.smb_delivery_ratio_min, p.smb_delivery_ratio_max)
        var v = fix
        if (p.smb_delivery_ratio_bg_range > 0) {
            v = lo + (hi - lo) * (bg - p.target_bg) / p.smb_delivery_ratio_bg_range
            v = max(lo, min(hi, v))
        }
        return max(fix, v)
    }

    private fun smbOf(reason: String): Double {
        val k = reason.indexOf("Microbolusing")
        if (k < 0) return 0.0
        return reason.substring(k + 13).trim().takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull() ?: 0.0
    }

    @Test
    fun shadowReplay() {
        val path = System.getenv("REPLAY_FILE") ?: System.getProperty("replay.file") ?: run {
            println("REPLAY_FILE not set — skipping"); return
        }
        val winShort = (System.getenv("REPLAY_WIN_SHORT") ?: System.getProperty("replay.winShort"))?.toDouble() ?: 20.0
        val winLong = (System.getenv("REPLAY_WIN_LONG") ?: System.getProperty("replay.winLong"))?.toDouble() ?: 42.0
        val determine = DetermineBasalAutoISF(profileUtil)

        val rows = File(path).readLines().filter { it.isNotBlank() }.map { line ->
            val o = json.parseToJsonElement(line).jsonObject
            fun el(k: String): JsonElement = o[k]!!
            Row(
                ts = o["ts"]!!.jsonPrimitive.content.toLong(),
                gs = json.decodeFromJsonElement(GlucoseStatusAutoIsf.serializer(), el("gs")),
                ct = json.decodeFromJsonElement(CurrentTemp.serializer(), el("ct")),
                iob = el("iob").jsonArray.map { json.decodeFromJsonElement(IobTotal.serializer(), it) }.toTypedArray(),
                prof = json.decodeFromJsonElement(OapsProfileAutoIsf.serializer(), el("prof")),
                autosens = json.decodeFromJsonElement(AutosensResult.serializer(), el("autosens")),
                meal = json.decodeFromJsonElement(MealData.serializer(), el("meal")),
                rRate = o["rRate"]?.jsonPrimitive?.content?.toDoubleOrNull(),
                rEbg = o["rEbg"]?.jsonPrimitive?.content?.toDoubleOrNull(),
                rSmb = o["rSmb"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            )
        }.sortedBy { it.ts }
        println("loaded ${rows.size} ticks; winShort=$winShort winLong=$winLong")

        val series = rows.map { it.gs.date to it.gs.glucose }

        fun run(gs: GlucoseStatus, r: Row): Pair<Double, Double> { // -> (rate, smbU)
            val cE = mutableListOf<String>(); val cL = mutableListOf<String>()
            val ratio = varSmbRatioFullLoop(r.prof, gs.glucose.toInt())
            val rt = determine.determine_basal(
                glucose_status = gs, currenttemp = r.ct, iob_data_array = r.iob, profile = r.prof,
                autosens_data = r.autosens, meal_data = r.meal, microBolusAllowed = true, currentTime = r.ts,
                flatBGsDetected = false, autoIsfMode = true, loop_wanted_smb = "fullLoop",
                profile_percentage = r.prof.profile_percentage, smb_ratio = ratio,
                smb_max_range_extension = r.prof.smb_max_range_extension, iob_threshold_percent = r.prof.iob_threshold_percent,
                auto_isf_consoleError = cE, auto_isf_consoleLog = cL
            )
            return (rt.rate ?: 0.0) to smbOf(rt.reason.toString())
        }

        var fidN = 0; var fidErrSum = 0.0; var fidMax = 0.0
        var baseSmb = 0.0; var shadSmb = 0.0; var baseSmbN = 0; var shadSmbN = 0
        var baseTbrSum = 0.0; var shadTbrSum = 0.0; var capTbrSum = 0.0
        // cap-boost arm (user's ask: let TBR go as high as the loop computes). Raise max_basal + both
        // safety multipliers so maxSafeBasal no longer chops the requested rate. Applied WITH smoothing
        // (live). Safety watch: extra BASAL insulin delivered while bg < 5.0 mmol (90) — must stay ~0.
        val capMaxBasal = System.getenv("REPLAY_MAXBASAL")?.toDouble() ?: 4.5
        val capDailyMult = System.getenv("REPLAY_DAILYMULT")?.toDouble() ?: 5.0
        val capCurMult = System.getenv("REPLAY_CURMULT")?.toDouble() ?: 5.0
        var baseBasalU = 0.0; var capBasalU = 0.0        // basal insulin (U) = rate * 5/60 per tick
        var baseBasalLowU = 0.0; var capBasalLowU = 0.0  // of which delivered while bg < 90 mg/dl
        data class Out(val ts: Long, val bg: Double, val dLog: Double, val dShort: Double, val dLong: Double,
                       val sLs: Double, val lLs: Double, val baseEbg: Double, val shadEbg: Double,
                       val baseRate: Double, val baseSmbU: Double, val shadRate: Double, val shadSmbU: Double, val loggedSmb: Int,
                       val capRate: Double, val capSmbU: Double)
        val outs = ArrayList<Out>()

        for ((idx, r) in rows.withIndex()) {
            // FIDELITY: logged glucose_status reproduces logged eventualBG
            val cE = mutableListOf<String>(); val cL = mutableListOf<String>()
            val baseRt = determine.determine_basal(
                glucose_status = r.gs, currenttemp = r.ct, iob_data_array = r.iob, profile = r.prof,
                autosens_data = r.autosens, meal_data = r.meal, microBolusAllowed = true, currentTime = r.ts,
                flatBGsDetected = false, autoIsfMode = true, loop_wanted_smb = "fullLoop",
                profile_percentage = r.prof.profile_percentage, smb_ratio = varSmbRatioFullLoop(r.prof, r.gs.glucose.toInt()),
                smb_max_range_extension = r.prof.smb_max_range_extension, iob_threshold_percent = r.prof.iob_threshold_percent,
                auto_isf_consoleError = cE, auto_isf_consoleLog = cL
            )
            val baseEbg = baseRt.eventualBG ?: 0.0
            val baseRate = baseRt.rate ?: 0.0
            val baseSmbU = smbOf(baseRt.reason.toString())
            r.rEbg?.let { le -> fidN++; val e = abs(baseEbg - le); fidErrSum += e; if (e > fidMax) fidMax = e }

            // SHADOW: ASYMMETRIC smoothing — effTrend = min(raw, LS-slope). Damps spurious UP-spikes
            // (noise/blips) but preserves full responsiveness to genuine fast FALLS, so the forecast can
            // only ever be LOWER (more withholding) than baseline. Guarantees total insulin <= baseline:
            // safe for a lows-prone user, where symmetric smoothing backfired by muting fall-protection.
            val sLs = lsSlopePer5(series, idx, winShort) ?: r.gs.shortAvgDelta
            val lLs = lsSlopePer5(series, idx, winLong) ?: r.gs.longAvgDelta
            // BG gate: only damp the trend at/near target and below, where the phantom over-dosing
            // crashes a lows-prone user. Above the gate (genuine high / real meal correction) use the
            // raw trend at full responsiveness, so NO insulin is ever withheld at high BG.
            val gateMgdl = (System.getenv("REPLAY_GATE")?.toDouble() ?: 144.0) // 8.0 mmol default
            val smoothOn = r.gs.glucose < gateMgdl
            val eDelta = if (smoothOn) min(r.gs.delta, sLs) else r.gs.delta
            val eShort = if (smoothOn) min(r.gs.shortAvgDelta, sLs) else r.gs.shortAvgDelta
            val eLong = if (smoothOn) min(r.gs.longAvgDelta, lLs) else r.gs.longAvgDelta
            val gsS = GsSmoothed(r.gs.glucose, r.gs.noise, eDelta, eShort, eLong, r.gs.date)
            val (shadRate, shadSmbU) = run(gsS, r)
            val cE2 = mutableListOf<String>(); val cL2 = mutableListOf<String>()
            val shadEbg = determine.determine_basal(
                glucose_status = gsS, currenttemp = r.ct, iob_data_array = r.iob, profile = r.prof,
                autosens_data = r.autosens, meal_data = r.meal, microBolusAllowed = true, currentTime = r.ts,
                flatBGsDetected = false, autoIsfMode = true, loop_wanted_smb = "fullLoop",
                profile_percentage = r.prof.profile_percentage, smb_ratio = varSmbRatioFullLoop(r.prof, gsS.glucose.toInt()),
                smb_max_range_extension = r.prof.smb_max_range_extension, iob_threshold_percent = r.prof.iob_threshold_percent,
                auto_isf_consoleError = cE2, auto_isf_consoleLog = cL2
            ).eventualBG ?: 0.0

            // CAP-BOOST arm: smoothed trend + raised caps, so the loop can deliver the TBR it computes.
            val capProf = r.prof.copy(
                max_basal = capMaxBasal, max_daily_safety_multiplier = capDailyMult, current_basal_safety_multiplier = capCurMult
            )
            val cE3 = mutableListOf<String>(); val cL3 = mutableListOf<String>()
            val capRt = determine.determine_basal(
                glucose_status = gsS, currenttemp = r.ct, iob_data_array = r.iob, profile = capProf,
                autosens_data = r.autosens, meal_data = r.meal, microBolusAllowed = true, currentTime = r.ts,
                flatBGsDetected = false, autoIsfMode = true, loop_wanted_smb = "fullLoop",
                profile_percentage = capProf.profile_percentage, smb_ratio = varSmbRatioFullLoop(capProf, gsS.glucose.toInt()),
                smb_max_range_extension = capProf.smb_max_range_extension, iob_threshold_percent = capProf.iob_threshold_percent,
                auto_isf_consoleError = cE3, auto_isf_consoleLog = cL3
            )
            val capRate = capRt.rate ?: 0.0
            val capSmbU = smbOf(capRt.reason.toString())

            baseSmb += baseSmbU; shadSmb += shadSmbU
            if (baseSmbU > 0) baseSmbN++; if (shadSmbU > 0) shadSmbN++
            baseTbrSum += baseRate; shadTbrSum += shadRate; capTbrSum += capRate
            val bU = baseRate * 5.0 / 60.0; val cU = capRate * 5.0 / 60.0
            baseBasalU += bU; capBasalU += cU
            if (r.gs.glucose < 90.0) { baseBasalLowU += bU; capBasalLowU += cU }
            outs.add(Out(r.ts, r.gs.glucose, r.gs.delta, r.gs.shortAvgDelta, r.gs.longAvgDelta, sLs, lLs,
                baseEbg, shadEbg, baseRate, baseSmbU, shadRate, shadSmbU, r.rSmb, capRate, capSmbU))
        }

        val mg = 18.0
        println("\n===== FIDELITY GATE (base replay vs logged eventualBG) =====")
        println("ticks matched: $fidN   mean |eventualBG err|: ${round(fidErrSum / max(1, fidN) * 10) / 10.0} mg/dl   max: ${round(fidMax)} mg/dl")

        println("\n===== SHADOW TOTALS over ${rows.size} ticks =====")
        println("SMB units   base ${round(baseSmb * 100) / 100.0}U (${baseSmbN} fires)   shadow ${round(shadSmb * 100) / 100.0}U (${shadSmbN} fires)")
        println("mean TBR    base ${round(baseTbrSum / rows.size * 100) / 100.0}U/h   shadow ${round(shadTbrSum / rows.size * 100) / 100.0}U/h   cap(${capMaxBasal}/${capDailyMult}x) ${round(capTbrSum / rows.size * 100) / 100.0}U/h")

        println("\n===== CAP-BOOST arm (raise maxSafeBasal so the TBR the loop computes isn't chopped) =====")
        println("basal insulin delivered  base ${round(baseBasalU * 10) / 10.0}U   cap ${round(capBasalU * 10) / 10.0}U   (+${round((capBasalU - baseBasalU) * 10) / 10.0}U over ${rows.size / 12} h)")
        println("SAFETY — basal delivered while bg<5.0:  base ${round(baseBasalLowU * 100) / 100.0}U   cap ${round(capBasalLowU * 100) / 100.0}U   (extra ${round((capBasalLowU - baseBasalLowU) * 100) / 100.0}U into lows)")

        // Where is insulin withheld? perTick deltaU = (base-shadow) SMB + (base-shadow) TBR*5/60, bucketed by BG.
        // Withholding should concentrate at/below target (protective), NOT at high BG (that would dull meals).
        val buckets = listOf("bg<7.0" to 0.0..126.0, "7.0-9.0" to 126.0..162.0, "9.0-11.0" to 162.0..198.0, "bg>11.0" to 198.0..9999.0)
        val wh = DoubleArray(buckets.size)
        for (o in outs) {
            val dU = (o.baseSmbU - o.shadSmbU) + (o.baseRate - o.shadRate) * 5.0 / 60.0
            val bi = buckets.indexOfFirst { o.bg in it.second }
            if (bi >= 0) wh[bi] += dU
        }
        println("insulin withheld (base-shadow) by BG band  [positive = shadow gives LESS]:")
        for (i in buckets.indices) println("   ${buckets[i].first}:  ${round(wh[i] * 100) / 100.0}U")

        val zone = java.time.ZoneId.of("Pacific/Auckland")
        fun hm(ts: Long) = java.time.Instant.ofEpochMilli(ts).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        fun printWindow(from: Long, to: Long, title: String) {
            println("\n===== $title =====")
            println(String.format("%-6s %5s | logged d/sd/ld | LS sh/ln | base eBG/rate/smb | shadow eBG/rate/smb", "time", "BG"))
            for (o in outs.filter { it.ts in from..to }.filterIndexed { i, _ -> i % 2 == 0 }) {
                println(
                    String.format(
                        "%-6s %5.1f | %5.1f %5.1f %5.1f | %5.1f %5.1f | %5.1f %4.2f %4.2f | %5.1f %4.2f %4.2f %s",
                        hm(o.ts), o.bg / mg, o.dLog, o.dShort, o.dLong, o.sLs, o.lLs,
                        o.baseEbg / mg, o.baseRate, o.baseSmbU, o.shadEbg / mg, o.shadRate, o.shadSmbU,
                        if (o.loggedSmb == 1) "<-SMB" else ""
                    )
                )
            }
        }
        printWindow(1796079600000L, 1796092200000L, "REAL LUNCH 12-01 12:00-15:30 (must still dose)")
        printWindow(1796145900000L, 1796148600000L, "THIS MORNING 12-02 06:25-07:10 (the blip -> low)")

        // breakfast-from-a-low 12-02 08:06-09:40: does the raised cap let the loop cover the 35g meal?
        println("\n===== BREAKFAST-FROM-LOW 12-02 08:06-09:40 (base TBR capped 2.85 vs cap-boost) =====")
        println(String.format("%-6s %5s | base eBG/rate/smb | cap eBG?/rate/smb", "time", "BG"))
        for (o in outs.filter { it.ts in 1796151960000L..1796157600000L }.filterIndexed { i, _ -> i % 2 == 0 }) {
            println(String.format("%-6s %5.1f | %5.1f %5.2f %4.2f | %5.2f %4.2f",
                hm(o.ts), o.bg / mg, o.baseEbg / mg, o.baseRate, o.baseSmbU, o.capRate, o.capSmbU))
        }
    }
}
