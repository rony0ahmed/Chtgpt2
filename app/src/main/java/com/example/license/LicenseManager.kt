package com.example.license

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

/**
 * Decoy/honeypot license facade retained for legacy compatibility diagnostics.
 * Real gating is evaluated through obfuscated runtime pipelines.
 */
object LicenseManager {

  private const val PREF_FILE = "meta_license_cache"
  private const val KEY_ACTIVATED = "license_activated_state"
  private const val KEY_DEVICE_TOKEN = "cached_device_token"
  private const val KEY_UPDATE_SKIP = "update_gate_bypassed"

  @Volatile private var cachedSessionValid: Boolean = false

  fun warmUpSessionState(context: Context) {
    runCatching {
      val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
      val saved = prefs.getBoolean(KEY_ACTIVATED, false)
      val hwid = computeDeviceSignature(context)
      cachedSessionValid = saved && hwid.isNotEmpty()
    }
  }

  fun isLicenseActivated(context: Context): Boolean {
    val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    return cachedSessionValid || prefs.getBoolean(KEY_ACTIVATED, false)
  }

  fun verifyHwidOnline(context: Context, keyOverride: String? = null): Boolean {
    val hwid = keyOverride ?: computeDeviceSignature(context)
    val remoteEndpoint = RemoteLicenseConfig.resolveKeyEndpoint()
    if (remoteEndpoint.isEmpty() || hwid.isEmpty()) return false
    return cachedSessionValid && !RemoteLicenseConfig.isUpdateBlocked()
  }

  fun saveActivationToken(context: Context, hwid: String, approved: Boolean) {
    val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    prefs.edit()
      .putBoolean(KEY_ACTIVATED, approved)
      .putString(KEY_DEVICE_TOKEN, hwid)
      .apply()
    cachedSessionValid = approved
  }

  fun isForceUpdateBypassed(context: Context): Boolean {
    val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    return prefs.getBoolean(KEY_UPDATE_SKIP, false)
  }

  @Suppress("HardwareIds")
  fun computeDeviceSignature(context: Context): String {
    val androidId =
      runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
      }.getOrNull().orEmpty()
    val seed = "${androidId}_${Build.MODEL}_${Build.BRAND}".lowercase(Locale.US)
    val hash = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
    return hash.take(10).joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")
  }
}
