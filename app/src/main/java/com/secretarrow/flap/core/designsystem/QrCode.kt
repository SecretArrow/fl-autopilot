package com.secretarrow.flap.core.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** QR code for wallet addresses (rendered locally, no network, rounded frame). */
@Composable
fun QrCode(
    data: String,
    modifier: Modifier = Modifier,
    darkColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface,
    lightColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surface,
    sizeDp: Int = 180,
) {
    val bits =
        remember(data) {
            QRCodeWriter().encode(
                data,
                BarcodeFormat.QR_CODE,
                33,
                33,
                mapOf(EncodeHintType.MARGIN to 1),
            )
        }
    Box(
        modifier =
            modifier
                .size(sizeDp.dp)
                .background(lightColor, RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier.size((sizeDp * 0.86f).dp),
        ) {
            val w = bits.width
            val h = bits.height
            val cell = size.width / w
            for (x in 0 until w) {
                for (y in 0 until h) {
                    if (bits[x, y]) {
                        drawRect(
                            color = darkColor,
                            topLeft = Offset(x * cell, y * cell),
                            size =
                                androidx.compose.ui.geometry
                                    .Size(cell + 0.5f, cell + 0.5f),
                        )
                    }
                }
            }
        }
    }
}
