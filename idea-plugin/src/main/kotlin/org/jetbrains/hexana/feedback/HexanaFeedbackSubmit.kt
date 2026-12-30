package org.jetbrains.hexana.feedback

import com.intellij.ide.Region
import com.intellij.ide.RegionSettings
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.io.HttpRequests
import com.intellij.util.io.HttpRequests.JSON_CONTENT_TYPE
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.HttpURLConnection
import javax.net.ssl.HttpsURLConnection

private const val RequestIdKey = "Request-Id"

private val SpaceRegex = Regex("\\s")
private val Log = Logger.getInstance("org.jetbrains.hexana.feedback.HexanaFeedbackSubmit")

internal fun submitHexanaFeedback(
    state: SurveyUiState,
    technicalContextPreview: TechnicalContextPreview,
    onDone: () -> Unit,
    onError: () -> Unit,
) {
    ApplicationManager.getApplication().executeOnPooledThread {
        // The platform requires a background thread for getRegion() since 2026.3.
        val url = feedbackUrl(RegionSettings.getRegion())
        val requestData = buildFeedbackRequest(state, technicalContextPreview).toString()

        try {
            HttpRequests
                .post(url, JSON_CONTENT_TYPE)
                .productNameAsUserAgent()
                .accept("application/json")
                .connect { request ->
                    try {
                        request.write(requestData)
                        val connection = request.connection

                        if (connection is HttpsURLConnection && connection.responseCode != 200) {
                            val requestId = connection.getHeaderField(RequestIdKey)
                            val errorResponse = request.readError()
                            Log.info(
                                "Failed to submit Hexana feedback. Status code:${connection.responseCode}\n" +
                                        "Server response:${errorResponse}\nRequest ID:${requestId}",
                            )
                            onError()
                            return@connect
                        }

                        val bytes = request.inputStream.readAllBytes()
                        Log.info(bytes.toString(Charsets.UTF_8))
                        val requestId = request.connection.getHeaderField(RequestIdKey)
                        Log.info("Hexana feedback submitted successfully. Record ID is ${requestId}")
                    } catch (e: IOException) {
                        val errorResponse = (request.connection as? HttpURLConnection)
                            ?.errorStream
                            ?.readAllBytes()
                            ?.toString(Charsets.UTF_8)
                        Log.info(
                            "Failed to submit Hexana feedback.\n" +
                                    "Server response:\n$errorResponse\n" +
                                    "Exception: ${e.stackTraceToString()}",
                        )
                        onError()
                        return@connect
                    }
                    onDone()
                }
        } catch (e: IOException) {
            Log.info("Failed to submit Hexana feedback. Error message:\n${e.message}")
            onError()
        }
    }
}

private fun buildFeedbackRequest(
    state: SurveyUiState,
    technicalContextPreview: TechnicalContextPreview,
) = FeedbackPayloadJson.encodeToJsonElement(
    HexanaFeedbackRequestData.serializer(),
    HexanaFeedbackRequestData(
        formId = HexanaFeedbackFormIdWithDetailedAnswer,
        autoSolve = false,
        email = state.contact,
        subject = HexanaFeedbackTitle,
        comment = createFeedbackMarkdown(state, technicalContextPreview),
        intellijProduct = getProductTag(),
        feedbackType = HexanaFeedbackType,
        privacyConsent = true,
        privacyConsentType = HexanaFeedbackConsentId,
        tags = HexanaFeedbackTags.map { it.replace(SpaceRegex, "_") },
        collectedData = createFeedbackCollectedDataPayload(state, technicalContextPreview),
    ),
).jsonObject

/** Tag of the IDE in the feedback form. [productCode] is the prefix of the build number. */
internal fun feedbackProductTag(productCode: String, fullProductName: String): String = when (productCode) {
    "IU", "IC", "IE" -> "ij_idea1"
    "PS" -> "ij_phpstorm1"
    "WS" -> "ij_webstorm1"
    "PY", "PC", "PE" -> "ij_pycharm1"
    "RM" -> "ij_rubymine1"
    "OC" -> "ij_appcode1"
    "CL" -> if (fullProductName.contains("Nova")) "ij_clion_nova1" else "ij_clion1"
    "DB" -> "ij_datagrip1"
    "GO" -> "ij_goland1"
    "JBC" -> "ij_code_with_me1"
    "DS" -> "ij_dataspell1"
    "RD" -> "ij_rider1"
    "RR" -> "ij_rustrover1"
    "QA" -> "ij_aqua1"
    else -> "undefined"
}

/**
 * Address of the feedback service for [region].
 *
 * The address for China follows `https://www.jetbrains.com.cn/config/JetBrainsResourceMapping.json`. The platform class
 * that reads this list is internal, so a change of the list must be repeated here by hand.
 */
internal fun feedbackUrl(region: Region): String = when (region) {
    Region.CHINA -> "https://forms-service.jetbrains.com.cn/feedback"
    else -> HexanaFeedbackUrl
}

private fun getProductTag(): String = feedbackProductTag(
    ApplicationInfo.getInstance().build.productCode,
    ApplicationNamesInfo.getInstance().fullProductNameWithEdition,
)
