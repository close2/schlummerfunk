package monster.hexe.schlummerfunk.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.PairingPhase
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.protocol.Role

@Composable
fun PairScreen(state: UiState, client: Client, close: () -> Unit) {
    val baby = state.role == Role.BABY
    val pairing = state.pairing
    LaunchedEffect(Unit) { if (baby && pairing == null) client.send(Command.CreateInvite) }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { client.send(Command.JoinInvite(it)) } }
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    @Composable
    fun Join() {
        Text(stringResource(R.string.pair_join_text))
        Button({
            scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt(""))
        }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.pair_scan)) }
        TextButton({ clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.let { client.send(Command.JoinInvite(it.toString())) } }) {
            Text(stringResource(R.string.pair_paste))
        }
    }

    Section {
        when (pairing?.phase) {
            null -> if (!baby) Join() else CircularProgressIndicator()
            PairingPhase.SHOW_CODE -> {
                Text(stringResource(R.string.pair_show), style = MaterialTheme.typography.titleMedium)
                val image = remember(pairing.code) { qr(pairing.code).asImageBitmap() }
                Image(image, null, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp)), filterQuality = FilterQuality.None)
                Small(stringResource(R.string.pair_show_text))
                TextButton({
                    clipboard.setPrimaryClip(ClipData.newPlainText("schlummerfunk", pairing.code).apply {
                        description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    })
                }) { Text(stringResource(R.string.pair_copy)) }
            }
            PairingPhase.CONFIRM -> {
                Text(stringResource(R.string.pair_confirm, pairing.peerName), style = MaterialTheme.typography.titleLarge)
                Compare(pairing.compare)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ client.send(Command.AnswerPairing(true)) }, Modifier.weight(1f)) { Text(stringResource(R.string.allow)) }
                    OutlinedButton({ client.send(Command.AnswerPairing(false)) }, Modifier.weight(1f)) { Text(stringResource(R.string.refuse)) }
                }
            }
            PairingPhase.SEARCHING, PairingPhase.WAIT_CONFIRM -> {
                CircularProgressIndicator()
                Text(stringResource(if (pairing.phase == PairingPhase.SEARCHING) R.string.pair_searching else R.string.pair_wait))
                if (pairing.phase == PairingPhase.WAIT_CONFIRM) Compare(pairing.compare)
            }
            PairingPhase.DONE -> {
                Text(stringResource(R.string.pair_done, pairing.peerName), color = Good, style = MaterialTheme.typography.titleLarge)
                Button(close) { Text(stringResource(R.string.ok)) }
                if (baby) TextButton({ client.send(Command.CreateInvite) }) { Text(stringResource(R.string.pair_another)) }
            }
            else -> {
                Text(stringResource(when (pairing.phase) {
                    PairingPhase.REFUSED -> R.string.pair_refused
                    PairingPhase.EXPIRED -> R.string.pair_expired
                    PairingPhase.OUTDATED -> R.string.pair_outdated
                    PairingPhase.FULL -> R.string.pair_full
                    else -> R.string.pair_invalid
                }), color = Bad)
                if (pairing.phase != PairingPhase.FULL) {
                    if (baby) Button({ client.send(Command.CreateInvite) }) { Text(stringResource(R.string.try_again)) } else Join()
                }
            }
        }
    }
}

/** Baby phone: scans the code that a browser shows. */
@Composable
fun WatchScreen(state: UiState, client: Client, close: () -> Unit) {
    val pairing = state.pairing
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { client.send(Command.JoinInvite(it)) } }
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    Section {
        when (pairing?.phase) {
            PairingPhase.SEARCHING -> {
                CircularProgressIndicator()
                Text(stringResource(R.string.watch_searching))
            }
            PairingPhase.DONE -> {
                Text(stringResource(R.string.pair_done, pairing.peerName), color = Good, style = MaterialTheme.typography.titleLarge)
                Button(close) { Text(stringResource(R.string.ok)) }
            }
            else -> {
                if (pairing != null) Text(stringResource(when (pairing.phase) {
                    PairingPhase.EXPIRED -> R.string.pair_expired
                    PairingPhase.OUTDATED -> R.string.pair_outdated
                    PairingPhase.FULL -> R.string.watch_full
                    else -> R.string.pair_invalid
                }), color = Bad)
                Text(stringResource(R.string.watch_open))
                SelectionContainer { Text(state.settings.server.replaceFirst("ws", "http").trimEnd('/') + "/watch", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge) }
                Text(stringResource(R.string.watch_scan))
                Button({
                    scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt(""))
                }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.pair_scan)) }
                TextButton({ clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.let { client.send(Command.JoinInvite(it.toString())) } }) {
                    Text(stringResource(R.string.pair_paste))
                }
                Small(stringResource(R.string.watch_text))
            }
        }
    }
}

/** Different digits mean that somebody has put themselves between the phones. */
@Composable
private fun Compare(code: String) {
    Text(code, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center)
    Small(stringResource(R.string.pair_compare))
}

internal fun qr(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 3))
    val pixels = IntArray(m.width * m.height) { if (m[it % m.width, it / m.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
}
