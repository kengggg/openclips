package org.openclips.app

import android.Manifest
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openclips.app.ClipsController.CamPhoto
import org.openclips.app.proto.C
import java.io.File
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var ctl: ClipsController
    private val busy = mutableStateOf(false)
    private val status = mutableStateOf("Not checked yet")
    private val paired = mutableStateOf(false)
    private val log = mutableStateListOf<String>()

    private val screen = mutableStateOf("home") // home | browse
    private val photos = mutableStateListOf<CamPhoto>()   // everything on the camera, newest first
    private val loaded = mutableStateMapOf<String, Boolean>() // key -> cached and viewable
    private val selected = mutableStateMapOf<String, Boolean>()
    private val viewing = mutableStateOf<CamPhoto?>(null)
    private val confirmDelete = mutableStateOf<List<CamPhoto>?>(null)

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ctl = ClipsController(applicationContext) { msg -> runOnUiThread { log.add(0, msg); if (log.size > 60) log.removeAt(log.lastIndex) } }
        perms.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION))
        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        ctl.importPcPairing()
        paired.value = ctl.isPaired
    }

    /** Run a blocking camera job off the screen thread, one at a time. */
    private fun runInBackground(job: () -> Unit) {
        if (busy.value) return
        busy.value = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread(name = "clips-job") {
            try { job() } catch (e: Exception) { runOnUiThread { log.add(0, e.message ?: e.toString()) } }
            runOnUiThread {
                busy.value = false; paired.value = ctl.isPaired
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun checkStatus() = runInBackground {
        val s = ctl.status()
        val text = buildString {
            append(if (s.systemState == C.SYSTEM_STATE_CAPTURE) "Capturing (lens on)" else "Ready (lens off)")
            s.batteryPct?.let { append(" · battery $it%") }
            C.CHARGE_STATE[s.chargeState]?.let { append(", $it") }
        }
        runOnUiThread { status.value = text }
    }

    private fun openBrowser() {
        screen.value = "browse"
        selected.clear(); loaded.clear(); photos.clear()
        runInBackground {
            ctl.loadCameraPhotos(
                onList = { all -> runOnUiThread { photos.clear(); photos.addAll(all) } },
                onPhoto = { p -> runOnUiThread { loaded[p.key] = true } },
            )
        }
    }

    private fun save(list: List<CamPhoto>) = runInBackground {
        ctl.savePhotos(list)
        runOnUiThread {
            val keys = list.map { it.key }.toSet()
            for (i in photos.indices) if (photos[i].key in keys && loaded[photos[i].key] == true) photos[i] = photos[i].copy(saved = true)
            selected.clear()
            viewing.value?.let { v -> if (v.key in keys) viewing.value = v.copy(saved = true) }
        }
    }

    private fun delete(list: List<CamPhoto>) = runInBackground {
        val gone = ctl.deleteFromCamera(list)
        runOnUiThread {
            photos.removeAll { it.key in gone }
            gone.forEach { selected.remove(it); loaded.remove(it) }
            if (viewing.value?.key in gone) viewing.value = null
        }
    }

    // --- UI -----------------------------------------------------------------------------------

    @Composable
    private fun App() {
        val dark = isSystemInDarkTheme()
        val scheme = if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
        MaterialTheme(colorScheme = scheme) {
            Surface(Modifier.fillMaxSize()) {
                when {
                    viewing.value != null -> Viewer(viewing.value!!)
                    screen.value == "browse" -> Browser()
                    else -> Home()
                }
                confirmDelete.value?.let { list ->
                    AlertDialog(
                        onDismissRequest = { confirmDelete.value = null },
                        title = { Text("Delete ${list.size} photo(s) from the camera?") },
                        text = {
                            val unsaved = list.count { !it.saved }
                            Text(if (unsaved > 0) "$unsaved of them aren't saved to your phone. This can't be undone."
                                 else "They're already saved to your phone. This can't be undone.")
                        },
                        confirmButton = {
                            TextButton({ confirmDelete.value = null; delete(list) }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                        },
                        dismissButton = { TextButton({ confirmDelete.value = null }) { Text("Cancel") } },
                    )
                }
            }
        }
    }

    @Composable
    private fun LogList(modifier: Modifier = Modifier) {
        LazyColumn(modifier.fillMaxWidth()) {
            items(log) { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp)) }
        }
    }

    @Composable
    private fun Home() {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Google Clips", style = MaterialTheme.typography.headlineMedium)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Camera", style = MaterialTheme.typography.labelLarge)
                    Text(if (paired.value) status.value else "Not paired with this phone yet", style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (busy.value) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (paired.value) {
                Button({ openBrowser() }, Modifier.fillMaxWidth().height(56.dp), enabled = !busy.value) { Text("Photos on camera") }
                OutlinedButton({ runInBackground { ctl.download() } }, Modifier.fillMaxWidth(), enabled = !busy.value) {
                    Text("Save all new photos")
                }
                OutlinedButton({ checkStatus() }, Modifier.fillMaxWidth(), enabled = !busy.value) { Text("Check camera") }
                Text("Turn the lens on to take photos and off when you're done. Then open Photos on camera " +
                    "to pick what to keep. Saved photos go to Pictures › Google Clips.", style = MaterialTheme.typography.bodySmall)
            } else {
                Text("Factory-reset the camera (hold the bottom pinhole 15 s until the light turns amber), " +
                    "then tap Pair while the white lights alternate.", style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedButton({ runInBackground { ctl.pair() } }, Modifier.fillMaxWidth(), enabled = !busy.value) {
                Text(if (paired.value) "Pair again (after a reset)" else "Pair camera")
            }
            LogList()
        }
    }

    @Composable
    private fun Browser() {
        BackHandler { screen.value = "home" }
        val sel = photos.filter { selected[it.key] == true }
        Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ screen.value = "home" }) { Text("‹ Back") }
                Text("On camera" + if (photos.isNotEmpty()) " (${photos.size})" else "",
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (photos.isNotEmpty()) TextButton({
                    if (sel.size == photos.size) selected.clear() else photos.forEach { selected[it.key] = true }
                }) { Text(if (sel.size == photos.size) "Select none" else "Select all") }
            }
            if (busy.value) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(log.firstOrNull() ?: "", style = MaterialTheme.typography.bodySmall)
            LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(photos, key = { it.key }) { p -> Tile(p) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ save(sel) }, Modifier.weight(1f), enabled = sel.isNotEmpty() && !busy.value) {
                    Text("Save to phone (${sel.size})")
                }
                Button({ confirmDelete.value = sel }, Modifier.weight(1f), enabled = sel.isNotEmpty() && !busy.value,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text("Delete (${sel.size})")
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun Tile(p: CamPhoto) {
        val isSel = selected[p.key] == true
        val ready = loaded[p.key] == true
        val bmp = rememberBitmap(p.file, ready, sample = 4)
        Box(
            Modifier.aspectRatio(1f).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                .border(if (isSel) 3.dp else 0.dp, if (isSel) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(6.dp))
                .combinedClickable(
                    onClick = { if (ready) { if (isSel) selected.remove(p.key) else selected[p.key] = true } },
                    onLongClick = { if (ready) viewing.value = p },
                )
        ) {
            if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text("Loading…", Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodySmall)
            if (p.saved) Badge("Saved", Modifier.align(Alignment.BottomStart))
            if (isSel) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }

    @Composable
    private fun Badge(text: String, modifier: Modifier) {
        Text(text, modifier.padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 2.dp),
            color = Color.White, fontSize = 11.sp)
    }

    @Composable
    private fun Viewer(p: CamPhoto) {
        BackHandler { viewing.value = null }
        val bmp = rememberBitmap(p.file, true, sample = 1)
        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ viewing.value = null }) { Text("‹ Back", color = Color.White) }
                Text(p.moment.timestampMs?.takeIf { it > 1_262_304_000_000 }?.let {
                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "",
                    color = Color.White, modifier = Modifier.weight(1f))
                if (p.saved) Badge("Saved", Modifier)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else Text("Loading…", color = Color.White)
            }
            if (busy.value) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ save(listOf(p)) }, Modifier.weight(1f), enabled = !p.saved && !busy.value) {
                    Text(if (p.saved) "Saved" else "Save to phone")
                }
                Button({ confirmDelete.value = listOf(p) }, Modifier.weight(1f), enabled = !busy.value,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            }
        }
    }

    /** Decode a cached JPEG off the screen thread; [sample] 4 gives ~333 px tiles from the camera's 1332 px photos. */
    @Composable
    private fun rememberBitmap(file: File, ready: Boolean, sample: Int): Bitmap? {
        val v by produceState<Bitmap?>(null, file, ready, sample) {
            value = if (!ready || !file.exists()) null else withContext(Dispatchers.IO) {
                BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
        return v
    }
}
