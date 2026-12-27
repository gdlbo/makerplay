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
        val tweenZoomYFrom: Int = zoomY,
        val tweenZoomYTo: Int = zoomY,
        val tweenXFrom: Int = x,
        val tweenXTo: Int = x,
        val tweenYFrom: Int = y,
        val tweenYTo: Int = y,
        val tweenAngleFrom: Int = angleTenths,
        val tweenAngleTo: Int = angleTenths,
        /** Erase fade: remove the slot when the tween ends. */
        val tweenEraseAfter: Boolean = false,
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
        val patternCycleOnce: Boolean = false,
        val patternCycleRestore: Int = 0,
        /** Effect 290 draw shift, independent of the picture position. */
        val shiftX: Int = 0,
        val shiftY: Int = 0,
        val shakeFrames: Int = 0,
        val shakeTotal: Int = 0,
        val shakeDx: Int = 0,
        val shakeDy: Int = 0,
        /** Effect 290 auto zoom: percent swing over duration frames. */
        val autoZoomDx: Int = 0,
        val autoZoomDy: Int = 0,
        val autoZoomDuration: Int = 0,
        val autoZoomPhase: Int = 0,
        /** Current flash/flicker colour offset in percent units. */
        val effectColourR: Int = 0,
        val effectColourG: Int = 0,
        val effectColourB: Int = 0,
        val flashR: Int = 0,
        val flashG: Int = 0,
        val flashB: Int = 0,
        val flashFrames: Int = 0,
        val flashTotal: Int = 0,
        val pulseR: Int = 0,
        val pulseG: Int = 0,
        val pulseB: Int = 0,
        val pulseDuration: Int = 0,
        val pulsePhase: Int = 0,
        val pulseSaw: Boolean = false,
        /** One-shot blink (type 17): triangular colour swing, once. */
        val blinkR: Int = 0,
        val blinkG: Int = 0,
        val blinkB: Int = 0,
        val blinkFrames: Int = 0,
        val blinkTotal: Int = 0,
        /** Conversion filters (290 types 21-24 and 26), in application order. */
        val filters: List<PictureFilter> = emptyList(),
        /**
         * Effect 290 type 28 drawing order within the slot's band
         * (negative slots under the map, the rest above it): pictures
         * draw by ascending (zOrder, slot). A fresh show starts at 0.
         */
        val zOrder: Int = 0,
        /** Capture revision for <SCREENSHOT>/<MAP_SCREENSHOT> shows. */
        val captureRevision: Long = 0,
        /** <CUT=...> crop bounds; -1 means no crop. */
        val cutLeft: Int = -1,
        val cutTop: Int = -1,
        val cutRight: Int = -1,
        val cutBottom: Int = -1,
        /**
         * Opcode-290 correction deltas (types 1, 4, 13, 14), kept
         * apart from the show/move values above so the type-25 reset
         * can drop them and land back on exactly what the last
         * show/move set. A fresh show starts neutral; a move keeps
         * them over its new base. All additive: effective = base +
         * delta (colour/opacity clamped).
         */
        val correctionColourR: Int = 0,
        val correctionColourG: Int = 0,
        val correctionColourB: Int = 0,
        /** Type 4 zoom-about-a-centre position shift. */
        val correctionDx: Int = 0,
        val correctionDy: Int = 0,
        val correctionZoomX: Int = 0,
        val correctionZoomY: Int = 0,
        val correctionAngleTenths: Int = 0,
        val correctionOpacity: Int = 0,
    ) {
        /** Position with the type-4 correction, before the draw shift. */
        val effectiveX: Int get() = x + correctionDx
        val effectiveY: Int get() = y + correctionDy
        val effectiveOpacity: Int get() = (opacity + correctionOpacity).coerceIn(0, 255)
        val effectiveZoomX: Int get() = zoom + correctionZoomX
        val effectiveZoomY: Int get() = zoomY + correctionZoomY
        val effectiveAngleTenths: Int get() = angleTenths + correctionAngleTenths
        val effectiveColourR: Int get() = (colourR + correctionColourR).coerceIn(0, 200)
        val effectiveColourG: Int get() = (colourG + correctionColourG).coerceIn(0, 200)
        val effectiveColourB: Int get() = (colourB + correctionColourB).coerceIn(0, 200)
        /** Whether any 290 correction delta is live. */
        val hasCorrections: Boolean
            get() = correctionColourR != 0 || correctionColourG != 0 ||
                correctionColourB != 0 || correctionDx != 0 || correctionDy != 0 ||
                correctionZoomX != 0 || correctionZoomY != 0 ||
                correctionAngleTenths != 0 || correctionOpacity != 0

        /** Draw position including effect shift and shake. */
        // The sign alternates from the start, whatever the parity
        // of the shake duration.
        private val shakeSign: Int
            get() = if ((shakeTotal - shakeFrames) % 2 == 0) 1 else -1
        val drawX: Int get() = effectiveX + shiftX +
            if (shakeFrames > 0) shakeDx * shakeSign else 0
        val drawY: Int get() = effectiveY + shiftY +
            if (shakeFrames > 0) shakeDy * shakeSign else 0
        val drawZoomX: Int get() = effectiveZoomX + autoZoomOffset(autoZoomDx)
        val drawZoomY: Int get() = effectiveZoomY + autoZoomOffset(autoZoomDy)
        private fun autoZoomOffset(swing: Int): Int {
            if (autoZoomDuration <= 0 || swing == 0) return 0
            val triangle = if (autoZoomPhase < autoZoomDuration) {
                autoZoomPhase
            } else {
                autoZoomDuration * 2 - autoZoomPhase
            }
            return swing * triangle / autoZoomDuration
        }

        val centerOrigin: Boolean get() = anchor == 1
    }

    private val slots = LinkedHashMap<Int, Picture>()
    private var captureRevision = 0L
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
     * Negative slots draw under the map, the rest above it; inside a
     * band the manual's larger-number-on-top rule applies, reordered by
     * the type 28 z-order: ascending (zOrder, slot). `slots` is a
     * LinkedHashMap whose order is insertion order, so it must be
     * sorted rather than used directly.
     */
    fun all(): List<Picture> = slots.values.sortedWith(
        compareBy({ if (it.slot < 0) 0 else 1 }, { it.zOrder }, { it.slot }),
    )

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
            divisionWidth = if (picture.divisionWidth > 64 ||
                picture.divisionHeight > 64 || parseShape(picture.fileName) != null
            ) {
                1
            } else {
                picture.divisionWidth.coerceAtLeast(1)
            },
            divisionHeight = if (picture.divisionWidth > 64 ||
                picture.divisionHeight > 64 || parseShape(picture.fileName) != null
            ) {
                1
            } else {
                picture.divisionHeight.coerceAtLeast(1)
            },
            pattern = picture.pattern.coerceAtLeast(0),
            isText = picture.isText,
            anchor = picture.anchor,
            zoom = picture.zoomX,
            zoomY = picture.zoomY,
            angleTenths = picture.angleTenths,
            blendMode = picture.blendMode,
            colourR = picture.colourR,
            colourG = picture.colourG,
            colourB = picture.colourB,
            shiftX = picture.shiftX,
            shiftY = picture.shiftY,
            // A saved window/shape picture's division operands are its
            // pixel box, not a sheet division.
            displayType = if (!picture.isText &&
                (picture.divisionWidth > 64 || picture.divisionHeight > 64)
            ) {
                4
            } else {
                0
            },
            fillWidth = if (picture.divisionWidth > 64 ||
                picture.divisionHeight > 64 || parseShape(picture.fileName) != null
            ) {
                picture.divisionWidth
            } else {
                null
            },
            fillHeight = if (picture.divisionWidth > 64 ||
                picture.divisionHeight > 64 || parseShape(picture.fileName) != null
            ) {
                picture.divisionHeight
            } else {
                null
            },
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
     * Whether a conversion filter applies to this picture: the manual
     * bars string pictures, shapes and video, and a window frame is
     * not a file sheet either. Shapes ride the text flag.
     */
    private fun takesFilter(picture: Picture): Boolean =
        !picture.isText && picture.displayType != 4 &&
            !WolfVideo.isVideoFile(picture.fileName)

    /**
     * Applies a picture effect (opcode 290) to every shown picture in
     * the slot range. Show/move/erase tweening lives in [apply] and
     * [advanceEffects]; corrections here are deltas over the shown
     * values, dropped again by the type-25 reset.
     */
    fun applyEffect(command: EventCommand): Boolean {
        // 290: [options, duration, slotFrom, slotTo, a, b, c]
        // options low nibble = target (0 picture); bits 4-11 = effect
        // type: 0 flash, 1 colour correction add, 2 draw shift, 3 shake,
        // 4 zoom about a centre, 5/6 flicker, 7 auto zoom,
        // 8/9/10 pattern switch once/loop/round-trip, 11 relative
        // position, 12 shift, 13/14 zoom/angle corrections,
        // 15/16 copy/move picture ID, 17 one-shot blink,
        // 18/19/20 video speed/seek/volume (handled by the video
        // overlay, not picture state), 21-24 and 26 conversion
        // filters, 25 reset effects, 27 conversion reset, 28 z-order.
        val options = command.params.getOrNull(0) ?: return false
        val target = options and 0x0F
        if (target != 0) return false
        val effectType = (options ushr 4) and 0xFF
        val a = command.params.getOrNull(2) ?: return false
        val b = command.params.getOrNull(3) ?: a
        val from = minOf(a, b)
        val to = maxOf(a, b)
        if (to - from > 1_000) return false
        val duration = command.params.getOrNull(1)?.coerceAtLeast(0) ?: 0
        val p4 = command.params.getOrNull(4) ?: 0
        val p5 = command.params.getOrNull(5) ?: 0
        val p6 = command.params.getOrNull(6) ?: 0
        if (effectType == 15 || effectType == 16) {
            // Copy/move picture ID: at once, ignoring delay/duration;
            // the destination range may be empty. A missing source or
            // a self-copy alone changes nothing; a move deletes the
            // source outside the destination range. Destinations lose
            // the draw shift, corrections and running effects, which
            // belong to the old slot, not the image.
            val source = slots[p4] ?: return false
            if (p4 == from && p4 == to) return false
            var copied = false
            for (slot in from..to) {
                if (slot == p4) continue
                slots[slot] = source.copy(
                    slot = slot,
                    shiftX = 0, shiftY = 0,
                    correctionColourR = 0, correctionColourG = 0,
                    correctionColourB = 0,
                    correctionDx = 0, correctionDy = 0,
                    correctionZoomX = 0, correctionZoomY = 0,
                    correctionAngleTenths = 0, correctionOpacity = 0,
                    delayFrames = 0, tweenFramesLeft = 0,
                    tweenEraseAfter = false, tweenPatternStep = 0,
                    patternCycleStart = -1, patternCycleEnd = -1,
                    shakeFrames = 0, autoZoomDuration = 0,
                    flashFrames = 0, pulseDuration = 0, blinkFrames = 0,
                    effectColourR = 0, effectColourG = 0, effectColourB = 0,
                    filters = emptyList(),
                )
                copied = true
            }
            if (effectType == 16 && p4 !in from..to) {
                slots.remove(p4)
                copied = true
            }
            if (copied) revision++
            return copied
        }
        var changed = false
        for (slot in from..to) {
            val existing = slots[slot] ?: continue
            val updated = when (effectType) {
                0 -> if (existing.flashFrames > 0 && existing.flashR == p4 &&
                    existing.flashG == p5 && existing.flashB == p6 &&
                    existing.flashTotal == duration.coerceAtLeast(1)
                ) {
                    // Re-issued every redraw; restarting pins the peak.
                    existing
                } else existing.copy(
                    flashR = p4, flashG = p5, flashB = p6,
                    flashFrames = duration.coerceAtLeast(1),
                    flashTotal = duration.coerceAtLeast(1),
                    effectColourR = p4, effectColourG = p5, effectColourB = p6,
                )
                1 -> existing.copy(
                    correctionColourR = (existing.effectiveColourR + p4)
                        .coerceIn(0, 200) - existing.colourR,
                    correctionColourG = (existing.effectiveColourG + p5)
                        .coerceIn(0, 200) - existing.colourG,
                    correctionColourB = (existing.effectiveColourB + p6)
                        .coerceIn(0, 200) - existing.colourB,
                )
                2 -> existing.copy(shiftX = p4, shiftY = p5)
                3 -> existing.copy(
                    shakeFrames = duration.coerceAtLeast(1),
                    shakeTotal = duration.coerceAtLeast(1),
                    shakeDx = p4, shakeDy = p5,
                )
                4 -> {
                    val (cx, cy, rate) = if (command.params.size >= 7) {
                        Triple(p4, p5, p6)
                    } else {
                        Triple(0, 0, p4)
                    }
                    if (rate <= 0) {
                        existing
                    } else {
                        val old = existing.effectiveZoomX.coerceAtLeast(1)
                        existing.copy(
                            correctionDx = cx + (existing.effectiveX - cx) * rate / old -
                                existing.x,
                            correctionDy = cy + (existing.effectiveY - cy) * rate / old -
                                existing.y,
                            correctionZoomX = rate - existing.zoom,
                            correctionZoomY = rate - existing.zoomY,
                        )
                    }
                }
                5, 6 -> if (existing.pulseDuration == duration && duration > 0 &&
                    existing.pulseR == p4 && existing.pulseG == p5 &&
                    existing.pulseB == p6 && existing.pulseSaw == (effectType == 6)
                ) {
                    // Menu scripts re-send the cursor flicker on every
                    // redraw; restarting pins the phase at its peak and
                    // washes the cursor solid white instead of pulsing.
                    existing
                } else existing.copy(
                    pulseR = p4, pulseG = p5, pulseB = p6,
                    pulseDuration = duration,
                    pulsePhase = 0,
                    pulseSaw = effectType == 6,
                    effectColourR = p4, effectColourG = p5, effectColourB = p6,
                )
                7 -> existing.copy(
                    autoZoomDx = p4, autoZoomDy = p5,
                    autoZoomDuration = duration, autoZoomPhase = 0,
                )
                8, 9, 10 -> {
                    val frames = duration.coerceAtLeast(1)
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
                        existing.patternCycleRoundTrip == (effectType == 10) &&
                        existing.patternCycleOnce == (effectType == 8)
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
                            patternCycleOnce = effectType == 8,
                            patternCycleRestore = existing.pattern,
                            patternCycleTimer = 0,
                            patternCycleDuration = frames,
                            tweenPatternStep = 1,
                        )
                    }
                }
                11 -> existing.copy(
                    shiftX = existing.shiftX + p4,
                    shiftY = existing.shiftY + p5,
                )
                12 -> existing.copy(shiftX = p4, shiftY = p5)
                13 -> existing.copy(
                    correctionZoomX = existing.effectiveZoomX * p4 / 100 - existing.zoom,
                    correctionZoomY = existing.effectiveZoomY * p4 / 100 - existing.zoomY,
                )
                14 -> existing.copy(
                    correctionAngleTenths = existing.correctionAngleTenths + p4 * 10,
                )
                17 -> existing.copy(
                    blinkR = p4, blinkG = p5, blinkB = p6,
                    blinkFrames = duration.coerceAtLeast(1),
                    blinkTotal = duration.coerceAtLeast(1),
                    effectColourR = 0, effectColourG = 0, effectColourB = 0,
                )
                // Conversion filters: irreversible, stack until erase
                // or conversion reset (27). Text, shape, window and
                // video pictures take none. Type 26 (level) carries
                // its fourth value in the duration slot.
                21, 22, 23, 24, 26 -> if (takesFilter(existing)) {
                    existing.copy(
                        filters = existing.filters + when (effectType) {
                            21 -> PictureFilter.Hsv(p4, p5, p6)
                            22 -> PictureFilter.Monotone(p4)
                            23 -> PictureFilter.Blur(p4)
                            26 -> PictureFilter.level(p4, p5, p6, duration)
                            else -> PictureFilter.Invert
                        },
                    )
                } else {
                    existing
                }
                // Conversion reset: empties the filter stack, nothing else.
                27 -> existing.copy(filters = emptyList())
                // Drawing order within the slot band.
                28 -> existing.copy(zOrder = p4)
                // Reset effects: shift, shake, auto zoom, flash/flicker,
                // pattern switch and the colour/zoom/angle/opacity
                // corrections go back to neutral, landing on the last
                // show/move values. The conversion filters (below this
                // type in the editor's list) and the z-order stay;
                // filters clear only on type 27.
                25 -> existing.copy(
                    shiftX = 0, shiftY = 0,
                    correctionColourR = 0, correctionColourG = 0,
                    correctionColourB = 0,
                    correctionDx = 0, correctionDy = 0,
                    correctionZoomX = 0, correctionZoomY = 0,
                    correctionAngleTenths = 0, correctionOpacity = 0,
                    shakeFrames = 0,
                    autoZoomDx = 0, autoZoomDy = 0, autoZoomDuration = 0,
                    flashFrames = 0, pulseDuration = 0, blinkFrames = 0,
                    effectColourR = 0, effectColourG = 0, effectColourB = 0,
                    pattern = if (existing.patternCycleStart >= 0) {
                        existing.patternCycleRestore
                    } else {
                        existing.pattern
                    },
                    patternCycleStart = -1, patternCycleEnd = -1,
                    tweenPatternStep = 0,
                )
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
    fun advanceEffects(nonnegativeOnly: Boolean = false) {
        var changed = false
        val erasedSlots = mutableListOf<Int>()
        for ((slot, original) in slots) {
            if (nonnegativeOnly && slot < 0) continue
            var picture = original
            // 発動ディレイ: a delayed tween counts down before it starts, so the
            // picture holds its starting values until the delay expires.
            if (picture.delayFrames > 0) {
                slots[slot] = picture.copy(delayFrames = picture.delayFrames - 1)
                changed = true
                continue
            }
            if (picture.shakeFrames > 0) {
                picture = picture.copy(shakeFrames = picture.shakeFrames - 1)
            }
            if (picture.autoZoomDuration > 0 && (picture.autoZoomDx != 0 || picture.autoZoomDy != 0)) {
                picture = picture.copy(
                    autoZoomPhase = (picture.autoZoomPhase + 1) % (picture.autoZoomDuration * 2),
                )
            }
            if (picture.blinkFrames > 0) {
                val total = picture.blinkTotal.coerceAtLeast(1)
                val elapsed = total - picture.blinkFrames + 1
                // Triangular: neutral at both ends, peak mid-way.
                // Channels pack as (v / 2 + 100) clamped to 0..200,
                // the flicker packing, so the offset swings by
                // (packed - 100) * 2.55 at the peak.
                val strength = (total - kotlin.math.abs(total - 2 * elapsed))
                    .toDouble() / total
                fun blinkOffset(raw: Int): Int {
                    val packed = (raw / 2 + 100).coerceIn(0, 200)
                    return ((packed - 100) * 2.55 * strength).toInt()
                }
                picture = picture.copy(
                    blinkFrames = picture.blinkFrames - 1,
                    effectColourR = blinkOffset(picture.blinkR),
                    effectColourG = blinkOffset(picture.blinkG),
                    effectColourB = blinkOffset(picture.blinkB),
                )
            } else if (picture.flashFrames > 0) {
                val left = picture.flashFrames - 1
                val total = picture.flashTotal.coerceAtLeast(1)
                picture = picture.copy(
                    flashFrames = left,
                    effectColourR = picture.flashR * left / total,
                    effectColourG = picture.flashG * left / total,
                    effectColourB = picture.flashB * left / total,
                )
            } else if (picture.pulseDuration > 0 &&
                (picture.pulseR != 0 || picture.pulseG != 0 || picture.pulseB != 0)
            ) {
                val duration = picture.pulseDuration
                val phase = if (picture.pulseSaw) {
                    (picture.pulsePhase + 1) % duration
                } else {
                    (picture.pulsePhase + 1) % (duration * 2)
                }
                // Flicker A alternates, B decays and repeats; the Rust
                // ColourPulse uses the same phase shapes.
                val strength = if (picture.pulseSaw) {
                    (duration - phase).toDouble() / duration
                } else if (phase < duration) {
                    (duration - phase).toDouble() / duration
                } else {
                    (phase - duration).toDouble() / duration
                }
                picture = picture.copy(
                    pulsePhase = phase,
                    effectColourR = (picture.pulseR * strength).toInt(),
                    effectColourG = (picture.pulseG * strength).toInt(),
                    effectColourB = (picture.pulseB * strength).toInt(),
                )
            }
            if (picture.patternCycleStart >= 0 && picture.tweenPatternStep != 0) {
                val timer = picture.patternCycleTimer + 1
                picture = if (timer < picture.patternCycleDuration.coerceAtLeast(1)) {
                    picture.copy(patternCycleTimer = timer)
                } else {
                    var direction = picture.patternCycleDirection
                    var pattern = picture.pattern + direction
                    var onceDone = false
                    if (pattern > picture.patternCycleEnd) {
                        when {
                            picture.patternCycleOnce -> {
                                pattern = picture.patternCycleRestore
                                onceDone = true
                            }
                            picture.patternCycleRoundTrip -> {
                                direction = -1
                                pattern = (picture.patternCycleEnd - 1)
                                    .coerceAtLeast(picture.patternCycleStart)
                            }
                            else -> pattern = picture.patternCycleStart
                        }
                    } else if (pattern < picture.patternCycleStart) {
                        direction = 1
                        pattern = (picture.patternCycleStart + 1)
                            .coerceAtMost(picture.patternCycleEnd)
                    }
                    picture.copy(
                        pattern = pattern,
                        patternCycleDirection = direction,
                        patternCycleTimer = 0,
                        patternCycleStart = if (onceDone) -1 else picture.patternCycleStart,
                        patternCycleEnd = if (onceDone) -1 else picture.patternCycleEnd,
                        tweenPatternStep = if (onceDone) 0 else picture.tweenPatternStep,
                    )
                }
            }
            var eraseDone = false
            if (picture.tweenFramesLeft > 0 && picture.tweenFramesTotal > 0) {
                val left = picture.tweenFramesLeft - 1
                val done = picture.tweenFramesTotal - left
                fun lerp(from: Int, to: Int): Int = if (left == 0) {
                    to
                } else {
                    from + ((to - from).toLong() * done / picture.tweenFramesTotal).toInt()
                }
                eraseDone = left == 0 && picture.tweenEraseAfter
                // Tween endpoints are effective (on-screen) values; the
                // stored base is effective minus the correction delta.
                picture = picture.copy(
                    x = lerp(picture.tweenXFrom, picture.tweenXTo) - picture.correctionDx,
                    y = lerp(picture.tweenYFrom, picture.tweenYTo) - picture.correctionDy,
                    opacity = lerp(picture.tweenOpacityFrom, picture.tweenOpacityTo) -
                        picture.correctionOpacity,
                    zoom = lerp(picture.tweenZoomFrom, picture.tweenZoomTo) -
                        picture.correctionZoomX,
                    zoomY = lerp(picture.tweenZoomYFrom, picture.tweenZoomYTo) -
                        picture.correctionZoomY,
                    angleTenths = lerp(picture.tweenAngleFrom, picture.tweenAngleTo) -
                        picture.correctionAngleTenths,
                    tweenFramesLeft = left,
                    tweenEraseAfter = picture.tweenEraseAfter && left > 0,
                    effectFrames = left,
                )
            }
            if (eraseDone) {
                erasedSlots += slot
                changed = true
            } else if (picture != original) {
                slots[slot] = picture
                changed = true
            }
        }
        erasedSlots.forEach { slots.remove(it) }
        if (changed) revision++
    }

    /**
     * Puts [target] into its slot, tweening from [previous] (or from
     * transparent for a new slot) over the command's 処理時間.
     */
    private fun showWithTween(
        target: Picture,
        previous: Picture?,
        duration: Int,
        delay: Int,
    ): Picture {
        // Menu scripts re-show the cursor and re-send its flicker on
        // every redraw; dropping the pulse on a same-sheet re-show
        // pins it at its peak and washes the cursor solid white.
        val kept = if (previous != null && previous.fileName == target.fileName) {
            target.copy(
                flashR = previous.flashR, flashG = previous.flashG,
                flashB = previous.flashB, flashFrames = previous.flashFrames,
                flashTotal = previous.flashTotal,
                pulseR = previous.pulseR, pulseG = previous.pulseG,
                pulseB = previous.pulseB, pulseDuration = previous.pulseDuration,
                pulsePhase = previous.pulsePhase, pulseSaw = previous.pulseSaw,
                effectColourR = previous.effectColourR,
                effectColourG = previous.effectColourG,
                effectColourB = previous.effectColourB,
            )
        } else {
            target
        }
        if (duration <= 0 && delay <= 0) return kept
        val target = kept
        val from = previous ?: target.copy(opacity = 0, correctionOpacity = 0)
        // Endpoints are effective values, so a correction on either
        // side does not jump when the tween starts or lands.
        return target.copy(
            x = from.effectiveX - target.correctionDx,
            y = from.effectiveY - target.correctionDy,
            opacity = from.effectiveOpacity - target.correctionOpacity,
            zoom = from.effectiveZoomX - target.correctionZoomX,
            zoomY = from.effectiveZoomY - target.correctionZoomY,
            angleTenths = from.effectiveAngleTenths - target.correctionAngleTenths,
            delayFrames = delay.coerceIn(0, 10_000),
            tweenXFrom = from.effectiveX, tweenXTo = target.effectiveX,
            tweenYFrom = from.effectiveY, tweenYTo = target.effectiveY,
            tweenOpacityFrom = from.effectiveOpacity,
            tweenOpacityTo = target.effectiveOpacity,
            tweenZoomFrom = from.effectiveZoomX, tweenZoomTo = target.effectiveZoomX,
            tweenZoomYFrom = from.effectiveZoomY, tweenZoomYTo = target.effectiveZoomY,
            tweenAngleFrom = from.effectiveAngleTenths,
            tweenAngleTo = target.effectiveAngleTenths,
            tweenFramesLeft = duration.coerceIn(1, 10_000),
            tweenFramesTotal = duration.coerceIn(1, 10_000),
            tweenEraseAfter = false,
        )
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
        val slot = command.params.getOrNull(1)?.coerceIn(-999_999, 999_999) ?: return false
        val fileName = command.strings.firstOrNull()?.takeIf { it.isNotBlank() }
        // Type 2 is text; 3/4 are window pictures (file / file-from-string).
        val looksLikePath = fileName != null && (
            fileName.contains('/') || fileName.contains('\\') ||
                fileName.substringAfterLast('.').lowercase() in IMAGE_EXTS
            )
        val isText = type == 2
        val previous = slots[slot]
        // -1000000 is "same as before", not a value: taking it literally
        // rotated moved pictures by -100000 degrees.
        fun sameOr(raw: Int?, fallback: Int): Int =
            raw?.takeIf { it != -1_000_000 } ?: fallback
        val blendMode = PictureOptions.decode(packed).blendMode.let {
            if (it == PictureBlend.SAME) previous?.blendMode ?: PictureBlend.NORMAL else it
        }
        val zoomMode = (packed ushr 20) and 0xF
        // "Same as before" keeps the shown value. On a move the
        // correction delta rides on top of the base either way, so
        // the fallback is the base; a fresh show has no delta, so it
        // takes the effective value.
        // "Same as before" is the value the slot was heading to, not a
        // mid-tween sample: a window shown fading in and immediately
        // moved with keep-opacity otherwise sticks at opacity 0.
        val tweening = previous != null &&
            (previous.tweenFramesLeft > 0 || previous.delayFrames > 0)
        val keepZoomX = when {
            tweening && process == 1 ->
                previous!!.tweenZoomTo - previous.correctionZoomX
            tweening -> previous!!.tweenZoomTo
            process == 1 -> previous?.zoom
            else -> previous?.effectiveZoomX
        }
        val keepZoomY = when {
            tweening && process == 1 ->
                previous!!.tweenZoomYTo - previous.correctionZoomY
            tweening -> previous!!.tweenZoomYTo
            process == 1 -> previous?.zoomY
            else -> previous?.effectiveZoomY
        }
        val targetZoom = if (zoomMode == 4) {
            keepZoomX ?: 100
        } else {
            command.params.getOrNull(9)?.takeIf { it in 0..1000 } ?: keepZoomX ?: 100
        }
        val targetZoomY = when {
            zoomMode == 4 -> keepZoomY ?: targetZoom
            zoomMode == 3 -> command.params.getOrNull(18)?.takeIf { it in 0..1000 }
                ?: keepZoomY ?: targetZoom
            else -> targetZoom
        }
        val targetAngle = sameOr(
            command.params.getOrNull(10),
            when {
                tweening && process == 1 ->
                    previous!!.tweenAngleTo - previous.correctionAngleTenths
                tweening -> previous!!.tweenAngleTo
                process == 1 -> previous?.angleTenths ?: 0
                else -> previous?.effectiveAngleTenths ?: 0
            },
        )
        val targetOpacity = normalizeOpacity(
            command.params.getOrNull(6),
            when {
                tweening && process == 1 ->
                    previous!!.tweenOpacityTo - previous.correctionOpacity
                tweening -> previous!!.tweenOpacityTo
                process == 1 -> previous?.opacity ?: 255
                else -> previous?.effectiveOpacity ?: 255
            },
        )
        val targetPattern = command.params.getOrNull(5)
            ?.takeIf { it != -1_000_000 }?.coerceAtLeast(1)?.minus(1)
            ?: previous?.pattern ?: 0
        // 処理時間 rides in params[2] on every process; 発動ディレイ
        // is the extended params[13] on show/move.
        val duration = command.params.getOrNull(2)?.coerceIn(0, 10_000) ?: 0
        val delay = command.params.getOrNull(13)?.coerceIn(0, 10_000) ?: 0
        // A relative show (bit 16) offsets from where the slot already
        // sits, so an attack sheet at (0, 0) stays on the character.
        val showRelative = process == 0 && ((packed ushr 16) and 0x01) != 0
        val showOffsetX = if (showRelative) previous?.effectiveX ?: 0 else 0
        val showOffsetY = if (showRelative) previous?.effectiveY ?: 0 else 0
        return when {
            // Process 3 clears the pending processing queue; the picture
            // stays. Erasing it here made windows vanish before redraw.
            process == 3 -> {
                val endpoint = if (packed and 0x0100_0000 != 0) {
                    command.params.getOrNull(2) ?: slot
                } else {
                    slot
                }
                var changed = false
                for (target in minOf(slot, endpoint)..maxOf(slot, endpoint)) {
                    val existing = slots[target] ?: continue
                    if (existing.tweenFramesLeft > 0 || existing.delayFrames > 0) {
                        slots[target] = existing.copy(
                            tweenFramesLeft = 0, delayFrames = 0,
                            tweenEraseAfter = false,
                        )
                        changed = true
                    }
                }
                if (changed) revision++
                changed
            }
            process == 2 || (process == 0 && fileName == null && !isText) -> {
                val endpoint = if (process == 2 && packed and 0x0100_0000 != 0) {
                    command.params.getOrNull(5) ?: slot
                } else {
                    slot
                }
                val eraseDuration = if (process == 2) {
                    command.params.getOrNull(2)?.coerceIn(0, 10_000) ?: 0
                } else {
                    0
                }
                val eraseDelay = if (process == 2) {
                    command.params.getOrNull(3)?.coerceIn(0, 10_000) ?: 0
                } else {
                    0
                }
                var changed = false
                for (target in minOf(slot, endpoint)..maxOf(slot, endpoint)) {
                    val existing = slots[target] ?: continue
                    changed = true
                    if (eraseDuration > 0 || eraseDelay > 0) {
                        // Fade out, then remove (advanceEffects).
                        slots[target] = existing.copy(
                            delayFrames = eraseDelay,
                            // Fold the opacity correction so the fade
                            // really reaches 0 instead of the delta.
                            correctionOpacity = 0,
                            tweenXFrom = existing.effectiveX,
                            tweenXTo = existing.effectiveX,
                            tweenYFrom = existing.effectiveY,
                            tweenYTo = existing.effectiveY,
                            tweenOpacityFrom = existing.effectiveOpacity,
                            tweenOpacityTo = 0,
                            tweenZoomFrom = existing.effectiveZoomX,
                            tweenZoomTo = existing.effectiveZoomX,
                            tweenZoomYFrom = existing.effectiveZoomY,
                            tweenZoomYTo = existing.effectiveZoomY,
                            tweenAngleFrom = existing.effectiveAngleTenths,
                            tweenAngleTo = existing.effectiveAngleTenths,
                            tweenFramesLeft = eraseDuration.coerceAtLeast(1),
                            tweenFramesTotal = eraseDuration.coerceAtLeast(1),
                            tweenEraseAfter = true,
                        )
                    } else {
                        slots.remove(target)
                    }
                }
                if (changed) revision++
                changed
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
                val windowMove = type == 3 || type == 4
                val target = existing.copy(
                    x = x,
                    y = y,
                    // Anchor code 0 in a move means "same as before".
                    anchor = ((packed ushr 12) and 0xF).takeIf { it != 0 } ?: existing.anchor,
                    opacity = targetOpacity,
                    zoom = targetZoom,
                    zoomY = targetZoomY,
                    angleTenths = targetAngle,
                    blendMode = blendMode,
                    // A plain move keeps the shown picture's window box;
                    // a window-form move resizes it.
                    displayType = if (windowMove) 4 else existing.displayType,
                    fillWidth = if (windowMove) {
                        command.params.getOrNull(3)?.takeIf { it > 0 }?.coerceIn(1, 8192)
                            ?: existing.fillWidth
                    } else {
                        existing.fillWidth
                    },
                    fillHeight = if (windowMove) {
                        command.params.getOrNull(4)?.takeIf { it > 0 }?.coerceIn(1, 8192)
                            ?: existing.fillHeight
                    } else {
                        existing.fillHeight
                    },
                )
                slots[slot] = showWithTween(target, existing, duration, delay)
                revision++
                true
            }
            fileName != null && (parseShape(fileName) != null || isScreenshot(fileName)) -> {
                val x = (command.params.getOrNull(7) ?: 0) + showOffsetX
                val y = (command.params.getOrNull(8) ?: 0) + showOffsetY
                val colour = { index: Int ->
                    command.params.getOrNull(index)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL
                }
                val channel = { value: Int ->
                    (255 + PictureBlend.engineColourChannel(value)).coerceIn(0, 255)
                }
                if (isScreenshot(fileName)) captureRevision++
                slots[slot] = showWithTween(Picture(
                    slot = slot,
                    fileName = fileName,
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = targetOpacity,
                    divisionWidth = if (isScreenshot(fileName)) {
                        command.params.getOrNull(3)?.coerceIn(1, 64) ?: 1
                    } else {
                        1
                    },
                    divisionHeight = if (isScreenshot(fileName)) {
                        command.params.getOrNull(4)?.coerceIn(1, 64) ?: 1
                    } else {
                        1
                    },
                    pattern = targetPattern,
                    zoom = targetZoom,
                    zoomY = targetZoomY,
                    angleTenths = targetAngle,
                    colourR = colour(15), colourG = colour(16), colourB = colour(17),
                    blendMode = blendMode,
                    displayType = 0,
                    isText = true,
                    fillWidth = command.params.getOrNull(3)?.takeIf { it != 0 }
                        ?.coerceIn(-4096, 4096),
                    fillHeight = command.params.getOrNull(4)?.takeIf { it != 0 }
                        ?.coerceIn(-4096, 4096),
                    fillColor = (0xFF shl 24) or (channel(colour(15)) shl 16) or
                        (channel(colour(16)) shl 8) or channel(colour(17)),
                    captureRevision = captureRevision,
                ), previous, duration, delay)
                revision++
                true
            }
            isText && fileName != null -> {
                val x = (command.params.getOrNull(7) ?: 0) + showOffsetX
                val y = (command.params.getOrNull(8) ?: 0) + showOffsetY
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
                slots[slot] = showWithTween(Picture(
                    slot = slot,
                    fileName = fileName,
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = targetOpacity,
                    pattern = targetPattern,
                    zoom = targetZoom,
                    zoomY = targetZoomY,
                    angleTenths = targetAngle,
                    colourR = command.params.getOrNull(15)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourG = command.params.getOrNull(16)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourB = command.params.getOrNull(17)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    blendMode = blendMode,
                    isText = true,
                    fillWidth = fillW,
                    fillHeight = fillH,
                    fillColor = fillColor,
                ), previous, duration, delay)
                revision++
                true
            }
            fileName != null -> {
                val cut = parseCut(fileName)
                val x = (command.params.getOrNull(7) ?: 0) + showOffsetX
                val y = (command.params.getOrNull(8) ?: 0) + showOffsetY
                val windowPicture = type == 3 || type == 4 ||
                    (command.params.getOrNull(3) ?: 0) > 64 ||
                    (command.params.getOrNull(4) ?: 0) > 64
                slots[slot] = showWithTween(Picture(
                    slot = slot,
                    fileName = cut?.getOrNull(4) as? String ?: fileName,
                    x = x,
                    y = y,
                    anchor = (packed ushr 12) and 0xF,
                    opacity = targetOpacity,
                    cutLeft = cut?.getOrNull(0) as? Int ?: -1,
                    cutTop = cut?.getOrNull(1) as? Int ?: -1,
                    cutRight = cut?.getOrNull(2) as? Int ?: -1,
                    cutBottom = cut?.getOrNull(3) as? Int ?: -1,
                    divisionWidth = if (windowPicture) 1 else {
                        command.params.getOrNull(3)?.coerceIn(1, 64) ?: 1
                    },
                    divisionHeight = if (windowPicture) 1 else {
                        command.params.getOrNull(4)?.coerceIn(1, 64) ?: 1
                    },
                    // Window pictures (type 3/4) pass their pixel box in
                    // the division operands whatever its size.
                    fillWidth = if (windowPicture) {
                        command.params.getOrNull(3)?.takeIf { it > 0 }?.coerceIn(1, 8192)
                    } else {
                        null
                    },
                    fillHeight = if (windowPicture) {
                        command.params.getOrNull(4)?.takeIf { it > 0 }?.coerceIn(1, 8192)
                    } else {
                        null
                    },
                    // Engine sub_9988E0 indexes its frame table with pattern - 1.
                    // Keep Picture.pattern zero-based for both compositors.
                    pattern = targetPattern,
                    zoom = targetZoom,
                    zoomY = targetZoomY,
                    angleTenths = targetAngle,
                    // params[15..17] carry R/G/B in the engine's percent scale.
                    // They were previously declared and read by the renderer but
                    // never assigned here, so colour correction could not trigger.
                    colourR = command.params.getOrNull(15)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourG = command.params.getOrNull(16)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    colourB = command.params.getOrNull(17)?.takeIf { it != -1_000_000 }
                        ?: PictureBlend.COLOUR_NEUTRAL,
                    blendMode = blendMode,
                    displayType = if (windowPicture) 4 else documentedDisplayType(packed),
                ), previous, duration, delay)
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
        // An empty file name ("ero/") is a script leaving a layer
        // blank, not a missing sheet.
        if (cleaned.contains('\\') || cleaned.substringAfterLast('/').isEmpty()) {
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
        // Scripts name a sheet by one extension while the deployment
        // ships another (a title background asked as .png, stored as
        // .jpg); the named spelling wins, then same-stem images.
        val imageExts = listOf(".png", ".jpg", ".jpeg", ".bmp", ".webp", ".gif")
        val stem = cleaned.substringBeforeLast('.', cleaned)
        val names = if (cleaned.substringAfterLast('/').contains('.')) {
            listOf(cleaned) + imageExts.map { "$stem$it" }.filter { it != cleaned }
        } else {
            listOf(cleaned) + imageExts.map { "$cleaned$it" }
        }

        for (withExt in names) {
            for (dir in subDirs) {
                val candidate = "Data/$dir$withExt"
                if (runCatching { source.has(candidate) }.getOrDefault(false)) {
                    pathCache[cleaned] = candidate
                    return candidate
                }
            }
        }
        for (withExt in names) {
            for (dir in subDirs) {
                val candidate = "Data/$dir$withExt"
                val matched = caseInsensitivePath(source, candidate)
                if (matched != null) {
                    pathCache[cleaned] = matched
                    return matched
                }
            }
        }
        // A leading '$' on the file name is a sheet marker some
        // databases carry; the file on disk may not have it.
        val base = cleaned.substringAfterLast('/')
        if (base.startsWith('$')) {
            val stripped = cleaned.removeSuffix(base) + base.drop(1)
            resolvePath(source, stripped)?.let {
                pathCache[cleaned] = it
                return it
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
            parseShape(fileName)?.startsWith("square") == true

        internal fun isScreenshot(fileName: String): Boolean =
            fileName.equals("<SCREENSHOT>", ignoreCase = true) ||
                fileName.equals("<MAP_SCREENSHOT>", ignoreCase = true)

        internal fun isMapScreenshot(fileName: String): Boolean =
            fileName.equals("<MAP_SCREENSHOT>", ignoreCase = true)

        /**
         * Built-in shape pictures, as the canonical descriptor shared with
         * the Rust compositor (`square`, `tri-up-frame`, `line:3`,
         * `gradx:255:255:255:0:0:0`), or null for a file/text picture.
         */
        internal fun parseShape(fileName: String): String? {
            var text = fileName.trim().uppercase()
            var frame = false
            for (suffix in listOf("<FRAME>", "FRAME")) {
                if (text.endsWith(suffix)) {
                    frame = true
                    text = text.removeSuffix(suffix).trim()
                    break
                }
            }
            if (!text.startsWith("<") || !text.endsWith(">")) return null
            val inner = text.substring(1, text.length - 1)
            fun digitColour(digits: String): List<Int>? {
                if (digits.length != 3 || !digits.all { it.isDigit() }) return null
                return digits.map { (it - '0') * 255 / 9 }
            }
            val frameSuffix = if (frame) "-frame" else ""
            return when {
                inner == "SQUARE" -> "square$frameSuffix"
                inner == "CIRCLE" -> "circle$frameSuffix"
                inner in listOf("TRI-UP", "TRI-DOWN", "TRI-LEFT", "TRI-RIGHT") ->
                    inner.lowercase() + frameSuffix
                !frame && inner == "LINE" -> "line:1"
                !frame && inner.startsWith("LINE-") -> {
                    val thickness = inner.substring(5).toIntOrNull() ?: return null
                    if (thickness in 1..256) "line:$thickness" else null
                }
                !frame && (inner.startsWith("GRADX-") || inner.startsWith("GRADY-")) -> {
                    val parts = inner.substring(6).split("-")
                    if (parts.size != 2) return null
                    val from = digitColour(parts[0]) ?: return null
                    val to = digitColour(parts[1]) ?: return null
                    val axis = if (inner.startsWith("GRADY")) "grady" else "gradx"
                    axis + ":" + (from + to).joinToString(":")
                }
                else -> null
            }
        }

        /** `<CUT=X10-150-Y40-300>path` crop prefix: [left, top, right, bottom, path]. */
        internal fun parseCut(fileName: String): List<Any>? {
            if (!fileName.startsWith("<CUT", ignoreCase = true)) return null
            val close = fileName.indexOf('>')
            if (close < 0) return null
            val spec = fileName.substring(4, close).trimStart('=', '/')
            val path = fileName.substring(close + 1)
            if (path.isBlank()) return null
            fun range(marker: Char): Pair<Int, Int>? {
                val at = spec.uppercase().indexOf(marker)
                if (at < 0) return null
                val tail = spec.substring(at + 1)
                val dash = tail.indexOf('-')
                if (dash < 0) return null
                val first = tail.substring(0, dash).trim().toIntOrNull() ?: return null
                val second = tail.substring(dash + 1).takeWhile { it.isDigit() }
                    .toIntOrNull() ?: return null
                return first to second
            }
            val (left, right) = range('X') ?: return null
            val (top, bottom) = range('Y') ?: return null
            if (right <= left || bottom <= top || left < 0 || top < 0) return null
            return listOf(left, top, right, bottom, path)
        }
    }
}

private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "bmp", "gif", "webp")
