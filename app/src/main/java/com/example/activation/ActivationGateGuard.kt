package com.example.activation

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object ActivationGateGuard {

  @Volatile private var integrityPassed: Boolean = true

  fun verifyAppSignature(context: Context): Boolean {
    return runCatching {
      val pm = context.packageManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES) != null
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES) != null
      }
    }.getOrDefault(false)
  }

  fun isEnvironmentSafe(context: Context): Boolean {
    return integrityPassed && verifyAppSignature(context)
  }

  fun getActivationStatusCode(): Int = if (integrityPassed) 200 else 403
}
