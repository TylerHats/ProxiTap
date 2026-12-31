package com.tylerhats.proxitap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.tylerhats.proxitap.network.HotspotImpl
import com.tylerhats.proxitap.network.NanImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NanAndHotspotRuntimeTest {

    @get:Rule
    val permRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.NEARBY_WIFI_DEVICES
    )

    @Test
    fun nanImpl_probeStartHostingDiscoverAndStopOnEmulatorHal() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nan = NanImpl(ctx)
        assertNull(nan.getLocalIpAddress())
        assertNull(nan.getActiveNetwork())

        // Safe no-op / non-crashing discovery when NAN HAL is unavailable
        nan.discoverLobbies { _, _, _, _, _ -> }

        val hasNanFeature = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        val outcome = withTimeoutOrNull(6_000L) {
            try {
                Result.success(
                    nan.startHosting(
                        lobbyName = "EmulatorNanProbe",
                        pin = "1234",
                        isMediaLobby = false,
                        isBidirectional = false,
                        isGroupVoice = false
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        if (!hasNanFeature) {
            assertTrue("Expected failure result when NAN HAL is unsupported", outcome?.isFailure == true)
            val msg = outcome?.exceptionOrNull()?.message.orEmpty()
            assertTrue(
                "Expected Wi-Fi Aware unsupported/disabled message, got: $msg",
                msg.contains("Wi-Fi Aware", ignoreCase = true) ||
                    msg.contains("not supported", ignoreCase = true) ||
                    msg.contains("disabled", ignoreCase = true)
            )
        }

        val token = nan.currentLifecycleToken()
        nan.stopIfTokenMatches(token)
        nan.stop()
        assertNull(nan.getLocalIpAddress())
        assertNull(nan.getActiveNetwork())
        assertTrue(nan.currentSessionId.isEmpty())
    }

    @Test
    fun hotspotImpl_probeStartHostingDiscoverAndStopCleanup() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val hotspot = HotspotImpl(ctx)
        assertNull(hotspot.getLocalIpAddress())
        assertNull(hotspot.getActiveNetwork())

        // Hotspot discovery is QR-based; verify safe invocation
        hotspot.discoverLobbies { _, _, _, _, _ -> }

        val result = withTimeoutOrNull(8_000L) {
            try {
                Result.success(
                    hotspot.startHosting(
                        lobbyName = "EmulatorHotspotProbe",
                        pin = "4321",
                        isMediaLobby = true,
                        isBidirectional = false,
                        isGroupVoice = false
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        if (result?.isSuccess == true) {
            val payload = result.getOrNull().orEmpty()
            assertTrue("Expected WIFI QR payload, got: $payload", payload.startsWith("WIFI:T:WPA;S:"))
        } else if (result?.isFailure == true) {
            val msg = result.exceptionOrNull()?.message.orEmpty()
            assertTrue(
                "Expected clear Hotspot exception if AP unavailable on AVD, got: $msg",
                msg.contains("Hotspot", ignoreCase = true) || msg.contains("permission", ignoreCase = true)
            )
        }

        val token = hotspot.currentLifecycleToken()
        hotspot.stopIfTokenMatches(token)
        hotspot.stop()
        assertNull(hotspot.getLocalIpAddress())
        assertNull(hotspot.getActiveNetwork())
    }
}
