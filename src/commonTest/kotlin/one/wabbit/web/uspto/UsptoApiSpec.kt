package one.wabbit.web.uspto

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class UsptoApiSpec {
    @Test
    fun `dataset helpers call DS API and decode responses`() = runTest {
        val client =
            testClient { request ->
                when (request.url.encodedPath) {
                    "/ds-api/oa_actions/v1/fields" -> {
                        assertEquals(HttpMethod.Get, request.method)
                        respondJson(
                            """
                            {
                              "apiKey": "oa_actions",
                              "apiVersionNumber": "v1",
                              "fieldCount": 2,
                              "fields": ["patentApplicationNumber", "submissionDate"]
                            }
                            """.trimIndent(),
                        )
                    }

                    "/ds-api/oa_actions/v1/records" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        val body = request.bodyText()
                        assertContains(body, "criteria=patentApplicationNumber%3A16123456")
                        assertContains(body, "rows=5")
                        respondJson(
                            """
                            {
                              "response": {
                                "numFound": 1,
                                "docs": [
                                  {
                                    "patentApplicationNumber": "16123456",
                                    "submissionDate": "2024-01-10"
                                  }
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                    }

                    "/ds-api/oa_rejections/v2/records" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        val body = request.bodyText()
                        assertContains(body, "criteria=app_id%3A16123456")
                        respondJson("""{"response":{"numFound":0,"docs":[]}}""")
                    }

                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api = KtorUsptoApi(client, config = UsptoApi.Config(retryPolicy = null))
        val fields = api.getDatasetFields(UsptoDsDataset.OFFICE_ACTIONS)
        val actions = api.searchOfficeActions(criteria = "patentApplicationNumber:16123456", rows = 5)
        val rejections = api.searchOfficeActionRejections(criteria = "app_id:16123456")

        assertEquals("oa_actions", fields.apiKey)
        assertEquals(2, fields.fieldCount)
        assertEquals(1, actions.response.numFound)
        assertEquals("16123456", actions.response.docs.single()["patentApplicationNumber"]?.jsonPrimitive?.content)
        assertEquals(0, rejections.response.numFound)
    }

    @Test
    fun `assignment helpers use expected public endpoints and preserve downloads`() = runTest {
        val client =
            testClient { request ->
                when (request.url.encodedPath) {
                    "/ipas/api/config" ->
                        respondJson(
                            """
                            {
                              "error": {},
                              "successResponse": {
                                "data": {
                                  "clientId": "client-123",
                                  "jwtIssuer": "https://auth.uspto.gov/oauth2/example",
                                  "patentSearchLimit": "50"
                                }
                              }
                            }
                            """.trimIndent(),
                        )

                    "/ipas/search/api/v2/public/search/patent" -> {
                        val body = request.bodyText()
                        when {
                            body.contains("\"property\"") ->
                                respondJson(
                                    """
                                    {
                                      "results": [
                                        {
                                          "reelNumber": "012345",
                                          "frameNumber": "0678"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                )

                            body.contains("\"reelNumber\"") ->
                                respondJson(
                                    """
                                    {
                                      "details": {
                                        "reelNumber": "012345",
                                        "frameNumber": "0678"
                                      }
                                    }
                                    """.trimIndent(),
                                )

                            body.contains("\"searchCriteria\"") ->
                                respondJson(
                                    """
                                    {
                                      "advanced": true,
                                      "count": 1
                                    }
                                    """.trimIndent(),
                                )

                            else -> error("Unexpected patent request body $body")
                        }
                    }

                    "/ipas/search/api/v2/public/patent/exportPublicPatentData" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        respond(
                            content = "<assignment-export/>".encodeToByteArray(),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Xml.toString()),
                                    HttpHeaders.ContentDisposition to listOf("attachment; filename=\"assignments.xml\""),
                                ),
                        )
                    }

                    "/ipas/search/api/v2/provider/create/nor_by_role/patent/012345/0678" ->
                        respond(
                            content = "pdf-create".encodeToByteArray(),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Pdf.toString()),
                                    HttpHeaders.ContentDisposition to listOf("attachment; filename=\"012345_0678_nor.pdf\""),
                                ),
                        )

                    "/ipas/search/api/v2/provider/view/nor_by_role/patent/012345_0678_nor" ->
                        respond(
                            content = "pdf-view".encodeToByteArray(),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Pdf.toString()),
                                    HttpHeaders.ContentDisposition to listOf("attachment; filename=\"012345_0678_nor.pdf\""),
                                ),
                        )

                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api = KtorUsptoApi(client, config = UsptoApi.Config(retryPolicy = null))
        val config = api.getAssignmentConfig()
        val search =
            api.searchPatentAssignments(
                UsptoAssignmentPatentSearchRequest(
                    property = mapOf("patentNumber" to "1234567"),
                    searchBy = "patentNumber",
                ),
            )
        val details =
            api.getPatentAssignmentDetails(
                UsptoAssignmentPatentDetailRequest(
                    reelNumber = "012345",
                    frameNumber = "0678",
                ),
            )
        val advanced =
            api.searchPatentAssignmentsAdvanced(
                UsptoAssignmentAdvancedSearchRequest(
                    searchCriteria =
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("fieldName", "assigneeName")
                                    put("fieldValue", "Acme Corp")
                                },
                            )
                        },
                ),
            )
        val export =
            api.exportPatentAssignments(
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("fieldName", "assigneeName")
                            put("fieldValue", "Acme Corp")
                        },
                    )
                },
            )
        val norCreate = api.createNoticeOfRecordation("012345", "0678")
        val norView = api.getNoticeOfRecordation("012345", "0678")

        assertEquals("client-123", config.clientId)
        assertEquals("012345", search.jsonObject["results"]!!.jsonArrayValue().single().jsonObject["reelNumber"]?.jsonPrimitive?.content)
        assertEquals("0678", details.jsonObject["details"]!!.jsonObject["frameNumber"]?.jsonPrimitive?.content)
        assertEquals("true", advanced.jsonObject["advanced"]?.jsonPrimitive?.contentOrNull)
        assertEquals("assignments.xml", export.fileName)
        assertEquals("<assignment-export/>", export.bytes.decodeToString())
        assertEquals("012345_0678_nor.pdf", norCreate.fileName)
        assertEquals("pdf-create", norCreate.bytes.decodeToString())
        assertEquals("pdf-view", norView.bytes.decodeToString())
    }

    @Test
    fun `trademark assignment and TSDR helpers use expected endpoints`() = runTest {
        val tsdrRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                when {
                    request.url.encodedPath == "/ipas/search/api/v2/public/search/trademark" -> {
                        val body = request.bodyText()
                        when {
                            body.contains("\"property\"") ->
                                respondJson(
                                    """
                                    {
                                      "results": [
                                        {
                                          "reelNumber": "098765",
                                          "frameNumber": "0432"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                )

                            body.contains("\"reelNumber\"") ->
                                respondJson(
                                    """
                                    {
                                      "details": {
                                        "reelNumber": "098765",
                                        "frameNumber": "0432"
                                      }
                                    }
                                    """.trimIndent(),
                                )

                            body.contains("\"searchCriteria\"") ->
                                respondJson("""{"advanced":true,"count":1}""")

                            else -> error("Unexpected trademark request body $body")
                        }
                    }

                    request.url.encodedPath == "/ipas/search/api/v2/public/trademark/exportTradeMarkData" ->
                        respond(
                            content = "<trademark-export/>".encodeToByteArray(),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Xml.toString()),
                                    HttpHeaders.ContentDisposition to listOf("attachment; filename=\"trademark-assignments.xml\""),
                                ),
                        )

                    request.url.host == "tsdr.uspto.gov" -> {
                        tsdrRequests += request
                        when (request.url.encodedPath) {
                            "/ts/cd/casestatus/sn78787878/info.xml" ->
                                respond(
                                    content = "<case-file />",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, "application/xml"),
                                )

                            "/ts/cd/casestatus/sn78787878/info.html" ->
                                respond(
                                    content = "<html>case</html>",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, "text/html"),
                                )

                            "/ts/cd/casestatus/sn78787878/download.pdf" ->
                                respond(
                                    content = "case-pdf".encodeToByteArray(),
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf(ContentType.Application.Pdf.toString()),
                                            HttpHeaders.ContentDisposition to listOf("attachment; filename=\"case.pdf\""),
                                        ),
                                )

                            "/ts/cd/casestatus/sn78787878/content.zip" ->
                                respond(
                                    content = "case-zip".encodeToByteArray(),
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/zip"),
                                            HttpHeaders.ContentDisposition to listOf("attachment; filename=\"content.zip\""),
                                        ),
                                )

                            "/ts/cd/casedocs/bundle.xml" -> {
                                assertTrue(request.url.parameters.names().contains("sn78787878"))
                                assertEquals("last-1m", request.url.parameters["date"])
                                assertEquals("RC", request.url.parameters["category"])
                                assertEquals("RC", request.url.parameters["type"])
                                respond(
                                    content = "<bundle />",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, "application/xml"),
                                )
                            }

                            "/ts/cd/casedocs/bundle.pdf" -> {
                                assertTrue(request.url.parameters.names().contains("sn78787878"))
                                respond(
                                    content = "bundle-pdf".encodeToByteArray(),
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf(ContentType.Application.Pdf.toString()),
                                            HttpHeaders.ContentDisposition to listOf("attachment; filename=\"bundle.pdf\""),
                                        ),
                                )
                            }

                            "/ts/cd/casedocs/bundle.zip" -> {
                                assertTrue(request.url.parameters.names().contains("sn78787878"))
                                respond(
                                    content = "bundle-zip".encodeToByteArray(),
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/zip"),
                                            HttpHeaders.ContentDisposition to listOf("attachment; filename=\"bundle.zip\""),
                                        ),
                                )
                            }

                            "/ts/cd/rawImage/sn78787878" ->
                                respond(
                                    content = "raw-image".encodeToByteArray(),
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("image/png"),
                                            HttpHeaders.ContentDisposition to listOf("attachment; filename=\"mark.png\""),
                                        ),
                                )

                            else -> error("Unexpected TSDR path ${request.url.encodedPath}")
                        }
                    }

                    else -> error("Unexpected request ${request.url}")
                }
            }

        val api =
            KtorUsptoApi(
                client,
                config =
                    UsptoApi.Config(
                        retryPolicy = null,
                        tsdrApiKey = "tsdr-test-key",
                    ),
            )

        val trademarkSearch =
            api.searchTrademarkAssignments(
                UsptoAssignmentTrademarkSearchRequest(
                    property = mapOf("markText" to "ACME"),
                    searchBy = "markText",
                ),
            )
        val trademarkDetails =
            api.getTrademarkAssignmentDetails(
                UsptoAssignmentTrademarkDetailRequest(
                    reelNumber = "098765",
                    frameNumber = "0432",
                ),
            )
        val trademarkAdvanced =
            api.searchTrademarkAssignmentsAdvanced(
                UsptoAssignmentAdvancedSearchRequest(
                    searchCriteria =
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("fieldName", "assigneeName")
                                    put("fieldValue", "Acme LLC")
                                },
                            )
                        },
                ),
            )
        val trademarkExport =
            api.exportTrademarkAssignments(
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("fieldName", "assigneeName")
                            put("fieldValue", "Acme LLC")
                        },
                    )
                },
            )
        val caseXml = api.getTrademarkCaseStatusXml("78787878")
        val caseHtml = api.getTrademarkCaseStatusHtml("78787878")
        val casePdf = api.downloadTrademarkCaseStatusPdf("78787878")
        val caseZip = api.downloadTrademarkCaseContentZip("78787878")
        val docsRequest =
            UsptoTrademarkCaseDocumentsRequest(
                identifiers =
                    listOf(
                        UsptoTrademarkIdentifier(
                            kind = UsptoTrademarkIdentifierKind.SERIAL_NUMBER,
                            value = "78787878",
                        ),
                    ),
                date = "last-1m",
                category = "RC",
                documentType = "RC",
            )
        val docsXml = api.getTrademarkCaseDocumentsMetadataXml(docsRequest)
        val docsPdf = api.downloadTrademarkCaseDocumentsPdf(docsRequest)
        val docsZip = api.downloadTrademarkCaseDocumentsZip(docsRequest)
        val rawImage = api.downloadTrademarkRawImage("78787878")

        assertEquals("098765", trademarkSearch.jsonObject["results"]!!.jsonArrayValue().single().jsonObject["reelNumber"]?.jsonPrimitive?.content)
        assertEquals("0432", trademarkDetails.jsonObject["details"]!!.jsonObject["frameNumber"]?.jsonPrimitive?.content)
        assertEquals("true", trademarkAdvanced.jsonObject["advanced"]?.jsonPrimitive?.contentOrNull)
        assertEquals("trademark-assignments.xml", trademarkExport.fileName)
        assertEquals("<trademark-export/>", trademarkExport.bytes.decodeToString())
        assertEquals("<case-file />", caseXml)
        assertEquals("<html>case</html>", caseHtml)
        assertEquals("case.pdf", casePdf.fileName)
        assertEquals("case-zip", caseZip.bytes.decodeToString())
        assertEquals("<bundle />", docsXml)
        assertEquals("bundle.pdf", docsPdf.fileName)
        assertEquals("bundle-zip", docsZip.bytes.decodeToString())
        assertEquals("mark.png", rawImage.fileName)
        assertTrue(tsdrRequests.isNotEmpty())
        assertTrue(tsdrRequests.all { it.headers["USPTO-API-KEY"] == "tsdr-test-key" })
    }

    @Test
    fun `bulk and ODP helpers use absolute urls and required key header`() = runTest {
        lateinit var ptabRequest: HttpRequestData
        lateinit var fileWrapperRequest: HttpRequestData
        val client =
            testClient { request ->
                when (request.url.toString()) {
                    "https://dh-opendata.s3.amazonaws.com/s3fs-public/2007_2025/oa_allrej_2007_2025.zip" ->
                        respond(
                            content = "zip-bytes".encodeToByteArray(),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf("application/zip"),
                                    HttpHeaders.ContentDisposition to listOf("attachment; filename=\"oa_allrej_2007_2025.zip\""),
                                ),
                        )

                    "https://data.uspto.gov/api/v1/patent/trials/proceedings/search?proceedingNumber=IPR2026-00162" -> {
                        ptabRequest = request
                        respondJson("""{"results":[{"proceedingNumber":"IPR2026-00162"}]}""")
                    }

                    "https://data.uspto.gov/api/v1/patent/file-wrapper/search?applicationNumber=17678000" -> {
                        fileWrapperRequest = request
                        respondJson("""{"results":[{"applicationNumber":"17678000"}]}""")
                    }

                    else -> error("Unexpected request ${request.url}")
                }
            }

        val api =
            KtorUsptoApi(
                client,
                config =
                    UsptoApi.Config(
                        retryPolicy = null,
                        odpApiKey = "odp-test-key",
                    ),
            )

        val bulk = api.downloadOfficeActionRejectionsBulkArchive()
        val ptab = api.searchPtabProceedings(mapOf("proceedingNumber" to "IPR2026-00162"))
        val wrappers = api.searchPatentFileWrappers(mapOf("applicationNumber" to "17678000"))

        assertEquals("oa_allrej_2007_2025.zip", bulk.fileName)
        assertEquals("zip-bytes", bulk.bytes.decodeToString())
        assertEquals("odp-test-key", ptabRequest.headers["x-api-key"])
        assertEquals("odp-test-key", fileWrapperRequest.headers["x-api-key"])
        assertEquals("IPR2026-00162", ptab.jsonObject["results"]!!.jsonArrayValue().single().jsonObject["proceedingNumber"]?.jsonPrimitive?.content)
        assertEquals("17678000", wrappers.jsonObject["results"]!!.jsonArrayValue().single().jsonObject["applicationNumber"]?.jsonPrimitive?.content)
    }

    @Test
    fun `trace captures success and missing key failures`() = runTest {
        val traces = mutableListOf<UsptoApi.RequestTrace>()
        val client =
            testClient { request ->
                respondJson("""{"apiKey":"oa_actions","fields":["a"]}""")
            }

        val api =
            KtorUsptoApi(
                client,
                config =
                    UsptoApi.Config(
                        retryPolicy = null,
                        onRequestTrace = traces::add,
                    ),
            )

        api.getDatasetFields(UsptoDsDataset.OFFICE_ACTIONS)
        val error =
            assertFailsWith<UsptoApiError.InvalidInput> {
                api.searchPtabProceedings()
            }

        assertEquals("ODP API key is required for ODP requests", error.message)
        assertEquals(1, traces.size)
        assertEquals("ds-fields", traces.single().endpoint)
        assertNotNull(traces.single().responseBody)
    }

    private fun testClient(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClient =
        HttpClient(MockEngine(handler)) {
            install(HttpTimeout)
        }

    private fun MockRequestHandleScope.respondJson(body: String, contentType: String = ContentType.Application.Json.toString()) =
        respond(
            content = body,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, contentType),
        )
}

private fun JsonElement.jsonArrayValue(): JsonArray = this as JsonArray

private suspend fun HttpRequestData.bodyBytes(): ByteArray =
    when (val value = body) {
        is OutgoingContent.ByteArrayContent -> value.bytes()
        is OutgoingContent.ReadChannelContent -> readAll(value.readFrom())
        is OutgoingContent.WriteChannelContent -> {
            val channel = ByteChannel()
            value.writeTo(channel)
            channel.close()
            readAll(channel)
        }
        else -> value.toString().encodeToByteArray()
    }

private suspend fun HttpRequestData.bodyText(): String =
    when (val value = body) {
        is OutgoingContent.ByteArrayContent -> value.bytes().decodeToString()
        else -> bodyBytes().decodeToString()
    }

private suspend fun readAll(channel: ByteReadChannel): ByteArray {
    val chunks = mutableListOf<ByteArray>()
    val buffer = ByteArray(4096)
    var total = 0

    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) continue
        chunks += buffer.copyOf(read)
        total += read
    }

    val out = ByteArray(total)
    var offset = 0
    chunks.forEach { chunk ->
        chunk.copyInto(out, destinationOffset = offset)
        offset += chunk.size
    }
    return out
}
