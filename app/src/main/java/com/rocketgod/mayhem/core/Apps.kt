package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.core.apps.AcarsDecoder
import com.rocketgod.mayhem.core.apps.AcarsPlane
import com.rocketgod.mayhem.core.apps.AcarsPlanes
import com.rocketgod.mayhem.core.apps.AisDecoder
import com.rocketgod.mayhem.core.apps.AprsDecoder
import com.rocketgod.mayhem.core.apps.BleDevice
import com.rocketgod.mayhem.core.apps.BlePos
import com.rocketgod.mayhem.core.apps.BleTracker
import com.rocketgod.mayhem.core.apps.BtleDecoder
import com.rocketgod.mayhem.core.apps.ErtDecoder
import com.rocketgod.mayhem.core.apps.IqRecorder
import com.rocketgod.mayhem.core.apps.MeshDecoder
import com.rocketgod.mayhem.core.apps.MetersProcessor
import com.rocketgod.mayhem.core.apps.PagerDecoder
import com.rocketgod.mayhem.core.apps.SweepProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** The app menu — Mayhem's launcher grid, HackRF-DSP apps only (no games, no PortaPack-hardware apps). */
enum class MayhemApp(val title: String, val blurb: String, val category: String) {
    AUDIO("Audio", "WFM · NFM · AM · SSB", "Receive"),
    HD("HD Radio", "station data · art · traffic", "Receive"),
    FLEET("Dispatch", "P25 · DMR · NXDN · TETRA · Smartnet", "Receive"),
    HAMPLUS("Repeaters", "every repeater and simplex at once", "Receive"),
    PAGER("Pagers", "FLEX · POCSAG", "Receive"),
    LORA("Mesh", "Meshtastic · MeshCore · LoRaWAN", "Receive"),
    ADSB("Flights", "ADS-B · 1090 MHz", "Receive"),
    AIRBAND("Airband", "every tower channel at once", "Receive"),
    UAT("Flight UAT", "UAT 978 · weather · small planes", "Receive"),
    ACARS("Flight Msgs", "ACARS · VDL2 · HFDL", "Receive"),
    MILITARY("Military", "HFGCS · ALE · UHF air", "Receive"),
    // no tile or bar key of its own: the 136.975 band of Flight Messages (see barKey)
    VDL2("Flight Msgs", "VDL Mode 2 · 136.975 MHz", "Receive"),
    // no tile or bar key of its own either: the HF band of Flight Messages
    HFDL("Flight Msgs", "HFDL · HF data link", "Receive"),
    TRAINS("Trains", "EOT · PTC", "Receive"),
    AIS("Ships", "AIS · 162 MHz", "Receive"),
    CELL("Cell", "LTE alerts · cell info", "Receive"),
    DEVICES("Devices", "keys · remotes · TPMS", "Receive"),
    PROTOPIRATE("ProtoPirate", "car key fobs · rolling codes", "Receive"),
    JS8("JS8", "HF chat · groups", "Receive"),
    HAM("Ham Radio", "SSB · CW · repeaters", "Receive"),
    APRS("Ham Map", "APRS · FT8 · JS8", "Receive"),
    CB("CB Radio", "all 40 channels at once", "Receive"),
    GMRS("GMRS", "all 30 channels and MURS at once", "Receive"),
    ERT("Utility Meters", "ERT · R900 · ORION · M-Bus · Gridstream", "Receive"),
    BTLE("Bluetooth", "BLE advertising · 2.4 GHz", "Receive"),
    WLAN("Wi-Fi", "networks · clients · Zigbee", "Receive"),
    SAT("Satellites", "track and decode", "Receive"),
    SATCOM("Satcom", "Inmarsat · EGC · Aero ACARS", "Receive"),
    SONDES("Weather Balloons", "radiosondes · 400–⁠406 MHz", "Receive"),
    ATSC("TV", "ATSC · guide · pictures", "Receive"),
    PROWL("Prowl", "hunts live voice", "Receive"),
    SPECTRUM("Spectrum", "analyzer, zero span", "Analyze"),
    ANALYZER("Analyzer", "bursts to bits", "Analyze"),
    LIVE_EYE("Live Eye", "live eye diagram · I×Q", "Analyze"),
    // the full-duplex pair (a Pluto): the id DOPPLER, not RADAR, as the web's 'doppler', so saved bars and last apps match
    DUPLEX("Antenna", "SWR · filters · cables", "Analyze"),
    DOPPLER("Radar", "motion · micro-Doppler", "Analyze"),
    LOOKING_GLASS("Looking Glass", "wideband sweep", "Analyze"),
    SEARCH("Search", "find active channels", "Analyze"),
    // the bar and the launcher draw the magnifier glyph beside the name, so the name is FQ there (FQ itself shows no title, just the search box)
    FQ("FQ", "frequencies · agencies · places", "Tools"),
    CAPTURE("Capture", "record raw IQ", "Tools"),
    EVILCROW("Evil Crow", "signal gen · capture · scan", "Tools"),
    FLIPPER("Flipper Zero", "sub-GHz radio · USB", "Tools"),
    TRANSMIT("Transmit", "OOK · morse · replay", "Transmit"),
    SIGGEN("Signal Gen", "17 waveforms · live spectrum", "Transmit"),
    TROLL("Troll", "novelty transmitters", "Transmit"),
    SETTINGS("Settings", "theme · about", "Tools");

    companion object {
        /** An app by its saved name; Sub-GHz and TPMS are part of Devices now, so a bookmark, bar or last app saved with
         *  either opens Devices. */
        fun byName(name: String): MayhemApp? = if (name == "SUBGHZ" || name == "TPMS") DEVICES else entries.firstOrNull { it.name == name }
    }

    /**
     * The technical line under the frequency card's header: the protocols and bands this app really works with, in
     * the engineer's words (the picker keeps the friendly name). Spectrum has instrument tiles and its own status
     * line instead of a card, and Settings has no card, so neither shows one.
     */
    val tech: String get() = when (this) {
        AUDIO -> "WFM · NFM · AM · SSB · RDS"
        HD -> "NRSC-5 · IBOC · FM HYBRID"
        FLEET -> "P25 · DMR · NXDN · TETRA · SMARTNET · MPT 1327 · EDACS · LTR"
        PAGER -> "POCSAG · FLEX"
        LORA -> "LORA · MESHTASTIC · MESHCORE · LORAWAN"
        ADSB -> "ADS-B · MODE S · 1090 MHZ"
        AIRBAND -> "AIRBAND · 118–137 MHZ · 225–400 MHZ · AM · EVERY CHANNEL IN THE SPAN"
        UAT -> "UAT · FIS-B · 978 MHZ"
        ACARS -> "ACARS · VHF AIRBAND"
        VDL2 -> "VDL MODE 2 · 136.975 MHZ"
        HFDL -> "HFDL · HF DATA LINK · 2.9–22 MHZ"
        MILITARY -> "HFGCS USB · ALE 2G 8-FSK · UHF AM 225–400 MHZ"
        TRAINS -> "EOT · HOT · PTC 220 MHZ"
        AIS -> "AIS · 161.975 / 162.025 MHZ"
        CELL -> "LTE · SIB · WEA · ETWS"
        DEVICES -> "OOK · FSK · TPMS · Z-WAVE · 315–915 MHZ"
        PROTOPIRATE -> "OOK · 2-FSK · 315 · 433.92 · 434.25 · 434.42 MHZ"
        JS8 -> "JS8 · 8-FSK · HF USB"
        HAM -> "SSB · CW · FM · FT8 · SSTV"
        HAMPLUS -> "FM · DMR · D-STAR · FUSION · P25 · NXDN · M17"
        CB -> "CB · 26.965–27.405 MHZ · AM · FM · SSB"
        GMRS -> "GMRS · FRS · MURS · NFM · CTCSS · DCS"
        APRS -> "APRS · AX.25 · 144.390 MHZ"
        ERT -> "ERT · R900 · ORION · M-BUS · GRIDSTREAM"
        BTLE -> "BLE · ADVERTISING · 2.4 GHZ"
        WLAN -> "802.11A/G/N · 802.15.4 · 2.4 + 5 GHZ"
        SAT -> "SGP4 · DOPPLER · APT · LRPT · AX.25"
        SATCOM -> "INMARSAT · STD-C EGC · AERO · L-BAND"
        SONDES -> "RS41 · DFM · M10 · 400–406 MHZ"
        ATSC -> "ATSC 1.0 · 8VSB · PSIP"
        PROWL -> "NFM · VOICE ACTIVITY HUNT"
        SPECTRUM -> ""
        ANALYZER -> "OOK · FSK · BURST DEMOD"
        LIVE_EYE -> "OOK · ASK · FSK · CLOCK RECOVERY"
        DUPLEX, DOPPLER -> ""
        LOOKING_GLASS -> "WIDEBAND FFT SWEEP"
        SEARCH -> "SQUELCH SCAN · ACTIVITY SEARCH"
        FQ -> ""
        CAPTURE -> "RAW IQ · SIGNED 8-BIT .C8"
        EVILCROW -> "EVIL CROW RF V2 · 2× CC1101 · OOK · 2-FSK · GFSK · MSK · 300–928 MHZ"
        FLIPPER -> "FLIPPER ZERO · 1× CC1101 · OOK PULSES · 300–928 MHZ"
        // ADS-B transmit is in every build (BuildConfig.INCLUDE_TROLL, see TxScreen)
        TRANSMIT -> "OOK · CW · POCSAG · APRS · RTTY" + if (com.rocketgod.mayhem.BuildConfig.INCLUDE_TROLL) " · ADS-B" else ""
        TROLL -> "OOK · FM · CW · .SUB REPLAY"
        SIGGEN -> "CW · AM · FM · OOK · FSK · MSK · GFSK · CHIRP · NOISE"
        SETTINGS -> ""
    }

    /** The tile and bar key this app sits under: VDL2 and HFDL are the second and third bands of Flight Messages. */
    fun barKey(): MayhemApp = if (this == VDL2 || this == HFDL) ACARS else this
}

/** Wires each app to its engine configuration and baseband processor (Mayhem's receiver_model per app). */
object Apps {
    val pagerLog = PacketLog(); val pager = PagerDecoder(pagerLog)
    val hunter = com.rocketgod.mayhem.core.pager.PagerHunter()
    /** The pager app's mode: false = the single tuned-channel decoder, true = the multi-channel span hunter. */
    private val _pagerMulti = MutableStateFlow(true)
    val pagerMulti: StateFlow<Boolean> = _pagerMulti.asStateFlow()
    fun setPagerMulti(on: Boolean) {
        if (_pagerMulti.value == on) return
        _pagerMulti.value = on
        // the mode is switched from Settings now, opened over the pager: reconfigure it underneath, don't leave Settings
        if (_current.value == MayhemApp.PAGER || (_current.value == MayhemApp.SETTINGS && under == MayhemApp.PAGER)) startPager()
    }
    private fun startPager() {
        val r = SdrEngine.IQ_RATE
        if (_pagerMulti.value) {
            // the hunter decodes every carrier in view: where the radio can take 3.84 Msps the span covers the whole
            // US pager band (929.0-932.0 MHz) from its middle, instead of half of it at 2 Msps
            if (Radio.canSample(Radio.limits, 3_840_000)) SdrEngine.configure(SdrEngine.Mode.NONE, 930_500_000L, 3_840_000, 32, 40, true, hunter)
            else SdrEngine.configure(SdrEngine.Mode.NONE, 929_612_500L, r, 32, 40, true, hunter)
            com.rocketgod.mayhem.core.pager.PagerEngine.start()
        } else {
            com.rocketgod.mayhem.core.pager.PagerEngine.stop()
            // one channel: the radio sits pagerShift above it, clear of its spike, as AIS and APRS do
            val s = pagerShift()
            SdrEngine.configure(SdrEngine.Mode.NFM, 929_612_500L + s, r, 32, 32, false, pager); SdrEngine.setOffset(-s.toInt())
        }
    }
    /** One-channel Pagers: how far above the channel the radio sits (the dial shift, bounded by the pager's span). */
    fun pagerShift(): Long = DialShift.shift(SdrEngine.IQ_RATE, DialShift.bw(SdrEngine.Mode.NFM))
    /** AIS and APRS: how far above the channel the radio sits, clear of the DC spike at the center of the span. */
    const val NARROW_SHIFT = 250_000L
    /** A HackRF reads a 20 MHz LTE carrier at this rate (the Cell decoder resamples it to 30.72 MS/s). */
    const val CELL_WIDE_RATE = 20_000_000
    val aisLog = PacketLog(); val ais = AisDecoder(aisLog)
    val aprsLog = PacketLog(); val aprs = AprsDecoder(aprsLog)
    /** Meters: ERT and the mesh networks on the same samples, into one log (the app keeps ERT's name in settings). */
    val metersLog = PacketLog(); val ert = ErtDecoder(metersLog); val mesh = MeshDecoder(metersLog)
    val meters = MetersProcessor(ert, mesh)
    /** LoRa: Meshtastic, MeshCore, LoRaWAN and any other LoRa across one wide span. */
    val loraLog = PacketLog(com.rocketgod.mayhem.core.lora.LoraHistory.MAX_LOG); val lora = com.rocketgod.mayhem.core.lora.LoraHub(loraLog)
    val btleLog = PacketLog(); val btle = BtleDecoder(btleLog)
    /** BLE RX's devices: one per advertiser, fed the whole PDU of every good packet. Read through [bleDevices]. */
    private val bleTracker = BleTracker()
    private val _bleTick = MutableStateFlow(0L)
    /** Bumped with each advertisement, so the screen knows to look again. */
    val bleTick: StateFlow<Long> = _bleTick.asStateFlow()
    /** Where you are, for the tracker alert's 500 m rule: only a fix the app already has (location already allowed). */
    @Volatile var blePos: BlePos? = null
    /** The devices as of now (copies, safe to read while packets keep arriving): alerted first, then first heard. */
    fun bleDevices(): List<BleDevice> = synchronized(bleTracker) { bleTracker.list().map { it.snapshot() } }
    fun bleClear() { synchronized(bleTracker) { bleTracker.clear() }; btleLog.clear(); _bleTick.value++ }
    val acarsLog = PacketLog(); val acars = AcarsDecoder(acarsLog)
    /** ACARS's aircraft: every decoded line grouped by registration (else flight). Read through [acarsPlaneList]. */
    private val acarsPlanes = AcarsPlanes()
    private val _acarsTick = MutableStateFlow(0L)
    val acarsTick: StateFlow<Long> = _acarsTick.asStateFlow()
    fun acarsPlaneList(): List<AcarsPlane> = synchronized(acarsPlanes) { acarsPlanes.list().map { it.snapshot() } }
    fun acarsClear() { synchronized(acarsPlanes) { acarsPlanes.clear(); acarsStats.clear() }; acarsLog.clear(); _acarsTick.value++ }
    /** Messages a minute, by channel, kind and airline (ACARS's STATS view). */
    private val acarsStats = com.rocketgod.mayhem.core.apps.AcarsStats()
    fun acarsStatsSnap(): com.rocketgod.mayhem.core.apps.AcarsStats = synchronized(acarsPlanes) { acarsStats.snapshot() }
    /** An airport by ICAO ident from the bundled list (once it has loaded), for the message readers and the map. */
    val airportLookup: com.rocketgod.mayhem.core.apps.AirportLookup = { id ->
        com.rocketgod.mayhem.core.uat.Airports[id]?.let { com.rocketgod.mayhem.core.apps.AcarsAirport(id, it.lat, it.lon, it.name) }
    }
    private fun countMsg(stats: com.rocketgod.mayhem.core.apps.AcarsStats, m: com.rocketgod.mayhem.core.apps.AcarsMsg, p: AcarsPlane?) {
        if (m.label == "SQ") return
        val kind = com.rocketgod.mayhem.core.apps.msgInsight(m).kind
        stats.add(m.ms, m.mhz, kind, com.rocketgod.mayhem.core.apps.airlineOf(p?.flight ?: m.flight), p?.key ?: "")
    }
    /** VDL2: VDL Mode 2 on every channel from 136.10 to 136.975; its ACARS messages grouped like ACARS's, apart from them. */
    val vdl2Log = PacketLog(); val vdl2 = com.rocketgod.mayhem.core.apps.Vdl2Decoder(vdl2Log)
    private val vdl2Planes = AcarsPlanes()
    private val _vdl2Tick = MutableStateFlow(0L)
    val vdl2Tick: StateFlow<Long> = _vdl2Tick.asStateFlow()
    fun vdl2PlaneList(): List<AcarsPlane> = synchronized(vdl2Planes) { vdl2Planes.list().map { it.snapshot() } }
    fun vdl2Clear() { synchronized(vdl2Planes) { vdl2Planes.clear(); vdl2Stats.clear(); vdl2Tracker.clear() }; vdl2Log.clear(); _vdl2Tick.value++ }
    private val vdl2Stats = com.rocketgod.mayhem.core.apps.AcarsStats()
    /** VDL2's every aircraft and ground station, by their AVLC addresses (ACARS or not). Guarded by vdl2Planes. */
    private val vdl2Tracker = com.rocketgod.mayhem.core.apps.Vdl2Tracker(airportLookup)
    fun vdl2StatsSnap(): com.rocketgod.mayhem.core.apps.AcarsStats = synchronized(vdl2Planes) { vdl2Stats.snapshot() }
    fun vdl2Aircraft(): List<com.rocketgod.mayhem.core.apps.VdlAircraft> = synchronized(vdl2Planes) { vdl2Tracker.list().map { it.snapshot() } }
    fun vdl2Stations(): List<com.rocketgod.mayhem.core.apps.VdlStation> = synchronized(vdl2Planes) { vdl2Tracker.stationList().map { it.snapshot() } }
    fun vdl2Chans(): Map<Long, Int> = synchronized(vdl2Planes) { LinkedHashMap(vdl2Tracker.chans) }
    /** HFDL: the HF band's ACARS messages grouped like ACARS's, apart from the other bands (the decoder and its plan are [Hfdl]). */
    private val hfdlPlanes = AcarsPlanes()
    private val hfdlStats = com.rocketgod.mayhem.core.apps.AcarsStats()
    private val _hfdlTick = MutableStateFlow(0L)
    val hfdlTick: StateFlow<Long> = _hfdlTick.asStateFlow()
    fun hfdlPlaneList(): List<AcarsPlane> = synchronized(hfdlPlanes) { hfdlPlanes.list().map { it.snapshot() } }
    fun hfdlStatsSnap(): com.rocketgod.mayhem.core.apps.AcarsStats = synchronized(hfdlPlanes) { hfdlStats.snapshot() }
    fun hfdlClear() { synchronized(hfdlPlanes) { hfdlPlanes.clear(); hfdlStats.clear() }; Hfdl.log.clear(); Hfdl.clear(); _hfdlTick.value++ }
    /** An aircraft ADS-B should open on (ACARS's ADS-B button): ADS-B keeps what it has heard instead of starting clean. */
    @Volatile var adsbPick: String? = null
    init {
        btle.onAdv = { pdu, db, ch ->
            val a = com.rocketgod.mayhem.core.apps.parseAdv(pdu, db, ch)
            if (a != null) { synchronized(bleTracker) { bleTracker.add(a, System.currentTimeMillis(), blePos) }; _bleTick.value++ }
        }
        acarsLog.onAdd = { line ->
            val m = com.rocketgod.mayhem.core.apps.parseAcarsLine(line, System.currentTimeMillis())
            if (m != null) { synchronized(acarsPlanes) { val p = acarsPlanes.add(m); countMsg(acarsStats, m, p) }; _acarsTick.value++ }
        }
        vdl2Log.onAdd = { line ->
            val m = com.rocketgod.mayhem.core.apps.parseAcarsLine(line, System.currentTimeMillis())
            if (m != null) { synchronized(vdl2Planes) { val p = vdl2Planes.add(m); countMsg(vdl2Stats, m, p) }; _vdl2Tick.value++ }
        }
        Hfdl.log.onAdd = { line ->
            val m = com.rocketgod.mayhem.core.apps.parseAcarsLine(line, System.currentTimeMillis())
            if (m != null) { synchronized(hfdlPlanes) { val p = hfdlPlanes.add(m); countMsg(hfdlStats, m, p) }; _hfdlTick.value++ }
        }
        // every frame, ACARS or not: the aircraft and ground stations by address (the decoder's lines are unchanged)
        vdl2.onFrame = { f -> synchronized(vdl2Planes) { vdl2Tracker.add(f, System.currentTimeMillis()) }; _vdl2Tick.value++ }
    }
    /** Trains: end-of-train / head-of-train telemetry, or the PTC network; BOTH takes turns between them. */
    val trainsLog = PacketLog(); val trains = com.rocketgod.mayhem.core.trains.TrainsProcessor(trainsLog)
    // it opens on BOTH, starting where the traffic is: PTC beacons every few seconds, a rear unit only with a train
    private val _trainsBand = MutableStateFlow(com.rocketgod.mayhem.core.trains.TrainsProcessor.Band.PTC)
    val trainsBand: StateFlow<com.rocketgod.mayhem.core.trains.TrainsProcessor.Band> = _trainsBand.asStateFlow()
    private val _trainsAuto = MutableStateFlow(true)
    val trainsAuto: StateFlow<Boolean> = _trainsAuto.asStateFlow()
    fun setTrainsBand(b: com.rocketgod.mayhem.core.trains.TrainsProcessor.Band, keepAuto: Boolean = false) {
        if (!keepAuto) _trainsAuto.value = false
        _trainsBand.value = b
        if (playing() == MayhemApp.TRAINS) startTrains()
    }
    /** The apps whose waterfall can be put away (the button on the waterfall's corner): the choice, once made. */
    private val _waterfalls = MutableStateFlow<Map<MayhemApp, Boolean>>(emptyMap())
    val waterfalls: StateFlow<Map<MayhemApp, Boolean>> = _waterfalls.asStateFlow()
    fun setWaterfall(app: MayhemApp, on: Boolean) { _waterfalls.value = _waterfalls.value + (app to on) }
    fun setTrainsAuto() { _trainsAuto.value = true; if (playing() == MayhemApp.TRAINS) startTrains() }
    private fun startTrains() {
        val t = com.rocketgod.mayhem.core.trains.TrainsProcessor
        val b = _trainsBand.value
        trains.band = b
        trains.centerOf = { SdrEngine.freqHz.value }
        // as wide as the band needs where the radio can (both EOT channels, or all of 216-222.5 MHz); else the channels
        // heard most, from 2 MHz
        if (b == com.rocketgod.mayhem.core.trains.TrainsProcessor.Band.EOT) {
            if (Radio.canSample(Radio.limits, t.EOT_RATE)) SdrEngine.configure(SdrEngine.Mode.NONE, t.EOT_CENTER, t.EOT_RATE, 32, 40, true, trains)
            else SdrEngine.configure(SdrEngine.Mode.NONE, t.EOT_NARROW, 2_000_000, 32, 40, true, trains)
        } else {
            if (Radio.canSample(Radio.limits, t.PTC_RATE)) SdrEngine.configure(SdrEngine.Mode.NONE, t.PTC_CENTER, t.PTC_RATE, 32, 40, true, trains)
            else SdrEngine.configure(SdrEngine.Mode.NONE, t.PTC_NARROW, 2_000_000, 32, 40, true, trains)
        }
    }
    /** Satcom: Inmarsat on L-band, the NCS's EGC broadcasts to ships or an Aero P-channel's ACARS to aircraft. Aero's
     *  ACARS also goes into Flight Msgs, marked as heard from a satellite. */
    val satcomLog = PacketLog(); val satcom = com.rocketgod.mayhem.core.sat.SatcomProcessor(satcomLog)
    /** The span sits this far below the channel: the DC spike is never on it, and a carrier tapped nearby needs no retune. */
    const val SATCOM_SHIFT = 300_000L
    private val _satcomMode = MutableStateFlow(com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode.EGC)
    val satcomMode: StateFlow<com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode> = _satcomMode.asStateFlow()
    @Volatile private var satcomEgcHz = com.rocketgod.mayhem.core.sat.Stdc.NCS_CHANNELS[0].second
    @Volatile private var satcomAeroHz = 1_545_075_000L
    fun setSatcomMode(m: com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode) {
        if (m == _satcomMode.value) return
        noteSatcomHz()
        _satcomMode.value = m
        if (playing() == MayhemApp.SATCOM) startSatcom()
    }
    /** Tune the Satcom channel: inside the span through the offset, else the radio moves with the channel SATCOM_SHIFT above it. */
    fun satcomTune(hz: Long) {
        if (_satcomMode.value == com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode.EGC) satcomEgcHz = hz else satcomAeroHz = hz
        if (playing() == MayhemApp.SATCOM) startSatcom()
    }
    private fun noteSatcomHz() {
        if (playing() != MayhemApp.SATCOM) return
        val ch = SdrEngine.channelHz()
        if (_satcomMode.value == com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode.EGC) satcomEgcHz = ch else satcomAeroHz = ch
    }
    fun satcomClear() { satcom.clear() }
    private fun startSatcom() {
        val m = _satcomMode.value
        val hz = if (m == com.rocketgod.mayhem.core.sat.SatcomProcessor.Mode.EGC) satcomEgcHz else satcomAeroHz
        satcom.setMode(m)
        satcom.centerOf = { SdrEngine.freqHz.value }; satcom.channelOf = { SdrEngine.channelHz() }
        satcom.onNote = { com.rocketgod.mayhem.Diag.log(it) }
        satcom.onAcars = { acarsLog.add(it) }
        SdrEngine.configure(SdrEngine.Mode.NONE, hz - SATCOM_SHIFT, 2_000_000, 40, 40, true, satcom)
        SdrEngine.setOffset(SATCOM_SHIFT.toInt())
    }
    /** Dispatch: P25, DMR, TETRA and NXDN trunked systems and their calls, every carrier in the span at once. */
    val fleetLog = PacketLog(); val fleet = com.rocketgod.mayhem.core.fleet.FleetProcessor(fleetLog)
    /** AUTO, or the band ids picked from [com.rocketgod.mayhem.core.fleet.FleetProcessor.BANDS], comma-separated (web: loadFleetBands). */
    private val _fleetBand = MutableStateFlow("AUTO")
    val fleetBand: StateFlow<String> = _fleetBand.asStateFlow()
    private val _fleetSpan = MutableStateFlow(8_000_000)
    val fleetSpan: StateFlow<Int> = _fleetSpan.asStateFlow()
    /** The scan: the centers it steps through, the one tuned, when it moves on, and whether something holds it there. */
    val fleetScan: StateFlow<Dispatch.Scan> get() = Dispatch.scan
    /** The sample rate Dispatch asks for: the chosen span where the radio takes it, else as wide as it goes up to 2.4 MHz. */
    fun fleetRate(): Int {
        val want = _fleetSpan.value
        if (Radio.canSample(Radio.limits, want)) return want
        return if (Radio.canSample(Radio.limits, 2_400_000)) 2_400_000 else 2_000_000
    }
    /** The listener's own scan ranges (up to eight), scanned with the bands (web: fleetCustom). */
    private val _fleetCustom = MutableStateFlow<List<com.rocketgod.mayhem.core.fleet.FleetBand>>(emptyList())
    val fleetCustom: StateFlow<List<com.rocketgod.mayhem.core.fleet.FleetBand>> = _fleetCustom.asStateFlow()
    /** ONE FREQ: one frequency pinned to one protocol, or null (web: fleetUi.force). */
    private val _fleetForce = MutableStateFlow<com.rocketgod.mayhem.core.fleet.ForceProto?>(null)
    val fleetForce: StateFlow<com.rocketgod.mayhem.core.fleet.ForceProto?> = _fleetForce.asStateFlow()
    /** The built-in bands and the listener's ranges, in that order. */
    fun fleetBandList(): List<com.rocketgod.mayhem.core.fleet.FleetBand> = com.rocketgod.mayhem.core.fleet.FleetProcessor.BANDS + _fleetCustom.value
    /** One frequency pinned: that is the only window, so the scan holds there. */
    fun fleetWindows(): List<com.rocketgod.mayhem.core.fleet.FleetProcessor.Window> {
        val f = _fleetForce.value
        if (f != null) return listOf(com.rocketgod.mayhem.core.fleet.FleetProcessor.Window("FORCE", f.hz))
        return com.rocketgod.mayhem.core.fleet.FleetProcessor.windows(_fleetBand.value, fleetRate(), _fleetCustom.value)
    }
    fun fleetPicked(): List<String> = _fleetBand.value.let { if (it == "AUTO") emptyList() else it.split(',') }
    /** Adds or drops scan ranges: kept, a picked range that was dropped falls out of the selection, and the scan starts over. */
    fun setFleetCustom(list: List<com.rocketgod.mayhem.core.fleet.FleetBand>) {
        _fleetCustom.value = list.take(com.rocketgod.mayhem.core.fleet.FleetCustom.MAX)
        runCatching { cellPrefs?.edit()?.putString("fleet.custom", com.rocketgod.mayhem.core.fleet.FleetCustom.toJson(_fleetCustom.value))?.apply() }
        if (_fleetBand.value != "AUTO") {
            val ids = fleetBandList().map { it.id }.toSet(); val keep = fleetPicked().filter { it in ids }
            _fleetBand.value = if (keep.isEmpty()) "AUTO" else keep.joinToString(",")
            runCatching { cellPrefs?.edit()?.putString("fleetBands", if (keep.isEmpty()) "" else _fleetBand.value)?.apply() }
        }
        if (playing() == MayhemApp.FLEET) Dispatch.rewindow(fleetWindows())
    }
    /** Pins one frequency to one protocol, or back to the scan with null. */
    fun setFleetForce(f: com.rocketgod.mayhem.core.fleet.ForceProto?) {
        _fleetForce.value = f
        runCatching { cellPrefs?.edit()?.apply { if (f == null) remove("fleet.force") else putString("fleet.force", com.rocketgod.mayhem.core.fleet.FleetCustom.forceToJson(f)) }?.apply() }
        Dispatch.forceChanged()
        if (playing() == MayhemApp.FLEET) Dispatch.restart(fleetWindows())
    }
    /** AUTO clears the picks; a band toggles in or out, in the bands' own order. Kept between visits. */
    fun setFleetBand(b: String) {
        // tapping a band leaves the one-frequency pin and goes back to scanning
        if (_fleetForce.value != null) { _fleetForce.value = null; runCatching { cellPrefs?.edit()?.remove("fleet.force")?.apply() }; Dispatch.forceChanged() }
        val picked = fleetPicked().toMutableSet()
        if (b == "AUTO") picked.clear() else if (!picked.remove(b)) picked.add(b)
        val ids = fleetBandList().map { it.id }.filter { it in picked }
        _fleetBand.value = if (ids.isEmpty()) "AUTO" else ids.joinToString(",")
        runCatching { cellPrefs?.edit()?.putString("fleetBands", if (ids.isEmpty()) "" else _fleetBand.value)?.apply() }
        if (playing() == MayhemApp.FLEET) Dispatch.restart(fleetWindows())
    }
    fun setFleetSpan(r: Int) {
        _fleetSpan.value = r
        if (playing() != MayhemApp.FLEET) return
        SdrEngine.setRate(fleetRate()); Dispatch.restart(fleetWindows())
    }
    /** The receiver's own position, for the DMR unit reports. */
    fun fleetRef(p: Pair<Double, Double>?) { if (p != null) fleet.setRef(p.first, p.second) }
    /** One step of the scan, every half second while the screen is up ([Dispatch.tick]). */
    fun fleetTick(now: Long) { if (playing() == MayhemApp.FLEET) Dispatch.tick(now) }
    private fun startFleet() {
        fleet.centerOf = { SdrEngine.freqHz.value }
        fleetRef(Geo.fix.value ?: Geo.lastKnownPos() ?: Geo.zoneGuess())
        val w = fleetWindows()
        SdrEngine.configure(SdrEngine.Mode.NONE, w[0].hz, fleetRate(), 32, 40, true, Dispatch.WithSpeaker(fleet))
        Dispatch.open(w, fleetRate(), true)
    }
    /** Cell: LTE system information and emergency alerts (SI-RNTI only). What it heard is kept in [cellFile]. */
    val cellLog = PacketLog(); val cell = com.rocketgod.mayhem.core.cell.CellProcessor(cellLog)
    @Volatile var cellFile: File? = null
    /** AUTO or one band id from [com.rocketgod.mayhem.core.cell.CELL_BANDS]. */
    private val _cellBand = MutableStateFlow("AUTO")
    private var cellPrefs: android.content.SharedPreferences? = null
    /** The band plan AUTO sweeps (see [com.rocketgod.mayhem.core.cell.cellRegion]): picked before, else from the time zone. */
    private val _cellRegion = MutableStateFlow("AMERICAS")
    val cellRegion: StateFlow<String> = _cellRegion.asStateFlow()
    fun setCellRegion(r: String, byHand: Boolean = true) {
        val v = if (r == "INTL") "INTL" else "AMERICAS"
        if (byHand) runCatching { cellPrefs?.edit()?.putString("cellRegion", v)?.apply() }
        if (v == _cellRegion.value) return
        com.rocketgod.mayhem.core.cell.cellRegion = v; _cellRegion.value = v
        setCellBand("AUTO")
    }
    /** The region picked by hand, else where you are, else the time zone's guess. */
    private fun cellWantRegion(): String = cellPrefs?.getString("cellRegion", null)
        ?: (Geo.fix.value ?: Geo.lastKnownPos())?.let { com.rocketgod.mayhem.core.cell.cellRegionAt(it.first, it.second) }
        ?: com.rocketgod.mayhem.core.cell.guessCellRegion()
    /** A position came in (or Cell opened): follow it unless a region was picked by hand. */
    fun cellRegionFromFix() { val r = cellWantRegion(); if (r != _cellRegion.value) setCellRegion(r, byHand = false) }
    val cellBand: StateFlow<String> = _cellBand.asStateFlow()
    /** The scan: survey a band in windows, visit each carrier found, dwell for its SI cycle; or stay on one carrier. */
    data class CellScan(val phase: String = "survey", val bandIdx: Int = 0, val windows: List<Long> = emptyList(), val wi: Int = 0,
                        val cands: List<com.rocketgod.mayhem.core.cell.CarrierGuess> = emptyList(), val ci: Int = 0, val until: Long = 0, val tunedMs: Long = 0, val stayHz: Long = 0)
    private val _cellScan = MutableStateFlow(CellScan())
    val cellScan: StateFlow<CellScan> = _cellScan.asStateFlow()
    private var cellProfile: com.rocketgod.mayhem.core.cell.Profile? = null
    @Volatile private var cellRestored = false
    @Volatile private var cellSaved = -1
    private var cellSaver: java.util.Timer? = null
    fun cellRtl() = Radio.kind.value == Radio.Kind.RTLSDR
    /** 15.36 MS/s holds a whole 10 or 15 MHz carrier; a radio that can't sample it gets the central 1.08 MHz at 1.92. */
    fun cellRate(): Int = if (Radio.canSample(Radio.limits, 15_360_000)) 15_360_000 else 1_920_000
    /** A 20 MHz carrier (100 RBs) does not fit 15.36 MS/s: on a HackRF it is read at 20 MS/s, which the decoder resamples to 30.72 MS/s. */
    fun cellRateFor(hz: Long): Int =
        if (Radio.kind.value == Radio.Kind.HACKRF && Radio.canSample(Radio.limits, CELL_WIDE_RATE) && cell.snap.value?.cells.orEmpty().any { it.hz == hz && it.nrb > 75 }) CELL_WIDE_RATE else cellRate()
    /** The bands the scan walks: every one the radio tunes on AUTO, else the one chosen. */
    fun cellBands(): List<com.rocketgod.mayhem.core.cell.BandPreset> {
        val all = com.rocketgod.mayhem.core.cell.CELL_BANDS
        if (_cellBand.value != "AUTO") return all.filter { it.id == _cellBand.value }
        return all.filter { it.lo >= Radio.limits.minHz && it.hi <= Radio.limits.maxHz }.ifEmpty { all }
    }
    private fun cellSurvey(first: Boolean = false, bandIdx: Int = _cellScan.value.bandIdx) {
        val bands = cellBands(); val b = bands[bandIdx % bands.size]; val rate = cellRate()
        // with a HackRF the windows overlap enough for the 5G search to see every sync raster point (an SSB is 3.6 or 7.2 MHz wide)
        val use = if (rate >= 3_840_000) minOf(0.8 * rate, 0.94 * rate - (if (b.hi > 2_300_000_000L) 7.2e6 else 3.6e6)) else 0.8 * rate
        val n = maxOf(1, Math.ceil((b.hi - b.lo) / use).toInt())
        val w = (0 until n).map { i -> Math.round(if (n == 1) (b.lo + b.hi) / 2.0 else b.lo + use / 2 + i * ((b.hi - b.lo - use) / (n - 1))) }
        cellProfile = com.rocketgod.mayhem.core.cell.newProfile(b.lo, b.hi)
        _cellScan.value = CellScan("survey", bandIdx % bands.size, w)
        if (!first) cellGo(w[0], 700)
    }
    private fun cellGo(hz: Long, ms: Long) {
        val now = System.currentTimeMillis()
        _cellScan.value = _cellScan.value.copy(until = now + ms, tunedMs = now)
        val r = cellRateFor(hz)
        if (SdrEngine.rateHz.value != r) SdrEngine.setRate(r)
        SdrEngine.tune(hz)
    }
    private fun cellNextBand() { cellSurvey(bandIdx = (_cellScan.value.bandIdx + 1) % cellBands().size) }
    private fun cellNextCandidate() {
        val sc = _cellScan.value; val ci = sc.ci + 1
        if (ci >= sc.cands.size) { if (_cellBand.value == "AUTO") cellNextBand() else cellSurvey(); return }
        _cellScan.value = sc.copy(phase = "visit", ci = ci)
        cellGo(sc.cands[ci].centerHz, 1600)
    }
    /** One step of the scan, every 300 ms while the screen is up. */
    fun cellTick(now: Long) {
        if (playing() != MayhemApp.CELL) return
        val sc = _cellScan.value; val s = cell.snap.value; val freq = SdrEngine.freqHz.value
        val here = if (s != null && s.centerHz == freq && s.rate == SdrEngine.rateHz.value && s.lastBlockMs > sc.tunedMs) s else null
        when (sc.phase) {
            "survey" -> {
                val p = cellProfile; val hp = here?.profile
                if (hp != null && p != null) com.rocketgod.mayhem.core.cell.stitch(p, hp.lo, hp.step, hp.db)
                if (now >= sc.until && (here != null || now - sc.tunedMs > 3000)) {
                    val wi = sc.wi + 1
                    if (wi < sc.windows.size) { _cellScan.value = sc.copy(wi = wi); cellGo(sc.windows[wi], 700) }
                    else {
                        val b = cellBands()[sc.bandIdx % cellBands().size]
                        // exact centers first: the LTE carriers other cells list in SIB5, and cells already heard here
                        val exact = s?.cells.orEmpty().flatMap { c -> c.neighbors?.inter.orEmpty().mapNotNull { f -> f.mhz?.let { Math.round(it * 1e6) } } } + s?.cells.orEmpty().map { it.hz }
                        val cands = com.rocketgod.mayhem.core.cell.scanCandidates(b.lo, b.hi, if (p != null) com.rocketgod.mayhem.core.cell.findCarriers(p) else emptyList(), exact)
                        if (cands.isEmpty()) { if (_cellBand.value == "AUTO") cellNextBand() else cellSurvey() }
                        else { _cellScan.value = sc.copy(wi = wi, cands = cands, ci = -1); cellNextCandidate() }
                    }
                }
            }
            "visit" -> {
                // a cell found up to 300 kHz off the tuned center counts: retune to its own center and read it there
                val near = here?.cells?.firstOrNull { kotlin.math.abs(it.hz - freq) <= 300_000 && it.mib != null && now - it.mibMs < 3000 }
                if (near != null && near.hz != freq) cellGo(near.hz, 2500)
                else if (near != null) {
                    // a 20 MHz carrier: the HackRF goes to 20 MS/s for its SIBs (the cell is read again at the new rate)
                    val r = cellRateFor(near.hz)
                    if (r != SdrEngine.rateHz.value) SdrEngine.setRate(r)
                    _cellScan.value = sc.copy(phase = "dwell", until = now + if (cellRate() < 15_360_000) 2500 else 13_000, tunedMs = if (r != (here?.rate ?: r)) now else sc.tunedMs)
                }
                else if (now >= sc.until && (here != null || now - sc.tunedMs > 4000)) cellNextCandidate()
            }
            "dwell" -> {
                val cs = here?.cells?.filter { it.hz == freq && now - it.lastMs < 15_000 } ?: emptyList()
                val done = cs.isNotEmpty() && cs.all { it.complete || !it.fullBand }
                var until = sc.until
                if (done && now < until - 11_000) { until = now + 1500; _cellScan.value = sc.copy(until = until) }
                if (now >= until) cellNextCandidate()
            }
        }
    }
    fun setCellBand(b: String) {
        _cellBand.value = b
        if (playing() != MayhemApp.CELL) { _cellScan.value = CellScan(); return }
        cellSurvey(bandIdx = 0)
    }
    /** Tuned by hand (the dial, the keypad, the waterfall): stay on that frequency; AUTO or a band scans again. */
    fun cellManual(hz: Long) {
        _cellScan.value = _cellScan.value.copy(phase = "stay", stayHz = hz)
        cellGo(hz, 0)
    }
    /** STAY HERE on one carrier, or (tapped again) back to the scan. */
    fun cellStay(hz: Long) {
        val sc = _cellScan.value
        if (sc.phase == "stay" && sc.stayHz == hz) { cellSurvey(); return }
        _cellScan.value = sc.copy(phase = "stay", stayHz = hz)
        cellGo(hz, 0)
    }
    private fun startCell() {
        cell.centerOf = { SdrEngine.freqHz.value }
        val sc = _cellScan.value
        if (sc.phase == "stay" && sc.stayHz > 0) SdrEngine.configure(SdrEngine.Mode.NONE, sc.stayHz, cellRateFor(sc.stayHz), 32, 40, true, cell)
        else { cellSurvey(first = true); SdrEngine.configure(SdrEngine.Mode.NONE, _cellScan.value.windows[0], cellRate(), 32, 40, true, cell) }
        val f = cellFile ?: return
        if (!cellRestored) kotlin.concurrent.thread(isDaemon = true, name = "cell-restore") {
            runCatching { if (f.exists()) cell.restore(f.readText()) }
            cellSaved = cell.version; cellRestored = true
        }
        // what was heard is written out every 5 s once it changes, the alerts above all
        if (cellSaver == null) cellSaver = kotlin.concurrent.fixedRateTimer("cell-save", true, 5_000, 5_000) {
            val v = cell.version
            if (v != cellSaved && cellRestored) { cellSaved = v; runCatching { f.writeText(cell.exportState()) } }
        }
    }
    @Volatile var recorder: IqRecorder? = null; private set

    private val _sweep = MutableStateFlow<SweepProcessor?>(null)
    val sweep: StateFlow<SweepProcessor?> = _sweep.asStateFlow()
    private val _current = MutableStateFlow<MayhemApp?>(null)
    val current: StateFlow<MayhemApp?> = _current.asStateFlow()
    /** IQ rate used for sweeps (bigger slices = faster sweeps; 2 Msps is the HackRF Pro's proven-safe rate). */
    /**
     * Slice width a sweep starts with. Every hop costs the same (the LO relocks and the reads already in flight are
     * thrown away), so a wider slice sweeps a range in fewer hops: 8 MHz is four times the speed of 2 MHz on a
     * HackRF, and a radio that can't sample that fast is clamped to its own widest.
     */
    @Volatile var sweepRate = 8_000_000

    fun init(ctx: Context) {
        if (recorder == null) recorder = IqRecorder(File(ctx.getExternalFilesDir(null), "captures"))
        Geo.init(ctx)
        com.rocketgod.mayhem.core.lora.LoraLocal.init(ctx)
        com.rocketgod.mayhem.core.lora.LoraMe.init(ctx)
        com.rocketgod.mayhem.core.lora.LoraHistory.init(ctx, lora, loraLog)
        Bookmarks.load(ctx)
        com.rocketgod.mayhem.core.spectrum.Spectrum.load(ctx)
        com.rocketgod.mayhem.core.hd.HdApp.init(ctx)
        com.rocketgod.mayhem.core.atsc.AtscApp.init(ctx)
        com.rocketgod.mayhem.core.wlan.Wlan.init(ctx)
        DeviceId.load(ctx); DevIdAlerts.bind(ctx)
        cellPrefs = ctx.getSharedPreferences("mayhem", Context.MODE_PRIVATE)
        val r = cellWantRegion()
        com.rocketgod.mayhem.core.cell.cellRegion = r; _cellRegion.value = r
        _fleetCustom.value = com.rocketgod.mayhem.core.fleet.FleetCustom.fromJson(cellPrefs?.getString("fleet.custom", null))
        _fleetForce.value = com.rocketgod.mayhem.core.fleet.FleetCustom.forceFromJson(cellPrefs?.getString("fleet.force", null))
        val known = fleetBandList().map { it.id }
        val saved = cellPrefs?.getString("fleetBands", "").orEmpty().split(',').filter { it in known }
        _fleetBand.value = if (saved.isEmpty()) "AUTO" else saved.joinToString(",")
    }

    /** The fastest LoRa rate this radio delivered every sample at, this run (0: not limited), and when it last stepped. */
    @Volatile var loraCap = 0
    @Volatile private var loraStepAt = 0L
    /** When the rate was last lowered, and how long to wait before trying the wider one again (doubles each time it
     *  fails within 30 s, up to 30 min). A span picked by hand resets it. */
    @Volatile var loraCapAt = 0L
    @Volatile var loraRetryMs = 120_000L

    /**
     * A step-down is not for good: a busy moment passes, so the wide span is tried again once the radio has delivered
     * every sample for [loraRetryMs] at the lower rate. Called about once a second while Mesh runs.
     */
    fun loraRecover() {
        val plan = com.rocketgod.mayhem.core.lora.LoraPlan
        val now = System.currentTimeMillis()
        if (playing() != MayhemApp.LORA || loraCap == 0 || loraCapAt == 0L || now - loraCapAt <= loraRetryMs) return
        if (!Radio.canSample(Radio.limits, plan.WIDE_RATE) || SdrEngine.rateHz.value >= plan.WIDE_RATE) return
        com.rocketgod.mayhem.Diag.log("LoRa: trying ${plan.WIDE_RATE / 1_000_000} Msps again")
        loraCap = 0; loraCapAt = now; lora.narrowed.value = 0; lora.deliveryNote.value = ""
        kotlin.concurrent.thread(isDaemon = true, name = "lora-widen") { SdrEngine.setRate(plan.WIDE_RATE); SdrEngine.tune(loraWideStart(plan.WIDE_RATE)) }
    }

    /** LoRa's wide span center: the one the user picked (kept until they pick LOCAL again), else the local one. */
    fun loraWideStart(rate: Int = com.rocketgod.mayhem.core.lora.LoraPlan.WIDE_RATE): Long {
        val u = SdrEngine.savedLong("lora_user_wide")
        if (u in 400_000_000L..1_000_000_000L) return u
        val local = com.rocketgod.mayhem.core.lora.LoraLocal
        return local.wideCenter(local.area(), rate) ?: com.rocketgod.mayhem.core.lora.LoraPlan.homeBand().center
    }

    /** LoRa one channel at a time: the user's pick, else LoraLocal.narrowChannel; the radio sits 300 kHz above it. */
    fun loraNarrowStart(): Long {
        val u = SdrEngine.savedLong("lora_user_narrow")
        if (u in 400_000_000L..1_000_000_000L) return u + 300_000
        val local = com.rocketgod.mayhem.core.lora.LoraLocal
        return (local.narrowChannel(local.area()) ?: com.rocketgod.mayhem.core.lora.LoraPlan.homeBand().narrow) + 300_000
    }

    /** Sondes: every carrier in the 400–406 MHz band (or 1680 MHz), every sonde type on each. */
    /** UAT: FIS-B weather from the ground towers and the aircraft on 978 MHz. */
    val uatLog = PacketLog(); val uat = com.rocketgod.mayhem.core.uat.UatProcessor(uatLog)
    val sondesLog = PacketLog(); val sondes = com.rocketgod.mayhem.core.sonde.SondeProcessor(sondesLog)
    /** The band Sondes watches, by id ("400" or "1680"), kept across runs. */
    fun sondeBandId(): String = SdrEngine.savedLong("sonde_band").let { if (it == 0L) "400" else it.toString() }
    fun setSondeBand(id: String) {
        SdrEngine.saveLong("sonde_band", id.toLongOrNull() ?: 400L)
        val f = com.rocketgod.mayhem.core.sonde.SondeFront
        val band = f.band(id)
        sondes.setBand(id)
        if (playing() == MayhemApp.SONDES) {
            val rate = SdrEngine.rateHz.value
            SdrEngine.tune(if (rate >= 6_000_000) f.wideCenter(band) else f.narrowWindows(band, rate)[0])
        }
    }
    /** CLEAR: the sondes, their channels and the log. */
    fun sondesClear() { sondes.clear(); sondesLog.clear() }
    private fun startSondes() {
        val f = com.rocketgod.mayhem.core.sonde.SondeFront
        val band = f.band(sondeBandId())
        // a radio that samples the whole band watches every carrier at once; a narrower one steps across it in windows
        val wide = Radio.canSample(Radio.limits, f.WIDE)
        SdrEngine.configure(SdrEngine.Mode.NONE, if (wide) f.wideCenter(band) else f.narrowWindows(band, f.NARROW)[0], if (wide) f.WIDE else f.NARROW, 32, 40, true, sondes)
        sondes.centerOf = { SdrEngine.freqHz.value }
        sondes.onNote = { com.rocketgod.mayhem.Diag.log(it) }
        sondes.setBand(band.id)
    }
    /** A frequency another app (Spectrum) asked the next app to open on, used once (Analyzer and Devices take it). */
    @Volatile var handoffHz: Long? = null
    fun takeHandoff(): Long? { val h = handoffHz; handoffHz = null; return h }

    /** The app open before the current one; null is the launcher. */
    @Volatile var cameFrom: MayhemApp? = null; private set
    /** The app Settings was opened over, which keeps running underneath it. */
    private var under: MayhemApp? = null
    /** What the radio is doing for: the open app, or the one under Settings. */
    fun playing(): MayhemApp? = if (_current.value == MayhemApp.SETTINGS) under else _current.value
    /** The app Settings is open over (null: over Home, or Settings is not open). */
    fun settingsOver(): MayhemApp? = if (_current.value == MayhemApp.SETTINGS) under else null

    /** Open an app from its tile or bar key: Flight Messages opens on the band used last. */
    fun openPicked(app: MayhemApp) = open(if (app == MayhemApp.ACARS) NavBar.flightBand() else app)

    /**
     * FQ, the frequency directory, is open over the running app (or Home), which keeps receiving underneath: it never
     * takes the radio. Its LISTEN closes it and hands the frequency to the app that hears it.
     */
    private val _fqOpen = MutableStateFlow(false)
    val fqOpen: StateFlow<Boolean> = _fqOpen.asStateFlow()
    fun openFq() {
        // Settings closes first (back to what it was opened over), as the web's openFq closes it
        if (_current.value == MayhemApp.SETTINGS) { _current.value = under; under = null }
        _fqOpen.value = true
    }
    fun closeFq() { _fqOpen.value = false }

    fun open(app: MayhemApp) {
        if (app == MayhemApp.FQ) { openFq(); return }
        // any other app (Settings included) closes FQ and goes there
        _fqOpen.value = false
        // an app this radio hides (TX and Troll on an RTL-SDR) is not opened by anything: a favorite, the last app,
        // SEND TO TX; Home instead
        if (AppVisibility.hidden(app)) { home(); return }
        if (app == MayhemApp.ACARS || app == MayhemApp.VDL2 || app == MayhemApp.HFDL) NavBar.setFlightBand(app)
        if (app == MayhemApp.SETTINGS) {
            if (_current.value != MayhemApp.SETTINGS) under = _current.value
            _current.value = app
            return
        }
        under = null
        recorder?.stop()
        // the start-up pick belongs to the receiver: another app taking the radio calls it off
        if (app != MayhemApp.AUDIO) AutoPick.stop()
        // one tap in the bar now switches app; a transmission never outlives the app that started it
        val prev = _current.value
        // the sweep's tone ends with Duplex, the radar's with Radar
        if (prev == MayhemApp.DUPLEX && app != MayhemApp.DUPLEX) com.rocketgod.mayhem.core.duplex.DuplexApps.duplex.close()
        if (prev == MayhemApp.DOPPLER && app != MayhemApp.DOPPLER) com.rocketgod.mayhem.core.duplex.DuplexApps.radar.close()
        // and whatever else: a Duplex or Radar tone is never left on behind another app (opening one of the two keeps
        // its own tone; the visit it belongs to ends it)
        val duplexApp = app == MayhemApp.DUPLEX || app == MayhemApp.DOPPLER
        if (com.rocketgod.mayhem.core.duplex.DuplexApps.toneOnNow && !duplexApp) com.rocketgod.mayhem.core.duplex.DuplexApps.toneOff()
        // a test signal never keeps playing behind another app
        if (prev == MayhemApp.SIGGEN && app != MayhemApp.SIGGEN) com.rocketgod.mayhem.core.SigGenApp.leave()
        if (app != MayhemApp.TRANSMIT && app != MayhemApp.TROLL && app != MayhemApp.SIGGEN && !(duplexApp && com.rocketgod.mayhem.core.duplex.DuplexApps.toneOnNow)) Tx.stop()
        if (app != MayhemApp.LOOKING_GLASS && app != MayhemApp.SEARCH) _sweep.value = null
        if (app != MayhemApp.AUDIO) Scanner.stop()
        if (app != MayhemApp.HAM) com.rocketgod.mayhem.core.ham.Ham.stopPtt()
        if (app != MayhemApp.JS8) com.rocketgod.mayhem.core.js8.Js8.stop()
        if (app != MayhemApp.SAT) com.rocketgod.mayhem.core.sat.Sats.close()
        if (app != MayhemApp.PROWL) Prowl.stop()          // the hunt owns the receiver; anything else takes it back
        if (!(app == MayhemApp.PAGER && _pagerMulti.value)) com.rocketgod.mayhem.core.pager.PagerEngine.stop()
        // the signal finder labels every waterfall; the sweeps have no fixed span to label
        SdrEngine.watchSignals = app != MayhemApp.LOOKING_GLASS && app != MayhemApp.SEARCH
        SdrEngine.deepQueue = app == MayhemApp.LORA
        SdrEngine.sameOn = app == MayhemApp.AUDIO
        // a frequency dialed by hand in Audio (and Live Eye's channel) is heard off the radio's spike
        SdrEngine.dialShiftOn = app == MayhemApp.AUDIO || app == MayhemApp.LIVE_EYE
        // Live Eye reads one channel out of the span, tuned inside it as a plain receiver's is
        SdrEngine.spanChannelBw = if (app == MayhemApp.LIVE_EYE) com.rocketgod.mayhem.core.liveeye.EYE_RATE.toLong() else 0L
        // MDC-1200 and FleetSync IDs ride the same NFM discriminator, read for Prowl and the Audio app
        SdrEngine.idsOn = app == MayhemApp.AUDIO || app == MayhemApp.PROWL
        cameFrom = _current.value
        _current.value = app
        NavBar.noteOpened(app)
        val r = SdrEngine.IQ_RATE
        when (app) {
            MayhemApp.HAM -> com.rocketgod.mayhem.core.ham.Ham.open()
            MayhemApp.JS8 -> com.rocketgod.mayhem.core.js8.Js8.open()
            MayhemApp.SAT -> com.rocketgod.mayhem.core.sat.Sats.open()
            MayhemApp.DEVICES -> com.rocketgod.mayhem.core.r433.Devices.open()
            // the Devices decoders, car keys only: the same front end, rate and gains, opening on 433.92
            MayhemApp.PROTOPIRATE -> com.rocketgod.mayhem.core.r433.ProtoPirate.open()
            // already listening (from the launcher, or back from Settings): carry on exactly where it is
            MayhemApp.AUDIO -> when {
                // (a channel the launcher left on the radio's spike goes beside it)
                SdrEngine.listening() -> if (!AutoPick.picking()) SdrEngine.unSpike()
                SdrEngine.plain() -> SdrEngine.setMode(SdrEngine.radioMode, silent = true)
                // another app had the radio (ADS-B, AIS...): back on the dial, and onto the strongest station in view
                else -> {
                    SdrEngine.configure(SdrEngine.radioMode, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, true, null); SdrEngine.placeDial()
                    // the view opens as wide as the radio shows cleanly from the start, not only once the hunt begins
                    if (Radio.kind.value != Radio.Kind.NONE) AutoPick.viewWholeBand?.invoke(false)
                    AutoPick.armBand()
                }
            }
            MayhemApp.HD -> com.rocketgod.mayhem.core.hd.HdApp.start()
            MayhemApp.UAT -> SdrEngine.configure(SdrEngine.Mode.NONE, 978_000_000L, 2_000_000, 32, 32, true, uat)
            MayhemApp.ADSB -> { if (adsbPick == null) AdsbStore.clear(); SdrEngine.configure(SdrEngine.Mode.NONE, 1_090_000_000L, r, 32, 32, true, AdsbDecoder) }
            // the radio sits NARROW_SHIFT above the channel, as Mayhem keeps its channels off the DC spike, and the
            // engine mixes the channel back down through the offset
            MayhemApp.AIS -> { SdrEngine.configure(SdrEngine.Mode.NFM, 161_975_000L + NARROW_SHIFT, r, 32, 32, false, ais); SdrEngine.setOffset(-NARROW_SHIFT.toInt()) }
            MayhemApp.APRS -> { SdrEngine.configure(SdrEngine.Mode.NFM, 144_390_000L + NARROW_SHIFT, r, 24, 24, false, aprs); SdrEngine.setOffset(-NARROW_SHIFT.toInt()) }
            MayhemApp.PAGER -> startPager()
            // as wide as the radio goes (19.2 Msps on a HackRF hears 118 hopping channels and about six times the meters
            // of Mayhem's 4.19 Msps ERT span), centered where the ERT meters sit
            MayhemApp.ERT -> {
                val wide = when {
                    Radio.canSample(Radio.limits, MeshDecoder.WIDE) -> MeshDecoder.WIDE
                    Radio.canSample(Radio.limits, ErtDecoder.RATE) -> ErtDecoder.RATE
                    else -> r
                }
                SdrEngine.configure(SdrEngine.Mode.NONE, 911_600_000L, wide, 32, 40, true, meters)
                mesh.centerOf = { SdrEngine.freqHz.value }
            }
            MayhemApp.LORA -> {
                val plan = com.rocketgod.mayhem.core.lora.LoraPlan
                // 10 Msps, unless this radio lost samples there earlier this run
                val wide = Radio.canSample(Radio.limits, plan.WIDE_RATE) && (loraCap == 0 || loraCap >= plan.WIDE_RATE)
                // Where the user last put it, if they did; else centered on what is local to where the device is (its
                // MeshCore presets and its Meshtastic region, LoraLocal). A radio that can't sample 10 MHz sits on one
                // channel, 300 kHz off it (clear of the spike at the center).
                val band = plan.homeBand()
                val local = com.rocketgod.mayhem.core.lora.LoraLocal
                SdrEngine.configure(SdrEngine.Mode.NONE, if (wide) loraWideStart() else loraNarrowStart(), if (wide) plan.WIDE_RATE else 2_000_000, 32, 40, true, lora.scanner)
                lora.scanner.centerOf = { SdrEngine.freqHz.value }
                SdrEngine.loraRecall()
                // another area or the user's own channel: the channels again, and the span follows when the user hasn't set one
                local.onChange = onChange@{
                    lora.scanner.replan()
                    if (playing() != MayhemApp.LORA) return@onChange
                    val r = SdrEngine.rateHz.value
                    kotlin.concurrent.thread(isDaemon = true, name = "lora-area") { SdrEngine.tune(if (r >= 10_000_000) loraWideStart(r) else loraNarrowStart()) }
                }
                lora.narrowed.value = 0
                lora.deliveryNote.value = ""
                // the radio losing samples at this rate: one gap ruins any frame it lands in, so a narrower span that
                // arrives whole hears more
                lora.scanner.onLosing = onLosing@{ r ->
                    val next = plan.stepDown(r)
                    if (next == 0 || !Radio.canSample(Radio.limits, next) || System.currentTimeMillis() - loraStepAt < 6_000) return@onLosing
                    val t = System.currentTimeMillis()
                    loraStepAt = t
                    // failing again soon after a try at the wide rate: the next try waits twice as long
                    if (loraCapAt != 0L && t - loraCapAt < 30_000 && r >= plan.WIDE_RATE) loraRetryMs = minOf(loraRetryMs * 2, 1_800_000L)
                    loraCapAt = t
                    fun mhz(x: Int) = if (x % 1_000_000 == 0) "${x / 1_000_000}" else "%.1f".format(java.util.Locale.US, x / 1e6)
                    val why = "radio losing samples at ${mhz(r)} Msps; using ${mhz(next)}, trying ${mhz(r)} again in ${Math.round(loraRetryMs / 60_000.0)} min"
                    com.rocketgod.mayhem.Diag.log("LoRa: $why (${SdrEngine.deliveryNote()})")
                    loraCap = next; lora.narrowed.value = next; lora.deliveryNote.value = why
                    kotlin.concurrent.thread(isDaemon = true, name = "lora-narrow") {
                        SdrEngine.setRate(next); SdrEngine.tune(if (next >= plan.WIDE_RATE) loraWideStart(next) else loraNarrowStart())
                    }
                }
                lora.scanner.onTooMuch = onTooMuch@{ r ->
                    // the next span down this radio can sample, still holding the band's main channel
                    val next = intArrayOf(10_000_000, 5_000_000, 2_000_000).firstOrNull { it < r && Radio.canSample(Radio.limits, it) } ?: return@onTooMuch
                    val area = local.area()
                    val ch = local.narrowChannel(area) ?: band.narrow
                    val wc = local.wideCenter(area, next) ?: band.center
                    val c = if (next <= 2_400_000) ch + 300_000
                        else if (wc >= ch) minOf(wc, ch + (0.45 * next).toLong())
                        else maxOf(wc, ch - (0.45 * next).toLong())
                    com.rocketgod.mayhem.Diag.log("LoRa: this device fell behind at %.0f MHz, narrowing the span to %.0f MHz".format(r / 1e6, next / 1e6))
                    lora.narrowed.value = next; lora.deliveryNote.value = ""
                    // off the engine's thread, which is the one asking
                    kotlin.concurrent.thread(isDaemon = true, name = "lora-narrow") { SdrEngine.setRate(next); SdrEngine.tune(c) }
                }
            }
            MayhemApp.BTLE -> SdrEngine.configure(SdrEngine.Mode.NONE, BtleDecoder.channelFreq(btle.channel), r, 32, 40, true, btle)
            MayhemApp.WLAN -> com.rocketgod.mayhem.core.wlan.Wlan.open()
            // the radio sits LO_SHIFT from the channel (130.8 MHz for 131.550), so every US channel is in the span and
            // decoded at once; the AM audio plays the tuned one through the offset
            // the radio sits at 136.55 MHz: 2 MHz holds every VDL2 channel (136.10 to 136.975), all decoded at once
            MayhemApp.VDL2 -> {
                SdrEngine.configure(SdrEngine.Mode.NONE, com.rocketgod.mayhem.core.apps.Vdl2Decoder.SPAN_HZ, r, 32, 32, false, vdl2)
                vdl2.centerOf = { SdrEngine.freqHz.value }
                vdl2.onNote = { com.rocketgod.mayhem.Diag.log(it) }
            }
            MayhemApp.HFDL -> Hfdl.open()
            MayhemApp.ACARS -> {
                SdrEngine.configure(SdrEngine.Mode.AM, 131_550_000L + AcarsDecoder.LO_SHIFT, r, 32, 32, false, acars)
                SdrEngine.setOffset(-AcarsDecoder.LO_SHIFT.toInt())
                acars.centerOf = { SdrEngine.freqHz.value }; acars.tunedOf = { SdrEngine.channelHz() }
                acars.onNote = { com.rocketgod.mayhem.Diag.log(it) }
            }
            MayhemApp.TRAINS -> startTrains()
            MayhemApp.SATCOM -> startSatcom()
            MayhemApp.FLEET -> startFleet()
            MayhemApp.HAMPLUS -> HamPlus.open()
            MayhemApp.CB -> Cb.open()
            MayhemApp.AIRBAND -> Airband.open()
            MayhemApp.MILITARY -> Military.open()
            MayhemApp.GMRS -> Gmrs.open()
            MayhemApp.CELL -> startCell()
            MayhemApp.ATSC -> com.rocketgod.mayhem.core.atsc.AtscApp.start()
            MayhemApp.SONDES -> startSondes()
            MayhemApp.PROWL -> Prowl.open()
            MayhemApp.LOOKING_GLASS -> startSweep(88_000_000L, 108_000_000L)
            MayhemApp.SEARCH -> startSweep(400_000_000L, 470_000_000L)
            MayhemApp.ANALYZER -> com.rocketgod.mayhem.core.analyzer.Analyzer.open()
            // the same bands and gains as the Analyzer (433.92 MHz, or the frequency Spectrum handed over), the channel
            // heard off the radio's spike as Audio hears a dial: the processor mixes it back down through the offset
            MayhemApp.LIVE_EYE -> {
                SdrEngine.configure(SdrEngine.Mode.NONE, takeHandoff() ?: com.rocketgod.mayhem.core.analyzer.Analyzer.BANDS[0].second, r, 32, 40, true, com.rocketgod.mayhem.core.liveeye.LiveEyeApp.proc)
                SdrEngine.placeDial()
            }
            // the processor starts on the span and plan the settings call for (Spectrum.restart)
            MayhemApp.SPECTRUM -> com.rocketgod.mayhem.core.spectrum.Spectrum.open()
            // the network analyzer: the waterfall at the sweep's rate, on the band it sweeps
            MayhemApp.DUPLEX -> SdrEngine.configure(SdrEngine.Mode.NONE, com.rocketgod.mayhem.core.duplex.DuplexApps.duplex.startHz, com.rocketgod.mayhem.core.duplex.SWEEP_RATE, 24, 24, false, null)
            // the Doppler radar: the waterfall at its rate, on the band it transmits on
            MayhemApp.DOPPLER -> SdrEngine.configure(SdrEngine.Mode.NONE, com.rocketgod.mayhem.core.duplex.DuplexApps.radar.radarMhz * 1_000_000L, com.rocketgod.mayhem.core.duplex.SWEEP_RATE, 24, 24, false, null)
            MayhemApp.CAPTURE -> SdrEngine.configure(SdrEngine.Mode.NONE, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, false, recorder)
            // Evil Crow runs off its own USB serial (a CH340), not the SDR, so it leaves the radio alone
            MayhemApp.EVILCROW -> {}
            // so does the Flipper Zero (a CDC serial CLI): its radio is its own CC1101
            MayhemApp.FLIPPER -> {}
            // never reached: FQ opens over the running app (openFq) and leaves the radio alone
            MayhemApp.FQ -> {}
            MayhemApp.TRANSMIT -> SdrEngine.configure(SdrEngine.Mode.NONE, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, false, null)
            MayhemApp.TROLL -> SdrEngine.configure(SdrEngine.Mode.NONE, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, false, null)
            MayhemApp.SIGGEN -> SdrEngine.configure(SdrEngine.Mode.NONE, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, false, null)
            MayhemApp.SETTINGS -> {}
        }
    }

    fun startSweep(startHz0: Long, endHz0: Long) {
        // a range that runs past what the radio tunes is swept as far as it goes
        val lim = Radio.limits
        val startHz = startHz0.coerceIn(lim.minHz, lim.maxHz); val endHz = endHz0.coerceIn(lim.minHz, lim.maxHz)
        val rate = Radio.nearestRate(lim, sweepRate)
        val sp = SweepProcessor(startHz, endHz, rate)
        _sweep.value = sp
        SdrEngine.configure(SdrEngine.Mode.NONE, sp.centerOf(0), rate, 24, 24, false, sp)
    }

    /** Back: off FQ, or off Settings to whatever it was opened over (the launcher included), otherwise to the launcher. */
    fun back() {
        // FQ over an app closes first, back to that app
        if (_fqOpen.value) { _fqOpen.value = false; return }
        if (_current.value == MayhemApp.SETTINGS) { _current.value = under; under = null } else home()
    }

    /**
     * Back to the launcher, which is a receiver as well: what was playing keeps playing, and leaving a decoder
     * brings the last station back.
     */
    fun home() {
        under = null
        _fqOpen.value = false
        recorder?.stop()
        // Duplex's and Radar's visits end with them, and their tones
        com.rocketgod.mayhem.core.duplex.DuplexApps.duplex.close()
        com.rocketgod.mayhem.core.duplex.DuplexApps.radar.close()
        com.rocketgod.mayhem.core.duplex.DuplexApps.toneOff()
        Tx.stop()
        Scanner.stop()
        Prowl.stop()
        com.rocketgod.mayhem.core.ham.Ham.stopPtt()
        com.rocketgod.mayhem.core.js8.Js8.stop()
        com.rocketgod.mayhem.core.sat.Sats.close()
        SdrEngine.watchSignals = true
        SdrEngine.deepQueue = false
        SdrEngine.sameOn = true
        SdrEngine.idsOn = true
        SdrEngine.dialShiftOn = false
        SdrEngine.spanChannelBw = 0L
        _current.value = null
        _sweep.value = null
        // Back from an app that moved the radio (ADS-B, AIS...): the launcher listens again, and lands on the
        // strongest station in view rather than the old dial. The pick is silent, so it never becomes the dial,
        // and anything the user tunes first cancels it.
        if (!SdrEngine.listening()) { SdrEngine.configure(SdrEngine.radioMode, SdrEngine.radioFreqHz, SdrEngine.RX_RATE, 24, 24, true, null); AutoPick.armBand() }
        // the launcher has no gain controls of its own, so it rides the AGC unless the gain has been set by hand
        SdrEngine.rideAgc()
    }

    /** Jump from a sweep hit into the Audio receiver on that frequency. */
    fun listen(freqHz: Long, mode: SdrEngine.Mode) {
        _sweep.value = null
        SdrEngine.watchSignals = true
        SdrEngine.deepQueue = false
        SdrEngine.sameOn = true
        SdrEngine.idsOn = true
        SdrEngine.dialShiftOn = true
        SdrEngine.spanChannelBw = 0L
        _current.value = MayhemApp.AUDIO
        SdrEngine.configure(mode, freqHz, SdrEngine.RX_RATE, 24, 24, false, null)
        SdrEngine.placeDial()
        SdrEngine.setDial(freqHz, mode)
    }
}
