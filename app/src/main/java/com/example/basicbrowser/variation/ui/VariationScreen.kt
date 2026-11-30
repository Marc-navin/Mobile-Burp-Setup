package com.example.basicbrowser.variation.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import com.example.basicbrowser.R
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.repeater.ui.formatHexDump
import com.example.basicbrowser.variation.data.VariationRepository
import com.example.basicbrowser.variation.engine.IntruderRequestGenerator
import com.example.basicbrowser.variation.engine.RawHttpConverter
import com.example.basicbrowser.variation.model.*
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VariationScreen(
    onBackClick: () -> Unit
) {
    BackHandler(onBack = onBackClick)
    val context = LocalContext.current
    val repository = remember { VariationRepository.getInstance() }

    val jobState by repository.jobState.collectAsState()
    val results by repository.results.collectAsState()
    val baseRequest by repository.baseRequest.collectAsState()
    val rawTemplateState by repository.rawTemplate.collectAsState()
    val repoScheme by repository.targetScheme.collectAsState()
    val repoPort by repository.targetPort.collectAsState()
    val persistedAttackType by repository.selectedAttackType.collectAsState()

    var rawHttpValue by remember(rawTemplateState) {
        mutableStateOf(TextFieldValue(rawTemplateState))
    }
    var targetScheme by remember(repoScheme) { mutableStateOf(repoScheme) }
    var targetPortText by remember(repoPort) { mutableStateOf(repoPort.toString()) }

    // Attack Type state (persisted across tab switches and runs)
    var attackType by remember(persistedAttackType) { mutableStateOf(persistedAttackType) }

    // Payloads: Sniper (one shared list)
    var sniperPayloadsText by remember { mutableStateOf("1\n2\n3\n4\n5") }

    // Payloads: Cluster Bomb (per-insertion-point map)
    var clusterBombPayloadsMap by remember {
        mutableStateOf(
            mapOf(
                "pos_0" to "1\n2\n3\n4\n5",
                "pos_1" to "admin\nguest\ntest",
                "pos_2" to "true\nfalse"
            )
        )
    }

    var delayMs by remember { mutableLongStateOf(VariationConfig.DEFAULT_DELAY_MS) }
    var includeBaselineRequest by remember { mutableStateOf(false) }
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    val tabs = listOf("CONFIG", "RESULTS (${results.size})")

    // Switch to Results tab when job starts
    LaunchedEffect(jobState) {
        if (jobState is VariationJobState.Running ||
            jobState is VariationJobState.Paused ||
            jobState is VariationJobState.Stopped ||
            jobState is VariationJobState.Completed
        ) {
            selectedTabIndex = 1
        }
    }

    // Parse raw HTTP
    val parsedRaw = remember(rawHttpValue.text, targetScheme, targetPortText) {
        RawHttpConverter.parseRawHttp(
            rawText = rawHttpValue.text,
            defaultScheme = targetScheme,
            defaultPort = targetPortText.toIntOrNull()
        )
    }

    // Construct live request representation for insertion-point detection & execution
    val currentRequest = remember(parsedRaw, targetScheme, targetPortText) {
        if (parsedRaw.isValid) {
            try {
                RawHttpConverter.toHttpRequestData(parsedRaw)
            } catch (_: Exception) {
                HttpRequestData(
                    method = parsedRaw.method.ifBlank { "GET" },
                    url = "${targetScheme}://${parsedRaw.target?.host ?: "example.com"}:${targetPortText}${parsedRaw.pathAndQuery}",
                    headers = parsedRaw.headers,
                    body = parsedRaw.body
                )
            }
        } else {
            HttpRequestData(
                method = parsedRaw.method.ifBlank { "GET" },
                url = "${targetScheme}://${parsedRaw.target?.host ?: "example.com"}:${targetPortText}${parsedRaw.pathAndQuery}",
                headers = parsedRaw.headers,
                body = parsedRaw.body
            )
        }
    }

    val detectedInsertionPoints = remember(currentRequest, rawHttpValue.text) {
        IntruderRequestGenerator.extractInsertionPoints(currentRequest, rawHttpValue.text)
    }

    // Parse payload lists
    val parsedSniperPayloads = remember(sniperPayloadsText) {
        sniperPayloadsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    val parsedClusterBombPayloads = remember(detectedInsertionPoints, clusterBombPayloadsMap) {
        detectedInsertionPoints.associate { ip ->
            val text = clusterBombPayloadsMap[ip.id] ?: "${ip.baselineValue}\ntest"
            ip.id to text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
    }

    // Automatic Request Count Calculation
    val calculatedRequestCount = remember(attackType, detectedInsertionPoints, parsedSniperPayloads, parsedClusterBombPayloads) {
        IntruderRequestGenerator.calculateTotalRequests(
            attackType = attackType,
            insertionPoints = detectedInsertionPoints,
            sniperPayloads = parsedSniperPayloads,
            clusterBombPayloads = parsedClusterBombPayloads,
            batteringRamPayloads = parsedSniperPayloads,
            pitchforkPayloads = parsedClusterBombPayloads
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_nav_lab),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Variation Lab",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        StateBadge(jobState)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Text("<", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    if (jobState !is VariationJobState.Idle && jobState !is VariationJobState.Configuring) {
                        TextButton(onClick = { repository.reset(); selectedTabIndex = 0 }) {
                            Text("Reset", fontSize = 13.sp)
                        }
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            TabRow(selectedTabIndex = selectedTabIndex) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = { Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
                    )
                }
            }

            when (selectedTabIndex) {
                0 -> {
                    ConfigTab(
                        attackType = attackType,
                        onAttackTypeChange = {
                            attackType = it
                            repository.setAttackType(it)
                        },
                        rawHttpValue = rawHttpValue,
                        onRawHttpValueChange = { rawHttpValue = it },
                        targetScheme = targetScheme,
                        onTargetSchemeChange = { newScheme ->
                            val oldDefault = if (targetScheme.equals("https", ignoreCase = true)) 443 else 80
                            val newDefault = if (newScheme.equals("https", ignoreCase = true)) 443 else 80
                            val currentPort = targetPortText.toIntOrNull()
                            val nextPort = if (currentPort == null || currentPort == oldDefault) newDefault else currentPort
                            targetScheme = newScheme
                            targetPortText = nextPort.toString()
                            repository.setTargetMetadata(newScheme, nextPort)
                        },
                        targetPortText = targetPortText,
                        onTargetPortTextChange = {
                            targetPortText = it
                            it.toIntOrNull()?.let { p -> repository.setTargetMetadata(targetScheme, p) }
                        },
                        insertionPoints = detectedInsertionPoints,
                        onRemoveInsertionPoint = { targetIndex ->
                            val updatedText = RawHttpConverter.removeMarkerAtIndex(rawHttpValue.text, targetIndex)
                            rawHttpValue = TextFieldValue(text = updatedText, selection = TextRange(updatedText.length))
                        },
                        onClearAllMarkers = {
                            val updatedText = RawHttpConverter.clearMarkers(rawHttpValue.text)
                            rawHttpValue = TextFieldValue(text = updatedText, selection = TextRange(updatedText.length))
                        },
                        onAddMarker = {
                            val sel = rawHttpValue.selection
                            val (newText, newRange) = RawHttpConverter.addMarker(rawHttpValue.text, sel.start, sel.end)
                            rawHttpValue = TextFieldValue(
                                text = newText,
                                selection = TextRange(newRange.first, newRange.last)
                            )
                        },
                        onAutoDetectMarkers = {
                            val auto = RawHttpConverter.autoDetectMarkers(rawHttpValue.text)
                            rawHttpValue = TextFieldValue(text = auto, selection = TextRange(auto.length))
                        },
                        validationErrors = parsedRaw.validationErrors,
                        sniperPayloadsText = sniperPayloadsText,
                        onSniperPayloadsChange = { sniperPayloadsText = it },
                        clusterBombPayloadsMap = clusterBombPayloadsMap,
                        onClusterBombPayloadsChange = { id, text ->
                            clusterBombPayloadsMap = clusterBombPayloadsMap.toMutableMap().apply { put(id, text) }
                        },
                        calculatedRequestCount = calculatedRequestCount,
                        delayMs = delayMs,
                        onDelayChange = { delayMs = it },
                        includeBaselineRequest = includeBaselineRequest,
                        onIncludeBaselineChange = { includeBaselineRequest = it },
                        isBusy = jobState is VariationJobState.Running || jobState is VariationJobState.Paused,
                        onPrepareRun = {
                            if (!parsedRaw.isValid) {
                                Toast.makeText(context, parsedRaw.validationErrors.firstOrNull() ?: "Invalid request syntax", Toast.LENGTH_LONG).show()
                                return@ConfigTab
                            }
                            try {
                                val config = VariationConfig(
                                    baseRequest = currentRequest,
                                    attackType = attackType,
                                    sniperPayloads = parsedSniperPayloads,
                                    clusterBombPayloads = parsedClusterBombPayloads,
                                    batteringRamPayloads = parsedSniperPayloads,
                                    pitchforkPayloads = parsedClusterBombPayloads,
                                    delayMs = delayMs,
                                    rawTemplate = rawHttpValue.text,
                                    includeBaselineRequest = includeBaselineRequest
                                )
                                repository.requestAuthorization(config)
                            } catch (e: Exception) {
                                Toast.makeText(context, e.message ?: "Configuration error", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                }
                1 -> {
                    ResultsTab(
                        jobState = jobState,
                        attackType = attackType,
                        results = results,
                        onPause = { repository.pause() },
                        onResume = { repository.resume() },
                        onStop = { repository.stop() },
                        onEditConfig = { selectedTabIndex = 0 },
                        onUpdateComment = { requestIndex, comment ->
                            repository.updateComment(requestIndex, comment)
                        }
                    )
                }
            }
        }
    }

    // Confirmation Dialog
    val currentState = jobState
    if (currentState is VariationJobState.AwaitingConfirmation) {
        ConfirmationDialog(
            summary = currentState.summary,
            onConfirm = { repository.startConfirmedJob() },
            onDismiss = { repository.cancelConfirmation() }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfigTab(
    attackType: AttackType,
    onAttackTypeChange: (AttackType) -> Unit,
    rawHttpValue: TextFieldValue,
    onRawHttpValueChange: (TextFieldValue) -> Unit,
    targetScheme: String,
    onTargetSchemeChange: (String) -> Unit,
    targetPortText: String,
    onTargetPortTextChange: (String) -> Unit,
    insertionPoints: List<InsertionPoint>,
    onRemoveInsertionPoint: (Int) -> Unit,
    onClearAllMarkers: () -> Unit,
    onAddMarker: () -> Unit,
    onAutoDetectMarkers: () -> Unit,
    validationErrors: List<String>,
    sniperPayloadsText: String,
    onSniperPayloadsChange: (String) -> Unit,
    clusterBombPayloadsMap: Map<String, String>,
    onClusterBombPayloadsChange: (String, String) -> Unit,
    calculatedRequestCount: Int,
    delayMs: Long,
    onDelayChange: (Long) -> Unit,
    includeBaselineRequest: Boolean,
    onIncludeBaselineChange: (Boolean) -> Unit,
    isBusy: Boolean,
    onPrepareRun: () -> Unit
) {
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Attack Type Selection Card (Burp-style dropdown)
        var attackTypeMenuExpanded by remember { mutableStateOf(false) }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Attack Type", fontWeight = FontWeight.Bold, fontSize = 14.sp)

                ExposedDropdownMenuBox(
                    expanded = attackTypeMenuExpanded,
                    onExpandedChange = { if (!isBusy) attackTypeMenuExpanded = it },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (attackTypeMenuExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${attackType.displayName} attack",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isBusy) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (attackTypeMenuExpanded) "▴" else "▾",
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    ExposedDropdownMenu(
                        expanded = attackTypeMenuExpanded,
                        onDismissRequest = { attackTypeMenuExpanded = false },
                        modifier = Modifier.background(Color(0xFF1F242B))
                    ) {
                        AttackType.values().forEachIndexed { index, type ->
                            val isSelected = attackType == type
                            DropdownMenuItem(
                                text = {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = "${type.displayName} attack",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                        Text(
                                            text = type.description,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = if (isSelected) Color(0xFFDCEBFF) else Color(0xFF9CA3AF)
                                        )
                                    }
                                },
                                onClick = {
                                    onAttackTypeChange(type)
                                    attackTypeMenuExpanded = false
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(if (isSelected) Color(0xFF214A74) else Color.Transparent),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            )
                            if (index < AttackType.values().lastIndex) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = Color(0xFF374151)
                                )
                            }
                        }
                    }
                }

                Text(
                    text = attackType.description,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2. Unified Raw HTTP Request Editor Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Raw HTTP Request Editor", fontWeight = FontWeight.Bold, fontSize = 14.sp)

                // Target Scheme & Port Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = targetScheme.equals("https", ignoreCase = true),
                        onClick = { onTargetSchemeChange("https") },
                        label = { Text("HTTPS", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1) },
                        enabled = !isBusy
                    )
                    FilterChip(
                        selected = targetScheme.equals("http", ignoreCase = true),
                        onClick = { onTargetSchemeChange("http") },
                        label = { Text("HTTP", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1) },
                        enabled = !isBusy
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    OutlinedTextField(
                        value = targetPortText,
                        onValueChange = onTargetPortTextChange,
                        label = { Text("Port", fontSize = 10.sp) },
                        modifier = Modifier.width(88.dp),
                        singleLine = true,
                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, fontFamily = FontFamily.Monospace),
                        enabled = !isBusy
                    )
                }

                // Marker Controls Toolbar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onAddMarker,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(32.dp),
                        enabled = !isBusy
                    ) {
                        Text("Add §", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }

                    OutlinedButton(
                        onClick = onClearAllMarkers,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(32.dp),
                        enabled = !isBusy && insertionPoints.isNotEmpty()
                    ) {
                        Text("Clear §", fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = onAutoDetectMarkers,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(32.dp),
                        enabled = !isBusy
                    ) {
                        Text("Auto §", fontSize = 12.sp)
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Surface(
                        color = if (validationErrors.isNotEmpty()) {
                            MaterialTheme.colorScheme.errorContainer
                        } else if (insertionPoints.isNotEmpty()) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = if (validationErrors.isNotEmpty()) {
                                "Syntax Error"
                            } else {
                                "${insertionPoints.size} § marker${if (insertionPoints.size == 1) "" else "s"}"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (validationErrors.isNotEmpty()) {
                                MaterialTheme.colorScheme.error
                            } else if (insertionPoints.isNotEmpty()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                // Validation Errors Banner
                if (validationErrors.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            validationErrors.forEach { err ->
                                Text(
                                    text = "• $err",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Unified Monospace Raw HTTP Request Editor
                OutlinedTextField(
                    value = rawHttpValue,
                    onValueChange = onRawHttpValueChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp),
                    textStyle = LocalTextStyle.current.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    ),
                    placeholder = {
                        Text(
                            "POST /api/login HTTP/1.1\nHost: example.com\nContent-Type: application/json\n\n{\"username\":\"§admin§\"}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp
                        )
                    },
                    enabled = !isBusy
                )
            }
        }

        // 3. Detected Insertion Points Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("Payload Insertion Points", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Spacer(modifier = Modifier.weight(1f))
                    Surface(
                        color = if (insertionPoints.isNotEmpty()) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = "${insertionPoints.size} detected",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                if (insertionPoints.isEmpty()) {
                    Text(
                        text = "No insertion points marked. Add §value§ around any text in URL, headers, or body to mark an attack position.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        insertionPoints.forEach { ip ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        MaterialTheme.colorScheme.surface,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            "#${ip.index + 1}",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "${ip.location.name}: \"${ip.baselineValue}\"",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1
                                    )
                                }

                                IconButton(
                                    onClick = { onRemoveInsertionPoint(ip.index) },
                                    modifier = Modifier.size(24.dp),
                                    enabled = !isBusy
                                ) {
                                    Text("✕", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Attack-Aware Payload Configuration Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (attackType.isSinglePayloadSet) {
                    val count = sniperPayloadsText.lines().filter { it.trim().isNotEmpty() }.size
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (attackType == AttackType.BATTERING_RAM) "Battering Ram Payloads (Shared)" else "Sniper Payloads (Shared)",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text("$count values", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    }

                    Text(
                        text = if (attackType == AttackType.BATTERING_RAM) {
                            "The same payload is inserted simultaneously into all ${insertionPoints.size} positions ($count payloads = $count requests)."
                        } else {
                            "Tested individually on each of the ${insertionPoints.size} positions (${insertionPoints.size} × $count = ${insertionPoints.size * count} requests)."
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = sniperPayloadsText,
                        onValueChange = onSniperPayloadsChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        placeholder = { Text("1\n2\n3\nadmin\nguest") },
                        enabled = !isBusy
                    )

                    // Quick presets
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(
                            onClick = { onSniperPayloadsChange((1..10).joinToString("\n")) },
                            label = { Text("1..10", fontSize = 11.sp) },
                            enabled = !isBusy
                        )
                        AssistChip(
                            onClick = { onSniperPayloadsChange(listOf("admin", "test", "guest", "user", "root").joinToString("\n")) },
                            label = { Text("Users", fontSize = 11.sp) },
                            enabled = !isBusy
                        )
                        AssistChip(
                            onClick = { onSniperPayloadsChange(listOf("' OR '1'='1", "admin' --", "1 UNION SELECT 1").joinToString("\n")) },
                            label = { Text("SQLi", fontSize = 11.sp) },
                            enabled = !isBusy
                        )
                    }
                } else {
                    val isPitchfork = attackType == AttackType.PITCHFORK
                    Text(
                        text = if (isPitchfork) "Pitchfork Payloads (Lockstep Per Position)" else "Cluster Bomb Payloads (Cartesian Product)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = if (isPitchfork) {
                            "Each position has its own payload set. Sets advance in lockstep and stop at the shortest set."
                        } else {
                            "Each position has its own payload set. Every combination (Cartesian product) across all positions will be tested."
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (insertionPoints.isEmpty()) {
                        Text(
                            "No insertion points marked. Add §markers§ in the raw request first.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        var selectedPosIndex by remember { mutableIntStateOf(0) }
                        if (selectedPosIndex >= insertionPoints.size) {
                            selectedPosIndex = 0
                        }

                        // Sub-tabs for each insertion point
                        ScrollableTabRow(
                            selectedTabIndex = selectedPosIndex,
                            edgePadding = 0.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            insertionPoints.forEachIndexed { idx, ip ->
                                val count = (clusterBombPayloadsMap[ip.id] ?: "${ip.baselineValue}\ntest")
                                    .lines().filter { it.trim().isNotEmpty() }.size
                                Tab(
                                    selected = selectedPosIndex == idx,
                                    onClick = { selectedPosIndex = idx },
                                    text = {
                                        Text(
                                            "#${idx + 1} (${ip.baselineValue.take(8)}: $count)",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                )
                            }
                        }

                        val activeIp = insertionPoints[selectedPosIndex]
                        val currentText = clusterBombPayloadsMap[activeIp.id] ?: "${activeIp.baselineValue}\ntest"

                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Payloads for Position #${activeIp.index + 1} (${activeIp.description}):",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.weight(1f))
                                val pCount = currentText.lines().filter { it.trim().isNotEmpty() }.size
                                Text("$pCount items", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                            }

                            OutlinedTextField(
                                value = currentText,
                                onValueChange = { onClusterBombPayloadsChange(activeIp.id, it) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(110.dp),
                                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                                enabled = !isBusy
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                AssistChip(
                                    onClick = { onClusterBombPayloadsChange(activeIp.id, (1..5).joinToString("\n")) },
                                    label = { Text("1..5", fontSize = 10.sp) },
                                    enabled = !isBusy
                                )
                                AssistChip(
                                    onClick = { onClusterBombPayloadsChange(activeIp.id, listOf("admin", "user", "root").joinToString("\n")) },
                                    label = { Text("Users", fontSize = 10.sp) },
                                    enabled = !isBusy
                                )
                                AssistChip(
                                    onClick = { onClusterBombPayloadsChange(activeIp.id, listOf("true", "false").joinToString("\n")) },
                                    label = { Text("Booleans", fontSize = 10.sp) },
                                    enabled = !isBusy
                                )
                            }
                        }
                    }
                }
            }
        }

        // 5. Execution Constraints & Automatic Calculation Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Execution Pacing & Calculations", fontWeight = FontWeight.Bold, fontSize = 14.sp)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Delay: ${delayMs} ms", fontSize = 13.sp)
                    Slider(
                        value = delayMs.toFloat(),
                        onValueChange = { onDelayChange(it.toLong()) },
                        valueRange = 0f..2000f,
                        steps = 19,
                        modifier = Modifier.weight(1f).padding(start = 16.dp),
                        enabled = !isBusy
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Include baseline request (Request 0)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = includeBaselineRequest,
                        onCheckedChange = onIncludeBaselineChange,
                        enabled = !isBusy
                    )
                }

                val totalDisplayCount = if (includeBaselineRequest && calculatedRequestCount > 0) {
                    calculatedRequestCount + 1
                } else {
                    calculatedRequestCount
                }

                // Automatic Request Count Status Badge
                Surface(
                    color = when {
                        calculatedRequestCount == 0 -> MaterialTheme.colorScheme.surfaceVariant
                        calculatedRequestCount > VariationConfig.HARD_CAP_MAX_REQUESTS -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.primaryContainer
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Planned Requests: ",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "$totalDisplayCount / ${VariationConfig.HARD_CAP_MAX_REQUESTS} max",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = when {
                                    calculatedRequestCount > VariationConfig.HARD_CAP_MAX_REQUESTS -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                }
                            )
                        }

                        if (calculatedRequestCount > VariationConfig.HARD_CAP_MAX_REQUESTS) {
                            Text(
                                text = "⚠️ Total requests ($calculatedRequestCount) exceed safety limit of ${VariationConfig.HARD_CAP_MAX_REQUESTS}. Execution is blocked until configuration is reduced.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold
                            )
                        } else if (calculatedRequestCount == 0) {
                            Text(
                                text = "Please configure at least one insertion point and non-empty payload list.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            val baselineNote = if (includeBaselineRequest) " + Request 0 baseline" else ""
                            Text(
                                text = "✓ Ready to run $totalDisplayCount requests (${attackType.displayName} mode$baselineNote, single worker).",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }

        // Action Button: Prepare & Confirm Run
        val isExecutionPermitted = !isBusy && validationErrors.isEmpty() && calculatedRequestCount in 1..VariationConfig.HARD_CAP_MAX_REQUESTS
        val totalButtonCount = if (includeBaselineRequest && calculatedRequestCount > 0) calculatedRequestCount + 1 else calculatedRequestCount
        Button(
            onClick = onPrepareRun,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            enabled = isExecutionPermitted
        ) {
            Text(
                text = if (isExecutionPermitted) {
                    "Prepare & Confirm Run ($totalButtonCount reqs)"
                } else if (validationErrors.isNotEmpty()) {
                    "Cannot Run (Fix Syntax Errors)"
                } else {
                    "Cannot Run (Exceeds 500 or Empty)"
                },
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun ResultsTab(
    jobState: VariationJobState,
    attackType: AttackType,
    results: List<VariationResult>,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onEditConfig: () -> Unit,
    onUpdateComment: (Int, String) -> Unit
) {
    var selectedResultIndex by remember { mutableStateOf<Int?>(null) }
    var columnVisibility by remember { mutableStateOf(VariationTableVisibilityState()) }
    var showColumnMenu by remember { mutableStateOf(false) }
    var sortState by remember { mutableStateOf(TableSortState()) }
    var viewFilter by remember { mutableStateOf(VariationTableFilter()) }
    var showFilterDialog by remember { mutableStateOf(false) }

    val payloadColCount = remember(results) { calculatePayloadColumnCount(results) }
    val allColumnKeys = remember(payloadColCount) { buildAllTableColumnKeys(payloadColCount) }
    val visibleColumnKeys = remember(allColumnKeys, columnVisibility) {
        allColumnKeys.filter { columnVisibility.isVisible(it) }
    }
    val filteredResults = remember(results, viewFilter) {
        filterVariationResults(results, viewFilter)
    }
    val sortedResults = remember(filteredResults, sortState) {
        sortVariationResults(filteredResults, sortState)
    }
    val horizontalScrollState = rememberScrollState()
    val selectedResult = selectedResultIndex?.let { idx -> results.find { it.index == idx } }

    Column(modifier = Modifier.fillMaxSize()) {
        // Control Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = attackType.displayName,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            when (jobState) {
                                is VariationJobState.Running -> {
                                    Text(
                                        "Running: ${jobState.completed}/${jobState.total} (${jobState.errors} errors)",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                is VariationJobState.Paused -> {
                                    Text(
                                        "Paused: ${jobState.completed}/${jobState.total} (${jobState.errors} errors)",
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.tertiary,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                is VariationJobState.Stopped -> {
                                    Text(
                                        "Stopped at ${jobState.completed}/${jobState.total} (${jobState.errors} errors)",
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.error,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                is VariationJobState.Completed -> {
                                    Text(
                                        "Completed ${jobState.total} requests (${jobState.errors} errors)",
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF2E7D32),
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                else -> {
                                    Text("Ready", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box {
                            OutlinedButton(
                                onClick = { showColumnMenu = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Columns (${visibleColumnKeys.size})", fontSize = 11.sp)
                            }
                            DropdownMenu(
                                expanded = showColumnMenu,
                                onDismissRequest = { showColumnMenu = false }
                            ) {
                                allColumnKeys.forEach { key ->
                                    val checked = columnVisibility.isVisible(key)
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Checkbox(
                                                    checked = checked,
                                                    onCheckedChange = null
                                                )
                                                Text(tableColumnLabel(key), fontSize = 13.sp)
                                            }
                                        },
                                        onClick = { columnVisibility = columnVisibility.toggle(key) }
                                    )
                                }
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "Reset defaults",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    },
                                    onClick = {
                                        columnVisibility = VariationTableVisibilityState()
                                        showColumnMenu = false
                                    }
                                )
                            }
                        }

                        if (jobState is VariationJobState.Running) {
                            FilledTonalButton(
                                onClick = onPause,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Pause", fontSize = 12.sp)
                            }
                            Button(
                                onClick = onStop,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Stop", fontSize = 12.sp)
                            }
                        } else if (jobState is VariationJobState.Paused) {
                            Button(
                                onClick = onResume,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Resume", fontSize = 12.sp)
                            }
                            Button(
                                onClick = onStop,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Stop", fontSize = 12.sp)
                            }
                        } else {
                            OutlinedButton(
                                onClick = onEditConfig,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Edit Config", fontSize = 12.sp)
                            }
                        }
                    }
                }

                if (jobState is VariationJobState.Running || jobState is VariationJobState.Paused) {
                    val completed = if (jobState is VariationJobState.Running) jobState.completed else (jobState as VariationJobState.Paused).completed
                    val total = if (jobState is VariationJobState.Running) jobState.total else (jobState as VariationJobState.Paused).total
                    val progress = if (total > 0) completed.toFloat() / total.toFloat() else 0f
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // Burp-style View Filter Bar
        Surface(
            color = if (viewFilter.isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
            } else {
                MaterialTheme.colorScheme.surface
            },
            border = if (viewFilter.isActive) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
            } else {
                BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
            },
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showFilterDialog = true }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_filter_sliders),
                        contentDescription = "View filter",
                        tint = if (viewFilter.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = formatViewFilterSummary(viewFilter, filteredResults.size, results.size),
                        fontSize = 12.sp,
                        fontWeight = if (viewFilter.isActive) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (viewFilter.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (viewFilter.isActive) {
                    TextButton(
                        onClick = { viewFilter = VariationTableFilter() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Text("Clear", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Sticky Horizontally Scrollable Table Header
        if (visibleColumnKeys.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(horizontalScrollState)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    visibleColumnKeys.forEach { key ->
                        val isActiveSort = sortState.column == key
                        val arrow = if (isActiveSort) {
                            if (sortState.direction == SortDirection.ASCENDING) " ▲" else " ▼"
                        } else ""
                        Box(
                            modifier = Modifier
                                .width(tableColumnWidth(key))
                                .clickable { sortState = toggleTableSort(sortState, key) }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "${tableColumnLabel(key)}$arrow",
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = if (isActiveSort) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Results Lazy List
        if (visibleColumnKeys.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "All columns are hidden. Open Columns to show fields.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }
        } else if (results.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No results yet. Run an attack from the Config tab.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (filteredResults.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(16.dp)
                ) {
                    Text(
                        "No results match the current View filter.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp
                    )
                    OutlinedButton(onClick = { viewFilter = VariationTableFilter() }) {
                        Text("Clear View Filter", fontSize = 12.sp)
                    }
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(sortedResults, key = { it.index }) { item ->
                    ResultRow(
                        item = item,
                        visibleColumns = visibleColumnKeys,
                        horizontalScrollState = horizontalScrollState,
                        onClick = { selectedResultIndex = item.index }
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }

    if (showFilterDialog) {
        ViewFilterDialog(
            initialFilter = viewFilter,
            onApply = { updatedFilter ->
                viewFilter = updatedFilter
                showFilterDialog = false
            },
            onDismiss = { showFilterDialog = false }
        )
    }

    selectedResult?.let { res ->
        ResultDetailDialog(
            result = res,
            onUpdateComment = onUpdateComment,
            onDismiss = { selectedResultIndex = null }
        )
    }
}

private fun tableColumnWidth(key: TableColumnKey): Dp = when (key) {
    is TableColumnKey.Payload -> 120.dp
    is TableColumnKey.Fixed -> when (key.column) {
        VariationTableColumn.REQUEST -> 64.dp
        VariationTableColumn.STATUS_CODE -> 82.dp
        VariationTableColumn.TIME_OF_DAY -> 84.dp
        VariationTableColumn.RESPONSE_RECEIVED -> 112.dp
        VariationTableColumn.RESPONSE_COMPLETED -> 120.dp
        VariationTableColumn.ERROR -> 56.dp
        VariationTableColumn.TIMEOUT -> 64.dp
        VariationTableColumn.LENGTH -> 86.dp
        VariationTableColumn.COOKIES -> 150.dp
        VariationTableColumn.LOCATION -> 160.dp
        VariationTableColumn.COMMENT -> 140.dp
    }
}

@Composable
private fun ResultRow(
    item: VariationResult,
    visibleColumns: List<TableColumnKey>,
    horizontalScrollState: androidx.compose.foundation.ScrollState,
    onClick: () -> Unit
) {
    val rowBg = if (item.isBaseline) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f)
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .background(rowBg)
            .horizontalScroll(horizontalScrollState)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        visibleColumns.forEach { key ->
            val cellWidth = tableColumnWidth(key)
            Box(
                modifier = Modifier
                    .width(cellWidth)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                when (key) {
                    is TableColumnKey.Payload -> {
                        val valText = item.payloadValues.getOrElse(key.positionIndex) {
                            if (key.positionIndex == 0) item.displayPayload else ""
                        }
                        Text(
                            text = valText,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    is TableColumnKey.Fixed -> when (key.column) {
                        VariationTableColumn.REQUEST -> {
                            Text(
                                text = if (item.isBaseline) "0 (base)" else "${item.index}",
                                fontSize = 11.sp,
                                fontWeight = if (item.isBaseline) FontWeight.Bold else FontWeight.Normal,
                                color = if (item.isBaseline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.STATUS_CODE -> {
                            if (item.statusCode != null) {
                                val color = when (item.statusCode / 100) {
                                    2 -> Color(0xFF2E7D32)
                                    3 -> Color(0xFF1565C0)
                                    4 -> Color(0xFFE65100)
                                    else -> Color(0xFFC62828)
                                }
                                Surface(
                                    color = color.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = "${item.statusCode}",
                                        color = color,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                            } else if (item.isTimeout) {
                                Text("TO", color = Color(0xFFE65100), fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            } else {
                                Text("ERR", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                        }
                        VariationTableColumn.TIME_OF_DAY -> {
                            Text(
                                text = formatTimeOfDay(item.timestampMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.RESPONSE_RECEIVED -> {
                            Text(
                                text = "${item.responseReceivedMs} ms",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.RESPONSE_COMPLETED -> {
                            Text(
                                text = "${item.elapsedTimeMs} ms",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.ERROR -> {
                            if (item.hasError) {
                                Surface(
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = "ERR",
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                        VariationTableColumn.TIMEOUT -> {
                            if (item.isTimeout) {
                                Surface(
                                    color = Color(0xFFE65100).copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = "TO",
                                        color = Color(0xFFE65100),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                        VariationTableColumn.LENGTH -> {
                            val lenText = if (item.isTruncated) "${item.responseSizeBytes}*" else "${item.responseSizeBytes}"
                            Text(
                                text = lenText,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.COOKIES -> {
                            Text(
                                text = item.cookies.joinToString("; "),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.LOCATION -> {
                            Text(
                                text = item.location.orEmpty(),
                                fontSize = 11.sp,
                                color = Color(0xFF1565C0),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        VariationTableColumn.COMMENT -> {
                            Text(
                                text = item.comment,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultDetailDialog(
    result: VariationResult,
    onUpdateComment: (Int, String) -> Unit,
    onDismiss: () -> Unit
) {
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    var inspectorTabIndex by remember(result.index) { mutableIntStateOf(0) }
    var copiedRequest by remember(result.index) { mutableStateOf(false) }
    var copiedResponse by remember(result.index) { mutableStateOf(false) }
    var findQuery by remember(result.index) { mutableStateOf("") }
    var showHexPreview by remember(result.index) { mutableStateOf(false) }
    var commentDraft by remember(result.index, result.comment) { mutableStateOf(result.comment) }

    val responseHeaderBlock = remember(result.statusLine, result.responseHeaders) {
        buildList {
            if (!result.statusLine.isNullOrBlank()) add(result.statusLine)
            addAll(result.responseHeaders)
        }.joinToString("\n")
    }

    val responseBodyText = remember(result.responseBody, result.isResponseBinary) {
        val bytes = result.responseBody
        if (bytes == null || bytes.isEmpty() || result.isResponseBinary) {
            ""
        } else {
            String(bytes, StandardCharsets.UTF_8)
        }
    }

    val fullCopyableResponse = remember(result.statusLine, result.responseHeaders, result.responseBody, result.isResponseBinary) {
        val headerSection = buildList {
            if (!result.statusLine.isNullOrBlank()) add(result.statusLine)
            addAll(result.responseHeaders)
        }.joinToString("\r\n")
        val bodyPart = when {
            result.responseBody == null || result.responseBody.isEmpty() -> ""
            result.isResponseBinary -> formatHexDump(result.responseBody, 4096)
            else -> String(result.responseBody, StandardCharsets.UTF_8)
        }
        when {
            headerSection.isNotEmpty() && bodyPart.isNotEmpty() -> "$headerSection\r\n\r\n$bodyPart"
            headerSection.isNotEmpty() -> headerSection
            else -> bodyPart
        }
    }

    val displayResponseText = remember(responseHeaderBlock, responseBodyText, result.responseBody, result.responseSizeBytes, result.isResponseBinary) {
        when {
            result.isResponseBinary -> responseHeaderBlock
            result.responseBody == null && result.responseSizeBytes > 0 -> {
                val evictedNote = "(Response body evicted from memory budget or unavailable)"
                if (responseHeaderBlock.isNotEmpty()) "$responseHeaderBlock\n\n$evictedNote" else evictedNote
            }
            responseHeaderBlock.isNotEmpty() && responseBodyText.isNotEmpty() -> "$responseHeaderBlock\n\n$responseBodyText"
            responseHeaderBlock.isNotEmpty() -> responseHeaderBlock
            responseBodyText.isNotEmpty() -> responseBodyText
            else -> ""
        }
    }

    val searchHighlight = remember(displayResponseText, findQuery) {
        buildHighlightedText(displayResponseText, findQuery)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        val reqLabel = if (result.isBaseline) "Request #0 (base)" else "Request #${result.index}"
                        Text(reqLabel, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                text = result.attackType.displayName,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("Close", fontWeight = FontWeight.SemiBold)
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

                // 3-Tab Strip (Response default, Request, Info)
                val inspectorTabs = listOf("Response", "Request", "Info")
                TabRow(selectedTabIndex = inspectorTabIndex) {
                    inspectorTabs.forEachIndexed { index, title ->
                        Tab(
                            selected = inspectorTabIndex == index,
                            onClick = { inspectorTabIndex = index },
                            text = { Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                        )
                    }
                }

                when (inspectorTabIndex) {
                    0 -> {
                        // RESPONSE TAB
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Top status + telemetry + copy bar
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState()),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (result.statusCode != null) {
                                        val statusColor = when (result.statusCode / 100) {
                                            2 -> Color(0xFF2E7D32)
                                            3 -> Color(0xFF1565C0)
                                            4 -> Color(0xFFE65100)
                                            else -> Color(0xFFC62828)
                                        }
                                        Surface(
                                            color = statusColor.copy(alpha = 0.15f),
                                            shape = RoundedCornerShape(4.dp)
                                        ) {
                                            Text(
                                                text = "${result.statusCode}",
                                                color = statusColor,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 12.sp,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    } else if (result.isTimeout) {
                                        Text("TO", color = Color(0xFFE65100), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                    } else {
                                        Text("ERR", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                    }

                                    Text(
                                        text = "${result.responseSizeBytes} B",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "TTFB ${result.responseReceivedMs}ms / ${result.elapsedTimeMs}ms",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )

                                    if (!result.responseContentEncoding.isNullOrBlank()) {
                                        Surface(
                                            color = if (result.isResponseBodyDecoded) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.errorContainer
                                            },
                                            shape = RoundedCornerShape(4.dp)
                                        ) {
                                            Text(
                                                text = if (result.isResponseBodyDecoded) {
                                                    "${result.responseContentEncoding} • decoded"
                                                } else {
                                                    "${result.responseContentEncoding} • raw"
                                                },
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (result.isResponseBodyDecoded) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onErrorContainer
                                                },
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }

                                OutlinedButton(
                                    onClick = {
                                        clipboardManager.setText(AnnotatedString(fullCopyableResponse))
                                        copiedResponse = true
                                    },
                                    enabled = fullCopyableResponse.isNotEmpty(),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(if (copiedResponse) "Copied!" else "Copy Response", fontSize = 11.sp)
                                }
                            }

                            // Find in response
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = findQuery,
                                    onValueChange = { findQuery = it },
                                    placeholder = { Text("Find in response...", fontSize = 12.sp) },
                                    singleLine = true,
                                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp),
                                    modifier = Modifier.weight(1f)
                                )
                                if (findQuery.isNotBlank()) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            text = "${searchHighlight.matchCount} matches",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }

                            if (result.responseDecodingError != null) {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "⚠️ Content-Encoding decode failed (${result.responseDecodingError}); showing raw wire bytes.",
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                            }

                            if (result.isResponseBodyTruncated) {
                                Surface(
                                    color = Color(0xFFFEF3C7),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "Preview capped at 64 KB (or evicted from memory budget) — full length: ${result.responseSizeBytes} bytes",
                                        color = Color(0xFFB45309),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                            }

                            if (result.errorMessage != null && displayResponseText.isEmpty() && !result.isResponseBinary) {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = result.errorMessage,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }

                            if (result.isResponseBinary && result.responseBody != null) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (responseHeaderBlock.isNotEmpty()) {
                                        Surface(
                                            color = Color(0xFF1E1E1E),
                                            shape = RoundedCornerShape(8.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            SelectionContainer {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .horizontalScroll(rememberScrollState())
                                                        .padding(10.dp)
                                                ) {
                                                    Text(
                                                        text = searchHighlight.annotated,
                                                        color = Color(0xFFD4D4D4),
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp,
                                                        lineHeight = 15.sp
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = result.responseBinarySummary,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(
                                                onClick = { showHexPreview = !showHexPreview },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text(if (showHexPreview) "Hide Hex" else "Show Hex", fontSize = 11.sp)
                                            }
                                        }
                                    }

                                    if (showHexPreview) {
                                        val hexLimit = 4096
                                        val hexText = remember(result.responseBody) {
                                            formatHexDump(result.responseBody, hexLimit)
                                        }
                                        if (result.responseBody.size > hexLimit) {
                                            Text(
                                                text = "Showing first $hexLimit of ${result.responseBody.size} captured bytes",
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Surface(
                                            color = Color(0xFF1E1E1E),
                                            shape = RoundedCornerShape(8.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            SelectionContainer {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .horizontalScroll(rememberScrollState())
                                                        .padding(10.dp)
                                                ) {
                                                    Text(
                                                        text = hexText,
                                                        color = Color(0xFFD4D4D4),
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp,
                                                        lineHeight = 15.sp
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                Surface(
                                    color = Color(0xFF1E1E1E),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                ) {
                                    if (displayResponseText.isEmpty()) {
                                        Box(
                                            modifier = Modifier.fillMaxSize().padding(12.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "(No response body or headers)",
                                                color = Color(0xFF9CA3AF),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp
                                            )
                                        }
                                    } else {
                                        SelectionContainer {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .verticalScroll(rememberScrollState())
                                                    .horizontalScroll(rememberScrollState())
                                                    .padding(10.dp)
                                            ) {
                                                Text(
                                                    text = searchHighlight.annotated,
                                                    color = Color(0xFFD4D4D4),
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    lineHeight = 15.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        // REQUEST TAB
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Generated Raw Request", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                val rawText = result.rawRequestText
                                if (rawText != null) {
                                    OutlinedButton(
                                        onClick = {
                                            clipboardManager.setText(AnnotatedString(rawText))
                                            copiedRequest = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text(if (copiedRequest) "Copied!" else "Copy Request", fontSize = 11.sp)
                                    }
                                }
                            }

                            val wireReq = result.rawRequestText
                            Surface(
                                color = Color(0xFF1E1E1E),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                if (wireReq != null) {
                                    SelectionContainer {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .verticalScroll(rememberScrollState())
                                                .horizontalScroll(rememberScrollState())
                                                .padding(10.dp)
                                        ) {
                                            Text(
                                                text = wireReq,
                                                color = Color(0xFFD4D4D4),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                lineHeight = 15.sp
                                            )
                                        }
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier.fillMaxSize().padding(12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            "Raw request text not available.",
                                            fontSize = 12.sp,
                                            color = Color(0xFF9CA3AF)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        // INFO TAB
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text("STATUS", fontSize = 10.sp, color = MaterialTheme.colorScheme.outline, fontWeight = FontWeight.Bold)
                                        if (result.statusCode != null) {
                                            val color = when (result.statusCode / 100) {
                                                2 -> Color(0xFF2E7D32)
                                                3 -> Color(0xFF1565C0)
                                                4 -> Color(0xFFE65100)
                                                else -> Color(0xFFC62828)
                                            }
                                            Text("${result.statusCode}", color = color, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        } else if (result.isTimeout) {
                                            Text("TIMEOUT", color = Color(0xFFE65100), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        } else {
                                            Text("ERROR", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        }
                                    }
                                }

                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text("LENGTH", fontSize = 10.sp, color = MaterialTheme.colorScheme.outline, fontWeight = FontWeight.Bold)
                                        val sizeStr = if (result.isTruncated) "${result.responseSizeBytes} B [50M]" else "${result.responseSizeBytes} B"
                                        Text(sizeStr, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text("TIME OF DAY", fontSize = 9.sp, color = MaterialTheme.colorScheme.outline, fontWeight = FontWeight.Bold)
                                        Text(
                                            text = formatTimeOfDay(result.timestampMs).ifBlank { "-" },
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text("RECEIVED", fontSize = 9.sp, color = MaterialTheme.colorScheme.outline, fontWeight = FontWeight.Bold)
                                        Text("${result.responseReceivedMs} ms", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    }
                                }
                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text("COMPLETED", fontSize = 9.sp, color = MaterialTheme.colorScheme.outline, fontWeight = FontWeight.Bold)
                                        Text("${result.elapsedTimeMs} ms", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    }
                                }
                            }

                            if (result.errorMessage != null) {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = result.errorMessage,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                            }

                            if (!result.location.isNullOrBlank()) {
                                Surface(
                                    color = Color(0xFF1565C0).copy(alpha = 0.12f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("REDIRECT LOCATION", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1565C0))
                                        SelectionContainer {
                                            Text(
                                                text = result.location,
                                                fontSize = 12.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = Color(0xFF1565C0)
                                            )
                                        }
                                    }
                                }
                            }

                            if (result.cookies.isNotEmpty()) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("SET-COOKIE (${result.cookies.size})", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                        SelectionContainer {
                                            Text(
                                                text = result.cookies.joinToString("\n"),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }
                            }

                            // Editable Comment
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Comment", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = commentDraft,
                                        onValueChange = { commentDraft = it },
                                        placeholder = { Text("Add note for this result...", fontSize = 12.sp) },
                                        singleLine = true,
                                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        onClick = {
                                            onUpdateComment(result.index, commentDraft.trim())
                                            Toast.makeText(context, "Comment saved", Toast.LENGTH_SHORT).show()
                                        },
                                        enabled = commentDraft != result.comment,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text("Save", fontSize = 12.sp)
                                    }
                                }
                            }

                            // Position to Payload Breakdown
                            Text("Position-to-Payload Mapping", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            if (result.attackType == AttackType.BATTERING_RAM) {
                                Text(
                                    "Battering Ram applies the exact same payload simultaneously to all marked positions.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }

                            if (result.positionPayloads.isNotEmpty()) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        result.positionPayloads.forEach { (pos, payloadVal) ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = pos,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Surface(
                                                    color = MaterialTheme.colorScheme.primaryContainer,
                                                    shape = RoundedCornerShape(4.dp)
                                                ) {
                                                    Text(
                                                        text = payloadVal,
                                                        fontSize = 11.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("Payload:", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        Text(result.payload, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class HighlightedSearchText(
    val annotated: AnnotatedString,
    val matchCount: Int
)

private fun buildHighlightedText(text: String, query: String): HighlightedSearchText {
    val q = query.trim()
    if (q.isEmpty() || text.isEmpty()) {
        return HighlightedSearchText(AnnotatedString(text), 0)
    }
    var count = 0
    val annotated = buildAnnotatedString {
        append(text)
        var startIdx = 0
        while (startIdx < text.length) {
            val foundIdx = text.indexOf(q, startIndex = startIdx, ignoreCase = true)
            if (foundIdx == -1) break
            count++
            if (count <= 200) {
                addStyle(
                    style = SpanStyle(
                        background = Color(0xFFFACC15),
                        color = Color.Black,
                        fontWeight = FontWeight.Bold
                    ),
                    start = foundIdx,
                    end = foundIdx + q.length
                )
            }
            startIdx = foundIdx + q.length
        }
    }
    return HighlightedSearchText(annotated, count)
}

@Composable
private fun StateBadge(state: VariationJobState) {
    val (label, color) = when (state) {
        is VariationJobState.Idle -> "IDLE" to MaterialTheme.colorScheme.outline
        is VariationJobState.Configuring -> "READY" to MaterialTheme.colorScheme.secondary
        is VariationJobState.AwaitingConfirmation -> "CONFIRM" to MaterialTheme.colorScheme.tertiary
        is VariationJobState.Running -> "RUNNING" to MaterialTheme.colorScheme.primary
        is VariationJobState.Paused -> "PAUSED" to MaterialTheme.colorScheme.tertiary
        is VariationJobState.Stopped -> "STOPPED" to MaterialTheme.colorScheme.error
        is VariationJobState.Completed -> "DONE" to Color(0xFF2E7D32)
    }

    Surface(
        color = color.copy(alpha = 0.15f),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(
            text = label,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun ConfirmationDialog(
    summary: TargetSummary,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var confirmedAuthorization by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("⚠️", fontSize = 18.sp)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Authorization Required", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Request variation attacks send multiple automated requests. You must have explicit permission to test this destination.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Attack Type:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text(summary.attackType.displayName, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Target Host:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text("${summary.host}:${summary.port}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Target Path:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text(summary.path, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Planned Requests:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text("${summary.plannedRequestCount}", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Delay Between Requests:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text("${summary.delayMs} ms", fontSize = 12.sp)
                        }
                    }
                }

                if (summary.exceedsThreshold || summary.plannedRequestCount > VariationConfig.DEFAULT_SAFETY_THRESHOLD) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("⚠️", fontSize = 14.sp)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "High Volume Notice: Planned request count (${summary.plannedRequestCount}) exceeds the default ${VariationConfig.DEFAULT_SAFETY_THRESHOLD} threshold.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(
                        checked = confirmedAuthorization,
                        onCheckedChange = { confirmedAuthorization = it }
                    )
                    Text(
                        text = "I confirm I am authorized to test ${summary.host}:${summary.port}.",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = confirmedAuthorization
            ) {
                Text("Start Attack")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "-"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    return "%.1f MB".format(mb)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewFilterDialog(
    initialFilter: VariationTableFilter,
    onApply: (VariationTableFilter) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember(initialFilter) { mutableStateOf(initialFilter) }
    val regexError = remember(draft.useRegex, draft.caseSensitive, draft.searchQuery) {
        validateFilterRegex(draft)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_filter_sliders),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text("View Filter", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = draft.searchQuery,
                    onValueChange = { draft = draft.copy(searchQuery = it) },
                    label = { Text("Search text", fontSize = 12.sp) },
                    placeholder = { Text("Search response body, headers, payload, comment...", fontSize = 12.sp) },
                    singleLine = true,
                    isError = regexError != null,
                    supportingText = regexError?.let { err -> { Text(err, fontSize = 11.sp) } },
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth()
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(
                        selected = draft.useRegex,
                        onClick = { draft = draft.copy(useRegex = !draft.useRegex) },
                        label = { Text("Regex", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = draft.caseSensitive,
                        onClick = { draft = draft.copy(caseSensitive = !draft.caseSensitive) },
                        label = { Text("Case sensitive", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = draft.negativeSearch,
                        onClick = { draft = draft.copy(negativeSearch = !draft.negativeSearch) },
                        label = { Text("Negative search", fontSize = 11.sp) }
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Filter by status code", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = draft.show2xx,
                            onClick = { draft = draft.copy(show2xx = !draft.show2xx) },
                            label = { Text("2xx", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.show3xx,
                            onClick = { draft = draft.copy(show3xx = !draft.show3xx) },
                            label = { Text("3xx", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.show4xx,
                            onClick = { draft = draft.copy(show4xx = !draft.show4xx) },
                            label = { Text("4xx", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.show5xx,
                            onClick = { draft = draft.copy(show5xx = !draft.show5xx) },
                            label = { Text("5xx", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.showOtherStatus,
                            onClick = { draft = draft.copy(showOtherStatus = !draft.showOtherStatus) },
                            label = { Text("Other/Err", fontSize = 11.sp) }
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Filter by attributes", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = draft.onlyWithErrors,
                            onClick = { draft = draft.copy(onlyWithErrors = !draft.onlyWithErrors) },
                            label = { Text("Has Error", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.onlyWithTimeouts,
                            onClick = { draft = draft.copy(onlyWithTimeouts = !draft.onlyWithTimeouts) },
                            label = { Text("Has Timeout", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.onlyWithCookies,
                            onClick = { draft = draft.copy(onlyWithCookies = !draft.onlyWithCookies) },
                            label = { Text("Has Cookies", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.onlyWithLocation,
                            onClick = { draft = draft.copy(onlyWithLocation = !draft.onlyWithLocation) },
                            label = { Text("Has Location", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = draft.onlyWithComment,
                            onClick = { draft = draft.copy(onlyWithComment = !draft.onlyWithComment) },
                            label = { Text("Has Comment", fontSize = 11.sp) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onApply(draft) },
                enabled = regexError == null
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { draft = VariationTableFilter() }) {
                    Text("Reset")
                }
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}
