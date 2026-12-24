package com.example.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.ChatViewModel
import com.example.DiaryState
import com.example.DiaryType
import com.example.ManifestClusterEntry
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiaryEditorDialog(
    chatTitle: String,
    diaryState: DiaryState,
    diaryEnabled: Boolean,
    remindersEnabled: Boolean = true,
    activeReadType: DiaryType,
    activeRolePrompt: String,
    messagesSinceUpdate: Int,
    autoUpdateThreshold: Int,
    canRunModelUpdate: Boolean,
    onChangeDiaryEnabled: (Boolean) -> Unit,
    onChangeRemindersEnabled: (Boolean) -> Unit = {},
    onChangeReadType: (DiaryType) -> Unit,
    onChangeRolePrompt: (String) -> Unit,
    onChangeAutoUpdateThreshold: (Int) -> Unit,
    onSelectDiaryFile: (String) -> Unit,
    onVerifyIntegrity: () -> Unit,
    onReindexDiary: () -> Unit,
    onExportDiary: () -> Unit,
    onClearDiary: () -> Unit,
    onDismiss: () -> Unit,
    onUpdateNow: () -> Unit
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var readDropdownExpanded by remember { mutableStateOf(false) }
    var showRoleDialog by rememberSaveable { mutableStateOf(false) }
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }

    val formattedTime = remember(diaryState.lastUpdatedMillis) {
        if (diaryState.lastUpdatedMillis > 0L) {
            SimpleDateFormat("d MMM, HH:mm", Locale.forLanguageTag("ru")).format(Date(diaryState.lastUpdatedMillis))
        } else {
            "ещё не сохранён"
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .widthIn(max = 660.dp)
                .imePadding(),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Book,
                            contentDescription = stringResource(R.string.cd_diary_icon),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.diary_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Чат: $chatTitle · ${activeReadType.title}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("diary_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                SecondaryTabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = {
                            Text(
                                text = stringResource(R.string.diary_tab_files),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        },
                        modifier = Modifier.testTag("diary_tab_files")
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = {
                            Text(
                                text = stringResource(R.string.diary_tab_settings),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        },
                        modifier = Modifier.testTag("diary_tab_settings")
                    )
                }

                Spacer(Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (selectedTab == 0) {
                        DiaryFilesAndClustersTab(
                            diaryState = diaryState,
                            diaryEnabled = diaryEnabled,
                            autoUpdateThreshold = autoUpdateThreshold,
                            canRunModelUpdate = canRunModelUpdate,
                            formattedTime = formattedTime,
                            onSelectDiaryFile = onSelectDiaryFile,
                            onVerifyIntegrity = onVerifyIntegrity,
                            onReindexDiary = onReindexDiary,
                            onExportDiary = onExportDiary,
                            onRequestClearDiary = { showClearConfirm = true },
                            onUpdateNow = onUpdateNow
                        )
                    } else {
                        DiarySettingsTab(
                            diaryState = diaryState,
                            diaryEnabled = diaryEnabled,
                            remindersEnabled = remindersEnabled,
                            activeReadType = activeReadType,
                            activeRolePrompt = activeRolePrompt,
                            messagesSinceUpdate = messagesSinceUpdate,
                            autoUpdateThreshold = autoUpdateThreshold,
                            canRunModelUpdate = canRunModelUpdate,
                            formattedTime = formattedTime,
                            readDropdownExpanded = readDropdownExpanded,
                            onReadDropdownExpandedChange = { readDropdownExpanded = it },
                            onChangeDiaryEnabled = onChangeDiaryEnabled,
                            onChangeRemindersEnabled = onChangeRemindersEnabled,
                            onChangeReadType = onChangeReadType,
                            onOpenRoleDialog = { showRoleDialog = true },
                            onChangeAutoUpdateThreshold = onChangeAutoUpdateThreshold,
                            onUpdateNow = onUpdateNow
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("diary_close_footer_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.action_close),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }

    if (showRoleDialog) {
        ChatRolePromptDialog(
            chatTitle = chatTitle,
            initialPrompt = activeRolePrompt,
            onDismiss = { showRoleDialog = false },
            onSave = { updatedRole ->
                onChangeRolePrompt(updatedRole)
                showRoleDialog = false
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.diary_clear_confirm_title)) },
            text = { Text(stringResource(R.string.diary_clear_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        onClearDiary()
                    },
                    modifier = Modifier.testTag("diary_clear_confirm_button")
                ) {
                    Text(
                        text = stringResource(R.string.action_delete),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirm = false },
                    modifier = Modifier.testTag("diary_clear_cancel_button")
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        )
    }
}

@Composable
private fun DiaryFilesAndClustersTab(
    diaryState: DiaryState,
    diaryEnabled: Boolean,
    autoUpdateThreshold: Int,
    canRunModelUpdate: Boolean,
    formattedTime: String,
    onSelectDiaryFile: (String) -> Unit,
    onVerifyIntegrity: () -> Unit,
    onReindexDiary: () -> Unit,
    onExportDiary: () -> Unit,
    onRequestClearDiary: () -> Unit,
    onUpdateNow: () -> Unit
) {
    val fileCount = diaryState.files.size
    val indexSizeText = remember(diaryState.indexSizeBytes) {
        when {
            diaryState.indexSizeBytes <= 0L -> "0 Б"
            diaryState.indexSizeBytes < 1024L -> "${diaryState.indexSizeBytes} Б"
            else -> String.format(Locale.US, "%.1f КБ", diaryState.indexSizeBytes / 1024.0)
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = "Тем: ${diaryState.clusterCount} · Файлов: $fileCount",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
            Text(
                text = "Указатель: $indexSizeText · Затронуто файлов: ${diaryState.lastTouchedFilesCount}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Обработано сообщений: ${diaryState.totalIndexedMessages}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            diaryState.lastConsolidationReport?.let { report ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Text(
                    text = "Последнее обновление: объединено ${report.mergeCount} · новых ${report.newCount} · " +
                        "связей ${report.linkCount} · замен ${report.replaceCount} · пропущено ${report.skipCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                val extras = buildList {
                    add("Обновлено файлов: ${report.touchedFilesCount}")
                    if (report.deduplicatedNewToMergeCount > 0) add("Объединено дублей: ${report.deduplicatedNewToMergeCount}")
                    if (report.usedRetry) add("Повторная обработка")
                    if (report.fallbackLogged) add("Не удалось распознать часть ответа")
                }.joinToString(" · ")
                Text(
                    text = extras,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            diaryState.lastIntegrityReport?.let { integrity ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                val text = if (integrity.brokenLinksFound.isEmpty() && integrity.missingFiles.isEmpty()) {
                    "Дневник проверен: ${integrity.checkedClusters} тем, " +
                        "исправлено связей: ${integrity.asymmetricLinksRepaired}"
                } else {
                    "Неточных связей: ${integrity.brokenLinksFound.size}, не хватает файлов: ${integrity.missingFiles.size}"
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (integrity.missingFiles.isEmpty()) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    OutlinedButton(
        onClick = onUpdateNow,
        enabled = diaryEnabled && canRunModelUpdate && !diaryState.isUpdating,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("diary_update_now_button"),
        shape = RoundedCornerShape(14.dp)
    ) {
        if (diaryState.isUpdating) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.subtitle_updating_diary),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.action_update_diary_now),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    Spacer(Modifier.height(8.dp))

    OutlinedButton(
        onClick = onReindexDiary,
        enabled = !diaryState.isUpdating && diaryState.files.isNotEmpty(),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("diary_reindex_button"),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.diary_action_reindex),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }

    Spacer(Modifier.height(8.dp))

    OutlinedButton(
        onClick = onVerifyIntegrity,
        enabled = !diaryState.isUpdating,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("diary_verify_integrity_button"),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Outlined.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.diary_action_verify),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }

    Spacer(Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = onExportDiary,
            enabled = diaryState.files.isNotEmpty(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("diary_export_button"),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.diary_action_export),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
        OutlinedButton(
            onClick = onRequestClearDiary,
            enabled = (diaryState.files.isNotEmpty() || diaryState.clusters.isNotEmpty()) && !diaryState.isUpdating,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("diary_clear_button"),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                Icons.Outlined.DeleteOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.diary_action_clear),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    Spacer(Modifier.height(14.dp))

    Text(
        text = "Темы и связи",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(6.dp))

    if (diaryState.clusters.isEmpty()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.diary_editor_placeholder, autoUpdateThreshold),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp)
            )
        }
    } else {
        val fileByClusterId = remember(diaryState.clusters) {
            diaryState.clusters.associate { it.clusterId to it.title }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            diaryState.clusters.forEach { cluster ->
                ClusterMetadataCard(
                    cluster = cluster,
                    titleByClusterId = fileByClusterId,
                    isFileSelected = diaryState.selectedFilePath == cluster.filePath,
                    onClick = { onSelectDiaryFile(cluster.filePath) }
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    Text(
        text = "Записи дневника (только просмотр)",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(6.dp))

    if (diaryState.files.isEmpty()) {
        Text(
            text = "Записи появятся после первого обновления дневника.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            diaryState.files.forEach { info ->
                FilterChip(
                    selected = diaryState.selectedFilePath == info.relativePath,
                    onClick = { onSelectDiaryFile(info.relativePath) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Description,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = {
                        val suffix = if (info.clusterCount > 0) " (${info.clusterCount})" else ""
                        Text("${info.relativePath}$suffix", maxLines = 1)
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("diary_file_chip_${info.relativePath}")
                )
            }
        }

        val activePath = diaryState.selectedFilePath
        if (activePath != null) {
            Spacer(Modifier.height(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("diary_txt_viewer")
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = activePath,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(6.dp))
                    SelectionContainer {
                        Text(
                            text = diaryState.selectedFileContent.ifBlank { "Файл пуст." },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClusterMetadataCard(
    cluster: ManifestClusterEntry,
    titleByClusterId: Map<String, String>,
    isFileSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (isFileSelected) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("diary_cluster_card_${cluster.clusterId}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = cluster.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = cluster.tier.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Text(
                text = "Фактов: ${cluster.factCount}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (cluster.links.isNotEmpty()) {
                val resolvedLinks = cluster.links.mapNotNull { linkedId ->
                    titleByClusterId[linkedId]
                }.distinct().joinToString(", ")
                if (resolvedLinks.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Link,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Связано: $resolvedLinks",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiarySettingsTab(
    diaryState: DiaryState,
    diaryEnabled: Boolean,
    remindersEnabled: Boolean,
    activeReadType: DiaryType,
    activeRolePrompt: String,
    messagesSinceUpdate: Int,
    autoUpdateThreshold: Int,
    canRunModelUpdate: Boolean,
    formattedTime: String,
    readDropdownExpanded: Boolean,
    onReadDropdownExpandedChange: (Boolean) -> Unit,
    onChangeDiaryEnabled: (Boolean) -> Unit,
    onChangeRemindersEnabled: (Boolean) -> Unit,
    onChangeReadType: (DiaryType) -> Unit,
    onOpenRoleDialog: () -> Unit,
    onChangeAutoUpdateThreshold: (Int) -> Unit,
    onUpdateNow: () -> Unit
) {
    Surface(
        color = if (diaryEnabled) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onChangeDiaryEnabled(!diaryEnabled) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.diary_enabled_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        if (diaryEnabled) {
                            R.string.diary_enabled_subtitle
                        } else {
                            R.string.diary_disabled_subtitle
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = diaryEnabled,
                onCheckedChange = onChangeDiaryEnabled,
                modifier = Modifier.testTag("diary_enabled_switch")
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    Surface(
        color = if (remindersEnabled) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onChangeRemindersEnabled(!remindersEnabled) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.reminders_enabled_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        if (remindersEnabled) {
                            R.string.reminders_enabled_subtitle
                        } else {
                            R.string.reminders_disabled_subtitle
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = remindersEnabled,
                onCheckedChange = onChangeRemindersEnabled,
                modifier = Modifier.testTag("chat_reminders_enabled_switch")
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = "Тем: ${diaryState.clusterCount}" +
                        (if (diaryState.files.isNotEmpty()) " · Файлов: ${diaryState.files.size}" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = activeReadType.readAccelerationSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (diaryEnabled) {
                Spacer(Modifier.height(8.dp))
                val progress = (messagesSinceUpdate.toFloat() / autoUpdateThreshold.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { if (diaryState.isUpdating) 1f else progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = MaterialTheme.colorScheme.secondary,
                    trackColor = MaterialTheme.colorScheme.secondaryContainer
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (diaryState.isUpdating) {
                        stringResource(R.string.subtitle_updating_diary)
                    } else {
                        "До автообновления: $messagesSinceUpdate / $autoUpdateThreshold сообщ."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    OutlinedButton(
        onClick = onUpdateNow,
        enabled = diaryEnabled && canRunModelUpdate && !diaryState.isUpdating,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.action_update_diary_now),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }

    Spacer(Modifier.height(14.dp))

    var readFieldWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val readPopupWidth = if (readFieldWidthPx > 0) with(density) { readFieldWidthPx.toDp() } else null

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = "${activeReadType.title} (${activeReadType.limitLabel})",
            onValueChange = {},
            readOnly = true,
            enabled = diaryEnabled,
            label = { Text("Тип дневника") },
            supportingText = { Text(activeReadType.strategySummary) },
            trailingIcon = {
                Icon(
                    imageVector = if (readDropdownExpanded && diaryEnabled) {
                        Icons.Rounded.KeyboardArrowUp
                    } else {
                        Icons.Rounded.KeyboardArrowDown
                    },
                    contentDescription = null
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords -> readFieldWidthPx = coords.size.width }
                .testTag("read_type_dropdown"),
            shape = RoundedCornerShape(14.dp)
        )
        // Прозрачный кликабельный слой поверх readOnly OutlinedTextField для надёжного открытия StyledAnchoredPopup
        if (diaryEnabled) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(bottom = 20.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onReadDropdownExpandedChange(!readDropdownExpanded) }
            )
        }
        StyledAnchoredPopup(
            expanded = readDropdownExpanded && diaryEnabled,
            onDismissRequest = { onReadDropdownExpandedChange(false) },
            placement = PopupAnchorPlacement.BELOW_OR_ABOVE,
            exactWidth = readPopupWidth,
            minWidth = 240.dp,
            maxWidth = 420.dp,
            verticalGap = 2.dp,
            popupTestTag = "read_type_popup"
        ) {
            DiaryType.entries.forEach { type ->
                val isCurrent = type == activeReadType
                StyledPopupMenuItem(
                    selected = isCurrent,
                    leadingIcon = {
                        Icon(
                            imageVector = if (isCurrent) Icons.Rounded.Check else Icons.Outlined.Book,
                            contentDescription = null,
                            tint = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        onChangeReadType(type)
                        onReadDropdownExpandedChange(false)
                    },
                    modifier = Modifier.testTag("read_type_option_${type.id}")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = type.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = type.limitLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.End
                        )
                    }
                    Text(
                        text = type.strategySummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    val hasCustomRole = activeRolePrompt.isNotBlank()
    Surface(
        color = if (hasCustomRole) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onOpenRoleDialog)
            .testTag("chat_role_button")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Psychology,
                contentDescription = stringResource(R.string.cd_role_icon),
                tint = if (hasCustomRole) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.settings_chat_role_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (hasCustomRole) {
                        activeRolePrompt
                    } else {
                        stringResource(R.string.settings_chat_role_empty)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Outlined.Edit,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Sync,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_auto_update_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.settings_auto_update_range_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = {
                        onChangeAutoUpdateThreshold(autoUpdateThreshold - ChatViewModel.AUTO_UPDATE_STEP)
                    },
                    enabled = diaryEnabled && autoUpdateThreshold > ChatViewModel.MIN_AUTO_UPDATE_THRESHOLD,
                    modifier = Modifier.testTag("auto_update_decrement_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Remove,
                        contentDescription = "Уменьшить на 2 сообщения",
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Каждые $autoUpdateThreshold сообщ.",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (diaryEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )

                IconButton(
                    onClick = {
                        onChangeAutoUpdateThreshold(autoUpdateThreshold + ChatViewModel.AUTO_UPDATE_STEP)
                    },
                    enabled = diaryEnabled && autoUpdateThreshold < ChatViewModel.MAX_AUTO_UPDATE_THRESHOLD,
                    modifier = Modifier.testTag("auto_update_increment_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Увеличить на 2 сообщения",
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(4, 6, 16, 40).forEach { preset ->
                    FilterChip(
                        selected = autoUpdateThreshold == preset,
                        enabled = diaryEnabled,
                        onClick = { onChangeAutoUpdateThreshold(preset) },
                        label = {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "$preset",
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("auto_update_preset_$preset")
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatRolePromptDialog(
    chatTitle: String,
    initialPrompt: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var draftRole by remember(initialPrompt) { mutableStateOf(initialPrompt) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 4.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Psychology,
                        contentDescription = stringResource(R.string.cd_role_icon),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.role_dialog_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("role_prompt_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_close),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.role_dialog_subtitle, chatTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.height(14.dp))

                OutlinedTextField(
                    value = draftRole,
                    onValueChange = { next ->
                        if (next.length <= MAX_ROLE_PROMPT_CHARS) {
                            draftRole = next
                        }
                    },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.role_dialog_placeholder),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    },
                    supportingText = {
                        Text("${draftRole.trim().length} / $MAX_ROLE_PROMPT_CHARS")
                    },
                    minLines = 4,
                    maxLines = 8,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("role_prompt_input")
                )

                Spacer(Modifier.height(14.dp))

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (draftRole.isNotBlank() || initialPrompt.isNotBlank()) {
                        TextButton(
                            onClick = { draftRole = "" },
                            modifier = Modifier.testTag("role_prompt_reset_button")
                        ) {
                            Text(
                                text = stringResource(R.string.action_reset),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("role_prompt_cancel_button")
                    ) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Button(
                        onClick = { onSave(draftRole) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("role_prompt_save_button")
                    ) {
                        Text(
                            text = stringResource(R.string.action_save),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private const val MAX_ROLE_PROMPT_CHARS = 600
