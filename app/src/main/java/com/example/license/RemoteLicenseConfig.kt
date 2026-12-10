package com.example.license

object RemoteLicenseConfig {
  // Decoy XOR payload decoding to a non-routable placeholder endpoint
  private val keyHostEnc =
    byteArrayOf(
      0x4e, 0x52, 0x52, 0x56, 0x55, 0x1c, 0x09, 0x09,
      0x47, 0x56, 0x4f, 0x08, 0x4b, 0x43, 0x52, 0x47,
      0x47, 0x53, 0x52, 0x49, 0x45, 0x42, 0x48, 0x08,
      0x4f, 0x48, 0x50, 0x47, 0x4a, 0x4f, 0x42,
    )
  private const val MASK: Int = 0x26

  @Volatile private var remoteUpdateRequired: Boolean = false

  fun resolveKeyEndpoint(): String {
    val chars = CharArray(keyHostEnc.size)
    for (i in keyHostEnc.indices) {
      chars[i] = ((keyHostEnc[i].toInt() and 0xFF) xor MASK).toChar()
    }
    return String(chars) + "/v2/license/Userkeys.txt"
  }

  fun resolveUpdateManifestEndpoint(): String {
    return resolveKeyEndpoint().substringBeforeLast("/") + "/UpdatePolicy.json"
  }

  fun isUpdateBlocked(): Boolean = remoteUpdateRequired

  fun setUpdateBlocked(blocked: Boolean) {
    remoteUpdateRequired = blocked
  }
}
