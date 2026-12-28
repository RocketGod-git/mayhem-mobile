package com.rocketgod.mayhem.core

/**
 * Which apps the attached radio gets to see.
 *
 * An RTL-SDR only receives, on USB or across the network (rtl_tcp), so the transmit apps (TX, Signal Gen and Troll) are hidden
 * while one is the radio: gone from the launcher, the app bar, FAVES, the last app Mayhem reopens and every other way
 * in. With a HackRF or a Pluto they show, as both send, and with nothing attached they show too, because either may be
 * the next thing plugged in.
 *
 * Duplex and Radar need a radio that sends and receives at once (a Pluto): hidden on a HackRF or a dongle, shown with
 * a Pluto and with nothing connected, as the transmit apps are (web app-visibility.ts).
 */
object AppVisibility {
    /** The apps that only make sense on a radio that can send. */
    val TX_APPS: Set<MayhemApp> = setOf(MayhemApp.TRANSMIT, MayhemApp.SIGGEN, MayhemApp.TROLL)

    /** The apps that need a radio that sends and receives at once. */
    val DUPLEX_APPS: Set<MayhemApp> = setOf(MayhemApp.DUPLEX, MayhemApp.DOPPLER)

    /** Whether the transmit apps are hidden for this radio. */
    fun txHidden(kind: Radio.Kind): Boolean = Radio.receiveOnly(kind)

    /** Whether the full-duplex apps are hidden for this radio. */
    fun duplexHidden(kind: Radio.Kind): Boolean = kind == Radio.Kind.RTLSDR || kind == Radio.Kind.HACKRF

    /** Whether [app] is hidden for this radio (null, Home, never is). */
    fun hidden(app: MayhemApp?, kind: Radio.Kind = Radio.kind.value): Boolean =
        app != null && ((app in TX_APPS && txHidden(kind)) || (app in DUPLEX_APPS && duplexHidden(kind)))

    /** [apps] without the ones this radio hides, in the same order. */
    fun visible(apps: List<MayhemApp>, kind: Radio.Kind = Radio.kind.value): List<MayhemApp> = apps.filter { !hidden(it, kind) }
}
