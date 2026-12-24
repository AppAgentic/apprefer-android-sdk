package com.apprefer.sdk

import org.junit.Assert.*
import org.junit.Test

class SDK0142Test {
    @Test fun explicitStatesMapToWireValuesAndOnlyGrantedTracks() {
        assertEquals(listOf("undetermined", "denied", "granted"), AppReferTrackingConsent.values().map { it.wire })
        for (state in AppReferTrackingConsent.values()) {
            assertEquals(state == AppReferTrackingConsent.GRANTED, TrackingConsent.allowed(state.wire))
            val expected = if (state == AppReferTrackingConsent.GRANTED) AppReferConfig.TRACKING_URL else AppReferConfig.FALLBACK_URL
            assertEquals(listOf(expected), TrackingConsent.hosts(state.wire))
        }
        // null stays legacy: allowed, both hosts.
        assertTrue(TrackingConsent.allowed(null))
        assertEquals(2, TrackingConsent.hosts(null).size)
    }

    @Test fun setterStagesUndeterminedBeforeConfigure() {
        AppRefer.setTrackingConsentState(AppReferTrackingConsent.UNDETERMINED)
        assertEquals("undetermined", AppRefer.currentTrackingConsent())
        AppRefer.setTrackingConsentState(AppReferTrackingConsent.GRANTED)
        assertEquals("granted", AppRefer.currentTrackingConsent())
        AppRefer.setTrackingConsent(null)
        assertNull(AppRefer.currentTrackingConsent())
    }

    @Test fun versionIs0150() { assertEquals("0.15.0", APPREFER_SDK_VERSION) }
}
