package com.example.basicbrowser.ui.intercept

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.basicbrowser.R
import com.example.basicbrowser.data.model.HighlightColor
import com.example.basicbrowser.data.model.RequestAnnotation
import com.example.basicbrowser.data.repository.RequestAnnotationRepository
import com.example.basicbrowser.filter.data.TrafficFilterRepository
import com.example.basicbrowser.filter.engine.TrafficFilterEngine
import com.example.basicbrowser.filter.model.ProtocolFilter
import com.example.basicbrowser.filter.model.ScopeFilterOption
import com.example.basicbrowser.filter.ui.TrafficFilterBottomSheet
import com.example.basicbrowser.proxy.intercept.InterceptDirection
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.intercept.InterceptedRequest
import com.example.basicbrowser.proxy.intercept.InterceptedResponse
import com.example.basicbrowser.scope.data.ScopeRepository
import com.example.basicbrowser.theme.*
import com.example.basicbrowser.ui.menu.RequestContextBottomSheet
import java.util.Locale

sealed class InterceptQueueItem {
    abstract val id: String
    abstract val direction: InterceptDirection
    abstract val url: String
    abstract val method: String
    abstract val isHttps: Boolean
    abstract val hostname: String
    abstract val createdAt: Long

    data class Request(val request: InterceptedRequest) : InterceptQueueItem() {
        override val id: String get() = request.id
        override val direction: InterceptDirection get() = InterceptDirection.REQUEST
        override val url: String get() = request.originalRequest.url
        override val method: String get() = request.originalRequest.method
        override val isHttps: Boolean get() = request.isHttps
        override val hostname: String get() = request.hostname
        override val createdAt: Long get() = request.createdAt
    }

    data class Response(val response: InterceptedResponse) : InterceptQueueItem() {
        override val id: String get() = response.id
        override val direction: InterceptDirection get() = InterceptDirection.RESPONSE
        override val url: String get() = response.requestUrl
        override val method: String get() = response.requestMethod
        override val isHttps: Boolean get() = response.isHttps
        override val hostname: String get() = response.hostname
        override val createdAt: Long get() = response.createdAt
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InterceptScreen(
    onItemClick: (String) -> Unit,
    onBackClick: () -> Unit,
    onNavigateToScope: () -> Unit = {},
    onNavigateToBrowser: (String) -> Unit = {},
    onNavigateToRepeater: () -> Unit = {},
    onNavigateToVariation: () -> Unit = {}
) {
    BackHandler(onBack = onBackClick)

    val context = LocalContext.current
    val manager = remember { InterceptManager.getInstance() }
    val scopeRepository = remember { ScopeRepository.getInstance() }
    val filterRepository = remember { TrafficFilterRepository.getInstance() }
    val annotationRepo = remember { RequestAnnotationRepository.getInstance(context) }

    val isInterceptEnabled by manager.isInterceptEnabled.collectAsState()
    val pausedRequests by manager.pausedRequests.collectAsState()
    val pausedResponses by manager.pausedResponses.collectAsState()
    val interceptFilterState by filterRepository.interceptFilterState.collectAsState()
    val scopeRules by scopeRepository.rules.collectAsState()
    val annotations by annotationRepo.annotations.collectAsState()
    val savedRequests by annotationRepo.savedRequests.collectAsState()

    var showFilterSheet by remember { mutableStateOf(false) }
    var contextMenuItem by remember { mutableStateOf<InterceptQueueItem?>(null) }

    val totalPausedCount = pausedRequests.size + pausedResponses.size

    val filteredRequests = remember(pausedRequests, interceptFilterState, scopeRules) {
        TrafficFilterEngine.filterInterceptedRequests(pausedRequests, interceptFilterState, scopeRepository)
    }

    val filteredResponses = remember(pausedResponses, interceptFilterState, scopeRules) {
        if (interceptFilterState.isDefault()) {
            pausedResponses
        } else {
            pausedResponses.filter { res ->
                if (interceptFilterState.scopeFilter == ScopeFilterOption.SHOW_ONLY_IN_SCOPE ||
                    interceptFilterState.scopeFilter == ScopeFilterOption.HIDE_OUT_OF_SCOPE
                ) {
                    if (!scopeRepository.isInScope(res.requestUrl)) return@filter false
                }
                if (interceptFilterState.protocolFilter == ProtocolFilter.HTTP_ONLY && res.isHttps) return@filter false
                if (interceptFilterState.protocolFilter == ProtocolFilter.HTTPS_ONLY && !res.isHttps) return@filter false
                if (interceptFilterState.selectedMethods.isNotEmpty() &&
                    !interceptFilterState.selectedMethods.contains(res.requestMethod.uppercase(Locale.ROOT))
                ) {
                    return@filter false
                }
                true
            }
        }
    }

    val queueItems = remember(filteredRequests, filteredResponses) {
        val reqs = filteredRequests.map { InterceptQueueItem.Request(it) }
        val resps = filteredResponses.map { InterceptQueueItem.Response(it) }
        (reqs + resps).sortedBy { it.createdAt }
    }

    if (showFilterSheet) {
        TrafficFilterBottomSheet(
            currentState = interceptFilterState,
            onDismiss = { showFilterSheet = false },
            onApply = { filterRepository.updateInterceptFilter(it) },
            onReset = { filterRepository.resetInterceptFilter() },
            onNavigateToScope = onNavigateToScope,
            title = "Intercept Filters",
            visibleCount = queueItems.size,
            totalCount = totalPausedCount
        )
    }

    if (contextMenuItem != null) {
        val item = contextMenuItem!!
        when (item) {
            is InterceptQueueItem.Request -> {
                RequestContextBottomSheet(
                    id = item.id,
                    url = item.url,
                    method = item.method,
                    requestHeaders = item.request.originalRequest.headers,
                    requestBody = item.request.originalRequest.body,
                    isIntercept = true,
                    onDismiss = { contextMenuItem = null },
                    onNavigateToBrowser = onNavigateToBrowser,
                    onNavigateToRepeater = onNavigateToRepeater,
                    onNavigateToVariation = onNavigateToVariation
                )
            }
            is InterceptQueueItem.Response -> {
                RequestContextBottomSheet(
                    id = item.id,
                    url = item.url,
                    method = item.method,
                    requestHeaders = item.response.originalResponse.headers,
                    requestBody = item.response.originalResponse.body,
                    statusCode = item.response.originalResponse.statusCode,
                    isIntercept = true,
                    isInterceptResponse = true,
                    onDismiss = { contextMenuItem = null },
                    onNavigateToBrowser = onNavigateToBrowser,
                    onNavigateToRepeater = onNavigateToRepeater,
                    onNavigateToVariation = onNavigateToVariation
                )
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = SurfaceContainerLowest,
                    titleContentColor = OnSurface,
                    navigationIconContentColor = OnSurface,
                    actionIconContentColor = OnSurface
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_nav_intercept),
                            contentDescription = null,
                            tint = Primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Intercept",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = OnSurface
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        if (totalPausedCount > 0) {
                            val isFiltered = !interceptFilterState.isDefault()
                            Badge(
                                containerColor = if (isFiltered) SurfaceContainerHigh else TertiaryContainer,
                                contentColor = if (isFiltered) Primary else SurfaceContainerLowest
                            ) {
                                Text(
                                    text = if (isFiltered) "${queueItems.size}/$totalPausedCount" else "$totalPausedCount",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Text("<", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = OnSurface)
                    }
                },
                actions = {
                    val activeFilters = interceptFilterState.activeFilterCount()
                    IconButton(onClick = { showFilterSheet = true }) {
                        BadgedBox(
                            badge = {
                                if (activeFilters > 0) {
                                    Badge(
                                        containerColor = Primary,
                                        contentColor = OnPrimary
                                    ) {
                                        Text("$activeFilters", fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_filter_sliders),
                                contentDescription = "Intercept Filters",
                                tint = if (activeFilters > 0) Primary else OnSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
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
            // Master Intercept Switch Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, if (isInterceptEnabled) Tertiary.copy(alpha = 0.5f) else SurfaceContainerHigh),
                colors = CardDefaults.cardColors(
                    containerColor = SurfaceContainerLow
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(
                                        if (isInterceptEnabled) Tertiary else Outline,
                                        RoundedCornerShape(4.dp)
                                    )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (isInterceptEnabled) "INTERCEPTING" else "INTERCEPT OFF",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = if (isInterceptEnabled) Tertiary else OnSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (isInterceptEnabled) {
                                "Pausing traffic before relaying (max ${manager.maxPaused})"
                            } else {
                                "Traffic passes through directly without pausing"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isInterceptEnabled,
                        onCheckedChange = { manager.setEnabled(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = SurfaceContainerLowest,
                            checkedTrackColor = Primary,
                            uncheckedThumbColor = OnSurfaceVariant,
                            uncheckedTrackColor = SurfaceContainerHighest
                        )
                    )
                }
            }

            // Queue controls & count bar
            if (totalPausedCount > 0) {
                Surface(
                    color = SurfaceContainerLow,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, SurfaceContainerHigh),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isFiltered = !interceptFilterState.isDefault()
                        Text(
                            text = if (isFiltered) {
                                "Paused: ${queueItems.size}/$totalPausedCount (${totalPausedCount - queueItems.size} hidden)"
                            } else {
                                "Paused: $totalPausedCount / ${manager.maxPaused}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            color = OnSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { manager.forwardAll() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Primary,
                                    contentColor = OnPrimary
                                ),
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("Forward All", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = { manager.dropAll() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ErrorContainer.copy(alpha = 0.35f),
                                    contentColor = Error
                                ),
                                border = BorderStroke(1.dp, Error.copy(alpha = 0.4f)),
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("Drop All", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // List of paused items or Empty state
            if (totalPausedCount == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .background(SurfaceContainerLow, RoundedCornerShape(16.dp))
                                .border(1.dp, SurfaceContainerHigh, RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(if (isInterceptEnabled) R.drawable.ic_nav_traffic else R.drawable.ic_action_pause),
                                contentDescription = null,
                                tint = Primary,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = if (isInterceptEnabled) "Waiting for traffic…" else "Intercept is paused",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = OnSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (isInterceptEnabled) {
                                "Browse any HTTP or HTTPS webpage to inspect and edit requests and responses."
                            } else {
                                "Toggle Intercept to ACTIVE to pause incoming requests."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                }
            } else if (queueItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_filter_sliders),
                            contentDescription = null,
                            tint = Outline,
                            modifier = Modifier.size(42.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "No items match active display filters",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = OnSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "$totalPausedCount item(s) paused in queue. Adjust or reset filters to display them.",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { filterRepository.resetInterceptFilter() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SurfaceContainerHigh,
                                contentColor = Primary
                            ),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Reset Filters")
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(queueItems, key = { it.id }) { item ->
                        val isInScope = remember(item.url, scopeRules) {
                            scopeRepository.isInScope(item.url)
                        }
                        val itemAnnotation = annotations[item.id]
                        val isItemSaved = savedRequests.any { it.id == item.id }

                        InterceptQueueCard(
                            item = item,
                            isInScope = isInScope,
                            annotation = itemAnnotation,
                            isSaved = isItemSaved,
                            onClick = { onItemClick(item.id) },
                            onLongClick = { contextMenuItem = item },
                            onMenuClick = { contextMenuItem = item },
                            onForward = {
                                when (item) {
                                    is InterceptQueueItem.Request -> manager.forward(item.id)
                                    is InterceptQueueItem.Response -> manager.forwardResponse(item.id)
                                }
                            },
                            onDrop = {
                                when (item) {
                                    is InterceptQueueItem.Request -> manager.drop(item.id)
                                    is InterceptQueueItem.Response -> manager.dropResponse(item.id)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InterceptQueueCard(
    item: InterceptQueueItem,
    isInScope: Boolean,
    annotation: RequestAnnotation? = null,
    isSaved: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onMenuClick: () -> Unit = {},
    onForward: () -> Unit,
    onDrop: () -> Unit
) {
    val highlightColor = remember(annotation?.highlightColor) {
        val c = annotation?.highlightColor ?: HighlightColor.NONE
        if (c == HighlightColor.NONE) null else Color(c.colorValue)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = highlightColor ?: SurfaceContainerLow
        ),
        border = BorderStroke(1.dp, SurfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Header Row: Direction (REQ/RES) + Method + Protocol + Scope + Status
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Direction badge (REQ / RES)
                    val isReq = item is InterceptQueueItem.Request
                    Surface(
                        color = if (isReq) Color(0xFF2563EB) else Color(0xFF7C3AED),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = if (isReq) "REQ" else "RES",
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }

                    // Method pill
                    Surface(
                        color = methodBgColor(item.method),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = item.method,
                            color = methodTextColor(item.method),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    // For Response: Status code badge
                    if (item is InterceptQueueItem.Response) {
                        val statusCode = item.response.originalResponse.statusCode
                        val (statusBg, statusFg) = when (statusCode) {
                            in 200..299 -> Pair(Color(0xFFDCFCE7), Color(0xFF166534))
                            in 300..399 -> Pair(Color(0xFFE0E7FF), Color(0xFF3730A3))
                            in 400..499 -> Pair(Color(0xFFFEF3C7), Color(0xFF92400E))
                            else -> Pair(Color(0xFFFEE2E2), Color(0xFF991B1B))
                        }
                        Surface(
                            color = statusBg,
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                text = "$statusCode",
                                color = statusFg,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }

                    // Protocol badge
                    Surface(
                        color = SurfaceContainerHigh,
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = if (item.isHttps) "HTTPS" else "HTTP",
                            color = if (item.isHttps) Secondary else OnSurfaceVariant,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }

                    // Scope badge
                    if (isInScope) {
                        Surface(
                            color = MethodGetBg,
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, Primary.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = "IN SCOPE",
                                color = Primary,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }

                    if (isSaved) {
                        Icon(
                            painter = painterResource(R.drawable.ic_action_star),
                            contentDescription = "Saved",
                            tint = Tertiary,
                            modifier = Modifier.size(12.dp)
                        )
                    }

                    if (!annotation?.note.isNullOrBlank()) {
                        Icon(
                            painter = painterResource(R.drawable.ic_action_edit),
                            contentDescription = "Note",
                            tint = Primary,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "#${item.id.take(6)}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = OnSurfaceVariant
                    )
                    IconButton(
                        onClick = onMenuClick,
                        modifier = Modifier.size(24.dp)
                    ) {
                        Text(
                            text = "⋮",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = OnSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // URL
            Text(
                text = item.url,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                color = OnSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Footer Row: Headers / Body info + Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val headersCount = when (item) {
                    is InterceptQueueItem.Request -> item.request.originalRequest.headers.size
                    is InterceptQueueItem.Response -> item.response.originalResponse.headers.size
                }
                val bodySize = when (item) {
                    is InterceptQueueItem.Request -> item.request.originalRequest.body?.size ?: 0
                    is InterceptQueueItem.Response -> item.response.originalResponse.body?.size ?: 0
                }
                val infoText = if (bodySize > 0) {
                    "$headersCount headers • $bodySize bytes"
                } else {
                    "$headersCount headers"
                }
                Text(
                    text = infoText,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Outline
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onForward,
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF16A34A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Forward", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }

                    FilledTonalButton(
                        onClick = onDrop,
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Drop", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

private fun methodBgColor(method: String): Color {
    return when (method.uppercase()) {
        "GET" -> MethodGetBg
        "POST" -> MethodPostBg
        "PUT" -> MethodPutBg
        "DELETE" -> MethodDeleteBg
        else -> SurfaceContainerHigh
    }
}

private fun methodTextColor(method: String): Color {
    return when (method.uppercase()) {
        "GET" -> MethodGetText
        "POST" -> MethodPostText
        "PUT" -> MethodPutText
        "DELETE" -> MethodDeleteText
        else -> OnSurfaceVariant
    }
}
