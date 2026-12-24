package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.DiagLogLevel
import com.example.DiagnosticsLogEntry
import com.example.DiagnosticsLogStore
import com.example.DiagnosticsSnapshot
import com.example.InferenceMetricsRecord
import com.example.InferenceRunStatus
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    snapshot: DiagnosticsSnapshot,
    onBack: () -> Unit,
    onClearLogs: () -> Unit,
    snackbarHostState: SnackbarHostState,
    onTestNotificationNow: (() -> Pair<Boolean, String?>)? = null
) {
    BackHandler(onBack = onBack)

    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var onlyErrors by rememberSaveable { mutableStateOf(false) }

    val copiedMessage = stringResource(R.string.diagnostics_copied_toast)
    val clearedMessage = stringResource(R.string.diagnostics_cleared_toast)
    val testSentMessage = stringResource(R.string.diagnostics_test_notification_sent)
    val testFailedTemplate = stringResource(R.string.diagnostics_test_notification_failed)

    val displayedLogs by produceState(
        initialValue = emptyList(),
        key1 = snapshot.logs,
        key2 = onlyErrors
    ) {
        value = withContext(Dispatchers.Default) {
            val filtered = if (onlyErrors) {
                snapshot.logs.filter { it.level == DiagLogLevel.ERROR }
            } else {
                snapshot.logs
            }
            filtered.asReversed()
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    navigationIcon = {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("diagnostics_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.cd_back)
                            )
                        }
                    },
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.diagnostics_title),
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
                    .testTag("diagnostics_log_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                item(key = "diagnostics_metrics") {
                    LastRunMetricsCard(metrics = snapshot.lastMetrics)
                    Spacer(Modifier.height(12.dp))
                }

                item(key = "diagnostics_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val filterLabel = if (snapshot.errorCount > 0) {
                                "${stringResource(R.string.diagnostics_filter_errors)} (${snapshot.errorCount})"
                            } else {
                                stringResource(R.string.diagnostics_filter_errors)
                            }
                            FilterChip(
                                selected = onlyErrors,
                                onClick = { onlyErrors = !onlyErrors },
                                label = {
                                    Text(
                                        text = filterLabel,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = if (snapshot.errorCount > 0) {
                                    {
                                        Icon(
                                            imageVector = Icons.Outlined.ErrorOutline,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                } else {
                                    null
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("diagnostics_filter_errors_chip")
                            )

                            Spacer(Modifier.weight(1f))

                            Text(
                                text = if (onlyErrors) {
                                    "${displayedLogs.size} из ${snapshot.logs.size}"
                                } else {
                                    "${displayedLogs.size} / ${DiagnosticsLogStore.MAX_LOG_ENTRIES}"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        val text = DiagnosticsLogStore.formatAllForClipboardAsync(onlyErrors = onlyErrors)
                                        clipboard.setText(AnnotatedString(text))
                                        snackbarHostState.showSnackbar(copiedMessage)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("diagnostics_copy_all_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.diagnostics_copy_all),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    onClearLogs()
                                    scope.launch { snackbarHostState.showSnackbar(clearedMessage) }
                                },
                                enabled = snapshot.logs.isNotEmpty() || snapshot.lastMetrics != null,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("diagnostics_clear_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.diagnostics_clear),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (onTestNotificationNow != null) {
                            OutlinedButton(
                                onClick = {
                                    val (ok, reason) = onTestNotificationNow()
                                    scope.launch {
                                        val msg = if (ok) {
                                            testSentMessage
                                        } else {
                                            String.format(
                                                Locale.getDefault(),
                                                testFailedTemplate,
                                                reason ?: "неизвестная ошибка"
                                            )
                                        }
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("diagnostics_test_notification_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.NotificationsActive,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.diagnostics_test_notification_button),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Text(
                            text = if (onlyErrors) {
                                "Ошибки в буфере: ${displayedLogs.size} из ${snapshot.logs.size} записей"
                            } else {
                                "Журнал событий (кольцевой буфер): ${displayedLogs.size} / ${DiagnosticsLogStore.MAX_LOG_ENTRIES}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }

                if (displayedLogs.isEmpty()) {
                    item(key = "diagnostics_empty_logs") {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.diagnostics_logs_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    itemsIndexed(
                        items = displayedLogs,
                        key = { _, entry -> entry.id }
                    ) { index, entry ->
                        val isFirst = index == 0
                        val isLast = index == displayedLogs.lastIndex
                        val containerShape = when {
                            isFirst && isLast -> RoundedCornerShape(18.dp)
                            isFirst -> RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
                            isLast -> RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp)
                            else -> RoundedCornerShape(0.dp)
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = containerShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier.padding(
                                    start = 12.dp,
                                    end = 12.dp,
                                    top = if (isFirst) 12.dp else 4.dp,
                                    bottom = if (isLast) 12.dp else 4.dp
                                )
                            ) {
                                DiagnosticsLogRow(entry = entry)
                            }
                        }
                    }
                }

                item(key = "diagnostics_bottom_spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LastRunMetricsCard(metrics: InferenceMetricsRecord?) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_last_metrics_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.diagnostics_last_run_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (metrics != null) {
                    Spacer(Modifier.width(8.dp))
                    StatusBadge(status = metrics.status)
                }
            }

            if (metrics == null) {
                Text(
                    text = stringResource(R.string.diagnostics_no_runs),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = "${DiagnosticsLogStore.shortenModelId(metrics.modelId)} · ${metrics.roleLabel}",
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    BackendBadge(
                        requested = metrics.requestedBackend,
                        actual = metrics.actualPrimaryBackend,
                        isFallback = metrics.isFallback
                    )

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.testTag("diagnostics_npu_status")
                    ) {
                        Text(
                            text = metrics.npuStatus,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }

                    MetricPill(
                        label = "loadTimeMs",
                        value = when {
                            metrics.loadTimeMs <= 0L -> "0 мс"
                            metrics.isLoadTimeCached -> "${metrics.loadTimeMs} мс (cached)"
                            else -> "${metrics.loadTimeMs} мс"
                        }
                    )

                    MetricPill(
                        label = "TTFT",
                        value = if (metrics.ttftMs > 0L) {
                            DiagnosticsLogStore.formatDurationShort(metrics.ttftMs)
                        } else {
                            "—"
                        }
                    )

                    MetricPill(
                        label = "Скорость",
                        value = if (metrics.approxTokensPerSec > 0.0) {
                            String.format(Locale.US, "%.1f tok/s", metrics.approxTokensPerSec)
                        } else {
                            "—"
                        }
                    )

                    MetricPill(
                        label = "Время",
                        value = DiagnosticsLogStore.formatDurationShort(metrics.totalTimeMs)
                    )

                    MetricPill(
                        label = "requestedMaxNumTokens",
                        value = "${metrics.requestedMaxNumTokens}"
                    )

                    MetricPill(
                        label = "actualMaxNumTokens",
                        value = "${metrics.actualMaxNumTokens}"
                    )

                    MetricPill(
                        label = "effectiveMaxOut",
                        value = if (metrics.effectiveMaxOut > 0) {
                            "${metrics.effectiveMaxOut} т."
                        } else {
                            "auto"
                        }
                    )

                    MetricPill(
                        label = "stopReason",
                        value = metrics.stopReason.ifBlank { "—" }
                    )

                    MetricPill(
                        label = "thoughtChars",
                        value = "${metrics.thoughtChars}"
                    )

                    MetricPill(
                        label = "answerChars",
                        value = "${metrics.answerChars}"
                    )

                    MetricPill(
                        label = "uiFlushCount",
                        value = "${metrics.uiFlushCount}"
                    )

                    MetricPill(
                        label = "Сырой ответ",
                        value = "${metrics.rawOutputLength} симв."
                    )

                    metrics.thinkingEnabled?.let { enabled ->
                        MetricPill(
                            label = "Режим",
                            value = if (enabled) "thinking" else "simple"
                        )
                    }
                }

                if (metrics.isFallback && !metrics.fallbackReason.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diagnostics_fallback_reason")
                    ) {
                        Text(
                            text = "Причина отказа GPU: ${metrics.fallbackReason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                if (!metrics.contextFallbackReason.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diagnostics_context_fallback_reason")
                    ) {
                        Text(
                            text = "contextFallbackReason: ${metrics.contextFallbackReason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                if (metrics.estInputTokens > 0 || metrics.systemPromptChars > 0 || metrics.userContextChars > 0) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diagnostics_prompt_breakdown")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Состав входного промпта (до генерации)",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                MetricPill(
                                    label = "Система",
                                    value = "${metrics.systemPromptChars} симв. (~${metrics.estSystemTokens} т.)"
                                )
                                MetricPill(
                                    label = "Контекст/запрос",
                                    value = "${metrics.userContextChars} симв. (~${metrics.estUserContextTokens} т.)"
                                )
                                MetricPill(
                                    label = "estInput",
                                    value = "~${metrics.estInputTokens} / ${metrics.actualMaxNumTokens} т."
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackendBadge(
    requested: String,
    actual: String,
    isFallback: Boolean
) {
    val containerColor = if (isFallback) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isFallback) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.testTag("diagnostics_backend_badge")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (isFallback) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(16.dp)
                )
            }
            Text(
                text = if (isFallback) {
                    "$actual (fallback ← $requested)"
                } else {
                    "Бэкенд: $actual"
                },
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = contentColor
            )
        }
    }
}

@Composable
private fun StatusBadge(status: InferenceRunStatus) {
    val (container, content) = when (status) {
        InferenceRunStatus.OK -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        InferenceRunStatus.CANCELLED -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        InferenceRunStatus.EMPTY_OUTPUT,
        InferenceRunStatus.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    }
    Surface(
        color = container,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.testTag("diagnostics_status_badge")
    ) {
        Text(
            text = status.label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun MetricPill(
    label: String,
    value: String
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "$label:",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DiagnosticsLogRow(entry: DiagnosticsLogEntry) {
    val formattedTime = entry.formattedTime.ifEmpty {
        remember(entry.timestampMillis) {
            DiagnosticsLogStore.formatTimestamp(entry.timestampMillis)
        }
    }
    val (levelBg, levelFg) = when (entry.level) {
        DiagLogLevel.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        DiagLogLevel.WARN -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        DiagLogLevel.INFO -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Surface(
                    color = levelBg,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = entry.level.label,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = levelFg,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = entry.tag,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            SelectionContainer {
                Text(
                    text = entry.message,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = if (entry.level == DiagLogLevel.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
            }
        }
    }
}
