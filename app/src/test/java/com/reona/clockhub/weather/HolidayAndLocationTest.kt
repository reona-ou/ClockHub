package com.reona.clockhub.weather

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HolidayAndLocationTest {

    @Test
    fun parseNominatimResponse_returnsCityAndWard() {
        val sampleJson = """
            {
              "name": "中央区",
              "address": {
                "suburb": "中央区",
                "city": "札幌市",
                "province": "北海道",
                "country_code": "jp"
              }
            }
        """.trimIndent()

        val details = NativeLocationProvider.parseNominatimResponse(sampleJson)
        assertEquals("札幌市中央区", details.displayName)
        assertEquals("JP", details.countryCode)
    }

    @Test
    fun joinLocationParts_formatsCjkWithoutSpaceAndLatinWithComma() {
        assertEquals("上海市浦东新区", NativeLocationProvider.joinLocationParts("上海市", "浦东新区"))
        assertEquals("San Francisco, Mission", NativeLocationProvider.joinLocationParts("San Francisco", "Mission"))
        assertEquals("渋谷区", NativeLocationProvider.joinLocationParts("渋谷区", "渋谷区"))
    }

    @Test
    fun parseHolidaysJson_mapsDatesToLocalNames() {
        val sampleJson = """
            [
              {"date":"2026-01-01","localName":"元日","name":"New Year's Day"},
              {"date":"2026-11-23","localName":"勤労感謝の日","name":"Labour Thanksgiving Day"}
            ]
        """.trimIndent()

        val map = HolidayRepository.parseHolidaysJson(sampleJson)
        assertEquals("元日", map["2026-01-01"])
        assertEquals("勤労感謝の日", map["2026-11-23"])
        assertNull(map["2026-12-08"])
    }
}
