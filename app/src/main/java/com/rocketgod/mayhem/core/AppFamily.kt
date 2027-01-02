package com.rocketgod.mayhem.core

/**
 * Each app's family, in the order the launcher groups them (each under its name) and the bar first lists them, so
 * families read at a glance: under Layered Glass the family's color lights the app's orb, its bar key and its glow
 * (ui/Glass.kt). Twin of the web app's FAMILY and FAMILY_GROUPS (main.ts).
 */
enum class AppFamily(val title: String) {
    BCAST("Radio & TV"), AIR("Air & Sea"), SAFETY("Public Safety"), HAM("Ham & Two-Way"), IOT("Devices & Networks"),
    SPACE("Space"), TOOL("Analyzers"), DUPLEX("Full Duplex"), TX("Transmit"), UTIL("Tools");
}

val MayhemApp.family: AppFamily get() = when (this) {
    MayhemApp.AUDIO, MayhemApp.HD, MayhemApp.ATSC, MayhemApp.PROWL -> AppFamily.BCAST
    MayhemApp.ADSB, MayhemApp.AIRBAND, MayhemApp.UAT, MayhemApp.ACARS, MayhemApp.VDL2, MayhemApp.HFDL, MayhemApp.AIS -> AppFamily.AIR
    MayhemApp.FLEET, MayhemApp.PAGER, MayhemApp.TRAINS, MayhemApp.MILITARY -> AppFamily.SAFETY
    MayhemApp.HAM, MayhemApp.HAMPLUS, MayhemApp.APRS, MayhemApp.JS8, MayhemApp.CB, MayhemApp.GMRS -> AppFamily.HAM
    MayhemApp.DEVICES, MayhemApp.PROTOPIRATE, MayhemApp.ERT, MayhemApp.BTLE, MayhemApp.WLAN, MayhemApp.CELL, MayhemApp.LORA -> AppFamily.IOT
    MayhemApp.SAT, MayhemApp.SATCOM, MayhemApp.SONDES -> AppFamily.SPACE
    MayhemApp.SPECTRUM, MayhemApp.ANALYZER, MayhemApp.LIVE_EYE, MayhemApp.LOOKING_GLASS, MayhemApp.SEARCH -> AppFamily.TOOL
    MayhemApp.DUPLEX, MayhemApp.DOPPLER -> AppFamily.DUPLEX
    MayhemApp.TRANSMIT, MayhemApp.SIGGEN, MayhemApp.TROLL -> AppFamily.TX
    MayhemApp.FQ, MayhemApp.CAPTURE, MayhemApp.EVILCROW, MayhemApp.FLIPPER, MayhemApp.SETTINGS -> AppFamily.UTIL
}

/** Where an app's family sits among the groups (web groupOf). */
fun appGroupOf(app: MayhemApp): Int = app.family.ordinal
