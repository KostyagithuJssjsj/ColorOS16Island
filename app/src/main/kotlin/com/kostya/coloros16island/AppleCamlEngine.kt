package com.kostya.coloros16island

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlendMode
import android.graphics.BlurMaskFilter
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.ceil
import kotlin.math.min

/**
 * Native Android runtime for genuine Apple CoreAnimation (.ca/main.caml) packages.
 *
 * Directly parses and executes Apple's SpringBoard / SystemAperture CAML XML bundles extracted
 * from iOS (24C69 / iPhone 14 Pro D73 & iPhone 15 Pro D83):
 *  - Layer hierarchy: CALayer, CAShapeLayer, CAGradientLayer, CATextLayer, CATransformLayer,
 *    CAPortalLayer (sourceLayer mirroring), CABackdropLayer, and arbitrary layer masks (<mask>).
 *  - Vector CGPath parser: 'm', 'l', 'c', 'h' commands + live path morph interpolation (e.g., Lock shackle).
 *  - CoreAnimation Y-up -> Android Y-down coordinate flip with exact anchorPoint / bounds.origin handling.
 *  - 2D + 3D transforms: scale(sx, sy, sz), rotate(deg), rotate(deg, ax, ay, az) via android.graphics.Camera.
 *  - Compositing filters: destOut, plusL, screenBlendMode, overlayBlendMode.
 *  - Layer filters: gaussianBlur (BlurMaskFilter) and bias (ColorMatrix brightness shift).
 *  - State machine (<states> / <LKState> with basedOn inheritance) & <stateTransitions>:
 *    CASpringAnimation (exact mass/stiffness/damping), CABasicAnimation, CAKeyframeAnimation
 *    (keyTimes, timingFunctions, autoreverses, repeatCount="inf", beginTime, speed).
 *  - Zero external dependencies; completely exception-safe for SystemUI injection.
 */
object AppleCamlEngine {

    // ═════════════════════════════════════════════════════════════════════════
    // IMMUTABLE PARSED CAML DATA MODEL
    // ═════════════════════════════════════════════════════════════════════════

    enum class LayerKind {
        CALAYER, SHAPE, GRADIENT, TEXT, TRANSFORM, PORTAL, BACKDROP, REPLICATOR
    }

    data class PathCmd(
        val op: Char, // 'm', 'l', 'c', 'q', 'h'
        val coords: FloatArray // 2 for m/l, 4 for q, 6 for c, 0 for h
    )

    data class ParsedPath(val cmds: List<PathCmd>) {
        fun buildAndroidPath(out: Path) {
            out.reset()
            for (c in cmds) {
                when (c.op) {
                    'm' -> if (c.coords.size >= 2) out.moveTo(c.coords[0], c.coords[1])
                    'l' -> if (c.coords.size >= 2) out.lineTo(c.coords[0], c.coords[1])
                    'q' -> if (c.coords.size >= 4) out.quadTo(c.coords[0], c.coords[1], c.coords[2], c.coords[3])
                    'c' -> if (c.coords.size >= 6) out.cubicTo(
                        c.coords[0], c.coords[1],
                        c.coords[2], c.coords[3],
                        c.coords[4], c.coords[5]
                    )
                    'h' -> out.close()
                }
            }
        }

        companion object {
            /**
             * Parses Apple CoreAnimation CAML CGPath strings (PostScript / PDF postfix notation):
             *  - "x y m" (moveTo)
             *  - "x y l" (lineTo)
             *  - "x1 y1 x2 y2 q" (quadTo)
             *  - "x1 y1 x2 y2 x3 y3 c" (cubicTo)
             *  - "h" (close)
             */
            fun parse(spec: String?): ParsedPath? {
                if (spec.isNullOrBlank()) return null
                val tokens = spec.trim().split(Regex("\\s+"))
                val out = ArrayList<PathCmd>(tokens.size / 3 + 2)
                val nums = ArrayList<Float>(8)
                for (tok in tokens) {
                    if (tok.length == 1 && tok[0] in charArrayOf('m', 'l', 'c', 'q', 'h')) {
                        when (tok[0]) {
                            'm', 'l' -> {
                                if (nums.size >= 2) {
                                    val n = nums.size
                                    out.add(PathCmd(tok[0], floatArrayOf(nums[n - 2], nums[n - 1])))
                                }
                                nums.clear()
                            }
                            'q' -> {
                                if (nums.size >= 4) {
                                    val n = nums.size
                                    out.add(
                                        PathCmd(
                                            'q',
                                            floatArrayOf(nums[n - 4], nums[n - 3], nums[n - 2], nums[n - 1])
                                        )
                                    )
                                }
                                nums.clear()
                            }
                            'c' -> {
                                if (nums.size >= 6) {
                                    val n = nums.size
                                    out.add(
                                        PathCmd(
                                            'c',
                                            floatArrayOf(
                                                nums[n - 6], nums[n - 5],
                                                nums[n - 4], nums[n - 3],
                                                nums[n - 2], nums[n - 1]
                                            )
                                        )
                                    )
                                }
                                nums.clear()
                            }
                            'h' -> {
                                out.add(PathCmd('h', FloatArray(0)))
                                nums.clear()
                            }
                        }
                    } else {
                        tok.toFloatOrNull()?.let { nums.add(it) }
                    }
                }
                return if (out.isEmpty()) null else ParsedPath(out)
            }

            fun interpolate(a: ParsedPath, b: ParsedPath, t: Float, out: Path) {
                val tc = t.coerceIn(0f, 1f)
                if (a.cmds.size != b.cmds.size) {
                    if (tc < 0.5f) a.buildAndroidPath(out) else b.buildAndroidPath(out)
                    return
                }
                out.reset()
                for (idx in a.cmds.indices) {
                    val ca = a.cmds[idx]
                    val cb = b.cmds[idx]
                    if (ca.op != cb.op || ca.coords.size != cb.coords.size) {
                        if (tc < 0.5f) a.buildAndroidPath(out) else b.buildAndroidPath(out)
                        return
                    }
                    when (ca.op) {
                        'm' -> out.moveTo(
                            ca.coords[0] + (cb.coords[0] - ca.coords[0]) * tc,
                            ca.coords[1] + (cb.coords[1] - ca.coords[1]) * tc
                        )
                        'l' -> out.lineTo(
                            ca.coords[0] + (cb.coords[0] - ca.coords[0]) * tc,
                            ca.coords[1] + (cb.coords[1] - ca.coords[1]) * tc
                        )
                        'q' -> out.quadTo(
                            ca.coords[0] + (cb.coords[0] - ca.coords[0]) * tc,
                            ca.coords[1] + (cb.coords[1] - ca.coords[1]) * tc,
                            ca.coords[2] + (cb.coords[2] - ca.coords[2]) * tc,
                            ca.coords[3] + (cb.coords[3] - ca.coords[3]) * tc
                        )
                        'c' -> out.cubicTo(
                            ca.coords[0] + (cb.coords[0] - ca.coords[0]) * tc,
                            ca.coords[1] + (cb.coords[1] - ca.coords[1]) * tc,
                            ca.coords[2] + (cb.coords[2] - ca.coords[2]) * tc,
                            ca.coords[3] + (cb.coords[3] - ca.coords[3]) * tc,
                            ca.coords[4] + (cb.coords[4] - ca.coords[4]) * tc,
                            ca.coords[5] + (cb.coords[5] - ca.coords[5]) * tc
                        )
                        'h' -> out.close()
                    }
                }
            }
        }
    }

    data class TransformSpec(
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotXRad: Float = 0f,
        val rotYRad: Float = 0f,
        val rotZRad: Float = 0f,
        val tx: Float = 0f,
        val ty: Float = 0f
    )

    data class LayerDef(
        val kind: LayerKind,
        val id: String,
        val name: String,
        val boundsX: Float,
        val boundsY: Float,
        val boundsW: Float,
        val boundsH: Float,
        val posX: Float,
        val posY: Float,
        val anchorX: Float,
        val anchorY: Float,
        val opacity: Float,
        val hidden: Boolean,
        val masksToBounds: Boolean,
        val geometryFlipped: Boolean,
        val cornerRadius: Float,
        val continuousCorners: Boolean,
        val backgroundColor: Int?,
        val borderColor: Int?,
        val borderWidth: Float,
        val transform: TransformSpec,
        val compositingFilter: String?,
        val contentsSrc: String?,
        val contentsMultiplyColor: Int?,
        val beginTime: Float,
        val gaussianBlurRadius: Float,
        val biasAmount: Float,
        val hasBiasFilter: Boolean = false,
        // CAShapeLayer
        val path: ParsedPath?,
        val fillColor: Int?,
        val strokeColor: Int?,
        val lineWidth: Float,
        val lineCap: String?,
        val lineJoin: String?,
        val fillRule: String?,
        // CAGradientLayer
        val gradientColors: List<Int>,
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        // CATextLayer
        val textString: String?,
        val fontSize: Float,
        val foregroundColor: Int?,
        val alignmentMode: String?,
        // CAPortalLayer
        val portalSourceId: String?,
        val matchesPosition: Boolean = false,
        // CAReplicatorLayer
        val instanceCount: Int = 1,
        val instanceTransform: TransformSpec? = null,
        // Hierarchy & static animations
        val mask: LayerDef?,
        val sublayers: List<LayerDef>,
        val staticAnimations: List<AnimationDef>
    )

    enum class AnimKind { SPRING, BASIC, KEYFRAME }

    data class AnimationDef(
        val kind: AnimKind,
        val keyPath: String,
        val duration: Float,
        val beginTime: Float,
        val speed: Float,
        val autoreverses: Boolean,
        val repeatCount: Float, // Float.POSITIVE_INFINITY for "inf"
        val timingFunction: CubicBezierTiming,
        // CASpringAnimation
        val mass: Float,
        val stiffness: Float,
        val damping: Float,
        val initialVelocity: Float,
        // CABasicAnimation
        val fromValue: Any?,
        val toValue: Any?,
        // CAKeyframeAnimation
        val keyTimes: FloatArray?,
        val values: List<Any?>?,
        val timingFunctions: List<CubicBezierTiming>?
    )

    data class StateSetValueDef(
        val targetId: String,
        val keyPath: String,
        val value: Any?
    )

    data class StateAddAnimDef(
        val targetId: String,
        val key: String,
        val anim: AnimationDef
    )

    data class StateDef(
        val name: String,
        val basedOn: String?,
        val setValues: List<StateSetValueDef>,
        val addAnimations: List<StateAddAnimDef>
    )

    data class TransitionElementDef(
        val targetId: String,
        val key: String,
        val anim: AnimationDef
    )

    data class TransitionDef(
        val fromState: String,
        val toState: String,
        val elements: List<TransitionElementDef>
    )

    data class CamlPackageDef(
        val packageName: String,
        val root: LayerDef,
        val states: Map<String, StateDef>,
        val transitions: List<TransitionDef>,
        val bitmaps: Map<String, Bitmap>
    )

    // ═════════════════════════════════════════════════════════════════════════
    // PARSER (XmlPullParser — zero reflection, fast, safe)
    // ═════════════════════════════════════════════════════════════════════════

    fun loadPackage(assets: AssetManager, baseDir: String, packageName: String): CamlPackageDef? {
        return runCatching {
            val camlPath = "$baseDir/$packageName/main.caml"
            val stream: InputStream = assets.open(camlPath)
            val parsed = stream.use { parseStream(it, packageName) } ?: return null
            // Collect referenced image paths and decode bitmaps once
            val neededImgs = LinkedHashSet<String>()
            collectImages(parsed.root, neededImgs)
            val bitmaps = HashMap<String, Bitmap>(neededImgs.size)
            for (rel in neededImgs) {
                runCatching {
                    assets.open("$baseDir/$packageName/$rel").use { imgStream ->
                        val bmp = BitmapFactory.decodeStream(imgStream)
                        if (bmp != null) bitmaps[rel] = bmp
                    }
                }
            }
            parsed.copy(bitmaps = bitmaps)
        }.getOrNull()
    }

    /**
     * Extracts a single genuine Apple CAShapeLayer by [layerName] from a loaded Apple .ca package
     * (e.g. "brightness" or "volume" directly from ControlCenter-PressToExpand.ca) and wraps it
     * as a standalone CamlPackageDef with configurable fillColor states.
     */
    fun extractNamedShapePackage(
        pkg: CamlPackageDef,
        layerName: String,
        stateFillColors: Map<String, Int>
    ): CamlPackageDef? {
        fun findByName(layer: LayerDef): LayerDef? {
            if (layer.kind == LayerKind.SHAPE && layer.name == layerName && layer.path != null) {
                return layer
            }
            for (c in layer.sublayers) {
                findByName(c)?.let { return it }
            }
            return null
        }
        val found = findByName(pkg.root) ?: return null
        val w = found.boundsW.coerceAtLeast(1f)
        val h = found.boundsH.coerceAtLeast(1f)
        val shapeLayer = found.copy(
            id = "#glyph",
            posX = found.boundsX + w * 0.5f,
            posY = found.boundsY + h * 0.5f,
            anchorX = 0.5f,
            anchorY = 0.5f,
            opacity = 1f,
            hidden = false,
            transform = TransformSpec(),
            sublayers = emptyList(),
            staticAnimations = emptyList()
        )
        val rootLayer = LayerDef(
            kind = LayerKind.CALAYER,
            id = "",
            name = "Root Layer",
            boundsX = found.boundsX,
            boundsY = found.boundsY,
            boundsW = w,
            boundsH = h,
            posX = found.boundsX + w * 0.5f,
            posY = found.boundsY + h * 0.5f,
            anchorX = 0.5f,
            anchorY = 0.5f,
            opacity = 1f,
            hidden = false,
            masksToBounds = false,
            geometryFlipped = false,
            cornerRadius = 0f,
            continuousCorners = false,
            backgroundColor = null,
            borderColor = null,
            borderWidth = 0f,
            transform = TransformSpec(),
            compositingFilter = null,
            contentsSrc = null,
            contentsMultiplyColor = null,
            beginTime = 0f,
            gaussianBlurRadius = 0f,
            biasAmount = 0f,
            path = null,
            fillColor = null,
            strokeColor = null,
            lineWidth = 0f,
            lineCap = null,
            lineJoin = null,
            fillRule = null,
            gradientColors = emptyList(),
            startX = 0.5f,
            startY = 0f,
            endX = 0.5f,
            endY = 1f,
            textString = null,
            fontSize = 12f,
            foregroundColor = null,
            alignmentMode = null,
            portalSourceId = null,
            mask = null,
            sublayers = listOf(shapeLayer),
            staticAnimations = emptyList()
        )
        val states = LinkedHashMap<String, StateDef>(stateFillColors.size)
        for ((stateName, col) in stateFillColors) {
            states[stateName] = StateDef(
                name = stateName,
                basedOn = null,
                setValues = listOf(StateSetValueDef("#glyph", "fillColor", col)),
                addAnimations = emptyList()
            )
        }
        return CamlPackageDef(
            packageName = "${pkg.packageName}#$layerName",
            root = rootLayer,
            states = states,
            transitions = emptyList(),
            bitmaps = emptyMap()
        )
    }

    private fun collectImages(layer: LayerDef, out: MutableSet<String>) {
        if (!layer.contentsSrc.isNullOrBlank()) out.add(layer.contentsSrc)
        layer.mask?.let { collectImages(it, out) }
        for (c in layer.sublayers) collectImages(c, out)
    }

    private fun parseStream(input: InputStream, packageName: String): CamlPackageDef? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")

        var rootLayer: LayerDef? = null
        val states = LinkedHashMap<String, StateDef>()
        val transitions = ArrayList<TransitionDef>()

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                val tag = parser.name
                if (isLayerTag(tag) && rootLayer == null) {
                    val result = parseLayer(parser, states, transitions)
                    rootLayer = result
                }
            }
            ev = parser.next()
        }
        val root = rootLayer ?: return null
        return CamlPackageDef(packageName, root, states, transitions, emptyMap())
    }

    private fun isLayerTag(tag: String): Boolean = when (tag) {
        "CALayer", "CAShapeLayer", "CAGradientLayer", "CATextLayer",
        "CATransformLayer", "CAPortalLayer", "CABackdropLayer", "CAReplicatorLayer" -> true
        else -> false
    }

    private fun parseLayer(
        parser: XmlPullParser,
        outStates: MutableMap<String, StateDef>,
        outTransitions: MutableList<TransitionDef>
    ): LayerDef {
        val tag = parser.name
        val kind = when (tag) {
            "CAShapeLayer" -> LayerKind.SHAPE
            "CAGradientLayer" -> LayerKind.GRADIENT
            "CATextLayer" -> LayerKind.TEXT
            "CATransformLayer" -> LayerKind.TRANSFORM
            "CAPortalLayer" -> LayerKind.PORTAL
            "CABackdropLayer" -> LayerKind.BACKDROP
            "CAReplicatorLayer" -> LayerKind.REPLICATOR
            else -> LayerKind.CALAYER
        }

        val id = parser.getAttributeValue(null, "id") ?: ""
        val name = parser.getAttributeValue(null, "name") ?: id
        val bounds = parseFloatList(parser.getAttributeValue(null, "bounds"))
        val bx = bounds.getOrElse(0) { 0f }
        val by = bounds.getOrElse(1) { 0f }
        val bw = bounds.getOrElse(2) { 0f }
        val bh = bounds.getOrElse(3) { 0f }

        val pos = parseFloatList(parser.getAttributeValue(null, "position"))
        val px = pos.getOrElse(0) { 0f }
        val py = pos.getOrElse(1) { 0f }

        val anchor = parseFloatList(parser.getAttributeValue(null, "anchorPoint"))
        val ax = anchor.getOrElse(0) { 0.5f }
        val ay = anchor.getOrElse(1) { 0.5f }

        val opacity = parser.getAttributeValue(null, "opacity").toFiniteFloatOrNull() ?: 1f
        val hidden = isBoolTrue(parser.getAttributeValue(null, "hidden"))
        val masksToBounds = isBoolTrue(parser.getAttributeValue(null, "masksToBounds"))
        val geometryFlipped = isBoolTrue(parser.getAttributeValue(null, "geometryFlipped"))
        val cornerRadius = parser.getAttributeValue(null, "cornerRadius").toFiniteFloatOrNull() ?: 0f
        val continuousCorners = isBoolTrue(parser.getAttributeValue(null, "continuousCorners")) ||
            parser.getAttributeValue(null, "cornerCurve") == "continuous"
        var bgColor = parseColor(parser.getAttributeValue(null, "backgroundColor"))
        var borderColor = parseColor(parser.getAttributeValue(null, "borderColor"))
        val borderWidth = parser.getAttributeValue(null, "borderWidth").toFiniteFloatOrNull() ?: 0f
        val transform = parseTransform(parser.getAttributeValue(null, "transform"))
        val instanceCount = parser.getAttributeValue(null, "instanceCount")?.toIntOrNull() ?: 1
        val instanceTransformAttr = parser.getAttributeValue(null, "instanceTransform")
        val instanceTransform = if (!instanceTransformAttr.isNullOrEmpty()) parseTransform(instanceTransformAttr) else null
        val contentsMultiplyColor = parseColor(parser.getAttributeValue(null, "contentsMultiplyColor"))
        val layerBeginTime = parser.getAttributeValue(null, "beginTime").toFiniteFloatOrNull() ?: 0f
        val matchesPosition = isBoolTrue(parser.getAttributeValue(null, "matchesPosition"))

        // Shape attributes (CoreAnimation CAShapeLayer defaults fillColor to opaque black when omitted)
        val path = ParsedPath.parse(parser.getAttributeValue(null, "path"))
        var fillColor = parseColor(parser.getAttributeValue(null, "fillColor"))
            ?: if (kind == LayerKind.SHAPE) Color.BLACK else null
        var strokeColor = parseColor(parser.getAttributeValue(null, "strokeColor"))
        val lineWidth = parser.getAttributeValue(null, "lineWidth").toFiniteFloatOrNull() ?: 1f
        val lineCap = parser.getAttributeValue(null, "lineCap")
        val lineJoin = parser.getAttributeValue(null, "lineJoin")
        val fillRule = parser.getAttributeValue(null, "fillRule")

        // Gradient attributes
        val startPt = parseFloatList(parser.getAttributeValue(null, "startPoint"))
        val endPt = parseFloatList(parser.getAttributeValue(null, "endPoint"))
        val startX = startPt.getOrElse(0) { 0.5f }
        val startY = startPt.getOrElse(1) { 0f }
        val endX = endPt.getOrElse(0) { 0.5f }
        val endY = endPt.getOrElse(1) { 1f }
        val gradColors = ArrayList<Int>(4)

        // Text attributes
        var textString = parser.getAttributeValue(null, "string")
        val fontSize = parser.getAttributeValue(null, "fontSize").toFiniteFloatOrNull() ?: 24f
        var foregroundColor = parseColor(parser.getAttributeValue(null, "foregroundColor"))
        val alignmentMode = parser.getAttributeValue(null, "alignmentMode")

        var compositingFilter: String? = null
        var contentsSrc: String? = null
        var gaussianBlur = 0f
        var biasAmount = 0.5f
        var hasBiasFilter = false
        var portalSourceId: String? = null
        var maskLayer: LayerDef? = null
        val sublayers = ArrayList<LayerDef>()
        val staticAnims = ArrayList<AnimationDef>()

        val startDepth = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && parser.depth == startDepth) break
            if (ev != XmlPullParser.START_TAG) continue

            when (parser.name) {
                "backgroundColor" -> {
                    parseColor(
                        parser.getAttributeValue(null, "value"),
                        parser.getAttributeValue(null, "opacity")
                    )?.let { bgColor = it }
                    skipElement(parser)
                }
                "borderColor" -> {
                    parseColor(
                        parser.getAttributeValue(null, "value"),
                        parser.getAttributeValue(null, "opacity")
                    )?.let { borderColor = it }
                    skipElement(parser)
                }
                "fillColor" -> {
                    if (parser.getAttributeValue(null, "type") == "nil") {
                        fillColor = null
                    } else {
                        parseColor(
                            parser.getAttributeValue(null, "value"),
                            parser.getAttributeValue(null, "opacity")
                        )?.let { fillColor = it }
                    }
                    skipElement(parser)
                }
                "strokeColor" -> {
                    if (parser.getAttributeValue(null, "type") == "nil") {
                        strokeColor = null
                    } else {
                        parseColor(
                            parser.getAttributeValue(null, "value"),
                            parser.getAttributeValue(null, "opacity")
                        )?.let { strokeColor = it }
                    }
                    skipElement(parser)
                }
                "foregroundColor" -> {
                    parseColor(
                        parser.getAttributeValue(null, "value"),
                        parser.getAttributeValue(null, "opacity")
                    )?.let { foregroundColor = it }
                    skipElement(parser)
                }
                "string" -> {
                    textString = parser.getAttributeValue(null, "value")
                    skipElement(parser)
                }
                "contents" -> {
                    contentsSrc = parser.getAttributeValue(null, "src")
                    skipElement(parser)
                }
                "compositingFilter" -> {
                    compositingFilter = parser.getAttributeValue(null, "filter")
                        ?: parser.getAttributeValue(null, "name")
                    skipElement(parser)
                }
                "sourceLayer" -> {
                    portalSourceId = parser.getAttributeValue(null, "object")
                    skipElement(parser)
                }
                "colors" -> {
                    parseColorsBlock(parser, gradColors)
                }
                "filters" -> {
                    val d = parser.depth
                    while (true) {
                        val fe = parser.next()
                        if (fe == XmlPullParser.END_DOCUMENT || (fe == XmlPullParser.END_TAG && parser.depth == d)) break
                        if (fe == XmlPullParser.START_TAG && parser.name == "CAFilter") {
                            val enabledAttr = parser.getAttributeValue(null, "enabled")
                            val isEnabled = enabledAttr == null || isBoolTrue(enabledAttr)
                            val fn = parser.getAttributeValue(null, "filter") ?: parser.getAttributeValue(null, "name")
                            if (isEnabled) {
                                if (fn == "gaussianBlur") {
                                    gaussianBlur = parser.getAttributeValue(null, "inputRadius").toFiniteFloatOrNull() ?: 0f
                                } else if (fn == "bias") {
                                    hasBiasFilter = true
                                    biasAmount = parser.getAttributeValue(null, "inputAmount").toFiniteFloatOrNull() ?: 0.5f
                                }
                            }
                            skipElement(parser)
                        }
                    }
                }
                "mask" -> {
                    // <mask type="CAShapeLayer" ...> or <mask type="CALayer" ...>
                    maskLayer = parseMaskElement(parser, outStates, outTransitions)
                }
                "sublayers" -> {
                    val d = parser.depth
                    while (true) {
                        val se = parser.next()
                        if (se == XmlPullParser.END_DOCUMENT || (se == XmlPullParser.END_TAG && parser.depth == d)) break
                        if (se == XmlPullParser.START_TAG && isLayerTag(parser.name)) {
                            sublayers.add(parseLayer(parser, outStates, outTransitions))
                        }
                    }
                }
                "animations" -> {
                    val d = parser.depth
                    while (true) {
                        val ae = parser.next()
                        if (ae == XmlPullParser.END_DOCUMENT || (ae == XmlPullParser.END_TAG && parser.depth == d)) break
                        if (ae == XmlPullParser.START_TAG && (parser.name == "p" || parser.name == "animation")) {
                            parseAnimationElement(parser, parser.getAttributeValue(null, "key"))?.let {
                                staticAnims.add(it)
                            }
                        }
                    }
                }
                "states" -> parseStatesBlock(parser, outStates)
                "stateTransitions" -> parseTransitionsBlock(parser, outTransitions)
                else -> skipElement(parser)
            }
        }

        return LayerDef(
            kind = kind,
            id = id,
            name = name,
            boundsX = bx,
            boundsY = by,
            boundsW = bw,
            boundsH = bh,
            posX = px,
            posY = py,
            anchorX = ax,
            anchorY = ay,
            opacity = opacity,
            hidden = hidden,
            masksToBounds = masksToBounds,
            geometryFlipped = geometryFlipped,
            cornerRadius = cornerRadius,
            continuousCorners = continuousCorners,
            backgroundColor = bgColor,
            borderColor = borderColor,
            borderWidth = borderWidth,
            transform = transform,
            compositingFilter = compositingFilter,
            contentsSrc = contentsSrc,
            contentsMultiplyColor = contentsMultiplyColor,
            beginTime = layerBeginTime,
            gaussianBlurRadius = gaussianBlur,
            biasAmount = biasAmount,
            hasBiasFilter = hasBiasFilter,
            path = path,
            fillColor = fillColor,
            strokeColor = strokeColor,
            lineWidth = lineWidth,
            lineCap = lineCap,
            lineJoin = lineJoin,
            fillRule = fillRule,
            gradientColors = gradColors,
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            textString = textString,
            fontSize = fontSize,
            foregroundColor = foregroundColor,
            alignmentMode = alignmentMode,
            portalSourceId = portalSourceId,
            matchesPosition = matchesPosition,
            instanceCount = instanceCount,
            instanceTransform = instanceTransform,
            mask = maskLayer,
            sublayers = sublayers,
            staticAnimations = staticAnims
        )
    }

    private fun parseMaskElement(
        parser: XmlPullParser,
        outStates: MutableMap<String, StateDef>,
        outTransitions: MutableList<TransitionDef>
    ): LayerDef {
        val maskType = parser.getAttributeValue(null, "type") ?: "CALayer"
        val layer = parseLayer(parser, outStates, outTransitions)
        val kind = when (maskType) {
            "CAShapeLayer" -> LayerKind.SHAPE
            "CAGradientLayer" -> LayerKind.GRADIENT
            "CATextLayer" -> LayerKind.TEXT
            else -> LayerKind.CALAYER
        }
        val fixedFill = if (kind == LayerKind.SHAPE && layer.fillColor == null && layer.strokeColor == null) {
            Color.BLACK
        } else {
            layer.fillColor
        }
        return layer.copy(kind = kind, fillColor = fixedFill)
    }

    private fun parseColorsBlock(parser: XmlPullParser, out: MutableList<Int>) {
        val d = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && parser.depth == d)) break
            if (ev == XmlPullParser.START_TAG && parser.name == "CGColor") {
                parseColor(
                    parser.getAttributeValue(null, "value"),
                    parser.getAttributeValue(null, "opacity")
                )?.let { out.add(it) }
                skipElement(parser)
            }
        }
    }

    private fun parseStatesBlock(parser: XmlPullParser, outStates: MutableMap<String, StateDef>) {
        val d = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && parser.depth == d)) break
            if (ev == XmlPullParser.START_TAG && parser.name == "LKState") {
                val stName = parser.getAttributeValue(null, "name") ?: ""
                val basedOn = parser.getAttributeValue(null, "basedOn")
                val setVals = ArrayList<StateSetValueDef>()
                val addAnims = ArrayList<StateAddAnimDef>()
                val sd = parser.depth
                while (true) {
                    val se = parser.next()
                    if (se == XmlPullParser.END_DOCUMENT || (se == XmlPullParser.END_TAG && parser.depth == sd)) break
                    if (se != XmlPullParser.START_TAG) continue
                    when (parser.name) {
                        "LKStateSetValue" -> {
                            val tid = parser.getAttributeValue(null, "targetId") ?: ""
                            val kp = parser.getAttributeValue(null, "keyPath") ?: ""
                            var v: Any? = null
                            val vd = parser.depth
                            while (true) {
                                val ve = parser.next()
                                if (ve == XmlPullParser.END_DOCUMENT || (ve == XmlPullParser.END_TAG && parser.depth == vd)) break
                                if (ve == XmlPullParser.START_TAG && parser.name == "value") {
                                    v = parseTypedValue(parser)
                                    skipElement(parser)
                                }
                            }
                            setVals.add(StateSetValueDef(tid, kp, v))
                        }
                        "LKStateAddAnimation" -> {
                            val tid = parser.getAttributeValue(null, "targetId") ?: ""
                            val key = parser.getAttributeValue(null, "key") ?: ""
                            var anim: AnimationDef? = null
                            val ad = parser.depth
                            while (true) {
                                val ae = parser.next()
                                if (ae == XmlPullParser.END_DOCUMENT || (ae == XmlPullParser.END_TAG && parser.depth == ad)) break
                                if (ae == XmlPullParser.START_TAG && parser.name == "animation") {
                                    anim = parseAnimationElement(parser, key)
                                }
                            }
                            if (anim != null) addAnims.add(StateAddAnimDef(tid, key, anim))
                        }
                    }
                }
                outStates[stName] = StateDef(stName, basedOn, setVals, addAnims)
            }
        }
    }

    private fun parseTransitionsBlock(parser: XmlPullParser, outTransitions: MutableList<TransitionDef>) {
        val d = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && parser.depth == d)) break
            if (ev == XmlPullParser.START_TAG && parser.name == "LKStateTransition") {
                val fromS = parser.getAttributeValue(null, "fromState") ?: "*"
                val toS = parser.getAttributeValue(null, "toState") ?: "*"
                val elems = ArrayList<TransitionElementDef>()
                val td = parser.depth
                while (true) {
                    val te = parser.next()
                    if (te == XmlPullParser.END_DOCUMENT || (te == XmlPullParser.END_TAG && parser.depth == td)) break
                    if (te == XmlPullParser.START_TAG && parser.name == "LKStateTransitionElement") {
                        val tid = parser.getAttributeValue(null, "targetId") ?: ""
                        val key = parser.getAttributeValue(null, "key") ?: ""
                        var anim: AnimationDef? = null
                        val ed = parser.depth
                        while (true) {
                            val ee = parser.next()
                            if (ee == XmlPullParser.END_DOCUMENT || (ee == XmlPullParser.END_TAG && parser.depth == ed)) break
                            if (ee == XmlPullParser.START_TAG && parser.name == "animation") {
                                anim = parseAnimationElement(parser, key)
                            }
                        }
                        if (anim != null) elems.add(TransitionElementDef(tid, key, anim))
                    }
                }
                outTransitions.add(TransitionDef(fromS, toS, elems))
            }
        }
    }

    private fun parseAnimationElement(parser: XmlPullParser, fallbackKey: String?): AnimationDef? {
        val type = parser.getAttributeValue(null, "type") ?: "CABasicAnimation"
        val kind = when (type) {
            "CASpringAnimation" -> AnimKind.SPRING
            "CAKeyframeAnimation" -> AnimKind.KEYFRAME
            else -> AnimKind.BASIC
        }
        val keyPath = parser.getAttributeValue(null, "keyPath") ?: fallbackKey ?: ""
        val duration = parser.getAttributeValue(null, "duration").toFiniteFloatOrNull() ?: 0.35f
        val beginTime = parser.getAttributeValue(null, "beginTime").toFiniteFloatOrNull() ?: 0f
        val speed = parser.getAttributeValue(null, "speed").toFiniteFloatOrNull() ?: 1f
        val autoreverses = isBoolTrue(parser.getAttributeValue(null, "autoreverses"))
        val repeatStr = parser.getAttributeValue(null, "repeatCount")
        val repeatCount = when {
            repeatStr == null -> 1f
            repeatStr.equals("inf", true) || repeatStr.equals("infinity", true) -> Float.POSITIVE_INFINITY
            else -> {
                val parsed = repeatStr.toFiniteFloatOrNull()
                if (parsed == null || parsed <= 0f) 1f else parsed
            }
        }
        val timing = CubicBezierTiming.parse(parser.getAttributeValue(null, "timingFunction"))
        val mass = parser.getAttributeValue(null, "mass").toFiniteFloatOrNull() ?: 1f
        val stiffness = parser.getAttributeValue(null, "stiffness").toFiniteFloatOrNull() ?: 300f
        val damping = parser.getAttributeValue(null, "damping").toFiniteFloatOrNull() ?: 30f
        val initVel = parser.getAttributeValue(null, "velocity").toFiniteFloatOrNull() ?: 0f

        var fromVal: Any? = null
        var toVal: Any? = null
        var keyTimes: FloatArray? = null
        var values: MutableList<Any?>? = null
        var timingFunctions: MutableList<CubicBezierTiming>? = null

        val d = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && parser.depth == d)) break
            if (ev != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "fromValue" -> {
                    fromVal = parseTypedValue(parser)
                    skipElement(parser)
                }
                "toValue" -> {
                    toVal = parseTypedValue(parser)
                    skipElement(parser)
                }
                "keyTimes" -> {
                    val list = ArrayList<Float>()
                    val kd = parser.depth
                    while (true) {
                        val ke = parser.next()
                        if (ke == XmlPullParser.END_DOCUMENT || (ke == XmlPullParser.END_TAG && parser.depth == kd)) break
                        if (ke == XmlPullParser.START_TAG) {
                            parser.getAttributeValue(null, "value")?.toFloatOrNull()?.let { list.add(it) }
                            skipElement(parser)
                        }
                    }
                    keyTimes = list.toFloatArray()
                }
                "values" -> {
                    val list = ArrayList<Any?>()
                    val vd = parser.depth
                    while (true) {
                        val ve = parser.next()
                        if (ve == XmlPullParser.END_DOCUMENT || (ve == XmlPullParser.END_TAG && parser.depth == vd)) break
                        if (ve == XmlPullParser.START_TAG) {
                            list.add(parseElementValue(parser))
                            skipElement(parser)
                        }
                    }
                    values = list
                }
                "timingFunctions" -> {
                    val list = ArrayList<CubicBezierTiming>()
                    val td = parser.depth
                    while (true) {
                        val te = parser.next()
                        if (te == XmlPullParser.END_DOCUMENT || (te == XmlPullParser.END_TAG && parser.depth == td)) break
                        if (te == XmlPullParser.START_TAG && parser.name == "CAMediaTimingFunction") {
                            list.add(CubicBezierTiming.parse(parser.getAttributeValue(null, "value")))
                            skipElement(parser)
                        }
                    }
                    timingFunctions = list
                }
                else -> skipElement(parser)
            }
        }

        return AnimationDef(
            kind = kind,
            keyPath = keyPath,
            duration = duration.coerceAtLeast(0f),
            beginTime = beginTime,
            speed = if (speed <= 0f) 1f else speed,
            autoreverses = autoreverses,
            repeatCount = repeatCount,
            timingFunction = timing,
            mass = mass,
            stiffness = stiffness,
            damping = damping,
            initialVelocity = initVel,
            fromValue = fromVal,
            toValue = toVal,
            keyTimes = keyTimes,
            values = values,
            timingFunctions = timingFunctions
        )
    }

    private fun String?.toFiniteFloatOrNull(): Float? =
        this?.toFloatOrNull()?.takeIf { it.isFinite() }

    private fun isBoolTrue(v: String?): Boolean = v == "true" || v == "1"

    private fun parseTypedValue(parser: XmlPullParser): Any? {
        val type = parser.getAttributeValue(null, "type") ?: ""
        val raw = parser.getAttributeValue(null, "value")
        val op = parser.getAttributeValue(null, "opacity")
        return when (type) {
            "real", "float", "double" -> raw.toFiniteFloatOrNull() ?: 0f
            "integer" -> raw.toFiniteFloatOrNull() ?: 0f
            "bool" -> isBoolTrue(raw)
            "CGColor" -> parseColor(raw, op)
            "CGPoint" -> parseFloatList(raw)
            "CGPath" -> ParsedPath.parse(raw)
            "string" -> raw ?: ""
            else -> raw.toFiniteFloatOrNull() ?: raw
        }
    }

    private fun parseElementValue(parser: XmlPullParser): Any? {
        val tag = parser.name
        val raw = parser.getAttributeValue(null, "value")
        val op = parser.getAttributeValue(null, "opacity")
        return when (tag) {
            "real", "integer" -> raw.toFiniteFloatOrNull() ?: 0f
            "bool" -> isBoolTrue(raw)
            "CGColor" -> parseColor(raw, op)
            "CGPoint" -> parseFloatList(raw)
            "CGPath" -> ParsedPath.parse(raw)
            "string" -> raw ?: ""
            else -> parseTypedValue(parser)
        }
    }

    private fun skipElement(parser: XmlPullParser) {
        val startDepth = parser.depth
        while (true) {
            val ev = parser.next()
            if (ev == XmlPullParser.END_DOCUMENT) return
            if (ev == XmlPullParser.END_TAG && parser.depth == startDepth) return
        }
    }

    private fun parseFloatList(raw: String?): FloatArray {
        if (raw.isNullOrBlank()) return FloatArray(0)
        val parts = raw.trim().split(Regex("\\s+"))
        val out = FloatArray(parts.size)
        for (i in parts.indices) out[i] = parts[i].toFiniteFloatOrNull() ?: 0f
        return out
    }

    /**
     * Parses Apple CAML color strings with optional XML `opacity` attribute:
     *  - "r g b" (Display-P3 / sRGB floats, clamped to [0, 1])
     *  - "r g b a"
     *  - "g" or "g a" (grayscale)
     */
    fun parseColor(raw: String?, opacityAttr: String? = null): Int? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(Regex("\\s+"))
        if (parts.isEmpty()) return null
        val f = FloatArray(parts.size)
        for (i in parts.indices) {
            val v = parts[i].toFiniteFloatOrNull() ?: return null
            f[i] = v
        }
        val opMult = opacityAttr.toFiniteFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        return when (f.size) {
            1 -> {
                val g = (f[0].coerceIn(0f, 1f) * 255f).toInt()
                Color.argb((255f * opMult).toInt().coerceIn(0, 255), g, g, g)
            }
            2 -> {
                val g = (f[0].coerceIn(0f, 1f) * 255f).toInt()
                val a = (f[1].coerceIn(0f, 1f) * opMult * 255f).toInt().coerceIn(0, 255)
                Color.argb(a, g, g, g)
            }
            3 -> Color.argb(
                (255f * opMult).toInt().coerceIn(0, 255),
                (f[0].coerceIn(0f, 1f) * 255f).toInt(),
                (f[1].coerceIn(0f, 1f) * 255f).toInt(),
                (f[2].coerceIn(0f, 1f) * 255f).toInt()
            )
            else -> Color.argb(
                (f[3].coerceIn(0f, 1f) * opMult * 255f).toInt().coerceIn(0, 255),
                (f[0].coerceIn(0f, 1f) * 255f).toInt(),
                (f[1].coerceIn(0f, 1f) * 255f).toInt(),
                (f[2].coerceIn(0f, 1f) * 255f).toInt()
            )
        }
    }

    private fun parseTransform(raw: String?): TransformSpec {
        if (raw.isNullOrBlank()) return TransformSpec()
        var sx = 1f
        var sy = 1f
        var rx = 0f
        var ry = 0f
        var rz = 0f
        var tx = 0f
        var ty = 0f
        val regex = Regex("(scale|rotate|translate)\\(([^)]+)\\)")
        for (m in regex.findAll(raw)) {
            val fn = m.groupValues[1]
            val args = m.groupValues[2].split(',').map { it.trim() }
            if (fn == "scale") {
                val a0 = args.getOrNull(0).toFiniteFloatOrNull() ?: 1f
                val a1 = args.getOrNull(1).toFiniteFloatOrNull() ?: a0
                sx *= a0
                sy *= a1
            } else if (fn == "translate") {
                tx += args.getOrNull(0).toFiniteFloatOrNull() ?: 0f
                ty += args.getOrNull(1).toFiniteFloatOrNull() ?: 0f
            } else if (fn == "rotate") {
                val angStr = args.getOrNull(0) ?: "0"
                val rad = if (angStr.endsWith("deg")) {
                    Math.toRadians((angStr.removeSuffix("deg").toFiniteFloatOrNull() ?: 0f).toDouble()).toFloat()
                } else {
                    angStr.toFiniteFloatOrNull() ?: 0f
                }
                if (args.size >= 4) {
                    val ax = args[1].toFiniteFloatOrNull() ?: 0f
                    val ay = args[2].toFiniteFloatOrNull() ?: 0f
                    val az = args[3].toFiniteFloatOrNull() ?: 0f
                    val len = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
                    if (len > 1e-6f) {
                        rx += rad * (ax / len)
                        ry += rad * (ay / len)
                        rz += rad * (az / len)
                    }
                } else {
                    rz += rad
                }
            }
        }
        return TransformSpec(sx, sy, rx, ry, rz, tx, ty)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // LIVE ANIMATED INSTANCE
    // ═════════════════════════════════════════════════════════════════════════

    private class LayerRuntime(val def: LayerDef) {
        var boundsW: Float = def.boundsW
        var boundsH: Float = def.boundsH
        var posX: Float = def.posX
        var posY: Float = def.posY
        var opacity: Float = def.opacity
        var hidden: Boolean = def.hidden
        var cornerRadius: Float = def.cornerRadius
        var borderWidth: Float = def.borderWidth
        var backgroundColor: Int? = def.backgroundColor
        var borderColor: Int? = def.borderColor
        var fillColor: Int? = def.fillColor
        var strokeColor: Int? = def.strokeColor
        var foregroundColor: Int? = def.foregroundColor
        var scaleX: Float = def.transform.scaleX
        var scaleY: Float = def.transform.scaleY
        var rotXRad: Float = def.transform.rotXRad
        var rotYRad: Float = def.transform.rotYRad
        var rotZRad: Float = def.transform.rotZRad
        var gaussianBlur: Float = def.gaussianBlurRadius
        var biasAmount: Float = def.biasAmount
        var path: ParsedPath? = def.path
        var morphFromPath: ParsedPath? = null
        var morphToPath: ParsedPath? = null
        var morphProgress: Float = 1f
        var gradientColors: IntArray = def.gradientColors.toIntArray()
        var textString: String? = def.textString

        var mask: LayerRuntime? = null
        val sublayers = ArrayList<LayerRuntime>(def.sublayers.size)
        val cachedPath = Path()
        var pathDirty = true
        var cachedBlurNode: RenderNode? = null
        var cachedGpuBlurEffect: RenderEffect? = null
        var cachedGpuBlurRadius: Float = -1f
        var gpuBlurActiveInPass: Boolean = false

        fun resetToDef() {
            boundsW = def.boundsW
            boundsH = def.boundsH
            posX = def.posX
            posY = def.posY
            opacity = def.opacity
            hidden = def.hidden
            cornerRadius = def.cornerRadius
            borderWidth = def.borderWidth
            backgroundColor = def.backgroundColor
            borderColor = def.borderColor
            fillColor = def.fillColor
            strokeColor = def.strokeColor
            foregroundColor = def.foregroundColor
            scaleX = def.transform.scaleX
            scaleY = def.transform.scaleY
            rotXRad = def.transform.rotXRad
            rotYRad = def.transform.rotYRad
            rotZRad = def.transform.rotZRad
            gaussianBlur = def.gaussianBlurRadius
            biasAmount = def.biasAmount
            path = def.path
            morphFromPath = null
            morphToPath = null
            morphProgress = 1f
            gradientColors = def.gradientColors.toIntArray()
            textString = def.textString
            pathDirty = true
        }

        // Cached Skia render objects to avoid per-frame native allocations
        var cachedBlurRadius: Float = -1f
        var cachedBlurFilter: BlurMaskFilter? = null
        var cachedBiasVal: Float = Float.NaN
        var cachedBiasFilter: ColorMatrixColorFilter? = null
        var cachedMulColor: Int = 0
        var cachedMulFilter: PorterDuffColorFilter? = null
        var cachedGradKey: Long = 0L
        var cachedGradShader: LinearGradient? = null
    }

    private class ActiveAnim(
        val target: LayerRuntime,
        val targetId: String,
        val keyPath: String,
        val def: AnimationDef,
        var elapsed: Double = 0.0,
        val fromVal: Any?,
        val toVal: Any?,
        val spring: AppleSpringState? = null,
        val springY: AppleSpringState? = null,
        var finished: Boolean = false,
        val isStatic: Boolean = false
    )

    class CamlInstance(val pkg: CamlPackageDef) {
        private val rootRt: LayerRuntime
        private val byId = HashMap<String, LayerRuntime>()
        private val activeAnims = ArrayList<ActiveAnim>()
        private val dynamicOverrides = HashMap<Pair<String, String>, Any>()

        var currentState: String = ""
            private set

        // Reusable zero-alloc drawing helpers
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        private val tmpRect = RectF()
        private val tmpPath = Path()
        private val camera3d = Camera()
        private val matrix3d = Matrix()

        init {
            rootRt = buildRuntime(pkg.root)
            // Kick off any static animations baked onto layers (including nameless-ID layers)
            installStaticAnimations(rootRt)
        }

        private fun buildRuntime(def: LayerDef): LayerRuntime {
            val rt = LayerRuntime(def)
            if (def.id.isNotEmpty()) byId[def.id] = rt
            if (def.name.isNotEmpty() && !byId.containsKey(def.name)) byId[def.name] = rt
            def.mask?.let { rt.mask = buildRuntime(it) }
            for (c in def.sublayers) rt.sublayers.add(buildRuntime(c))
            return rt
        }

        private fun installStaticAnimations(rt: LayerRuntime) {
            val tid = rt.def.id.ifEmpty { rt.def.name }
            for (anim in rt.def.staticAnimations) {
                startDirectAnimFor(rt, tid, anim, isStatic = true)
            }
            rt.mask?.let { installStaticAnimations(it) }
            for (c in rt.sublayers) installStaticAnimations(c)
        }

        private fun bakeActivePathMorphs() {
            for (a in activeAnims) {
                if (!a.isStatic && a.keyPath == "path") {
                    val rt = a.target
                    val mt = rt.morphToPath
                    if (mt != null) {
                        rt.path = mt
                        rt.morphFromPath = null
                        rt.morphToPath = null
                        rt.morphProgress = 1f
                        rt.pathDirty = true
                    }
                }
            }
        }

        private fun valuesEqual(a: Any?, b: Any?): Boolean {
            if (a === b) return true
            if (a is Float && b is Float) return abs(a - b) < 1e-4f
            if (a is FloatArray && b is FloatArray) {
                return a.size >= 2 && b.size >= 2 && abs(a[0] - b[0]) < 1e-4f && abs(a[1] - b[1]) < 1e-4f
            }
            return a == b
        }

        private fun addOrReplaceAnim(anim: ActiveAnim) {
            activeAnims.removeAll { it.target === anim.target && it.keyPath == anim.keyPath && it.isStatic == anim.isStatic }
            activeAnims.add(anim)
        }

        /**
         * Transitions smoothly to the given Apple CAML state (e.g. "silent" -> "ringer", "Locked" -> "Unlocked",
         * "ON" -> "OFF", "green", "breathe", "Faceid", "success", "lowbattery", "lpm").
         */
        fun setState(stateName: String, animated: Boolean = true) {
            if (animated && stateName == currentState) return
            val prevState = currentState
            val resolvedTargets = resolveStateTargets(stateName)
            currentState = stateName

            // Bake any interrupted CGPath morph before reading snapshots so shackles never snap back
            bakeActivePathMorphs()

            // Collect ALL keys that may change (new state, previous state, and any in-flight reverting anims)
            val allModifiedKeys = LinkedHashSet<Pair<String, String>>()
            allModifiedKeys.addAll(resolvedTargets.keys)
            if (prevState.isNotEmpty()) {
                allModifiedKeys.addAll(resolveStateTargets(prevState).keys)
            }
            for (a in activeAnims) {
                if (!a.isStatic && a.targetId.isNotEmpty()) {
                    allModifiedKeys.add(a.targetId to a.keyPath)
                }
            }

            // Snapshot current values for ALL modified keys BEFORE any writeProperty runs
            val prevSnapshot = HashMap<Pair<String, String>, Any?>(allModifiedKeys.size)
            for (k in allModifiedKeys) {
                val rt = byId[k.first] ?: continue
                prevSnapshot[k] = readProperty(rt, k.second)
            }

            // Clear previous non-static state/transition animations (preserve baked static layer <animations>)
            activeAnims.removeAll { !it.isStatic }

            if (!animated) {
                resetAllToBase()
                for ((key, value) in resolvedTargets) {
                    val rt = byId[key.first] ?: continue
                    writeProperty(rt, key.second, value)
                }
                applyDynamicOverrides()
                installStateAddAnimations(stateName)
                return
            }

            // Match Apple <LKStateTransition> rules: merge (fromState -> *), (* -> toState), and exact (fromState -> toState)
            val matchedTransitions = findMatchingTransitions(prevState, stateName)
            val animByTargetKey = HashMap<Pair<String, String>, AnimationDef>()
            for (tr in matchedTransitions) {
                for (el in tr.elements) {
                    animByTargetKey[el.targetId to el.key] = el.anim
                }
            }

            for (k in allModifiedKeys) {
                val rt = byId[k.first] ?: continue
                val fromV = prevSnapshot[k] ?: readProperty(rt, k.second)
                val toV = if (resolvedTargets.containsKey(k)) {
                    resolvedTargets[k]
                } else {
                    readBaseProperty(rt.def, k.second)
                }
                val trAnim = animByTargetKey[k]
                val isKeyframeOrRepeating = trAnim != null &&
                    (trAnim.kind == AnimKind.KEYFRAME || trAnim.repeatCount.isInfinite() || trAnim.autoreverses)
                if (trAnim != null && (!valuesEqual(fromV, toV) || isKeyframeOrRepeating)) {
                    startTransitionAnim(rt, k.first, k.second, trAnim, fromV, toV)
                } else {
                    writeProperty(rt, k.second, toV)
                }
            }

            // Also run any transition elements whose key wasn't in resolvedTargets (e.g. keyframe bounce / breathe!)
            for (tr in matchedTransitions) {
                for (el in tr.elements) {
                    val pair = el.targetId to el.key
                    if (!allModifiedKeys.contains(pair)) {
                        val rt = byId[el.targetId] ?: continue
                        val cur = readProperty(rt, el.key)
                        startTransitionAnim(rt, el.targetId, el.key, el.anim, cur, cur)
                    }
                }
            }

            applyDynamicOverrides()
            installStateAddAnimations(stateName)
        }

        /**
         * Overrides a specific layer property dynamically (e.g. live battery Fill width or percentage text).
         */
        fun setDynamicValue(targetId: String, keyPath: String, value: Any) {
            dynamicOverrides[targetId to keyPath] = value
            val rt = byId[targetId] ?: return
            writeProperty(rt, keyPath, value)
        }

        private fun applyDynamicOverrides() {
            for ((k, v) in dynamicOverrides) {
                val rt = byId[k.first] ?: continue
                writeProperty(rt, k.second, v)
            }
        }

        private fun resetAllToBase() {
            fun walk(rt: LayerRuntime) {
                rt.resetToDef()
                rt.mask?.let { walk(it) }
                for (c in rt.sublayers) walk(c)
            }
            walk(rootRt)
        }

        private fun resolveStateTargets(stateName: String): Map<Pair<String, String>, Any?> {
            val out = LinkedHashMap<Pair<String, String>, Any?>()
            val chain = ArrayList<StateDef>()
            var cur = pkg.states[stateName]
            var guard = 0
            while (cur != null && guard++ < 8) {
                chain.add(cur)
                cur = if (!cur.basedOn.isNullOrEmpty()) pkg.states[cur.basedOn] else null
            }
            // Apply from base ancestor down to concrete state
            for (i in chain.indices.reversed()) {
                for (sv in chain[i].setValues) {
                    // Prevent competing position vs position.x/position.y animations (e.g. FaceID-Trailing.ca)
                    if (sv.keyPath == "position") {
                        out.remove(sv.targetId to "position.x")
                        out.remove(sv.targetId to "position.y")
                    }
                    out[sv.targetId to sv.keyPath] = sv.value
                }
            }
            return out
        }

        private fun installStateAddAnimations(stateName: String, visited: MutableSet<String> = HashSet()) {
            if (visited.size >= 8 || !visited.add(stateName)) return
            val st = pkg.states[stateName] ?: return
            if (!st.basedOn.isNullOrEmpty()) installStateAddAnimations(st.basedOn, visited)
            for (aa in st.addAnimations) {
                val rt = byId[aa.targetId] ?: continue
                startDirectAnimFor(rt, aa.targetId, aa.anim, isStatic = false)
            }
        }

        private fun findMatchingTransitions(fromState: String, toState: String): List<TransitionDef> {
            val out = ArrayList<TransitionDef>(3)
            // CoreAnimation precedence: (fromState -> *) < (* -> toState) < (fromState -> toState)
            for (tr in pkg.transitions) {
                if (fromState.isNotEmpty() && tr.fromState == fromState && tr.toState == "*") out.add(tr)
            }
            for (tr in pkg.transitions) {
                if (tr.fromState == "*" && tr.toState == toState) out.add(tr)
            }
            for (tr in pkg.transitions) {
                if (tr.fromState == fromState && tr.toState == toState) out.add(tr)
            }
            return out
        }

        private fun startDirectAnimFor(rt: LayerRuntime, targetId: String, anim: AnimationDef, isStatic: Boolean) {
            val cur = readProperty(rt, anim.keyPath)
            val fromV = anim.fromValue ?: cur
            val toV = anim.toValue ?: cur
            val phaseOffset = if (rt.def.beginTime < 0f) (-rt.def.beginTime).toDouble() else 0.0
            addOrReplaceAnim(ActiveAnim(rt, targetId, anim.keyPath, anim, phaseOffset, fromV, toV, isStatic = isStatic))
        }

        private fun startTransitionAnim(
            rt: LayerRuntime,
            targetId: String,
            keyPath: String,
            anim: AnimationDef,
            fromV: Any?,
            toV: Any?
        ) {
            if (anim.kind == AnimKind.SPRING) {
                when {
                    fromV is Float && toV is Float -> {
                        val sp = AppleSpringState(
                            value = fromV,
                            target = toV,
                            mass = anim.mass,
                            stiffness = anim.stiffness,
                            damping = anim.damping,
                            velocity = anim.initialVelocity
                        )
                        addOrReplaceAnim(ActiveAnim(rt, targetId, keyPath, anim, 0.0, fromV, toV, spring = sp))
                    }
                    fromV is FloatArray && toV is FloatArray && fromV.size >= 2 && toV.size >= 2 -> {
                        val spX = AppleSpringState(fromV[0], toV[0], anim.mass, anim.stiffness, anim.damping)
                        val spY = AppleSpringState(fromV[1], toV[1], anim.mass, anim.stiffness, anim.damping)
                        addOrReplaceAnim(ActiveAnim(rt, targetId, keyPath, anim, 0.0, fromV, toV, spring = spX, springY = spY))
                    }
                    fromV is ParsedPath && toV is ParsedPath -> {
                        val sp = AppleSpringState(0f, 1f, anim.mass, anim.stiffness, anim.damping)
                        addOrReplaceAnim(ActiveAnim(rt, targetId, keyPath, anim, 0.0, fromV, toV, spring = sp))
                    }
                    else -> {
                        val sp = AppleSpringState(0f, 1f, anim.mass, anim.stiffness, anim.damping)
                        addOrReplaceAnim(ActiveAnim(rt, targetId, keyPath, anim, 0.0, fromV, toV, spring = sp))
                    }
                }
            } else {
                addOrReplaceAnim(ActiveAnim(rt, targetId, keyPath, anim, 0.0, anim.fromValue ?: fromV, anim.toValue ?: toV))
            }
        }

        /**
         * Advances all active CoreAnimation springs, basic animations, and keyframe animations.
         * Returns true if any animation is still running (needs another frame).
         */
        fun step(dtSec: Float): Boolean {
            if (activeAnims.isEmpty()) return false
            val dt = dtSec.coerceIn(0.001f, 0.033f)
            var anyAlive = false
            val it = activeAnims.iterator()
            while (it.hasNext()) {
                val a = it.next()
                val rt = a.target
                a.elapsed += dt.toDouble()
                val localT = ((a.elapsed - a.def.beginTime.toDouble()) * a.def.speed.toDouble()).toFloat()
                if (localT < 0f) {
                    anyAlive = true
                    continue
                }
                when (a.def.kind) {
                    AnimKind.SPRING -> {
                        val sp = a.spring
                        if (sp != null) {
                            val maxSpringSec = if (a.def.duration > 0f) max(a.def.duration * 2.5f, 2.5f) else 4.0f
                            val timedOut = localT >= maxSpringSec
                            val active1 = if (timedOut) { sp.value = sp.target; sp.velocity = 0f; false } else sp.step(dt * a.def.speed)
                            val spY = a.springY
                            if (spY != null) {
                                val active2 = if (timedOut) { spY.value = spY.target; spY.velocity = 0f; false } else spY.step(dt * a.def.speed)
                                writeProperty(rt, a.keyPath, floatArrayOf(sp.value, spY.value))
                                if (!active1 && !active2) a.finished = true
                            } else if (a.fromVal is Float && a.toVal is Float) {
                                writeProperty(rt, a.keyPath, sp.value)
                                if (!active1) a.finished = true
                            } else if (a.fromVal is ParsedPath && a.toVal is ParsedPath) {
                                rt.morphFromPath = a.fromVal
                                rt.morphToPath = a.toVal
                                rt.morphProgress = sp.value.coerceIn(0f, 1f)
                                rt.pathDirty = true
                                if (!active1) {
                                    rt.path = a.toVal
                                    rt.morphFromPath = null
                                    rt.morphToPath = null
                                    rt.morphProgress = 1f
                                    a.finished = true
                                }
                            } else {
                                applyInterpolated(rt, a.keyPath, a.fromVal, a.toVal, sp.value.coerceIn(0f, 1f))
                                if (!active1) a.finished = true
                            }
                        } else {
                            a.finished = true
                        }
                    }
                    AnimKind.BASIC -> {
                        val prog = computeCycleProgress(localT, a.def)
                        if (prog.second) a.finished = true
                        val eased = a.def.timingFunction.evaluate(prog.first)
                        applyInterpolated(rt, a.keyPath, a.fromVal, a.toVal, eased)
                        wrapInfiniteElapsed(a, localT)
                    }
                    AnimKind.KEYFRAME -> {
                        val prog = computeCycleProgress(localT, a.def)
                        if (prog.second) a.finished = true
                        evaluateKeyframe(rt, a, prog.first)
                        wrapInfiniteElapsed(a, localT)
                    }
                }
                if (a.finished) it.remove() else anyAlive = true
            }
            applyDynamicOverrides()
            return anyAlive
        }

        private fun wrapInfiniteElapsed(a: ActiveAnim, localT: Float) {
            if (!a.def.repeatCount.isInfinite()) return
            val dur = a.def.duration
            if (dur <= 0f) return
            val cycleDur = (if (a.def.autoreverses) dur * 2.0 else dur.toDouble())
            if (localT > cycleDur * 100.0 && a.def.speed > 0f) {
                val periodParent = cycleDur / a.def.speed.toDouble()
                a.elapsed = a.def.beginTime.toDouble() + ((a.elapsed - a.def.beginTime.toDouble()) % periodParent)
            }
        }

        private fun computeCycleProgress(localT: Float, def: AnimationDef): Pair<Float, Boolean> {
            val dur = def.duration
            if (dur <= 0f) return 1f to true
            val cycleDur = if (def.autoreverses) dur * 2f else dur
            val totalDur = if (def.repeatCount.isInfinite()) Float.POSITIVE_INFINITY else cycleDur * def.repeatCount
            val done = localT >= totalDur
            val clamped = min(localT, totalDur)
            val inCycle = if (done && !def.repeatCount.isInfinite()) {
                if (def.autoreverses) 0f else dur
            } else {
                clamped % cycleDur
            }
            val norm = if (def.autoreverses && inCycle > dur) {
                1f - ((inCycle - dur) / dur).coerceIn(0f, 1f)
            } else {
                (inCycle / dur).coerceIn(0f, 1f)
            }
            return norm to done
        }

        private fun evaluateKeyframe(rt: LayerRuntime, a: ActiveAnim, normT: Float) {
            val vals = a.def.values
            if (vals.isNullOrEmpty()) return
            if (vals.size == 1) {
                writeProperty(rt, a.keyPath, vals[0])
                return
            }
            val kt = a.def.keyTimes
            val n = vals.size
            // Find segment [i, i+1]
            var idx = 0
            for (i in 0 until n - 1) {
                val t0 = kt?.getOrElse(i) { i.toFloat() / (n - 1) } ?: (i.toFloat() / (n - 1))
                val t1 = kt?.getOrElse(i + 1) { (i + 1).toFloat() / (n - 1) } ?: ((i + 1).toFloat() / (n - 1))
                if (normT >= t0 && normT <= t1) {
                    idx = i
                    val span = (t1 - t0).coerceAtLeast(1e-4f)
                    val localFrac = ((normT - t0) / span).coerceIn(0f, 1f)
                    val tf = a.def.timingFunctions?.getOrNull(i) ?: a.def.timingFunction
                    val eased = tf.evaluate(localFrac)
                    applyInterpolated(rt, a.keyPath, vals[i], vals[i + 1], eased)
                    return
                }
                if (normT > t1) idx = i + 1
            }
            writeProperty(rt, a.keyPath, vals[idx.coerceIn(0, n - 1)])
        }

        private fun applyInterpolated(rt: LayerRuntime, keyPath: String, fromV: Any?, toV: Any?, t: Float) {
            when {
                fromV is Float && toV is Float -> writeProperty(rt, keyPath, fromV + (toV - fromV) * t)
                fromV is Int && toV is Int -> writeProperty(rt, keyPath, ColorSpring.lerpColor(fromV, toV, t))
                fromV is Int && toV == null -> writeProperty(rt, keyPath, ColorSpring.lerpColor(fromV, fromV and 0x00FFFFFF, t))
                fromV == null && toV is Int -> writeProperty(rt, keyPath, ColorSpring.lerpColor(toV and 0x00FFFFFF, toV, t))
                fromV is FloatArray && toV is FloatArray && fromV.size >= 2 && toV.size >= 2 -> {
                    writeProperty(
                        rt,
                        keyPath,
                        floatArrayOf(
                            fromV[0] + (toV[0] - fromV[0]) * t,
                            fromV[1] + (toV[1] - fromV[1]) * t
                        )
                    )
                }
                fromV is ParsedPath && toV is ParsedPath -> {
                    rt.morphFromPath = fromV
                    rt.morphToPath = toV
                    rt.morphProgress = t.coerceIn(0f, 1f)
                    rt.pathDirty = true
                }
                fromV is Boolean && toV is Boolean -> writeProperty(rt, keyPath, if (t < 0.5f) fromV else toV)
                else -> writeProperty(rt, keyPath, if (t < 0.5f) fromV else toV)
            }
        }

        private fun readProperty(rt: LayerRuntime, keyPath: String): Any? = when (keyPath) {
            "opacity" -> rt.opacity
            "hidden" -> rt.hidden
            "bounds.size.width" -> rt.boundsW
            "bounds.size.height" -> rt.boundsH
            "position" -> floatArrayOf(rt.posX, rt.posY)
            "position.x" -> rt.posX
            "position.y" -> rt.posY
            "cornerRadius" -> rt.cornerRadius
            "borderWidth" -> rt.borderWidth
            "backgroundColor" -> rt.backgroundColor
            "borderColor" -> rt.borderColor ?: Color.TRANSPARENT
            "fillColor" -> rt.fillColor ?: Color.TRANSPARENT
            "strokeColor" -> rt.strokeColor ?: Color.TRANSPARENT
            "foregroundColor" -> rt.foregroundColor ?: Color.WHITE
            "transform.scale.x" -> rt.scaleX
            "transform.scale.y" -> rt.scaleY
            "transform.scale.xy" -> rt.scaleX
            "transform.rotation.x" -> rt.rotXRad
            "transform.rotation.y" -> rt.rotYRad
            "transform.rotation.z" -> rt.rotZRad
            "filters.gaussianBlur.inputRadius" -> rt.gaussianBlur
            "filters.bias.inputAmount" -> rt.biasAmount
            "path" -> rt.path
            "colors.@index(0)" -> rt.gradientColors.getOrElse(0) { Color.TRANSPARENT }
            "colors.@index(1)" -> rt.gradientColors.getOrElse(1) { Color.TRANSPARENT }
            "string" -> rt.textString ?: ""
            else -> null
        }

        private fun readBaseProperty(def: LayerDef, keyPath: String): Any? = when (keyPath) {
            "opacity" -> def.opacity
            "hidden" -> def.hidden
            "bounds.size.width" -> def.boundsW
            "bounds.size.height" -> def.boundsH
            "position" -> floatArrayOf(def.posX, def.posY)
            "position.x" -> def.posX
            "position.y" -> def.posY
            "cornerRadius" -> def.cornerRadius
            "borderWidth" -> def.borderWidth
            "backgroundColor" -> def.backgroundColor
            "borderColor" -> def.borderColor
            "fillColor" -> def.fillColor
            "strokeColor" -> def.strokeColor
            "foregroundColor" -> def.foregroundColor
            "transform.scale.x" -> def.transform.scaleX
            "transform.scale.y" -> def.transform.scaleY
            "transform.scale.xy" -> def.transform.scaleX
            "transform.rotation.x" -> def.transform.rotXRad
            "transform.rotation.y" -> def.transform.rotYRad
            "transform.rotation.z" -> def.transform.rotZRad
            "filters.gaussianBlur.inputRadius" -> def.gaussianBlurRadius
            "filters.bias.inputAmount" -> def.biasAmount
            "path" -> def.path
            "colors.@index(0)" -> def.gradientColors.getOrElse(0) { Color.TRANSPARENT }
            "colors.@index(1)" -> def.gradientColors.getOrElse(1) { Color.TRANSPARENT }
            "string" -> def.textString ?: ""
            else -> null
        }

        private fun writeProperty(rt: LayerRuntime, keyPath: String, value: Any?) {
            when (keyPath) {
                "opacity" -> if (value is Number) rt.opacity = value.toFloat().coerceIn(0f, 1f)
                "hidden" -> if (value is Boolean) rt.hidden = value else if (value is Number) rt.hidden = value.toFloat() > 0.5f
                "bounds.size.width" -> if (value is Number) rt.boundsW = value.toFloat()
                "bounds.size.height" -> if (value is Number) rt.boundsH = value.toFloat()
                "position" -> if (value is FloatArray && value.size >= 2) {
                    rt.posX = value[0]; rt.posY = value[1]
                }
                "position.x" -> if (value is Number) rt.posX = value.toFloat()
                "position.y" -> if (value is Number) rt.posY = value.toFloat()
                "cornerRadius" -> if (value is Number) rt.cornerRadius = value.toFloat()
                "borderWidth" -> if (value is Number) rt.borderWidth = value.toFloat()
                "backgroundColor" -> rt.backgroundColor = value as? Int
                "borderColor" -> rt.borderColor = value as? Int
                "fillColor" -> rt.fillColor = value as? Int
                "strokeColor" -> rt.strokeColor = value as? Int
                "foregroundColor" -> rt.foregroundColor = value as? Int
                "transform.scale.x" -> if (value is Number) rt.scaleX = value.toFloat()
                "transform.scale.y" -> if (value is Number) rt.scaleY = value.toFloat()
                "transform.scale.xy" -> if (value is Number) {
                    val s = value.toFloat(); rt.scaleX = s; rt.scaleY = s
                }
                "transform.rotation.x" -> if (value is Number) rt.rotXRad = value.toFloat()
                "transform.rotation.y" -> if (value is Number) rt.rotYRad = value.toFloat()
                "transform.rotation.z" -> if (value is Number) rt.rotZRad = value.toFloat()
                "filters.gaussianBlur.inputRadius" -> if (value is Number) rt.gaussianBlur = value.toFloat().coerceAtLeast(0f)
                "filters.bias.inputAmount" -> if (value is Number) rt.biasAmount = value.toFloat()
                "path" -> if (value is ParsedPath) {
                    rt.path = value
                    rt.morphFromPath = null
                    rt.morphToPath = null
                    rt.pathDirty = true
                }
                "colors.@index(0)" -> if (value is Int) {
                    if (rt.gradientColors.size < 2) rt.gradientColors = IntArray(2) { value }
                    else rt.gradientColors[0] = value
                }
                "colors.@index(1)" -> if (value is Int) {
                    if (rt.gradientColors.size < 2) {
                        val c0 = rt.gradientColors.getOrElse(0) { value }
                        rt.gradientColors = intArrayOf(c0, value)
                    } else rt.gradientColors[1] = value
                }
                "string" -> rt.textString = value?.toString()
            }
        }

        // ═════════════════════════════════════════════════════════════════════
        // RENDERING (CoreAnimation Y-up -> Android Y-down)
        // ═════════════════════════════════════════════════════════════════════

        /**
         * Renders the live CoreAnimation package fitted and centered into [dstRect]
         * (preserving aspect ratio) with optional overall [alpha].
         */
        fun draw(canvas: Canvas, dstRect: RectF, alpha: Float = 1f) {
            val a = alpha.coerceIn(0f, 1f)
            if (a <= 0.01f) return
            val rootW = rootRt.boundsW.coerceAtLeast(1f)
            val rootH = rootRt.boundsH.coerceAtLeast(1f)
            val scale = min(dstRect.width() / rootW, dstRect.height() / rootH)
            if (scale <= 0.001f) return

            val cx = dstRect.centerX()
            val cy = dstRect.centerY()

            canvas.save()
            // Map CoreAnimation root bounds (origin bx..bx+w, by..by+h, Y-up) centered into dstRect (Y-down)
            canvas.translate(cx, cy)
            canvas.scale(scale, -scale) // CoreAnimation root is Y-up unless geometryFlipped=true
            canvas.translate(-(rootRt.def.boundsX + rootW * 0.5f), -(rootRt.def.boundsY + rootH * 0.5f))

            drawLayerTree(canvas, rootRt, a, isRoot = true, yUp = true, portalDepth = 0)
            canvas.restore()
        }

        private fun drawLayerTree(
            canvas: Canvas,
            rt: LayerRuntime,
            parentAlpha: Float,
            isRoot: Boolean,
            yUp: Boolean,
            portalDepth: Int = 0
        ) {
            if (rt.hidden) return
            val effAlpha = (parentAlpha * rt.opacity).coerceIn(0f, 1f)
            if (effAlpha <= 0.004f) return

            val compFilter = rt.def.compositingFilter
            val hasMask = rt.mask != null
            val hasBlendChild = rt.sublayers.any {
                !it.hidden && (it.def.compositingFilter == "destOut" || it.def.compositingFilter == "xor")
            }
            val needsSaveLayer = hasMask || hasBlendChild || !compFilter.isNullOrEmpty() || (rt.opacity < 0.995f && rt.sublayers.isNotEmpty())

            canvas.save()
            if (!isRoot) {
                if (rt.def.kind == LayerKind.PORTAL && rt.def.matchesPosition && !rt.def.portalSourceId.isNullOrEmpty()) {
                    val src = byId[rt.def.portalSourceId]
                    if (src != null) {
                        canvas.translate(src.posX, src.posY)
                    } else {
                        canvas.translate(rt.posX, rt.posY)
                    }
                } else {
                    canvas.translate(rt.posX, rt.posY)
                }
            }

            // Apply 3D or 2D layer transform around anchorPoint
            if (abs(rt.rotXRad) > 0.001f || abs(rt.rotYRad) > 0.001f) {
                camera3d.save()
                camera3d.rotateX(Math.toDegrees(rt.rotXRad.toDouble()).toFloat())
                camera3d.rotateY(Math.toDegrees(rt.rotYRad.toDouble()).toFloat())
                camera3d.rotateZ(-Math.toDegrees(rt.rotZRad.toDouble()).toFloat())
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                canvas.concat(matrix3d)
                if (rt.scaleX != 1f || rt.scaleY != 1f) {
                    canvas.scale(rt.scaleX, rt.scaleY)
                }
            } else {
                if (abs(rt.rotZRad) > 0.0005f) {
                    canvas.rotate(Math.toDegrees(rt.rotZRad.toDouble()).toFloat())
                }
                if (rt.scaleX != 1f || rt.scaleY != 1f) {
                    canvas.scale(rt.scaleX, rt.scaleY)
                }
            }

            // Translate from anchorPoint to layer local origin (boundsX, boundsY)
            if (!isRoot) {
                val offX = -(rt.def.boundsX + rt.boundsW * rt.def.anchorX)
                val offY = -(rt.def.boundsY + rt.boundsH * rt.def.anchorY)
                canvas.translate(offX, offY)
            }

            var childYUp = yUp
            if (rt.def.geometryFlipped) {
                canvas.translate(0f, rt.def.boundsY * 2f + rt.boundsH)
                canvas.scale(1f, -1f)
                childYUp = !childYUp
            }

            // Clip to bounds if masksToBounds
            if (rt.def.masksToBounds && rt.boundsW > 0f && rt.boundsH > 0f) {
                if (rt.cornerRadius > 0.5f) {
                    if (rt.def.continuousCorners) {
                        TapasDeviceProfile.buildIosSquirclePath(
                            tmpPath, rt.def.boundsX, rt.def.boundsY,
                            rt.def.boundsX + rt.boundsW, rt.def.boundsY + rt.boundsH,
                            rt.cornerRadius
                        )
                    } else {
                        tmpPath.reset()
                        tmpPath.addRoundRect(
                            rt.def.boundsX, rt.def.boundsY,
                            rt.def.boundsX + rt.boundsW, rt.def.boundsY + rt.boundsH,
                            rt.cornerRadius, rt.cornerRadius, Path.Direction.CW
                        )
                    }
                    canvas.clipPath(tmpPath)
                } else {
                    canvas.clipRect(
                        rt.def.boundsX, rt.def.boundsY,
                        rt.def.boundsX + rt.boundsW, rt.def.boundsY + rt.boundsH
                    )
                }
            }

            var saveLayerCount = -1
            val drawAlpha: Float
            if (needsSaveLayer) {
                layerPaint.reset()
                layerPaint.isAntiAlias = true
                layerPaint.alpha = (effAlpha * 255f).toInt().coerceIn(0, 255)
                applyCompositingFilter(layerPaint, compFilter)
                // Generous offscreen bounds around layer
                val pad = max(rt.boundsW, rt.boundsH).coerceAtLeast(120f) * 1.6f
                tmpRect.set(
                    rt.def.boundsX - pad, rt.def.boundsY - pad,
                    rt.def.boundsX + rt.boundsW + pad, rt.def.boundsY + rt.boundsH + pad
                )
                saveLayerCount = canvas.saveLayer(tmpRect, layerPaint)
                drawAlpha = 1f
            } else {
                drawAlpha = effAlpha
            }

            val useGpuGroupBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                canvas.isHardwareAccelerated &&
                rt.gaussianBlur > 0.35f &&
                rt.sublayers.isNotEmpty()

            var renderedViaGpuNode = false
            if (useGpuGroupBlur) {
                renderedViaGpuNode = drawLayerContentWithGpuBlur(
                    canvas, rt, drawAlpha, childYUp, portalDepth, saveLayerCount >= 0
                )
            }
            if (!renderedViaGpuNode) {
                drawLayerContentDirect(canvas, rt, drawAlpha, childYUp, portalDepth, saveLayerCount >= 0)
            }

            if (saveLayerCount >= 0) {
                canvas.restoreToCount(saveLayerCount)
            }
            canvas.restore()
        }

        private fun drawLayerContentWithGpuBlur(
            canvas: Canvas,
            rt: LayerRuntime,
            drawAlpha: Float,
            childYUp: Boolean,
            portalDepth: Int,
            hasSaveLayer: Boolean
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
            val r = rt.gaussianBlur.coerceIn(0.5f, 40f)
            val blurPad = ceil(r * 2.5f).coerceAtLeast(16f)
            val contentW = rt.boundsW.coerceAtLeast(64f)
            val contentH = rt.boundsH.coerceAtLeast(64f)
            val nodeW = ceil(contentW + blurPad * 2f).toInt().coerceIn(2, 1024)
            val nodeH = ceil(contentH + blurPad * 2f).toInt().coerceIn(2, 1024)
            val originX = rt.def.boundsX - blurPad
            val originY = rt.def.boundsY - blurPad

            return runCatching {
                val node = rt.cachedBlurNode ?: RenderNode("caml_blur_${rt.def.id}").also {
                    rt.cachedBlurNode = it
                }
                if (rt.cachedGpuBlurEffect == null || abs(rt.cachedGpuBlurRadius - r) > 0.05f) {
                    rt.cachedGpuBlurRadius = r
                    rt.cachedGpuBlurEffect = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
                }
                node.setPosition(0, 0, nodeW, nodeH)
                node.setClipToBounds(false)
                node.setRenderEffect(rt.cachedGpuBlurEffect)

                val rec = node.beginRecording(nodeW, nodeH)
                rt.gpuBlurActiveInPass = true
                try {
                    rec.translate(-originX, -originY)
                    drawLayerContentDirect(rec, rt, drawAlpha, childYUp, portalDepth, hasSaveLayer)
                } finally {
                    rt.gpuBlurActiveInPass = false
                    node.endRecording()
                }

                canvas.save()
                canvas.translate(originX, originY)
                canvas.drawRenderNode(node)
                canvas.restore()
                true
            }.getOrDefault(false)
        }

        private fun drawLayerContentDirect(
            canvas: Canvas,
            rt: LayerRuntime,
            drawAlpha: Float,
            childYUp: Boolean,
            portalDepth: Int,
            hasSaveLayer: Boolean
        ) {
            // 1. Render this layer's own content
            drawLayerSelf(canvas, rt, drawAlpha, childYUp, portalDepth)

            // 2. Render sublayers in CAML order (with CAReplicatorLayer instanceCount / instanceTransform)
            if (rt.def.kind == LayerKind.REPLICATOR) {
                val count = rt.def.instanceCount.coerceIn(0, 64)
                val itf = rt.def.instanceTransform
                val rcx = rt.def.boundsX + rt.boundsW * rt.def.anchorX
                val rcy = rt.def.boundsY + rt.boundsH * rt.def.anchorY
                for (inst in 0 until count) {
                    val rSave = canvas.save()
                    if (inst > 0 && itf != null) {
                        if (itf.tx != 0f || itf.ty != 0f) {
                            canvas.translate(itf.tx * inst, itf.ty * inst)
                        }
                        canvas.translate(rcx, rcy)
                        if (abs(itf.rotZRad) > 0.0005f) {
                            val deg = Math.toDegrees((itf.rotZRad * inst).toDouble()).toFloat()
                            canvas.rotate(deg)
                        }
                        if (itf.scaleX != 1f || itf.scaleY != 1f) {
                            val sx = Math.pow(itf.scaleX.toDouble(), inst.toDouble()).toFloat()
                            val sy = Math.pow(itf.scaleY.toDouble(), inst.toDouble()).toFloat()
                            if (sx.isFinite() && sy.isFinite() && abs(sx) < 100f && abs(sy) < 100f) {
                                canvas.scale(sx, sy)
                            }
                        }
                        canvas.translate(-rcx, -rcy)
                    }
                    for (child in rt.sublayers) {
                        drawLayerTree(canvas, child, drawAlpha, isRoot = false, yUp = childYUp, portalDepth = portalDepth)
                    }
                    canvas.restoreToCount(rSave)
                }
            } else {
                for (child in rt.sublayers) {
                    drawLayerTree(canvas, child, drawAlpha, isRoot = false, yUp = childYUp, portalDepth = portalDepth)
                }
            }

            // 3. Apply <mask> via DST_IN offscreen pass
            val maskRt = rt.mask
            if (maskRt != null && hasSaveLayer) {
                val pad = max(rt.boundsW, rt.boundsH).coerceAtLeast(120f) * 1.6f
                tmpRect.set(
                    rt.def.boundsX - pad, rt.def.boundsY - pad,
                    rt.def.boundsX + rt.boundsW + pad, rt.def.boundsY + rt.boundsH + pad
                )
                val maskSave = canvas.saveLayer(tmpRect, maskPaint)
                drawLayerTree(canvas, maskRt, 1f, isRoot = false, yUp = childYUp, portalDepth = portalDepth)
                canvas.restoreToCount(maskSave)
            }
        }

        private fun applyCompositingFilter(paint: Paint, filter: String?) {
            if (filter.isNullOrEmpty()) return
            if (Build.VERSION.SDK_INT >= 29) {
                paint.blendMode = when (filter) {
                    "destOut" -> BlendMode.DST_OUT
                    "xor" -> BlendMode.XOR
                    "plusL" -> BlendMode.PLUS
                    "plusD" -> BlendMode.DARKEN
                    "screenBlendMode" -> BlendMode.SCREEN
                    "overlayBlendMode" -> BlendMode.OVERLAY
                    "multiplyBlendMode" -> BlendMode.MULTIPLY
                    else -> null
                }
            } else {
                paint.xfermode = when (filter) {
                    "destOut" -> PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
                    "xor" -> PorterDuffXfermode(PorterDuff.Mode.XOR)
                    "plusL" -> PorterDuffXfermode(PorterDuff.Mode.ADD)
                    "plusD" -> PorterDuffXfermode(PorterDuff.Mode.DARKEN)
                    "screenBlendMode" -> PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    "overlayBlendMode" -> PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
                    "multiplyBlendMode" -> PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                    else -> null
                }
            }
        }

        private fun getCachedBlur(rt: LayerRuntime): BlurMaskFilter? {
            if (rt.gaussianBlur <= 0.35f) return null
            val r = rt.gaussianBlur.coerceAtMost(24f)
            if (rt.cachedBlurFilter == null || abs(rt.cachedBlurRadius - r) > 0.05f) {
                rt.cachedBlurRadius = r
                rt.cachedBlurFilter = BlurMaskFilter(r, BlurMaskFilter.Blur.NORMAL)
            }
            return rt.cachedBlurFilter
        }

        private fun getCachedBias(rt: LayerRuntime): ColorMatrixColorFilter? {
            if (!rt.def.hasBiasFilter) return null
            val delta = rt.biasAmount - 0.5f
            if (abs(delta) <= 0.005f) return null
            if (rt.cachedBiasFilter == null || abs(rt.cachedBiasVal - delta) > 0.002f) {
                rt.cachedBiasVal = delta
                val b = (delta * 255f).coerceIn(-255f, 255f)
                rt.cachedBiasFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            1f, 0f, 0f, 0f, b,
                            0f, 1f, 0f, 0f, b,
                            0f, 0f, 1f, 0f, b,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            return rt.cachedBiasFilter
        }

        private fun drawLayerSelf(canvas: Canvas, rt: LayerRuntime, alpha: Float, yUp: Boolean, portalDepth: Int = 0) {
            val bx = rt.def.boundsX
            val by = rt.def.boundsY
            val bw = rt.boundsW
            val bh = rt.boundsH

            val blurMask = if (rt.gpuBlurActiveInPass) null else getCachedBlur(rt)
            val biasFilter = getCachedBias(rt)

            // CAPortalLayer: mirror target sourceLayer including visibility, opacity, blur & sublayers
            if (rt.def.kind == LayerKind.PORTAL) {
                if (portalDepth >= 4) return
                val srcId = rt.def.portalSourceId
                val src = if (!srcId.isNullOrEmpty()) byId[srcId] else null
                if (src != null && src !== rt && !src.hidden) {
                    val portalAlpha = (alpha * src.opacity).coerceIn(0f, 1f)
                    if (portalAlpha <= 0.004f) return
                    canvas.save()
                    canvas.translate(bx + bw * 0.5f, by + bh * 0.5f)
                    if (abs(src.rotZRad) > 0.0005f) {
                        canvas.rotate(Math.toDegrees(src.rotZRad.toDouble()).toFloat())
                    }
                    if (src.scaleX != 1f || src.scaleY != 1f) {
                        canvas.scale(src.scaleX, src.scaleY)
                    }
                    canvas.translate(
                        -(src.def.boundsX + src.boundsW * src.def.anchorX),
                        -(src.def.boundsY + src.boundsH * src.def.anchorY)
                    )
                    val srcHasBlend = src.sublayers.any {
                        !it.hidden && (it.def.compositingFilter == "destOut" || it.def.compositingFilter == "xor")
                    }
                    var pSave = -1
                    val pAlpha: Float
                    if (srcHasBlend || blurMask != null || biasFilter != null) {
                        layerPaint.reset()
                        layerPaint.isAntiAlias = true
                        layerPaint.alpha = (portalAlpha * 255f).toInt().coerceIn(0, 255)
                        layerPaint.maskFilter = blurMask
                        layerPaint.colorFilter = biasFilter
                        val pad = max(src.boundsW, src.boundsH).coerceAtLeast(80f) * 1.6f
                        tmpRect.set(
                            src.def.boundsX - pad, src.def.boundsY - pad,
                            src.def.boundsX + src.boundsW + pad, src.def.boundsY + src.boundsH + pad
                        )
                        pSave = canvas.saveLayer(tmpRect, layerPaint)
                        pAlpha = 1f
                    } else {
                        pAlpha = portalAlpha
                    }
                    drawLayerSelf(canvas, src, pAlpha, yUp, portalDepth + 1)
                    for (child in src.sublayers) {
                        drawLayerTree(canvas, child, pAlpha, isRoot = false, yUp = yUp, portalDepth = portalDepth + 1)
                    }
                    if (pSave >= 0) canvas.restoreToCount(pSave)
                    canvas.restore()
                }
                return
            }

            // Background fill (CALayer / CAShapeLayer / etc.)
            rt.backgroundColor?.let { bg ->
                if (Color.alpha(bg) > 0 && bw > 0f && bh > 0f) {
                    fillPaint.reset()
                    fillPaint.isAntiAlias = true
                    fillPaint.style = Paint.Style.FILL
                    fillPaint.color = bg
                    fillPaint.alpha = (Color.alpha(bg) * alpha).toInt().coerceIn(0, 255)
                    fillPaint.maskFilter = blurMask
                    fillPaint.colorFilter = biasFilter
                    if (rt.cornerRadius > 0.1f) {
                        if (rt.def.continuousCorners) {
                            TapasDeviceProfile.buildIosSquirclePath(tmpPath, bx, by, bx + bw, by + bh, rt.cornerRadius)
                            canvas.drawPath(tmpPath, fillPaint)
                        } else {
                            canvas.drawRoundRect(bx, by, bx + bw, by + bh, rt.cornerRadius, rt.cornerRadius, fillPaint)
                        }
                    } else {
                        canvas.drawRect(bx, by, bx + bw, by + bh, fillPaint)
                    }
                }
            }

            // Border stroke (CoreAnimation CALayer default borderColor is opaque black when borderWidth > 0)
            if (rt.borderWidth > 0.05f && bw > 0f && bh > 0f) {
                val bc = rt.borderColor ?: Color.BLACK
                if (Color.alpha(bc) > 0) {
                    strokePaint.reset()
                    strokePaint.isAntiAlias = true
                    strokePaint.style = Paint.Style.STROKE
                    strokePaint.strokeWidth = rt.borderWidth
                    strokePaint.color = bc
                    strokePaint.alpha = (Color.alpha(bc) * alpha).toInt().coerceIn(0, 255)
                    strokePaint.maskFilter = blurMask
                    val inset = min(rt.borderWidth * 0.5f, min(bw, bh) * 0.5f)
                    if (rt.cornerRadius > 0.1f) {
                        val cr = (rt.cornerRadius - inset).coerceAtLeast(0f)
                        if (rt.def.continuousCorners) {
                            TapasDeviceProfile.buildIosSquirclePath(
                                tmpPath, bx + inset, by + inset, bx + bw - inset, by + bh - inset, cr
                            )
                            canvas.drawPath(tmpPath, strokePaint)
                        } else {
                            canvas.drawRoundRect(
                                bx + inset, by + inset, bx + bw - inset, by + bh - inset,
                                cr, cr, strokePaint
                            )
                        }
                    } else {
                        canvas.drawRect(bx + inset, by + inset, bx + bw - inset, by + bh - inset, strokePaint)
                    }
                }
            }

            // CGImage contents (PNG from extracted .ca/assets/)
            rt.def.contentsSrc?.let { src ->
                val bmp = pkg.bitmaps[src]
                if (bmp != null && !bmp.isRecycled && bw > 0f && bh > 0f) {
                    bmpPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                    bmpPaint.maskFilter = blurMask
                    val mulCol = rt.def.contentsMultiplyColor
                    bmpPaint.colorFilter = when {
                        mulCol != null -> {
                            if (rt.cachedMulFilter == null || rt.cachedMulColor != mulCol) {
                                rt.cachedMulColor = mulCol
                                rt.cachedMulFilter = PorterDuffColorFilter(mulCol, PorterDuff.Mode.MULTIPLY)
                            }
                            rt.cachedMulFilter
                        }
                        else -> biasFilter
                    }
                    canvas.save()
                    if (yUp) {
                        canvas.translate(bx, by + bh)
                        canvas.scale(1f, -1f)
                        tmpRect.set(0f, 0f, bw, bh)
                    } else {
                        tmpRect.set(bx, by, bx + bw, by + bh)
                    }
                    canvas.drawBitmap(bmp, null, tmpRect, bmpPaint)
                    canvas.restore()
                }
            }

            // CAGradientLayer
            if (rt.def.kind == LayerKind.GRADIENT && rt.gradientColors.size >= 2 && bw > 0f && bh > 0f) {
                fillPaint.reset()
                fillPaint.isAntiAlias = true
                fillPaint.style = Paint.Style.FILL
                fillPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                fillPaint.maskFilter = blurMask
                fillPaint.colorFilter = biasFilter
                val x0 = bx + bw * rt.def.startX
                val y0 = by + bh * rt.def.startY
                val x1 = bx + bw * rt.def.endX
                val y1 = by + bh * rt.def.endY
                val gKey = (bw.toBits().toLong() shl 32) xor
                    (bh.toBits().toLong() and 0xFFFFFFFFL) xor
                    (rt.gradientColors[0].toLong() shl 16) xor
                    rt.gradientColors[rt.gradientColors.lastIndex].toLong()
                if (rt.cachedGradShader == null || rt.cachedGradKey != gKey) {
                    rt.cachedGradKey = gKey
                    rt.cachedGradShader = LinearGradient(x0, y0, x1, y1, rt.gradientColors, null, Shader.TileMode.CLAMP)
                }
                fillPaint.shader = rt.cachedGradShader
                if (rt.cornerRadius > 0.1f) {
                    if (rt.def.continuousCorners) {
                        TapasDeviceProfile.buildIosSquirclePath(tmpPath, bx, by, bx + bw, by + bh, rt.cornerRadius)
                        canvas.drawPath(tmpPath, fillPaint)
                    } else {
                        canvas.drawRoundRect(bx, by, bx + bw, by + bh, rt.cornerRadius, rt.cornerRadius, fillPaint)
                    }
                } else {
                    canvas.drawRect(bx, by, bx + bw, by + bh, fillPaint)
                }
                fillPaint.shader = null
            }

            // CAShapeLayer
            if (rt.def.kind == LayerKind.SHAPE) {
                val p = rt.path
                val mf = rt.morphFromPath
                val mt = rt.morphToPath
                if (mf != null && mt != null) {
                    ParsedPath.interpolate(mf, mt, rt.morphProgress, rt.cachedPath)
                } else if (p != null && rt.pathDirty) {
                    p.buildAndroidPath(rt.cachedPath)
                    rt.pathDirty = false
                }
                if (p != null || (mf != null && mt != null)) {
                    rt.cachedPath.fillType = if (rt.def.fillRule == "even-odd") {
                        Path.FillType.EVEN_ODD
                    } else {
                        Path.FillType.WINDING
                    }
                    rt.fillColor?.let { fc ->
                        if (Color.alpha(fc) > 0) {
                            fillPaint.reset()
                            fillPaint.isAntiAlias = true
                            fillPaint.style = Paint.Style.FILL
                            fillPaint.color = fc
                            fillPaint.alpha = (Color.alpha(fc) * alpha).toInt().coerceIn(0, 255)
                            fillPaint.maskFilter = blurMask
                            fillPaint.colorFilter = biasFilter
                            canvas.drawPath(rt.cachedPath, fillPaint)
                        }
                    }
                    rt.strokeColor?.let { sc ->
                        if (Color.alpha(sc) > 0 && rt.def.lineWidth > 0.01f) {
                            strokePaint.reset()
                            strokePaint.isAntiAlias = true
                            strokePaint.style = Paint.Style.STROKE
                            strokePaint.color = sc
                            strokePaint.alpha = (Color.alpha(sc) * alpha).toInt().coerceIn(0, 255)
                            strokePaint.strokeWidth = rt.def.lineWidth
                            strokePaint.strokeCap = when (rt.def.lineCap) {
                                "round" -> Paint.Cap.ROUND
                                "square" -> Paint.Cap.SQUARE
                                else -> Paint.Cap.BUTT
                            }
                            strokePaint.strokeJoin = when (rt.def.lineJoin) {
                                "round" -> Paint.Join.ROUND
                                "bevel" -> Paint.Join.BEVEL
                                else -> Paint.Join.MITER
                            }
                            strokePaint.maskFilter = blurMask
                            strokePaint.colorFilter = biasFilter
                            canvas.drawPath(rt.cachedPath, strokePaint)
                        }
                    }
                }
            }

            // CATextLayer (e.g. Battery-Minimal-D73 percentage text)
            if (rt.def.kind == LayerKind.TEXT && !rt.textString.isNullOrEmpty()) {
                val txt = rt.textString ?: return
                textPaint.textSize = rt.def.fontSize
                val fg = rt.foregroundColor ?: Color.WHITE
                textPaint.color = fg
                textPaint.alpha = (Color.alpha(fg) * alpha).toInt().coerceIn(0, 255)
                textPaint.maskFilter = blurMask
                textPaint.textAlign = when (rt.def.alignmentMode) {
                    "left" -> Paint.Align.LEFT
                    "right" -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                val textAnchorX = when (rt.def.alignmentMode) {
                    "left" -> bx
                    "right" -> bx + bw
                    else -> bx + bw * 0.5f
                }
                canvas.save()
                if (yUp) {
                    canvas.translate(textAnchorX, by + bh * 0.5f)
                    canvas.scale(1f, -1f)
                } else {
                    canvas.translate(textAnchorX, by + bh * 0.5f)
                }
                val fm = textPaint.fontMetrics
                val baseline = -(fm.ascent + fm.descent) * 0.5f
                canvas.drawText(txt, 0f, baseline, textPaint)
                canvas.restore()
            }
        }
    }
}
