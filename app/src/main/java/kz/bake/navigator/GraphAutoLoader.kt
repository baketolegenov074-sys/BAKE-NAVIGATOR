package kz.bake.navigator

import android.content.Context
import android.os.Environment
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Finds the pre-downloaded BAKEIDX1 graph on shared storage and downloads it
 * from a GitHub Release only when no valid local copy exists.
 */
internal class GraphAutoLoader(context: Context) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    fun findExistingGraph(includeExternalStorage: Boolean): File? {
        val searchDirectories = ArrayList<File>()
        if (includeExternalStorage) {
            @Suppress("DEPRECATION")
            val externalRoot = Environment.getExternalStorageDirectory()
            searchDirectories.add(File(externalRoot, "0001"))
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            searchDirectories.add(File(downloads, "0001"))
        }
        searchDirectories.add(appContext.filesDir)
        searchDirectories.add(File(appContext.filesDir, "0001"))

        for (directory in searchDirectories) {
            val briFiles = directory.listFiles()
                ?.filter { it.isFile && it.extension.equals("bri", ignoreCase = true) }
                ?.sortedBy { if (it.name.equals("kazakhstan.bri", ignoreCase = true)) 0 else 1 }
                ?: continue
            val valid = briFiles.firstOrNull { isValidGraphFile(it) }
            if (valid != null) return valid
        }
        return null
    }

    fun downloadLatestReleaseGraph(): File {
        val releasesRequest = Request.Builder()
            .url("https://api.github.com/repos/baketolegenov074-sys/BAKE-NAVIGATOR/releases?per_page=100")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "BAKE-Navigator-Android")
            .build()

        val assetUrl = http.newCall(releasesRequest).execute().use { response ->
            check(response.isSuccessful) { "GitHub Releases вернул HTTP ${response.code}" }
            val body = requireNotNull(response.body) { "Пустой ответ GitHub Releases" }.string()
            val releases = JSONArray(body)
            var found: String? = null
            for (releaseIndex in 0 until releases.length()) {
                val assets = releases.optJSONObject(releaseIndex)?.optJSONArray("assets") ?: continue
                for (assetIndex in 0 until assets.length()) {
                    val asset = assets.optJSONObject(assetIndex) ?: continue
                    if (asset.optString("name").equals("kazakhstan.bri", ignoreCase = true)) {
                        found = asset.optString("browser_download_url").takeIf { it.startsWith("https://") }
                        if (found != null) break
                    }
                }
                if (found != null) break
            }
            requireNotNull(found) { "В GitHub Releases не найден файл kazakhstan.bri" }
        }

        val target = File(appContext.filesDir, "kazakhstan.bri")
        val temporary = File(appContext.filesDir, "kazakhstan.bri.download")
        val downloadRequest = Request.Builder()
            .url(assetUrl)
            .header("User-Agent", "BAKE-Navigator-Android")
            .build()
        http.newCall(downloadRequest).execute().use { response ->
            check(response.isSuccessful) { "Скачивание графа завершилось с HTTP ${response.code}" }
            val body = requireNotNull(response.body) { "GitHub вернул пустой файл графа" }
            body.byteStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output, 1024 * 1024)
                    output.fd.sync()
                }
            }
        }
        require(isValidGraphFile(temporary)) { "Скачанный файл не имеет заголовка BAKEIDX1" }
        if (target.exists()) check(target.delete()) { "Не удалось заменить старый файл графа" }
        check(temporary.renameTo(target)) { "Не удалось сохранить скачанный граф" }
        return target
    }

    private fun isValidGraphFile(file: File): Boolean {
        if (!file.isFile || file.length() < 40L) return false
        return try {
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(8)
                input.readFully(header)
                String(header, Charsets.US_ASCII) == "BAKEIDX1"
            }
        } catch (_: Exception) {
            false
        }
    }
}
