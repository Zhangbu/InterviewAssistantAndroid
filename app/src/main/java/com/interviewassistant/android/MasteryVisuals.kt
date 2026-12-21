package com.interviewassistant.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared three-level mastery visual language used by both question-bank flashcards and the
 * Wrong-Question Book: left = Not mastered (soft coral red), center = Learning (soft amber),
 * right = Mastered (soft emerald). Selected options use the strong fill; unselected options keep
 * a light tinted surface and matching border.
 */
@Immutable
internal data class MasteryVisualColors(
    val strong: Color,
    val onStrong: Color,
    val soft: Color,
    val border: Color,
    val ink: Color,
)

internal fun masteryVisualColors(mastery: StudyMastery, isDark: Boolean): MasteryVisualColors =
    when (mastery) {
        StudyMastery.NEW -> if (isDark) {
            MasteryVisualColors(
                strong = Color(0xFFE56B76),
                onStrong = Color(0xFF2B1216),
                soft = Color(0xFF381C21),
                border = Color(0xFF7D343E),
                ink = Color(0xFFFFB4BC),
            )
        } else {
            MasteryVisualColors(
                strong = Color(0xFFC94452),
                onStrong = Color(0xFFFFFFFF),
                soft = Color(0xFFFDF2F3),
                border = Color(0xFFEDBCC2),
                ink = Color(0xFF9B2733),
            )
        }

        StudyMastery.LEARNING -> if (isDark) {
            MasteryVisualColors(
                strong = Color(0xFFF2B45C),
                onStrong = Color(0xFF2A1B05),
                soft = Color(0xFF33240F),
                border = Color(0xFF6E5225),
                ink = Color(0xFFF8CE8A),
            )
        } else {
            MasteryVisualColors(
                strong = Color(0xFFB45309),
                onStrong = Color(0xFFFFFFFF),
                soft = Color(0xFFFFF4E3),
                border = Color(0xFFF0CE9B),
                ink = Color(0xFF82450B),
            )
        }

        StudyMastery.MASTERED -> if (isDark) {
            MasteryVisualColors(
                strong = Color(0xFF3FAF7E),
                onStrong = Color(0xFF0D241A),
                soft = Color(0xFF173126),
                border = Color(0xFF2F6B50),
                ink = Color(0xFF7AD6A8),
            )
        } else {
            MasteryVisualColors(
                strong = Color(0xFF1F7A55),
                onStrong = Color(0xFFFFFFFF),
                soft = Color(0xFFE9F6EF),
                border = Color(0xFFA9D9C2),
                ink = Color(0xFF1B5E43),
            )
        }
    }

/**
 * Zero-dependency mastery glyph: empty ring + dash for Not mastered, half-filled ring for
 * Learning, and a crisp check mark for Mastered. Status is never conveyed by color alone.
 */
@Composable
internal fun SchemeBMasteryIcon(
    mastery: StudyMastery,
    tint: Color,
    size: Dp = 14.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = this.size.minDimension * 0.14f
        val center = Offset(this.size.width / 2f, this.size.height / 2f)
        when (mastery) {
            StudyMastery.NEW -> {
                drawCircle(
                    color = tint,
                    radius = this.size.minDimension * 0.38f,
                    center = center,
                    style = Stroke(width = stroke),
                )
                drawLine(
                    color = tint,
                    start = Offset(this.size.width * 0.32f, this.size.height * 0.50f),
                    end = Offset(this.size.width * 0.68f, this.size.height * 0.50f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }

            StudyMastery.LEARNING -> {
                drawCircle(
                    color = tint,
                    radius = this.size.minDimension * 0.38f,
                    center = center,
                    style = Stroke(width = stroke),
                )
                val fillRadius = this.size.minDimension * 0.21f
                drawArc(
                    color = tint,
                    startAngle = 90f,
                    sweepAngle = 180f,
                    useCenter = true,
                    topLeft = Offset(center.x - fillRadius, center.y - fillRadius),
                    size = Size(fillRadius * 2f, fillRadius * 2f),
                )
            }

            StudyMastery.MASTERED -> {
                val path = Path().apply {
                    moveTo(this@Canvas.size.width * 0.16f, this@Canvas.size.height * 0.52f)
                    lineTo(this@Canvas.size.width * 0.42f, this@Canvas.size.height * 0.78f)
                    lineTo(this@Canvas.size.width * 0.86f, this@Canvas.size.height * 0.24f)
                }
                drawPath(
                    path = path,
                    color = tint,
                    style = Stroke(
                        width = stroke * 1.15f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
    }
}

/**
 * Compact mastery capsule (icon + label + colored surface/border) shared by the flashcard badge,
 * Wrong-Question Book cards, and stats rows.
 */
@Composable
internal fun SchemeBMasteryPill(
    mastery: StudyMastery,
    label: String,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val colors = masteryVisualColors(mastery, palette.isDark)
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(colors.soft)
            .border(1.dp, colors.border, shape)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SchemeBMasteryIcon(mastery = mastery, tint = colors.ink, size = 12.dp)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Selectable mastery option shared by the flashcard bottom dock (dense = false) and the
 * Wrong-Question Book mastery row (dense = true). Selected = high-contrast filled state;
 * unselected = light tinted surface with a matching outline.
 */
@Composable
internal fun SchemeBMasteryOption(
    mastery: StudyMastery,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dense: Boolean = false,
) {
    val palette = schemeBColors()
    val colors = masteryVisualColors(mastery, palette.isDark)
    val shape = RoundedCornerShape(if (dense) 14.dp else 18.dp)
    val containerColor = if (selected) colors.strong else colors.soft
    val contentColor = when {
        !enabled -> palette.inkMuted
        selected -> colors.onStrong
        else -> colors.ink
    }
    val borderColor = when {
        !enabled -> palette.borderHairline
        selected -> colors.strong
        else -> colors.border
    }
    Surface(
        modifier = modifier
            .heightIn(min = if (dense) 46.dp else 64.dp)
            .clip(shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        shape = shape,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        if (dense) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SchemeBMasteryIcon(mastery = mastery, tint = contentColor, size = 14.dp)
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                SchemeBMasteryIcon(mastery = mastery, tint = contentColor, size = 18.dp)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
