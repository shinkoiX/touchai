package app.touchai.core.openui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.SubcomposeAsyncImage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

@Composable
internal fun OpenUiImage(element: OpenUiElement, modifier: Modifier = Modifier) {
    val src = element.props.stringProp("src").orEmpty()
    val alt = element.props.stringProp("alt").orEmpty()
    val ratio = (element.props.doubleProp("aspectRatio") ?: 1.5).coerceIn(0.2, 5.0).toFloat()
    val radius = openUiRadiusDp(element.props["radius"], 12.dp)
    val fit = if (element.props.stringProp("fit") == "contain") ContentScale.Fit else ContentScale.Crop
    val scheme = MaterialTheme.colorScheme
    var zoomed by remember { mutableStateOf(false) }

    val shape = RoundedCornerShape(radius)
    val inRow = LocalOpenUiInRow.current
    Box(
        modifier = (if (inRow) modifier.width(128.dp) else modifier.fillMaxWidth())
            .aspectRatio(ratio)
            .clip(shape)
            .background(scheme.surfaceContainerLow)
            .clickable(enabled = src.isNotBlank()) { zoomed = true },
        contentAlignment = Alignment.Center,
    ) {
        if (src.isBlank()) {
            ImagePlaceholder(alt)
        } else {
            SubcomposeAsyncImage(
                model = src,
                contentDescription = alt.ifBlank { "Image" },
                contentScale = fit,
                modifier = Modifier.fillMaxSize(),
                loading = {
                    ImageShimmer(modifier = Modifier.fillMaxSize())
                },
                error = {
                    ImagePlaceholder(alt)
                },
            )
        }
    }

    if (zoomed && src.isNotBlank()) {
        Dialog(
            onDismissRequest = { zoomed = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize().clickable { zoomed = false },
                color = Color.Black.copy(alpha = 0.94f),
            ) {
                Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    SubcomposeAsyncImage(
                        model = src,
                        contentDescription = alt.ifBlank { "Image preview" },
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageShimmer(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "photoShimmer")
    val shift by transition.animateFloat(
        initialValue = -300f,
        targetValue = 900f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart),
        label = "shimmerOffset",
    )
    val base = MaterialTheme.colorScheme.surfaceContainerLow
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
    Box(
        modifier = modifier.background(
            Brush.linearGradient(
                colors = listOf(base, highlight, base),
                start = Offset(shift - 240f, 0f),
                end = Offset(shift, 180f),
            ),
        ),
    )
}

@Composable
private fun ImagePlaceholder(alt: String) {
    Column(
        modifier = Modifier.padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OpenUiGlyph("image", sizeDp = 22.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f))
        if (alt.isNotBlank()) {
            Text(
                text = alt,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun OpenUiIcon(element: OpenUiElement, modifier: Modifier = Modifier) {
    val name = element.props.stringProp("name").orEmpty()
    val sizeDp = when (element.props.stringProp("size")) {
        "sm" -> 15.dp
        "lg" -> 22.dp
        "xl" -> 28.dp
        else -> 18.dp
    }
    val tint = openUiColor(element.props.stringProp("color"), MaterialTheme.colorScheme)
        ?: MaterialTheme.colorScheme.onSurface
    OpenUiGlyph(name = name, sizeDp = sizeDp, tint = tint, modifier = modifier)
}

@Composable
internal fun OpenUiTable(
    element: OpenUiElement,
    ctx: OpenUiRenderContext,
    modifier: Modifier = Modifier,
) {
    val columns = element.props.arrayProp("columns")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val rows = element.props.arrayProp("rows")?.mapNotNull { it as? JsonArray }.orEmpty()
    if (columns.isEmpty() && rows.isEmpty()) return

    val scheme = MaterialTheme.colorScheme
    val colCount = max(columns.size, rows.maxOfOrNull { it.size } ?: 0)
    if (colCount <= 0) return
    val hasHeader = columns.isNotEmpty()
    val totalRows = (if (hasHeader) 1 else 0) + rows.size

    val numericCols = remember(rows, colCount) {
        (0 until colCount).map { colIdx ->
            rows.isNotEmpty() && rows.all { row ->
                val cell = row.getOrNull(colIdx) as? JsonPrimitive
                cell?.doubleOrNull != null || cell?.contentOrNull?.trim()?.matches(Regex("""^[$€£¥+-]?[\d,.]+%?$""")) == true
            }
        }
    }

    val density = LocalDensity.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow.copy(alpha = 0.65f),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val viewportWidthPx = with(density) { maxWidth.roundToPx() }
            val outerHPaddingPx = with(density) { 8.dp.roundToPx() }
            val minColPx = with(density) { 64.dp.roundToPx() }
            val defaultColPx = with(density) { 108.dp.roundToPx() }
            val maxColPx = with(density) { 220.dp.roundToPx() }
            val dividerPx = max(1, with(density) { 0.5.dp.roundToPx() })

            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                Layout(
                    content = {
                        // 1. All grid cells in row-major order: totalRows * colCount
                        if (hasHeader) {
                            for (colIdx in 0 until colCount) {
                                val title = columns.getOrElse(colIdx) { "" }
                                val alignEnd = numericCols.getOrElse(colIdx) { false }
                                Box(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    contentAlignment = if (alignEnd) Alignment.CenterEnd else Alignment.CenterStart,
                                ) {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = scheme.onSurfaceVariant,
                                        textAlign = if (alignEnd) TextAlign.End else TextAlign.Start,
                                    )
                                }
                            }
                        }
                        rows.forEach { row ->
                            for (colIdx in 0 until colCount) {
                                val cell = row.getOrNull(colIdx)
                                val alignEnd = numericCols.getOrElse(colIdx) { false }
                                Box(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    contentAlignment = if (alignEnd) Alignment.CenterEnd else Alignment.CenterStart,
                                ) {
                                    val childEl = cell.asOpenUiElementOrNull()
                                    if (childEl != null) {
                                        RenderOpenUiElement(childEl, ctx)
                                    } else {
                                        val rawText = (cell as? JsonPrimitive)?.contentOrNull.orEmpty()
                                        val annotated = remember(rawText, scheme) { parseInlineMarkdown(rawText, scheme) }
                                        Text(
                                            text = annotated,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFeatureSettings = if (alignEnd) "tnum" else null,
                                            ),
                                            color = scheme.onSurface,
                                            textAlign = if (alignEnd) TextAlign.End else TextAlign.Start,
                                        )
                                    }
                                }
                            }
                        }
                        // 2. Optional header background spanning full table width
                        if (hasHeader) {
                            Box(modifier = Modifier.background(scheme.surfaceContainerLow))
                        }
                        // 3. Row dividers between rows (totalRows - 1)
                        for (rowIdx in 1 until totalRows) {
                            val isHeaderSep = hasHeader && rowIdx == 1
                            Box(
                                modifier = Modifier.background(
                                    if (isHeaderSep) scheme.outlineVariant else scheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                            )
                        }
                    },
                ) { measurables, _ ->
                    val cellCount = totalRows * colCount
                    val colWidths = IntArray(colCount) { colIdx ->
                        var widest = minColPx
                        for (rowIdx in 0 until totalRows) {
                            val measurable = measurables[rowIdx * colCount + colIdx]
                            val intrinsic = runCatching { measurable.maxIntrinsicWidth(Int.MAX_VALUE) }
                                .getOrDefault(defaultColPx)
                            if (intrinsic > widest) widest = intrinsic
                        }
                        widest.coerceIn(minColPx, maxColPx)
                    }

                    val contentWidth = colWidths.sum()
                    val innerViewport = (viewportWidthPx - outerHPaddingPx * 2).coerceAtLeast(0)
                    if (contentWidth in 1 until innerViewport) {
                        val extra = innerViewport - contentWidth
                        var distributed = 0
                        for (colIdx in 0 until colCount) {
                            val share = if (colIdx == colCount - 1) {
                                extra - distributed
                            } else {
                                ((extra.toLong() * colWidths[colIdx]) / contentWidth).toInt()
                            }
                            colWidths[colIdx] += share
                            distributed += share
                        }
                    }

                    val cellPlaceables = Array(cellCount) { index ->
                        val colIdx = index % colCount
                        measurables[index].measure(
                            Constraints(
                                minWidth = colWidths[colIdx],
                                maxWidth = colWidths[colIdx],
                                minHeight = 0,
                                maxHeight = Constraints.Infinity,
                            ),
                        )
                    }

                    val rowHeights = IntArray(totalRows) { rowIdx ->
                        var maxH = 0
                        for (colIdx in 0 until colCount) {
                            val h = cellPlaceables[rowIdx * colCount + colIdx].height
                            if (h > maxH) maxH = h
                        }
                        maxH
                    }

                    val totalWidth = colWidths.sum() + outerHPaddingPx * 2
                    val totalHeight = rowHeights.sum() + (totalRows - 1).coerceAtLeast(0) * dividerPx

                    var cursor = cellCount
                    val headerBgPlaceable = if (hasHeader) {
                        measurables[cursor++].measure(Constraints.fixed(totalWidth, rowHeights[0]))
                    } else null
                    val dividerPlaceables = List((totalRows - 1).coerceAtLeast(0)) {
                        measurables[cursor++].measure(Constraints.fixed(totalWidth, dividerPx))
                    }

                    layout(totalWidth, totalHeight) {
                        headerBgPlaceable?.placeRelative(0, 0, zIndex = -1f)
                        var y = 0
                        for (rowIdx in 0 until totalRows) {
                            if (rowIdx > 0) {
                                dividerPlaceables[rowIdx - 1].placeRelative(0, y)
                                y += dividerPx
                            }
                            val rowH = rowHeights[rowIdx]
                            var x = outerHPaddingPx
                            for (colIdx in 0 until colCount) {
                                val placeable = cellPlaceables[rowIdx * colCount + colIdx]
                                val cellY = y + (rowH - placeable.height) / 2
                                placeable.placeRelative(x, cellY)
                                x += colWidths[colIdx]
                            }
                            y += rowH
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OpenUiChart(element: OpenUiElement, modifier: Modifier = Modifier) {
    val type = element.props.stringProp("type") ?: "bar"
    val data = element.props.arrayProp("data")?.mapNotNull { it as? JsonObject }.orEmpty()
    if (data.isEmpty()) return

    val scheme = MaterialTheme.colorScheme
    val palette = listOf(
        openUiColor("chart1", scheme)!!,
        openUiColor("chart2", scheme)!!,
        openUiColor("chart3", scheme)!!,
        openUiColor("chart4", scheme)!!,
        openUiColor("chart5", scheme)!!,
        openUiColor("chart6", scheme)!!,
    )
    val allKeys = remember(data) {
        val seen = LinkedHashSet<String>()
        data.forEach { row -> seen.addAll(row.keys) }
        seen.toList()
    }
    if (allKeys.isEmpty()) return

    val xKey = element.props.stringProp("x") ?: if (type == "scatter") {
        allKeys.firstOrNull { it.equals("x", ignoreCase = true) }
            ?: allKeys.firstOrNull { k -> data.any { jsonDouble(it[k]) != null } }
            ?: allKeys.first()
    } else {
        allKeys.firstOrNull { k -> data.any { (it[k] as? JsonPrimitive) != null && jsonDouble(it[k]) == null } }
            ?: allKeys.first()
    }
    val explicitSeries = element.props.arrayProp("series")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val seriesKeys = explicitSeries?.takeIf { it.isNotEmpty() } ?: allKeys.filter { k ->
        k != xKey && data.any { jsonDouble(it[k]) != null }
    }
    if (seriesKeys.isEmpty()) return

    val stacked = element.props.boolProp("stacked") == true
    val format = element.props.stringProp("format") ?: "number"
    val plotHeight = (element.props.doubleProp("height") ?: 220.0).coerceIn(150.0, 360.0).dp

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (type == "pie" || type == "donut") {
            val valueKey = seriesKeys.first()
            val slices = data.mapIndexed { i, row ->
                val label = (row[xKey] as? JsonPrimitive)?.contentOrNull ?: "${i + 1}"
                val value = (jsonDouble(row[valueKey]) ?: 0.0).coerceAtLeast(0.0)
                Triple(label, value, palette[i % palette.size])
            }
            val total = slices.sumOf { it.second }.coerceAtLeast(1e-9)
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Canvas(modifier = Modifier.size(148.dp)) {
                    var startAngle = -90f
                    slices.forEach { (_, value, color) ->
                        val sweep = ((value / total) * 360.0).toFloat()
                        if (type == "donut") {
                            drawArc(
                                color = color,
                                startAngle = startAngle,
                                sweepAngle = sweep,
                                useCenter = false,
                                style = Stroke(width = size.minDimension * 0.24f),
                                topLeft = Offset(size.minDimension * 0.14f, size.minDimension * 0.14f),
                                size = Size(size.minDimension * 0.72f, size.minDimension * 0.72f),
                            )
                        } else {
                            drawArc(color = color, startAngle = startAngle, sweepAngle = sweep, useCenter = true)
                        }
                        startAngle += sweep
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    slices.forEach { (label, value, color) ->
                        val displayVal = if (format == "percent") "${((value / total) * 100).roundToInt()}%"
                        else formatChartNumber(value)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                            Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(displayVal, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            return@Column
        }

        // Cartesian charts: bar / line / area / scatter
        val yValues = buildList {
            if (stacked && (type == "bar" || type == "area")) {
                data.forEach { row ->
                    var posSum = 0.0
                    var negSum = 0.0
                    seriesKeys.forEach { key ->
                        val v = jsonDouble(row[key]) ?: 0.0
                        if (v >= 0.0) posSum += v else negSum += v
                    }
                    add(posSum)
                    add(negSum)
                }
            } else {
                data.forEach { row ->
                    seriesKeys.forEach { key ->
                        jsonDouble(row[key])?.let { add(it) }
                    }
                }
            }
        }
        val rawMinY = yValues.minOrNull() ?: 0.0
        val rawMaxY = yValues.maxOrNull() ?: 1.0
        val includeZeroY = type == "bar" || type == "area" || (rawMinY >= 0.0 && rawMinY <= rawMaxY * 0.25)
        val yScale = remember(rawMinY, rawMaxY, includeZeroY) {
            computeNiceAxisScale(rawMinY, rawMaxY, includeZero = includeZeroY, targetSteps = 4)
        }

        val xNumbers = remember(data, xKey) { data.map { jsonDouble(it[xKey]) } }
        val allXNumeric = remember(xNumbers) { xNumbers.isNotEmpty() && xNumbers.all { it != null } }
        val useNumericXAxis = remember(type, allXNumeric, xNumbers) {
            if (type == "scatter") {
                allXNumeric
            } else if ((type == "line" || type == "area") && allXNumeric && xNumbers.size >= 2) {
                val nums = xNumbers.filterNotNull()
                nums.min() < nums.max()
            } else {
                false
            }
        }
        val xScale = remember(useNumericXAxis, xNumbers) {
            if (!useNumericXAxis) null
            else {
                val nums = xNumbers.filterNotNull()
                computeNiceAxisScale(nums.min(), nums.max(), includeZero = false, targetSteps = 4)
            }
        }

        val gridColor = scheme.outlineVariant.copy(alpha = 0.45f)
        val axisColor = scheme.outlineVariant.copy(alpha = 0.9f)
        val labelColor = scheme.onSurfaceVariant.toArgb()

        Canvas(modifier = Modifier.fillMaxWidth().height(plotHeight)) {
            val yPaint = Paint().apply {
                color = labelColor
                textSize = 10.sp.toPx()
                isAntiAlias = true
                textAlign = Paint.Align.RIGHT
            }
            val xPaint = Paint().apply {
                color = labelColor
                textSize = 10.sp.toPx()
                isAntiAlias = true
                textAlign = Paint.Align.CENTER
            }

            val yTickLabels = yScale.ticks.map { formatChartNumber(it) }
            val maxYLabelW = yTickLabels.maxOfOrNull { yPaint.measureText(it) } ?: 24.dp.toPx()
            val leftPad = (maxYLabelW + 10.dp.toPx()).coerceAtLeast(32.dp.toPx())
            val rightPad = 12.dp.toPx()
            val topPad = 12.dp.toPx()
            val bottomPad = 26.dp.toPx()
            val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
            val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

            val ySpan = (yScale.max - yScale.min).coerceAtLeast(1e-9)
            fun mapY(v: Double): Float {
                val frac = ((v - yScale.min) / ySpan).toFloat().coerceIn(-0.05f, 1.05f)
                return topPad + plotH * (1f - frac)
            }

            val zeroY = mapY(0.0).coerceIn(topPad, topPad + plotH)
            val count = data.size
            val groupW = plotW / count.coerceAtLeast(1)
            val lineInset = if (type == "line" || type == "area") min(12.dp.toPx(), plotW * 0.06f) else 0f
            val innerPlotW = (plotW - lineInset * 2f).coerceAtLeast(1f)

            fun mapXIndex(i: Int): Float = when {
                type == "bar" -> leftPad + i * groupW + groupW / 2f
                useNumericXAxis && xScale != null -> {
                    val xv = xNumbers[i] ?: xScale.min
                    val xSpan = (xScale.max - xScale.min).coerceAtLeast(1e-9)
                    leftPad + lineInset + (((xv - xScale.min) / xSpan) * innerPlotW).toFloat()
                }
                count == 1 -> leftPad + plotW / 2f
                else -> leftPad + lineInset + i * (innerPlotW / (count - 1))
            }

            // Horizontal grid lines + Y-axis ticks
            yScale.ticks.forEachIndexed { idx, tick ->
                val y = mapY(tick)
                val isZero = abs(tick) < ySpan * 1e-6 && yScale.min < 0.0 && yScale.max > 0.0
                drawLine(
                    color = if (isZero) axisColor else gridColor,
                    start = Offset(leftPad, y),
                    end = Offset(leftPad + plotW, y),
                    strokeWidth = if (isZero) 1.5f else 1f,
                )
                drawIntoCanvas {
                    it.nativeCanvas.drawText(
                        yTickLabels[idx],
                        leftPad - 6.dp.toPx(),
                        y + yPaint.textSize * 0.35f,
                        yPaint,
                    )
                }
            }

            // Left Y-axis and bottom X-axis baselines
            drawLine(axisColor, Offset(leftPad, topPad), Offset(leftPad, topPad + plotH), strokeWidth = 1.2f)
            drawLine(axisColor, Offset(leftPad, topPad + plotH), Offset(leftPad + plotW, topPad + plotH), strokeWidth = 1.2f)

            when (type) {
                "bar" -> {
                    data.forEachIndexed { i, row ->
                        val gx = leftPad + i * groupW
                        if (stacked) {
                            val barW = (groupW * 0.58f).coerceAtMost(38.dp.toPx()).coerceAtLeast(4.dp.toPx())
                            val bx = gx + (groupW - barW) / 2f
                            var posAcc = 0.0
                            var negAcc = 0.0
                            seriesKeys.forEachIndexed { sIdx, key ->
                                val v = jsonDouble(row[key]) ?: return@forEachIndexed
                                if (v == 0.0) return@forEachIndexed
                                val y0: Float
                                val y1: Float
                                if (v > 0.0) {
                                    y0 = mapY(posAcc + v)
                                    y1 = mapY(posAcc)
                                    posAcc += v
                                } else {
                                    y0 = mapY(negAcc)
                                    y1 = mapY(negAcc + v)
                                    negAcc += v
                                }
                                val barH = (y1 - y0).coerceAtLeast(1f)
                                drawRoundRect(
                                    color = palette[sIdx % palette.size],
                                    topLeft = Offset(bx, y0),
                                    size = Size(barW, barH),
                                    cornerRadius = CornerRadius(3.dp.toPx()),
                                )
                            }
                        } else {
                            val groupInnerW = min(groupW * 0.72f, (seriesKeys.size * 34.dp.toPx()))
                            val slotW = groupInnerW / seriesKeys.size
                            val startX = gx + (groupW - groupInnerW) / 2f
                            seriesKeys.forEachIndexed { sIdx, key ->
                                val v = jsonDouble(row[key]) ?: return@forEachIndexed
                                val yVal = mapY(v)
                                val top = min(yVal, zeroY)
                                val bottom = max(yVal, zeroY)
                                val barH = (bottom - top).coerceAtLeast(if (v == 0.0) 0f else 1.5f)
                                if (barH > 0f) {
                                    drawRoundRect(
                                        color = palette[sIdx % palette.size],
                                        topLeft = Offset(startX + sIdx * slotW + 1.5f, top),
                                        size = Size((slotW - 3f).coerceAtLeast(2.5f), barH),
                                        cornerRadius = CornerRadius(3.dp.toPx()),
                                    )
                                }
                            }
                        }
                    }
                }
                "line", "area" -> {
                    val prevPosAcc = DoubleArray(count)
                    val prevNegAcc = DoubleArray(count)
                    seriesKeys.forEachIndexed { sIdx, key ->
                        val color = palette[sIdx % palette.size]
                        val segments = mutableListOf<MutableList<Pair<Offset, Float>>>()
                        var current = mutableListOf<Pair<Offset, Float>>()
                        data.forEachIndexed { i, row ->
                            val rawV = jsonDouble(row[key])
                            if (rawV == null) {
                                if (current.isNotEmpty()) {
                                    segments.add(current)
                                    current = mutableListOf()
                                }
                            } else {
                                val baseVal = if (stacked && type == "area") {
                                    if (rawV >= 0.0) prevPosAcc[i] else prevNegAcc[i]
                                } else 0.0
                                val plottedVal = baseVal + rawV
                                if (stacked && type == "area") {
                                    if (rawV >= 0.0) prevPosAcc[i] = plottedVal else prevNegAcc[i] = plottedVal
                                }
                                current.add(Offset(mapXIndex(i), mapY(plottedVal)) to mapY(baseVal).coerceIn(topPad, topPad + plotH))
                            }
                        }
                        if (current.isNotEmpty()) segments.add(current)

                        segments.forEach { seg ->
                            if (type == "area" && seg.size >= 2) {
                                val fillPath = Path().apply {
                                    moveTo(seg.first().first.x, seg.first().second)
                                    seg.forEach { (pt, _) -> lineTo(pt.x, pt.y) }
                                    seg.asReversed().forEach { (pt, baseY) -> lineTo(pt.x, baseY) }
                                    close()
                                }
                                drawPath(fillPath, color = color.copy(alpha = 0.20f))
                            }
                            if (seg.size >= 2) {
                                val linePath = Path().apply {
                                    moveTo(seg.first().first.x, seg.first().first.y)
                                    seg.drop(1).forEach { (pt, _) -> lineTo(pt.x, pt.y) }
                                }
                                drawPath(
                                    linePath,
                                    color = color,
                                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                                )
                            }
                            seg.forEach { (pt, _) ->
                                drawCircle(color, radius = 3.2.dp.toPx(), center = pt)
                            }
                        }
                    }
                }
                "scatter" -> {
                    val xSpan = if (xScale != null) (xScale.max - xScale.min).coerceAtLeast(1e-9) else 1.0
                    seriesKeys.forEachIndexed { sIdx, key ->
                        val color = palette[sIdx % palette.size]
                        data.forEachIndexed { i, row ->
                            val yv = jsonDouble(row[key]) ?: return@forEachIndexed
                            val px = if (xScale != null) {
                                val xv = xNumbers[i] ?: return@forEachIndexed
                                leftPad + (((xv - xScale.min) / xSpan) * plotW).toFloat()
                            } else {
                                mapXIndex(i)
                            }
                            val py = mapY(yv)
                            drawCircle(color.copy(alpha = 0.85f), radius = 4.2.dp.toPx(), center = Offset(px, py))
                        }
                    }
                }
            }

            // X-axis tick labels with anti-overlap collision guard
            val baselineY = size.height - 6.dp.toPx()
            val minGapPx = 6.dp.toPx()
            val maxSlotWidthPx = (plotW / min(count.coerceAtLeast(1), 5).coerceAtLeast(2)).coerceAtLeast(42.dp.toPx())
            var lastRightPx = Float.NEGATIVE_INFINITY

            fun drawNonOverlappingXLabel(rawLabel: String, targetX: Float) {
                val label = ellipsizeToWidth(rawLabel, xPaint, maxSlotWidthPx)
                val w = xPaint.measureText(label)
                val clampedX = targetX.coerceIn(leftPad + w / 2f, size.width - rightPad - w / 2f)
                val leftEdge = clampedX - w / 2f
                if (leftEdge >= lastRightPx + minGapPx) {
                    drawIntoCanvas { it.nativeCanvas.drawText(label, clampedX, baselineY, xPaint) }
                    lastRightPx = clampedX + w / 2f
                }
            }

            if (useNumericXAxis && xScale != null && (type == "scatter" || count > 6)) {
                val xSpan = (xScale.max - xScale.min).coerceAtLeast(1e-9)
                xScale.ticks.forEach { tick ->
                    val tx = leftPad + lineInset + (((tick - xScale.min) / xSpan) * innerPlotW).toFloat()
                    drawLine(axisColor, Offset(tx, topPad + plotH), Offset(tx, topPad + plotH + 3.dp.toPx()), strokeWidth = 1f)
                    drawNonOverlappingXLabel(formatChartNumber(tick), tx)
                }
            } else {
                data.forEachIndexed { i, row ->
                    val label = (row[xKey] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (label.isNotEmpty()) {
                        drawNonOverlappingXLabel(label, mapXIndex(i))
                    }
                }
            }
        }

        if (seriesKeys.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                seriesKeys.forEachIndexed { idx, key ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(palette[idx % palette.size]))
                        Text(key, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private data class ChartAxisScale(val min: Double, val max: Double, val ticks: List<Double>)

private fun jsonDouble(element: JsonElement?): Double? =
    (element as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.trim()?.toDoubleOrNull() }

private fun computeNiceAxisScale(
    rawMin: Double,
    rawMax: Double,
    includeZero: Boolean,
    targetSteps: Int = 4,
): ChartAxisScale {
    var lo = if (includeZero) min(rawMin, 0.0) else rawMin
    var hi = if (includeZero) max(rawMax, 0.0) else rawMax
    if (!lo.isFinite() || !hi.isFinite()) {
        lo = 0.0
        hi = 1.0
    }
    if (abs(hi - lo) < 1e-9) {
        val pad = max(abs(hi) * 0.2, 1.0)
        lo = if (includeZero && hi >= 0.0) 0.0 else lo - pad
        hi = if (includeZero && hi < 0.0) 0.0 else hi + pad
    }
    val range = niceAxisNumber(hi - lo, round = false)
    val step = niceAxisNumber(range / targetSteps.coerceAtLeast(1), round = true).coerceAtLeast(1e-9)
    val niceMin = floor(lo / step) * step
    val niceMax = ceil(hi / step) * step
    val ticks = buildList {
        var cur = niceMin
        var guard = 0
        while (cur <= niceMax + step * 0.5 && guard < 8) {
            add(if (abs(cur) < step * 1e-6) 0.0 else cur)
            cur += step
            guard++
        }
    }.ifEmpty { listOf(niceMin, niceMax) }
    return ChartAxisScale(niceMin, niceMax, ticks)
}

private fun niceAxisNumber(value: Double, round: Boolean): Double {
    if (value <= 0.0 || !value.isFinite()) return 1.0
    val exp = floor(log10(value))
    val base = 10.0.pow(exp)
    val frac = value / base
    val niceFrac = if (round) {
        when {
            frac < 1.5 -> 1.0
            frac < 3.0 -> 2.0
            frac < 4.5 -> 2.5
            frac < 7.0 -> 5.0
            else -> 10.0
        }
    } else {
        when {
            frac <= 1.0 -> 1.0
            frac <= 2.0 -> 2.0
            frac <= 5.0 -> 5.0
            else -> 10.0
        }
    }
    return niceFrac * base
}

private fun formatChartNumber(value: Double): String {
    val clean = if (abs(value) < 1e-9) 0.0 else value
    val absV = abs(clean)
    return when {
        absV >= 1_000_000.0 -> {
            val scaled = clean / 1_000_000.0
            if (abs(scaled - scaled.roundToInt()) < 0.05) "${scaled.roundToInt()}M" else "%.1fM".format(scaled)
        }
        absV >= 10_000.0 -> {
            val scaled = clean / 1_000.0
            if (abs(scaled - scaled.roundToInt()) < 0.05) "${scaled.roundToInt()}k" else "%.1fk".format(scaled)
        }
        abs(clean - clean.roundToInt()) < 1e-6 -> clean.roundToInt().toString()
        absV >= 10.0 -> "%.1f".format(clean).trimEnd('0').trimEnd('.')
        else -> "%.2f".format(clean).trimEnd('0').trimEnd('.')
    }
}

private fun ellipsizeToWidth(text: String, paint: Paint, maxWidthPx: Float): String {
    if (paint.measureText(text) <= maxWidthPx) return text
    val ellipsis = "…"
    val ellW = paint.measureText(ellipsis)
    if (ellW >= maxWidthPx) return ellipsis
    var end = text.length
    while (end > 1 && paint.measureText(text, 0, end) + ellW > maxWidthPx) {
        end--
    }
    return text.substring(0, end) + ellipsis
}

@Composable
internal fun OpenUiYouTube(
    element: OpenUiElement,
    ctx: OpenUiRenderContext,
    modifier: Modifier = Modifier,
) {
    val raw = element.props.stringProp("video").orEmpty()
    val title = element.props.stringProp("title") ?: "Watch on YouTube"
    val videoId = extractYouTubeId(raw)
    val watchUrl = if (videoId != null) "https://www.youtube.com/watch?v=$videoId" else raw
    val thumbUrl = videoId?.let { "https://img.youtube.com/vi/$it/hqdefault.jpg" }

    Surface(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(enabled = watchUrl.isNotBlank()) {
            ctx.onOpenUrl(watchUrl)
        },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
                if (thumbUrl != null) {
                    SubcomposeAsyncImage(
                        model = thumbUrl,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    modifier = Modifier.size(52.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.7f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("▶", color = Color.White, fontSize = 20.sp)
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

private fun extractYouTubeId(input: String): String? {
    val trimmed = input.trim()
    if (trimmed.matches(Regex("""^[A-Za-z0-9_-]{11}$"""))) return trimmed
    return Regex("""(?:v=|youtu\.be/|embed/)([A-Za-z0-9_-]{11})""").find(trimmed)?.groupValues?.get(1)
}

@Composable
internal fun OpenUiFlashcard(
    element: OpenUiElement,
    ctx: OpenUiRenderContext,
    modifier: Modifier = Modifier,
) {
    var flipped by remember { mutableStateOf(false) }
    val hint = element.props.stringProp("hint")
    val scheme = MaterialTheme.colorScheme
    val content = if (flipped) element.props["back"] else element.props["front"]

    Surface(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable { flipped = !flipped },
        shape = RoundedCornerShape(18.dp),
        color = if (flipped) scheme.surfaceContainerHigh else scheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (flipped) "Back · Tap to flip" else "Front · Tap to flip",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
            when (content) {
                is JsonPrimitive -> Text(
                    text = content.contentOrNull.orEmpty(),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                is JsonArray -> Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    content.mapNotNull { it.asOpenUiElementOrNull() }.forEach { RenderOpenUiElement(it, ctx) }
                }
                else -> content.asOpenUiElementOrNull()?.let { RenderOpenUiElement(it, ctx) }
            }
            if (!flipped && !hint.isNullOrBlank()) {
                Text(
                    text = "Hint: $hint",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.primary,
                )
            }
        }
    }
}

@Composable
internal fun OpenUiCelebration(element: OpenUiElement, modifier: Modifier = Modifier) {
    val active = element.props.boolProp("when") == true
    val progress = remember { Animatable(0f) }
    val particles = remember {
        val rng = Random(42)
        List(28) {
            val angle = rng.nextFloat() * 2f * PI.toFloat()
            val speed = 0.4f + rng.nextFloat() * 0.9f
            Triple(angle, speed, Color(0xFF000000L or listOf(0x3B82F6, 0x10B981, 0xF59E0B, 0xEC4899, 0x8B5CF6)[it % 5].toLong()))
        }
    }
    LaunchedEffect(active) {
        if (active) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(1100, easing = LinearEasing))
        }
    }
    if (!active || progress.value >= 1f) return
    Canvas(modifier = modifier.fillMaxWidth().height(90.dp)) {
        val cx = size.width / 2f
        val cy = size.height * 0.6f
        val p = progress.value
        particles.forEach { (angle, speed, color) ->
            val r = p * speed * size.minDimension * 1.1f
            val x = cx + cos(angle) * r
            val y = cy + sin(angle) * r + p * p * 40f
            drawCircle(color.copy(alpha = (1f - p).coerceIn(0f, 1f)), radius = 4.dp.toPx(), center = Offset(x, y))
        }
    }
}

// ── Native Compose Canvas SVG Renderer (Svg + all 10 primitives) ──

@Composable
internal fun OpenUiSvg(element: OpenUiElement, modifier: Modifier = Modifier) {
    val viewBox = parseViewBox(element.props.stringProp("viewBox"))
    val children = element.props.elementListProp("children")
    val scheme = MaterialTheme.colorScheme
    val ratio = (viewBox.width / viewBox.height).coerceIn(0.25f, 4f)
    val inRow = LocalOpenUiInRow.current

    val explicitWidth = openUiLength(element.props["width"])
    val explicitHeight = openUiLength(element.props["height"])
    var mod = modifier
    when (explicitWidth) {
        is OpenUiLength.Fixed -> mod = mod.width(
            if (inRow) explicitWidth.dp.coerceAtMost(160.dp) else explicitWidth.dp,
        )
        is OpenUiLength.Fraction -> mod = if (inRow) {
            mod.width((viewBox.width.coerceIn(72f, 160f)).dp)
        } else {
            mod.fillMaxWidth(explicitWidth.fraction)
        }
        null -> mod = if (inRow) {
            mod.width((viewBox.width.coerceIn(72f, 160f)).dp)
        } else {
            mod.fillMaxWidth()
        }
    }
    mod = when {
        explicitWidth is OpenUiLength.Fixed && explicitHeight is OpenUiLength.Fixed -> {
            val fixedRatio = (explicitWidth.dp.value / explicitHeight.dp.value).coerceIn(0.25f, 4f)
            mod.aspectRatio(fixedRatio)
        }
        explicitHeight is OpenUiLength.Fixed && !inRow -> mod.height(explicitHeight.dp)
        else -> mod.aspectRatio(ratio)
    }

    Canvas(modifier = mod) {
        val sx = size.width / viewBox.width
        val sy = size.height / viewBox.height
        val scale = min(sx, sy)
        val offsetX = (size.width - viewBox.width * scale) / 2f - viewBox.minX * scale
        val offsetY = (size.height - viewBox.height * scale) / 2f - viewBox.minY * scale

        withTransform({
            translate(left = offsetX, top = offsetY)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            children.forEach { child -> drawSvgNode(child, scheme, parentAlpha = 1f) }
        }
    }
}

private data class SvgViewBox(val minX: Float, val minY: Float, val width: Float, val height: Float)

private fun parseViewBox(raw: String?): SvgViewBox {
    val nums = raw?.trim()?.split(Regex("""[\s,]+"""))?.mapNotNull { it.toFloatOrNull() }.orEmpty()
    if (nums.size == 4 && nums[2] > 0f && nums[3] > 0f) {
        return SvgViewBox(nums[0], nums[1], nums[2], nums[3])
    }
    return SvgViewBox(0f, 0f, 240f, 160f)
}

private fun DrawScope.drawSvgNode(node: OpenUiElement, scheme: ColorScheme, parentAlpha: Float) {
    val props = node.props
    val opacity = ((props.doubleProp("opacity")?.toFloat() ?: 1f) * parentAlpha).coerceIn(0f, 1f)
    val defaultInk = scheme.onSurface

    when (node.typeName) {
        "G" -> {
            val transform = props.stringProp("transform")
            val children = props.elementListProp("children")
            applySvgTransform(transform) {
                children.forEach { drawSvgNode(it, scheme, opacity) }
            }
        }
        "Rect" -> {
            val x = props.doubleProp("x")?.toFloat() ?: 0f
            val y = props.doubleProp("y")?.toFloat() ?: 0f
            val w = props.doubleProp("width")?.toFloat() ?: 0f
            val h = props.doubleProp("height")?.toFloat() ?: 0f
            val rx = props.doubleProp("rx")?.toFloat() ?: 0f
            val fillStr = props.stringProp("fill")
            val strokeStr = props.stringProp("stroke")
            val strokeWidth = props.doubleProp("strokeWidth")?.toFloat() ?: 1f
            val fill = resolveSvgFill(fillStr, strokeStr, scheme, defaultInk)
            val stroke = openUiColor(strokeStr, scheme)
            if (fill != null) {
                drawRoundRect(fill.copy(alpha = fill.alpha * opacity), Offset(x, y), Size(w, h), CornerRadius(rx, rx), style = Fill)
            }
            if (stroke != null) {
                drawRoundRect(stroke.copy(alpha = stroke.alpha * opacity), Offset(x, y), Size(w, h), CornerRadius(rx, rx), style = Stroke(width = strokeWidth))
            }
        }
        "Circle" -> {
            val cx = props.doubleProp("cx")?.toFloat() ?: 0f
            val cy = props.doubleProp("cy")?.toFloat() ?: 0f
            val r = props.doubleProp("r")?.toFloat() ?: 0f
            val fill = resolveSvgFill(props.stringProp("fill"), props.stringProp("stroke"), scheme, defaultInk)
            val stroke = openUiColor(props.stringProp("stroke"), scheme)
            val sw = props.doubleProp("strokeWidth")?.toFloat() ?: 1f
            if (fill != null) drawCircle(fill.copy(alpha = fill.alpha * opacity), r, Offset(cx, cy), style = Fill)
            if (stroke != null) drawCircle(stroke.copy(alpha = stroke.alpha * opacity), r, Offset(cx, cy), style = Stroke(width = sw))
        }
        "Ellipse" -> {
            val cx = props.doubleProp("cx")?.toFloat() ?: 0f
            val cy = props.doubleProp("cy")?.toFloat() ?: 0f
            val rx = props.doubleProp("rx")?.toFloat() ?: 0f
            val ry = props.doubleProp("ry")?.toFloat() ?: 0f
            val fill = resolveSvgFill(props.stringProp("fill"), props.stringProp("stroke"), scheme, defaultInk)
            val stroke = openUiColor(props.stringProp("stroke"), scheme)
            val sw = props.doubleProp("strokeWidth")?.toFloat() ?: 1f
            val tl = Offset(cx - rx, cy - ry)
            val sz = Size(rx * 2f, ry * 2f)
            if (fill != null) drawOval(fill.copy(alpha = fill.alpha * opacity), tl, sz, style = Fill)
            if (stroke != null) drawOval(stroke.copy(alpha = stroke.alpha * opacity), tl, sz, style = Stroke(width = sw))
        }
        "Line" -> {
            val x1 = props.doubleProp("x1")?.toFloat() ?: 0f
            val y1 = props.doubleProp("y1")?.toFloat() ?: 0f
            val x2 = props.doubleProp("x2")?.toFloat() ?: 0f
            val y2 = props.doubleProp("y2")?.toFloat() ?: 0f
            val stroke = openUiColor(props.stringProp("stroke"), scheme) ?: defaultInk
            val sw = props.doubleProp("strokeWidth")?.toFloat() ?: 2f
            drawLine(stroke.copy(alpha = stroke.alpha * opacity), Offset(x1, y1), Offset(x2, y2), strokeWidth = sw, cap = StrokeCap.Round)
        }
        "Polyline", "Polygon" -> {
            val closed = node.typeName == "Polygon"
            val pts = parseSvgPoints(props.stringProp("points"))
            if (pts.size >= 2) {
                val path = Path().apply {
                    moveTo(pts.first().x, pts.first().y)
                    pts.drop(1).forEach { lineTo(it.x, it.y) }
                    if (closed) close()
                }
                val fill = if (closed) {
                    resolveSvgFill(props.stringProp("fill"), props.stringProp("stroke"), scheme, defaultInk)
                } else {
                    openUiColor(props.stringProp("fill"), scheme)?.takeUnless { it == Color.Transparent }
                }
                val stroke = openUiColor(props.stringProp("stroke"), scheme)
                    ?: if (!closed && fill == null) defaultInk else null
                val sw = props.doubleProp("strokeWidth")?.toFloat() ?: 2f
                if (fill != null) drawPath(path, fill.copy(alpha = fill.alpha * opacity), style = Fill)
                if (stroke != null) drawPath(path, stroke.copy(alpha = stroke.alpha * opacity), style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        "Path" -> {
            val d = props.stringProp("d") ?: return
            val composePath = runCatching { PathParser().parsePathString(d).toPath() }.getOrNull() ?: return
            val fillStr = props.stringProp("fill")
            val fill = if (!fillStr.isNullOrBlank() && fillStr != "none") openUiColor(fillStr, scheme) else null
            val strokeStr = props.stringProp("stroke")
            val stroke = openUiColor(strokeStr, scheme) ?: if (fill == null) defaultInk else null
            val sw = props.doubleProp("strokeWidth")?.toFloat() ?: 2f
            if (fill != null) drawPath(composePath, fill.copy(alpha = fill.alpha * opacity), style = Fill)
            if (stroke != null) drawPath(composePath, stroke.copy(alpha = stroke.alpha * opacity), style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        "SvgText" -> {
            val text = props.stringProp("text").orEmpty()
            val x = props.doubleProp("x")?.toFloat() ?: 0f
            val y = props.doubleProp("y")?.toFloat() ?: 0f
            val textSize = props.doubleProp("size")?.toFloat() ?: 12f
            val fill = openUiColor(props.stringProp("fill"), scheme) ?: defaultInk
            val anchor = props.stringProp("anchor") ?: "start"
            val weight = props.stringProp("weight")
            val paint = Paint().apply {
                color = fill.copy(alpha = fill.alpha * opacity).toArgb()
                this.textSize = textSize
                isAntiAlias = true
                textAlign = when (anchor) {
                    "middle" -> Paint.Align.CENTER
                    "end" -> Paint.Align.RIGHT
                    else -> Paint.Align.LEFT
                }
                typeface = if (weight == "semibold" || weight == "bold") Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(text, x, y, paint)
            }
        }
    }
}

private fun resolveSvgFill(fillStr: String?, strokeStr: String?, scheme: ColorScheme, defaultInk: Color): Color? {
    if (fillStr == "none" || fillStr == "transparent") return null
    if (!fillStr.isNullOrBlank()) return openUiColor(fillStr, scheme, asBackground = fillStr == "surface")
    return if (!strokeStr.isNullOrBlank()) null else defaultInk
}

private fun parseSvgPoints(raw: String?): List<Offset> {
    if (raw.isNullOrBlank()) return emptyList()
    val nums = raw.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
    val out = ArrayList<Offset>(nums.size / 2)
    var i = 0
    while (i + 1 < nums.size) {
        out.add(Offset(nums[i], nums[i + 1]))
        i += 2
    }
    return out
}

private fun DrawScope.applySvgTransform(transform: String?, block: DrawScope.() -> Unit) {
    if (transform.isNullOrBlank()) {
        block()
        return
    }
    val ops = Regex("""(translate|rotate|scale)\(([^)]+)\)""").findAll(transform).toList()
    if (ops.isEmpty()) {
        block()
        return
    }
    withTransform({
        for (op in ops) {
            val args = op.groupValues[2].trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
            when (op.groupValues[1]) {
                "translate" -> if (args.size in 1..2) translate(left = args[0], top = args.getOrElse(1) { 0f })
                "rotate" -> when (args.size) {
                    1 -> rotate(degrees = args[0], pivot = Offset.Zero)
                    3 -> rotate(degrees = args[0], pivot = Offset(args[1], args[2]))
                }
                "scale" -> if (args.size in 1..2) scale(scaleX = args[0], scaleY = args.getOrElse(1) { args[0] }, pivot = Offset.Zero)
            }
        }
    }, block)
}
