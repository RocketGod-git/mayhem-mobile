package com.rocketgod.mayhem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class DataExtractionRulesTest {
    private fun xml(path: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(path)).documentElement

    private fun excluded(section: Element): Set<String> {
        val out = mutableSetOf<String>()
        val ex = section.getElementsByTagName("exclude")
        for (i in 0 until ex.length) (ex.item(i) as Element).let { if (it.getAttribute("domain") == "sharedpref") out += it.getAttribute("path") }
        return out
    }

    @Test fun manifestUsesTheRules() {
        val app = xml("src/main/AndroidManifest.xml").getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS("http://schemas.android.com/apk/res/android", "dataExtractionRules"))
    }

    @Test fun chatTokenAndPositionNeverLeaveThePhone() {
        val rules = xml("src/main/res/xml/data_extraction_rules.xml")
        for (name in listOf("device-transfer", "cloud-backup")) {
            val sections = rules.getElementsByTagName(name)
            assertEquals(name, 1, sections.length)
            val ex = excluded(sections.item(0) as Element)
            assertTrue("$name keeps the chat token: $ex", "mm_chat.xml" in ex)
            assertTrue("$name keeps the position: $ex", "geo.xml" in ex)
        }
    }
}
