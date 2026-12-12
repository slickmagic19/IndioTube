package com.indiotube.app

import com.indiotube.app.data.ApiTimeouts
import org.junit.Assert.assertTrue
import org.junit.Test

// Click-path JSON must fail in seconds when a host stops answering SYNs
// (the 10060 field failure): the watch page's display deadline and the
// transport's own retries only help if one attempt resolves quickly.
// The shared client (downloads, resolving, media) keeps its patient
// 15 s / 45 s budgets — pinned here against regression in either direction.
class ApiTimeoutsTest {

    @Test
    fun apiBudgetsFailFastWithoutStarvingSlowHosts() {
        assertTrue(ApiTimeouts.CONNECT_TIMEOUT_MS <= 5_000)
        assertTrue(ApiTimeouts.READ_TIMEOUT_MS <= 15_000)
        assertTrue(ApiTimeouts.CONNECT_TIMEOUT_MS < 15_000)
        assertTrue(ApiTimeouts.READ_TIMEOUT_MS < 45_000)
        assertTrue(ApiTimeouts.CONNECT_TIMEOUT_MS > 0)
        assertTrue(ApiTimeouts.READ_TIMEOUT_MS > ApiTimeouts.CONNECT_TIMEOUT_MS)
    }
}
