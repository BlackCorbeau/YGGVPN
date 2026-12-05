package com.example.vpnygg.util

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Hex string must have even length" }
    return ByteArray(length / 2) { index ->
        substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
