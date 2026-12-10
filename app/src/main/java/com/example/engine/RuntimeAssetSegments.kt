package com.example.engine

internal object RuntimeAssetSegments {
  private val nData =
    byteArrayOf(
      (0x27).toByte(),
      (0x7b).toByte(),
      (0xec).toByte(),
      (0x19).toByte(),
      (0x26).toByte(),
      (0x74).toByte(),
      (0xec).toByte(),
      (0x0b).toByte(),
      (0x22).toByte(),
      (0x79).toByte(),
      (0x80).toByte(),
      (0x02).toByte(),
    )
  private val nMask = byteArrayOf((0x6e).toByte(), (0x35).toByte(), (0xc1).toByte(), (0x4a).toByte())

  private val kData =
    byteArrayOf(
      (0x6e).toByte(),
      (0xf7).toByte(),
      (0x37).toByte(),
      (0x93).toByte(),
      (0x50).toByte(),
      (0xe1).toByte(),
      (0x2b).toByte(),
      (0xcf).toByte(),
      (0x4f).toByte(),
      (0xfc).toByte(),
      (0x26).toByte(),
    )
  private val kMask = byteArrayOf((0x3b).toByte(), (0x84).toByte(), (0x52).toByte(), (0xe1).toByte())

  private val cData =
    byteArrayOf(
      (0x5b).toByte(),
      (0x31).toByte(),
      (0x9d).toByte(),
      (0x13).toByte(),
      (0xc9).toByte(),
      (0x5d).toByte(),
      (0x40).toByte(),
      (0xea).toByte(),
      (0x63).toByte(),
      (0xb8).toByte(),
      (0x2f).toByte(),
      (0x46).toByte(),
      (0xea).toByte(),
      (0x6e).toByte(),
      (0xb8).toByte(),
      (0x5c).toByte(),
      (0x47).toByte(),
      (0x99).toByte(),
      (0x66).toByte(),
      (0xbb).toByte(),
      (0x2c).toByte(),
      (0x47).toByte(),
      (0xed).toByte(),
      (0x65).toByte(),
      (0xcc).toByte(),
      (0x2d).toByte(),
      (0x46).toByte(),
      (0x9d).toByte(),
      (0x63).toByte(),
      (0xcb).toByte(),
      (0x2a).toByte(),
      (0x40).toByte(),
      (0xeb).toByte(),
      (0x65).toByte(),
      (0xbd).toByte(),
      (0x5a).toByte(),
      (0x44).toByte(),
      (0x91).toByte(),
      (0x6f).toByte(),
      (0xb5).toByte(),
      (0x5d).toByte(),
      (0x44).toByte(),
      (0x9f).toByte(),
      (0x10).toByte(),
      (0xbe).toByte(),
      (0x2d).toByte(),
      (0x4a).toByte(),
      (0x98).toByte(),
      (0x13).toByte(),
      (0xb9).toByte(),
      (0x5d).toByte(),
      (0x36).toByte(),
      (0xef).toByte(),
      (0x14).toByte(),
      (0xcb).toByte(),
      (0x26).toByte(),
      (0x40).toByte(),
      (0x9c).toByte(),
      (0x62).toByte(),
      (0xcb).toByte(),
      (0x2c).toByte(),
      (0x4a).toByte(),
      (0x9d).toByte(),
      (0x64).toByte(),
    )
  private val cMask =
    byteArrayOf((0x1f).toByte(), (0x73).toByte(), (0xa9).toByte(), (0x56).toByte(), (0x8d).toByte())

  private val f1Data =
    byteArrayOf((0x33).toByte(), (0x6e).toByte(), (0xe3).toByte(), (0x31).toByte(), (0x7d).toByte())
  private val f1Mask = byteArrayOf((0x55).toByte(), (0x1c).toByte(), (0x8a).toByte())

  private val f2Data =
    byteArrayOf(
      (0x4d).toByte(),
      (0xe6).toByte(),
      (0x23).toByte(),
      (0x5c).toByte(),
      (0x40).toByte(),
      (0xe0).toByte(),
      (0x63).toByte(),
      (0x1d).toByte(),
      (0x45).toByte(),
      (0xfc).toByte(),
      (0x3e).toByte(),
    )
  private val f2Mask = byteArrayOf((0x2a).toByte(), (0x93).toByte(), (0x4e).toByte(), (0x71).toByte())

  private val f3Data =
    byteArrayOf(
      (0x11).toByte(),
      (0x7c).toByte(),
      (0x81).toByte(),
      (0x22).toByte(),
      (0x11).toByte(),
      (0x70).toByte(),
      (0xcb).toByte(),
      (0x25).toByte(),
      (0x4d).toByte(),
      (0x6a).toByte(),
      (0xca).toByte(),
      (0x36).toByte(),
      (0x15).toByte(),
      (0x7c).toByte(),
      (0xdd).toByte(),
    )
  private val f3Mask = byteArrayOf((0x63).toByte(), (0x19).toByte(), (0xaf).toByte(), (0x44).toByte())

  private val x1Data =
    byteArrayOf(
      (0x58).toByte(),
      (0xe4).toByte(),
      (0x78).toByte(),
      (0x5d).toByte(),
      (0xf6).toByte(),
      (0x5e).toByte(),
      (0xf7).toByte(),
      (0x78).toByte(),
      (0x4e).toByte(),
      (0xf7).toByte(),
      (0x58).toByte(),
      (0xf3).toByte(),
      (0x39).toByte(),
      (0x46).toByte(),
      (0xfd).toByte(),
      (0x12).toByte(),
      (0xf9).toByte(),
      (0x26).toByte(),
      (0x40).toByte(),
      (0xea).toByte(),
      (0x59).toByte(),
      (0xe5).toByte(),
      (0x78).toByte(),
      (0x77).toByte(),
      (0xe9).toByte(),
      (0x53).toByte(),
      (0xf2).toByte(),
      (0x33).toByte(),
      (0x4b).toByte(),
      (0xdb).toByte(),
      (0x4e).toByte(),
      (0xe8).toByte(),
      (0x32).toByte(),
      (0x48).toByte(),
      (0xfc).toByte(),
    )
  private val x1Mask =
    byteArrayOf((0x3c).toByte(), (0x81).toByte(), (0x56).toByte(), (0x2f).toByte(), (0x99).toByte())

  private val x2Data =
    byteArrayOf(
      (0x09).toByte(),
      (0x5b).toByte(),
      (0xab).toByte(),
      (0x02).toByte(),
      (0x4e).toByte(),
      (0xa0).toByte(),
    )
  private val x2Mask = byteArrayOf((0x71).toByte(), (0x2b).toByte(), (0xc4).toByte())

  private val x3Data =
    byteArrayOf(
      (0x25).toByte(),
      (0xe9).toByte(),
      (0x41).toByte(),
      (0x26).toByte(),
      (0xe9).toByte(),
      (0x54).toByte(),
      (0x2d).toByte(),
    )
  private val x3Mask = byteArrayOf((0x49).toByte(), (0x9a).toByte(), (0x31).toByte())

  fun repoNameSegment(): ByteArray = decodeRaw(nData, nMask)
  fun keyDocSegment(): ByteArray = decodeRaw(kData, kMask)
  fun certFingerprintBytes(): ByteArray = decodeRaw(cData, cMask)
  fun probeF1(): ByteArray = decodeRaw(f1Data, f1Mask)
  fun probeF2(): ByteArray = decodeRaw(f2Data, f2Mask)
  fun probeF3(): ByteArray = decodeRaw(f3Data, f3Mask)
  fun probeX1(): ByteArray = decodeRaw(x1Data, x1Mask)
  fun probeX2(): ByteArray = decodeRaw(x2Data, x2Mask)
  fun probeX3(): ByteArray = decodeRaw(x3Data, x3Mask)

  private fun decodeRaw(data: ByteArray, mask: ByteArray): ByteArray {
    val out = ByteArray(data.size)
    for (i in data.indices) {
      out[i] = (data[i].toInt() xor mask[i % mask.size].toInt()).toByte()
    }
    return out
  }
}
