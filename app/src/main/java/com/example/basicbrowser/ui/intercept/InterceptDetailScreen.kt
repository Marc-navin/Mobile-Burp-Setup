package com.example.basicbrowser.ui.intercept

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.basicbrowser.R
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.proxy.intercept.HttpResponseData
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.multipart.MultipartParser
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InterceptDetailScreen(
    requestId: String,
    onBackClick: () -> Unit
) {
    BackHandler(onBack = onBackClick)

    val manager = remember { InterceptManager.getInstance() }
    val pausedRequests by manager.pausedRequests.collectAsState()
    val pausedResponses by manager.pausedResponses.collectAsState()

    val interceptedRequest = pausedRequests.find { it.id == requestId }
    val interceptedResponse = pausedResponses.find { it.id == requestId }

    if (interceptedResponse != null) {
        InterceptResponseDetailContent(
            responseItem = interceptedResponse,
            onBackClick = onBackClick,
            onForward = { edited ->
                manager.forwardResponse(requestId, edited)
                onBackClick()
            },
            onDrop = {
                manager.dropResponse(requestId)
                onBackClick()
            }
        )
    } else {
        InterceptRequestDetailContent(
            requestItem = interceptedRequest,
            requestId = requestId,
            onBackClick = onBackClick,
            onForward = { edited, interceptResponse ->
                manager.forward(requestId, edited, interceptResponse = interceptResponse)
                onBackClick()
            },
            onDrop = {
                manager.drop(requestId)
                onBackClick()
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InterceptRequestDetailContent(
    requestItem: com.example.basicbrowser.proxy.intercept.InterceptedRequest?,
    requestId: String,
    onBackClick: () -> Unit,
    onForward: (HttpRequestData, Boolean) -> Unit,
    onDrop: () -> Unit
) {
    val isStillPending = requestItem != null

    val initialData = remember {
        requestItem?.originalRequest ?: HttpRequestData(
            method = "GET",
            url = "",
            headers = emptyList()
        )
    }

    var method by remember { mutableStateOf(initialData.method) }
    var url by remember { mutableStateOf(initialData.url) }
    var httpVersion by remember { mutableStateOf(initialData.httpVersion) }
    var headersText by remember {
        mutableStateOf(initialData.headers.joinToString("\n"))
    }
    var interceptResponse by remember { mutableStateOf(false) }

    val initialRawBody = initialData.body
    val multipartData = remember(initialData, initialRawBody) {
        initialData.multipartData ?: if (initialRawBody != null && MultipartParser.isMultipart(initialData.headers.firstOrNull { it.startsWith("Content-Type:", true) })) {
            MultipartParser.parse(initialData.headers, initialRawBody, initialData.isBodyTruncated)
        } else null
    }

    val isBinaryBody = remember(initialRawBody, multipartData) {
        if (multipartData != null) {
            multipartData.parts.any { it.isBinary || it.isFile }
        } else {
            initialRawBody != null && isBinaryData(initialRawBody)
        }
    }

    var bodyText by remember {
        mutableStateOf(
            if (initialRawBody != null && !isBinaryBody) {
                try {
                    String(initialRawBody, StandardCharsets.UTF_8)
                } catch (_: Exception) {
                    ""
                }
            } else ""
        )
    }

    var selectedTabIndex by remember { mutableIntStateOf(0) }
    val tabs = listOf("HEADERS", "BODY (${initialRawBody?.size ?: 0} B)")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Edit Request",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                color = Color(0xFF2563EB),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = "REQ",
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                            if (requestItem != null) {
                                Surface(
                                    color = if (requestItem.isHttps) Color(0xFF1E3A8A) else Color(0xFF713F12),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = if (requestItem.isHttps) "HTTPS" else "HTTP",
                                        color = if (requestItem.isHttps) Color(0xFFBFDBFE) else Color(0xFFFEF08A),
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Text("<", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    FilledTonalButton(
                        onClick = onDrop,
                        enabled = isStillPending,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("Drop", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = {
                            if (isStillPending) {
                                val parsedHeaders = headersText.split("\n")
                                    .map { it.trimEnd('\r') }
                                    .filter { it.isNotBlank() }

                                val finalBody = if (isBinaryBody) {
                                    initialRawBody
                                } else if (bodyText.isNotEmpty()) {
                                    bodyText.toByteArray(StandardCharsets.UTF_8)
                                } else {
                                    null
                                }

                                val finalMultipart = if (finalBody === initialRawBody) {
                                    multipartData
                                } else if (finalBody != null && MultipartParser.isMultipart(parsedHeaders.firstOrNull { it.startsWith("Content-Type:", true) })) {
                                    MultipartParser.parse(parsedHeaders, finalBody, initialData.isBodyTruncated)
                                } else null

                                val edited = HttpRequestData(
                                    method = method.trim(),
                                    url = url.trim(),
                                    httpVersion = httpVersion.trim(),
                                    headers = parsedHeaders,
                                    body = finalBody,
                                    isBodyTruncated = initialData.isBodyTruncated,
                                    multipartData = finalMultipart
                                )

                                onForward(edited, interceptResponse)
                            }
                        },
                        enabled = isStillPending,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (interceptResponse) Color(0xFF7C3AED) else Color(0xFF16A34A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text(
                            text = if (interceptResponse) "Fwd + Res" else "Forward",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // Expired/Released warning banner
            if (!isStillPending) {
                Surface(
                    color = Color(0xFFFEF3C7),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "⚠️ This request has already been forwarded, dropped, or timed out.",
                        color = Color(0xFFB45309),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Do Intercept Response toggle bar
            Surface(
                color = if (interceptResponse) Color(0xFF7C3AED).copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, if (interceptResponse) Color(0xFF7C3AED) else Color.Transparent),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clickable(enabled = isStillPending) { interceptResponse = !interceptResponse }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = interceptResponse,
                        onCheckedChange = { if (isStillPending) interceptResponse = it },
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Intercept response to this request",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (interceptResponse) Color(0xFFC4B5FD) else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Pause upstream response in Intercept queue for inspection/editing",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Tab row
            TabRow(selectedTabIndex = selectedTabIndex) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = {
                            Text(
                                text = title,
                                fontSize = 12.sp,
                                fontWeight = if (selectedTabIndex == index) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    )
                }
            }

            // Tab Content
            when (selectedTabIndex) {
                0 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "REQUEST LINE",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = method,
                                onValueChange = { method = it },
                                label = { Text("Method") },
                                singleLine = true,
                                modifier = Modifier.weight(0.45f)
                            )
                            OutlinedTextField(
                                value = httpVersion,
                                onValueChange = { httpVersion = it },
                                label = { Text("Version") },
                                singleLine = true,
                                modifier = Modifier.weight(0.55f)
                            )
                        }

                        OutlinedTextField(
                            value = url,
                            onValueChange = { url = it },
                            label = { Text("Target URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Divider(modifier = Modifier.padding(vertical = 4.dp))

                        Text(
                            text = "REQUEST HEADERS",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        OutlinedTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("Headers (one per line, Name: Value)") },
                            textStyle = LocalTextStyle.current.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 200.dp)
                        )
                    }
                }
                1 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (isBinaryBody) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_nav_traffic),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = if (multipartData != null) "Multipart Upload Detected" else "Binary Payload Detected",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = if (multipartData != null) {
                                                "Contains ${multipartData.fileCount} uploaded file(s) and ${multipartData.fieldCount} form field(s) (${initialRawBody?.size ?: 0} bytes). Text editing is disabled to preserve binary file integrity. The original raw bytes will be forwarded intact."
                                            } else {
                                                "Size: ${initialRawBody?.size ?: 0} bytes. Text editing is disabled for binary data to prevent payload corruption. The original raw bytes will be preserved and forwarded intact."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            if (multipartData != null) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(
                                            text = "Multipart Parts (${multipartData.parts.size})",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Boundary: ${multipartData.boundary}",
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        multipartData.parts.forEachIndexed { idx, part ->
                                            Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                                Text(
                                                    text = "${idx + 1}. ${part.name ?: "(unnamed)"}${if (part.isFile) " [FILE: ${part.filename} - ${part.size} B - ${part.contentType ?: "unknown"}]" else if (part.textValue != null) " = \"${if (part.textValue.length > 60) part.textValue.take(57) + "..." else part.textValue}\"" else " [${part.size} B]"}",
                                                    fontSize = 11.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = if (part.isFile) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "REQUEST BODY",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "${bodyText.toByteArray(StandardCharsets.UTF_8).size} bytes (${bodyText.length} chars)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (initialData.isBodyTruncated) {
                                Surface(
                                    color = Color(0xFFFEF3C7),
                                    shape = RoundedCornerShape(4.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "⚠️ Incoming body was truncated at 1 MB capture limit.",
                                        color = Color(0xFFB45309),
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                            }

                            OutlinedTextField(
                                value = bodyText,
                                onValueChange = { bodyText = it },
                                label = { Text("Payload content (UTF-8)") },
                                placeholder = { Text("Empty body") },
                                textStyle = LocalTextStyle.current.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InterceptResponseDetailContent(
    responseItem: com.example.basicbrowser.proxy.intercept.InterceptedResponse,
    onBackClick: () -> Unit,
    onForward: (HttpResponseData) -> Unit,
    onDrop: () -> Unit
) {
    val initialData = responseItem.originalResponse

    var httpVersion by remember { mutableStateOf(initialData.httpVersion) }
    var statusCodeText by remember { mutableStateOf("${initialData.statusCode}") }
    var reasonPhrase by remember { mutableStateOf(initialData.reasonPhrase) }
    var headersText by remember {
        mutableStateOf(initialData.headers.joinToString("\n"))
    }

    val initialRawBody = initialData.body

    // Binary / Compressed detection
    val contentEncoding = remember(initialData.contentEncoding, initialData.headers) {
        initialData.contentEncoding ?: initialData.headers
            .firstOrNull { it.startsWith("Content-Encoding:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()
    }
    val isCompressed = remember(contentEncoding) {
        contentEncoding != null && !contentEncoding.equals("identity", ignoreCase = true)
    }
    val isDecodedCompressed = isCompressed && initialData.isBodyDecoded && initialData.decodingError == null
    val hasDecodingError = initialData.decodingError != null

    val contentType = remember(initialData.headers) {
        initialData.headers.firstOrNull { it.startsWith("Content-Type:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.lowercase() ?: ""
    }
    val isImageOrPdf = remember(contentType) {
        contentType.startsWith("image/") || contentType.contains("pdf") || contentType.contains("octet-stream")
    }

    val isBinaryPayload = remember(initialRawBody) {
        initialRawBody != null && isBinaryData(initialRawBody)
    }

    val isUneditableCompressed = isCompressed && !isDecodedCompressed
    val isBinaryOrCompressed = isUneditableCompressed || hasDecodingError || isImageOrPdf || isBinaryPayload
    val binaryReason = remember(hasDecodingError, initialData.decodingError, isUneditableCompressed, contentEncoding, isImageOrPdf, contentType, isBinaryPayload) {
        when {
            hasDecodingError -> "decoding error (${initialData.decodingError})"
            isUneditableCompressed -> "Content-Encoding: $contentEncoding"
            isImageOrPdf -> "Content-Type: $contentType"
            isBinaryPayload -> "binary data with null/control bytes"
            else -> "binary"
        }
    }

    var bodyText by remember {
        mutableStateOf(
            if (initialRawBody != null && !isBinaryOrCompressed) {
                try {
                    String(initialRawBody, StandardCharsets.UTF_8)
                } catch (_: Exception) {
                    ""
                }
            } else ""
        )
    }

    var selectedTabIndex by remember { mutableIntStateOf(0) }
    val tabs = listOf("HEADERS", "BODY (${initialRawBody?.size ?: 0} B)")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Edit Response",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                color = Color(0xFF7C3AED),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = "RES",
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                            Surface(
                                color = if (responseItem.isHttps) Color(0xFF1E3A8A) else Color(0xFF713F12),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = if (responseItem.isHttps) "HTTPS" else "HTTP",
                                    color = if (responseItem.isHttps) Color(0xFFBFDBFE) else Color(0xFFFEF08A),
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Text("<", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    FilledTonalButton(
                        onClick = onDrop,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("Drop", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = {
                            val parsedHeaders = headersText.split("\n")
                                .map { it.trimEnd('\r') }
                                .filter { it.isNotBlank() }

                            val finalBody = if (isBinaryOrCompressed) {
                                initialRawBody
                            } else if (bodyText.isNotEmpty()) {
                                bodyText.toByteArray(StandardCharsets.UTF_8)
                            } else {
                                null
                            }

                            val edited = HttpResponseData(
                                httpVersion = httpVersion.trim(),
                                statusCode = statusCodeText.trim().toIntOrNull() ?: initialData.statusCode,
                                reasonPhrase = reasonPhrase.trim(),
                                headers = parsedHeaders,
                                body = finalBody,
                                isBodyTruncated = initialData.isBodyTruncated,
                                contentEncoding = initialData.contentEncoding,
                                isBodyDecoded = initialData.isBodyDecoded,
                                decodingError = initialData.decodingError
                            )
                            onForward(edited)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF16A34A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("Forward", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // URL reference banner
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${responseItem.requestMethod} ${responseItem.requestUrl}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }

            // Body truncation banner
            if (initialData.isBodyTruncated) {
                Surface(
                    color = Color(0xFFFEF3C7),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "⚠️ Warning: Response body exceeded 1 MB capture limit and was truncated. Forwarding will relay the captured segment.",
                        color = Color(0xFFB45309),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Tab row
            TabRow(selectedTabIndex = selectedTabIndex) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = {
                            Text(
                                text = title,
                                fontSize = 12.sp,
                                fontWeight = if (selectedTabIndex == index) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    )
                }
            }

            // Tab content
            when (selectedTabIndex) {
                0 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "STATUS LINE",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = httpVersion,
                                onValueChange = { httpVersion = it },
                                label = { Text("Version") },
                                singleLine = true,
                                modifier = Modifier.width(100.dp)
                            )
                            OutlinedTextField(
                                value = statusCodeText,
                                onValueChange = { statusCodeText = it },
                                label = { Text("Code") },
                                singleLine = true,
                                modifier = Modifier.width(90.dp)
                            )
                            OutlinedTextField(
                                value = reasonPhrase,
                                onValueChange = { reasonPhrase = it },
                                label = { Text("Reason") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Divider(modifier = Modifier.padding(vertical = 4.dp))

                        Text(
                            text = "RESPONSE HEADERS",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        OutlinedTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("Headers (one per line, Name: Value)") },
                            textStyle = LocalTextStyle.current.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 220.dp)
                        )
                    }
                }
                1 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (isBinaryOrCompressed) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_nav_traffic),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = "Binary or Compressed Payload Detected",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Detected $binaryReason (${initialRawBody?.size ?: 0} bytes). Text editing is disabled to prevent payload corruption. The original raw bytes will be forwarded intact.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (isDecodedCompressed) "RESPONSE BODY ($contentEncoding decoded)" else "RESPONSE BODY",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "${bodyText.toByteArray(StandardCharsets.UTF_8).size} bytes (${bodyText.length} chars)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            OutlinedTextField(
                                value = bodyText,
                                onValueChange = { bodyText = it },
                                label = { Text("Response content (UTF-8)") },
                                placeholder = { Text("Empty response body") },
                                textStyle = LocalTextStyle.current.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Checks whether a byte array appears to be binary data (containing null bytes or
 * a high ratio of non-printable control characters).
 */
private fun isBinaryData(bytes: ByteArray): Boolean {
    val sampleLength = minOf(bytes.size, 512)
    var controlByteCount = 0
    for (i in 0 until sampleLength) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return true
        if (b < 32 && b != 9 && b != 10 && b != 13) {
            controlByteCount++
        }
    }
    return controlByteCount > (sampleLength / 10)
}
