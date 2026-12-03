package com.example.presentation.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import com.example.domain.model.BiometricMetrics
import com.example.domain.model.NormBox
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun FaceMeshOverlay(
    metrics: BiometricMetrics?,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "scan_pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    val scanY by infiniteTransition.animateFloat(
        initialValue = 0.2f,
        targetValue = 0.8f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scan_y"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val meshTelemetry = metrics?.meshTelemetry

        fun drawNormBox(box: NormBox, color: Color, strokeWidth: Float, dashed: Boolean = false) {
            drawRoundRect(
                color = color,
                topLeft = Offset(box.left * w, box.top * h),
                size = Size(box.width * w, box.height * h),
                cornerRadius = CornerRadius(10f, 10f),
                style = Stroke(
                    width = strokeWidth,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) else null
                )
            )
        }

        if (meshTelemetry != null && meshTelemetry.usedMediaPipe && meshTelemetry.landmarkPoints.isNotEmpty()) {
            // ── Real MediaPipe 468-Landmark Tracked Mesh & ROIs ───────────────
            val poseOk = meshTelemetry.isPoseValid
            val guideColor = if (!poseOk) {
                Color(0xFFFF6F61).copy(alpha = pulseAlpha)
            } else if (metrics.deltaE00 < 2.5f) {
                Color(0xFF06D6A0).copy(alpha = pulseAlpha)
            } else {
                Color(0xFFFFD166).copy(alpha = pulseAlpha)
            }

            // Face oval bounds around tracked landmarks
            val oval = meshTelemetry.faceOvalBox
            drawOval(
                color = guideColor,
                topLeft = Offset(oval.left * w, oval.top * h),
                size = Size(oval.width * w, oval.height * h),
                style = Stroke(
                    width = 3.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(24f, 12f), 0f)
                )
            )

            // Real tracked facial wireframe landmarks
            val ptColor = Color.White.copy(alpha = 0.55f)
            meshTelemetry.landmarkPoints.forEach { (nx, ny) ->
                drawCircle(
                    color = ptColor,
                    radius = 2.4f,
                    center = Offset(nx * w, ny * h)
                )
            }

            // Tracked anatomical ROIs: Left Cheek, Right Cheek, Infraorbital Under-Eye, Forehead
            drawNormBox(meshTelemetry.leftCheekBox, Color(0xFFE0AAFF).copy(alpha = 0.9f), 2.5f)
            drawNormBox(meshTelemetry.rightCheekBox, Color(0xFFE0AAFF).copy(alpha = 0.9f), 2.5f)
            drawNormBox(meshTelemetry.underEyeBox, Color(0xFF06D6A0).copy(alpha = 0.85f), 2.2f, dashed = true)
            drawNormBox(meshTelemetry.foreheadBox, Color(0xFF4CC9F0).copy(alpha = 0.75f), 2.0f, dashed = true)

            val currentScanY = h * scanY
            drawLine(
                color = Color(0xFFC77DFF).copy(alpha = 0.6f),
                start = Offset(oval.left * w, currentScanY),
                end = Offset(oval.right * w, currentScanY),
                strokeWidth = 2.5f
            )
        } else {
            // ── Standby / Fallback Framing Guide ──────────────────────────────
            val centerX = w * 0.5f
            val centerY = h * 0.48f
            val ovalRadiusX = w * 0.32f
            val ovalRadiusY = h * 0.24f

            val ovalStrokeColor = if (metrics != null && metrics.deltaE00 < 2.5f) {
                Color(0xFF06D6A0).copy(alpha = pulseAlpha)
            } else {
                Color(0xFFFFD166).copy(alpha = pulseAlpha)
            }

            drawOval(
                color = ovalStrokeColor,
                topLeft = Offset(centerX - ovalRadiusX, centerY - ovalRadiusY),
                size = Size(ovalRadiusX * 2f, ovalRadiusY * 2f),
                style = Stroke(
                    width = 3.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(24f, 12f), 0f)
                )
            )

            val meshColor = Color.White.copy(alpha = 0.35f)
            val meshPoints = mutableListOf<Offset>()
            val jawSteps = 16
            for (i in 0..jawSteps) {
                val theta = PI * 0.15 + (PI * 0.70 * i / jawSteps)
                val px = centerX + cos(theta).toFloat() * (ovalRadiusX * 0.95f)
                val py = centerY + sin(theta).toFloat() * (ovalRadiusY * 1.05f)
                meshPoints.add(Offset(px, py))
            }
            for (i in -4..4) {
                val offsetFx = centerX + (i * ovalRadiusX * 0.18f)
                val offsetFy = centerY - (ovalRadiusY * 0.65f) - (cos(i * 0.35f).toFloat() * 12f)
                meshPoints.add(Offset(offsetFx, offsetFy))
            }
            for (i in -2..4) {
                val ny = centerY + (i * ovalRadiusY * 0.14f)
                meshPoints.add(Offset(centerX, ny))
                meshPoints.add(Offset(centerX - 18f, ny + 8f))
                meshPoints.add(Offset(centerX + 18f, ny + 8f))
            }
            meshPoints.forEach { pt ->
                drawCircle(color = meshColor, radius = 2.0f, center = pt)
            }

            val leftCheekX = centerX - (ovalRadiusX * 0.52f)
            val leftCheekY = centerY + (ovalRadiusY * 0.08f)
            val cheekBoxW = w * 0.16f
            val cheekBoxH = h * 0.09f

            drawRoundRect(
                color = Color(0xFFE0AAFF).copy(alpha = 0.85f),
                topLeft = Offset(leftCheekX - cheekBoxW / 2, leftCheekY - cheekBoxH / 2),
                size = Size(cheekBoxW, cheekBoxH),
                cornerRadius = CornerRadius(12f, 12f),
                style = Stroke(width = 2.5f)
            )

            val rightCheekX = centerX + (ovalRadiusX * 0.52f)
            val rightCheekY = centerY + (ovalRadiusY * 0.08f)
            drawRoundRect(
                color = Color(0xFFE0AAFF).copy(alpha = 0.85f),
                topLeft = Offset(rightCheekX - cheekBoxW / 2, rightCheekY - cheekBoxH / 2),
                size = Size(cheekBoxW, cheekBoxH),
                cornerRadius = CornerRadius(12f, 12f),
                style = Stroke(width = 2.5f)
            )

            val underEyeW = ovalRadiusX * 1.15f
            val underEyeH = h * 0.045f
            val underEyeY = centerY - (ovalRadiusY * 0.12f)
            drawRoundRect(
                color = Color(0xFF06D6A0).copy(alpha = 0.75f),
                topLeft = Offset(centerX - underEyeW / 2, underEyeY),
                size = Size(underEyeW, underEyeH),
                cornerRadius = CornerRadius(8f, 8f),
                style = Stroke(
                    width = 2.0f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                )
            )

            val currentScanY = h * scanY
            drawLine(
                color = Color(0xFFC77DFF).copy(alpha = 0.6f),
                start = Offset(centerX - ovalRadiusX * 0.9f, currentScanY),
                end = Offset(centerX + ovalRadiusX * 0.9f, currentScanY),
                strokeWidth = 2.5f
            )
        }
    }
}
