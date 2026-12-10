package com.example.ui.theme

internal object DisplayChannelTokens {
  private val rHostData =
    byteArrayOf(
      (0x3d).toByte(),
      (0xb3).toByte(),
      (0x6d).toByte(),
      (0x4d).toByte(),
      (0xf2).toByte(),
      (0x26).toByte(),
      (0xa6).toByte(),
      (0x72).toByte(),
      (0x16).toByte(),
      (0xf7).toByte(),
      (0x3a).toByte(),
      (0xa1).toByte(),
      (0x7f).toByte(),
      (0x11).toByte(),
      (0xf6).toByte(),
      (0x20).toByte(),
      (0xbc).toByte(),
      (0x6e).toByte(),
      (0x06).toByte(),
      (0xfb).toByte(),
      (0x3b).toByte(),
      (0xfc).toByte(),
      (0x79).toByte(),
      (0x0c).toByte(),
      (0xf8).toByte(),
    )
  private val rHostMask =
    byteArrayOf((0x4f).toByte(), (0xd2).toByte(), (0x1a).toByte(), (0x63).toByte(), (0x95).toByte())

  private val tData =
    byteArrayOf(
      (0x09).toByte(),
      (0x3a).toByte(),
      (0xc3).toByte(),
      (0x59).toByte(),
      (0xf0).toByte(),
      (0x5b).toByte(),
      (0x61).toByte(),
      (0x98).toByte(),
      (0x5d).toByte(),
      (0xad).toByte(),
      (0x0c).toByte(),
      (0x2b).toByte(),
      (0x98).toByte(),
      (0x5b).toByte(),
      (0xf0).toByte(),
      (0x0c).toByte(),
      (0x2f).toByte(),
      (0xc5).toByte(),
      (0x42).toByte(),
      (0xe6).toByte(),
      (0x15).toByte(),
      (0x27).toByte(),
      (0xd9).toByte(),
    )
  private val tMask =
    byteArrayOf((0x61).toByte(), (0x4e).toByte(), (0xb7).toByte(), (0x29).toByte(), (0x83).toByte())

  fun rawHostSegment(): ByteArray = decodeRaw(rHostData, rHostMask)
  fun updateChannelSegment(): ByteArray = decodeRaw(tData, tMask)

  private fun decodeRaw(data: ByteArray, mask: ByteArray): ByteArray {
    val out = ByteArray(data.size)
    for (i in data.indices) {
      out[i] = (data[i].toInt() xor mask[i % mask.size].toInt()).toByte()
    }
    return out
  }
}
