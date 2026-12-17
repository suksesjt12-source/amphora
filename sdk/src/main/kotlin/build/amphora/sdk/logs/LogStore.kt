package build.amphora.sdk.logs

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.logs.DiagnosticBundleBuilder
import build.amphora.sdk.internal.logs.LogFileProvider
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/** One session log on disk (Wine's output plus `amphora:` SDK lines). */
/** Initial bounded view of a log and the byte position it represents. */
public data class LogSnapshot(
    val lines: List<String>,
    val offset: Long,
    val truncated: Boolean,
)

/** Newly completed lines since a previous byte offset. */
public data class LogAppend(
    val lines: List<String>,
    val nextOffset: Long,
    val reset: Boolean,
)

public data class LogFile(
    /** The session id. */
    val id: String,
    val file: File,
    val bytes: Long,
    val modifiedAt: Long,
)

/**
 * A self-contained diagnostic zip archive for a single session, containing the formatted
 * Markdown report, session log, and any recently-modified engine logs (Unity `Player.log`,
 * Unreal `Saved/Logs/<name>.log`, etc., capped and redacted; never includes save files).
 */
public data class DiagnosticBundle(
    val file: File,
    /** Content URI served by Amphora's FileProvider for `ACTION_SEND`, or null without a Context. */
    val shareUri: Uri?,
    /** Archive entry names of any attached game engine logs. */
    val attachedEngineLogs: List<String>,
)

/** One log per session: Wine's output plus `amphora:` lines from the SDK. */
public class LogStore internal constructor(
    private val context: Context?,
    private val paths: AmphoraPaths,
    private val io: CoroutineContext,
) {
    /** Every session log, newest first. */
    public suspend fun list(): List<LogFile> = withContext(io) {
        (paths.logs.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(SUFFIX) }
            .map { LogFile(it.name.removeSuffix(SUFFIX), it, it.length(), it.lastModified()) }
            .sortedByDescending { it.modifiedAt }
    }

    /** The log file for session [id] (may not exist). */
    public fun file(id: String): File = paths.log(id)

    /**
     * A content URI for sharing the log with another app (`ACTION_SEND` with
     * `FLAG_GRANT_READ_URI_PERMISSION`); only session logs are reachable.
     */
    public fun shareUri(id: String): Uri {
        val ctx = requireNotNull(context)
        return FileProvider.getUriForFile(ctx, LogFileProvider.authority(ctx.packageName), file(id))
    }

    /**
     * Builds a diagnostic zip archive (`report.md`, `session.log`, and any recently-modified
     * allowlisted game engine logs capped at 256 KiB each) ready for sharing via `ACTION_SEND`.
     */
    public suspend fun exportDiagnosticBundle(
        id: String,
        recipeId: String? = null,
        deviceSummary: String? = null,
    ): DiagnosticBundle = withContext(io) {
        val built =
            DiagnosticBundleBuilder.build(
                sessionId = id,
                logFile = file(id),
                paths = paths,
                recipeId = recipeId,
                deviceSummary = deviceSummary,
            )
        val uri =
            context?.let { ctx ->
                FileProvider.getUriForFile(ctx, LogFileProvider.authority(ctx.packageName), built.zipFile)
            }
        DiagnosticBundle(
            file = built.zipFile,
            shareUri = uri,
            attachedEngineLogs = built.attachedEngineLogs,
        )
    }

    /** The last [maxLines] lines, reading at most [maxBytes] from the end. */
    public suspend fun tail(id: String, maxLines: Int = 500, maxBytes: Int = 256 * 1024): List<String> =
        withContext(io) { tailOf(file(id), maxLines, maxBytes) }

    /**
     * Reads a bounded initial view and captures its byte offset in the same file operation.
     * The live follower can then continue from [LogSnapshot.offset] without rereading the tail.
     */
    public suspend fun snapshot(id: String, maxLines: Int = 5_000, maxBytes: Int = 1 shl 20): LogSnapshot =
        withContext(io) { snapshotOf(file(id), maxLines, maxBytes) }

    /**
     * Reads only newly appended bytes. If the file was truncated/replaced or the unread backlog
     * exceeds [maxBytes], returns a fresh bounded snapshot and sets [LogAppend.reset].
     * The cursor advances only through complete newline-terminated records.
     */
    public suspend fun readAppend(
        id: String,
        offset: Long,
        maxLines: Int = 5_000,
        maxBytes: Int = 256 * 1024,
    ): LogAppend = withContext(io) {
        val target = file(id)
        try {
            RandomAccessFile(target, "r").use { raf ->
                val length = raf.length()
                if (offset < 0L || offset > length || length - offset > maxBytes) {
                    val snapshot = snapshotOf(target, maxLines, 1 shl 20)
                    return@withContext LogAppend(snapshot.lines, snapshot.offset, reset = true)
                }
                if (length == offset) return@withContext LogAppend(emptyList(), offset, reset = false)
                val count = (length - offset).toInt()
                val bytes = ByteArray(count)
                raf.seek(offset)
                raf.readFully(bytes)
                val lastNewline = bytes.indexOfLast { it == '\n'.code.toByte() }
                if (lastNewline < 0) {
                    // Keep the cursor in place until the writer completes this record.
                    return@withContext LogAppend(emptyList(), offset, reset = false)
                }
                val complete = bytes.copyOfRange(0, lastNewline + 1)
                val lines = complete.decodeToString().split('\n')
                    .dropLast(1).map { it.trimEnd('\r') }
                LogAppend(lines, offset + lastNewline + 1L, reset = false)
            }
        } catch (_: IOException) {
            LogAppend(emptyList(), offset, reset = false)
        }
    }

    /** Deletes the log of session [id]. */
    public suspend fun delete(id: String) {
        withContext(io) { file(id).delete() }
    }

    /** Deletes every session log. */
    public suspend fun clear() {
        withContext(io) { paths.logs.listFiles()?.forEach { if (it.name.endsWith(SUFFIX)) it.delete() } }
    }

    /** Keeps the [keep] newest logs. */
    internal suspend fun prune(keep: Int = KEEP) {
        list().drop(keep).forEach { log ->
            if (!log.file.delete()) AmphoraLog.w("could not delete ${log.file}")
        }
    }

    internal companion object {
        const val SUFFIX = ".log"
        const val KEEP = 20

        /** Captures a bounded tail and its matching byte cursor from one open file handle. */
        private fun snapshotOf(file: File, maxLines: Int, maxBytes: Int): LogSnapshot {
            try {
                RandomAccessFile(file, "r").use { raf ->
                    val length = raf.length()
                    var start = (length - maxBytes).coerceAtLeast(0)
                    val bytes = ByteArray((length - start).toInt())
                    raf.seek(start)
                    raf.readFully(bytes)
                    var lines = bytes.decodeToString().split('\n')
                    if (start > 0) {
                        raf.seek(start - 1)
                        if (raf.read() != '\n'.code) {
                            val firstNewline = lines.indexOfFirst { it.isEmpty() }
                            lines = if (firstNewline >= 0) lines.drop(firstNewline + 1) else emptyList()
                            if (firstNewline >= 0) {
                                val skipped = bytes.indexOf('\n'.code.toByte())
                                start += (skipped + 1).coerceAtLeast(0)
                            } else {
                                start = length
                            }
                        }
                    }
                    val completeEnd = bytes.indexOfLast { it == '\n'.code.toByte() }
                    val cursor = if (completeEnd >= 0) {
                        // Offset through the last complete record; an unfinished suffix is reread later.
                        (length - bytes.size + completeEnd + 1L)
                    } else if (length == 0L) 0L else start
                    if (lines.lastOrNull()?.isEmpty() == true) lines = lines.dropLast(1)
                    val result = lines.takeLast(maxLines).map { it.trimEnd('\r') }
                    return LogSnapshot(result, cursor, length > maxBytes || result.size >= maxLines)
                }
            } catch (_: IOException) {
                return LogSnapshot(emptyList(), 0L, false)
            }
        }

        /** Reads the end of a file that may be growing. A partial first line is dropped. */
        fun tailOf(file: File, maxLines: Int, maxBytes: Int): List<String> {
            try {
                RandomAccessFile(file, "r").use { raf ->
                    val length = raf.length()
                    val start = (length - maxBytes).coerceAtLeast(0)
                    val bytes = ByteArray((length - start).toInt())
                    raf.seek(start)
                    raf.readFully(bytes)
                    var lines = bytes.decodeToString().split('\n')
                    if (start > 0) {
                        // The first line is partial unless the window starts right after a newline.
                        raf.seek(start - 1)
                        if (raf.read() != '\n'.code) lines = lines.drop(1)
                    }
                    if (lines.lastOrNull()?.isEmpty() == true) lines = lines.dropLast(1)
                    return lines.takeLast(maxLines).map { it.trimEnd('\r') }
                }
            } catch (_: IOException) {
                return emptyList()
            }
        }
    }
}
