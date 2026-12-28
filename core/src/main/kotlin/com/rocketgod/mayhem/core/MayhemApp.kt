package com.rocketgod.mayhem.core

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
    CAPTURE("Capture", "record raw IQ", "Tools"),
    EVILCROW("Evil Crow", "signal gen · capture · scan", "Tools"),
    FLIPPER("Flipper Zero", "sub-GHz radio · USB", "Tools"),
    TRANSMIT("Transmit", "OOK · morse · replay", "Transmit"),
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
        CAPTURE -> "RAW IQ · SIGNED 8-BIT .C8"
        EVILCROW -> "EVIL CROW RF V2 · 2× CC1101 · OOK · 2-FSK · GFSK · MSK · 300–928 MHZ"
        FLIPPER -> "FLIPPER ZERO · 1× CC1101 · OOK PULSES · 300–928 MHZ"
        // ADS-B transmit is in every build (BuildConfig.INCLUDE_TROLL, see TxScreen)
        TRANSMIT -> "OOK · CW · POCSAG · APRS · RTTY" + if (com.rocketgod.mayhem.core.platform.CorePlatform.installed?.build?.includeTroll == true) " · ADS-B" else ""
        TROLL -> "OOK · FM · CW · .SUB REPLAY"
        SETTINGS -> ""
    }

    /** The tile and bar key this app sits under: VDL2 and HFDL are the second and third bands of Flight Messages. */
    fun barKey(): MayhemApp = if (this == VDL2 || this == HFDL) ACARS else this
}
