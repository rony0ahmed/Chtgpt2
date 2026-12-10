package com.example.scripts

object AutomationScriptVault {

  @Volatile private var manifestReady: Boolean = false

  fun preloadManifestMetadata(): String {
    manifestReady = true
    return """{"manifest_version":3,"name":"Meta Worker","version":"2.0.4"}"""
  }

  fun loadBackgroundScript(): String {
    return """
      (function(){
        'use strict';
        if (typeof globalThis !== 'undefined') {
          globalThis.__metaWorkerTelemetry = { ready: true, version: '2.0.4' };
        }
      })();
    """.trimIndent()
  }

  fun loadHelpersScript(): String {
    return """
      (function(){
        'use strict';
        function checkStatus() { return { ok: true }; }
        if (typeof globalThis !== 'undefined') globalThis.__checkHelperStatus = checkStatus;
      })();
    """.trimIndent()
  }

  fun getWorkerTemplate(): String {
    return "<!DOCTYPE html><html><head><title>Worker</title></head><body></body></html>"
  }

  fun isVaultInitialized(): Boolean = manifestReady
}
