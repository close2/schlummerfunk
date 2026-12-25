package monster.hexe.schlummerfunk.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.monitor.MonitorService

private val SYMBOLS = listOf("👶", "👧", "👦", "🧸", "🐻", "🐰", "🦊", "🐼", "🐨", "🦁", "🐸", "🐧", "🐣", "🦄", "🐘", "🦋", "🌙", "⭐", "🌈", "🚀")

/** The photo, or else the pictogram, or else a baby. */
@Composable
fun Avatar(symbol: String, photo: String, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val picture by produceState<ImageBitmap?>(null, photo) {
        value = if (photo.isEmpty()) null else withContext(Dispatchers.IO) {
            val blobs = MonitorService.blobs(context)
            if (blobs.has(photo)) BitmapFactory.decodeFile(blobs.file(photo).path)?.asImageBitmap() else null
        }
    }
    Box(modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), Alignment.Center) {
        val p = picture
        if (p != null) Image(p, null, Modifier.size(size), contentScale = ContentScale.Crop)
        else Text(symbol.ifEmpty { SYMBOLS[0] }, fontSize = with(LocalDensity.current) { (size * 0.55f).toSp() })
    }
}

/** Small and square, without place and time of the original. */
private fun store(context: Context, uri: Uri): String? = try {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = 320f / minOf(info.size.width, info.size.height)
        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
    }
    val side = minOf(bitmap.width, bitmap.height)
    val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
    val jpeg = ByteArrayOutputStream().also { square.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    MonitorService.blobs(context).add(jpeg.inputStream(), MonitorService.MAX_PHOTO)
} catch (_: IOException) { null } catch (_: RuntimeException) { null }

@Composable
fun ProfileDialog(name: String, symbol: String, photo: String, close: () -> Unit, save: (String, String, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var newName by rememberSaveable { mutableStateOf(name) }
    var newSymbol by rememberSaveable { mutableStateOf(symbol) }
    var newPhoto by rememberSaveable { mutableStateOf(photo) }
    val shot = remember { File(context.cacheDir, "photo").apply { mkdirs() }.resolve("shot.jpg") }
    fun use(uri: Uri) { scope.launch { withContext(Dispatchers.IO) { store(context, uri).also { shot.delete() } }?.let { newPhoto = it } } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(::use) }
    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { if (it) use(Uri.fromFile(shot)) }
    fun shoot() = try { take.launch(FileProvider.getUriForFile(context, context.packageName + ".files", shot)) } catch (_: RuntimeException) { } // no camera app
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) shoot() }

    AlertDialog(close, { TextButton({ save(newName.trim(), newSymbol, newPhoto); close() }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
        title = { Text(stringResource(R.string.baby_profile)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                Avatar(newSymbol, newPhoto, 104.dp)
                FlowRow(horizontalArrangement = Arrangement.Center) {
                    TextButton({ if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) shoot() else allow.launch(Manifest.permission.CAMERA) }) {
                        Text(stringResource(R.string.photo_take))
                    }
                    TextButton({ pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(stringResource(R.string.photo_pick)) }
                    if (newPhoto.isNotEmpty()) TextButton({ newPhoto = "" }) { Text(stringResource(R.string.photo_remove)) }
                }
                OutlinedTextField(newName, { newName = it.take(40) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.baby_name)) }, singleLine = true)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SYMBOLS.forEach { s ->
                        val chosen = newPhoto.isEmpty() && s == newSymbol.ifEmpty { SYMBOLS[0] }
                        Avatar(s, "", 44.dp, Modifier.then(if (chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
                            .clickable { newSymbol = s; newPhoto = "" })
                    }
                }
            }
        })
}
