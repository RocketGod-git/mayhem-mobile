package com.rocketgod.mayhem.core.ham

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdifInteropTest {
    // the same vectors are read by the web app's adif.test.mjs
    private val vectors: JSONObject = run {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "web/test/adif-vectors.json").isFile) dir = dir.parentFile
        JSONObject(File(dir ?: error("web/test/adif-vectors.json not found"), "web/test/adif-vectors.json").readText(Charsets.UTF_8))
    }

    @Test fun exportCountsUtf8Bytes() {
        val q = vectors.getJSONObject("qso")
        val qso = Qso(q.getString("id"), q.getString("call"), q.getLong("ts"), q.getLong("freq"), q.getString("mode"), q.getString("rstS"),
            q.getString("rstR"), q.getString("name"), q.getString("qth"), q.getString("grid"), q.getString("notes"))
        val text = toAdif(listOf(qso), "N0CALL", "FN31")
        val written = vectors.getJSONArray("written")
        for (i in 0 until written.length()) assertTrue(text, text.contains(written.getString(i)))
        val back = fromAdif(text).single()
        assertEquals(listOf(qso.name, qso.qth, qso.notes), listOf(back.name, back.qth, back.notes))
    }

    @Test fun bothLengthStylesReadWhole() {
        val read = vectors.getJSONArray("read")
        for (i in 0 until read.length()) {
            val v = read.getJSONObject(i)
            val r = fromAdif(v.getString("adif")).single()
            assertEquals(v.getString("what"), listOf(v.getString("call"), v.getString("name"), v.getString("qth"), v.getString("notes")),
                listOf(r.call, r.name, r.qth, r.notes))
        }
    }

    @Test fun textThatLooksLikeAFieldStaysText() {
        val q = Qso("1-OH2ABC", "OH2ABC", 1_735_907_696_000L, 14_074_000, "USB", notes = "<CALL:4>EVIL and <EOH>")
        val r = fromAdif(toAdif(listOf(q), "", "")).single()
        assertEquals("OH2ABC", r.call)
        assertEquals("<CALL:4>EVIL and <EOH>", r.notes)
    }
}
