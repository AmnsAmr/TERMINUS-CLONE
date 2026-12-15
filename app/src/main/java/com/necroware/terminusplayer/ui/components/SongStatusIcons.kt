package com.necroware.terminusplayer.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.SongTransferStatus

/**
 * Compact vector status icons distinguishing Local, Server, Both (synced/downloaded),
 * YouTube, and Liked states without consuming horizontal text space.
 */
@Composable
fun SongSourceIcons(
    song: Song,
    modifier: Modifier = Modifier,
    showLikedHeart: Boolean = true,
    isEnriching: Boolean = false
) {
    val isLocalFile = song.providerId == "local"
    val isDownloaded = !song.downloadedUri.isNullOrBlank()
    val hasOfflineCopy = isLocalFile || isDownloaded
    val onServer = song.providerId == "navidrome" || !song.navidromeId.isNullOrBlank()
    val isYouTube = song.providerId == "youtube"
    val isJamendo = song.providerId == "jamendo"

    val summary = buildString {
        if (isYouTube) append("YouTube")
        else if (isJamendo) append("Jamendo")
        if (hasOfflineCopy && onServer) {
            if (isNotEmpty()) append(", ")
            append("Local and Server")
        } else if (hasOfflineCopy) {
            if (isNotEmpty()) append(", ")
            append("Local device")
        } else if (onServer) {
            if (isNotEmpty()) append(", ")
            append("Navidrome server")
        }
        if (showLikedHeart && song.isLiked) {
            if (isNotEmpty()) append(", ")
            append("Liked")
        }
        if (isEnriching) {
            if (isNotEmpty()) append(", ")
            append("Enriching metadata")
        }
    }

    Row(
        modifier = modifier.semantics(mergeDescendants = true) {
            if (summary.isNotBlank()) contentDescription = summary
        },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isEnriching) {
            CircularProgressIndicator(
                modifier = Modifier.size(11.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (isYouTube) {
            YouTubeBadgeGlyph(
                color = MaterialTheme.colorScheme.secondary,
                size = 14.dp
            )
        }
        if (hasOfflineCopy) {
            LocalDeviceGlyph(
                color = MaterialTheme.colorScheme.tertiary,
                size = 14.dp
            )
        }
        if (onServer) {
            ServerCloudGlyph(
                color = MaterialTheme.colorScheme.primary,
                size = 15.dp
            )
        }
        if (showLikedHeart && song.isLiked) {
            LikedHeartGlyph(
                color = MaterialTheme.colorScheme.primary,
                size = 11.dp
            )
        }
    }
}

/**
 * Compact source icon for playlists matching the song source glyphs (Navidrome cloud vs local device).
 */
@Composable
fun PlaylistSourceIcon(
    isRemote: Boolean,
    modifier: Modifier = Modifier
) {
    val label = if (isRemote) "Navidrome playlist" else "Local playlist"
    Box(
        modifier = modifier.semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        if (isRemote) {
            ServerCloudGlyph(
                color = MaterialTheme.colorScheme.primary,
                size = 15.dp
            )
        } else {
            LocalDeviceGlyph(
                color = MaterialTheme.colorScheme.tertiary,
                size = 14.dp
            )
        }
    }
}

/**
 * Compact trailing transfer progress / action icon replacing wide text action badges.
 */
@Composable
fun SongTransferActionIcon(
    song: Song,
    transferStatus: SongTransferStatus?,
    onUpload: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onRetryTransfer: (() -> Unit)? = null,
    onResolveUploadMatch: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val isUploadReconciled = transferStatus?.transferType == "UPLOAD" &&
        transferStatus.state in setOf("SUCCESS", "ALREADY_EXISTS") &&
        !song.navidromeId.isNullOrBlank()
    val isDownloadCompleted = transferStatus?.transferType == "DOWNLOAD" &&
        transferStatus.state == "SUCCESS" &&
        !song.downloadedUri.isNullOrBlank()

    val effectiveStatus = if (isUploadReconciled || isDownloadCompleted) null else transferStatus

    when {
        effectiveStatus != null && effectiveStatus.canRetry && onRetryTransfer != null -> {
            Box(
                modifier = modifier
                    .size(28.dp)
                    .clickable(role = Role.Button, onClick = onRetryTransfer)
                    .semantics { contentDescription = "Retry transfer for ${song.title}" },
                contentAlignment = Alignment.Center
            ) {
                RetryArrowGlyph(color = MaterialTheme.colorScheme.error, size = 15.dp)
            }
        }
        effectiveStatus != null && effectiveStatus.canRetry -> {
            Box(
                modifier = modifier
                    .size(20.dp)
                    .semantics { contentDescription = "Transfer failed for ${song.title}" },
                contentAlignment = Alignment.Center
            ) {
                RetryArrowGlyph(color = MaterialTheme.colorScheme.error, size = 14.dp)
            }
        }
        effectiveStatus != null && effectiveStatus.state in setOf("UPLOADING", "DOWNLOADING", "CONVERTING", "WAITING") -> {
            val isActive = effectiveStatus.state != "WAITING"
            val progress = effectiveStatus.totalBytes?.takeIf { it > 0L }?.let {
                (effectiveStatus.bytesTransferred.toFloat() / it.toFloat()).coerceIn(0f, 1f)
            }
            val isDownload = effectiveStatus.transferType == "DOWNLOAD"
            Box(
                modifier = modifier
                    .size(24.dp)
                    .semantics { contentDescription = effectiveStatus.label },
                contentAlignment = Alignment.Center
            ) {
                if (isActive && progress != null) {
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                ArrowGlyph(
                    color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    upward = !isDownload,
                    size = 9.dp
                )
            }
        }
        effectiveStatus != null &&
            effectiveStatus.transferType == "UPLOAD" &&
            effectiveStatus.state in setOf("SUCCESS", "ALREADY_EXISTS") &&
            song.navidromeId.isNullOrBlank() -> {
            if (onResolveUploadMatch != null) {
                Box(
                    modifier = modifier
                        .size(28.dp)
                        .clickable(role = Role.Button, onClick = onResolveUploadMatch)
                        .semantics { contentDescription = "Match ${song.title} with server" },
                    contentAlignment = Alignment.Center
                ) {
                    LinkMatchGlyph(color = MaterialTheme.colorScheme.tertiary, size = 15.dp)
                }
            } else {
                Box(
                    modifier = modifier
                        .size(20.dp)
                        .semantics { contentDescription = "Uploaded, awaiting server index" },
                    contentAlignment = Alignment.Center
                ) {
                    LinkMatchGlyph(color = MaterialTheme.colorScheme.secondary, size = 14.dp)
                }
            }
        }
        song.providerId != "youtube" && song.providerId != "jamendo" && onUpload != null -> {
            Box(
                modifier = modifier
                    .size(28.dp)
                    .clickable(role = Role.Button, onClick = onUpload)
                    .semantics { contentDescription = "Upload ${song.title} to server" },
                contentAlignment = Alignment.Center
            ) {
                TransferTrayGlyph(color = MaterialTheme.colorScheme.primary, upward = true, size = 15.dp)
            }
        }
        song.providerId != "jamendo" && song.downloadedUri.isNullOrBlank() && onDownload != null -> {
            Box(
                modifier = modifier
                    .size(28.dp)
                    .clickable(role = Role.Button, onClick = onDownload)
                    .semantics { contentDescription = "Download ${song.title}" },
                contentAlignment = Alignment.Center
            ) {
                TransferTrayGlyph(color = MaterialTheme.colorScheme.primary, upward = false, size = 15.dp)
            }
        }
    }
}

@Composable
private fun LocalDeviceGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val stroke = (this.size.minDimension * 0.11f).coerceAtLeast(1.2f)
        val w = this.size.width * 0.64f
        val h = this.size.height * 0.86f
        val left = (this.size.width - w) / 2f
        val top = (this.size.height - h) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(this.size.minDimension * 0.14f),
            style = Stroke(width = stroke)
        )
        drawCircle(
            color = color,
            radius = stroke * 0.65f,
            center = Offset(this.size.width / 2f, top + h - stroke * 1.6f)
        )
    }
}

@Composable
private fun ServerCloudGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.11f).coerceAtLeast(1.2f)
        val path = Path().apply {
            moveTo(w * 0.27f, h * 0.78f)
            lineTo(w * 0.76f, h * 0.78f)
            cubicTo(w * 0.92f, h * 0.78f, w * 0.94f, h * 0.54f, w * 0.78f, h * 0.49f)
            cubicTo(w * 0.77f, h * 0.25f, w * 0.47f, h * 0.18f, w * 0.36f, h * 0.36f)
            cubicTo(w * 0.17f, h * 0.34f, w * 0.08f, h * 0.52f, w * 0.14f, h * 0.68f)
            cubicTo(w * 0.17f, h * 0.75f, w * 0.22f, h * 0.78f, w * 0.27f, h * 0.78f)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
private fun YouTubeBadgeGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.11f).coerceAtLeast(1.2f)
        val boxH = h * 0.72f
        val top = (h - boxH) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.06f, top),
            size = Size(w * 0.88f, boxH),
            cornerRadius = CornerRadius(this.size.minDimension * 0.18f),
            style = Stroke(width = stroke)
        )
        val tri = Path().apply {
            moveTo(w * 0.41f, h * 0.35f)
            lineTo(w * 0.67f, h * 0.50f)
            lineTo(w * 0.41f, h * 0.65f)
            close()
        }
        drawPath(path = tri, color = color)
    }
}

@Composable
private fun LikedHeartGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.88f)
            cubicTo(w * 0.15f, h * 0.64f, w * 0.04f, h * 0.38f, w * 0.16f, h * 0.22f)
            cubicTo(w * 0.27f, h * 0.08f, w * 0.45f, h * 0.14f, w * 0.50f, h * 0.28f)
            cubicTo(w * 0.55f, h * 0.14f, w * 0.73f, h * 0.08f, w * 0.84f, h * 0.22f)
            cubicTo(w * 0.96f, h * 0.38f, w * 0.85f, h * 0.64f, w * 0.50f, h * 0.88f)
            close()
        }
        drawPath(path = path, color = color)
    }
}

@Composable
private fun TransferTrayGlyph(color: Color, upward: Boolean, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.12f).coerceAtLeast(1.4f)
        // Bottom tray
        val tray = Path().apply {
            moveTo(w * 0.16f, h * 0.68f)
            lineTo(w * 0.16f, h * 0.86f)
            lineTo(w * 0.84f, h * 0.86f)
            lineTo(w * 0.84f, h * 0.68f)
        }
        drawPath(tray, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        // Vertical arrow
        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.14f),
            end = Offset(w * 0.50f, h * 0.66f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        val head = Path().apply {
            if (upward) {
                moveTo(w * 0.30f, h * 0.34f)
                lineTo(w * 0.50f, h * 0.14f)
                lineTo(w * 0.70f, h * 0.34f)
            } else {
                moveTo(w * 0.30f, h * 0.46f)
                lineTo(w * 0.50f, h * 0.66f)
                lineTo(w * 0.70f, h * 0.46f)
            }
        }
        drawPath(head, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun ArrowGlyph(color: Color, upward: Boolean, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.16f).coerceAtLeast(1.2f)
        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.15f),
            end = Offset(w * 0.50f, h * 0.85f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        val head = Path().apply {
            if (upward) {
                moveTo(w * 0.22f, h * 0.42f)
                lineTo(w * 0.50f, h * 0.15f)
                lineTo(w * 0.78f, h * 0.42f)
            } else {
                moveTo(w * 0.22f, h * 0.58f)
                lineTo(w * 0.50f, h * 0.85f)
                lineTo(w * 0.78f, h * 0.58f)
            }
        }
        drawPath(head, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun RetryArrowGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.13f).coerceAtLeast(1.3f)
        drawArc(
            color = color,
            startAngle = -45f,
            sweepAngle = 285f,
            useCenter = false,
            topLeft = Offset(w * 0.14f, h * 0.14f),
            size = Size(w * 0.72f, h * 0.72f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        val head = Path().apply {
            moveTo(w * 0.64f, h * 0.12f)
            lineTo(w * 0.84f, h * 0.22f)
            lineTo(w * 0.68f, h * 0.38f)
        }
        drawPath(head, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun LinkMatchGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (this.size.minDimension * 0.12f).coerceAtLeast(1.3f)
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.10f, h * 0.34f),
            size = Size(w * 0.44f, h * 0.32f),
            cornerRadius = CornerRadius(h * 0.16f),
            style = Stroke(width = stroke)
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.46f, h * 0.34f),
            size = Size(w * 0.44f, h * 0.32f),
            cornerRadius = CornerRadius(h * 0.16f),
            style = Stroke(width = stroke)
        )
    }
}
