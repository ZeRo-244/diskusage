package com.google.android.diskusage.datasource.fast

import com.google.android.diskusage.utils.AppHelper.appContext
import com.google.android.diskusage.utils.DeviceHelper.isDeviceRooted
import org.jetbrains.annotations.Contract
import java.io.IOException
import java.io.InputStream

class NativeScannerStream(private val process: Process) :
    InputStream() {
    private val input = process.inputStream

    @Throws(IOException::class)
    override fun read(): Int {
        return input.read()
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray): Int {
        return input.read(buffer)
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, byteOffset: Int, byteCount: Int): Int {
        return input.read(buffer, byteOffset, byteCount)
    }

    @Throws(IOException::class)
    override fun close() {
        input.close()
        try {
            process.waitFor()
        } catch (e: InterruptedException) {
            throw IOException(e.message)
        }
    }

    companion object Factory {
        private const val LIBSCAN = "libscan.so"
        private val libscanPath = "${appContext.applicationInfo.nativeLibraryDir}/${LIBSCAN}"

        @JvmStatic
        @Contract("_, _ -> new")
        @Throws(IOException::class, InterruptedException::class)
        fun create(path: String, rootRequired: Boolean): NativeScannerStream {
            return runScanner(path, rootRequired)
        }

        @Contract("_, _ -> new")
        @Throws(IOException::class, InterruptedException::class)
        private fun runScanner(root: String, rootRequired: Boolean): NativeScannerStream {
            val process = if (!(rootRequired && isDeviceRooted())) {
                Runtime.getRuntime().exec(arrayOf(libscanPath, root))
            } else {
                // Run in the global mount namespace (--mount-master). In the app's own
                // namespace /data/data (and similar) are separate tmpfs mounts, so the
                // scanner's same-filesystem check skips them; the global namespace exposes
                // them as the real underlying filesystem so they get scanned.
                arrayOf("su", "/system/bin/su", "/system/xbin/su").firstNotNullOf { su ->
                    runCatching {
                        Runtime.getRuntime().exec(arrayOf(su, "--mount-master"))
                    }.getOrNull()
                }.also {
                    it.outputStream.use { o ->
                        o.write("$libscanPath $root".toByteArray())
                        o.flush()
                    }
                }
            }
            return NativeScannerStream(process)
        }
    }
}
