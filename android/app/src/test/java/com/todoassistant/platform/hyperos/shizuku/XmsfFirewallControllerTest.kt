package com.todoassistant.platform.hyperos.shizuku

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XmsfFirewallControllerTest {

    private class FakeTransport(
        var ready: Boolean = true,
        var chain3: Boolean = false,
        var xmsfAllowed: Boolean = true,
        var failEnableChain3: Boolean = false,
        var failDenyPackage: Boolean = false,
    ) : XmsfFirewallTransport {
        val ops = mutableListOf<String>()

        override suspend fun isReady(): Boolean = ready

        override suspend fun setChain3Enabled(enabled: Boolean): Boolean {
            ops.add("chain3=$enabled")
            if (enabled && failEnableChain3) return false
            chain3 = enabled
            return true
        }

        override suspend fun getChain3Enabled(): Boolean? = if (ready) chain3 else null

        override suspend fun setPackageNetworkingEnabled(packageName: String, enabled: Boolean): Boolean {
            ops.add("$packageName=$enabled")
            if (!enabled && failDenyPackage) return false
            if (packageName == XmsfFirewallController.XMSF_PACKAGE) {
                xmsfAllowed = enabled
            }
            return true
        }

        override suspend fun getPackageNetworkingEnabled(packageName: String): Boolean? =
            if (ready && packageName == XmsfFirewallController.XMSF_PACKAGE) xmsfAllowed else null
    }

    private class FakeStore(var blocked: Boolean = false) : XmsfBlockStateStore {
        override fun wasBlockedByApp(): Boolean = blocked
        override fun setBlockedByApp(blocked: Boolean) {
            this.blocked = blocked
        }
    }

    @Test
    fun `ShizukuAvailability resolves all lifecycle states accurately`() {
        val notInstalled = ShizukuAvailability.resolveSnapshot(
            installed = false,
            binderAlive = false,
            preV11 = false,
            permissionGranted = false,
            uid = null,
            version = null,
        )
        assertEquals(ShizukuState.NOT_INSTALLED, notInstalled.state)
        assertFalse(notInstalled.isReady)

        val notRunning = ShizukuAvailability.resolveSnapshot(
            installed = true,
            binderAlive = false,
            preV11 = false,
            permissionGranted = false,
            uid = null,
            version = null,
        )
        assertEquals(ShizukuState.NOT_RUNNING, notRunning.state)

        val unauthorized = ShizukuAvailability.resolveSnapshot(
            installed = true,
            binderAlive = true,
            preV11 = false,
            permissionGranted = false,
            uid = 2000,
            version = 13,
        )
        assertEquals(ShizukuState.UNAUTHORIZED, unauthorized.state)

        val ready = ShizukuAvailability.resolveSnapshot(
            installed = true,
            binderAlive = true,
            preV11 = false,
            permissionGranted = true,
            uid = 2000,
            version = 13,
        )
        assertEquals(ShizukuState.READY, ready.state)
        assertTrue(ready.isReady)
        assertTrue(ready.detail.contains("2000"))
    }

    @Test
    fun `connectivity shell parsers handle HyperOS Android 17 output formats`() {
        assertEquals(true, ShizukuConnectivityTransport.parseChain3Enabled("chain:enabled\n"))
        assertEquals(false, ShizukuConnectivityTransport.parseChain3Enabled("chain:disabled"))
        assertNull(ShizukuConnectivityTransport.parseChain3Enabled("unknown"))

        assertEquals(
            true,
            ShizukuConnectivityTransport.parsePackageNetworkingAllowed("com.xiaomi.xmsf:allow\n", "com.xiaomi.xmsf"),
        )
        assertEquals(
            false,
            ShizukuConnectivityTransport.parsePackageNetworkingAllowed("com.xiaomi.xmsf:deny", "com.xiaomi.xmsf"),
        )
        assertNull(
            ShizukuConnectivityTransport.parsePackageNetworkingAllowed("", "com.xiaomi.xmsf"),
        )

        // Direct IConnectivityManager.getUidFirewallRule integer constants
        assertEquals(true, ShizukuConnectivityTransport.parseFirewallUidRuleAllowed(0))
        assertEquals(true, ShizukuConnectivityTransport.parseFirewallUidRuleAllowed(1))
        assertEquals(false, ShizukuConnectivityTransport.parseFirewallUidRuleAllowed(2))
        assertNull(ShizukuConnectivityTransport.parseFirewallUidRuleAllowed(99))
    }

    @Test
    fun `when Shizuku is unavailable postWithGuard immediately falls back to Path B without touching firewall`() = runTest {
        val transport = FakeTransport(ready = false)
        val store = FakeStore()
        val controller = XmsfFirewallController(transport, store, delayFn = {})

        val outcome = controller.postWithGuard(
            postWithParamV2 = { "pathA" },
            postFallbackPathB = { "pathB" },
        )

        assertFalse(outcome.usedShizukuFirewall)
        assertEquals("pathB", outcome.result)
        assertTrue(transport.ops.isEmpty())
        assertFalse(store.blocked)
    }

    @Test
    fun `transient window blocks xmsf during post, waits window, and restores both xmsf and chain3`() = runTest {
        val transport = FakeTransport(ready = true, chain3 = false, xmsfAllowed = true)
        val store = FakeStore()
        var delayedMs = 0L
        val controller = XmsfFirewallController(transport, store, delayFn = { delayedMs = it })

        var stateDuringPost: Pair<Boolean, Boolean>? = null
        val outcome = controller.postWithGuard(
            strategy = XmsfBlockStrategy.TRANSIENT_WINDOW,
            windowMs = 450L,
            postWithParamV2 = {
                stateDuringPost = transport.chain3 to transport.xmsfAllowed
                "posted_v2"
            },
            postFallbackPathB = { "fallback" },
        )

        assertTrue(outcome.usedShizukuFirewall)
        assertEquals("posted_v2", outcome.result)
        assertEquals(true to false, stateDuringPost)
        assertEquals(450L, delayedMs)
        // Restored after transient window
        assertFalse(transport.chain3)
        assertTrue(transport.xmsfAllowed)
        assertFalse(store.blocked)
    }

    @Test
    fun `transient window preserves pre-existing chain3 enabled state on restore`() = runTest {
        val transport = FakeTransport(ready = true, chain3 = true, xmsfAllowed = true)
        val store = FakeStore()
        val controller = XmsfFirewallController(transport, store, delayFn = {})

        val outcome = controller.postWithGuard(
            strategy = XmsfBlockStrategy.TRANSIENT_WINDOW,
            postWithParamV2 = { "ok" },
            postFallbackPathB = { "fb" },
        )

        assertTrue(outcome.usedShizukuFirewall)
        assertTrue("Pre-existing chain3 must remain enabled", transport.chain3)
        assertTrue("xmsf must be allowed again", transport.xmsfAllowed)
        assertFalse(store.blocked)
    }

    @Test
    fun `transient window guarantees restore and falls back to Path B if post throws`() = runTest {
        val transport = FakeTransport(ready = true, chain3 = false, xmsfAllowed = true)
        val store = FakeStore()
        val controller = XmsfFirewallController(transport, store, delayFn = {})

        val outcome = controller.postWithGuard(
            strategy = XmsfBlockStrategy.TRANSIENT_WINDOW,
            postWithParamV2 = { error("notify boom") },
            postFallbackPathB = { "safe_path_b" },
        )

        assertFalse(outcome.usedShizukuFirewall)
        assertEquals("safe_path_b", outcome.result)
        assertFalse(transport.chain3)
        assertTrue(transport.xmsfAllowed)
        assertFalse(store.blocked)
    }

    @Test
    fun `active session keeps xmsf blocked until releaseActiveSessionIfNeeded restores it`() = runTest {
        val transport = FakeTransport(ready = true, chain3 = false, xmsfAllowed = true)
        val store = FakeStore()
        val controller = XmsfFirewallController(transport, store, delayFn = {})

        val outcome = controller.postWithGuard(
            strategy = XmsfBlockStrategy.ACTIVE_SESSION,
            postWithParamV2 = { "active" },
            postFallbackPathB = { "fb" },
        )

        assertTrue(outcome.usedShizukuFirewall)
        assertTrue(transport.chain3)
        assertFalse(transport.xmsfAllowed)
        assertTrue(store.blocked)

        assertTrue(controller.releaseActiveSessionIfNeeded())
        assertFalse(transport.chain3)
        assertTrue(transport.xmsfAllowed)
        assertFalse(store.blocked)
    }

    @Test
    fun `crash recovery flag restores xmsf on startup and emergencyRestoreXmsf clears block`() = runTest {
        val transport = FakeTransport(ready = true, chain3 = true, xmsfAllowed = false)
        val store = FakeStore(blocked = true)
        val controller = XmsfFirewallController(transport, store, delayFn = {})

        assertTrue(controller.releaseActiveSessionIfNeeded())
        assertFalse(transport.chain3)
        assertTrue(transport.xmsfAllowed)
        assertFalse(store.blocked)

        // Simulate externally blocked state and run emergency restore
        transport.chain3 = true
        transport.xmsfAllowed = false
        val status = controller.emergencyRestoreXmsf()
        assertTrue(status.reachable)
        assertFalse(status.isCurrentlyBlocked)
        assertEquals(true, status.xmsfAllowed)
        assertEquals(false, status.chain3Enabled)
    }
}
