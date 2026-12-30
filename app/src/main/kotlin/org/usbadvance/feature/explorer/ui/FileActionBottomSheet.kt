package org.usbadvance.feature.explorer.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import org.usbadvance.core.storage.model.formatByteSize
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileActionBottomSheet(
    entry: FsEntry,
    streamUrl: String?,
    contiguityInfo: ContiguityInfo?,
    isCheckingContiguity: Boolean,
    isReadOnly: Boolean,
    onDismiss: () -> Unit,
    onPlayStream: (String) -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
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
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            Text(
                text = entry.name,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${formatByteSize(entry.sizeBytes)} • Cluster ${entry.firstCluster}",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8),
                modifier = Modifier.padding(top = 2.dp, bottom = 16.dp)
            )

            if (entry.isMediaFile || entry.isDiscImage) {
                streamUrl?.let { url ->
                    Button(
                        onClick = { onPlayStream(url) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(imageVector = Icons.Default.PlayArrow, contentDescription = null, tint = Color(0xFF0B0F19))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Reproduzir (Streaming Direto)",
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0B0F19)
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }

            if (entry.isDiscImage) {
                val borderColor = when {
                    isCheckingContiguity -> Color(0xFF00E5FF)
                    contiguityInfo == null -> Color(0xFF64748B)
                    contiguityInfo.isContiguous -> Color(0xFF00E676)
                    else -> Color(0xFFFF5252)
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B0F19))
                        .border(1.dp, borderColor, RoundedCornerShape(10.dp))
                        .padding(14.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Diagnóstico OPL PS2:",
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            if (isCheckingContiguity) {
                                CircularProgressIndicator(
                                    color = Color(0xFF00E5FF),
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                            } else if (contiguityInfo == null) {
                                Text(
                                    text = "Indisponível",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = Color(0xFF94A3B8)
                                )
                            } else {
                                Text(
                                    text = if (contiguityInfo.isContiguous) {
                                        "100% Contíguo (Pronto)"
                                    } else {
                                        "Fragmentado (${contiguityInfo.fragmentCount} partes)"
                                    },
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = if (contiguityInfo.isContiguous) Color(0xFF00E676) else Color(0xFFFF5252)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        val desc = when {
                            isCheckingContiguity -> "Analisando cadeia de clusters na mídia USB…"
                            contiguityInfo == null -> "Não foi possível verificar a contiguidade deste arquivo."
                            contiguityInfo.isContiguous -> "Este jogo pode ser executado perfeitamente no Open PS2 Loader via USB sem travamentos."
                            else -> "O OPL pode travar na tela de carregamento devido à fragmentação de clusters."
                        }
                        Text(text = desc, fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            if (!entry.isDirectory) {
                OutlinedButton(
                    onClick = onExport,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF00E5FF)),
                    border = BorderStroke(1.dp, Color(0xFF00E5FF).copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(imageVector = Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = "Salvar no Celular (Download)", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (!isReadOnly) {
                OutlinedButton(
                    onClick = onDelete,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF5252)),
                    border = BorderStroke(1.dp, Color(0xFFFF5252).copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(imageVector = Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = "Excluir da Unidade", fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

internal fun playWithExternalPlayer(context: Context, streamUrl: String, entry: FsEntry) {
    val mimeType = when {
        entry.isAudioFile -> "audio/*"
        entry.isVideoFile -> "video/*"
        else -> "*/*"
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(streamUrl), mimeType)
        putExtra(Intent.EXTRA_TITLE, entry.name)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "Abrir com").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nenhum aplicativo compatível encontrado para reproduzir este arquivo.", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(context, "Não foi possível abrir o reprodutor externo.", Toast.LENGTH_SHORT).show()
    }
}
