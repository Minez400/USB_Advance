package org.usbadvance.feature.retro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.usbadvance.core.retro.ps2.UlMediaType
import org.usbadvance.core.storage.model.formatByteSize
import org.usbadvance.feature.retro.vm.RetroGameItem

@Composable
internal fun RetroStatsHeader(
    totalGames: Int,
    ulGames: Int,
    isoGames: Int,
    fragmented: Int
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        StatCard(label = "Total", value = totalGames.toString(), color = Color(0xFFD500F9), modifier = Modifier.weight(1f))
        StatCard(label = "ul.cfg", value = ulGames.toString(), color = Color(0xFF00E5FF), modifier = Modifier.weight(1f))
        StatCard(label = "ISOs", value = isoGames.toString(), color = Color(0xFFFF9100), modifier = Modifier.weight(1f))
        StatCard(
            label = "Fragmentados",
            value = fragmented.toString(),
            color = if (fragmented > 0) Color(0xFFFF5252) else Color(0xFF00E676),
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun StatCard(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF131A29))
            .border(1.dp, color.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
            .padding(vertical = 8.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = value, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = color)
            Text(text = label, fontSize = 10.sp, color = Color(0xFF94A3B8))
        }
    }
}

@Composable
internal fun RetroGameRow(
    game: RetroGameItem,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF131A29))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(Color(0xFFD500F9).copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.SportsEsports,
                contentDescription = null,
                tint = Color(0xFFD500F9),
                modifier = Modifier.size(24.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = game.title,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val mediaLabel = when (game) {
                    is RetroGameItem.UlGame -> if (game.entry.mediaType == UlMediaType.DVD) "DVD" else "CD"
                    is RetroGameItem.IsoGame -> if (game.sourceFolder == "/CD") "CD ISO" else "DVD ISO"
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xFF00E5FF).copy(alpha = 0.18f))
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                ) {
                    Text(text = mediaLabel, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                }

                Spacer(modifier = Modifier.width(8.dp))
                Text(text = formatByteSize(game.sizeBytes), fontSize = 11.sp, color = Color(0xFF94A3B8))

                when (game) {
                    is RetroGameItem.UlGame -> {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "${game.entry.partsCount} partes", fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }
                    is RetroGameItem.IsoGame -> {
                        Spacer(modifier = Modifier.width(8.dp))
                        val (label, color) = when {
                            game.contiguity == null -> "Não verificado" to Color(0xFF94A3B8)
                            game.contiguity.isContiguous -> "OPL OK" to Color(0xFF00E676)
                            else -> "Fragmentado" to Color(0xFFFF5252)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(color.copy(alpha = 0.18f))
                                .padding(horizontal = 5.dp, vertical = 1.dp)
                        ) {
                            Text(text = label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = color)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RetroGameDetailSheet(
    game: RetroGameItem,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF131A29),
        contentColor = Color.White
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text(text = game.title, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color.White)
            Spacer(modifier = Modifier.height(12.dp))

            when (game) {
                is RetroGameItem.UlGame -> {
                    DetailRow(label = "Formato:", value = "USBUtil (ul.cfg)")
                    DetailRow(label = "Tamanho Total:", value = formatByteSize(game.entry.sizeBytes))
                    DetailRow(label = "Segmentos de 1 GiB:", value = "${game.entry.partsCount} partes")
                    DetailRow(label = "Game ID:", value = game.entry.gameId)
                    DetailRow(label = "Parte 00 (OPL):", value = game.entry.getChunkFileName(0))
                    DetailRow(
                        label = "Mídia de Origem:",
                        value = if (game.entry.mediaType == UlMediaType.DVD) "DVD (4.7 GB)" else "CD (700 MB)"
                    )
                }
                is RetroGameItem.IsoGame -> {
                    DetailRow(label = "Formato:", value = "Imagem ISO Direta (${game.sourceFolder})")
                    DetailRow(label = "Caminho:", value = game.fsEntry.fullPath)
                    DetailRow(label = "Tamanho:", value = formatByteSize(game.fsEntry.sizeBytes))
                    DetailRow(label = "Cluster Inicial:", value = "${game.fsEntry.firstCluster}")

                    Spacer(modifier = Modifier.height(10.dp))
                    val contiguity = game.contiguity
                    val (accentColor, icon, header, body) = when {
                        contiguity == null -> Quad(
                            Color(0xFF94A3B8),
                            Icons.Default.Info,
                            "Contiguidade não verificada",
                            "Não foi possível analisar a cadeia de clusters desta imagem ISO."
                        )
                        contiguity.isContiguous -> Quad(
                            Color(0xFF00E676),
                            Icons.Default.CheckCircle,
                            "Compatibilidade OPL: 100% OK",
                            "O arquivo é 100% contíguo no disco. O Open PS2 Loader executará o jogo na velocidade máxima."
                        )
                        else -> Quad(
                            Color(0xFFFF5252),
                            Icons.Default.Warning,
                            "Alerta: Jogo Fragmentado!",
                            "O arquivo possui ${contiguity.fragmentCount} fragmentos. O OPL pode apresentar tela preta ou congelamento em FMVs."
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B0F19))
                            .border(1.dp, accentColor, RoundedCornerShape(10.dp))
                            .padding(14.dp)
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(imageVector = icon, contentDescription = null, tint = accentColor, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(text = header, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = accentColor)
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(text = body, fontSize = 11.sp, color = Color(0xFF94A3B8))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, fontSize = 13.sp, color = Color(0xFF94A3B8))
        Text(text = value, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color.White)
    }
}
