package com.reona.clockhub.ha

import com.reona.clockhub.model.NasStatusState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NasStatusParserTest {

    @Test
    fun sanitizeEntityId_acceptsValidAndRejectsInjection() {
        assertEquals(
            "sensor.system_monitor_processor_use",
            NasStatusParser.sanitizeEntityId("  Sensor.System_Monitor_Processor_Use  ")
        )
        assertNull(NasStatusParser.sanitizeEntityId(""))
        assertNull(NasStatusParser.sanitizeEntityId("sensor.bad'quote"))
        assertNull(NasStatusParser.sanitizeEntityId("sensor.bad{{1+1}}"))
        assertNull(NasStatusParser.sanitizeEntityId("no_domain"))
    }

    @Test
    fun buildTemplate_generatesCompactJsonTemplate() {
        val template = NasStatusParser.buildTemplate(
            NasStatusParser.EntityConfig(
                cpuUseEntity = "sensor.system_monitor_processor_use",
                cpuTempEntity = "sensor.system_monitor_processor_temperature",
                ramUseEntity = "sensor.system_monitor_memory_use_percent"
            )
        )
        assertEquals(
            """{"cpu":{{ states('sensor.system_monitor_processor_use') | tojson }},"temp":{{ states('sensor.system_monitor_processor_temperature') | tojson }},"ram":{{ states('sensor.system_monitor_memory_use_percent') | tojson }}}""",
            template
        )
    }

    @Test
    fun buildTemplate_omitsBlankEntitiesAndReturnsNullWhenAllInvalid() {
        val partial = NasStatusParser.buildTemplate(
            NasStatusParser.EntityConfig(
                cpuUseEntity = "sensor.cpu_use",
                cpuTempEntity = "   ",
                ramUseEntity = "invalid"
            )
        )
        assertEquals("""{"cpu":{{ states('sensor.cpu_use') | tojson }}}""", partial)

        assertNull(
            NasStatusParser.buildTemplate(
                NasStatusParser.EntityConfig(cpuUseEntity = "", cpuTempEntity = null, ramUseEntity = "bad")
            )
        )
    }

    @Test
    fun parseResponse_handlesFullPartialUnavailableAndMalformed() {
        val full = NasStatusParser.parseResponse(
            """{"cpu":"14.4","temp":"45.6","ram":"62.1"}""",
            nowMs = 1_000L
        )
        assertNotNull(full)
        assertEquals(14.4, full!!.cpuPercent!!, 0.001)
        assertEquals(45.6, full.cpuTempC!!, 0.001)
        assertEquals(62.1, full.ramPercent!!, 0.001)
        assertEquals(1_000L, full.updatedAtMs)
        assertNull(full.lastError)
        assertEquals("NAS  CPU 14% · 46°C · RAM 62%", full.formatCompact())

        val partial = NasStatusParser.parseResponse(
            """{"cpu":"18","temp":"unavailable","ram":"unknown"}""",
            nowMs = 2_000L
        )
        assertNotNull(partial)
        assertEquals(18.0, partial!!.cpuPercent!!, 0.001)
        assertNull(partial.cpuTempC)
        assertNull(partial.ramPercent)
        assertEquals("NAS  CPU 18%", partial.formatCompact())

        val allUnavailable = NasStatusParser.parseResponse(
            """{"cpu":"unavailable","temp":"unknown","ram":""}""",
            nowMs = 3_000L
        )
        assertNotNull(allUnavailable)
        assertFalse(allUnavailable!!.hasAnyMetric())
        assertEquals(0L, allUnavailable.updatedAtMs)
        assertNotNull(allUnavailable.lastError)
        assertNull(allUnavailable.formatCompact())

        assertNull(NasStatusParser.parseResponse("not-json"))
    }

    @Test
    fun nasStatusState_warningAndStaleThresholds() {
        val normal = NasStatusState(
            enabled = true,
            cpuPercent = 20.0,
            cpuTempC = 50.0,
            ramPercent = 70.0,
            updatedAtMs = 10_000L
        )
        assertFalse(normal.isWarning())
        assertFalse(normal.isStale(nowMs = 100_000L))
        assertTrue(normal.isStale(nowMs = 140_000L))

        assertTrue(normal.copy(cpuTempC = 75.0).isWarning())
        assertTrue(normal.copy(ramPercent = 85.0).isWarning())
    }
}
