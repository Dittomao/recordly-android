package app.recordly.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Copies a user-selected SAF document into app storage for seekable media URLs. */
object DocumentPicker {
    private enum class Kind { VIDEO, AUDIO }

    private data class Request(
        val kind: Kind,
        val includeProjects: Boolean,
        val result: CompletableFuture<JSONObject>,
    )

    private val lock = Any()
    private var owner: Any? = null
    private var launcher: ((Intent) -> Unit)? = null
    private var pending: Request? = null
    private val copies = Executors.newSingleThreadExecutor { task ->
        Thread(task, "recordly-document-copy").apply { isDaemon = true }
    }

    /**
     * Set by [cancelActiveCopy] (the bridge's `cancelRecordingImport`); the
     * chunked copy polls it and deletes the partial temp file immediately.
     * Reset when a new picker request opens.
     */
    private val copyCancellation = AtomicBoolean(false)

    /** Aborts an in-flight document copy, if any. Safe to call anytime. */
    fun cancelActiveCopy() {
        copyCancellation.set(true)
    }

    fun attach(owner: Any, launch: (Intent) -> Unit) = synchronized(lock) {
        this.owner = owner
        launcher = launch
    }

    fun detach(owner: Any) = synchronized(lock) {
        if (this.owner === owner) {
            this.owner = null
            launcher = null
        }
    }

    fun openVideo(includeProjects: Boolean): CompletableFuture<JSONObject> =
        open(Kind.VIDEO, includeProjects)

    fun openAudio(): CompletableFuture<JSONObject> = open(Kind.AUDIO, false)

    private fun open(kind: Kind, includeProjects: Boolean): CompletableFuture<JSONObject> {
        val result = CompletableFuture<JSONObject>()
        val launch: (Intent) -> Unit
        synchronized(lock) {
            if (pending != null) {
                result.complete(failure("A file picker is already open"))
                return result
            }
            launch = launcher ?: run {
                result.complete(failure("The app is not in the foreground"))
                return result
            }
            copyCancellation.set(false)
            pending = Request(kind, includeProjects, result)
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            type = when {
                kind == Kind.AUDIO -> "audio/*"
                includeProjects -> "*/*"
                else -> "video/*"
            }
        }
        try {
            launch(intent)
        } catch (error: Throwable) {
            synchronized(lock) { if (pending?.result === result) pending = null }
            result.complete(failure(error.message ?: "Could not open the file picker"))
        }
        return result
    }

    fun onResult(context: Context, resultCode: Int, data: Intent?) {
        val request = synchronized(lock) { pending.also { pending = null } } ?: return
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            request.result.complete(JSONObject().put("success", false).put("canceled", true))
            return
        }
        copies.execute {
            val response = try {
                copyDocument(context.applicationContext, uri, request)
            } catch (error: Throwable) {
                failure(error.message ?: "Could not import the selected file")
            }
            request.result.complete(response)
        }
    }

    /** Also handles failures raised after the Activity posts the launch to UI. */
    fun onLaunchError(message: String) {
        val request = synchronized(lock) { pending.also { pending = null } } ?: return
        request.result.complete(failure(message))
    }

    private fun copyDocument(context: Context, uri: Uri, request: Request): JSONObject {
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            } ?: return failure("The selected document has no file name")
        val isVideo = request.kind == Kind.VIDEO
        val isProject = isVideo && request.includeProjects &&
            MediaImportValidation.isProjectFile(displayName)
        val extension = MediaImportValidation.extensionOf(displayName)
        val accepted = when {
            isProject -> true
            isVideo -> MediaImportValidation.isSupportedVideoExtension(extension)
            else -> MediaImportValidation.isSupportedAudioExtension(extension)
        }
        if (!accepted) {
            return failure(
                if (isVideo) MediaImportValidation.UNSUPPORTED_VIDEO_MESSAGE
                else MediaImportValidation.UNSUPPORTED_AUDIO_MESSAGE,
            )
        }
        if (!isProject) {
            // Cheap pre-validation BEFORE the (potentially multi-GB) copy:
            // the provider's MIME must at least claim the right media family,
            // and a quick MediaExtractor header probe must find a usable
            // track. Unsupported containers (avi/mkv) are already refused by
            // extension above, so they never reach a blocking copy only to
            // fail later in WebCodecs.
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            if (!MediaImportValidation.isSupportedMime(mime, isVideo)) {
                return failure(
                    if (isVideo) MediaImportValidation.UNSUPPORTED_VIDEO_MESSAGE
                    else MediaImportValidation.UNSUPPORTED_AUDIO_MESSAGE,
                )
            }
            val trackMimes = probeTrackMimes(context, uri)
            if (!MediaImportValidation.isUsableProbe(isVideo, trackMimes)) {
                return failure(
                    if (isVideo) MediaImportValidation.UNSUPPORTED_VIDEO_MESSAGE
                    else MediaImportValidation.UNSUPPORTED_AUDIO_MESSAGE,
                )
            }
        }

        val dir = File(AppHost.mediaRoot(context), "imports").apply { mkdirs() }
        val target = File(dir, "import-${UUID.randomUUID()}.$extension")
        try {
            if (copyCancellation.get()) throw ImportCancelledException()
            val input = resolver.openInputStream(uri)
                ?: return failure("Could not read the selected document")
            input.use { source ->
                FileOutputStream(target).use { output ->
                    ChunkedCopy.copy(source, output, isCancelled = { copyCancellation.get() })
                    output.fd.sync()
                }
            }
            if (target.length() == 0L) {
                target.delete()
                return failure("The selected document is empty")
            }
            return JSONObject().apply {
                put("success", true)
                put("path", target.path)
                put("name", displayName)
                if (request.kind == Kind.VIDEO) put("kind", if (isProject) "project" else "media")
                if (!isProject) put("extension", extension)
            }
        } catch (error: ImportCancelledException) {
            target.delete()
            return JSONObject().apply {
                put("success", false)
                put("canceled", true)
                put("error", "Import cancelled")
                put("message", "Import cancelled")
            }
        } catch (error: Throwable) {
            target.delete()
            if (ExportStoragePolicy.isOutOfSpaceError(error)) {
                return failure(ExportStoragePolicy.NOT_ENOUGH_STORAGE_MESSAGE)
            }
            return failure(error.message ?: "Could not copy the selected document")
        }
    }

    /**
     * Track MIME types of [uri] from a header-only [MediaExtractor] probe,
     * or null when the container cannot be probed at all. Runs before any
     * bytes are copied; the extractor is released immediately.
     */
    private fun probeTrackMimes(context: Context, uri: Uri): List<String>? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            (0 until extractor.trackCount).mapNotNull { index ->
                runCatching { extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) }
                    .getOrNull()?.lowercase()
            }
        } catch (error: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun failure(message: String): JSONObject = JSONObject().apply {
        put("success", false)
        put("canceled", false)
        put("error", message)
        put("message", message)
    }

}

/** Thrown by [ChunkedCopy] when the cancel flag is set mid-transfer. */
internal class ImportCancelledException(message: String = "Import cancelled") : Exception(message)

/**
 * Chunked stream copy that polls a cancellation flag on every chunk, so a
 * large SAF import can be aborted mid-transfer instead of blocking to the
 * end. The caller owns deleting the partial output. Pure `java.io` so the
 * behaviour is unit-testable on the JVM.
 */
internal object ChunkedCopy {

    const val BUFFER_SIZE = 64 * 1024

    /** Copies until EOF or cancellation; returns the byte count written. */
    fun copy(
        input: InputStream,
        output: OutputStream,
        isCancelled: () -> Boolean = { false },
        bufferSize: Int = BUFFER_SIZE,
    ): Long {
        val buffer = ByteArray(bufferSize.coerceAtLeast(1))
        var total = 0L
        while (true) {
            if (isCancelled()) throw ImportCancelledException()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            total += read
        }
        output.flush()
        return total
    }
}

/**
 * Pre-validation for SAF document imports: extension, provider MIME, and
 * probed track families. Pure string logic (unit-testable on the JVM); the
 * Android probes that feed it live in [DocumentPicker].
 *
 * Video containers are limited to MP4/MOV/WebM (plus `.m4v`): `.avi`/`.mkv`
 * are refused up front rather than copied in full only to fail in
 * WebCodecs. Project files (`.recordly` etc.) bypass media validation —
 * they are JSON, not media, and the picker only offers them when the
 * caller asked to include projects.
 */
internal object MediaImportValidation {

    const val UNSUPPORTED_VIDEO_MESSAGE =
        "Unsupported format. Please choose an MP4, MOV, or WebM video."
    const val UNSUPPORTED_AUDIO_MESSAGE =
        "Unsupported format. Please choose a supported audio file."

    val VIDEO_EXTENSIONS = setOf("webm", "mp4", "mov", "m4v")
    val AUDIO_EXTENSIONS = setOf("mp3", "wav", "aac", "m4a", "flac", "ogg")
    val PROJECT_SUFFIXES = setOf(".recordly", ".openscreen", ".recordly.json")

    /** Track MIMEs that name a container WebCodecs cannot decode as video. */
    private val UNSUPPORTED_VIDEO_TRACK_MIMES = setOf(
        "video/x-msvideo",
        "video/x-matroska",
        "application/x-matroska",
    )

    /** Provider/container MIME aliases that are video despite no `video/` prefix. */
    private val VIDEO_CONTAINER_MIMES = setOf("application/mp4", "application/x-mp4")

    /** Provider/container MIME aliases that are audio despite no `audio/` prefix. */
    private val AUDIO_CONTAINER_MIMES = setOf("application/ogg")

    fun extensionOf(displayName: String): String =
        displayName.lowercase().substringAfterLast('.', "")

    fun isSupportedVideoExtension(extension: String): Boolean =
        extension.lowercase() in VIDEO_EXTENSIONS

    fun isSupportedAudioExtension(extension: String): Boolean =
        extension.lowercase() in AUDIO_EXTENSIONS

    fun isProjectFile(displayName: String): Boolean {
        val lower = displayName.lowercase()
        return PROJECT_SUFFIXES.any { lower.endsWith(it) }
    }

    /**
     * Whether a provider MIME is compatible with the expected media family.
     * Unknown (`null`/blank), wildcard, and generic-binary MIMEs pass: SAF
     * providers are inconsistent, and the track probe decides after this.
     */
    fun isSupportedMime(mime: String?, isVideo: Boolean): Boolean {
        val normalized = mime?.trim()?.lowercase()
        if (normalized.isNullOrEmpty() || normalized == "*/*" ||
            normalized == "application/octet-stream"
        ) {
            return true
        }
        return if (isVideo) {
            normalized.startsWith("video/") || normalized in VIDEO_CONTAINER_MIMES ||
                normalized == "application/quicktime"
        } else {
            normalized.startsWith("audio/") || normalized in AUDIO_CONTAINER_MIMES
        }
    }

    /** At least one decodable video track (not an avi/mkv container track). */
    fun hasUsableVideoTrack(trackMimes: List<String>): Boolean =
        trackMimes.any { mime ->
            val normalized = mime.trim().lowercase()
            normalized.startsWith("video/") && normalized !in UNSUPPORTED_VIDEO_TRACK_MIMES
        }

    fun hasUsableAudioTrack(trackMimes: List<String>): Boolean =
        trackMimes.any { it.trim().lowercase().startsWith("audio/") }

    /**
     * Whether a probe result is acceptable. For video the probe is
     * authoritative: an unprobeable container or one without a usable
     * video track is rejected before copying. For audio, `MediaExtractor`
     * support is spotty (e.g. WAV/FLAC on some builds), so only a
     * *successful* probe that found no audio track rejects; an unprobeable
     * or empty result falls back to the extension/MIME decision.
     */
    fun isUsableProbe(isVideo: Boolean, trackMimes: List<String>?): Boolean =
        if (isVideo) {
            trackMimes != null && hasUsableVideoTrack(trackMimes)
        } else {
            trackMimes.isNullOrEmpty() || hasUsableAudioTrack(trackMimes)
        }
}
