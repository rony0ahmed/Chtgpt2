package com.example.security

import com.example.engine.RuntimeAssetSegments
import com.example.model.NetProtocolTokens
import com.example.storage.RemoteStorageNodes
import com.example.ui.theme.DisplayChannelTokens
import java.util.Arrays

internal object RuntimeEndpointAssembler {

  fun buildKeyApiUrl(): String {
    return buildGitHubApiUrl(RuntimeAssetSegments.keyDocSegment())
  }

  fun buildKeyRawUrl(timestampMs: Long): String {
    return buildGitHubRawUrl(RuntimeAssetSegments.keyDocSegment(), timestampMs)
  }

  fun buildUpdateApiUrl(): String {
    return buildGitHubApiUrl(RemoteStorageNodes.updateDocSegment())
  }

  fun buildUpdateRawUrl(timestampMs: Long): String {
    return buildGitHubRawUrl(RemoteStorageNodes.updateDocSegment(), timestampMs)
  }

  fun buildTelegramFallbackUrl(): String {
    val bytes = DisplayChannelTokens.updateChannelSegment()
    return try {
      String(bytes, Charsets.UTF_8)
    } finally {
      Arrays.fill(bytes, 0.toByte())
    }
  }

  fun decodeExpectedCertHex(): String {
    val bytes = RuntimeAssetSegments.certFingerprintBytes()
    return try {
      String(bytes, Charsets.UTF_8)
    } finally {
      Arrays.fill(bytes, 0.toByte())
    }
  }

  fun decodeProbeTokens(): List<String> {
    val rawList =
      listOf(
        RuntimeAssetSegments.probeF1(),
        RuntimeAssetSegments.probeF2(),
        RuntimeAssetSegments.probeF3(),
        RuntimeAssetSegments.probeX1(),
        RuntimeAssetSegments.probeX2(),
        RuntimeAssetSegments.probeX3(),
      )
    return try {
      rawList.map { String(it, Charsets.UTF_8) }
    } finally {
      rawList.forEach { Arrays.fill(it, 0.toByte()) }
    }
  }

  private fun buildGitHubApiUrl(fileSegment: ByteArray): String {
    val parts =
      listOf(
        NetProtocolTokens.schemeSegment(),
        RemoteStorageNodes.apiHostSegment(),
        RemoteStorageNodes.reposBaseSegment(),
        RemoteStorageNodes.ownerSegment(),
        NetProtocolTokens.dividerSegment(),
        RuntimeAssetSegments.repoNameSegment(),
        NetProtocolTokens.contentPrefixSegment(),
        fileSegment,
        NetProtocolTokens.refQuerySegment(),
        NetProtocolTokens.branchSegment(),
      )
    return joinAndWipe(parts)
  }

  private fun buildGitHubRawUrl(fileSegment: ByteArray, timestampMs: Long): String {
    val querySuffix = "?t=$timestampMs".toByteArray(Charsets.UTF_8)
    val parts =
      listOf(
        NetProtocolTokens.schemeSegment(),
        DisplayChannelTokens.rawHostSegment(),
        NetProtocolTokens.dividerSegment(),
        RemoteStorageNodes.ownerSegment(),
        NetProtocolTokens.dividerSegment(),
        RuntimeAssetSegments.repoNameSegment(),
        NetProtocolTokens.dividerSegment(),
        NetProtocolTokens.branchSegment(),
        NetProtocolTokens.dividerSegment(),
        fileSegment,
        querySuffix,
      )
    return joinAndWipe(parts)
  }

  private fun joinAndWipe(parts: List<ByteArray>): String {
    var totalLen = 0
    for (p in parts) totalLen += p.size
    val chars = CharArray(totalLen)
    var cursor = 0
    return try {
      for (p in parts) {
        for (b in p) {
          chars[cursor++] = (b.toInt() and 0xFF).toChar()
        }
      }
      String(chars)
    } finally {
      for (p in parts) Arrays.fill(p, 0.toByte())
      Arrays.fill(chars, '\u0000')
    }
  }
}
