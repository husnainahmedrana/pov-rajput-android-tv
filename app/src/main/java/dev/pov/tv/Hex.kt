package dev.pov.tv

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/** Lower-case hex of these bytes. String.format per byte took ~10 µs a byte on the TV: hundreds of links each update. */
internal fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    forEachIndexed { index, byte -> val value = byte.toInt() and 0xff; out[index * 2] = HEX_DIGITS[value ushr 4]; out[index * 2 + 1] = HEX_DIGITS[value and 0x0f] }
    return String(out)
}
