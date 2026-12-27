package com.egis.pmosloader

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.egis.pmosloader.data.RootfsManager
import com.egis.pmosloader.databinding.ActivityMainBinding
import com.egis.pmosloader.engine.ProotLogEvent
import com.egis.pmosloader.engine.ProotRunner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

  private lateinit var binding: ActivityMainBinding
  private lateinit var rootfsManager: RootfsManager
  private lateinit var prootRunner: ProotRunner

  private var isExtracting = false
  private var prootJob: Job? = null
  private val logBuilder = StringBuilder()
  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  private val prefs by lazy {
    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  private val rootfsPickerLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
      if (uri != null) {
        importRootfsArchive(uri)
      } else {
        appendConsoleLog("[SAF] Pemilihan arsip dibatalkan.")
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    applySavedThemePreference()
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    binding = ActivityMainBinding.inflate(layoutInflater)
    setContentView(binding.root)

    applyWindowInsets()

    rootfsManager = RootfsManager(applicationContext)
    prootRunner = ProotRunner(applicationContext)

    setupListeners()
    observeRunnerState()
    refreshContainerUi()
    logStartupDiagnostics()
  }

  override fun onDestroy() {
    super.onDestroy()
    if (isFinishing) {
      prootRunner.stop()
    }
  }

  private fun applyWindowInsets() {
    val initialLeft = binding.rootContainer.paddingLeft
    val initialTop = binding.rootContainer.paddingTop
    val initialRight = binding.rootContainer.paddingRight
    val initialBottom = binding.rootContainer.paddingBottom

    ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
      val insets =
        windowInsets.getInsets(
          WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
      view.updatePadding(
        left = initialLeft + insets.left,
        top = initialTop + insets.top,
        right = initialRight + insets.right,
        bottom = initialBottom + insets.bottom
      )
      windowInsets
    }
  }

  private fun setupListeners() {
    binding.btnToggleTheme.setOnClickListener {
      toggleLightDarkTheme()
    }

    binding.btnDownloadAlpine.setOnClickListener {
      downloadAndInstallAlpine()
    }

    binding.btnImportRootfs.setOnClickListener {
      rootfsPickerLauncher.launch(arrayOf("*/*"))
    }

    binding.btnRunProotTest.setOnClickListener {
      runProotTest()
    }

    binding.btnStopProcess.setOnClickListener {
      stopProotProcess()
    }

    binding.btnWipeContainer.setOnClickListener {
      confirmWipeContainer()
    }

    binding.btnClearLog.setOnClickListener {
      logBuilder.clear()
      binding.tvConsoleLog.text = getString(R.string.console_initial_hint)
    }
  }

  private fun observeRunnerState() {
    lifecycleScope.launch {
      prootRunner.isRunning.collectLatest {
        refreshContainerUi()
      }
    }
  }

  private fun downloadAndInstallAlpine() {
    if (isExtracting || prootRunner.isRunning.value) {
      appendConsoleLog("[WARN] Tunggu proses lain selesai sebelum mengunduh rootfs.")
      return
    }

    isExtracting = true
    refreshContainerUi()

    lifecycleScope.launch {
      val result =
        rootfsManager.downloadAndInstallAlpine { progressMsg ->
          runOnUiThread { appendConsoleLog(progressMsg) }
        }

      result
        .onSuccess { summary ->
          appendConsoleLog(
            "[OK] Container siap: ${summary.archiveName} (${summary.extractedEntries} entri)."
          )
        }
        .onFailure { error ->
          appendConsoleLog("[ERROR] Gagal mengunduh/memasang Alpine: ${error.message}")
        }

      isExtracting = false
      refreshContainerUi()
    }
  }

  private fun importRootfsArchive(uri: Uri) {
    if (isExtracting || prootRunner.isRunning.value) {
      appendConsoleLog("[WARN] Tunggu proses lain selesai sebelum mengimpor rootfs.")
      return
    }

    isExtracting = true
    refreshContainerUi()

    lifecycleScope.launch {
      val result =
        rootfsManager.extractRootfs(uri) { progressMsg ->
          runOnUiThread { appendConsoleLog(progressMsg) }
        }

      result
        .onSuccess { summary ->
          appendConsoleLog(
            "[OK] Container siap: ${summary.archiveName} (${summary.extractedEntries} entri)."
          )
        }
        .onFailure { error ->
          appendConsoleLog("[ERROR] Gagal mengekstrak rootfs: ${error.message}")
        }

      isExtracting = false
      refreshContainerUi()
    }
  }

  private fun runProotTest() {
    if (!rootfsManager.checkRootfsInstalled()) {
      appendConsoleLog("[WARN] Rootfs belum terpasang. Impor arsip .tar.gz / .tar.zst terlebih dahulu.")
      return
    }
    if (!prootRunner.isProotBinaryPresent()) {
      appendConsoleLog("[ERROR] ${getString(R.string.proot_missing_warning)}")
      appendConsoleLog("[DIAG] ${prootRunner.diagnosticBinarySummary()}")
      return
    }

    prootJob?.cancel()
    appendConsoleLog("=== Memulai Uji PRoot ===")

    prootJob =
      lifecycleScope.launch {
        prootRunner.runCommand(ProotRunner.DEFAULT_TEST_COMMAND).collect { event ->
          when (event) {
            is ProotLogEvent.Info -> appendConsoleLog(event.message)
            is ProotLogEvent.Stdout -> appendConsoleLog(event.line)
            is ProotLogEvent.Stderr -> appendConsoleLog("[STDERR] ${event.line}")
            is ProotLogEvent.Completed -> {
              appendConsoleLog("=== Proses selesai dengan exit code ${event.exitCode} ===")
              refreshContainerUi()
            }
            is ProotLogEvent.Error -> {
              appendConsoleLog("[ERROR] ${event.message}")
              refreshContainerUi()
            }
          }
        }
      }
  }

  private fun stopProotProcess() {
    val stopped = prootRunner.stop()
    prootJob?.cancel()
    prootJob = null
    if (stopped) {
      appendConsoleLog("[ProotRunner] Proses dihentikan oleh pengguna.")
    } else {
      appendConsoleLog("[ProotRunner] Tidak ada proses aktif yang perlu dihentikan.")
    }
    refreshContainerUi()
  }

  private fun confirmWipeContainer() {
    if (isExtracting || prootRunner.isRunning.value) {
      appendConsoleLog("[WARN] Hentikan proses terlebih dahulu sebelum menghapus container.")
      return
    }

    MaterialAlertDialogBuilder(this)
      .setTitle(R.string.dialog_wipe_title)
      .setMessage(R.string.dialog_wipe_message)
      .setNegativeButton(R.string.dialog_cancel, null)
      .setPositiveButton(R.string.dialog_confirm_wipe) { _, _ ->
        lifecycleScope.launch {
          appendConsoleLog("[RootfsManager] Menghapus data container...")
          rootfsManager
            .wipeRootfs()
            .onSuccess {
              appendConsoleLog("[OK] Data container berhasil dihapus.")
            }
            .onFailure { err ->
              appendConsoleLog("[ERROR] Gagal menghapus container: ${err.message}")
            }
          refreshContainerUi()
        }
      }
      .show()
  }

  private fun refreshContainerUi() {
    val installed = rootfsManager.checkRootfsInstalled()
    val running = prootRunner.isRunning.value
    val prootReady = prootRunner.isProotBinaryPresent()

    val statusText: String
    val badgeBgColor: Int
    val badgeFgColor: Int

    when {
      isExtracting -> {
        statusText = getString(R.string.status_extracting)
        badgeBgColor = ContextCompat.getColor(this, R.color.status_uninstalled_bg)
        badgeFgColor = ContextCompat.getColor(this, R.color.status_uninstalled_fg)
      }
      running -> {
        statusText = getString(R.string.status_running)
        badgeBgColor = ContextCompat.getColor(this, R.color.status_running_bg)
        badgeFgColor = ContextCompat.getColor(this, R.color.status_running_fg)
      }
      installed -> {
        statusText = getString(R.string.status_ready)
        badgeBgColor = ContextCompat.getColor(this, R.color.status_ready_bg)
        badgeFgColor = ContextCompat.getColor(this, R.color.status_ready_fg)
      }
      else -> {
        statusText = getString(R.string.status_uninstalled)
        badgeBgColor = ContextCompat.getColor(this, R.color.status_uninstalled_bg)
        badgeFgColor = ContextCompat.getColor(this, R.color.status_uninstalled_fg)
      }
    }

    binding.tvStatusBadge.text = statusText
    binding.tvStatusBadge.backgroundTintList = ColorStateList.valueOf(badgeBgColor)
    binding.tvStatusBadge.setTextColor(badgeFgColor)

    val prootLabel = if (prootReady) "libproot.so: Terdeteksi" else "libproot.so: Belum ada"
    val rootfsLabel = if (installed) "rootfs: Terpasang" else "rootfs: Kosong"
    binding.tvBinaryInfo.text = "$prootLabel  |  $rootfsLabel"

    binding.progressExtraction.visibility = if (isExtracting) View.VISIBLE else View.GONE
    binding.btnDownloadAlpine.isEnabled = !isExtracting && !running
    binding.btnImportRootfs.isEnabled = !isExtracting && !running
    binding.btnRunProotTest.isEnabled = installed && !isExtracting && !running
    binding.btnStopProcess.isEnabled = running
    binding.btnWipeContainer.isEnabled = installed && !isExtracting && !running
  }

  private fun logStartupDiagnostics() {
    if (!prootRunner.isProotBinaryPresent()) {
      appendConsoleLog("[WARN] ${getString(R.string.proot_missing_warning)}")
    } else {
      appendConsoleLog("[INIT] libproot.so terdeteksi di nativeLibraryDir.")
    }
    appendConsoleLog("[INIT] Target rootfs: ${rootfsManager.rootfsDir.absolutePath}")
  }

  private fun appendConsoleLog(line: String) {
    val stamp = timeFormat.format(Date())
    if (logBuilder.isNotEmpty()) {
      logBuilder.append('\n')
    }
    logBuilder.append('[').append(stamp).append("] ").append(line)

    // Batasi buffer log agar memori tetap ringan saat streaming panjang
    if (logBuilder.length > MAX_LOG_CHARS) {
      logBuilder.delete(0, logBuilder.length - MAX_LOG_CHARS)
    }

    binding.tvConsoleLog.text = logBuilder.toString()
    binding.consoleScrollView.post {
      binding.consoleScrollView.fullScroll(View.FOCUS_DOWN)
    }
  }

  private fun applySavedThemePreference() {
    val savedMode = prefs.getInt(KEY_NIGHT_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    if (AppCompatDelegate.getDefaultNightMode() != savedMode) {
      AppCompatDelegate.setDefaultNightMode(savedMode)
    }
  }

  private fun toggleLightDarkTheme() {
    val currentNightFlags =
      resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val nextMode =
      if (currentNightFlags == Configuration.UI_MODE_NIGHT_YES) {
        AppCompatDelegate.MODE_NIGHT_NO
      } else {
        AppCompatDelegate.MODE_NIGHT_YES
      }
    prefs.edit().putInt(KEY_NIGHT_MODE, nextMode).apply()
    AppCompatDelegate.setDefaultNightMode(nextMode)
  }

  companion object {
    private const val PREFS_NAME = "pmos_loader_prefs"
    private const val KEY_NIGHT_MODE = "night_mode"
    private const val MAX_LOG_CHARS = 32_000
  }
}
