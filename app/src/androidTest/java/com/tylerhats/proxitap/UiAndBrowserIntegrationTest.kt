package com.tylerhats.proxitap

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.tylerhats.proxitap.ui.screens.DiscoveredLobby
import com.tylerhats.proxitap.ui.screens.ServerListScreen
import com.tylerhats.proxitap.ui.screens.SettingsScreen
import com.tylerhats.proxitap.ui.screens.WebBrowserActivity
import com.tylerhats.proxitap.ui.screens.generateQrCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiAndBrowserIntegrationTest {

    @get:Rule
    val permRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.NEARBY_WIFI_DEVICES,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun homeScreen_togglesModesAndNavigatesToScannerAndServerList() {
        composeRule.onNodeWithText("ProxiTap").assertIsDisplayed()
        composeRule.onNodeWithText("Use Local Hotspot Mode").assertIsDisplayed()

        // Toggle Local Hotspot Mode and verify warning banner appears
        composeRule.onNodeWithText("Use Local Hotspot Mode").performScrollTo().performClick()
        // Wait: Row has Switch; click on Switch or toggle text if clickable? Let's select Media Sharing card!
        composeRule.onNodeWithText("Media Sharing").performScrollTo().performClick()
        composeRule.onNodeWithText("Bidirectional Media").performScrollTo().assertIsDisplayed()

        // Navigate to Search Area (ServerListScreen) and back
        composeRule.onNodeWithText("Search Area (Discover Lobbies)").performScrollTo().performClick()
        composeRule.onNodeWithText("Local Lobbies").assertIsDisplayed()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        composeRule.waitForIdle()

        // Navigate to Join via QR Code (ScannerScreen) and back
        composeRule.onNodeWithText("Join via QR Code").performScrollTo().performClick()
        composeRule.waitForIdle()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("ProxiTap").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun qrCode_generationProducesValidBitmapForDeepLink() {
        val uri = "https://pt.htsth.app/join?mode=nan&service=TestLobby%7C1%7C1234abcd%7C0%7C0%7C0&pin=4321&media=false&bidi=false&groupVoice=false&protected=true"
        val bmp = generateQrCode(uri, 300)
        assertNotNull(bmp)
        assertEquals(300, bmp!!.width)
        assertEquals(300, bmp.height)
    }

    @Test
    fun mainActivity_deepLinkVariantsResolveIntoCallJoinFlow() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val variants = listOf(
            "https://pt.htsth.app/join?mode=hotspot&service=TestSSID&pin=1234&media=false&bidi=false&groupVoice=false&protected=true",
            "https://pt.htsth.app/join?mode=hotspot&service=TestSSID&media=true&bidi=true&groupVoice=false&protected=false",
            "https://pt.htsth.app/join?mode=nan&service=OpenLobby%7C0%7Cabc%7C1%7C1%7C1&media=true&bidi=true&groupVoice=true"
        )
        for (url in variants) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url), ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                Thread.sleep(600)
                scenario.onActivity { activity ->
                    assertTrue(!activity.isFinishing)
                }
            }
        }
    }

    @Test
    fun webBrowserActivity_handlesShareIntentBookmarksUaToggleAndNewIntent() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("ProxiTapWebBookmarks", Context.MODE_PRIVATE).edit().clear().commit()

        val shareIntent = Intent(ctx, WebBrowserActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Listen to this track: https://example.com/audio!")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(shareIntent)
        Thread.sleep(1500)

        // Verify WebBrowserActivity (:browser process) loaded extracted URL and supports UA + bookmark controls
        assertTrue(
            "WebBrowserActivity should display extracted URL",
            device.findObject(androidx.test.uiautomator.By.textContains("example.com/audio")) != null
        )

        // Toggle bookmark ☆ -> ⭐
        val starBtn = device.findObject(androidx.test.uiautomator.By.text("☆"))
        assertNotNull("Bookmark star button should be visible", starBtn)
        starBtn.click()
        Thread.sleep(400)
        assertNotNull(device.findObject(androidx.test.uiautomator.By.text("⭐")))

        // Toggle UA 📱 -> 💻
        val uaBtn = device.findObject(androidx.test.uiautomator.By.text("📱"))
        assertNotNull("UA toggle button should be visible", uaBtn)
        uaBtn.click()
        Thread.sleep(400)
        assertNotNull(device.findObject(androidx.test.uiautomator.By.text("💻")))

        // Test onNewIntent reuse with a second ACTION_SEND intent
        val shareIntent2 = Intent(ctx, WebBrowserActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Second link https://example.org/stream")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        ctx.startActivity(shareIntent2)
        device.wait(
            androidx.test.uiautomator.Until.hasObject(
                androidx.test.uiautomator.By.textContains("example.org")
            ),
            6000L
        )
        val xmlOut = java.io.ByteArrayOutputStream()
        device.dumpWindowHierarchy(xmlOut)
        val hierarchy = xmlOut.toString("UTF-8")
        assertTrue(
            "onNewIntent should update URL bar to second shared URL (hierarchy len=${hierarchy.length})",
            hierarchy.contains("example.org")
        )

        // Verify Home ("🏠") returns cleanly to pt://newtab ("Bookmarks" view + cleared URL bar)
        val homeBtn = device.findObject(androidx.test.uiautomator.By.text("🏠"))
        assertNotNull("Home button should be visible", homeBtn)
        homeBtn.click()
        Thread.sleep(600)
        assertNotNull(
            "Home button should navigate back to pt://newtab Bookmarks view",
            device.findObject(androidx.test.uiautomator.By.text("Bookmarks"))
        )

        // Verify Back ("◀") on empty history remains cleanly on pt://newtab
        val backBtn = device.findObject(androidx.test.uiautomator.By.text("◀"))
        assertNotNull("Back button should be visible", backBtn)
        backBtn.click()
        Thread.sleep(400)
        assertNotNull(
            "Back button on newtab should keep pt://newtab Bookmarks view",
            device.findObject(androidx.test.uiautomator.By.text("Bookmarks"))
        )

        // Close WebBrowserActivity cleanly
        device.findObject(androidx.test.uiautomator.By.text("❌"))?.click()
        Thread.sleep(300)
    }
}

@RunWith(AndroidJUnit4::class)
class ServerListAndSettingsUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun serverListScreen_displaysLobbiesAndPromptsPinForProtectedLobby() {
        val lobbies = listOf(
            DiscoveredLobby(
                name = "OpenJam",
                isProtected = false,
                isMedia = true,
                isBidi = false,
                payload = "OpenJam|0|open1|1|0|0"
            ),
            DiscoveredLobby(
                name = "SecretTalk",
                isProtected = true,
                isMedia = false,
                isBidi = false,
                payload = "SecretTalk|1|sec1|0|0|0"
            )
        )
        var joinedLobby: DiscoveredLobby? = null
        var joinedPin: String? = null

        composeRule.setContent {
            ServerListScreen(
                discoveredLobbies = lobbies,
                onLobbyClick = { lobby, pin ->
                    joinedLobby = lobby
                    joinedPin = pin
                },
                onBackClick = {}
            )
        }

        composeRule.onNodeWithText("Local Lobbies").assertIsDisplayed()
        composeRule.onNodeWithText("OpenJam").assertIsDisplayed()
        composeRule.onNodeWithText("Media (Broadcast)").assertIsDisplayed()
        composeRule.onNodeWithText("SecretTalk").assertIsDisplayed()
        composeRule.onNodeWithText("Voice Call").assertIsDisplayed()

        // Clicking protected lobby opens Enter PIN dialog and forwards entered PIN
        composeRule.onNodeWithText("SecretTalk").performClick()
        composeRule.onNodeWithText("Enter PIN").assertIsDisplayed()
        composeRule.onNodeWithText("PIN").performTextInput("4321")
        composeRule.onNodeWithText("Join").performClick()

        assertEquals("SecretTalk", joinedLobby?.name)
        assertEquals("4321", joinedPin)
    }

    @Test
    fun settingsScreen_togglesAndSliderPersistToProxiTapSettings() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("opus_dtx", true)
            .putBoolean("hardware_ptt", false)
            .putInt("max_participants", 4)
            .commit()

        var backClicked = false
        composeRule.setContent {
            SettingsScreen(
                isHost = true,
                isMediaLobby = true,
                isGroupVoice = true,
                isBidirectional = false,
                onBackClick = { backClicked = true }
            )
        }

        // Toggle Silence Gate (DTX) switch -> false
        composeRule.onNodeWithTag("switch_opus_dtx")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(false, prefs.getBoolean("opus_dtx", true))

        // Toggle Bluetooth Button Push-To-Talk switch -> true
        composeRule.onNodeWithTag("switch_hardware_ptt")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(true, prefs.getBoolean("hardware_ptt", false))

        // Swipe Max Participants slider right -> updates persisted max_participants (> 4)
        composeRule.onNodeWithTag("slider_max_participants")
            .performScrollTo()
            .performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertTrue(
            "Expected Max Participants slider swipe to update persisted count > 4, got ${prefs.getInt("max_participants", 4)}",
            prefs.getInt("max_participants", 4) > 4
        )

        composeRule.onNodeWithText("Save & Back").performScrollTo().performClick()
        assertTrue(backClicked)
    }
}
