package build.amphora.logs

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import build.amphora.AppGraph
import build.amphora.Message
import build.amphora.R
import build.amphora.sdk.library.Game
import build.amphora.sdk.logs.DiagnosticBundle
import build.amphora.sdk.logs.DiagnosticReport
import build.amphora.sdk.logs.LogFile
import build.amphora.sdk.session.SessionState
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogsViewModel(private val graph: AppGraph) : ViewModel() {
    private val _logs = MutableStateFlow<List<LogFile>?>(null)
    val logs: StateFlow<List<LogFile>?> = _logs.asStateFlow()

    val games: StateFlow<List<Game>> =
        graph.sdk.library.games
            .map { it.orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), graph.sdk.library.games.value.orEmpty())

    /** The live session's id: its log is still being written. */
    val liveId: StateFlow<String?> =
        graph.sdk.sessions.state
            .map { (it as? SessionState.Live)?.session?.id }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refresh() {
        viewModelScope.launch { _logs.value = graph.sdk.logs.list() }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            graph.sdk.logs.delete(id)
            _logs.value = graph.sdk.logs.list()
        }
    }

    fun clear() {
        viewModelScope.launch {
            graph.sdk.logs.clear()
            _logs.value = graph.sdk.logs.list()
            graph.messages.show(graph.string(R.string.msg_logs_cleared), Message.Tone.Ok)
        }
    }
}

data class LogText(
    val lines: List<String>,
    /** The file is longer than what was read. */
    val truncated: Boolean,
    val bytes: Long,
    /** [lines] classified once, off the main thread; a re-read of a growing log only classifies what is new. */
    val entries: List<LogLine> = classify(lines, null),
)

/** One log line with its 0-based position in the whole log and its kind, classified once. */
data class LogLine(val index: Int, val text: String, val kind: LineKind)

/**
 * [lines] as [LogLine]s, reusing [previous]'s entries when [lines] only appended to them (the
 * same first line, and its last line still in place): a followed live log re-reads every three seconds.
 */
internal fun classify(lines: List<String>, previous: LogText?): List<LogLine> {
    val old = previous?.entries.orEmpty()
    val appended =
        old.isNotEmpty() &&
            lines.size >= old.size &&
            lines.first() == old.first().text &&
            lines[old.size - 1] == old.last().text
    val kept = if (appended) old else emptyList()
    return kept + (kept.size until lines.size).map { LogLine(it, lines[it], LineKind.of(lines[it])) }
}

/**
 * One log. Read once; while its session is live and [follow] is on, re-read
 * every three seconds (only when the file grew). Reading stops when nobody watches.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogViewModel(private val graph: AppGraph, val id: String) : ViewModel() {
    val follow = MutableStateFlow(true)
    private val reloads = MutableStateFlow(0)

    val games: StateFlow<List<Game>> =
        graph.sdk.library.games
            .map { it.orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), graph.sdk.library.games.value.orEmpty())

    val live: StateFlow<Boolean> =
        graph.sdk.sessions.state
            .map { (it as? SessionState.Live)?.session?.id == id }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val text: StateFlow<LogText?> =
        combine(live, follow, reloads) { live, follow, _ -> live && follow }
            .flatMapLatest { tail ->
                flow {
                    val initial = graph.sdk.logs.snapshot(id, MAX_LINES, MAX_BYTES)
                    var lines = initial.lines
                    var offset = initial.offset
                    var last: LogText? = null
                    val first = LogText(
                        lines = lines,
                        truncated = initial.truncated,
                        bytes = offset,
                        entries = withContext(Dispatchers.Default) { classify(lines, null) },
                    )
                    last = first
                    emit(first)
                    if (tail) {
                        while (true) {
                            delay(LIVE_POLL_INTERVAL_MS)
                            val appended = graph.sdk.logs.readAppend(id, offset, MAX_LINES, APPEND_MAX_BYTES)
                            if (appended.reset) {
                                lines = appended.lines
                                offset = appended.nextOffset
                            } else if (appended.lines.isNotEmpty()) {
                                lines = (lines + appended.lines).takeLast(MAX_LINES)
                                offset = appended.nextOffset
                            } else {
                                offset = appended.nextOffset
                                continue
                            }
                            val next = LogText(
                                lines = lines,
                                truncated = lines.size >= MAX_LINES,
                                bytes = offset,
                                entries = withContext(Dispatchers.Default) {
                                    classify(lines, if (appended.reset) null else last)
                                },
                            )
                            last = next
                            emit(next)
                        }
                    }
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun reload() {
        reloads.value++
    }

    fun buildDiagnosticReport(onReady: (String) -> Unit) {
        viewModelScope.launch {
            val file = graph.sdk.logs.file(id)
            val logText =
                withContext(Dispatchers.IO) {
                    val tail = graph.sdk.logs.tail(id, MAX_LINES, MAX_BYTES).joinToString("\n")
                    if (file.length() > MAX_BYTES) {
                        val head = readHead(file, HEAD_BYTES)
                        if (head.isEmpty()) tail else "$head\n$tail"
                    } else {
                        tail
                    }
                }
            val device = deviceSummary()
            val report =
                withContext(Dispatchers.Default) {
                    DiagnosticReport.format(logText, recipeId = graph.sdk.recipe.id, deviceSummary = device)
                }
            onReady(report)
        }
    }

    fun exportDiagnosticBundle(onReady: (DiagnosticBundle) -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val bundle =
                    graph.sdk.logs.exportDiagnosticBundle(
                        id = id,
                        recipeId = graph.sdk.recipe.id,
                        deviceSummary = deviceSummary(),
                    )
                onReady(bundle)
            } catch (e: IOException) {
                onError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun deviceSummary(): String = runCatching { graph.sdk.device() }.getOrNull()?.let { info ->
        val details = listOfNotNull(info.soc, info.gpu, "Android ${info.android}").joinToString(", ")
        "${info.manufacturer} ${info.model} ($details)"
    } ?: "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"

    private companion object {
        const val MAX_LINES = 5_000
        const val MAX_BYTES = 1 shl 20
        const val APPEND_MAX_BYTES = 256 * 1024
        const val HEAD_BYTES = 32 * 1024
        const val LIVE_POLL_INTERVAL_MS = 3_000L

        fun readHead(file: File, maxBytes: Int): String = try {
            RandomAccessFile(file, "r").use { raf ->
                val count = raf.length().coerceAtMost(maxBytes.toLong()).toInt()
                if (count <= 0) return ""
                val buf = ByteArray(count)
                raf.readFully(buf)
                val decoded = buf.decodeToString()
                val cut = decoded.lastIndexOf('\n')
                if (cut > 0 && raf.length() > count) decoded.substring(0, cut) else decoded
            }
        } catch (_: IOException) {
            ""
        }
    }
}
