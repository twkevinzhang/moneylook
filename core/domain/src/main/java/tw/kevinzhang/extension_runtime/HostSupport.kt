package tw.kevinzhang.extension_runtime

import com.google.gson.Gson
import java.util.UUID
import tw.kevinzhang.extension_runtime.bridge.SafeHttpException
import tw.kevinzhang.extension_runtime.capture.ResponseCaptureCollector
import tw.kevinzhang.extension_runtime.data.CapturedSourceDocument
import tw.kevinzhang.extension_runtime.data.SyncResult

fun runtimeFailure(
    error: Exception,
    captureCollector: ResponseCaptureCollector,
): SyncResult.Error = SyncResult.Error(
    message = "extension runtime failed",
    origin = "RUNTIME",
    cause = error,
    rawMessage = error.message ?: error.toString(),
    rawStack = error.stackTraceToString(),
    sourceDocuments = captureCollector.snapshot(),
)

fun runtimeCleanupFailure(
    error: Exception,
    captureCollector: ResponseCaptureCollector,
    completedOutcome: SyncResult,
): SyncResult.Error {
    if (completedOutcome is SyncResult.Error) {
        completedOutcome.cause
            ?.takeUnless { it === error }
            ?.let(error::addSuppressed)
    }
    val failure = runtimeFailure(error, captureCollector)
    val completedDocuments = when (completedOutcome) {
        is SyncResult.Success -> completedOutcome.sourceDocuments
        is SyncResult.Error -> completedOutcome.sourceDocuments
    }
    return failure.copy(
        rawDiagnosticJson = (completedOutcome as? SyncResult.Error)?.rawDiagnosticJson,
        sourceDocuments = failure.sourceDocuments + completedDocuments,
    )
}

fun SyncResult.withCapturedSources(
    captureCollector: ResponseCaptureCollector,
): SyncResult = when (this) {
    is SyncResult.Success -> copy(
        sourceDocuments = captureCollector.snapshot() + sourceDocuments,
    )
    is SyncResult.Error -> copy(
        sourceDocuments = captureCollector.snapshot() + sourceDocuments,
    )
}

fun SyncResult.withAttemptIdentity(
    runId: String,
    runStartedAt: Long,
): SyncResult = when (this) {
    is SyncResult.Success -> copy(runId = runId, runStartedAt = runStartedAt)
    is SyncResult.Error -> copy(runId = runId, runStartedAt = runStartedAt)
}

data class SafeBridgeError(
    val origin: String = "NATIVE_BRIDGE",
    val code: String,
    val message: String,
    val stack: String,
    val exceptionType: String,
)

fun safeBridgeError(error: Exception): SafeBridgeError = SafeBridgeError(
    code = if (error is SafeHttpException) error.code else "HTTP_ERROR",
    message = error.message ?: error.toString(),
    stack = error.stackTraceToString(),
    exceptionType = error.javaClass.name,
)

/** Turns the extension's returned JSON into the result both hosts persist. */
fun scriptSuccessResult(json: String, gson: Gson): SyncResult {
    val result = parseAccounts(json, gson) ?: SyncResult.Error("script result missing 'accounts'")
    val rawResultDocument = rawExtensionDocument("extension.result", "result", json)
    return when (result) {
        is SyncResult.Error -> result.copy(
            rawMessage = result.rawMessage ?: result.message,
            rawDiagnosticJson = result.rawDiagnosticJson ?: json,
            sourceDocuments = result.sourceDocuments + rawResultDocument,
        )
        is SyncResult.Success -> result.copy(
            sourceDocuments = result.sourceDocuments + rawResultDocument,
        )
    }
}

/** Turns the wrapper's diagnostic JSON into a failed result. */
fun scriptErrorResult(diagnosticJson: String, gson: Gson): SyncResult.Error {
    val values = runCatching {
        @Suppress("UNCHECKED_CAST") gson.fromJson(diagnosticJson, Map::class.java) as Map<String, Any?>
    }.getOrNull().orEmpty()
    val origin = values["origin"] as? String ?: "SCRIPT"
    val code = values["code"] as? String
    val frame = values["frame"] as? String
    val rawMessage = values["message"] as? String
    val rawStack = values["stack"] as? String
    val rawErrorDocument = rawExtensionDocument("extension.error", "error", diagnosticJson)
    return SyncResult.Error(
        origin = origin,
        message = "extension script failed",
        code = code,
        scriptFrame = frame,
        rawMessage = rawMessage,
        rawStack = rawStack,
        rawDiagnosticJson = diagnosticJson,
        sourceDocuments = listOf(rawErrorDocument),
    )
}

private fun rawExtensionDocument(
    stage: String,
    path: String,
    json: String,
) = CapturedSourceDocument(
    id = UUID.randomUUID().toString(),
    capturedAt = System.currentTimeMillis(),
    stage = stage,
    transport = "extension_runtime",
    method = "RETURN",
    url = "extension-runtime://script/$path",
    statusCode = null,
    responseHeadersJson = "{}",
    mediaKind = "application/json",
    bodyEncoding = "utf-8",
    representation = "decoded_text",
    bodyBytes = json.toByteArray(Charsets.UTF_8),
)
