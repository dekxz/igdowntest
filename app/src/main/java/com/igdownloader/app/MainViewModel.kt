package com.igdownloader.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainViewModel(app: Application) : AndroidViewModel(app) {

    enum class Fmt(val label: String) {
        MP4("MP4 (Video)"), GIF("GIF (Animation)"), MP3("MP3 (Audio)"), IMAGE("Image (JPG)")
    }

    data class Quality(val label: String, val id: String)
    data class Msg(val title: String, val text: String)

    private val ctx = app
    val cookies = CookieStore(app)
    val history = DownloadHistory(app)
    private val images = InstagramImages(cookies)

    // ---- UI state ----
    val url = MutableStateFlow("")
    val useCookies = MutableStateFlow(cookies.hasCookies())
    val cookieStatus = MutableStateFlow(cookies.statusText())
    val format = MutableStateFlow(Fmt.MP4)
    val qualities = MutableStateFlow(listOf(Quality("Best", "best")))
    val qualityIndex = MutableStateFlow(0)
    val qualityEnabled = MutableStateFlow(false)
    val logText = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    val downloading = MutableStateFlow(false)
    val message = MutableStateFlow<Msg?>(null)
    val historyLabel = MutableStateFlow(history.label())
    val historyPicked = MutableStateFlow(history.isPicked())

    private var job: Job? = null
    @Volatile private var cancelled = false
    private val pid = "igdl"

    // ---- helpers ----
    private fun log(s: String) {
        logText.update { old ->
            val n = old + s + "\n"
            if (n.length > 80_000) n.takeLast(60_000) else n
        }
    }

    private fun show(title: String, text: String) { message.value = Msg(title, text) }
    fun dismissMessage() { message.value = null }

    fun setUrl(s: String) { url.value = s }
    fun setFormat(f: Fmt) { format.value = f }
    fun setUseCookies(b: Boolean) { useCookies.value = b }

    // ---- history file ----
    private fun refreshHistoryInfo() {
        historyLabel.value = history.label()
        historyPicked.value = history.isPicked()
    }

    /** "Pick existing history file": use a file chosen with the system file picker. */
    fun useHistoryFile(uri: Uri) {
        if (busy.value) { show("Please wait", "Finish or cancel the current operation first."); return }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { history.usePickedFile(uri) }
            refreshHistoryInfo()
            show(if (result.ok) "History file" else "Could not use that file", result.message)
        }
    }

    fun useDefaultHistory() {
        if (busy.value) { show("Please wait", "Finish or cancel the current operation first."); return }
        history.useDefault()
        refreshHistoryInfo()
        show("History file", "Using the app's own ${DownloadHistory.NAME} in Downloads/${MediaExporter.FOLDER} again.")
    }

    fun importCookies(uri: Uri) {
        try {
            cookieStatus.value = cookies.import(uri)
            useCookies.value = true
        } catch (e: Exception) {
            show("Cookies", e.message ?: "Could not import cookies.txt")
        }
    }

    fun removeCookies() {
        cookies.clear()
        useCookies.value = false
        cookieStatus.value = cookies.statusText()
    }

    private fun launchJob(autoUpdate: Boolean = true, block: suspend () -> Unit) {
        busy.value = true
        job = viewModelScope.launch {
            try {
                val err = App.ready.await()
                if (err != null) { show("Error", err); return@launch }
                if (autoUpdate) updateEngineIfStale()
                block()
            } finally {
                busy.value = false
            }
        }
    }

    /** Downloads the latest stable yt-dlp and returns its version. */
    private suspend fun updateEngine(): String = withContext(Dispatchers.IO) {
        // Fetch the release file directly: the library's updater first asks api.github.com,
        // which refuses anonymous requests once an IP address has used up its hourly limit.
        val target = File(
            ctx.noBackupFilesDir,
            "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}"
        )
        val fresh = File(target.path + ".new")
        val backup = File(target.path + ".old")
        try {
            val url = java.net.URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            try {
                if (conn.responseCode != 200) error("Download failed: HTTP ${conn.responseCode}")
                conn.inputStream.use { input -> fresh.outputStream().use { input.copyTo(it) } }
            } finally {
                conn.disconnect()
            }

            target.copyTo(backup, overwrite = true)
            if (!fresh.renameTo(target)) error("Could not replace yt-dlp")

            // ask yt-dlp itself, which also proves the new file runs
            val version = try {
                val req = YoutubeDLRequest(emptyList<String>())
                req.addOption("--version")
                YoutubeDL.getInstance().execute(req).out.trim()
            } catch (e: Exception) {
                backup.renameTo(target) // put the working copy back
                throw e
            }
            updatePrefs.edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
            version
        } finally {
            fresh.delete()
            backup.delete()
        }
    }

    private val updatePrefs get() = ctx.getSharedPreferences("engine", Context.MODE_PRIVATE)

    /**
     * The yt-dlp bundled in the APK is too old for Instagram, so update it on first use and then
     * daily. A failed update is logged and the current copy is used.
     */
    private suspend fun updateEngineIfStale() {
        val age = System.currentTimeMillis() - updatePrefs.getLong("lastUpdate", 0L)
        if (age in 0 until 24 * 60 * 60 * 1000L) return
        log("--- Updating yt-dlp (once a day)... ---")
        try {
            log("yt-dlp version: ${updateEngine()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("WARNING: yt-dlp update failed, downloads may not work: ${e.message}")
        }
    }

    private fun cookiesOk(): Boolean {
        if (useCookies.value && !cookies.hasCookies()) {
            show("Cookies", "Import your cookies.txt first, or turn off 'Use cookies.txt'.")
            return false
        }
        return true
    }

    private suspend fun ytdlp(target: String, configure: YoutubeDLRequest.() -> Unit): String =
        withContext(Dispatchers.IO) {
            val req = YoutubeDLRequest(target)
            req.configure()
            if (useCookies.value && cookies.hasCookies()) {
                req.addOption("--cookies", cookies.file.absolutePath)
            }
            val response = YoutubeDL.getInstance().execute(req, pid) { progress, _, line ->
                // Skip per-percent spam, keep the meaningful lines.
                if (line.isNotBlank() && !line.startsWith("{") && !(line.contains("ETA") && !line.contains("100%"))) log(line.trim())
            }
            response.out
        }

    // ---- fetch formats ----
    fun fetchFormats() {
        val u = url.value.trim()
        if (u.isEmpty()) { show("Input Required", "Please enter an Instagram URL."); return }
        if (busy.value || !cookiesOk()) return
        cancelled = false
        downloading.value = false
        logText.value = ""
        qualityEnabled.value = false
        qualities.value = listOf(Quality("Fetching...", "best"))
        qualityIndex.value = 0
        launchJob {
            try {
                val out = ytdlp(u) {
                    addOption("--list-formats")
                    addOption("--ignore-no-formats-error")
                }
                val parsed = parseFormats(out)
                if (parsed.isEmpty()) log("\nCould not parse specific formats, will use 'best'.")
                qualities.value = listOf(Quality("Best", "best")) + parsed
            } catch (e: Exception) {
                qualities.value = listOf(Quality("Best", "best"))
                log("ERROR: ${e.message}")
                show("Error", "Failed to fetch formats. See log for details.")
            } finally {
                qualityIndex.value = 0
                qualityEnabled.value = true
            }
        }
    }

    private fun parseFormats(output: String): List<Quality> {
        val result = mutableListOf<Quality>()
        var inSection = false
        for (line in output.lines()) {
            if ("ID" in line && "EXT" in line && "RESOLUTION" in line) { inSection = true; continue }
            if (inSection && "---" !in line && line.isNotBlank()) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 2) continue
                val id = parts[0]
                val ext = parts[1]
                val res = parts.getOrElse(2) { "" }
                if (res == "audio") continue
                val note = parts.drop(3).joinToString(" ")
                val text = if (res.isNotEmpty()) "$id: $ext @ $res ($note)" else "$id: $ext ($note)"
                result += Quality(text, id)
            }
        }
        return result
    }

    // ---- download / cancel ----
    fun onDownloadClicked() {
        if (downloading.value) cancel() else startDownload()
    }

    private fun cancel() {
        cancelled = true
        log("\n--- Cancelling operation... Please wait ---")
        try { YoutubeDL.getInstance().destroyProcessById(pid) } catch (_: Exception) {}
        job?.cancel()
    }

    private fun startDownload() {
        val u = url.value.trim()
        if (u.isEmpty()) { show("Input Required", "Please enter a URL."); return }
        if (busy.value || !cookiesOk()) return

        val fmt = format.value
        val ident = when (fmt) {
            Fmt.MP4 -> qualities.value.getOrNull(qualityIndex.value)?.id ?: "best"
            Fmt.GIF -> "GIF"
            Fmt.MP3 -> "MP3"
            Fmt.IMAGE -> "Image"
        }

        cancelled = false
        downloading.value = true
        logText.value = ""
        launchJob {
            // history read happens off the main thread; contains() never throws
            if (withContext(Dispatchers.IO) { history.contains(u, ident) }) {
                show("Already Downloaded", "This post is already in your history file (selected quality/format: $ident).")
                downloading.value = false
                return@launchJob
            }
            runDownload(u, fmt, ident)
        }
    }

    private suspend fun runDownload(u: String, fmt: Fmt, ident: String) {
        val work = File(ctx.cacheDir, "work_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val count = if (fmt == Fmt.IMAGE) downloadImages(u, work) else downloadMedia(u, fmt, ident, work)
            // File I/O belongs off the main thread; append() never throws, it reports success as a Boolean.
            val logged = withContext(Dispatchers.IO) { history.append(u, ident) }
            if (logged) {
                log("\n--- Logged to history: $u|$ident ---")
            } else {
                log("\n--- WARNING: could not write to the history file (${history.label()}). ---")
            }
            show(
                "Success",
                "All operations finished successfully! ($count file(s) saved to Downloads/${MediaExporter.FOLDER})" +
                    if (logged) "" else "\n\nNote: this download could not be added to the history file."
            )
        } catch (e: CancellationException) {
            onCancelled()
            throw e
        } catch (e: Exception) {
            if (cancelled) onCancelled()
            else {
                log("\nERROR: ${e.message}")
                val reason = e.message.orEmpty().lines().lastOrNull { it.startsWith("ERROR") } ?: e.message
                show("Download Failed", "${reason.orEmpty().take(300)}\n\nThe log has the full details.")
            }
        } finally {
            work.deleteRecursively()
            downloading.value = false
        }
    }

    private fun onCancelled() {
        log("\n--- Operation Cancelled by User ---")
        show("Cancelled", "The operation was cancelled.")
    }

    private suspend fun postEntries(u: String): List<PostEntry> = PostInfo.parse(
        ytdlp(u) {
            addOption("-J")
            // photo posts have no video formats; still return their picture URLs
            addOption("--ignore-no-formats-error")
        }
    )

    private suspend fun downloadMedia(u: String, fmt: Fmt, ident: String, work: File): Int {
        log("--- Fetching post info... ---")
        val all = try {
            postEntries(u)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // yt-dlp can't read photo stories; the image downloader can
            if (cancelled || fmt != Fmt.MP4 || Utils.extractStoryMediaId(u) == null) throw e
            log("yt-dlp: ${e.message}")
            emptyList()
        }
        if (all.isEmpty() && fmt == Fmt.MP4 && Utils.extractStoryMediaId(u) != null) {
            return downloadImages(u, work)
        }
        // MP4 mode saves everything in the post; GIF and MP3 only make sense for videos
        val entries = if (fmt == Fmt.MP4) all else all.filter { it.isVideo }
        if (entries.isEmpty()) error("No video found in this post.")

        val username = Utils.extractUsername(u)
        var saved = 0
        var failedTracks = 0

        entries.forEachIndexed { i, entry ->
            currentCoroutineContext().ensureActive()
            val idx = entry.index
            // Instagram titles look like "Video by mommy"; GIFs and photos are named to match
            val word = if (!entry.isVideo) "Photo" else if (fmt == Fmt.GIF) "GIF" else "Video"
            val title = entry.title.replaceFirst(Regex("^Video\\b"), word)
            val base = if (all.size > 1) {
                log("\n--- Processing item ${i + 1} of ${entries.size} ---")
                if (username != null) "$username - ${title}_$idx" else "${title}_$idx"
            } else {
                if (username != null) "$username - $title" else title
            }
            val name = Utils.sanitizeFilename(base)
            log("Sanitized Filename: $name\n")

            if (!entry.isVideo) {
                val imageUrl = entry.imageUrl ?: error("Instagram returned no picture for item $idx.")
                images.download(imageUrl, File(work, "$name.jpg"))
                val (n, failed) = exportOutputs(work)
                saved += n
                if (n == 0 || failed > 0) failedTracks++
                return@forEachIndexed
            }

            // '%' must be escaped inside yt-dlp output templates
            val template = File(work, name.replace("%", "%%")).absolutePath + ".%(ext)s"

            when (fmt) {
                Fmt.MP4 -> {
                    val sel = if (ident == "best") "bestvideo+bestaudio/best" else "$ident+bestaudio/$ident"
                    ytdlp(u) {
                        addOption("--playlist-items", idx.toString())
                        addOption("-o", template)
                        addOption("--format", sel)
                        addOption("--merge-output-format", "mp4")
                    }
                }
                Fmt.GIF -> {
                    log("--- Starting GIF Conversion (Track $idx) ---")
                    ytdlp(u) {
                        addOption("--playlist-items", idx.toString())
                        addOption("-o", template)
                        // video-only: a GIF can't contain an audio stream
                        addOption("--format", "bv/b")
                        addOption("--recode-video", "gif")
                        // Same filter chain as the desktop app's ffmpeg call (-an drops any audio)
                        addOption(
                            "--postprocessor-args",
                            "VideoConvertor:-an -vf fps=15,scale=640:-1:flags=lanczos,split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse -loop 0"
                        )
                    }
                    log("--- GIF Conversion Complete ---")
                }
                Fmt.MP3 -> {
                    log("--- Starting MP3 Conversion (Track $idx) ---")
                    ytdlp(u) {
                        addOption("--playlist-items", idx.toString())
                        addOption("-o", template)
                        addOption("--format", "bestaudio/best")
                        addOption("-x")
                        addOption("--audio-format", "mp3")
                        addOption("--audio-quality", "0")
                    }
                    log("--- MP3 Conversion Complete ---")
                }
                Fmt.IMAGE -> Unit
            }
            val finalExt = when (fmt) { Fmt.GIF -> "gif"; Fmt.MP3 -> "mp3"; else -> null }
            val (n, failed) = exportOutputs(work, finalExt)
            saved += n
            // a track that produced nothing, or whose file could not be saved, is a failure
            if (n == 0 || failed > 0) failedTracks++
        }
        if (failedTracks > 0) {
            error(
                "$failedTracks of ${entries.size} item(s) could not be saved. " +
                    "This post was NOT added to the history, so you can retry it."
            )
        }
        return saved
    }

    private suspend fun downloadImages(u: String, work: File): Int {
        log("--- Starting image/carousel download (handles multiple photos automatically) ---")
        val items = try {
            images.fetch(u)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Direct request failed (${e.message}). Trying yt-dlp...")
            val found = postEntries(u).mapNotNull { p ->
                p.imageUrl?.let { InstagramImages.ImageItem(it, p.username, p.caption, p.shortcode) }
            }
            if (found.isEmpty()) throw e
            found
        }
        log("Found ${items.size} image(s)")
        var saved = 0
        var failedImages = 0
        items.forEachIndexed { i, item ->
            currentCoroutineContext().ensureActive()
            // "<username> - <caption[:50] or shortcode>_<num>.jpg"
            val label = item.caption.take(50).ifBlank { item.shortcode }
            val name = Utils.sanitizeFilename("${item.username} - $label", 80) + "_${i + 1}"
            val f = File(work, "$name.jpg")
            images.download(item.url, f)
            val (n, failed) = exportOutputs(work)
            saved += n
            if (n == 0 || failed > 0) failedImages++
        }
        if (failedImages > 0) {
            error(
                "$failedImages of ${items.size} image(s) could not be saved. " +
                    "This post was NOT added to the history, so you can retry it."
            )
        }
        return saved
    }

    /** Moves finished files from the work dir into Downloads/IGDownloader. */
    private fun exportOutputs(work: File, onlyExt: String? = null): Pair<Int, Int> {
        var n = 0
        var failed = 0
        work.listFiles()?.filter { f ->
            f.isFile && listOf("part", "ytdl", "temp").none { f.name.endsWith(".$it") }
        }?.forEach { f ->
            if (onlyExt != null && !f.extension.equals(onlyExt, true)) {
                log("Skipping leftover file: ${f.name}")
                f.delete()
                return@forEach
            }
            // Never overwrite: Name, Name_1, Name_2 ...
            val finalName = MediaExporter.uniqueName(ctx, f.nameWithoutExtension, f.extension)
            if (MediaExporter.export(ctx, f, finalName)) {
                log("Saved: $finalName")
                n++
            } else {
                log("ERROR: could not save $finalName")
                failed++
            }
            f.delete()
        }
        return n to failed
    }

    // ---- yt-dlp update (the Instagram extractor breaks often) ----
    fun updateYtDlp() {
        if (busy.value) return
        logText.value = ""
        log("--- Updating yt-dlp... ---")
        launchJob(autoUpdate = false) {
            try {
                val version = updateEngine()
                log("yt-dlp version now: $version")
                show("yt-dlp", "Update finished. Version now: $version")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("ERROR: ${e.message}")
                show("yt-dlp update failed", "See the log for details.")
            }
        }
    }
}
