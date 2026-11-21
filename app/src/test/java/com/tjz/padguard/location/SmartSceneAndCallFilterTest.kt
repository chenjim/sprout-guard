package com.tjz.padguard.location

import com.tjz.padguard.phone.FamilyCallConfig
import com.tjz.padguard.phone.FamilyContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartSceneAndCallFilterTest {

    @Test
    fun coordTransformAndDistanceAccuracy() {
        val gcjLat = 31.230416
        val gcjLng = 121.473701
        val wgs = CoordTransform.gcj02ToWgs84(gcjLat, gcjLng)
        val offset = CoordTransform.distanceMeters(gcjLat, gcjLng, wgs.lat, wgs.lng)
        assertTrue("GCJ-02 -> WGS-84 offset should be 200..800m in Shanghai, was $offset", offset in 200.0..800.0)

        val bdWgs = CoordTransform.bd09ToWgs84(31.236342, 121.480237)
        assertTrue(CoordTransform.isValidLatLng(bdWgs.lat, bdWgs.lng))
    }

    @Test
    fun mapShareLinkParserSupportsAmapBaiduGoogleAndRawCoords() {
        val amap = MapShareLinkParser.parseFromTextOrUrl(
            "https://uri.amap.com/marker?position=121.473701,31.230416&name=实验小学"
        )
        assertNotNull(amap)
        assertEquals(MapShareLinkParser.MapSource.AMAP, amap!!.source)
        assertEquals("实验小学", amap.extractedName)

        val google = MapShareLinkParser.parseFromTextOrUrl(
            "https://www.google.com/maps/@35.681236,139.767125,17z"
        )
        assertNotNull(google)
        assertEquals(MapShareLinkParser.MapSource.GOOGLE_OR_APPLE, google!!.source)
        assertEquals(35.681236, google.wgsLat, 0.0001)

        val raw = MapShareLinkParser.parseFromTextOrUrl("31.2304, 121.4737")
        assertNotNull(raw)
        assertEquals(31.2304, raw!!.wgsLat, 0.0001)
    }

    @Test
    fun geoFenceTrackerAppliesHysteresisAndTwoSampleDebounce() {
        val tracker = GeoFenceStateTracker(hysteresisMeters = 50.0, requiredConfirmations = 2)
        assertEquals(GeoFenceStateTracker.Transition.NONE, tracker.onDistanceSample("school", 150.0, 200))
        assertFalse(tracker.isInside("school"))
        assertEquals(GeoFenceStateTracker.Transition.ENTERED, tracker.onDistanceSample("school", 140.0, 200))
        assertTrue(tracker.isInside("school"))

        assertEquals(GeoFenceStateTracker.Transition.NONE, tracker.onDistanceSample("school", 230.0, 200))
        assertEquals(GeoFenceStateTracker.Transition.NONE, tracker.onDistanceSample("school", 240.0, 200))
        assertTrue(tracker.isInside("school"))

        assertEquals(GeoFenceStateTracker.Transition.NONE, tracker.onDistanceSample("school", 280.0, 200))
        assertEquals(GeoFenceStateTracker.Transition.EXITED, tracker.onDistanceSample("school", 310.0, 200))
        assertFalse(tracker.isInside("school"))
    }

    @Test
    fun classLockSlotAndFamilyCallWhitelistWorkCorrectly() {
        val slot = ClassLockSlot(
            id = "morning",
            name = "上午上课",
            daysOfWeek = setOf(1, 2, 3, 4, 5),
            startMinuteOfDay = 8 * 60,
            endMinuteOfDay = 12 * 60,
            enabled = true
        )
        assertTrue(slot.matches(dayOfWeekValue = 1, minuteOfDay = 9 * 60 + 30))
        assertFalse(slot.matches(dayOfWeekValue = 6, minuteOfDay = 9 * 60 + 30))

        val cfg = FamilyCallConfig(
            whitelistEnabled = true,
            blockUnknownIncoming = true,
            contacts = listOf(FamilyContact("1", "爸爸", "+86 138-0013-8000"))
        )
        assertTrue(cfg.isNumberAllowed("13800138000"))
        assertTrue(cfg.isNumberAllowed("+8613800138000"))
        assertTrue(cfg.isNumberAllowed("110"))
        assertTrue(cfg.isNumberAllowed("120"))
        assertFalse(cfg.isNumberAllowed("13999998888"))
    }
}
