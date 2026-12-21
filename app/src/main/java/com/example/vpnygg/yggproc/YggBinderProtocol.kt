package com.example.vpnygg.yggproc

import android.os.IBinder

/**
 * Hand-written Binder wire protocol for the `:ygg` process.
 *
 * AIDL would be nicer, but the build host cannot execute the dynamically
 * linked `aidl` binary from the Android SDK. The protocol is tiny: a handful
 * of commands plus one file-descriptor callback used for socket protection.
 *
 * Both sides of the protocol live in this APK, so only the transaction codes
 * and interface tokens have to stay in sync.
 */
internal object YggBinderProtocol {
    const val SERVICE_DESCRIPTOR = "com.example.vpnygg.yggproc.IYggService"
    const val PROTECTOR_DESCRIPTOR = "com.example.vpnygg.yggproc.IYggProtector"

    // YggService commands.
    const val CMD_START = IBinder.FIRST_CALL_TRANSACTION
    const val CMD_STOP = IBinder.FIRST_CALL_TRANSACTION + 1
    const val CMD_IS_RUNNING = IBinder.FIRST_CALL_TRANSACTION + 2
    const val CMD_GET_PEERS = IBinder.FIRST_CALL_TRANSACTION + 3
    const val CMD_SET_PROTECTOR = IBinder.FIRST_CALL_TRANSACTION + 4
    const val CMD_CLEAR_PROTECTOR = IBinder.FIRST_CALL_TRANSACTION + 5
    const val CMD_GET_AVAILABILITY_ERROR = IBinder.FIRST_CALL_TRANSACTION + 6
    const val CMD_RETRY_PEERS = IBinder.FIRST_CALL_TRANSACTION + 7

    // Protector callback command (separate binder, separate descriptor).
    const val CMD_PROTECT = IBinder.FIRST_CALL_TRANSACTION
}
