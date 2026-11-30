package com.example.basicbrowser.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.basicbrowser.BuildConfig
import com.example.basicbrowser.R
import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.filter.data.TrafficFilterRepository
import com.example.basicbrowser.filter.engine.TrafficFilterEngine
import com.example.basicbrowser.proxy.ProxyServer
import com.example.basicbrowser.proxy.tls.CertificateAuthority
import com.example.basicbrowser.scope.data.ScopeRepository
import com.example.basicbrowser.theme.*
import com.example.basicbrowser.updater.GitHubUpdateManager
import com.example.basicbrowser.updater.UpdateState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Centralized Settings Screen.
 *
 * Categorizes management and configuration screens into:
 * - Target & Scope
 * - CA Management
 * - Proxy Settings
 * - Traffic Filters
 * - General Settings
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateToTargetScope: () -> Unit,
    onNavigateToCaManagement: () -> Unit,
    onNavigateToProxySettings: () -> Unit,
    onNavigateToTrafficFilters: () -> Unit,
    onNavigateToGeneralSettings: () -> Unit
) {
    val scopeRules by ScopeRepository.getInstance().rules.collectAsState()
    val historyFilterState by TrafficFilterRepository.getInstance().historyFilterState.collectAsState()
    val historyItems by HttpHistoryRepository.getInstance().history.collectAsState()
    val isProxyRunning = remember { ProxyServer.getInstance().isRunning() }

    val context = LocalContext.current
    val updateManager = remember(context) { GitHubUpdateManager.getInstance(context) }
    val updateState by updateManager.state.collectAsState()
    val autoCheckEnabled by updateManager.autoCheckEnabled.collectAsState()
    val lastCheckedMs by updateManager.lastCheckedMs.collectAsState()
    val installPermissionPrompt by updateManager.installPermissionPrompt.collectAsState()

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ -> }

    val activeScopeRulesCount = remember(scopeRules) { scopeRules.count { it.enabled } }
    val scopeSummary = if (activeScopeRulesCount > 0) {
        "$activeScopeRulesCount active rules"
    } else {
        "Unrestricted scope"
    }

    val isCaInitialized = remember { CertificateAuthority.isInitialized() }
    val caSummary = if (isCaInitialized) "Initialized (Ready)" else "Not Initialized"

    val activeFilterCount = remember(historyFilterState) { historyFilterState.activeFilterCount() }
    val filterSummary = if (activeFilterCount > 0) "$activeFilterCount active" else "Default (Show all)"

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Settings",
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            color = OnSurface
                        )
                        Text(
                            text = "ABS Configuration & Preferences",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OnSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = SurfaceContainerLowest
                )
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Group: Target & Recon
            item {
                SettingsGroupHeader(title = "TARGET & SCOPE")
                Spacer(modifier = Modifier.height(6.dp))
                SettingsCategoryCard(
                    iconRes = R.drawable.ic_scope_target,
                    iconBackground = MaterialTheme.colorScheme.primaryContainer,
                    title = "Target & Scope",
                    description = "Manage included/excluded domains, CIDRs, IPs, and test URLs with the live scope tester.",
                    badgeText = scopeSummary,
                    badgeColor = if (activeScopeRulesCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                    onClick = onNavigateToTargetScope
                )
            }

            // Group: Security & Cryptography
            item {
                SettingsGroupHeader(title = "SECURITY & CERTIFICATES")
                Spacer(modifier = Modifier.height(6.dp))
                SettingsCategoryCard(
                    iconRes = R.drawable.ic_security_shield,
                    iconBackground = MaterialTheme.colorScheme.tertiaryContainer,
                    title = "CA Certificate & Trust",
                    description = "Development CA status, certificate export (PEM/DER), SHA-256 fingerprint, and trust verification.",
                    badgeText = caSummary,
                    badgeColor = if (isCaInitialized) Color(0xFF16A34A) else MaterialTheme.colorScheme.error,
                    onClick = onNavigateToCaManagement
                )
            }

            // Group: Network & Interception
            item {
                SettingsGroupHeader(title = "NETWORK & PROXY")
                Spacer(modifier = Modifier.height(6.dp))
                SettingsCategoryCard(
                    iconRes = R.drawable.ic_proxy_server,
                    iconBackground = MaterialTheme.colorScheme.secondaryContainer,
                    title = "Proxy Settings",
                    description = "Local TCP proxy configuration (127.0.0.1:8080), worker threads, connection status, and WebView routing.",
                    badgeText = if (isProxyRunning) "127.0.0.1:8080" else "Stopped",
                    badgeColor = if (isProxyRunning) Color(0xFF16A34A) else MaterialTheme.colorScheme.error,
                    onClick = onNavigateToProxySettings
                )
            }

            // Group: Traffic Filters
            item {
                SettingsGroupHeader(title = "TRAFFIC & RESOURCE FILTERING")
                Spacer(modifier = Modifier.height(6.dp))
                SettingsCategoryCard(
                    iconRes = R.drawable.ic_filter_sliders,
                    iconBackground = MaterialTheme.colorScheme.primaryContainer,
                    title = "Traffic Filters",
                    description = "Configure Intercept early bypass rules (images, CSS, JS) and HTTP History display criteria.",
                    badgeText = filterSummary,
                    badgeColor = if (activeFilterCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    onClick = onNavigateToTrafficFilters
                )
            }

            // Group: System & Preferences
            item {
                SettingsGroupHeader(title = "GENERAL & STORAGE")
                Spacer(modifier = Modifier.height(6.dp))
                SettingsCategoryCard(
                    iconRes = R.drawable.ic_general_cpu,
                    iconBackground = MaterialTheme.colorScheme.surfaceVariant,
                    title = "General Settings",
                    description = "Memory protections, 200-transaction FIFO history limit, CA certificate cache, and application info.",
                    badgeText = "${historyItems.size}/200 Items",
                    badgeColor = MaterialTheme.colorScheme.outline,
                    onClick = onNavigateToGeneralSettings
                )
            }

            // Group: App Updates
            item {
                SettingsGroupHeader(title = "APP UPDATES")
                Spacer(modifier = Modifier.height(6.dp))
                AppUpdatesCard(
                    updateState = updateState,
                    autoCheckEnabled = autoCheckEnabled,
                    lastCheckedMs = lastCheckedMs,
                    installPermissionPrompt = installPermissionPrompt,
                    onToggleAutoCheck = { enabled ->
                        updateManager.setAutoCheckEnabled(enabled)
                        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!granted) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    },
                    onSearchForUpdates = { updateManager.checkForUpdates(silent = false) },
                    onDownloadAndInstall = { release -> updateManager.downloadAndInstall(release) },
                    onInstallApk = { apkFile -> updateManager.installApk(apkFile) }
                )
            }

            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "ABS — Android Burp Setup v1.2",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun SettingsGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
    )
}

@Composable
private fun SettingsCategoryCard(
    iconRes: Int,
    iconBackground: Color,
    title: String,
    description: String,
    badgeText: String,
    badgeColor: Color,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = SurfaceContainerLow
        ),
        border = BorderStroke(1.dp, SurfaceContainerHigh),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(iconBackground),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = Primary,
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = OnSurface
                    )

                    Surface(
                        color = badgeColor.copy(alpha = 0.15f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = badgeText,
                            color = badgeColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = OnSurfaceVariant,
                    lineHeight = 16.sp
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Icon(
                painter = painterResource(R.drawable.ic_action_chevron_right),
                contentDescription = null,
                tint = Outline,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun AppUpdatesCard(
    updateState: UpdateState,
    autoCheckEnabled: Boolean,
    lastCheckedMs: Long,
    installPermissionPrompt: String?,
    onToggleAutoCheck: (Boolean) -> Unit,
    onSearchForUpdates: () -> Unit,
    onDownloadAndInstall: (com.example.basicbrowser.updater.GitHubReleaseInfo) -> Unit,
    onInstallApk: (java.io.File) -> Unit
) {
    val isBusy = updateState is UpdateState.Checking || updateState is UpdateState.Downloading
    val formattedLastChecked = remember(lastCheckedMs) {
        if (lastCheckedMs <= 0L) {
            "Never"
        } else {
            SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(lastCheckedMs))
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SurfaceContainerLow),
        border = BorderStroke(1.dp, SurfaceContainerHigh),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "GitHub Releases Self-Updater",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = OnSurface
                    )
                    Text(
                        text = "Installed: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = OnSurfaceVariant
                    )
                    Text(
                        text = "Last checked: $formattedLastChecked",
                        style = MaterialTheme.typography.bodySmall,
                        color = Outline
                    )
                }

                Surface(
                    color = Primary.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = BuildConfig.GITHUB_REPO,
                        color = Primary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            HorizontalDivider(color = SurfaceContainerHigh)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-check for updates",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = OnSurface
                    )
                    Text(
                        text = "Check GitHub Releases on startup every 12h",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnSurfaceVariant
                    )
                }
                Switch(
                    checked = autoCheckEnabled,
                    onCheckedChange = onToggleAutoCheck
                )
            }

            OutlinedButton(
                onClick = onSearchForUpdates,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = if (updateState is UpdateState.Checking) "Checking..." else "Search for Updates",
                    fontWeight = FontWeight.SemiBold
                )
            }

            when (updateState) {
                is UpdateState.Idle -> Unit

                is UpdateState.Checking -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = "Checking GitHub Releases...",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnSurfaceVariant
                        )
                    }
                }

                is UpdateState.UpToDate -> {
                    val checkedTime = remember(updateState.checkedAtMs) {
                        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(updateState.checkedAtMs))
                    }
                    Surface(
                        color = Color(0xFF16A34A).copy(alpha = 0.14f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Up to date (v${BuildConfig.VERSION_NAME})",
                                color = Color(0xFF16A34A),
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "Checked $checkedTime",
                                color = OnSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                is UpdateState.UpdateAvailable -> {
                    val release = updateState.release
                    Surface(
                        color = Primary.copy(alpha = 0.08f),
                        border = BorderStroke(1.dp, Primary.copy(alpha = 0.25f)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Update Available: ${release.tagName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Primary
                                )
                                if (release.apkSizeBytes > 0L) {
                                    val sizeMb = release.apkSizeBytes / (1024.0 * 1024.0)
                                    Text(
                                        text = String.format(Locale.US, "%.1f MB", sizeMb),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = OnSurfaceVariant
                                    )
                                }
                            }
                            if (release.releaseTitle.isNotBlank() && release.releaseTitle != release.tagName) {
                                Text(
                                    text = release.releaseTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = OnSurface
                                )
                            }
                            if (release.releaseNotes.isNotBlank()) {
                                Text(
                                    text = release.releaseNotes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = OnSurfaceVariant,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Button(
                                onClick = { onDownloadAndInstall(release) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Download & Install", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                is UpdateState.Downloading -> {
                    val totalMb = updateState.totalBytes / (1024.0 * 1024.0)
                    val downloadedMb = updateState.bytesDownloaded / (1024.0 * 1024.0)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (updateState.totalBytes > 0L) {
                            LinearProgressIndicator(
                                progress = { (updateState.progressPercent.coerceIn(0, 100)) / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Downloading ${updateState.release.apkFileName}... %d%% (%.1f / %.1f MB)",
                                    updateState.progressPercent,
                                    downloadedMb,
                                    totalMb
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = OnSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Downloading ${updateState.release.apkFileName}... %.1f MB",
                                    downloadedMb
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = OnSurfaceVariant
                            )
                        }
                    }
                }

                is UpdateState.ReadyToInstall -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!installPermissionPrompt.isNullOrBlank()) {
                            Surface(
                                color = Color(0xFFD97706).copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, Color(0xFFD97706).copy(alpha = 0.4f)),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = installPermissionPrompt,
                                    color = Color(0xFFF59E0B),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                        Button(
                            onClick = { onInstallApk(updateState.apkFile) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "Install Update (${updateState.release.tagName})",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                is UpdateState.Error -> {
                    Surface(
                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = updateState.message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            TextButton(onClick = onSearchForUpdates) {
                                Text("Retry", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

