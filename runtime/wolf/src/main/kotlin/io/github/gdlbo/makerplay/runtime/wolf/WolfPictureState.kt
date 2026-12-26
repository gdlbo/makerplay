package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import io.github.gdlbo.makerplay.wolfformat.GameDataSource

/**
 * Presentation state for WOLF picture commands (opcode 150) and screen
 * effects (151/160-162/290). Pictures live in numbered slots; showing a
 * picture replaces its slot, erasing clears it.
 *
 * The command's binary parameter layout varies by editor revision, so the
 * parser uses the documented anchor points: params[0] is the slot index and
 * the first non-empty string names the image file. Erase operations carry no
 * file name.
 */
class WolfPictureState {
    data class Picture(
        val slot: Int,
        val fileName: String,
        val x: Int,
        val y: Int,
        val anchor: Int = 0,
        val opacity: Int = 255,
        val divisionWidth: Int = 1,
        val divisionHeight: Int = 1,
        val pattern: Int = 0,
        /** Percent zoom, horizontal (100 = native). */
        val zoom: Int = 100,
        /** Percent zoom, vertical. Only honoured while unrotated. */
        val zoomY: Int = zoom,
        /**
         * Rotation in tenths of a degree (450 = 45 degrees), from `params[10]`.
         * Negative and >3600 values are legal and wrap.
         */
        val angleTenths: Int = 0,
        /** Blend mode from the option word: 0 normal, 1 add, 2 subtract, 3 multiply, 0x0F same. */
        val blendMode: Int = PictureBlend.NORMAL,
        /**
         * Display type from the low byte of the option word, or 0 when the low
         * byte is not a documented display type. Synthetic commands (and older
         * fixtures) use other values there as markers, and treating those as a
         * display type would change how they render.
         */
        val displayType: Int = 0,
        /**
         * Per-channel colour correction, each in -200..200 (params[15..17] on the
         * 18-parameter form). Measured, not assumed: those three values are
         * bounded 0..200 and vary independently, e.g. (200,0,0).
         */
        /**
         * Per-channel colour correction in the engine's percent scale, where 100 is
         * neutral (decompiled from `sub_990570`: `(v - 100) * 2.55`). Defaulting
         * these to 0 would subtract 254 from every channel, so neutral is 100.
         */
        val colourR: Int = PictureBlend.COLOUR_NEUTRAL,
        val colourG: Int = PictureBlend.COLOUR_NEUTRAL,
        val colourB: Int = PictureBlend.COLOUR_NEUTRAL,
        /** 発動ディレイ: frames to wait before a tween starts. 0 means start now. */
        val delayFrames: Int = 0,
        /** When true, [fileName] is display text rather than an image path. */
        val isText: Boolean = false,
        /** Built-in &lt;SQUARE&gt; fill size/color; null for normal pictures. */
        val fillWidth: Int? = null,
        val fillHeight: Int? = null,
        val fillColor: Int? = null,
        /** Frames the last opcode-290 effect asked to spend. 0 means snap. */
        val effectFrames: Int = 0,
        val tweenOpacityFrom: Int = opacity,
        val tweenOpacityTo: Int = opacity,
        val tweenZoomFrom: Int = zoom,
        val tweenZoomTo: Int = zoom,
        /** Added to the pattern on each advance while frames remain. 0 means no pattern tween. */
        val tweenPatternStep: Int = 0,
        val tweenFramesLeft: Int = 0,
        val tweenFramesTotal: Int = 0,
        /** 290 pattern-switch range (zero-based, inclusive); -1 = inactive. */
        val patternCycleStart: Int = -1,
        val patternCycleEnd: Int = -1,
        val patternCycleDirection: Int = 1,
        val patternCycleRoundTrip: Boolean = false,
        val patternCycleTimer: Int = 0,
        val patternCycleDuration: Int = 1,
    ) {
        val centerOrigin: Boolean get() = anchor == 1
    }

    private val slots = LinkedHashMap<Int, Picture>()
    private var revision = 0L
    private val pathCache = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>): Boolean =
            size > MAX_PATH_CACHE
    }

    /** Monotonic change counter; the renderer recomposes when it advances. */
    fun version(): Long = revision

    /**
     * Pictures in draw order.
     *
     * The manual states that when several pictures overlap, the larger number is
     * drawn on top. `slots` is a LinkedHashMap whose order is insertion order, so
     * it must be sorted by slot id rather than used directly.
     */
    fun all(): List<Picture> = slots.values.sortedBy { it.slot }

    /**
     * Screen-space bounds of each picture slot as last drawn, in the game's
     * virtual pixel coordinates. Kept so the interpreter can answer WOLF's
     * picture-under-cursor query (SetVariableEx source 0x4000), which the
     * picture-driven menus use to decide what the mouse is over.
     */
    private val drawnBounds = java.util.concurrent.ConcurrentHashMap<Int, android.graphics.Rect>()

    fun recordDrawnBounds(slot: Int, left: Int, top: Int, right: Int, bottom: Int) {
        drawnBounds[slot] = android.graphics.Rect(left, top, right, bottom)
    }

    fun clearDrawnBounds() = drawnBounds.clear()

    /**
     * Index of the topmost picture under (x, y) among slots
     * `first until first + count`, or -1 when none contains the cursor.
     * Later slots win, matching draw order.
     */
    fun pictureAt(x: Int, y: Int, first: Int, count: Int): Int {
        if (count <= 0) return -1
        var found = -1
        for (offset in 0 until count) {
            val slot = first + offset
            val rect = drawnBounds[slot] ?: continue
            if (rect.contains(x, y)) found = offset
        }
        return found
    }

    /** Puts a picture read from an official save. Replaces any picture in the same slot. */
    fun restoreSaved(picture: WolfOfficialSave.SavedPicture) {
        if (picture.fileName.isEmpty()) return
        slots[picture.slot] = Picture(
            slot = picture.slot,
            fileName = picture.fileName,
            x = picture.x,
            y = picture.y,
            opacity = picture.opacity.coerceIn(0, 255),
            divisionWidth = picture.divisionWidth.coerceAtLeast(1),
            divisionHeight = picture.divisionHeight.coerceAtLeast(1),
            pattern = picture.pattern.coerceAtLeast(0),
            isText = picture.isText,
        )
        revision++
    }

    /** Replaces all slots with saved pictures (MakerPlay save load). */
    fun restoreAll(pictures: List<Picture>) {
        slots.clear()
        for (picture in pictures) slots[picture.slot] = picture
        drawnBounds.clear()
        revision++
    }

    fun clear() {
        if (slots.isNotEmpty()) revision++
        slots.clear()
        pathCache.clear()
    }

    /**
     * Applies a picture effect (opcode 290). Full tweening is not modeled yet;
     * when a slot range is present, those pictures are snapped visible so
     * opening fades that start at opacity 0 still reveal their layers.
     */
    fun applyEffect(command: EventCommand): Boolean {
        // 290: [options, processTime, slotFrom, slotTo, a, b, c]
        // options low nibble = target (0 picture); bits 4-7 = effect type.
        val options = command.params.getOrNull(0) ?: return false
        val target = options and 0x0F
        if (target != 0) return false // character/map effects handled elsewhere
        val effectType = (options ushr 4) and 0x0F
        val a = command.params.getOrNull(2) ?: return false
        val b = command.params.getOrNull(3) ?: a
        val from = minOf(a, b)
        val to = maxOf(a, b)
        if (to < from || to - from > 1_000) return false
        val p4 = command.params.getOrNull(4) ?: 0
        val p5 = command.params.getOrNull(5) ?: 0
        var changed = false
        for (slot in from..to) {
            val existing = slots[slot] ?: continue
            val updated = when (effectType) {
                // Flash, color-correction, shake, and flicker are transient;
                // they have no stable slot state in this renderer.
                2 -> existing.copy(x = existing.x + p4, y = existing.y + p5)
                4 -> existing.copy(zoom = p4.takeIf { it in 1..400 } ?: existing.zoom)
                // Type 5 is the color/tone effect used by the example games
                // (params 100,100,100 at full strength). The last component is opacity.
                5 -> {
                    val opacity = command.params.getOrNull(6)?.takeIf { it in 0..255 }
                        ?: ((p4.coerceIn(0, 100) * 255) / 100)
                    val frames = command.params.getOrNull(1)?.coerceAtLeast(0) ?: 0
                    existing.copy(
                        opacity = if (frames == 0) opacity else existing.opacity,
                        effectFrames = frames,
                        tweenOpacityFrom = existing.opacity,
                        tweenOpacityTo = opacity,
                        tweenZoomFrom = existing.zoom,
                        tweenZoomTo = existing.zoom,
                        tweenFramesLeft = frames,
                        tweenFramesTotal = frames,
                    )
                }
                // Dragon Blood type 7: duration in params[1], zoom delta in params[4].
                7 -> {
                    val frames = command.params.getOrNull(1)?.coerceAtLeast(0) ?: 0
                    val delta = p4.takeIf { it in 1..400 } ?: 10
                    val target = (existing.zoom + delta).coerceAtMost(400)
                    existing.copy(
                        zoom = if (frames == 0) target else existing.zoom,
                        effectFrames = frames,
                        tweenOpacityFrom = existing.opacity,
                        tweenOpacityTo = existing.opacity,
                        tweenZoomFrom = existing.zoom,
                        tweenZoomTo = target,
                        tweenFramesLeft = frames,
                        tweenFramesTotal = frames,
                    )
                }
                // Pattern switch: values are the start/end pattern
                // numbers (1-based); duration is frames per pattern.
                // Type 8 runs once, 9 loops, 10 round-trips.
                8, 9, 10 -> {
                    val frames = (command.params.getOrNull(1) ?: 1).coerceAtLeast(1)
                    val cells = (existing.divisionWidth * existing.divisionHeight)
                        .coerceAtLeast(1)
                    val start = (p4 - 1).coerceIn(0, cells - 1)
                    val end = if (p5 > 0) {
                        (p5 - 1).coerceIn(start, cells - 1)
                    } else {
                        cells - 1
                    }
                    val sameCycle = existing.patternCycleStart == start &&
                        existing.patternCycleEnd == end &&
                        existing.patternCycleDuration == frames &&
                        existing.patternCycleRoundTrip == (effectType == 10)
                    if (sameCycle) {
                        existing
                    } else {
                        existing.copy(
                            pattern = if (existing.pattern in start..end) {
                                existing.pattern
                            } else {
                                start
                            },
                            patternCycleStart = start,
                            patternCycleEnd = end,
                            patternCycleDirection = 1,
                            patternCycleRoundTrip = effectType == 10,
                            patternCycleTimer = 0,
                            patternCycleDuration = frames,
                            tweenPatternStep = if (effectType == 8) 0 else 1,
                        )
                    }
                }
                else -> existing
            }
            if (updated != existing) {
                slots[slot] = updated
                changed = true
            }
        }
        if (changed) revision++
        return changed
    }

    /** Steps opcode-290 tweens one frame. A zero-length effect has already snapped. */
    fun advanceEffects() {
        var changed = false
        for ((slot, picture) in slots) {
            // 発動ディレイ: a delayed tween counts down before it starts, so the
            // picture holds its starting values until the delay expires.
            if (picture.delayFrames > 0) {
                slots[slot] = picture.copy(delayFrames = picture.delayFrames - 1)
                changed = true
                continue
            }
            if (picture.patternCycleStart >= 0 && picture.tweenPatternStep != 0) {
                val timer = picture.patternCycleTimer + 1
                if (timer < picture.patternCycleDuration.coerceAtLeast(1)) {
                    slots[slot] = picture.copy(patternCycleTimer = timer)
                } else {
                    var direction = picture.patternCycleDirection
                    var pattern = picture.pattern + direction
                    if (pattern > picture.patternCycleEnd) {
                        if (picture.patternCycleRoundTrip) {
                            direction = -1
                            pattern = (picture.patternCycleEnd - 1)
                                .coerceAtLeast(picture.patternCycleStart)
                        } else {
                            pattern = picture.patternCycleStart
                        }
                    } else if (pattern < picture.patternCycleStart) {
                        direction = 1
                        pattern = (picture.patternCycleStart + 1)
                            .coerceAtMost(picture.patternCycleEnd)
                    }
                    slots[slot] = picture.copy(
                        pattern = pattern,
                        patternCycleDirection = direction,
                        patternCycleTimer = 0,
                    )
                }
                changed = true
                continue
            }
            if (picture.tweenFramesLeft <= 0 || picture.tweenFramesTotal <= 0) continue
            val left = picture.tweenFramesLeft - 1
            val done = picture.tweenFramesTotal - left
            val opacity = if (left == 0) {
                picture.tweenOpacityTo
            } else {
                picture.tweenOpacityFrom +
                    (picture.tweenOpacityTo - picture.tweenOpacityFrom) * done / picture.tweenFramesTotal
            }
            val zoom = if (left == 0) {
                picture.tweenZoomTo
            } else {
                picture.tweenZoomFrom +
                    (picture.tweenZoomTo - picture.tweenZoomFrom) * done / picture.tweenFramesTotal
            }
            val cells = (picture.divisionWidth * picture.divisionHeight).coerceAtLeast(1)
            val pattern = if (picture.tweenPatternStep == 0) {
                picture.pattern
            } else {
                (picture.pattern + picture.tweenPatternStep) % cells
            }
            slots[slot] = picture.copy(
                opacity = opacity,
                zoom = zoom,
                pattern = pattern,
                tweenFramesLeft = left,
                effectFrames = left,
                tweenPatternStep = if (left == 0) 0 else picture.tweenPatternStep,
            )
            changed = true
        }
        if (changed) revision++
    }

    /** Applies a picture command; returns true when visible state changed. */
    fun apply(command: EventCommand): Boolean {
        // WolfTL Command.hpp: type = (args[0] >> 4) & 0x07 (0 file, 1 fileString,
        // 2 text, 3 windowFile, 4 windowString); slot = args[1]. The low nibble
        // of args[0] selects the process: 0 show, 1 move, 2 erase (observed in
        // observed in shipped v3.5 titles: show logo -> move -> erase -> show title).
        val packed = command.params.getOrNull(0) ?: 0
        val type = (packed ushr 4) and 0x7
        val process = packed and 0xF
        // Negative ids are background picture layers (behind the map).
        val slot = command.params.getOrNull(1)?.coerceIn(-99_999, 999_999) ?: return false
        val fileName = command.strings.firstOrNull()?.takeIf { it.isNotBlank() }
        // Type 2/4 are explicit text; also treat non-path labels (New Game) as text.
        val looksLikePath = fileName != null && (
            fileName.contains('/') || fileName.contains('\\') ||
                fileName.substringAfterLast('.').lowercase() in IMAGE_EXTS
            )
        val isText = type == 2 || type == 4
        return when {
            // Process 2 is the documented erase; some fade scripts also send 3.
            process == 2 || process == 3 || (process == 0 && fileName == null && !isText) -> {
                if (slots.remove(slot) != null) {
                    revision++
                    true
                } else {
                    false
                }
            }
            process == 1 -> {
                // Move: reposition the existing picture. 相対モード (bit 16 of the
                // option word) means the given coordinates are an offset from the
                // picture's current position rather than a screen position.
                val existing = slots[slot] ?: return false
                val relative = ((packed ushr 16) and 0x01) != 0
                val rawX = command.params.getOrNull(7) ?: command.params.getOrNull(2) ?: existing.x
                val rawY = command.params.getOrNull(8) ?: command.params.getOrNull(3) ?: existing.y
                val (x, y) = PicturePlacement.resolvePosition(
                    x = rawX,
                    y = rawY,
                    relative = relative,
                    currentX = existing.x,
                    currentY = existing.y,
                )
                val opacity = normalizeOpacity(command.params.getOrNull(6), existing.opacity)
                slots[slot] = existing.copy(
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = opacity,
                    zoom = command.params.getOrNull(9)?.takeIf { it in 0..1000 } ?: existing.zoom,
                    angleTenths = command.params.getOrNull(10) ?: existing.angleTenths,
                    blendMode = PictureOptions.decode(packed).blendMode,
                    displayType = documentedDisplayType(packed),
                )
                revision++
                true
            }
            isText && fileName != null -> {
                val x = command.params.getOrNull(7) ?: command.params.getOrNull(2) ?: 0
                val y = command.params.getOrNull(8) ?: command.params.getOrNull(3) ?: 0
                val opacity = normalizeOpacity(command.params.getOrNull(6), 255)
                val square = isSquarePrimitive(fileName)
                val fillW = if (square) command.params.getOrNull(3)?.takeIf { it > 0 } else null
                val fillH = if (square) command.params.getOrNull(4)?.takeIf { it > 0 } else null
                val fillColor = if (square) {
                    val r = command.params.getOrNull(command.params.size - 3)?.coerceIn(0, 255) ?: 0
                    val g = command.params.getOrNull(command.params.size - 2)?.coerceIn(0, 255) ?: 0
                    val b = command.params.getOrNull(command.params.size - 1)?.coerceIn(0, 255) ?: 0
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    null
                }
                slots[slot] = Picture(
                    slot = slot,
                    fileName = fileName,
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = opacity,
                    isText = true,
                    fillWidth = fillW,
                    fillHeight = fillH,
                    fillColor = fillColor,
                )
                revision++
                true
            }
            fileName != null -> {
                val x = command.params.getOrNull(7) ?: command.params.getOrNull(2) ?: 0
                val y = command.params.getOrNull(8) ?: command.params.getOrNull(3) ?: 0
                val opacity = normalizeOpacity(command.params.getOrNull(6), 255)
                slots[slot] = Picture(
                    slot = slot,
                    fileName = fileName,
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = opacity,
                    divisionWidth = command.params.getOrNull(3)?.coerceIn(1, 64) ?: 1,
                    divisionHeight = command.params.getOrNull(4)?.coerceIn(1, 64) ?: 1,
                    // Engine sub_9988E0 indexes its frame table with pattern - 1.
                    // Keep Picture.pattern zero-based for both compositors.
                    pattern = command.params.getOrNull(5)?.coerceAtLeast(1)?.minus(1) ?: 0,
                    zoom = command.params.getOrNull(9)?.takeIf { it in 0..1000 } ?: 100,
                    angleTenths = command.params.getOrNull(10) ?: 0,
                    // params[15..17] carry R/G/B in the engine's percent scale.
                    // They were previously declared and read by the renderer but
                    // never assigned here, so colour correction could not trigger.
                    colourR = command.params.getOrNull(15)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourG = command.params.getOrNull(16)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourB = command.params.getOrNull(17)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    blendMode = PictureOptions.decode(packed).blendMode,
                    displayType = documentedDisplayType(packed),
                )
                revision++
                true
            }
            else -> false
        }
    }

    /**
     * Resolves a picture file name against the deployment's image folders.
     * Returns the archive path when found, null otherwise.
     */
    fun resolvePath(source: GameDataSource, fileName: String): String? {
        val cleaned = fileName.removePrefix("/").replace("\\", "/")
            .removePrefix("/")
        if (cleaned.contains('\\') || cleaned.isEmpty()) {
            return null
        }
        if (pathCache.containsKey(cleaned)) return pathCache[cleaned]
        val subDirs = listOf(
            "",
            "Picture/",
            "Movie/",
            "Movies/",
            "Video/",
            "scene/",
            "cg/",
            "CG/",
            "SystemGraphic/",
            "SystemFile/",
            "FIcon/",
            "cutin/",
            "hscene/",
            "hword/",
            "Kagura/",
            "DLC_data/",
            "Fog_BackGround/",
            "BattleEffect/",
            "CharaChip/",
            "MapChip/",
        )
        val hasExt = cleaned.contains('.')
        val exts = if (hasExt) listOf("") else listOf("", ".png", ".jpg", ".jpeg", ".bmp", ".webp")

        for (ext in exts) {
            val withExt = "$cleaned$ext"
            for (dir in subDirs) {
                val candidate = "Data/$dir$withExt"
                if (runCatching { source.has(candidate) }.getOrDefault(false)) {
                    pathCache[cleaned] = candidate
                    return candidate
                }
            }
        }
        for (ext in exts) {
            val withExt = "$cleaned$ext"
            for (dir in subDirs) {
                val candidate = "Data/$dir$withExt"
                val matched = caseInsensitivePath(source, candidate)
                if (matched != null) {
                    pathCache[cleaned] = matched
                    return matched
                }
            }
        }
        pathCache[cleaned] = null
        return null
    }

    private fun caseInsensitivePath(source: GameDataSource, relative: String): String? {
        val parts = relative.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var dir = ""
        val resolved = ArrayList<String>(parts.size)
        for (index in parts.indices) {
            val want = parts[index]
            val entries = runCatching { source.list(if (dir.isEmpty()) "" else dir) }.getOrDefault(emptyList())
            val match = entries.firstOrNull { it.equals(want, ignoreCase = true) } ?: return null
            resolved.add(match)
            dir = resolved.joinToString("/")
            if (index == parts.lastIndex) {
                return dir.takeIf { runCatching { source.has(it) }.getOrDefault(false) }
            }
        }
        return null
    }

    companion object {
        private const val MAX_PATH_CACHE = 512
        private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "bmp", "gif", "webp")

        /**
         * wolfrpg-map-parser Options::anchor — bits 12..15 of params[0]
         * (0 top-left, 1 center, 2 bottom-left, 3 top-right, 4 bottom-right).
         * params[5] is the animation pattern, not the anchor.
         */
        internal fun isCenterOrigin(params: IntArray): Boolean {
            val packed = params.getOrNull(0) ?: 0
            return ((packed ushr 12) and 0xF) == 1
        }

        /** Out-of-range opacity (e.g. -1000000 sentinels) means "use default". */
        internal fun normalizeOpacity(raw: Int?, fallback: Int): Int {
            val value = raw ?: return fallback.coerceIn(0, 255)
            return if (value in 0..255) value else fallback.coerceIn(0, 255)
        }

        /**
         * The documented display types. 0 is a normal picture; 4 is
         * お手軽ウィンドウ (easy window / 9-slice). Values outside this set come
         * from synthetic fixtures and are treated as 0.
         */
        internal fun documentedDisplayType(optionWord: Int): Int {
            val low = optionWord and 0xFF
            return if (low in 0..4) low else 0
        }

        internal fun isSquarePrimitive(fileName: String): Boolean =
            fileName.equals("<SQUARE>", ignoreCase = true) ||
                fileName.equals("SQUARE", ignoreCase = true)
    }
}
