package com.example.vpnygg.yggproc

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.vpnygg.engines.YggstackBridge
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_CLEAR_PROTECTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_GET_AVAILABILITY_ERROR
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_GET_PEERS
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_IS_RUNNING
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_PROTECT
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_RETRY_PEERS
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_SET_PROTECTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_START
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_STOP
import com.example.vpnygg.yggproc.YggBinderProtocol.PROTECTOR_DESCRIPTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.SERVICE_DESCRIPTOR
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Hosts the Yggstack gomobile runtime in the dedicated `:ygg` process.
 *
 * The main process owns the Android VpnService/TUN and Mihomo. Yggstack has
 * its own Go runtime, so it must live here — two Go runtimes in one process
 * corrupt each other's TLS register and signal handlers.
 *
 * Peer transport sockets are created by the native core inside this process.
 * Every socket that must bypass the TUN is duplicated and sent to the main
 * process through the protector binder, where `VpnService.protect(fd)` is
 * called.
 */
class YggProcessService : Service() {
    private val bridge = YggstackBridge()

    @Volatile
    private var protector: IBinder? = null

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                CMD_START -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    val config = data.readString().orEmpty()
                    val socks = data.readString().orEmpty()
                    val http = data.readString().orEmpty()
                    val dns = data.readString().orEmpty()
                    val result = runCatching {
                        bridge.startNative(
                            nativeConfigJson = config,
                            socks = socks,
                            http = http,
                            dns = dns,
                        )
                    }.getOrElse { Result.failure(it) }
                    val payload = result.fold(
                        onSuccess = { info ->
                            buildJsonObject {
                                put("ok", true)
                                put("address", info.address.orEmpty())
                                put("publicKey", info.publicKey.orEmpty())
                            }.toString()
                        },
                        onFailure = { error ->
                            buildJsonObject {
                                put("ok", false)
                                put("error", error.message ?: "Ошибка запуска Yggstack")
                            }.toString()
                        },
                    )
                    reply?.writeNoException()
                    reply?.writeString(payload)
                    return true
                }

                CMD_STOP -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    bridge.stop()
                    reply?.writeNoException()
                    return true
                }

                CMD_IS_RUNNING -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeInt(if (bridge.isRunning()) 1 else 0)
                    return true
                }

                CMD_GET_PEERS -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeString(bridge.getPeersJson())
                    return true
                }

                CMD_SET_PROTECTOR -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    setProtector(data.readStrongBinder())
                    reply?.writeNoException()
                    return true
                }

                CMD_CLEAR_PROTECTOR -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    setProtector(null)
                    reply?.writeNoException()
                    return true
                }

                CMD_GET_AVAILABILITY_ERROR -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeString(bridge.availabilityError)
                    return true
                }

                CMD_RETRY_PEERS -> {
                    data.enforceInterface(SERVICE_DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeInt(if (bridge.retryPeersNow()) 1 else 0)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Процесс Yggstack запущен")
    }

    override fun onDestroy() {
        runCatching { bridge.setProtectCallback(null) }
        runCatching { bridge.stop() }
        Log.i(TAG, "Процесс Yggstack остановлен")
        super.onDestroy()
    }

    private fun setProtector(remote: IBinder?) {
        protector = remote
        if (remote == null) {
            bridge.setProtectCallback(null)
        } else {
            // The native callback runs on Go worker threads in this process;
            // forward the fd to the VpnService owner.
            bridge.setProtectCallback { fd -> forwardProtect(fd) }
        }
    }

    /**
     * Duplicates [fd] so the main process gets a descriptor of its own for the
     * same socket, then asks it to call VpnService.protect. The original fd is
     * never closed here: the native core still owns it.
     */
    private fun forwardProtect(fd: Int): Boolean {
        val remote = protector ?: return true
        if (fd < 0) return false
        // fromFd() duplicates the descriptor internally (F_DUPFD_CLOEXEC),
        // so the native core keeps ownership of the original fd.
        val pfd = runCatching { ParcelFileDescriptor.fromFd(fd) }.getOrNull() ?: return false
        return try {
            protectThroughBinder(remote, pfd)
        } catch (t: Throwable) {
            // Never let an exception cross back into Go: that aborts the
            // runtime with "addspecial on invalid pointer".
            Log.w(TAG, "Не удалось защитить сокет Yggstack: ${t.message}")
            false
        } finally {
            runCatching { pfd.close() }
        }
    }

    private fun protectThroughBinder(remote: IBinder, pfd: ParcelFileDescriptor): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(PROTECTOR_DESCRIPTOR)
            pfd.writeToParcel(data, 0)
            if (!remote.transact(CMD_PROTECT, data, reply, 0)) {
                false
            } else {
                reply.readException()
                reply.readInt() != 0
            }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "VPNYGG-Ygg"
    }
}
