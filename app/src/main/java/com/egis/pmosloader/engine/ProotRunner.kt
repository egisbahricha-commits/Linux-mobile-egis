package com.egis.pmosloader.engine

import android.content.Context
import android.util.Log
import com.egis.pmosloader.data.RootfsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

sealed class ProotLogEvent {
  data class Info(val message: String) : ProotLogEvent()
  data class Stdout(val line: String) : ProotLogEvent()
  data class Stderr(val line: String) : ProotLogEvent()
  data class Completed(val exitCode: Int) : ProotLogEvent()
  data class Error(val message: String) : ProotLogEvent()
}

class ProotRunner(private val context: Context) {

  private val activeProcess = AtomicReference<Process?>(null)
  private val _isRunning = MutableStateFlow(false)
  val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

  private val nativeLibDir: File
    get() = File(context.applicationInfo.nativeLibraryDir)

  private val prootBinary: File
    get() = File(nativeLibDir, "libproot.so")

  private val rootfsDir: File
    get() = File(context.filesDir, RootfsManager.ROOTFS_DIR_NAME)

  fun isProotBinaryPresent(): Boolean = prootBinary.exists() && prootBinary.canExecute()

  fun diagnosticBinarySummary(): String {
    val files = nativeLibDir.listFiles()?.map { it.name }?.sorted().orEmpty()
    return "nativeLibraryDir=${nativeLibDir.absolutePath} | files=${files.joinToString(", ")}"
  }

  fun runCommand(command: String = DEFAULT_TEST_COMMAND): Flow<ProotLogEvent> =
    channelFlow {
      if (_isRunning.value) {
        send(ProotLogEvent.Error("Proses PRoot masih berjalan. Hentikan proses terlebih dahulu."))
        return@channelFlow
      }

      val binary = prootBinary
      if (!binary.exists()) {
        send(
          ProotLogEvent.Error(
            "Binary libproot.so tidak ditemukan di ${binary.absolutePath}. " +
              "Pastikan file .so Termux proot arm64-v8a berada di app/src/main/jniLibs/arm64-v8a/."
          )
        )
        return@channelFlow
      }

      if (!rootfsDir.exists() || !rootfsDir.isDirectory) {
        send(ProotLogEvent.Error("Direktori rootfs belum tersedia: ${rootfsDir.absolutePath}"))
        return@channelFlow
      }

      _isRunning.value = true
      var process: Process? = null

      try {
        val prootArgs = buildList {
          add(binary.absolutePath)
          add("--link2symlink")
          add("-0")
          add("-r")
          add(rootfsDir.absolutePath)
          add("-b")
          add("/dev")
          add("-b")
          add("/proc")
          add("-b")
          add("/sys")
          add("-w")
          add("/root")
          add("/bin/sh")
          add("-c")
          add(command)
        }

        val pb = ProcessBuilder(prootArgs).directory(rootfsDir)

        val env = pb.environment()
        env["PROOT_TMP_DIR"] = context.cacheDir.absolutePath
        env["HOME"] = "/root"
        env["USER"] = "root"
        env["TERM"] = "xterm-256color"
        env["LANG"] = "C.UTF-8"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        val tallocLib = File(nativeLibDir, "libtalloc.so")
        env["LD_LIBRARY_PATH"] = if (tallocLib.exists()) nativeLibDir.absolutePath else ""

        // Jika loader PRoot dari Termux tersedia, arahkan agar kompatibel dengan W^X Android modern
        val loader = File(nativeLibDir, "libproot-loader.so")
        if (loader.exists()) {
          env["PROOT_LOADER"] = loader.absolutePath
        }
        val loader32 = File(nativeLibDir, "libproot-loader32.so")
        if (loader32.exists()) {
          env["PROOT_LOADER_32"] = loader32.absolutePath
        }

        send(ProotLogEvent.Info("[ProotRunner] Exec: ${prootArgs.joinToString(" ")}"))
        send(ProotLogEvent.Info("[ProotRunner] PROOT_TMP_DIR=${context.cacheDir.absolutePath}"))

        process = pb.start()
        activeProcess.set(process)

        val lineChannel = Channel<ProotLogEvent>(Channel.UNLIMITED)

        val stdoutJob = launch {
          BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
              line?.let { lineChannel.send(ProotLogEvent.Stdout(it)) }
            }
          }
        }

        val stderrJob = launch {
          BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
              line?.let { lineChannel.send(ProotLogEvent.Stderr(it)) }
            }
          }
        }

        val forwarderJob = launch {
          for (event in lineChannel) {
            send(event)
          }
        }

        stdoutJob.join()
        stderrJob.join()
        lineChannel.close()
        forwarderJob.join()

        val exitCode = process.waitFor()
        send(ProotLogEvent.Completed(exitCode))
      } catch (t: Throwable) {
        Log.e(TAG, "Gagal menjalankan PRoot", t)
        send(ProotLogEvent.Error("Eksekusi gagal: ${t.message ?: t.javaClass.simpleName}"))
      } finally {
        activeProcess.compareAndSet(process, null)
        process?.destroy()
        _isRunning.value = false
      }
    }.flowOn(Dispatchers.IO)

  fun stop(): Boolean {
    val process = activeProcess.getAndSet(null) ?: return false
    return try {
      process.destroy()
      if (!process.waitFor(1200, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
      }
      _isRunning.value = false
      true
    } catch (t: Throwable) {
      Log.w(TAG, "Gagal menghentikan proses PRoot", t)
      try {
        process.destroyForcibly()
      } catch (_: Exception) {
      }
      _isRunning.value = false
      false
    }
  }

  companion object {
    private const val TAG = "ProotRunner"
    const val DEFAULT_TEST_COMMAND = "uname -a && cat /etc/os-release && echo 'PROOT OK'"
  }
}
