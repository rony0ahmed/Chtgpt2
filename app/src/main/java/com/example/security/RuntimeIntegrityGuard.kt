package com.example.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.example.BuildConfig
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale

interface IntegrityChecker {
  fun verifyEnvironment(): IntegrityReport
}

data class IntegrityReport(
  val isClean: Boolean,
  val failureReason: String? = null,
)

class RuntimeIntegrityGuard(private val context: Context) : IntegrityChecker {

  override fun verifyEnvironment(): IntegrityReport {
    if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
      return IntegrityReport(false, "Debugger attachment detected")
    }

    if (!BuildConfig.DEBUG && (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
      return IntegrityReport(false, "Tampered debuggable release binary")
    }

    if (context.packageName != BuildConfig.APPLICATION_ID) {
      return IntegrityReport(false, "Application package verification failed")
    }

    if (!verifySigningCertificate()) {
      return IntegrityReport(false, "Application signature verification failed")
    }

    if (detectInstrumentationOrHooks()) {
      return IntegrityReport(false, "Runtime instrumentation framework detected")
    }

    return IntegrityReport(true, null)
  }

  internal fun verifySigningCertificate(): Boolean {
    val actualDigests = readApkSigningSha256List()
    if (actualDigests.isEmpty()) return false
    return actualDigests.none { digest -> isRejectedPublicTestKey(digest) }
  }

  internal fun isRejectedPublicTestKey(sha256Hex: String): Boolean {
    // Reject known publicly leaked AOSP/apktool/modder auto-signer testkey digest
    val normalized = sha256Hex.trim().uppercase(Locale.US)
    val knownPublicTestKey = "A40DA80A59D170CAA950CF15C18C454D47A39B26989D8B640ECD745BA71BF5DC"
    return normalized == knownPublicTestKey
  }

  @Suppress("DEPRECATION")
  private fun readApkSigningSha256List(): List<String> {
    return runCatching {
        val pm = context.packageManager
        val pkgName = context.packageName
        val signatures =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo ?: return@runCatching emptyList()
            val signers =
              if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
              } else {
                signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners
              }
            signers
          } else {
            val info = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNATURES)
            info.signatures
          }
        if (signatures.isNullOrEmpty()) return@runCatching emptyList()
        val certFactory = java.security.cert.CertificateFactory.getInstance("X.509")
        val md = MessageDigest.getInstance("SHA-256")
        signatures.mapNotNull { sig ->
          val rawBytes = sig.toByteArray()
          val parsedCert =
            runCatching { certFactory.generateCertificate(rawBytes.inputStream()) }.getOrNull()
              ?: return@mapNotNull null
          md.reset()
          md.digest(parsedCert.encoded).joinToString("") { b -> "%02X".format(b) }
        }
      }
      .getOrDefault(emptyList())
  }

  private fun detectInstrumentationOrHooks(): Boolean {
    val tokens = RuntimeEndpointAssembler.decodeProbeTokens()
    val fridaToken = tokens[0]
    val gumToken = tokens[1]
    val fridaServerToken = tokens[2]
    val xposedClass = tokens[3]
    val xposedToken = tokens[4]
    val lsposedToken = tokens[5]

    // 1. Check Xposed class loading & stack frames
    val xposedLoaded = runCatching { Class.forName(xposedClass) }.isSuccess
    if (xposedLoaded) return true

    val stackHit =
      Throwable().stackTrace.any { frame ->
        val cls = frame.className.lowercase(Locale.US)
        cls.contains(xposedToken) || cls.contains(lsposedToken)
      }
    if (stackHit) return true

    // 2. Scan /proc/self/maps for Frida / Xposed / LSPosed libraries
    val mapsHit =
      runCatching {
          val mapsFile = File("/proc/self/maps")
          if (!mapsFile.exists() || !mapsFile.canRead()) return@runCatching false
          mapsFile.useLines { seq ->
            seq.any { line ->
              val lower = line.lowercase(Locale.US)
              lower.contains(fridaToken) ||
                lower.contains(gumToken) ||
                lower.contains(fridaServerToken) ||
                lower.contains(xposedToken) ||
                lower.contains(lsposedToken)
            }
          }
        }
        .getOrDefault(false)
    if (mapsHit) return true

    // 3. Probe default Frida server ports (27042, 27043) quickly on loopback
    for (port in intArrayOf(27042, 27043)) {
      val open =
        runCatching {
            Socket().use { sock ->
              sock.connect(InetSocketAddress("127.0.0.1", port), 45)
              true
            }
          }
          .getOrDefault(false)
      if (open) return true
    }

    return false
  }
}
