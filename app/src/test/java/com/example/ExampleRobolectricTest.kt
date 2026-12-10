package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.TabRuntimeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `app name and bundled extension assets are present and served by WebViewAssetLoader`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals("Meta Auto Pro", context.getString(R.string.app_name))

    val dexScripts =
      listOf(
        "ext/background.js",
        "ext/helpers.js",
        "ext/mail.js",
        "ext/totp.js",
        "ext/xlsx.js",
        "ext/overlay.js",
        "ext/manifest.json",
        "ext/chrome_shim.js",
        "ext/worker.html",
      )
    val loader = TabRuntimeBridge.buildAssetLoader(context)
    for (assetPath in dexScripts) {
      // Confirm plain JS/HTML/JSON are NOT exposed inside assets/
      val openResult = runCatching { context.assets.open(assetPath).close() }
      assertTrue("Expected plain asset $assetPath to be removed from assets/", openResult.isFailure)

      val url = Uri.parse("https://appassets.androidplatform.net/$assetPath")
      // Locked state must refuse DEX script delivery (403)
      val lockedResp = TabRuntimeBridge.interceptRuntimeAsset(loader, url) { false }
      assertNotNull(lockedResp)
      assertEquals(403, lockedResp?.statusCode)

      // Unlocked state reassembles sharded DEX payload cleanly
      val response = TabRuntimeBridge.interceptRuntimeAsset(loader, url) { true }
      assertNotNull("Expected DEX runtime response for $url", response)
      assertEquals(200, response?.statusCode)
      assertNotNull("Expected non-null stream for $url", response?.data)
      response?.data?.use { stream ->
        assertTrue("Expected non-empty DEX runtime stream for $url", stream.readBytes().isNotEmpty())
      }
    }

    // Binary selfie image remains accessible via WebViewAssetLoader fallback
    val selfieUrl = Uri.parse("https://appassets.androidplatform.net/ext/assets/selfie.jpg")
    val selfieResp = TabRuntimeBridge.interceptRuntimeAsset(loader, selfieUrl) { true }
    assertNotNull("Expected selfie image response", selfieResp)
    selfieResp?.data?.use { stream ->
      assertTrue("Expected non-empty selfie.jpg stream", stream.readBytes().isNotEmpty())
    }
  }
}
