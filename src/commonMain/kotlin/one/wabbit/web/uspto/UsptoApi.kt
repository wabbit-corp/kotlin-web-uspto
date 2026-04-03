package one.wabbit.web.uspto

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import one.wabbit.web.common.Etiquette
import one.wabbit.web.common.RetryAction
import one.wabbit.web.common.RetryPolicy
import one.wabbit.web.common.Schedule
import one.wabbit.web.common.Timeouts
import one.wabbit.web.common.applyEtiquette
import one.wabbit.web.common.applyTimeouts
import one.wabbit.web.common.runWithRetry
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val DEFAULT_OA_REJECTIONS_BULK_URL =
    "https://dh-opendata.s3.amazonaws.com/s3fs-public/2007_2025/oa_allrej_2007_2025.zip"

private const val DEFAULT_PTAB_PROCEEDINGS_SEARCH_PATH = "/api/v1/patent/trials/proceedings/search"
private const val DEFAULT_PATENT_FILE_WRAPPER_SEARCH_PATH = "/api/v1/patent/file-wrapper/search"
private const val DEFAULT_TSDR_BASE_URL = "https://tsdr.uspto.gov"

enum class UsptoDsDataset(
    val dataset: String,
    val defaultVersion: String,
) {
    OFFICE_ACTIONS("oa_actions", "v1"),
    OFFICE_ACTION_CITATIONS("oa_citations", "v2"),
    OFFICE_ACTION_REJECTIONS("oa_rejections", "v2"),
}

@Serializable
data class UsptoDsFieldsResponse(
    val apiKey: String? = null,
    @SerialName("apiVersionNumber") val apiVersionNumber: String? = null,
    @SerialName("apiUrl") val apiUrl: String? = null,
    @SerialName("apiDocumentationUrl") val apiDocumentationUrl: String? = null,
    @SerialName("apiStatus") val apiStatus: String? = null,
    @SerialName("fieldCount") val fieldCount: Int? = null,
    val fields: List<String> = emptyList(),
    @SerialName("lastDataUpdatedDate") val lastDataUpdatedDate: String? = null,
)

@Serializable
data class UsptoDsSearchResponse(
    val response: UsptoDsSearchPage = UsptoDsSearchPage(),
)

@Serializable
data class UsptoDsSearchPage(
    @SerialName("numFound") val numFound: Int = 0,
    val docs: List<JsonObject> = emptyList(),
)

data class UsptoDsSearchRequest(
    val dataset: UsptoDsDataset,
    val version: String = dataset.defaultVersion,
    val criteria: String = "*:*",
    val start: Int? = null,
    val rows: Int? = null,
) {
    init {
        require(version.isNotBlank()) { "version must not be blank" }
        require(criteria.isNotBlank()) { "criteria must not be blank" }
        require(start == null || start >= 0) { "start must be non-negative" }
        require(rows == null || rows > 0) { "rows must be positive" }
    }
}

data class UsptoAssignmentSearchFilter(
    val filterBy: String? = null,
    val rowsPerPage: Int = 10,
    val currentPage: Int = 1,
) {
    init {
        require(filterBy == null || filterBy.isNotBlank()) { "filterBy must not be blank if provided" }
        require(rowsPerPage > 0) { "rowsPerPage must be positive" }
        require(currentPage > 0) { "currentPage must be positive" }
    }

    fun toJson(): JsonObject =
        buildJsonObject {
            filterBy?.let { put("filterBy", it) }
            put("rowsPerPage", rowsPerPage)
            put("currentPage", currentPage)
        }
}

data class UsptoAssignmentPatentSearchRequest(
    val property: Map<String, String>,
    val searchBy: String,
    val dataFilter: UsptoAssignmentSearchFilter = UsptoAssignmentSearchFilter(),
) {
    init {
        require(property.isNotEmpty()) { "property must not be empty" }
        require(property.keys.all { it.isNotBlank() }) { "property names must not be blank" }
        require(property.values.all { it.isNotBlank() }) { "property values must not be blank" }
        require(searchBy.isNotBlank()) { "searchBy must not be blank" }
    }
}

data class UsptoAssignmentPatentDetailRequest(
    val reelNumber: String,
    val frameNumber: String,
    val searchBy: String = "reelFrame",
    val dataFilter: UsptoAssignmentSearchFilter = UsptoAssignmentSearchFilter(),
) {
    init {
        require(reelNumber.isNotBlank()) { "reelNumber must not be blank" }
        require(frameNumber.isNotBlank()) { "frameNumber must not be blank" }
        require(searchBy.isNotBlank()) { "searchBy must not be blank" }
    }
}

data class UsptoAssignmentAdvancedSearchRequest(
    val searchCriteria: JsonArray,
    val dataFilter: UsptoAssignmentSearchFilter = UsptoAssignmentSearchFilter(),
) {
    init {
        require(searchCriteria.isNotEmpty()) { "searchCriteria must not be empty" }
    }
}

data class UsptoAssignmentTrademarkSearchRequest(
    val property: Map<String, String>,
    val searchBy: String,
    val dataFilter: UsptoAssignmentSearchFilter = UsptoAssignmentSearchFilter(),
) {
    init {
        require(property.isNotEmpty()) { "property must not be empty" }
        require(property.keys.all { it.isNotBlank() }) { "property names must not be blank" }
        require(property.values.all { it.isNotBlank() }) { "property values must not be blank" }
        require(searchBy.isNotBlank()) { "searchBy must not be blank" }
    }
}

data class UsptoAssignmentTrademarkDetailRequest(
    val reelNumber: String,
    val frameNumber: String,
    val searchBy: String = "reelFrame",
    val dataFilter: UsptoAssignmentSearchFilter = UsptoAssignmentSearchFilter(),
) {
    init {
        require(reelNumber.isNotBlank()) { "reelNumber must not be blank" }
        require(frameNumber.isNotBlank()) { "frameNumber must not be blank" }
        require(searchBy.isNotBlank()) { "searchBy must not be blank" }
    }
}

data class UsptoOdpSearchRequest(
    val path: String,
    val queryParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(path.isNotBlank()) { "path must not be blank" }
        require(queryParameters.keys.all { it.isNotBlank() }) { "query parameter names must not be blank" }
        require(queryParameters.values.all { it.isNotBlank() }) { "query parameter values must not be blank" }
    }
}

enum class UsptoTrademarkIdentifierKind(val queryPrefix: String) {
    SERIAL_NUMBER("sn"),
    REGISTRATION_NUMBER("rn"),
    REFERENCE_NUMBER("ref"),
    INTERNATIONAL_REGISTRATION_NUMBER("ir"),
}

data class UsptoTrademarkIdentifier(
    val kind: UsptoTrademarkIdentifierKind,
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "identifier value must not be blank" }
    }

    fun toQuerySegment(): String = "${kind.queryPrefix}${value.trim()}"
}

data class UsptoTrademarkCaseDocumentsRequest(
    val identifiers: List<UsptoTrademarkIdentifier>,
    val date: String? = null,
    val fromDate: String? = null,
    val toDate: String? = null,
    val category: String? = null,
    val documentType: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(identifiers.isNotEmpty()) { "identifiers must not be empty" }
        require(date == null || date.isNotBlank()) { "date must not be blank if provided" }
        require(fromDate == null || fromDate.isNotBlank()) { "fromDate must not be blank if provided" }
        require(toDate == null || toDate.isNotBlank()) { "toDate must not be blank if provided" }
        require(category == null || category.isNotBlank()) { "category must not be blank if provided" }
        require(documentType == null || documentType.isNotBlank()) { "documentType must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
        require(
            listOfNotNull(date, fromDate, toDate, category, documentType).all { parameterValue ->
                parameterValue.none { it == '&' || it == '?' }
            },
        ) { "document query values must not contain raw query delimiters" }
        require(extraParameters.keys.all { key -> key.none { it == '&' || it == '?' || it == '=' } }) {
            "extra parameter names must not contain raw query delimiters"
        }
        require(extraParameters.values.all { value -> value.none { it == '&' || it == '?' } }) {
            "extra parameter values must not contain raw query delimiters"
        }
    }
}

@Serializable
data class UsptoAssignmentConfigEnvelope(
    val error: JsonObject = JsonObject(emptyMap()),
    @SerialName("successResponse") val successResponse: UsptoAssignmentSuccessResponse? = null,
)

@Serializable
data class UsptoAssignmentSuccessResponse(
    val data: UsptoAssignmentPublicConfig? = null,
)

@Serializable
data class UsptoAssignmentPublicConfig(
    @SerialName("jwtIssuer") val jwtIssuer: String? = null,
    @SerialName("clientId") val clientId: String? = null,
    @SerialName("warnAfter") val warnAfter: String? = null,
    @SerialName("warnDuration") val warnDuration: String? = null,
    @SerialName("patentSearchLimit") val patentSearchLimit: String? = null,
    @SerialName("ipasUrl") val ipasUrl: String? = null,
    @SerialName("myUsptoAccountUrl") val myUsptoAccountUrl: String? = null,
    @SerialName("ppubsPubUrl") val ppubsPubUrl: String? = null,
    @SerialName("ppubsAppUrl") val ppubsAppUrl: String? = null,
    @SerialName("tsdrSerialUrl") val tsdrSerialUrl: String? = null,
    @SerialName("tsdrMarkImgUrl") val tsdrMarkImgUrl: String? = null,
)

data class UsptoDownload(
    val bytes: ByteArray,
    val contentType: String? = null,
    val fileName: String? = null,
)

sealed class UsptoApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidInput(message: String) : UsptoApiError(message)

    class Http(
        val url: String,
        val status: Int,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : UsptoApiError(
            buildString {
                append("HTTP ")
                append(status)
                append(" from ")
                append(url)
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class RateLimit(
        val url: String,
        val retryAfter: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : UsptoApiError(
            buildString {
                append("Rate limit exceeded for ")
                append(url)
                if (!retryAfter.isNullOrBlank()) {
                    append(" (Retry-After: ")
                    append(retryAfter)
                    append(')')
                }
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class Network(
        val url: String,
        cause: Throwable,
    ) : UsptoApiError(
            "Network failure talking to $url: ${cause::class.simpleName}: ${cause.message}",
            cause,
        )

    class Parse(
        val url: String,
        val bodySample: String,
        cause: Throwable,
    ) : UsptoApiError(
            "Failed to parse USPTO response from $url: ${cause::class.simpleName}: ${cause.message}; body sample: ${bodySample.take(256)}",
            cause,
        )
}

typealias UsptoRetryPolicy = RetryPolicy<UsptoApiError>

interface UsptoApi {
    data class RequestTrace(
        val endpoint: String,
        val url: String,
        val status: Int?,
        val duration: Duration?,
        val responseBody: String?,
        val error: UsptoApiError?,
    )

    data class Config(
        val developerBaseUrl: String = "https://developer.uspto.gov",
        val assignmentBaseUrl: String = "https://assignmentcenter.uspto.gov",
        val odpBaseUrl: String = "https://data.uspto.gov",
        val tsdrBaseUrl: String = DEFAULT_TSDR_BASE_URL,
        val tsdrApiKey: String? = null,
        val tsdrApiKeyHeaderName: String = "USPTO-API-KEY",
        val odpApiKey: String? = null,
        val odpApiKeyHeaderName: String = "x-api-key",
        val officeActionRejectionsBulkUrl: String = DEFAULT_OA_REJECTIONS_BULK_URL,
        val etiquette: Etiquette = Etiquette("one.wabbit.web.uspto/0.1"),
        val timeouts: Timeouts = Timeouts(
            request = 30.seconds,
            connect = 30.seconds,
            socket = 30.seconds,
        ),
        val retryPolicy: UsptoRetryPolicy? = defaultUsptoRetryPolicy(),
        val onRequestTrace: ((RequestTrace) -> Unit)? = null,
    ) {
        init {
            require(developerBaseUrl.isNotBlank()) { "developerBaseUrl must not be blank" }
            require(assignmentBaseUrl.isNotBlank()) { "assignmentBaseUrl must not be blank" }
            require(odpBaseUrl.isNotBlank()) { "odpBaseUrl must not be blank" }
            require(tsdrBaseUrl.isNotBlank()) { "tsdrBaseUrl must not be blank" }
            require(tsdrApiKey == null || tsdrApiKey.isNotBlank()) { "tsdrApiKey must not be blank if provided" }
            require(tsdrApiKeyHeaderName.isNotBlank()) { "tsdrApiKeyHeaderName must not be blank" }
            require(odpApiKey == null || odpApiKey.isNotBlank()) { "odpApiKey must not be blank if provided" }
            require(odpApiKeyHeaderName.isNotBlank()) { "odpApiKeyHeaderName must not be blank" }
            require(officeActionRejectionsBulkUrl.isNotBlank()) { "officeActionRejectionsBulkUrl must not be blank" }
        }
    }

    val config: Config

    suspend fun getDatasetFields(
        dataset: UsptoDsDataset,
        version: String = dataset.defaultVersion,
    ): UsptoDsFieldsResponse

    suspend fun searchDataset(request: UsptoDsSearchRequest): UsptoDsSearchResponse

    suspend fun searchOfficeActions(
        criteria: String = "*:*",
        start: Int? = null,
        rows: Int? = null,
    ): UsptoDsSearchResponse

    suspend fun searchOfficeActionCitations(
        criteria: String = "*:*",
        start: Int? = null,
        rows: Int? = null,
    ): UsptoDsSearchResponse

    suspend fun searchOfficeActionRejections(
        criteria: String = "*:*",
        start: Int? = null,
        rows: Int? = null,
    ): UsptoDsSearchResponse

    suspend fun getAssignmentConfig(): UsptoAssignmentPublicConfig

    suspend fun searchPatentAssignments(request: UsptoAssignmentPatentSearchRequest): JsonElement

    suspend fun getPatentAssignmentDetails(request: UsptoAssignmentPatentDetailRequest): JsonElement

    suspend fun searchPatentAssignmentsAdvanced(request: UsptoAssignmentAdvancedSearchRequest): JsonElement

    suspend fun exportPatentAssignments(searchCriteria: JsonArray): UsptoDownload

    suspend fun searchTrademarkAssignments(request: UsptoAssignmentTrademarkSearchRequest): JsonElement

    suspend fun getTrademarkAssignmentDetails(request: UsptoAssignmentTrademarkDetailRequest): JsonElement

    suspend fun searchTrademarkAssignmentsAdvanced(request: UsptoAssignmentAdvancedSearchRequest): JsonElement

    suspend fun exportTrademarkAssignments(searchCriteria: JsonArray): UsptoDownload

    suspend fun createNoticeOfRecordation(
        reelNumber: String,
        frameNumber: String,
        applicationType: String = "patent",
    ): UsptoDownload

    suspend fun getNoticeOfRecordation(
        reelNumber: String,
        frameNumber: String,
        applicationType: String = "patent",
    ): UsptoDownload

    suspend fun getTrademarkCaseStatusXml(serialNumber: String): String

    suspend fun getTrademarkCaseStatusHtml(serialNumber: String): String

    suspend fun downloadTrademarkCaseStatusPdf(serialNumber: String): UsptoDownload

    suspend fun downloadTrademarkCaseContentZip(serialNumber: String): UsptoDownload

    suspend fun getTrademarkCaseDocumentsMetadataXml(request: UsptoTrademarkCaseDocumentsRequest): String

    suspend fun downloadTrademarkCaseDocumentsPdf(request: UsptoTrademarkCaseDocumentsRequest): UsptoDownload

    suspend fun downloadTrademarkCaseDocumentsZip(request: UsptoTrademarkCaseDocumentsRequest): UsptoDownload

    suspend fun downloadTrademarkRawImage(serialNumber: String): UsptoDownload

    suspend fun downloadBulkFile(url: String): UsptoDownload

    suspend fun downloadOfficeActionRejectionsBulkArchive(): UsptoDownload

    suspend fun downloadTrademarkTdxfApplicationsArchive(url: String): UsptoDownload

    suspend fun downloadTrademarkTdxfAssignmentsArchive(url: String): UsptoDownload

    suspend fun downloadTrademarkTtabArchive(url: String): UsptoDownload

    suspend fun searchOdp(request: UsptoOdpSearchRequest): JsonElement

    suspend fun searchPtabProceedings(
        queryParameters: Map<String, String> = emptyMap(),
    ): JsonElement

    suspend fun searchPatentFileWrappers(
        queryParameters: Map<String, String> = emptyMap(),
    ): JsonElement

    companion object {
        fun defaultUsptoRetryPolicy(): UsptoRetryPolicy {
            val schedule =
                Schedule.retries(
                    maxRetries = 4,
                    baseDelay = 200.milliseconds,
                    maxDelay = 5.seconds,
                    jitterFactor = 0.2,
                )

            return RetryPolicy(schedule) { error, _ ->
                when (error) {
                    is UsptoApiError.Network,
                    is UsptoApiError.RateLimit -> RetryAction.Retry()
                    is UsptoApiError.Http -> {
                        if (error.status in 500..599) RetryAction.Retry() else RetryAction.Stop
                    }
                    is UsptoApiError.InvalidInput,
                    is UsptoApiError.Parse -> RetryAction.Stop
                }
            }
        }
    }
}

class KtorUsptoApi(
    private val httpClient: HttpClient,
    override val config: UsptoApi.Config = UsptoApi.Config(),
) : UsptoApi {
    init {
        requireNotNull(httpClient.pluginOrNull(HttpTimeout)) {
            "HttpClient must install HttpTimeout"
        }
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
            coerceInputValues = true
        }

    override suspend fun getDatasetFields(
        dataset: UsptoDsDataset,
        version: String,
    ): UsptoDsFieldsResponse =
        decode(
            baseUrl = config.developerBaseUrl,
            path = "/ds-api/${dataset.dataset}/${version.trim()}/fields",
            endpoint = "ds-fields",
            serializer = UsptoDsFieldsResponse.serializer(),
        )

    override suspend fun searchDataset(request: UsptoDsSearchRequest): UsptoDsSearchResponse {
        val parameters =
            buildMap {
                put("criteria", request.criteria)
                request.start?.let { put("start", it.toString()) }
                request.rows?.let { put("rows", it.toString()) }
            }

        return decode(
            baseUrl = config.developerBaseUrl,
            path = "/ds-api/${request.dataset.dataset}/${request.version.trim()}/records",
            endpoint = "ds-records",
            serializer = UsptoDsSearchResponse.serializer(),
            method = HttpMethod.Post,
            formParameters = parameters,
        )
    }

    override suspend fun searchOfficeActions(
        criteria: String,
        start: Int?,
        rows: Int?,
    ): UsptoDsSearchResponse =
        searchDataset(
            UsptoDsSearchRequest(
                dataset = UsptoDsDataset.OFFICE_ACTIONS,
                criteria = criteria,
                start = start,
                rows = rows,
            ),
        )

    override suspend fun searchOfficeActionCitations(
        criteria: String,
        start: Int?,
        rows: Int?,
    ): UsptoDsSearchResponse =
        searchDataset(
            UsptoDsSearchRequest(
                dataset = UsptoDsDataset.OFFICE_ACTION_CITATIONS,
                criteria = criteria,
                start = start,
                rows = rows,
            ),
        )

    override suspend fun searchOfficeActionRejections(
        criteria: String,
        start: Int?,
        rows: Int?,
    ): UsptoDsSearchResponse =
        searchDataset(
            UsptoDsSearchRequest(
                dataset = UsptoDsDataset.OFFICE_ACTION_REJECTIONS,
                criteria = criteria,
                start = start,
                rows = rows,
            ),
        )

    override suspend fun getAssignmentConfig(): UsptoAssignmentPublicConfig {
        val envelope =
            decode(
                baseUrl = config.assignmentBaseUrl,
                path = "/ipas/api/config",
                endpoint = "assignment-config",
                serializer = UsptoAssignmentConfigEnvelope.serializer(),
            )

        return envelope.successResponse?.data
            ?: throw UsptoApiError.Parse(
                url = "${config.assignmentBaseUrl.removeSuffix("/")}/ipas/api/config",
                bodySample = json.encodeToString(UsptoAssignmentConfigEnvelope.serializer(), envelope),
                cause = IllegalStateException("assignment config did not contain successResponse.data"),
            )
    }

    override suspend fun searchPatentAssignments(request: UsptoAssignmentPatentSearchRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/patent",
            endpoint = "assignment-patent-search",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put(
                        "property",
                        buildJsonObject {
                            request.property.forEach { (key, value) -> put(key, value) }
                        },
                    )
                    put("searchBy", request.searchBy)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun getPatentAssignmentDetails(request: UsptoAssignmentPatentDetailRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/patent",
            endpoint = "assignment-patent-details",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put("reelNumber", request.reelNumber)
                    put("frameNumber", request.frameNumber)
                    put("searchBy", request.searchBy)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun searchPatentAssignmentsAdvanced(request: UsptoAssignmentAdvancedSearchRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/patent",
            endpoint = "assignment-patent-advanced-search",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put("searchCriteria", request.searchCriteria)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun exportPatentAssignments(searchCriteria: JsonArray): UsptoDownload {
        require(searchCriteria.isNotEmpty()) { "searchCriteria must not be empty" }
        val raw =
            executeRequest(
                baseUrl = config.assignmentBaseUrl,
                path = "/ipas/search/api/v2/public/patent/exportPublicPatentData",
                endpoint = "assignment-patent-export",
                method = HttpMethod.Post,
                jsonBody = buildJsonObject { put("searchCriteria", searchCriteria) },
                accept = null,
            )
        return raw.toDownload()
    }

    override suspend fun searchTrademarkAssignments(request: UsptoAssignmentTrademarkSearchRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/trademark",
            endpoint = "assignment-trademark-search",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put(
                        "property",
                        buildJsonObject {
                            request.property.forEach { (key, value) -> put(key, value) }
                        },
                    )
                    put("searchBy", request.searchBy)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun getTrademarkAssignmentDetails(request: UsptoAssignmentTrademarkDetailRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/trademark",
            endpoint = "assignment-trademark-details",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put("reelNumber", request.reelNumber)
                    put("frameNumber", request.frameNumber)
                    put("searchBy", request.searchBy)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun searchTrademarkAssignmentsAdvanced(request: UsptoAssignmentAdvancedSearchRequest): JsonElement =
        decodeJsonElement(
            baseUrl = config.assignmentBaseUrl,
            path = "/ipas/search/api/v2/public/search/trademark",
            endpoint = "assignment-trademark-advanced-search",
            method = HttpMethod.Post,
            jsonBody =
                buildJsonObject {
                    put("searchCriteria", request.searchCriteria)
                    put("dataFilter", request.dataFilter.toJson())
                },
        )

    override suspend fun exportTrademarkAssignments(searchCriteria: JsonArray): UsptoDownload {
        require(searchCriteria.isNotEmpty()) { "searchCriteria must not be empty" }
        val raw =
            executeRequest(
                baseUrl = config.assignmentBaseUrl,
                path = "/ipas/search/api/v2/public/trademark/exportTradeMarkData",
                endpoint = "assignment-trademark-export",
                method = HttpMethod.Post,
                jsonBody = buildJsonObject { put("searchCriteria", searchCriteria) },
                accept = null,
            )
        return raw.toDownload()
    }

    override suspend fun createNoticeOfRecordation(
        reelNumber: String,
        frameNumber: String,
        applicationType: String,
    ): UsptoDownload {
        validateNorInput(reelNumber, frameNumber, applicationType)
        val raw =
            executeRequest(
                baseUrl = config.assignmentBaseUrl,
                path = "/ipas/search/api/v2/provider/create/nor_by_role/${applicationType.trim()}/${reelNumber.trim()}/${frameNumber.trim()}",
                endpoint = "assignment-nor-create",
                accept = null,
            )
        return raw.toDownload()
    }

    override suspend fun getNoticeOfRecordation(
        reelNumber: String,
        frameNumber: String,
        applicationType: String,
    ): UsptoDownload {
        validateNorInput(reelNumber, frameNumber, applicationType)
        val norId = "${reelNumber.trim()}_${frameNumber.trim()}_nor"
        val raw =
            executeRequest(
                baseUrl = config.assignmentBaseUrl,
                path = "/ipas/search/api/v2/provider/view/nor_by_role/${applicationType.trim()}/$norId",
                endpoint = "assignment-nor-view",
                accept = null,
            )
        return raw.toDownload()
    }

    override suspend fun getTrademarkCaseStatusXml(serialNumber: String): String =
        executeTsdRTextRequest(
            path = buildTsdRCaseStatusPath(serialNumber, "info.xml"),
            endpoint = "tsdr-status-xml",
        )

    override suspend fun getTrademarkCaseStatusHtml(serialNumber: String): String =
        executeTsdRTextRequest(
            path = buildTsdRCaseStatusPath(serialNumber, "info.html"),
            endpoint = "tsdr-status-html",
        )

    override suspend fun downloadTrademarkCaseStatusPdf(serialNumber: String): UsptoDownload =
        executeTsdRDownloadRequest(
            path = buildTsdRCaseStatusPath(serialNumber, "download.pdf"),
            endpoint = "tsdr-status-pdf",
        )

    override suspend fun downloadTrademarkCaseContentZip(serialNumber: String): UsptoDownload =
        executeTsdRDownloadRequest(
            path = buildTsdRCaseStatusPath(serialNumber, "content.zip"),
            endpoint = "tsdr-status-zip",
        )

    override suspend fun getTrademarkCaseDocumentsMetadataXml(request: UsptoTrademarkCaseDocumentsRequest): String =
        executeTsdRTextRequest(
            absoluteUrl = buildTsdRCaseDocsUrl("bundle.xml", request, config.tsdrBaseUrl),
            endpoint = "tsdr-docs-xml",
        )

    override suspend fun downloadTrademarkCaseDocumentsPdf(request: UsptoTrademarkCaseDocumentsRequest): UsptoDownload =
        executeTsdRDownloadRequest(
            absoluteUrl = buildTsdRCaseDocsUrl("bundle.pdf", request, config.tsdrBaseUrl),
            endpoint = "tsdr-docs-pdf",
        )

    override suspend fun downloadTrademarkCaseDocumentsZip(request: UsptoTrademarkCaseDocumentsRequest): UsptoDownload =
        executeTsdRDownloadRequest(
            absoluteUrl = buildTsdRCaseDocsUrl("bundle.zip", request, config.tsdrBaseUrl),
            endpoint = "tsdr-docs-zip",
        )

    override suspend fun downloadTrademarkRawImage(serialNumber: String): UsptoDownload =
        executeTsdRDownloadRequest(
            path = buildTsdRRawImagePath(serialNumber),
            endpoint = "tsdr-raw-image",
        )

    override suspend fun downloadBulkFile(url: String): UsptoDownload {
        val normalizedUrl = url.trim()
        if (normalizedUrl.isEmpty()) {
            throw UsptoApiError.InvalidInput("url must not be blank")
        }
        val raw =
            executeRequest(
                baseUrl = "",
                absoluteUrl = normalizedUrl,
                endpoint = "bulk-download",
                accept = null,
            )
        return raw.toDownload()
    }

    override suspend fun downloadOfficeActionRejectionsBulkArchive(): UsptoDownload =
        downloadBulkFile(config.officeActionRejectionsBulkUrl)

    override suspend fun downloadTrademarkTdxfApplicationsArchive(url: String): UsptoDownload =
        downloadBulkFile(url)

    override suspend fun downloadTrademarkTdxfAssignmentsArchive(url: String): UsptoDownload =
        downloadBulkFile(url)

    override suspend fun downloadTrademarkTtabArchive(url: String): UsptoDownload =
        downloadBulkFile(url)

    override suspend fun searchOdp(request: UsptoOdpSearchRequest): JsonElement {
        val apiKey = config.odpApiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            throw UsptoApiError.InvalidInput("ODP API key is required for ODP requests")
        }

        return decodeJsonElement(
            baseUrl = config.odpBaseUrl,
            path = normalizePath(request.path),
            endpoint = "odp-search",
            queryParameters = request.queryParameters,
            extraHeaders = mapOf(config.odpApiKeyHeaderName to apiKey),
        )
    }

    override suspend fun searchPtabProceedings(queryParameters: Map<String, String>): JsonElement =
        searchOdp(
            UsptoOdpSearchRequest(
                path = DEFAULT_PTAB_PROCEEDINGS_SEARCH_PATH,
                queryParameters = queryParameters,
            ),
        )

    override suspend fun searchPatentFileWrappers(queryParameters: Map<String, String>): JsonElement =
        searchOdp(
            UsptoOdpSearchRequest(
                path = DEFAULT_PATENT_FILE_WRAPPER_SEARCH_PATH,
                queryParameters = queryParameters,
            ),
        )

    private suspend fun executeTsdRTextRequest(
        path: String? = null,
        absoluteUrl: String? = null,
        endpoint: String,
    ): String =
        executeRequest(
            baseUrl = config.tsdrBaseUrl,
            path = path,
            absoluteUrl = absoluteUrl,
            endpoint = endpoint,
            accept = null,
            extraHeaders = tsdrHeaders(),
        ).bodyText

    private suspend fun executeTsdRDownloadRequest(
        path: String? = null,
        absoluteUrl: String? = null,
        endpoint: String,
    ): UsptoDownload =
        executeRequest(
            baseUrl = config.tsdrBaseUrl,
            path = path,
            absoluteUrl = absoluteUrl,
            endpoint = endpoint,
            accept = null,
            extraHeaders = tsdrHeaders(),
        ).toDownload()

    private fun tsdrHeaders(): Map<String, String> =
        config.tsdrApiKey?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { mapOf(config.tsdrApiKeyHeaderName to it) }
            ?: emptyMap()

    private suspend fun <T> decode(
        baseUrl: String,
        path: String,
        endpoint: String,
        serializer: KSerializer<T>,
        method: HttpMethod = HttpMethod.Get,
        queryParameters: Map<String, String> = emptyMap(),
        formParameters: Map<String, String> = emptyMap(),
        jsonBody: JsonObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): T {
        val raw =
            executeRequest(
                baseUrl = baseUrl,
                path = path,
                endpoint = endpoint,
                method = method,
                queryParameters = queryParameters,
                formParameters = formParameters,
                jsonBody = jsonBody,
                extraHeaders = extraHeaders,
            )

        try {
            return json.decodeFromString(serializer, raw.bodyText)
        } catch (cause: Throwable) {
            throw UsptoApiError.Parse(raw.url, raw.bodyText, cause)
        }
    }

    private suspend fun decodeJsonElement(
        baseUrl: String,
        path: String,
        endpoint: String,
        method: HttpMethod = HttpMethod.Get,
        queryParameters: Map<String, String> = emptyMap(),
        formParameters: Map<String, String> = emptyMap(),
        jsonBody: JsonObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonElement {
        val raw =
            executeRequest(
                baseUrl = baseUrl,
                path = path,
                endpoint = endpoint,
                method = method,
                queryParameters = queryParameters,
                formParameters = formParameters,
                jsonBody = jsonBody,
                extraHeaders = extraHeaders,
            )

        try {
            return json.parseToJsonElement(raw.bodyText)
        } catch (cause: Throwable) {
            throw UsptoApiError.Parse(raw.url, raw.bodyText, cause)
        }
    }

    private suspend fun executeRequest(
        baseUrl: String,
        path: String? = null,
        absoluteUrl: String? = null,
        endpoint: String,
        method: HttpMethod = HttpMethod.Get,
        queryParameters: Map<String, String> = emptyMap(),
        formParameters: Map<String, String> = emptyMap(),
        jsonBody: JsonObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        accept: ContentType? = ContentType.Application.Json,
    ): RawUsptoResponse {
        val url =
            absoluteUrl ?: buildString {
                append(baseUrl.removeSuffix("/"))
                append(normalizePath(requireNotNull(path)))
            }

        val requestBlock: HttpRequestBuilder.() -> Unit = {
            this.method = method
            expectSuccess = false
            accept?.let { accept(it) }
            applyEtiquette(config.etiquette)
            applyTimeouts(config.timeouts)
            queryParameters.forEach { (key, value) -> parameter(key, value) }
            extraHeaders.forEach { (name, value) -> header(name, value) }

            when {
                formParameters.isNotEmpty() -> {
                    setBody(
                        FormDataContent(
                            Parameters.build {
                                formParameters.forEach { (key, value) -> append(key, value) }
                            },
                        ),
                    )
                }

                jsonBody != null -> {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(json.encodeToString(JsonObject.serializer(), jsonBody))
                }
            }
        }

        val operation: suspend () -> RawUsptoResponse = {
            val start = TimeSource.Monotonic.markNow()
            try {
                val response =
                    httpClient.request {
                        url(url)
                        requestBlock(this)
                    }
                val duration = start.elapsedNow()
                val bodyBytes = response.body<ByteArray>()
                val raw =
                        RawUsptoResponse(
                            endpoint = endpoint,
                            url = response.call.request.url.toString(),
                            status = response.status.value,
                        bodyBytes = bodyBytes,
                        contentType = response.headers[HttpHeaders.ContentType],
                        contentDisposition = response.headers[HttpHeaders.ContentDisposition],
                        duration = duration,
                    )

                if (!response.status.isSuccess()) {
                    val error =
                        if (response.status.value == 429) {
                            UsptoApiError.RateLimit(
                                url = raw.url,
                                retryAfter = response.headers[HttpHeaders.RetryAfter],
                                bodySample = raw.bodySample,
                            )
                        } else {
                            UsptoApiError.Http(
                                url = raw.url,
                                status = response.status.value,
                                bodySample = raw.bodySample,
                            )
                        }
                    emitTrace(raw = raw, error = error)
                    throw error
                }

                emitTrace(raw = raw, error = null)
                raw
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: UsptoApiError) {
                throw cause
            } catch (cause: Throwable) {
                val error = UsptoApiError.Network(url, cause)
                config.onRequestTrace?.invoke(
                    UsptoApi.RequestTrace(
                        endpoint = endpoint,
                        url = url,
                        status = null,
                        duration = start.elapsedNow(),
                        responseBody = null,
                        error = error,
                    ),
                )
                throw error
            }
        }

        return config.retryPolicy?.let { policy ->
            runWithRetry(policy, operation)
        } ?: operation()
    }

    private fun emitTrace(raw: RawUsptoResponse, error: UsptoApiError?) {
        config.onRequestTrace?.invoke(
            UsptoApi.RequestTrace(
                endpoint = raw.endpoint,
                url = raw.url,
                status = raw.status,
                duration = raw.duration,
                responseBody = raw.bodyText.takeIf { raw.contentType?.contains("json", ignoreCase = true) == true || raw.contentType?.startsWith("text/") == true },
                error = error,
            ),
        )
    }

    private fun validateNorInput(
        reelNumber: String,
        frameNumber: String,
        applicationType: String,
    ) {
        if (reelNumber.isBlank()) {
            throw UsptoApiError.InvalidInput("reelNumber must not be blank")
        }
        if (frameNumber.isBlank()) {
            throw UsptoApiError.InvalidInput("frameNumber must not be blank")
        }
        if (applicationType.isBlank()) {
            throw UsptoApiError.InvalidInput("applicationType must not be blank")
        }
    }
}

private data class RawUsptoResponse(
    val endpoint: String,
    val url: String,
    val status: Int,
    val bodyBytes: ByteArray,
    val contentType: String?,
    val contentDisposition: String?,
    val duration: Duration,
) {
    val bodyText: String
        get() = bodyBytes.decodeToString()

    val bodySample: String
        get() = bodyText.take(512)

    fun toDownload(): UsptoDownload =
        UsptoDownload(
            bytes = bodyBytes,
            contentType = contentType,
            fileName = extractFilename(contentDisposition),
        )
}

private fun normalizePath(path: String): String =
    if (path.startsWith("/")) path else "/$path"

private fun buildTsdRCaseStatusPath(
    serialNumber: String,
    resource: String,
): String =
    "/ts/cd/casestatus/sn${normalizeTrademarkSerialNumber(serialNumber)}/${resource.trimStart('/')}"

private fun buildTsdRRawImagePath(serialNumber: String): String =
    "/ts/cd/rawImage/sn${normalizeTrademarkSerialNumber(serialNumber)}"

private fun buildTsdRCaseDocsUrl(
    resource: String,
    request: UsptoTrademarkCaseDocumentsRequest,
    baseUrl: String = DEFAULT_TSDR_BASE_URL,
): String {
    val segments = mutableListOf<String>()
    request.identifiers.forEach { segments += it.toQuerySegment() }
    request.date?.trim()?.takeIf { it.isNotEmpty() }?.let { segments += "date=$it" }
    request.fromDate?.trim()?.takeIf { it.isNotEmpty() }?.let { segments += "fromDate=$it" }
    request.toDate?.trim()?.takeIf { it.isNotEmpty() }?.let { segments += "toDate=$it" }
    request.category?.trim()?.takeIf { it.isNotEmpty() }?.let { segments += "category=$it" }
    request.documentType?.trim()?.takeIf { it.isNotEmpty() }?.let { segments += "type=$it" }
    request.extraParameters.forEach { (key, value) ->
        segments += "${key.trim()}=${value.trim()}"
    }

    val query = segments.joinToString("&")
    return buildString {
        append(baseUrl.removeSuffix("/"))
        append("/ts/cd/casedocs/")
        append(resource.trimStart('/'))
        if (query.isNotEmpty()) {
            append('?')
            append(query)
        }
    }
}

private fun normalizeTrademarkSerialNumber(serialNumber: String): String {
    val normalized = serialNumber.trim()
    if (normalized.isEmpty()) {
        throw UsptoApiError.InvalidInput("serialNumber must not be blank")
    }
    if (normalized.any { it == '&' || it == '?' || it == '/' }) {
        throw UsptoApiError.InvalidInput("serialNumber must not contain URL delimiter characters")
    }
    return normalized
}

private fun extractFilename(contentDisposition: String?): String? {
    val value = contentDisposition ?: return null
    val match =
        Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE)
            .find(value)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.removeSuffix("\"")
    return match?.takeIf { it.isNotBlank() }
}
