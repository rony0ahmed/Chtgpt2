package com.example.auth

import android.content.Context
import java.util.UUID

object DeviceAuthController {

  @Volatile private var sessionToken: String = ""
  @Volatile private var authorized: Boolean = false

  fun initializeSession(context: Context): String {
    if (sessionToken.isEmpty()) {
      sessionToken = UUID.nameUUIDFromBytes(context.packageName.toByteArray()).toString()
    }
    return sessionToken
  }

  fun isAuthorizedSession(): Boolean = authorized

  fun hasValidActivationToken(): Boolean = sessionToken.isNotEmpty() && authorized

  fun validateSessionHeader(token: String?): Boolean {
    return !token.isNullOrBlank() && token == sessionToken && authorized
  }

  fun revokeSession() {
    authorized = false
    sessionToken = ""
  }
}
