package com.todoassistant.platform.hyperos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperIslandSupportTest {

    @Test
    fun `resolveDynamicIslandFlag prefers Settings Global and falls back to Settings System`() {
        // HyperOS 4 (Xiaomi 15): Settings.Global = 1, Settings.System = null
        assertTrue(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = 1, systemValue = null))
        // Legacy HyperOS: Settings.Global = null, Settings.System = 1
        assertTrue(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = null, systemValue = 1))
        // Settings.Global explicitly disabled takes precedence over System
        assertFalse(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = 0, systemValue = 1))
        // Neither present or both 0
        assertFalse(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = null, systemValue = null))
        assertFalse(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = null, systemValue = 0))
        assertFalse(HyperIslandSupport.resolveDynamicIslandFlag(globalValue = 0, systemValue = 0))
    }

    @Test
    fun `buildCapability distinguishes local focus toggle from CN XMS whitelist`() {
        val unsupported = HyperIslandSupport.buildCapability(
            protocolVersion = 2,
            supportDynamicIsland = false,
            canShowFocus = false,
            checkedAtMs = 100L,
        )
        assertEquals(HyperIslandStatus.UNSUPPORTED, unsupported.status)
        assertFalse(unsupported.isAvailable)

        val supported = HyperIslandSupport.buildCapability(
            protocolVersion = 3,
            supportDynamicIsland = true,
            canShowFocus = true,
            checkedAtMs = 200L,
        )
        assertEquals(HyperIslandStatus.SUPPORTED, supported.status)
        assertTrue(supported.isAvailable)
        assertTrue(supported.supportDynamicIsland)
        assertTrue(supported.detail.contains("Shizuku"))
        assertTrue(supported.detail.contains("协议 v3"))

        val unauthorized = HyperIslandSupport.buildCapability(
            protocolVersion = 3,
            supportDynamicIsland = true,
            canShowFocus = false,
            checkedAtMs = 300L,
        )
        assertEquals(HyperIslandStatus.UNAUTHORIZED, unauthorized.status)
        assertFalse(unauthorized.isAvailable)
    }
}
