package com.example

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemindersTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcMillis(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance(utc).apply {
            clear()
            set(year, monthZeroBased, day, hour, minute, 0)
        }.timeInMillis
    }

    private fun createTempDir(): File = Files.createTempDirectory("reminders_test_").toFile()

    @Test
    fun `sanitizer strips complete reminder_action tag in streaming and final modes`() {
        val raw = "Хорошо, поставлю напоминание!\n" +
            """<reminder_action>{"action":"create","datetime":"2026-12-25T09:30","title":"Позвонить врачу","note":"Уточнить результаты","recurrence":"ONCE"}</reminder_action>"""

        val streamResult = ResponseSanitizer.splitThinkingAndAnswer(raw, isStreaming = true)
        val finalResult = ResponseSanitizer.splitThinkingAndAnswer(raw, isStreaming = false)

        assertFalse(streamResult.answerText.contains("reminder_action"))
        assertFalse(streamResult.answerText.contains("Позвонить врачу"))
        assertEquals("Хорошо, поставлю напоминание!", finalResult.answerText)
    }

    @Test
    fun `sanitizer strips unclosed and partial reminder_action tags during streaming`() {
        val partials = listOf(
            "Поставил!<rem",
            "Поставил!<reminder_",
            "Поставил!<reminder_action",
            """Поставил!<reminder_action>{"action":"create","title":"Спорт"""",
            """Поставил!<reminder_action>{"action":"create"}</reminder_ac"""
        )
        for (p in partials) {
            val cleaned = ResponseSanitizer.sanitizeAssistantOutput(p, isStreaming = true)
            assertEquals("Failed for partial='$p'", "Поставил!", cleaned.trimEnd())
            assertFalse("Leaked tag for partial='$p'", cleaned.contains("<"))
        }

        val brokenFinal = """Ок!<reminder_action>{"action":"create","title":"Без закрытия"""
        assertEquals("Ок!", ResponseSanitizer.sanitizeAssistantOutput(brokenFinal, isStreaming = false))
    }

    @Test
    fun `extractReminderActionPayloads ignores draft tags inside thought block`() {
        val raw = """<thought>Черновик: <reminder_action>{"action":"create","datetime":"2026-12-25T08:00","title":"Черновик"}</reminder_action></thought>""" +
            "Готово!" +
            """<reminder_action>{"action":"create","datetime":"2026-12-25T09:30","title":"Итог","recurrence":"DAILY"}</reminder_action>"""

        val payloads = ResponseSanitizer.extractReminderActionPayloads(raw)
        assertEquals(1, payloads.size)
        assertTrue(payloads[0].contains("Итог"))
        assertFalse(payloads[0].contains("Черновик"))
    }

    @Test
    fun `parser applies create update and delete safely and skips malformed json and past once`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val scheduled = mutableListOf<String>()
            val cancelled = mutableListOf<String>()
            val now = utcMillis(2026, Calendar.DECEMBER, 24, 12, 0)

            val createRaw = "Готово " +
                """<reminder_action>{"action":"create","datetime":"2026-12-25T09:30","title":"Позвонить врачу","note":"Уточнить анализы","recurrence":"ONCE"}</reminder_action>"""
            val createRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = createRaw,
                sourceChatId = "chat-1",
                repository = repo,
                onSchedule = { scheduled.add(it.id) },
                onCancelSchedule = { cancelled.add(it) },
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, createRes.appliedCount)
            assertEquals(0, createRes.skippedCount)
            assertEquals("Напоминание добавлено: 25.12 09:30", createRes.summaryNotice)
            assertEquals(1, scheduled.size)

            val created = repo.getAll().single()
            assertEquals("Позвонить врачу", created.title)
            assertEquals("Уточнить анализы", created.note)
            assertEquals("chat-1", created.sourceChatId)

            // Malformed JSON + invalid date + past ONCE must all skip safely without crashing
            val badRaw = """
                <reminder_action>{not valid json</reminder_action>
                <reminder_action>{"action":"create","datetime":"2026-13-45T25:99","title":"Битая дата"}</reminder_action>
                <reminder_action>{"action":"create","datetime":"2026-12-20T09:00","title":"В прошлом","recurrence":"ONCE"}</reminder_action>
            """.trimIndent()
            val badRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = badRaw,
                sourceChatId = "chat-1",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(0, badRes.appliedCount)
            assertEquals(3, badRes.skippedCount)
            assertEquals(1, repo.getAll().size)

            // Update existing by matchTitle
            val updateRaw = """<reminder_action>{"action":"update","matchTitle":"Позвонить врачу","datetime":"2026-12-26T10:15","recurrence":"WEEKLY"}</reminder_action>"""
            val updateRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = updateRaw,
                sourceChatId = "chat-2",
                repository = repo,
                onSchedule = { scheduled.add(it.id) },
                onCancelSchedule = { cancelled.add(it) },
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, updateRes.appliedCount)
            val updated = repo.getAll().single()
            assertEquals(RecurrenceRule.WEEKLY, updated.recurrence)
            assertEquals(utcMillis(2026, Calendar.DECEMBER, 26, 10, 15), updated.triggerAtMillis)

            // Delete by id
            val deleteRaw = """<reminder_action>{"action":"delete","id":"${updated.id}"}</reminder_action>"""
            val deleteRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = deleteRaw,
                sourceChatId = "chat-2",
                repository = repo,
                onSchedule = { scheduled.add(it.id) },
                onCancelSchedule = { cancelled.add(it) },
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, deleteRes.appliedCount)
            assertTrue(cancelled.contains(updated.id))
            assertTrue(repo.getAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `computeNextTriggerMillis handles daily weekly monthly yearly and once correctly`() {
        val now = utcMillis(2026, Calendar.DECEMBER, 24, 12, 0)

        // ONCE in past -> null
        assertNull(
            ReminderTimeUtils.computeNextTriggerMillis(
                baseMillis = utcMillis(2026, Calendar.DECEMBER, 24, 11, 59),
                recurrence = RecurrenceRule.ONCE,
                afterMillis = now,
                timeZone = utc
            )
        )

        // DAILY
        val dailyNext = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = utcMillis(2026, Calendar.DECEMBER, 22, 9, 0),
            recurrence = RecurrenceRule.DAILY,
            afterMillis = now,
            timeZone = utc
        )
        assertEquals(utcMillis(2026, Calendar.DECEMBER, 25, 9, 0), dailyNext)

        // WEEKLY
        val weeklyNext = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = utcMillis(2026, Calendar.DECEMBER, 18, 18, 0),
            recurrence = RecurrenceRule.WEEKLY,
            afterMillis = now,
            timeZone = utc
        )
        assertEquals(utcMillis(2026, Calendar.DECEMBER, 25, 18, 0), weeklyNext)

        // MONTHLY preserving anchor day 31 (Jan 31 -> Feb 28 -> Mar 31)
        val jan31 = utcMillis(2026, Calendar.JANUARY, 31, 10, 0)
        val febNext = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = jan31,
            recurrence = RecurrenceRule.MONTHLY,
            afterMillis = utcMillis(2026, Calendar.JANUARY, 31, 10, 5),
            timeZone = utc
        )
        assertEquals(utcMillis(2026, Calendar.FEBRUARY, 28, 10, 0), febNext)

        val marNext = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = jan31,
            recurrence = RecurrenceRule.MONTHLY,
            afterMillis = utcMillis(2026, Calendar.FEBRUARY, 28, 10, 5),
            timeZone = utc
        )
        assertEquals(utcMillis(2026, Calendar.MARCH, 31, 10, 0), marNext)

        // YEARLY
        val yearlyNext = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = utcMillis(2025, Calendar.DECEMBER, 20, 8, 30),
            recurrence = RecurrenceRule.YEARLY,
            afterMillis = now,
            timeZone = utc
        )
        assertEquals(utcMillis(2027, Calendar.DECEMBER, 20, 8, 30), yearlyNext)
    }

    @Test
    fun `normal chat prompts never trigger ReminderRepository read`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val normalPrompts = listOf(
                "Привет, как дела?",
                "Объясни разницу между Flow и LiveData в Kotlin",
                "Переведи этот абзац на английский язык",
                "Напиши рецепт борща",
                "Напомни завтра в 9:30 позвонить врачу"
            )
            for (prompt in normalPrompts) {
                val shouldRead = ReminderIntentRouter.shouldReadReminders(prompt)
                assertFalse("Should NOT read reminders for '$prompt'", shouldRead)
                if (shouldRead) {
                    repo.formatForPrompt()
                }
            }
            assertEquals(0L, repo.getReadCount())

            val calendarPrompts = listOf(
                "Какие у меня планы на завтра?",
                "Покажи мои напоминания",
                "Что запланировано на неделю?",
                "Проверь расписание на сегодня",
                "Свободен ли я завтра?",
                "What are my reminders for tomorrow?"
            )
            for (prompt in calendarPrompts) {
                assertTrue("SHOULD read reminders for '$prompt'", ReminderIntentRouter.shouldReadReminders(prompt))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `repository recovers from corrupted primary json using backup file`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val item1 = ReminderItem(
                id = "r-1",
                title = "Первое",
                triggerAtMillis = utcMillis(2026, Calendar.DECEMBER, 25, 9, 0)
            )
            val item2 = ReminderItem(
                id = "r-2",
                title = "Второе",
                triggerAtMillis = utcMillis(2026, Calendar.DECEMBER, 26, 10, 0)
            )
            repo.add(item1)
            repo.add(item2) // создаёт backup с item1

            File(dir, ReminderRepository.FILE_NAME).writeText("{corrupted-json", Charsets.UTF_8)
            val freshRepo = ReminderRepository(dir)
            val recovered = freshRepo.getAll()
            assertNotNull(recovered)
            assertEquals(1, recovered.size)
            assertEquals("Первое", recovered.first().title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `occursOnDay matches single and recurring reminders`() {
        val start = utcMillis(2026, Calendar.DECEMBER, 20, 9, 0)
        val weekly = ReminderItem(
            id = "w-1",
            title = "Спортзал",
            triggerAtMillis = start,
            recurrence = RecurrenceRule.WEEKLY,
            isEnabled = true
        )
        assertTrue(ReminderTimeUtils.occursOnDay(weekly, 2026, Calendar.DECEMBER, 20, utc))
        assertTrue(ReminderTimeUtils.occursOnDay(weekly, 2026, Calendar.DECEMBER, 27, utc))
        assertFalse(ReminderTimeUtils.occursOnDay(weekly, 2026, Calendar.DECEMBER, 21, utc))
        assertFalse(ReminderTimeUtils.occursOnDay(weekly, 2026, Calendar.DECEMBER, 13, utc))
    }

    @Test
    fun `fallback parser handles single quotes smart quotes code fence trailing comma and unclosed tag`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val now = utcMillis(2026, Calendar.DECEMBER, 24, 12, 0)
            val trickyRaw = "Поставил напоминание!\n" +
                """<reminder_action>```json
{'action': 'create', 'datetime': '2026-12-25T14:00', 'title': 'Созвон', 'note': 'Команда', 'recurrence': 'DAILY',}
```"""

            val clean = ResponseSanitizer.sanitizeAssistantOutput(trickyRaw, isStreaming = false)
            assertEquals("Поставил напоминание!", clean)

            val res = ReminderActionParser.applyFromRawResponse(
                rawResponseText = trickyRaw,
                sourceChatId = "chat-fallback",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertTrue(res.reminderTagFound)
            assertEquals(1, res.appliedCount)
            assertEquals(0, res.skippedCount)
            val saved = repo.getAll().single()
            assertEquals("Созвон", saved.title)
            assertEquals("Команда", saved.note)
            assertEquals(RecurrenceRule.DAILY, saved.recurrence)

            // Unclosed tag with empty/broken payload reports reminderTagFound=true and skip reason safely
            val brokenOnlyTag = """Ок<reminder_action>{"action":"create","""
            val brokenRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = brokenOnlyTag,
                sourceChatId = "chat-fallback",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertTrue(brokenRes.reminderTagFound)
            assertEquals(0, brokenRes.appliedCount)
            assertEquals(1, brokenRes.skippedCount)
            assertTrue(brokenRes.skipReasons.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `intentMatched triggers dynamic date and anti-refusal instruction without reading ReminderRepository`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            val diaryStorage = DiaryStorage(context)
            val repo = ReminderRepository(dir)

            val createPrompts = listOf(
                "Напомни завтра в 9:30 позвонить врачу",
                "Поставь напоминание на пятницу",
                "Запланируй встречу на понедельник",
                "Каждый день в 8:00 пить воду",
                "Раз в неделю проверять почту",
                "Нужно напомнить маме про билеты",
                "Remind me tomorrow at 10:00"
            )
            for (p in createPrompts) {
                assertTrue("Expected intentMatched=true for '$p'", ReminderIntentRouter.shouldInjectReminderInstructions(p))
                assertFalse("Expected shouldReadReminders=false for '$p'", ReminderIntentRouter.shouldReadReminders(p))
            }
            assertEquals(0L, repo.getReadCount())

            // Static system prompt for normal chat contains current date/time/tz ONLY (no <reminder_action> churn)
            val normalPrompt = "Объясни, как работает Garbage Collector в JVM"
            assertFalse(ReminderIntentRouter.shouldInjectReminderInstructions(normalPrompt))
            val formattedNow = ReminderTimeUtils.formatSystemPromptDateTime(
                utcMillis(2026, Calendar.DECEMBER, 23, 14, 35),
                utc
            )
            assertEquals("2026-12-23 14:35 (ср, UTC+00:00)", formattedNow)
            val normalSys = diaryStorage.buildChatSystemInstruction(
                currentDateTimePrompt = formattedNow,
                includeReminderInstructions = false
            )
            assertTrue(normalSys.contains("Сейчас: 2026-12-23 14:35 (ср, UTC+00:00)."))
            assertFalse(normalSys.contains("<reminder_action>"))
            assertFalse(normalSys.contains(DiaryStorage.REMINDER_ACTION_MARKER))

            // Dynamic system prompt on matched intent contains exact date + tz + anti-refusal instruction
            val reminderSys = diaryStorage.buildChatSystemInstruction(
                rolePrompt = "Очень подробная роль пользователя. ".repeat(60),
                currentDateTimePrompt = formattedNow,
                includeReminderInstructions = true
            )
            assertTrue(reminderSys.contains("Сейчас: 2026-12-23 14:35 (ср, UTC+00:00)."))
            assertTrue(reminderSys.contains(DiaryStorage.REMINDER_ACTION_MARKER))
            assertTrue(reminderSys.contains("<reminder_action>"))

            // PromptBudgetAllocator preserves BOTH date line and reminder instruction suffix when rolePrompt overflows budget
            val allocated = PromptBudgetAllocator.allocateDirectChat(
                systemInstruction = reminderSys,
                memoryText = "",
                recentMessages = emptyList(),
                newUserMessage = "Напомни завтра в 9:00 купить молоко"
            )
            assertTrue(allocated.systemInstruction.contains("Сейчас: 2026-12-23 14:35 (ср, UTC+00:00)."))
            assertTrue(allocated.systemInstruction.contains(DiaryStorage.REMINDER_ACTION_MARKER))
            assertTrue(allocated.systemInstruction.contains("<reminder_action>"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `chat final completion never invokes cancelGeneration and restores GPU per-char streaming`(): Unit = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val diaryStorage = DiaryStorage(context)
        var cancelCalls = 0
        var seenRole: LlmTaskRole? = null

        val rawWithTag = "Поставил!<reminder_action>{\"action\":\"create\",\"datetime\":\"2026-12-25T09:00\",\"title\":\"Вода\",\"recurrence\":\"DAILY\"}</reminder_action>"
        val fakeEngine = object : LocalLlmEngine {
            override fun isReady(): Boolean = true
            override fun cancelGeneration() {
                cancelCalls++
            }
            override fun selectModelForTask(role: LlmTaskRole): String? = "fake.litertlm"
            override suspend fun generateForTask(
                role: LlmTaskRole,
                systemInstruction: String,
                userMessage: String,
                temperature: Double,
                topK: Int,
                topP: Double,
                maxOutputTokens: Int?,
                forceRecreateSession: Boolean,
                onPartialText: suspend (String) -> Unit
            ): Result<LocalLlmManager.LlmGenerationResult> {
                seenRole = role
                return Result.success(
                    LocalLlmManager.LlmGenerationResult(
                        text = "Ок!",
                        metrics = LocalLlmManager.LlmMetrics(10L, 100L, 20.0, 2),
                        wasCancelled = false,
                        rawOutput = rawWithTag
                    )
                )
            }
            override suspend fun generateCallForTask(
                role: LlmTaskRole,
                systemInstruction: String,
                userMessage: String,
                temperature: Double,
                topK: Int,
                topP: Double,
                maxOutputTokens: Int?,
                forceRecreateSession: Boolean,
                onPartialText: suspend (String) -> Unit
            ): LlmCallResult {
                seenRole = role
                // Имитируем реальный LocalLlmManager: text уже очищен, а rawOutput хранит полный вывод модели
                return LlmCallResult.Success(
                    text = "Поставил!",
                    finishReason = "stop",
                    metrics = LocalLlmManager.LlmMetrics(15L, 120L, 25.0, 8),
                    rawLength = rawWithTag.length,
                    rawOutput = rawWithTag
                )
            }
        }

        val runner = SafeDocumentRunner(diaryStorage, fakeEngine)
        val result = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(
                currentDateTimePrompt = "2026-12-23 14:35 (ср)"
            ),
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Напомни каждый день в 9 пить воду"
        )
        assertTrue(result.isSuccess)
        assertEquals(LlmTaskRole.CHAT_FINAL, seenRole)
        assertEquals(0, cancelCalls)
        val runRes = result.getOrThrow()
        assertEquals("Поставил!", runRes.text)
        assertEquals(rawWithTag, runRes.rawText)
        assertEquals(rawWithTag.length, runRes.rawLength)
        assertTrue(ResponseSanitizer.hasReminderActionTag(runRes.rawText))

        // BEAUTIFUL позволяет посимвольный вывод (0L) и на GPU, и на CPU; BALANCED — 2000ms; FULL / non-UI — null
        assertEquals(
            0L,
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = true,
                renderMode = StreamRenderMode.BEAUTIFUL,
                actualBackend = "GPU"
            )
        )
        assertEquals(
            0L,
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = true,
                renderMode = StreamRenderMode.BEAUTIFUL,
                actualBackend = "CPU"
            )
        )
        assertEquals(
            StreamingUiBuffer.STREAM_UI_FLUSH_INTERVAL_MS,
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = true,
                renderMode = StreamRenderMode.BALANCED,
                actualBackend = "GPU"
            )
        )
        assertEquals(
            StreamingUiBuffer.STREAM_UI_FLUSH_INTERVAL_MS,
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = true,
                renderMode = StreamRenderMode.BALANCED,
                actualBackend = "CPU"
            )
        )
        assertNull(
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = true,
                renderMode = StreamRenderMode.FULL,
                actualBackend = "GPU"
            )
        )
        assertNull(
            LocalLlmManager.resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = false,
                renderMode = StreamRenderMode.BEAUTIFUL,
                actualBackend = "GPU"
            )
        )
    }

    @Test
    fun `parser supports spaced tags fenced json bare json lowercase recurrence and explicit skip codes`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val now = utcMillis(2026, Calendar.DECEMBER, 24, 12, 0)

            // 1) Tag with spaces, newlines, mixed case, DOT_MATCHES_ALL, lowercase recurrence
            val spacedRaw = "Хорошо!\n< REMINDER_ACTION \n>{\n  \"action\": \"create\",\n  \"datetime\": \"2026-12-25T10:00\",\n  \"title\": \"Зарядка\",\n  \"recurrence\": \"daily\"\n}</ reminder_action >"
            val spacedRes = ReminderActionParser.applyFromRawResponse(spacedRaw, "c1", repo, nowMillis = now, timeZone = utc)
            assertTrue(spacedRes.reminderTagFound)
            assertEquals(1, spacedRes.appliedCount)
            assertEquals(RecurrenceRule.DAILY, repo.getAll().last().recurrence)

            // 2) Fenced JSON block without <reminder_action>
            val fencedRaw = "Готово:\n```json\n{'action': 'create', 'datetime': '2026-12-26T11:30', 'title': 'Оплата интернета', 'recurrence': 'monthly',}\n```"
            val fencedRes = ReminderActionParser.applyFromRawResponse(fencedRaw, "c1", repo, nowMillis = now, timeZone = utc)
            assertTrue(fencedRes.reminderTagFound)
            assertEquals(1, fencedRes.appliedCount)
            assertEquals("Оплата интернета", repo.getAll().last().title)
            assertEquals(RecurrenceRule.MONTHLY, repo.getAll().last().recurrence)

            // 3) Bare JSON object without tags or fences
            val bareRaw = "Записал для тебя: {\"action\":\"create\",\"datetime\":\"2026-12-27T08:15\",\"title\":\"Полить цветы\",\"recurrence\":\"weekly\"}"
            val bareRes = ReminderActionParser.applyFromRawResponse(bareRaw, "c1", repo, nowMillis = now, timeZone = utc)
            assertTrue(bareRes.reminderTagFound)
            assertEquals(1, bareRes.appliedCount)
            assertEquals("Полить цветы", repo.getAll().last().title)
            assertEquals(RecurrenceRule.WEEKLY, repo.getAll().last().recurrence)

            // 4) Explicit skip reason codes: bad_json, invalid_date, past_time, unclosed_tag
            val badJsonRes = ReminderActionParser.applyFromRawResponse("<reminder_action>{oops}</reminder_action>", "c1", repo, nowMillis = now, timeZone = utc)
            assertEquals(1, badJsonRes.skippedCount)
            assertTrue(badJsonRes.skipReasons.single().startsWith("bad_json"))

            val invalidDateRes = ReminderActionParser.applyFromRawResponse("""<reminder_action>{"action":"create","datetime":"not-a-date","title":"X"}</reminder_action>""", "c1", repo, nowMillis = now, timeZone = utc)
            assertEquals(1, invalidDateRes.skippedCount)
            assertTrue(invalidDateRes.skipReasons.single().startsWith("invalid_date"))

            val pastTimeRes = ReminderActionParser.applyFromRawResponse("""<reminder_action>{"action":"create","datetime":"2026-12-20T09:00","title":"Past","recurrence":"once"}</reminder_action>""", "c1", repo, nowMillis = now, timeZone = utc)
            assertEquals(1, pastTimeRes.skippedCount)
            assertTrue(pastTimeRes.skipReasons.single().startsWith("past_time"))

            val unclosedRes = ReminderActionParser.applyFromRawResponse("""Ок<reminder_action>{"action":"create","title":"Обрезан""", "c1", repo, nowMillis = now, timeZone = utc)
            assertTrue(unclosedRes.reminderTagFound)
            assertEquals(1, unclosedRes.skippedCount)
            assertTrue(unclosedRes.skipReasons.single().startsWith("unclosed_tag"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `expanded intent triggers match indirect calendar phrases and raw preview caps length safely`() {
        val indirectPrompts = listOf(
            "Запиши в календарь встречу с Аней",
            "Поставь на завтра созвон в 15:00",
            "Помоги не дать забыть про ключи",
            "Отметь в расписании тренировку",
            "Чтобы я не забыл купить хлеб",
            "Don't let me forget to call Alex"
        )
        for (p in indirectPrompts) {
            assertTrue("Expected intentMatched=true for '$p'", ReminderIntentRouter.shouldInjectReminderInstructions(p))
            assertFalse("Expected shouldReadReminders=false for '$p'", ReminderIntentRouter.shouldReadReminders(p))
        }

        val longWithSecret = "Начало ответа ".repeat(12) +
            "Bearer abcdef1234567890SECRETTOKEN " +
            "хвост с тегом <reminder_action>{\"action\":\"create\"}</reminder_action>"
        val preview = ReminderActionParser.buildRawPreviewForLog(longWithSecret, maxChars = 240)
        assertTrue(preview.length <= 260)
        assertTrue(preview.contains("Начало ответа"))
        assertTrue(preview.contains("</reminder_action>"))
        assertFalse(preview.contains("abcdef1234567890SECRETTOKEN"))
    }

    @Test
    fun `timezone round-trip in UTC+06 keeps exact local hour with zero drift`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val plus6 = TimeZone.getTimeZone("Etc/GMT-6") // POSIX sign: UTC+06:00
            val expectedEpoch = java.time.LocalDateTime.of(2026, 12, 24, 10, 0)
                .atZone(plus6.toZoneId())
                .toInstant()
                .toEpochMilli()

            // Exact prompt formatting with weekday & UTC+06:00 offset
            val promptNow = java.time.LocalDateTime.of(2026, 12, 24, 4, 55)
                .atZone(plus6.toZoneId())
                .toInstant()
                .toEpochMilli()
            assertEquals(
                "2026-12-24 04:55 (чт, UTC+06:00)",
                ReminderTimeUtils.formatSystemPromptDateTime(promptNow, plus6)
            )

            // Parse -> epoch -> format round-trip must preserve 10:00 with 0 drift
            val parsed = ReminderTimeUtils.parseLocalDateTime("2026-12-24T10:00", plus6)
            assertEquals(expectedEpoch, parsed)
            assertEquals("2026-12-24T10:00", ReminderTimeUtils.formatIsoLocalDateTime(parsed!!, plus6))
            assertEquals("10:00", ReminderTimeUtils.formatTimeOnly(parsed, plus6))

            // Even if model appends Z or offset, treat as requested local wall-clock time without double-shift
            val parsedWithZ = ReminderTimeUtils.parseLocalDateTime("2026-12-24T10:00Z", plus6)
            assertEquals(expectedEpoch, parsedWithZ)

            // Parser saves exact epoch matching 2026-12-24T10:00 in UTC+06:00
            val repo = ReminderRepository(dir)
            val res = ReminderActionParser.applyFromRawResponse(
                rawResponseText = """<reminder_action>{"action":"create","datetime":"2026-12-24T10:00","title":"Встреча","recurrence":"ONCE"}</reminder_action>""",
                sourceChatId = "chat-tz",
                repository = repo,
                nowMillis = promptNow,
                timeZone = plus6
            )
            assertEquals(1, res.appliedCount)
            val saved = repo.getAll().single()
            assertEquals(expectedEpoch, saved.triggerAtMillis)
            assertEquals("2026-12-24T10:00", ReminderTimeUtils.formatIsoLocalDateTime(saved.triggerAtMillis, plus6))

            // Calendar dialog helper round-trip
            val parts = ReminderTimeUtils.toLocalDateTimeParts(saved.triggerAtMillis, plus6)
            assertEquals(2026, parts.year)
            assertEquals(11, parts.monthZeroBased)
            assertEquals(24, parts.dayOfMonth)
            assertEquals(10, parts.hour)
            assertEquals(0, parts.minute)
            assertEquals(
                expectedEpoch,
                ReminderTimeUtils.localDateTimeToEpochMillis(
                    year = parts.year,
                    monthOneBased = parts.monthZeroBased + 1,
                    dayOfMonth = parts.dayOfMonth,
                    hour = parts.hour,
                    minute = parts.minute,
                    timeZone = plus6
                )
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `application creates high importance reminder channel and notification uses monochrome icon`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(app is AiDiaryApplication)

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = nm.getNotificationChannel(ReminderScheduler.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val shadowNm = shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)

        val scheduler = ReminderScheduler(app)
        val item = ReminderItem(
            id = "rem-icon-1",
            title = "Попить воды",
            note = "Стакан воды",
            triggerAtMillis = System.currentTimeMillis() + 60_000L,
            recurrence = RecurrenceRule.DAILY,
            isEnabled = true
        )

        val shown = scheduler.showNotification(item)
        assertTrue(shown)
        assertEquals(1, shadowNm.allNotifications.size)
        val posted = shadowNm.allNotifications.first()
        assertEquals(ReminderScheduler.CHANNEL_ID, posted.channelId)
        assertEquals(R.drawable.ic_notification_reminder, posted.smallIcon.resId)
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.tag == "ReminderScheduler" && it.message.contains("Уведомление показано")
            }
        )
    }

    @Test
    fun `scheduler logs exact vs inexact fallback alarm mode`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAlarm = shadowOf(alarmManager)
        val scheduler = ReminderScheduler(app)
        val now = System.currentTimeMillis()
        val item = ReminderItem(
            id = "rem-mode-1",
            title = "Встреча",
            triggerAtMillis = now + 120_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )

        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertTrue(scheduler.schedule(item, now))
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.message.contains("mode=${ReminderScheduler.MODE_EXACT_ALARM_CLOCK}") &&
                    it.message.contains("requestCode=") &&
                    it.message.contains("triggerAtMillis=")
            }
        )

        DiagnosticsLogStore.clear()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertTrue(scheduler.schedule(item, now))
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.message.contains("mode=${ReminderScheduler.MODE_INEXACT_ALLOW_WHILE_IDLE}") &&
                    it.message.contains("requestCode=") &&
                    it.message.contains("triggerAtMillis=")
            }
        )
    }

    @Test
    fun `showNotification logs explicit reason when permission notifications or channel are disabled`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        val scheduler = ReminderScheduler(app)
        val item = ReminderItem(
            id = "rem-blocked-1",
            title = "Тест блокировки",
            triggerAtMillis = System.currentTimeMillis() + 60_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )

        // 1) Missing POST_NOTIFICATIONS
        DiagnosticsLogStore.clear()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(true)
        assertFalse(scheduler.showNotification(item))
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any { it.message.contains("POST_NOTIFICATIONS") }
        )

        // 2) System notifications disabled
        DiagnosticsLogStore.clear()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(false)
        assertFalse(scheduler.showNotification(item))
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any { it.message.contains("отключены в настройках") }
        )

        // 3) Channel muted (IMPORTANCE_NONE) -> logs degraded state and recreates with new ID
        DiagnosticsLogStore.clear()
        shadowNm.setNotificationsEnabled(true)
        nm.createNotificationChannel(
            NotificationChannel(
                ReminderScheduler.CHANNEL_ID,
                "Напоминания",
                NotificationManager.IMPORTANCE_NONE
            )
        )
        assertTrue(scheduler.showNotification(item))
        val newChannelId = scheduler.getActiveChannelId()
        assertTrue(newChannelId != ReminderScheduler.CHANNEL_ID)
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any { it.message.contains("isBlocked=true") }
        )
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any { it.message.contains("newChannelId=$newChannelId") }
        )
    }

    @Test
    fun `reminder receiver shows notification disables once and reschedules daily without activity`() = runBlocking {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAlarm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val repo = ReminderRepository.getInstance(app)
        val pastTrigger = System.currentTimeMillis() - 60_000L
        val onceItem = ReminderItem(
            id = "rem-rcv-once",
            title = "Разовое",
            triggerAtMillis = pastTrigger,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )
        val dailyItem = ReminderItem(
            id = "rem-rcv-daily",
            title = "Ежедневное",
            triggerAtMillis = pastTrigger,
            recurrence = RecurrenceRule.DAILY,
            isEnabled = true
        )
        repo.add(onceItem)
        repo.add(dailyItem)

        val receiver = ReminderReceiver()
        receiver.onReceive(
            app,
            Intent(app, ReminderReceiver::class.java).apply {
                action = ReminderScheduler.ACTION_FIRE_REMINDER
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, onceItem.id)
            }
        )
        receiver.onReceive(
            app,
            Intent(app, ReminderReceiver::class.java).apply {
                action = ReminderScheduler.ACTION_FIRE_REMINDER
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, dailyItem.id)
            }
        )

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val savedOnce = repo.getById(onceItem.id)
            val savedDaily = repo.getById(dailyItem.id)
            if (savedOnce?.isEnabled == false &&
                savedDaily != null &&
                savedDaily.triggerAtMillis > System.currentTimeMillis() &&
                shadowNm.allNotifications.size >= 2
            ) {
                break
            }
            Thread.sleep(25)
        }

        assertEquals(false, repo.getById(onceItem.id)?.isEnabled)
        val updatedDaily = repo.getById(dailyItem.id)
        assertNotNull(updatedDaily)
        assertTrue(updatedDaily!!.isEnabled)
        assertTrue(updatedDaily.triggerAtMillis > pastTrigger)
        assertTrue(shadowNm.allNotifications.size >= 2)
        assertTrue(shadowNm.allNotifications.all { it.smallIcon.resId == R.drawable.ic_notification_reminder })
    }

    @Test
    fun `boot receiver restores active reminders and disables expired once items`() = runBlocking {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAlarm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val repo = ReminderRepository.getInstance(app)
        val now = System.currentTimeMillis()
        val futureItem = ReminderItem(
            id = "rem-boot-future",
            title = "Будущее",
            triggerAtMillis = now + 3_600_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )
        val expiredOnce = ReminderItem(
            id = "rem-boot-expired",
            title = "Прошедшее",
            triggerAtMillis = now - 3_600_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )
        repo.add(futureItem)
        repo.add(expiredOnce)

        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (repo.getById(expiredOnce.id)?.isEnabled == false &&
                DiagnosticsLogStore.state.value.logs.any { it.tag == "BootReceiver" }
            ) {
                break
            }
            Thread.sleep(25)
        }

        assertEquals(false, repo.getById(expiredOnce.id)?.isEnabled)
        assertEquals(true, repo.getById(futureItem.id)?.isEnabled)
        assertTrue(shadowAlarm.scheduledAlarms.isNotEmpty())
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.tag == "BootReceiver" && it.message.contains("перепланировано=1")
            }
        )
    }

    @Test
    fun `expanded intent router catches colloquial forms yo normalization soft roots with time and skips diary entries`() {
        val shouldMatchWrite = listOf(
            "напоминалка",
            "сделай напоминалку",
            "маякни завтра в 18:00",
            "перенеси встречу на пятницу",
            "ещё одна напоминалочка",
            "поставь будильник",
            "созвон через 2 часа",
            "отмени дедлайн в понедельник",
            "запиши на завтра встречу"
        )
        for (query in shouldMatchWrite) {
            assertTrue(
                "Expected intentMatched=true for '$query'",
                ReminderIntentRouter.shouldInjectReminderInstructions(query)
            )
        }

        val shouldNotMatch = listOf(
            "записал мысли в дневник",
            "встретил старого друга",
            "отменил подписку",
            "удалил старые фото",
            "привет как дела"
        )
        for (query in shouldNotMatch) {
            assertFalse(
                "Expected intentMatched=false for '$query'",
                ReminderIntentRouter.shouldInjectReminderInstructions(query)
            )
            assertFalse(
                "Expected shouldReadReminders=false for '$query'",
                ReminderIntentRouter.shouldReadReminders(query)
            )
        }

        val shouldMatchRead = listOf(
            "мои напоминалки",
            "какие планы",
            "что запланировано",
            "расписание на завтра",
            "ближайшие задачи",
            "ближайшее событие"
        )
        for (query in shouldMatchRead) {
            assertTrue(
                "Expected shouldReadReminders=true for '$query'",
                ReminderIntentRouter.shouldReadReminders(query)
            )
            assertTrue(
                "Expected intentMatched=true for read query '$query'",
                ReminderIntentRouter.shouldInjectReminderInstructions(query)
            )
        }
    }

    @Test
    fun `parser clamps ONCE reminder inside 90s grace window and skips clearly old dates`(): Unit = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            // now = 12:00:45 UTC; model returns 12:00 (45s behind -> inside 90s grace window)
            val now = utcMillis(2026, Calendar.DECEMBER, 24, 12, 0) + 45_000L
            val clampedRaw = """<reminder_action>{"action":"create","datetime":"2026-12-24T12:00","title":"Тест грейс","recurrence":"ONCE"}</reminder_action>"""
            val clampedRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = clampedRaw,
                sourceChatId = "c-grace",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, clampedRes.appliedCount)
            assertEquals(0, clampedRes.skippedCount)
            assertTrue(clampedRes.clampReasons.any { it.startsWith("past_time_clamped") })
            val saved = repo.getAll().single()
            assertEquals(utcMillis(2026, Calendar.DECEMBER, 24, 12, 1), saved.triggerAtMillis)

            // 5 minutes behind -> strictly rejected as past_time
            val oldRaw = """<reminder_action>{"action":"create","datetime":"2026-12-24T11:55","title":"Старое","recurrence":"ONCE"}</reminder_action>"""
            val oldRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = oldRaw,
                sourceChatId = "c-old",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(0, oldRes.appliedCount)
            assertEquals(1, oldRes.skippedCount)
            assertTrue(oldRes.skipReasons.single().startsWith("past_time:"))
            assertTrue(oldRes.skipReasons.single().contains("nowLocal="))
            assertTrue(oldRes.skipReasons.single().contains("triggerLocal="))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reminder receiver logs scheduledAt actualAt deltaSec and processState`() = runBlocking {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val repo = ReminderRepository.getInstance(app)
        val scheduledAt = System.currentTimeMillis() - 12_000L
        val item = ReminderItem(
            id = "rem-telemetry-1",
            title = "Проверка телеметрии",
            triggerAtMillis = scheduledAt,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )
        repo.add(item)

        ReminderReceiver().onReceive(
            app,
            Intent(app, ReminderReceiver::class.java).apply {
                action = ReminderScheduler.ACTION_FIRE_REMINDER
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, item.id)
                putExtra(ReminderScheduler.EXTRA_SCHEDULED_AT_MILLIS, scheduledAt)
                putExtra(ReminderScheduler.EXTRA_ALARM_MODE, ReminderScheduler.MODE_EXACT_ALARM_CLOCK)
            }
        )

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (DiagnosticsLogStore.state.value.logs.any {
                    it.tag == "ReminderReceiver" && it.message.contains("deltaSec=")
                }
            ) {
                break
            }
            Thread.sleep(25)
        }

        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.tag == "ReminderReceiver" &&
                    it.message.contains("scheduledAt=$scheduledAt") &&
                    it.message.contains("actualAt=") &&
                    it.message.contains("deltaSec=") &&
                    it.message.contains("processState=")
            }
        )
    }

    @Test
    fun `reminder receiver logs onReceive immediately and notifies from intent extras before repository lookup`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)

        val missingId = "rem-fast-missing-${System.currentTimeMillis()}"
        ReminderReceiver().onReceive(
            app,
            Intent(app, ReminderReceiver::class.java).apply {
                action = ReminderScheduler.ACTION_FIRE_REMINDER
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, missingId)
                putExtra(ReminderScheduler.EXTRA_REMINDER_TITLE, "Срочное напоминание")
                putExtra(ReminderScheduler.EXTRA_REMINDER_NOTE, "Без ожидания диска")
                putExtra(ReminderScheduler.EXTRA_REMINDER_RECURRENCE, RecurrenceRule.ONCE.id)
                putExtra(ReminderScheduler.EXTRA_SCHEDULED_AT_MILLIS, System.currentTimeMillis() - 2_000L)
                putExtra(ReminderScheduler.EXTRA_ALARM_MODE, ReminderScheduler.MODE_EXACT_ALARM_CLOCK)
            }
        )

        // Immediately visible synchronously on return from onReceive — no wait for coroutine/repo!
        assertTrue(
            DiagnosticsLogStore.state.value.logs.any {
                it.message.contains("[ReminderReceiver] onReceive triggered:") &&
                    it.message.contains(missingId)
            }
        )
        assertEquals(1, shadowNm.allNotifications.size)
        assertEquals(
            R.drawable.ic_notification_reminder,
            shadowNm.allNotifications.first().smallIcon.resId
        )
    }

    @Test
    fun `showInstantTestNotification posts directly bypassing AlarmManager`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)

        val (ok, reason) = ReminderScheduler(app).showInstantTestNotification()
        assertTrue(ok)
        assertNull(reason)
        assertEquals(1, shadowNm.allNotifications.size)
        assertEquals(
            R.drawable.ic_notification_reminder,
            shadowNm.allNotifications.first().smallIcon.resId
        )
    }

    @Test
    fun `buildReminderInstructionBlock embeds local datetime and forbids UTC Z shift`() {
        val sampleLocalNow = "2026-12-24 04:55 (чт, UTC+06:00)"
        val block = DiaryStorage.buildReminderInstructionBlock(sampleLocalNow)

        assertTrue(block.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(block.contains(sampleLocalNow))
        assertTrue(block.contains("без Z"))
        assertTrue(block.contains("без UTC-сдвига"))
        assertTrue(block.contains("локальном времени устройства"))
    }

    @Test
    fun `channel recreation is skipped when POST_NOTIFICATIONS denied or app notifications disabled`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        val scheduler = ReminderScheduler(app)
        val initialChannelId = scheduler.getActiveChannelId()

        nm.createNotificationChannel(
            NotificationChannel(
                initialChannelId,
                "Напоминания",
                NotificationManager.IMPORTANCE_NONE
            )
        )
        val item = ReminderItem(
            id = "rem-no-burn-1",
            title = "Не сжигать канал",
            triggerAtMillis = System.currentTimeMillis() + 60_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )

        // 1) POST_NOTIFICATIONS denied -> must NOT recreate channel
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(true)
        assertFalse(scheduler.showNotification(item))
        assertEquals(initialChannelId, scheduler.getActiveChannelId())

        // 2) areNotificationsEnabled == false -> must NOT recreate channel
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(false)
        assertFalse(scheduler.showNotification(item))
        assertEquals(initialChannelId, scheduler.getActiveChannelId())
    }

    @Test
    fun `permissions status exposes canPostNotifications and compact summary`() {
        val okStatus = ReminderPermissionsStatus(
            postNotificationsGranted = true,
            notificationsEnabled = true,
            canScheduleExactAlarms = true,
            ignoringBatteryOptimizations = true,
            activeChannelId = "ai_diary_reminders",
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            channelBlocked = false
        )
        assertTrue(okStatus.canPostNotifications)
        val okSummary = okStatus.formatCompactSummary()
        assertTrue(okSummary.contains("POST_NOTIF=true"))
        assertTrue(okSummary.contains("enabled=true"))
        assertTrue(okSummary.contains("exact=true"))
        assertTrue(okSummary.contains("channel=ai_diary_reminders(imp=4,blocked=false)"))

        assertFalse(okStatus.copy(postNotificationsGranted = false).canPostNotifications)
        assertFalse(okStatus.copy(notificationsEnabled = false).canPostNotifications)
        assertFalse(okStatus.copy(channelBlocked = true).canPostNotifications)
    }

    @Test
    fun `extractRelativeOffset distinguishes minutes hours compound and ignores unrelated dates`() {
        assertEquals(5L * 60_000L, ReminderActionParser.extractRelativeOffset("напомни через 5 минут")?.offsetMillis)
        assertEquals(5L * 3_600_000L, ReminderActionParser.extractRelativeOffset("напомни через 5 часов")?.offsetMillis)
        assertEquals(30L * 60_000L, ReminderActionParser.extractRelativeOffset("напомни через полчаса")?.offsetMillis)
        assertEquals(75L * 60_000L, ReminderActionParser.extractRelativeOffset("напомни через 1 час 15 минут")?.offsetMillis)
        assertEquals(60_000L, ReminderActionParser.extractRelativeOffset("напомни через минуту")?.offsetMillis)
        assertEquals(2L * 60_000L, ReminderActionParser.extractRelativeOffset("напомни через пару минут")?.offsetMillis)
        assertEquals(10L * 60_000L, ReminderActionParser.extractRelativeOffset("remind me in 10 minutes")?.offsetMillis)
        assertNull(ReminderActionParser.extractRelativeOffset("напомни завтра в 10:00"))
        assertNull(ReminderActionParser.extractRelativeOffset("напомни через 2 дня"))
        assertNull(ReminderActionParser.extractRelativeOffset("напомни через 10 метров повернуть"))
    }

    @Test
    fun `parser corrects model adding N hours when user asked for N minutes`() = runBlocking {
        val dir = createTempDir()
        try {
            val repo = ReminderRepository(dir)
            val now = utcMillis(2026, Calendar.DECEMBER, 24, 14, 35)
            // Buggy model output: user asked for +5 minutes (14:40), model emitted +5 hours (19:35)
            val buggyRaw = """Хорошо! <reminder_action>{"action":"create","datetime":"2026-12-24T19:35","title":"Выключить плиту","recurrence":"ONCE"}</reminder_action>"""

            val res = ReminderActionParser.applyFromRawResponse(
                rawResponseText = buggyRaw,
                sourceChatId = "chat-1",
                repository = repo,
                nowMillis = now,
                timeZone = utc,
                userQuery = "напомни через 5 минут выключить плиту"
            )
            assertEquals(1, res.appliedCount)
            val saved = repo.getAll().single()
            assertEquals(
                utcMillis(2026, Calendar.DECEMBER, 24, 14, 40),
                saved.triggerAtMillis
            )
            assertTrue(
                "Expected relative_time_corrected note: ${res.clampReasons}",
                res.clampReasons.any { it.contains("relative_time_corrected") }
            )

            // Verify prompt helper embeds exact target hint and HH/mm distinction
            val hint = ReminderActionParser.buildExplicitTargetHint("напомни через 5 минут", now, utc)
            assertNotNull(hint)
            val block = DiaryStorage.buildReminderInstructionBlock("2026-12-24 14:35 (чт, UTC+00:00)", hint)
            assertTrue(block.contains("2026-12-24T14:40"))
            assertTrue(block.contains("ТОЛЬКО к минутам"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `showNotification logs exact ic_notification_reminder iconResId and resource name before notify`() {
        DiagnosticsLogStore.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)

        val item = ReminderItem(
            id = "rem-icon-log-1",
            title = "Проверка иконки",
            triggerAtMillis = System.currentTimeMillis() + 60_000L,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true
        )
        assertTrue(ReminderScheduler(app).showNotification(item))
        assertEquals(R.drawable.ic_notification_reminder, shadowNm.allNotifications.first().smallIcon.resId)
        val logs = DiagnosticsLogStore.state.value.logs.joinToString("\n") { it.message }
        assertTrue(
            "Expected iconResId logged before notify(): $logs",
            logs.contains("iconResId=${R.drawable.ic_notification_reminder}")
        )
        assertTrue(
            "Expected iconName=ic_notification_reminder logged: $logs",
            logs.contains("iconName=ic_notification_reminder")
        )
    }
}
