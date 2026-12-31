package org.jetbrains.hexana.run

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jetbrains.hexana.shared.parseLldbFramePc
import java.util.Base64

/** A question for [LldbCommunicator.ask]. LLDB answers a [kind] it does not know with an error. */
class LldbQuestion internal constructor(
    internal val kind: String,
    internal val argument: String,
    internal val changesBreakpoints: Boolean = false,
) {
    companion object {
        /** Runs [command], a complete `breakpoint set ...` command, and reports the breakpoint it created. */
        fun setBreakpoint(command: String): LldbQuestion = LldbQuestion("breakpoint", command, changesBreakpoints = true)

        /** Which breakpoints have a location at the pc of the selected frame? */
        val stoppedAtPc: LldbQuestion = LldbQuestion("stopped-at-pc", "")

        /** Which breakpoints have a location on the source line of the selected frame? None if that line is not valid. */
        val stoppedAtLine: LldbQuestion = LldbQuestion("stopped-at-line", "")

        /** Which breakpoints have at least one resolved location? */
        val resolvedBreakpoints: LldbQuestion = LldbQuestion("resolved-breakpoints", "")
    }
}

/**
 * What LLDB said about one [LldbQuestion].
 *
 * @property error LLDB's own text if the command failed, or the text of an exception in the question's code.
 * @property breakpointId the created breakpoint, with its [locations] and how many of them are resolved.
 * @property matchingBreakpointIds the answer to a question that starts with "which breakpoints".
 */
data class LldbAnswer(
    val error: String? = null,
    val output: String = "",
    val breakpointId: Int? = null,
    val locations: Int = 0,
    val resolvedLocations: Int = 0,
    val matchingBreakpointIds: List<Int> = emptyList(),
)

/**
 * What the [answer] to [LldbQuestion.setBreakpoint] says about an address breakpoint; `null` means no answer in time.
 * Only an answer with an id and all locations resolved is resolved. An error keeps the id if there is one.
 */
fun addressBreakpointOutcome(answer: LldbAnswer?): AddressBreakpointOutcome {
    if (answer == null) return AddressBreakpointOutcome(null, resolved = false, error = "LLDB did not answer in time")
    val error = when {
        answer.error != null -> answer.error
        answer.breakpointId == null -> NOT_CONFIRMED
        answer.resolvedLocations < answer.locations -> "LLDB could not set the breakpoint in the program"
        else -> null
    }
    return AddressBreakpointOutcome(answer.breakpointId, resolved = error == null && answer.locations > 0, error)
}

/**
 * Like [addressBreakpointOutcome] for a line breakpoint. A line can have several locations, and one that is resolved is
 * enough to stop the program.
 */
fun lineBreakpointOutcome(answer: LldbAnswer): AddressBreakpointOutcome =
    addressBreakpointOutcome(if (answer.resolvedLocations > 0) answer.copy(locations = answer.resolvedLocations) else answer)

/** Parses the JSON of an answer. Returns `null` if it is damaged. */
internal fun parseLldbAnswer(json: String): LldbAnswer? = try {
    val fields = JsonParser.parseString(json).asJsonObject
    LldbAnswer(
        error = fields.get("error")?.asString,
        output = fields.get("output")?.asString.orEmpty(),
        breakpointId = fields.get("id")?.asInt,
        locations = fields.intOrZero("locations"),
        resolvedLocations = fields.intOrZero("resolved"),
        matchingBreakpointIds = fields.get("ids")?.asJsonArray?.map { it.asInt }.orEmpty(),
    )
} catch (_: RuntimeException) {
    // Gson reports damaged text and unexpected types with different unchecked exceptions.
    null
}

private fun JsonObject.intOrZero(name: String): Int = get(name)?.asInt ?: 0

internal fun String.encodeBase64(): String = Base64.getEncoder().encodeToString(toByteArray(Charsets.UTF_8))

private const val NOT_CONFIRMED = "LLDB did not confirm the breakpoint"

/**
 * The commands that answer this question in an LLDB without Python, see [LldbCommunicator.ask]. A new breakpoint gets the
 * unique [name], so that [parsePlainAnswer] finds it among other output.
 */
internal fun LldbQuestion.plainCommands(name: String): List<String> =
    when {
        changesBreakpoints -> listOf("$argument --breakpoint-name $name", "breakpoint list $name")
        kind == LldbQuestion.resolvedBreakpoints.kind -> listOf("breakpoint list")
        else -> listOf("frame info", "source info", "breakpoint list -v")
    }

/**
 * Reads the answer to [question] from the output of its [plainCommands]. Other text among the [lines] does not matter: a
 * breakpoint counts only if LLDB lists it under its [name]. LLDB prints the text of an error on another stream, so the
 * answer does not have it.
 */
internal fun parsePlainAnswer(question: LldbQuestion, name: String, lines: List<String>): LldbAnswer = when {
    question.changesBreakpoints -> {
        val created = lines.take(lines.indexOfFirst { it.trim() == name }.coerceAtLeast(0))
            .asReversed().firstNotNullOfOrNull { LISTED_BREAKPOINT.find(it) }
        if (created == null) {
            LldbAnswer(error = NOT_CONFIRMED)
        } else {
            val (id, locations, resolved) = created.destructured
            LldbAnswer(breakpointId = id.toInt(), locations = locations.toInt(), resolvedLocations = resolved.toIntOrNull() ?: 0)
        }
    }
    question.kind == LldbQuestion.stoppedAtPc.kind -> {
        val pc = parseLldbFramePc(lines)
        LldbAnswer(matchingBreakpointIds = listedLocations(lines).filter { pc != null && it.address == pc }.ids())
    }
    question.kind == LldbQuestion.stoppedAtLine.kind -> {
        val line = parseLldbSourceInfo(lines)
        LldbAnswer(matchingBreakpointIds = listedLocations(lines).filter { line != null && it.line == line }.ids())
    }
    question.kind == LldbQuestion.resolvedBreakpoints.kind -> {
        val listed = lines.mapNotNull { LISTED_BREAKPOINT.find(it)?.groupValues }
        LldbAnswer(matchingBreakpointIds = listed.filter { (it[3].toIntOrNull() ?: 0) > 0 }.map { it[1].toInt() })
    }
    else -> LldbAnswer(error = "unknown question: ${question.kind}")
}

/** The full path and the line in the output of `source info`, or `null` if the selected frame has none. */
internal fun parseLldbSourceInfo(lines: List<String>): Pair<String, Int>? =
    lines.firstNotNullOfOrNull { SOURCE_INFO.find(it) }?.let { sourceLine(it.groupValues[1]) }

private class ListedLocation(val breakpointId: Int) {
    var address: ULong? = null
    var line: Pair<String, Int>? = null
}

private fun List<ListedLocation>.ids(): List<Int> = map { it.breakpointId }.distinct()

/** Reads the output of `breakpoint list -v`. */
private fun listedLocations(lines: List<String>): List<ListedLocation> {
    val locations = ArrayList<ListedLocation>()
    for (text in lines) {
        LISTED_LOCATION.find(text)?.let { locations += ListedLocation(it.groupValues[1].toInt()) }
        val location = locations.lastOrNull() ?: continue
        LISTED_ADDRESS.find(text)?.let { location.address = it.groupValues[1].toULongOrNull(16) }
        LISTED_LINE.find(text)?.let { location.line = sourceLine(it.groupValues[1]) }
    }
    return locations
}

private fun sourceLine(text: String): Pair<String, Int>? =
    SOURCE_LINE.find(text.trim())?.destructured?.let { (path, line) -> line.toIntOrNull()?.let { path to it } }

/** `1: file = 'loop.c', line = 3, exact_match = 0, locations = 1, resolved = 1, hit count = 0` */
private val LISTED_BREAKPOINT = Regex("""^(\d+): .*\blocations = (\d+)(?:, resolved = (\d+))?""")

/** `    1.1:`, followed by indented lines such as `address = 0x400000000000005e` and `location = /src/loop.c:3:11` */
private val LISTED_LOCATION = Regex("""^\s+(\d+)\.\d+:""")
private val LISTED_ADDRESS = Regex("""^\s+address = 0x([0-9a-fA-F]+)\s*$""")
private val LISTED_LINE = Regex("""^\s+location = (.+)$""")

/** `[0x400000000000005e-0x4000000000000065): /src/loop.c:3:11` */
private val SOURCE_INFO = Regex("""^\[0x[0-9a-fA-F]+-0x[0-9a-fA-F]+\): (.+)$""")
private val SOURCE_LINE = Regex("""^(.+?):(\d+)(?::\d+)?$""")

/** Defines `lldb.hexana_ask` in LLDB's Python, see [LldbCommunicator.ask]. */
private val QUESTION_CODE = """
import base64, json, re, sys
import lldb

def cut(text):
    return text.strip()[:200]

def set_breakpoint(command):
    result = lldb.SBCommandReturnObject()
    lldb.debugger.GetCommandInterpreter().HandleCommand(command, result)
    output = result.GetOutput() or ''
    answer = {'output': cut(output)}
    if not result.Succeeded():
        answer['error'] = cut(result.GetError() or '') or 'the command failed'
    created = re.search(r'Breakpoint (\d+):', output)
    if created:
        number = int(created.group(1))
        breakpoint = lldb.debugger.GetSelectedTarget().FindBreakpointByID(number)
        answer['id'] = number
        answer['locations'] = breakpoint.GetNumLocations()
        answer['resolved'] = breakpoint.GetNumResolvedLocations()
    return answer

def matching(is_match):
    target = lldb.debugger.GetSelectedTarget()
    ids = []
    for i in range(target.GetNumBreakpoints()):
        breakpoint = target.GetBreakpointAtIndex(i)
        locations = [breakpoint.GetLocationAtIndex(j) for j in range(breakpoint.GetNumLocations())]
        if any(is_match(location) for location in locations):
            ids.append(breakpoint.GetID())
    return {'ids': ids}

def selected_frame():
    return lldb.debugger.GetSelectedTarget().GetProcess().GetSelectedThread().GetSelectedFrame()

def stopped_at_pc(_):
    frame = selected_frame()
    pc = frame.GetPC() if frame.IsValid() else lldb.LLDB_INVALID_ADDRESS
    if pc == lldb.LLDB_INVALID_ADDRESS:
        return {'ids': []}
    return matching(lambda location: location.GetLoadAddress() == pc)

def line_of(entry):
    if not entry.IsValid():
        return None
    file = entry.GetFileSpec()
    return (file.GetDirectory(), file.GetFilename(), entry.GetLine())

def stopped_at_line(_):
    frame = selected_frame()
    line = line_of(frame.GetLineEntry()) if frame.IsValid() else None
    if line is None:
        return {'ids': []}
    return matching(lambda location: line_of(location.GetAddress().GetLineEntry()) == line)

def resolved_breakpoints(_):
    return matching(lambda location: location.IsResolved())

kinds = {
    'breakpoint': set_breakpoint,
    'stopped-at-pc': stopped_at_pc,
    'stopped-at-line': stopped_at_line,
    'resolved-breakpoints': resolved_breakpoints,
}

def hexana_ask(question_id, kind, argument):
    try:
        answer = kinds[kind](base64.b64decode(argument).decode('utf-8'))
    except Exception as e:
        answer = {'error': cut(repr(e))}
    sys.stdout.write('\n__HEXANA_ANSWER_' + question_id + '__' + json.dumps(answer) + '__HEXANA_ANSWER_END__\n')
    sys.stdout.flush()

lldb.hexana_ask = hexana_ask
""".trimStart()

/** The LLDB command that installs [QUESTION_CODE]. Base64 needs no quoting and no temporary file. */
internal val INSTALL_QUESTION_CODE =
    "script exec(__import__('base64').b64decode('${QUESTION_CODE.encodeBase64()}').decode(), {})"
