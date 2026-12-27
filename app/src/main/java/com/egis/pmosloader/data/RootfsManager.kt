package com.egis.pmosloader.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

class RootfsManager(private val context: Context) {

  val rootfsDir: File
    get() = File(context.filesDir, ROOTFS_DIR_NAME)

  fun checkRootfsInstalled(): Boolean {
    val root = rootfsDir
    if (!root.exists() || !root.isDirectory) return false

    val hasBin = Files.exists(File(root, "bin").toPath(), LinkOption.NOFOLLOW_LINKS)
    val hasEtc = Files.exists(File(root, "etc").toPath(), LinkOption.NOFOLLOW_LINKS)
    val hasLib = Files.exists(File(root, "lib").toPath(), LinkOption.NOFOLLOW_LINKS)
    val hasShell = Files.exists(File(root, "bin/sh").toPath(), LinkOption.NOFOLLOW_LINKS)
    return hasBin && hasEtc && hasLib && hasShell
  }

  suspend fun wipeRootfs(): Result<Boolean> = withContext(Dispatchers.IO) {
    runCatching {
      val root = rootfsDir
      if (!root.exists()) return@runCatching true

      Files.walkFileTree(
        root.toPath(),
        object : SimpleFileVisitor<Path>() {
          override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            try {
              Os.chmod(dir.toAbsolutePath().toString(), 448) // 0700 rwx------
            } catch (_: Exception) {
            }
            return FileVisitResult.CONTINUE
          }

          override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            try {
              if (!Files.isSymbolicLink(file)) {
                Os.chmod(file.toAbsolutePath().toString(), 384) // 0600 rw-------
              }
            } catch (_: Exception) {
            }
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
          }

          override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            Files.deleteIfExists(dir)
            return FileVisitResult.CONTINUE
          }
        }
      )
      !root.exists()
    }
  }

  suspend fun downloadAndInstallAlpine(
    branch: String = DEFAULT_ALPINE_BRANCH,
    onProgress: suspend (String) -> Unit
  ): Result<ExtractionSummary> = withContext(Dispatchers.IO) {
    runCatching {
      val baseUrl = "$ALPINE_MIRROR_BASE/$branch/releases/aarch64"
      val yamlUrl = "$baseUrl/latest-releases.yaml"
      onProgress("[Alpine] Mengambil metadata rilis dari $yamlUrl ...")

      val yamlText = fetchText(yamlUrl)
      val releaseInfo = parseMinirootfsRelease(yamlText)
        ?: throw IOException("Metadata alpine-minirootfs aarch64 tidak ditemukan di latest-releases.yaml")

      val tarballUrl = "$baseUrl/${releaseInfo.fileName}"
      val tempArchive = File(context.cacheDir, releaseInfo.fileName)
      onProgress("[Alpine] Mengunduh ${releaseInfo.fileName} ...")

      try {
        val actualSha256 = downloadFileWithSha256(tarballUrl, tempArchive, onProgress)
        if (releaseInfo.sha256 != null && !actualSha256.equals(releaseInfo.sha256, ignoreCase = true)) {
          throw IOException(
            "Verifikasi SHA-256 gagal! Expected=${releaseInfo.sha256}, Actual=$actualSha256"
          )
        }
        onProgress("[Alpine] SHA-256 terverifikasi: $actualSha256")

        tempArchive.inputStream().use { input ->
          extractFromStream(input, releaseInfo.fileName, onProgress)
        }
      } finally {
        tempArchive.delete()
      }
    }
  }

  suspend fun extractRootfs(
    uri: Uri,
    onProgress: suspend (String) -> Unit
  ): Result<ExtractionSummary> = withContext(Dispatchers.IO) {
    runCatching {
      val displayName = resolveDisplayName(uri) ?: "rootfs-archive"
      val rawStream = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Tidak dapat membuka stream dari URI SAF: $uri")

      rawStream.use { source ->
        extractFromStream(source, displayName, onProgress)
      }
    }
  }

  private suspend fun extractFromStream(
    source: InputStream,
    displayName: String,
    onProgress: suspend (String) -> Unit
  ): ExtractionSummary {
    onProgress("[RootfsManager] Memulai impor: $displayName")

    // Bersihkan container lama agar tidak ada sisa file yang korup
    if (rootfsDir.exists()) {
      onProgress("[RootfsManager] Membersihkan direktori rootfs lama...")
      wipeRootfs().getOrThrow()
    }

    if (!rootfsDir.mkdirs() && !rootfsDir.isDirectory) {
      throw IOException("Gagal membuat direktori tujuan: ${rootfsDir.absolutePath}")
    }

    val rootCanonical = rootfsDir.canonicalPath
    val deferredHardLinks = mutableListOf<Pair<File, File>>()
    var entryCount = 0
    var totalBytes = 0L
    var skippedSpecialNodes = 0

    val buffered = BufferedInputStream(source, BUFFER_SIZE)
    val compressionType = detectCompression(buffered, displayName)
    onProgress("[RootfsManager] Format terdeteksi: ${compressionType.label}")

    val decompressedStream: InputStream = when (compressionType) {
      CompressionType.GZIP -> GzipCompressorInputStream(buffered, true)
      CompressionType.ZSTD -> ZstdInputStream(buffered)
      CompressionType.TAR -> buffered
    }

    TarArchiveInputStream(decompressedStream).use { tarInput ->
          val copyBuffer = ByteArray(BUFFER_SIZE)
          var entry: TarArchiveEntry? = tarInput.nextEntry

          while (entry != null) {
            coroutineContext.ensureActive()

            val normalizedName = entry.name.trimStart('/', '.')
            if (normalizedName.isEmpty()) {
              entry = tarInput.nextEntry
              continue
            }

            val targetFile = File(rootfsDir, normalizedName)
            val targetCanonical = targetFile.canonicalPath
            if (
              targetCanonical != rootCanonical &&
                !targetCanonical.startsWith(rootCanonical + File.separator)
            ) {
              throw SecurityException("Path traversal terdeteksi di arsip: ${entry.name}")
            }

            when {
              entry.isDirectory -> {
                if (!targetFile.exists() && !targetFile.mkdirs()) {
                  throw IOException("Gagal membuat direktori: ${targetFile.absolutePath}")
                }
                applyPermissions(targetFile, entry.mode, isDirectory = true)
              }

              entry.isSymbolicLink -> {
                targetFile.parentFile?.mkdirs()
                Files.deleteIfExists(targetFile.toPath())
                Os.symlink(entry.linkName, targetFile.absolutePath)
              }

              entry.isLink -> {
                val linkTargetName = entry.linkName.trimStart('/', '.')
                val linkTargetFile = File(rootfsDir, linkTargetName)
                if (!linkTargetFile.canonicalPath.startsWith(rootCanonical + File.separator)) {
                  throw SecurityException("Hardlink traversal terdeteksi: ${entry.linkName}")
                }
                targetFile.parentFile?.mkdirs()
                deferredHardLinks.add(linkTargetFile to targetFile)
              }

              entry.isFile -> {
                targetFile.parentFile?.mkdirs()
                Files.deleteIfExists(targetFile.toPath())
                FileOutputStream(targetFile).use { out ->
                  var bytesRead: Int
                  while (tarInput.read(copyBuffer).also { bytesRead = it } != -1) {
                    out.write(copyBuffer, 0, bytesRead)
                    totalBytes += bytesRead
                  }
                }
                applyPermissions(targetFile, entry.mode, isDirectory = false)
              }

              else -> {
                // Node device (/dev/*) atau FIFO dilewati karena PRoot me-mount /dev dari host
                skippedSpecialNodes++
              }
            }

            entryCount++
            if (entryCount % 400 == 0) {
              val mb = totalBytes / (1024.0 * 1024.0)
              onProgress(
                "[RootfsManager] Mengekstrak $entryCount item (%.1f MB)...".format(mb)
              )
            }

            entry = tarInput.nextEntry
          }
        }

      // Proses hardlink setelah seluruh file reguler selesai diekstrak
      var hardLinkCount = 0
      for ((sourceFile, linkFile) in deferredHardLinks) {
        coroutineContext.ensureActive()
        if (Files.exists(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
          Files.deleteIfExists(linkFile.toPath())
          try {
            Os.link(sourceFile.absolutePath, linkFile.absolutePath)
          } catch (_: Exception) {
            sourceFile.copyTo(linkFile, overwrite = true)
          }
          hardLinkCount++
        }
      }

      ensureEssentialContainerDirs()

      val totalMb = totalBytes / (1024.0 * 1024.0)
      onProgress(
        "[RootfsManager] Selesai: $entryCount item diekstrak (%.2f MB), $hardLinkCount hardlink, $skippedSpecialNodes device node dilewati."
          .format(totalMb)
      )

      if (!checkRootfsInstalled()) {
        throw IOException(
          "Ekstraksi selesai tetapi struktur rootfs (bin/, etc/, lib/, dan /bin/sh) tidak lengkap. Pastikan arsip adalah rootfs Alpine/postmarketOS aarch64 yang valid."
        )
      }

      return ExtractionSummary(
        archiveName = displayName,
        extractedEntries = entryCount,
        extractedBytes = totalBytes
      )
  }

  private fun fetchText(urlString: String): String {
    val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
      connectTimeout = 20_000
      readTimeout = 30_000
      setRequestProperty("User-Agent", "PmosLoader-Android/1.0")
    }
    try {
      val code = conn.responseCode
      if (code !in 200..299) {
        throw IOException("HTTP $code saat mengakses $urlString")
      }
      return conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
      conn.disconnect()
    }
  }

  private suspend fun downloadFileWithSha256(
    urlString: String,
    destFile: File,
    onProgress: suspend (String) -> Unit
  ): String {
    val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
      connectTimeout = 20_000
      readTimeout = 60_000
      setRequestProperty("User-Agent", "PmosLoader-Android/1.0")
    }
    try {
      val code = conn.responseCode
      if (code !in 200..299) {
        throw IOException("HTTP $code saat mengunduh $urlString")
      }
      val totalLength = conn.contentLengthLong
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(BUFFER_SIZE)
      var downloaded = 0L
      var lastReportedMb = -1L

      conn.inputStream.use { input ->
        FileOutputStream(destFile).use { output ->
          var read: Int
          while (input.read(buffer).also { read = it } != -1) {
            coroutineContext.ensureActive()
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            downloaded += read
            val currentMb = downloaded / (1024L * 1024L)
            if (currentMb > lastReportedMb) {
              lastReportedMb = currentMb
              val progressText = if (totalLength > 0) {
                val pct = (downloaded * 100 / totalLength).coerceIn(0, 100)
                "[Alpine] Mengunduh: %.2f / %.2f MB (%d%%)".format(
                  downloaded / (1024.0 * 1024.0),
                  totalLength / (1024.0 * 1024.0),
                  pct
                )
              } else {
                "[Alpine] Mengunduh: %.2f MB".format(downloaded / (1024.0 * 1024.0))
              }
              onProgress(progressText)
            }
          }
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    } finally {
      conn.disconnect()
    }
  }

  private fun parseMinirootfsRelease(yamlText: String): AlpineReleaseInfo? {
    val blocks = yamlText.split(Regex("(?m)^\\s*-\\s*$"))
    for (block in blocks) {
      if (Regex("(?m)^\\s*flavor:\\s*alpine-minirootfs\\s*$").containsMatchIn(block)) {
        val fileName = Regex("(?m)^\\s*file:\\s*(\\S+)\\s*$").find(block)?.groupValues?.get(1)
        val sha256 = Regex("(?m)^\\s*sha256:\\s*([0-9a-fA-F]{64})\\s*$").find(block)?.groupValues?.get(1)
        if (!fileName.isNullOrBlank()) {
          return AlpineReleaseInfo(fileName = fileName, sha256 = sha256)
        }
      }
    }
    return null
  }

  private data class AlpineReleaseInfo(
    val fileName: String,
    val sha256: String?
  )

  private fun ensureEssentialContainerDirs() {
    val rootHome = File(rootfsDir, "root")
    if (!rootHome.exists()) rootHome.mkdirs()

    val tmpDir = File(rootfsDir, "tmp")
    if (!tmpDir.exists()) tmpDir.mkdirs()
    try {
      Os.chmod(tmpDir.absolutePath, 511) // 0777
    } catch (_: Exception) {
    }

    val etcDir = File(rootfsDir, "etc")
    if (etcDir.isDirectory) {
      val resolvConf = File(etcDir, "resolv.conf")
      if (!Files.exists(resolvConf.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        resolvConf.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
      }
    }
  }

  private fun applyPermissions(file: File, tarMode: Int, isDirectory: Boolean) {
    val rawPerm = tarMode and 511 // 0777
    // Pastikan owner minimal punya rw (atau rwx untuk direktori) agar aplikasi tetap bisa mengelola/menghapus
    val safePerm = if (isDirectory) {
      rawPerm or 448 // u+rwx
    } else {
      rawPerm or 384 // u+rw
    }
    try {
      Os.chmod(file.absolutePath, safePerm)
    } catch (_: Exception) {
    }
  }

  private fun detectCompression(stream: BufferedInputStream, fileName: String): CompressionType {
    stream.mark(8)
    val header = ByteArray(6)
    val read = stream.read(header)
    stream.reset()

    if (read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
      return CompressionType.GZIP
    }
    if (
      read >= 4 &&
        header[0] == 0x28.toByte() &&
        header[1] == 0xB5.toByte() &&
        header[2] == 0x2F.toByte() &&
        header[3] == 0xFD.toByte()
    ) {
      return CompressionType.ZSTD
    }

    val lower = fileName.lowercase()
    return when {
      lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> CompressionType.GZIP
      lower.endsWith(".tar.zst") || lower.endsWith(".tzst") || lower.endsWith(".zst") ->
        CompressionType.ZSTD
      else -> CompressionType.TAR
    }
  }

  private fun resolveDisplayName(uri: Uri): String? {
    if (uri.scheme == "file") return uri.lastPathSegment
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { cursor ->
        if (cursor.moveToFirst()) {
          val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (index >= 0) return cursor.getString(index)
        }
      }
    return uri.lastPathSegment
  }

  private enum class CompressionType(val label: String) {
    GZIP("GZIP (.tar.gz)"),
    ZSTD("Zstandard (.tar.zst)"),
    TAR("TAR tanpa kompresi")
  }

  data class ExtractionSummary(
    val archiveName: String,
    val extractedEntries: Int,
    val extractedBytes: Long
  )

  companion object {
    const val ROOTFS_DIR_NAME = "pmos-rootfs"
    private const val ALPINE_MIRROR_BASE = "https://dl-cdn.alpinelinux.org/alpine"
    private const val DEFAULT_ALPINE_BRANCH = "latest-stable"
    private const val BUFFER_SIZE = 64 * 1024
  }
}
