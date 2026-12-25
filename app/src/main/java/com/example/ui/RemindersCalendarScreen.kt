package com.example.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AccessTime
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.RecurrenceRule
import com.example.ReminderItem
import com.example.ReminderTimeUtils
import java.util.Calendar
import java.util.TimeZone

private enum class CalendarListTab {
    SELECTED_DAY,
    UPCOMING
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemindersCalendarScreen(
    reminders: List<ReminderItem>,
    userNotice: String?,
    onNoticeShown: () -> Unit,
    onBack: () -> Unit,
    onAddReminder: (title: String, note: String, triggerAtMillis: Long, recurrence: RecurrenceRule) -> Unit,
    onUpdateReminder: (id: String, title: String, note: String, triggerAtMillis: Long, recurrence: RecurrenceRule, isEnabled: Boolean) -> Unit,
    onToggleReminder: (id: String, enabled: Boolean) -> Unit,
    onDeleteReminder: (id: String) -> Unit,
    onDeleteInactiveReminders: () -> Unit = {},
    snackbarHostState: SnackbarHostState
) {
    BackHandler(onBack = onBack)

    val lifecycleOwner = LocalLifecycleOwner.current
    var tz by remember { mutableStateOf(TimeZone.getDefault()) }
    var todayCal by remember { mutableStateOf(Calendar.getInstance(tz)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val freshTz = TimeZone.getDefault()
                tz = freshTz
                todayCal = Calendar.getInstance(freshTz)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val todayYear = todayCal.get(Calendar.YEAR)
    val todayMonth = todayCal.get(Calendar.MONTH)
    val todayDay = todayCal.get(Calendar.DAY_OF_MONTH)

    var visibleYear by rememberSaveable { mutableIntStateOf(todayYear) }
    var visibleMonth by rememberSaveable { mutableIntStateOf(todayMonth) }
    var selectedYear by rememberSaveable { mutableIntStateOf(todayYear) }
    var selectedMonth by rememberSaveable { mutableIntStateOf(todayMonth) }
    var selectedDay by rememberSaveable { mutableIntStateOf(todayDay) }
    var activeTab by rememberSaveable { mutableStateOf(CalendarListTab.SELECTED_DAY) }

    var showEditorDialog by rememberSaveable { mutableStateOf(false) }
    var editingReminderId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteCandidateId by rememberSaveable { mutableStateOf<String?>(null) }
    var showDeleteInactiveDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(userNotice) {
        if (!userNotice.isNullOrBlank()) {
            snackbarHostState.showSnackbar(userNotice)
            onNoticeShown()
        }
    }

    val editingReminder = editingReminderId?.let { id -> reminders.firstOrNull { it.id == id } }
    val deleteCandidate = deleteCandidateId?.let { id -> reminders.firstOrNull { it.id == id } }

    val dayReminders = remember(reminders, selectedYear, selectedMonth, selectedDay) {
        reminders
            .filter { ReminderTimeUtils.occursOnDay(it, selectedYear, selectedMonth, selectedDay, tz) }
            .sortedBy { it.triggerAtMillis }
    }
    val upcomingReminders = remember(reminders) {
        val now = System.currentTimeMillis()
        reminders
            .filter { it.recurrence != RecurrenceRule.ONCE || it.triggerAtMillis >= now - 86_400_000L || it.isEnabled }
            .sortedWith(compareByDescending<ReminderItem> { it.isEnabled }.thenBy { it.triggerAtMillis })
    }
    val inactiveCount = remember(reminders) { reminders.count { !it.isEnabled } }
    val displayedList = if (activeTab == CalendarListTab.SELECTED_DAY) dayReminders else upcomingReminders

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
        ),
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
                            modifier = Modifier.testTag("calendar_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.cd_back)
                            )
                        }
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.calendar_title),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    editingReminderId = null
                    showEditorDialog = true
                },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("calendar_add_fab")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.cd_add_reminder)
                )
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
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 88.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "month_calendar_card") {
                    MonthCalendarCard(
                        year = visibleYear,
                        monthZeroBased = visibleMonth,
                        todayYear = todayYear,
                        todayMonth = todayMonth,
                        todayDay = todayDay,
                        selectedYear = selectedYear,
                        selectedMonth = selectedMonth,
                        selectedDay = selectedDay,
                        reminders = reminders,
                        timeZone = tz,
                        onPrevMonth = {
                            if (visibleMonth == 0) {
                                visibleMonth = 11
                                visibleYear -= 1
                            } else {
                                visibleMonth -= 1
                            }
                        },
                        onNextMonth = {
                            if (visibleMonth == 11) {
                                visibleMonth = 0
                                visibleYear += 1
                            } else {
                                visibleMonth += 1
                            }
                        },
                        onSelectDay = { d ->
                            selectedYear = visibleYear
                            selectedMonth = visibleMonth
                            selectedDay = d
                            activeTab = CalendarListTab.SELECTED_DAY
                        }
                    )
                }

                item(key = "tab_selector") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val daySelected = activeTab == CalendarListTab.SELECTED_DAY
                        val upcomingSelected = activeTab == CalendarListTab.UPCOMING
                        CalendarTabButton(
                            label = stringResource(R.string.calendar_tab_selected_day),
                            count = dayReminders.size,
                            selected = daySelected,
                            onClick = { activeTab = CalendarListTab.SELECTED_DAY },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("calendar_tab_day")
                        )
                        CalendarTabButton(
                            label = stringResource(R.string.calendar_tab_upcoming),
                            count = upcomingReminders.size,
                            selected = upcomingSelected,
                            onClick = { activeTab = CalendarListTab.UPCOMING },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("calendar_tab_upcoming")
                        )
                    }
                }

                if (activeTab == CalendarListTab.SELECTED_DAY) {
                    item(key = "selected_day_header") {
                        Text(
                            text = ReminderTimeUtils.formatDayHeader(selectedYear, selectedMonth, selectedDay, tz),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }

                item(key = "delete_inactive_bar") {
                    DeleteInactiveButton(
                        inactiveCount = inactiveCount,
                        onClick = { showDeleteInactiveDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (displayedList.isEmpty()) {
                    item(key = "empty_reminders_card") {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CalendarMonth,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(32.dp)
                                )
                                Text(
                                    text = stringResource(
                                        if (activeTab == CalendarListTab.SELECTED_DAY) {
                                            R.string.calendar_empty_day
                                        } else {
                                            R.string.calendar_empty_upcoming
                                        }
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = stringResource(R.string.calendar_empty_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                } else {
                    items(
                        items = displayedList,
                        key = { it.id }
                    ) { item ->
                        ReminderCard(
                            item = item,
                            showFullDate = activeTab == CalendarListTab.UPCOMING,
                            timeZone = tz,
                            onToggle = { enabled -> onToggleReminder(item.id, enabled) },
                            onEdit = {
                                editingReminderId = item.id
                                showEditorDialog = true
                            },
                            onDelete = { deleteCandidateId = item.id }
                        )
                    }
                }
            }
        }
    }

    if (showEditorDialog) {
        val defaultTrigger = remember(editingReminder, selectedYear, selectedMonth, selectedDay) {
            editingReminder?.triggerAtMillis ?: run {
                val baseMs = ReminderTimeUtils.localDateTimeToEpochMillis(
                    year = selectedYear,
                    monthOneBased = selectedMonth + 1,
                    dayOfMonth = selectedDay,
                    hour = 9,
                    minute = 30,
                    timeZone = tz
                )
                if (baseMs <= System.currentTimeMillis()) {
                    ReminderTimeUtils.computeNextTriggerMillis(
                        baseMillis = baseMs,
                        recurrence = RecurrenceRule.DAILY,
                        afterMillis = System.currentTimeMillis(),
                        timeZone = tz
                    ) ?: baseMs
                } else {
                    baseMs
                }
            }
        }
        ReminderEditorDialog(
            existing = editingReminder,
            initialTriggerMillis = defaultTrigger,
            timeZone = tz,
            onDismiss = {
                showEditorDialog = false
                editingReminderId = null
            },
            onSave = { title, note, triggerMs, recurrence ->
                val target = editingReminder
                if (target == null) {
                    onAddReminder(title, note, triggerMs, recurrence)
                } else {
                    onUpdateReminder(target.id, title, note, triggerMs, recurrence, target.isEnabled)
                }
                showEditorDialog = false
                editingReminderId = null
            }
        )
    }

    deleteCandidate?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteCandidateId = null },
            title = {
                Text(
                    text = stringResource(R.string.calendar_delete_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.calendar_delete_body, target.title),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteReminder(target.id)
                        deleteCandidateId = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_delete_reminder_button")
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
                TextButton(onClick = { deleteCandidateId = null }) {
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

    if (showDeleteInactiveDialog && inactiveCount > 0) {
        AlertDialog(
            onDismissRequest = { showDeleteInactiveDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.calendar_delete_inactive_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.calendar_delete_inactive_body, inactiveCount),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteInactiveReminders()
                        showDeleteInactiveDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_delete_inactive_button")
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
                TextButton(onClick = { showDeleteInactiveDialog = false }) {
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
private fun DeleteInactiveButton(
    inactiveCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isEnabled = inactiveCount > 0
    val containerColor = if (isEnabled) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val borderColor = if (isEnabled) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val iconColor = if (isEnabled) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    val labelColor = if (isEnabled) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    }
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(width = 1.dp, color = borderColor),
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = isEnabled, onClick = onClick)
            .testTag("calendar_delete_inactive_button")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.DeleteSweep,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.calendar_delete_inactive_button),
                style = MaterialTheme.typography.labelLarge,
                color = labelColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(8.dp))
            Surface(
                color = if (isEnabled) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                shape = CircleShape
            ) {
                Text(
                    text = inactiveCount.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = iconColor,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun CalendarTabButton(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (count > 0) {
                Spacer(Modifier.width(6.dp))
                Surface(
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    shape = CircleShape
                ) {
                    Text(
                        text = count.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthCalendarCard(
    year: Int,
    monthZeroBased: Int,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    selectedYear: Int,
    selectedMonth: Int,
    selectedDay: Int,
    reminders: List<ReminderItem>,
    timeZone: TimeZone,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDay: (Int) -> Unit
) {
    val firstOfMonth = remember(year, monthZeroBased) {
        Calendar.getInstance(timeZone).apply {
            clear()
            set(year, monthZeroBased, 1, 12, 0, 0)
        }
    }
    val daysInMonth = firstOfMonth.getActualMaximum(Calendar.DAY_OF_MONTH)
    // Понедельник = 0, ..., Воскресенье = 6
    val leadingEmptyCells = (firstOfMonth.get(Calendar.DAY_OF_WEEK) + 5) % 7
    val totalCells = leadingEmptyCells + daysInMonth
    val rows = (totalCells + 6) / 7
    val daysWithReminders = remember(reminders, year, monthZeroBased, daysInMonth) {
        (1..daysInMonth).filter { d ->
            reminders.any { ReminderTimeUtils.occursOnDay(it, year, monthZeroBased, d, timeZone) }
        }.toSet()
    }
    val weekHeaders = remember { listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс") }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onPrevMonth,
                    modifier = Modifier.testTag("calendar_prev_month")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.cd_prev_month)
                    )
                }
                Text(
                    text = ReminderTimeUtils.formatMonthYear(year, monthZeroBased, timeZone),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(
                    onClick = onNextMonth,
                    modifier = Modifier.testTag("calendar_next_month")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.cd_next_month)
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            Row(modifier = Modifier.fillMaxWidth()) {
                weekHeaders.forEach { dayName ->
                    Text(
                        text = dayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            for (r in 0 until rows) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    for (c in 0 until 7) {
                        val cellIndex = r * 7 + c
                        val dayNum = cellIndex - leadingEmptyCells + 1
                        if (dayNum in 1..daysInMonth) {
                            val isSelected = year == selectedYear && monthZeroBased == selectedMonth && dayNum == selectedDay
                            val isToday = year == todayYear && monthZeroBased == todayMonth && dayNum == todayDay
                            val hasReminder = dayNum in daysWithReminders

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectDay(dayNum) },
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0f)
                                    },
                                    shape = CircleShape,
                                    border = if (!isSelected && isToday) {
                                        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                    } else {
                                        null
                                    },
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Text(
                                                text = dayNum.toString(),
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontWeight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Normal
                                                ),
                                                color = when {
                                                    isSelected -> MaterialTheme.colorScheme.onPrimary
                                                    isToday -> MaterialTheme.colorScheme.primary
                                                    else -> MaterialTheme.colorScheme.onSurface
                                                },
                                                maxLines = 1
                                            )
                                            if (hasReminder) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(5.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            if (isSelected) {
                                                                MaterialTheme.colorScheme.onPrimary
                                                            } else {
                                                                MaterialTheme.colorScheme.secondary
                                                            }
                                                        )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            Spacer(modifier = Modifier.weight(1f).heightIn(min = 48.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReminderCard(
    item: ReminderItem,
    showFullDate: Boolean,
    timeZone: TimeZone,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val contentAlpha = if (item.isEnabled) 1f else 0.58f
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("reminder_item_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)
                .alpha(contentAlpha)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AccessTime,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (showFullDate) {
                                ReminderTimeUtils.formatShortDateTime(item.triggerAtMillis, timeZone)
                            } else {
                                ReminderTimeUtils.formatTimeOnly(item.triggerAtMillis, timeZone)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                if (item.recurrence != RecurrenceRule.ONCE) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Repeat,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = item.recurrenceBadge(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Switch(
                    checked = item.isEnabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("reminder_toggle_switch")
                )
            }

            Spacer(Modifier.height(6.dp))

            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(end = 6.dp)
            )
            if (item.note.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = item.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 6.dp)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("reminder_edit_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = stringResource(R.string.cd_edit_reminder),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("reminder_delete_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_reminder),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReminderEditorDialog(
    existing: ReminderItem?,
    initialTriggerMillis: Long,
    timeZone: TimeZone,
    onDismiss: () -> Unit,
    onSave: (title: String, note: String, triggerAtMillis: Long, recurrence: RecurrenceRule) -> Unit
) {
    val context = LocalContext.current
    val initialParts = remember(initialTriggerMillis, timeZone) {
        ReminderTimeUtils.toLocalDateTimeParts(initialTriggerMillis, timeZone)
    }
    var title by rememberSaveable { mutableStateOf(existing?.title.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(existing?.note.orEmpty()) }
    var year by rememberSaveable { mutableIntStateOf(initialParts.year) }
    var month by rememberSaveable { mutableIntStateOf(initialParts.monthZeroBased) }
    var day by rememberSaveable { mutableIntStateOf(initialParts.dayOfMonth) }
    var hour by rememberSaveable { mutableIntStateOf(initialParts.hour) }
    var minute by rememberSaveable { mutableIntStateOf(initialParts.minute) }
    var recurrence by rememberSaveable { mutableStateOf(existing?.recurrence ?: RecurrenceRule.ONCE) }

    val triggerMillis = remember(year, month, day, hour, minute, timeZone) {
        ReminderTimeUtils.localDateTimeToEpochMillis(
            year = year,
            monthOneBased = month + 1,
            dayOfMonth = day,
            hour = hour,
            minute = minute,
            timeZone = timeZone
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (existing == null) R.string.calendar_add_reminder else R.string.calendar_edit_reminder
                ),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.calendar_field_title)) },
                    placeholder = { Text(stringResource(R.string.calendar_field_title_placeholder)) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("reminder_editor_title_input")
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text(stringResource(R.string.calendar_field_note)) },
                    placeholder = { Text(stringResource(R.string.calendar_field_note_placeholder)) },
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("reminder_editor_note_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            DatePickerDialog(
                                context,
                                { _, y, m, d ->
                                    year = y
                                    month = m
                                    day = d
                                },
                                year,
                                month,
                                day
                            ).show()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("reminder_editor_date_button")
                    ) {
                        Text(
                            text = String.format(java.util.Locale.US, "%02d.%02d.%04d", day, month + 1, year),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, min ->
                                    hour = h
                                    minute = min
                                },
                                hour,
                                minute,
                                true
                            ).show()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(0.75f)
                            .heightIn(min = 48.dp)
                            .testTag("reminder_editor_time_button")
                    ) {
                        Text(
                            text = String.format(java.util.Locale.US, "%02d:%02d", hour, minute),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.calendar_field_recurrence),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    RecurrenceRule.selectablePresets.forEach { preset ->
                        FilterChip(
                            selected = recurrence == preset,
                            onClick = { recurrence = preset },
                            label = {
                                Text(
                                    text = preset.labelRu,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isNotBlank()) {
                        onSave(title.trim(), note.trim(), triggerMillis, recurrence)
                    }
                },
                enabled = title.isNotBlank(),
                modifier = Modifier.testTag("reminder_editor_save_button")
            ) {
                Text(
                    text = stringResource(R.string.action_save),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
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

