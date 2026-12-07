package com.nyx.offlinevoice

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * HTTPS-only model downloader. A file is made visible only after its SHA-256
 * matches the manifest value. Run this method on a background executor.
 */
object ModelDownloader {
    fun downloadAndVerify(
        urlString: String,
        destination: File,
        expectedSha256: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File {
        require(expectedSha256.matches(Regex("^[a-fA-F0-9]{64}$"))) {
            "A 64-character SHA-256 checksum is required"
        }

        val url = URL(urlString)
        require(url.protocol.equals("https", ignoreCase = true)) {
            "Model downloads must use HTTPS"
        }

        destination.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Cannot create model directory")
            }
        }

        val partial = File(destination.parentFile, destination.name + ".part")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "NyxTranslator/0.1")
        }

        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IOException("Download failed: HTTP " + connection.responseCode)
            }
            if (!connection.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Refusing a non-HTTPS redirect")
            }

            val total = connection.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        downloaded += count
                        onProgress(downloaded, total)
                    }
                    output.fd.sync()
                }
            }

            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                partial.delete()
                throw IOException("SHA-256 mismatch. Expected " + expectedSha256 + ", got " + actual)
            }

            if (destination.exists() && !destination.delete()) {
                throw IOException("Cannot replace existing model file")
            }
            if (!partial.renameTo(destination)) {
                throw IOException("Cannot finalize downloaded model file")
            }
            return destination
        } catch (error: Exception) {
            partial.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }
}
