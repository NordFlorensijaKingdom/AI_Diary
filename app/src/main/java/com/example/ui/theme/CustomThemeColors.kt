package com.example.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb

/**
 * Настраиваемые элементы цветовой схемы интерфейса (раздельно для светлой и тёмной тем).
 */
enum class ThemeColorSlot(
    val id: String,
    val label: String,
    val description: String
) {
    BACKGROUND(
        id = "background",
        label = "Фон экранов",
        description = "Основной фон чата, настроек и диагностики"
    ),
    SURFACE(
        id = "surface",
        label = "Карточки и панели",
        description = "Верхняя панель, поле ввода и карточки разделов"
    ),
    SURFACE_CONTAINER(
        id = "surface_container",
        label = "Пузыри ассистента",
        description = "Фон ответов модели и вложенных контейнеров"
    ),
    PRIMARY_CONTAINER(
        id = "primary_container",
        label = "Пузыри пользователя",
        description = "Ваши сообщения и фон активных кнопок"
    ),
    POPUP_SURFACE(
        id = "popup_surface",
        label = "Всплывающие списки",
        description = "Фон выпадающих меню выбора модели, режима и опций"
    ),
    PRIMARY(
        id = "primary",
        label = "Основной акцент",
        description = "Главные кнопки, переключатели и выделение"
    ),
    SECONDARY(
        id = "secondary",
        label = "Доп. акцент",
        description = "Закреплённые чаты, бейджи и иконки дневника"
    ),
    OUTLINE(
        id = "outline",
        label = "Рамки и обводки",
        description = "Контуры карточек, кнопок и всплывающих окон"
    ),
    ON_SURFACE(
        id = "on_surface",
        label = "Основной текст",
        description = "Заголовки, текст сообщений и подписи"
    ),
    ON_SURFACE_VARIANT(
        id = "on_surface_variant",
        label = "Вторичный текст",
        description = "Подсказки, размеры, даты и неактивные элементы"
    ),
    ERROR(
        id = "error",
        label = "Ошибки и предупреждения",
        description = "Сообщения об ошибках, откат и предупреждения"
    );

    fun readFrom(scheme: ColorScheme): Color = when (this) {
        BACKGROUND -> scheme.background
        SURFACE -> scheme.surface
        SURFACE_CONTAINER -> scheme.surfaceContainer
        PRIMARY_CONTAINER -> scheme.primaryContainer
        POPUP_SURFACE -> scheme.surfaceContainerHighest
        PRIMARY -> scheme.primary
        SECONDARY -> scheme.secondary
        OUTLINE -> scheme.outline
        ON_SURFACE -> scheme.onSurface
        ON_SURFACE_VARIANT -> scheme.onSurfaceVariant
        ERROR -> scheme.error
    }

    companion object {
        fun fromId(id: String): ThemeColorSlot? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Пользовательские переопределения цветов отдельно для светлой и тёмной тем.
 */
data class CustomThemeOverrides(
    val light: Map<ThemeColorSlot, Int> = emptyMap(),
    val dark: Map<ThemeColorSlot, Int> = emptyMap()
) {
    fun overridesFor(isDark: Boolean): Map<ThemeColorSlot, Int> = if (isDark) dark else light

    fun get(isDark: Boolean, slot: ThemeColorSlot): Color? =
        overridesFor(isDark)[slot]?.let { Color(it) }

    fun withColor(isDark: Boolean, slot: ThemeColorSlot, argb: Int?): CustomThemeOverrides {
        val current = overridesFor(isDark).toMutableMap()
        if (argb == null) {
            current.remove(slot)
        } else {
            current[slot] = argb or 0xFF000000.toInt()
        }
        return if (isDark) copy(dark = current) else copy(light = current)
    }

    fun resetTheme(isDark: Boolean): CustomThemeOverrides =
        if (isDark) copy(dark = emptyMap()) else copy(light = emptyMap())

    fun hasOverrides(isDark: Boolean): Boolean = overridesFor(isDark).isNotEmpty()

    fun serialize(): String = buildString {
        light.forEach { (slot, argb) ->
            if (isNotEmpty()) append(';')
            append("light.").append(slot.id).append('=').append(argbToHex(argb))
        }
        dark.forEach { (slot, argb) ->
            if (isNotEmpty()) append(';')
            append("dark.").append(slot.id).append('=').append(argbToHex(argb))
        }
    }

    companion object {
        fun deserialize(raw: String?): CustomThemeOverrides {
            if (raw.isNullOrBlank()) return CustomThemeOverrides()
            val lightMap = mutableMapOf<ThemeColorSlot, Int>()
            val darkMap = mutableMapOf<ThemeColorSlot, Int>()
            raw.split(';').forEach { token ->
                val parts = token.trim().split('=', limit = 2)
                if (parts.size != 2) return@forEach
                val keyParts = parts[0].split('.', limit = 2)
                if (keyParts.size != 2) return@forEach
                val slot = ThemeColorSlot.fromId(keyParts[1]) ?: return@forEach
                val argb = parseHexColor(parts[1]) ?: return@forEach
                when (keyParts[0]) {
                    "light" -> lightMap[slot] = argb
                    "dark" -> darkMap[slot] = argb
                }
            }
            return CustomThemeOverrides(light = lightMap, dark = darkMap)
        }

        fun argbToHex(argb: Int): String =
            String.format(java.util.Locale.US, "#%06X", argb and 0xFFFFFF)

        fun parseHexColor(raw: String): Int? {
            val cleaned = raw.trim().removePrefix("#").uppercase(java.util.Locale.US)
            if (cleaned.length != 6) return null
            val rgb = cleaned.toIntOrNull(16) ?: return null
            return (0xFF000000.toInt() or rgb)
        }
    }
}

/**
 * Применяет пользовательские цвета к базовой схеме Material 3, сохраняя читаемость текста и иконок.
 */
fun applyCustomThemeOverrides(
    base: ColorScheme,
    overrides: Map<ThemeColorSlot, Int>,
    isDark: Boolean
): ColorScheme {
    if (overrides.isEmpty()) return base

    val bg = overrides[ThemeColorSlot.BACKGROUND]?.let(::Color) ?: base.background
    val surface = overrides[ThemeColorSlot.SURFACE]?.let(::Color) ?: base.surface
    val surfaceContainer = overrides[ThemeColorSlot.SURFACE_CONTAINER]?.let(::Color) ?: base.surfaceContainer
    val surfaceContainerLow = if (overrides.containsKey(ThemeColorSlot.SURFACE_CONTAINER) ||
        overrides.containsKey(ThemeColorSlot.SURFACE)
    ) {
        lerp(surface, surfaceContainer, 0.55f)
    } else {
        base.surfaceContainerLow
    }
    val surfaceContainerHigh = if (overrides.containsKey(ThemeColorSlot.SURFACE_CONTAINER)) {
        val target = if (isDark) Color.White else Color.Black
        lerp(surfaceContainer, target, 0.08f)
    } else {
        base.surfaceContainerHigh
    }
    val popupSurface = overrides[ThemeColorSlot.POPUP_SURFACE]?.let(::Color)
        ?: if (overrides.containsKey(ThemeColorSlot.SURFACE_CONTAINER)) {
            val target = if (isDark) Color.White else Color.Black
            lerp(surfaceContainer, target, 0.12f)
        } else {
            base.surfaceContainerHighest
        }

    val primary = overrides[ThemeColorSlot.PRIMARY]?.let(::Color) ?: base.primary
    val onPrimary = if (overrides.containsKey(ThemeColorSlot.PRIMARY)) {
        contrastingForeground(primary)
    } else {
        base.onPrimary
    }

    val primaryContainer = overrides[ThemeColorSlot.PRIMARY_CONTAINER]?.let(::Color)
        ?: if (overrides.containsKey(ThemeColorSlot.PRIMARY)) {
            if (isDark) lerp(surface, primary, 0.28f) else lerp(Color.White, primary, 0.22f)
        } else {
            base.primaryContainer
        }
    val onPrimaryContainer = if (overrides.containsKey(ThemeColorSlot.PRIMARY_CONTAINER) ||
        overrides.containsKey(ThemeColorSlot.PRIMARY)
    ) {
        contrastingForeground(primaryContainer)
    } else {
        base.onPrimaryContainer
    }

    val secondary = overrides[ThemeColorSlot.SECONDARY]?.let(::Color) ?: base.secondary
    val onSecondary = if (overrides.containsKey(ThemeColorSlot.SECONDARY)) {
        contrastingForeground(secondary)
    } else {
        base.onSecondary
    }
    val secondaryContainer = if (overrides.containsKey(ThemeColorSlot.SECONDARY)) {
        if (isDark) lerp(surface, secondary, 0.28f) else lerp(Color.White, secondary, 0.22f)
    } else {
        base.secondaryContainer
    }
    val onSecondaryContainer = if (overrides.containsKey(ThemeColorSlot.SECONDARY)) {
        contrastingForeground(secondaryContainer)
    } else {
        base.onSecondaryContainer
    }

    val outline = overrides[ThemeColorSlot.OUTLINE]?.let(::Color) ?: base.outline
    val outlineVariant = if (overrides.containsKey(ThemeColorSlot.OUTLINE)) {
        lerp(surface, outline, 0.55f)
    } else {
        base.outlineVariant
    }

    val onSurface = overrides[ThemeColorSlot.ON_SURFACE]?.let(::Color)
        ?: if (overrides.containsKey(ThemeColorSlot.SURFACE) || overrides.containsKey(ThemeColorSlot.BACKGROUND)) {
            contrastingForeground(surface)
        } else {
            base.onSurface
        }
    val onBackground = overrides[ThemeColorSlot.ON_SURFACE]?.let(::Color)
        ?: if (overrides.containsKey(ThemeColorSlot.BACKGROUND)) {
            contrastingForeground(bg)
        } else {
            base.onBackground
        }
    val onSurfaceVariant = overrides[ThemeColorSlot.ON_SURFACE_VARIANT]?.let(::Color)
        ?: if (overrides.containsKey(ThemeColorSlot.ON_SURFACE)) {
            lerp(onSurface, surface, 0.30f)
        } else {
            base.onSurfaceVariant
        }

    val error = overrides[ThemeColorSlot.ERROR]?.let(::Color) ?: base.error
    val onError = if (overrides.containsKey(ThemeColorSlot.ERROR)) {
        contrastingForeground(error)
    } else {
        base.onError
    }
    val errorContainer = if (overrides.containsKey(ThemeColorSlot.ERROR)) {
        if (isDark) lerp(surface, error, 0.26f) else lerp(Color.White, error, 0.18f)
    } else {
        base.errorContainer
    }
    val onErrorContainer = if (overrides.containsKey(ThemeColorSlot.ERROR)) {
        contrastingForeground(errorContainer)
    } else {
        base.onErrorContainer
    }

    return base.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        background = bg,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceContainerHigh,
        onSurfaceVariant = onSurfaceVariant,
        surfaceContainerLowest = if (isDark) bg else surface,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        surfaceContainerHighest = popupSurface,
        outline = outline,
        outlineVariant = outlineVariant,
        error = error,
        onError = onError,
        errorContainer = errorContainer,
        onErrorContainer = onErrorContainer
    )
}

fun contrastingForeground(background: Color): Color =
    if (background.luminance() > 0.45f) Color(0xFF161310) else Color(0xFFF6F1E8)

/**
 * Готовые гармоничные наборы цветов для быстрого выбора в редакторе.
 */
object ThemeColorPresets {
    val lightPresets: List<Color> = listOf(
        Color(0xFFFFFDF9), Color(0xFFECE6DA), Color(0xFFEBE4D7), Color(0xFFDCD3C2),
        Color(0xFFF4F6F9), Color(0xFFE6ECF2), Color(0xFF185647), Color(0xFF2B6CB0),
        Color(0xFF5A4FCF), Color(0xFF9C5129), Color(0xFFB45309), Color(0xFF9D174D),
        Color(0xFFC5E3D8), Color(0xFFCFE0F5), Color(0xFFE1DCF8), Color(0xFFF2D4C3),
        Color(0xFF181511), Color(0xFF4D463C), Color(0xFF9F9483), Color(0xFFBA1A1A)
    )

    val darkPresets: List<Color> = listOf(
        Color(0xFF0E0D0B), Color(0xFF1B1916), Color(0xFF2B2722), Color(0xFF3F3830),
        Color(0xFF0D1117), Color(0xFF161B22), Color(0xFF83D6BE), Color(0xFF79B8FF),
        Color(0xFFB39DDB), Color(0xFFF0B08B), Color(0xFFF5C97B), Color(0xFFF48FB1),
        Color(0xFF1D4F42), Color(0xFF1E3A5F), Color(0xFF3B2E66), Color(0xFF5A311D),
        Color(0xFFF5F0E6), Color(0xFFC5BCB0), Color(0xFF6B6256), Color(0xFFFFB4AB)
    )

    fun presetsFor(isDark: Boolean): List<Color> = if (isDark) darkPresets else lightPresets
}

fun baseColorSchemeFor(isDark: Boolean): ColorScheme {
    return if (isDark) darkPaletteScheme() else lightPaletteScheme()
}

fun Color.toHexRgb(): String = CustomThemeOverrides.argbToHex(toArgb())
