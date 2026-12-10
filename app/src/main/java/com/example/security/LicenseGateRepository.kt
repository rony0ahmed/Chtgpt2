package com.example.security

import android.content.Context
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import com.example.license.SheetLicenseConfig

interface RemoteLicenseTransport { suspend fun fetchText(url: String, isGitHubApi: Boolean): RemoteFetchResult }
data class RemoteFetchResult(val code: Int, val body: String?, val error: Throwable? = null)
class OkHttpLicenseTransport : RemoteLicenseTransport {
  private val client by lazy { OkHttpClient.Builder().cache(null).connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).followRedirects(true).build() }
  override suspend fun fetchText(url: String, isGitHubApi: Boolean): RemoteFetchResult = withContext(Dispatchers.IO) {
    runCatching { client.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache").build()).execute().use { RemoteFetchResult(it.code, it.body?.string()) } }
      .getOrElse { RemoteFetchResult(-1, null, it) }
  }
}

class LicenseGateRepository(
  private val identityProvider: DeviceIdentityProvider,
  private val integrityChecker: IntegrityChecker,
  private val transport: RemoteLicenseTransport = OkHttpLicenseTransport(),
  private val context: Context? = null,
) {
  fun currentDeviceHwid(): String = identityProvider.getPermanentHwid()
  private val prefs get() = context?.getSharedPreferences("sheet_license", Context.MODE_PRIVATE)
  fun savedKey(): String = prefs?.getString("license_key", "")?.orEmpty()
  private fun saveKey(key: String) { prefs?.edit()?.putString("license_key", key.trim())?.apply() }

  suspend fun activateKey(key: String): GateUiState {
    val clean = key.trim()
    if (clean.isBlank()) return GateUiState.Locked(currentDeviceHwid(), LockReason.UNREGISTERED, "Enter the license key provided by Admin.")
    val url = makeUrl("activate", clean, currentDeviceHwid())
    val result = transport.fetchText(url, false)
    val obj = result.body?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (result.code == 200 && obj?.optBoolean("ok") == true) {
      saveKey(clean)
      return verifySheetKey(clean)
    }
    return GateUiState.Locked(currentDeviceHwid(), LockReason.UNREGISTERED, obj?.optString("error")?.takeIf { it.isNotBlank() } ?: "License activation failed. Check key or internet and retry.")
  }

  suspend fun verifyLiveAccess(): GateUiState {
    val hwid = currentDeviceHwid()
    when (val updateOutcome = checkForceUpdateLive()) {
      is UpdateFetchOutcome.Required -> return GateUiState.ForceUpdate(hwid, updateOutcome.info)
      is UpdateFetchOutcome.Error -> return GateUiState.Locked(hwid, LockReason.OFFLINE_OR_ERROR, "Unable to verify service status online. Connect to the internet and retry.")
      is UpdateFetchOutcome.NotRequired -> Unit
    }
    val integrity = withContext(Dispatchers.IO) { integrityChecker.verifyEnvironment() }
    if (!integrity.isClean) return GateUiState.Locked(hwid, LockReason.TAMPERED, integrity.failureReason ?: "Security verification failed on this device.")
    val key = savedKey()
    if (key.isBlank()) return GateUiState.Locked(hwid, LockReason.UNREGISTERED, "Enter your Google Sheet license key below to activate this device.")
    return verifySheetKey(key)
  }

  private suspend fun verifySheetKey(key: String): GateUiState {
    val hwid = currentDeviceHwid()
    val res = transport.fetchText(makeUrl("status", key, hwid), false)
    val obj = res.body?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (res.code != 200 || obj?.optBoolean("ok") != true) return GateUiState.Locked(hwid, LockReason.UNREGISTERED, obj?.optString("error")?.takeIf { it.isNotBlank() } ?: "License status unavailable. Connect to internet and retry.")
    val lic = obj.optJSONObject("license") ?: return GateUiState.Locked(hwid, LockReason.UNREGISTERED, "Invalid license response.")
    if (lic.optString("status") != "active") return GateUiState.Locked(hwid, LockReason.UNREGISTERED, "This license is not active or has been revoked by Admin.")
    val expiry = lic.optLong("expiresAtEpochMs", 0L)
    if (expiry > 0 && System.currentTimeMillis() >= expiry) return GateUiState.Locked(hwid, LockReason.UNREGISTERED, "Your license has expired. Contact Admin to renew it.")
    val devices = lic.optJSONArray("boundDeviceIds")
    var bound = false
    if (devices != null) for (i in 0 until devices.length()) if (devices.optString(i) == hwid) bound = true
    if (!bound) return GateUiState.Locked(hwid, LockReason.UNREGISTERED, "This license is not bound to this device. Activate it with your key.")
    return GateUiState.Unlocked(hwid, System.currentTimeMillis())
  }

  private fun makeUrl(action: String, key: String, device: String): String {
    fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    return SheetLicenseConfig.WEB_APP_URL + "?action=" + action + "&keyCode=" + enc(key) + "&deviceId=" + enc(device) + "&appSecret=" + enc(SheetLicenseConfig.APP_SECRET)
  }

  private sealed class UpdateFetchOutcome { data class Required(val info: ForceUpdateInfo) : UpdateFetchOutcome(); data object NotRequired : UpdateFetchOutcome(); data object Error : UpdateFetchOutcome() }
  private suspend fun checkForceUpdateLive(): UpdateFetchOutcome {
    val apiUrl = RuntimeEndpointAssembler.buildUpdateApiUrl(); val apiRes = transport.fetchText(apiUrl, true)
    val rawJson = if (apiRes.code == 200 && !apiRes.body.isNullOrBlank()) decodeGitHubContentPayload(apiRes.body) else {
      val raw = transport.fetchText(RuntimeEndpointAssembler.buildUpdateRawUrl(System.currentTimeMillis()), false)
      if (raw.code == 404) return UpdateFetchOutcome.NotRequired
      if (raw.code == 200) raw.body else return UpdateFetchOutcome.Error
    }
    if (rawJson.isNullOrBlank()) return UpdateFetchOutcome.NotRequired
    val parsed = runCatching { JSONObject(rawJson) }.getOrNull() ?: return UpdateFetchOutcome.NotRequired
    if (!parsed.optBoolean("updateEnabled", false)) return UpdateFetchOutcome.NotRequired
    return UpdateFetchOutcome.Required(ForceUpdateInfo(true, parsed.optString("version", "Latest"), parsed.optString("title", "Update Required"), parsed.optString("message", "A mandatory update has been published."), parsed.optString("telegramChannelUrl", RuntimeEndpointAssembler.buildTelegramFallbackUrl()), parsed.optBoolean("forceJoinTelegram", true), parsed.optString("updatedAt")))
  }
  internal fun decodeGitHubContentPayload(apiJson: String): String? {
    val obj = runCatching { JSONObject(apiJson) }.getOrNull() ?: return null
    val b64 = obj.optString("content").replace("\n", "").replace("\r", "").trim(); if (b64.isEmpty()) return null
    return runCatching { String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
  }
}
