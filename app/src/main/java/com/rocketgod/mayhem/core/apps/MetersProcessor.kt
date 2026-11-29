package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.core.IqProcessor

/**
 * The Meters app's processor: ErtDecoder (Itron SCM / SCM+ / IDM and Neptune R900, OOK) and MeshDecoder (the
 * hopping FSK mesh networks, Gridstream, and the rtl_433 meter decoders on every other burst) on every buffer. They
 * all live in 902-928 MHz and want the same wide span, so one app hears all of them; a meter both hear counts once.
 */
class MetersProcessor(val ert: ErtDecoder, val mesh: MeshDecoder) : IqProcessor {
    /** Sensus FlexNet base stations, when the span holds 940-941 MHz at 5 Msps or less. */
    val flexnet = FlexnetHunter()
    init {
        ert.onReading = { h -> mesh.meterHit(h, null, null) }
        flexnet.onFrame = { hz, f, db -> mesh.logLine("%.4f %s".format(hz / 1e6, FlexnetDecoder.line(f))); mesh.flexnetFrame(hz, f, db) }
    }

    override fun reset(rate: Int) { ert.reset(rate); mesh.reset(rate) }

    /**
     * The chip-level ERT receiver listens across the whole span at once, so above Mayhem's 4.19 Msps it hears a meter
     * through several megahertz of noise; there the burst decoders, which give each burst its own channel, read ERT
     * instead (and the chip receiver's per-sample work at 19.2 Msps is saved).
     */
    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        if (rate <= MeshDecoder.RATE * 1.01) ert.onIq(iq, len, rate)
        mesh.onIq(iq, len, rate)
        flexnet.centerHz = mesh.centerOf()
        flexnet.onIq(iq, len, rate)
    }
}
