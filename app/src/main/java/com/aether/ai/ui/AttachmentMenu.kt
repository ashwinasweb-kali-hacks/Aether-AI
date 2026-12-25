package com.aether.ai.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import java.io.File

@Composable
internal fun AttachmentMenu(
    expanded: Boolean,
    visionSupported: Boolean,
    onDismiss: () -> Unit,
    onFiles: (List<Uri>, Boolean) -> Unit
) {
    val context = LocalContext.current
    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) onFiles(uris, false)
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { uris ->
        if (uris.isNotEmpty()) onFiles(uris, false)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        cameraUri?.let(Uri::parse)?.let { uri ->
            if (success) onFiles(listOf(uri), true) else context.contentResolver.delete(uri, null, null)
        }
        cameraUri = null
    }
    fun takePicture() {
        val folder = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File.createTempFile("capture-", ".jpg", folder)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".attachments", file)
        cameraUri = uri.toString()
        try {
            camera.launch(uri)
        } catch (_: android.content.ActivityNotFoundException) {
            cameraUri = null
            file.delete()
            android.widget.Toast.makeText(context, "No camera app available", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePicture()
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(text = { Text("Files") }, onClick = { onDismiss(); files.launch("*/*") })
        if (visionSupported) {
            DropdownMenuItem(text = { Text("Gallery") }, onClick = {
                onDismiss()
                gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            })
            DropdownMenuItem(text = { Text("Camera") }, onClick = {
                onDismiss()
                if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) takePicture()
                else cameraPermission.launch(android.Manifest.permission.CAMERA)
            })
        }
    }
}
