package com.editfile.offline

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

private data class OpenRequest(val uri: Uri, val sequence: Int)

class MainActivity : ComponentActivity() {
    private val repository by lazy { DocumentRepository(applicationContext) }
    private var requestedFile by mutableStateOf<OpenRequest?>(null)
    private var pendingSave: Pair<DocumentSession, String>? = null
    private var sequence = 0

    private val openFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let(::openUri)
    }

    private val createFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val save = pendingSave
        pendingSave = null
        if (result.resultCode == Activity.RESULT_OK && save != null) {
            result.data?.data?.let { destination -> saveDocument(save.first, save.second, destination) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF0B5C99))) {
                EditFileScreen(
                    request = requestedFile,
                    onChooseFile = ::chooseFile,
                    onSave = ::saveDocument,
                    onSaveAs = ::saveAs
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun chooseFile() {
        openFile.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, supportedMimeTypes)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        })
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> intent.parcelableUri(Intent.EXTRA_STREAM)
            else -> null
        }
        uri?.let(::openUri)
    }

    private fun openUri(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Files from messaging apps are often temporary read-only shares. Save As still works.
        }
        requestedFile = OpenRequest(uri, ++sequence)
    }

    private fun saveDocument(session: DocumentSession, text: String, destination: Uri = session.uri) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.save(session, text, destination) }
                Toast.makeText(this@MainActivity, "Saved locally", Toast.LENGTH_SHORT).show()
            } catch (error: Exception) {
                Toast.makeText(this@MainActivity, "Could not save. Try Save As. ${error.message ?: ""}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveAs(session: DocumentSession, text: String) {
        pendingSave = session to text
        createFile.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = session.kind.mimeType
            putExtra(Intent.EXTRA_TITLE, saveAsName(session.name))
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        })
    }

    private fun saveAsName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)}-edited${name.substring(dot)}" else "$name-edited"
    }

    @Suppress("DEPRECATION")
    private fun Intent.parcelableUri(key: String): Uri? = getParcelableExtra(key) as? Uri

    private companion object {
        val supportedMimeTypes = arrayOf(
            "application/pdf",
            "text/plain",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditFileScreen(
    request: OpenRequest?,
    onChooseFile: () -> Unit,
    onSave: (DocumentSession, String, Uri) -> Unit,
    onSaveAs: (DocumentSession, String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var session by remember { mutableStateOf<DocumentSession?>(null) }
    var editedText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    androidx.compose.runtime.LaunchedEffect(request?.sequence) {
        if (request == null) return@LaunchedEffect
        loading = true
        error = null
        session = null
        runCatching {
            withContext(Dispatchers.IO) { DocumentRepository(context).load(request.uri) }
        }.onSuccess {
            session = it
            editedText = it.text
        }.onFailure {
            error = it.message ?: "This file could not be opened."
        }
        loading = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("EditFile", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                loading -> Loading()
                error != null -> ErrorView(error!!, onChooseFile)
                session == null -> Welcome(onChooseFile)
                else -> DocumentView(session!!, editedText, { editedText = it }, onChooseFile, onSave, onSaveAs)
            }
        }
    }
}

@Composable
private fun Welcome(onChooseFile: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Your files stay on your phone", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Open a PDF, Word document, PowerPoint, or text file. EditFile has no ads, account, cloud sync, or internet permission.")
        Spacer(Modifier.height(24.dp))
        Button(onClick = onChooseFile, modifier = Modifier.fillMaxWidth().widthIn(max = 360.dp)) { Text("Open local file") }
        Spacer(Modifier.height(12.dp))
        Text("You can also choose EditFile when opening a supported file from WhatsApp, email, Downloads, or a file manager.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
            Text("Opening file locally…")
        }
    }
}

@Composable
private fun ErrorView(message: String, onChooseFile: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Could not open this file", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(message)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onChooseFile) { Text("Choose another file") }
    }
}

@Composable
private fun DocumentView(
    session: DocumentSession,
    editedText: String,
    onTextChange: (String) -> Unit,
    onChooseFile: () -> Unit,
    onSave: (DocumentSession, String, Uri) -> Unit,
    onSaveAs: (DocumentSession, String) -> Unit
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Text(session.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        Text(session.kind.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        when (session.kind) {
            DocumentKind.PDF -> PdfViewer(session.uri)
            DocumentKind.UNSUPPORTED -> ErrorView("EditFile currently supports PDF, TXT, DOCX, and PPTX files.", onChooseFile)
            else -> {
                Text(
                    if (session.kind == DocumentKind.TEXT) "Edit text and save it locally." else "Basic text editing. Existing layout containers remain, while line breaks are saved as spaces in this first version.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = editedText,
                    onValueChange = onTextChange,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    label = { Text("Document text") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSave(session, editedText, session.uri) }, modifier = Modifier.weight(1f)) { Text("Save") }
                    OutlinedButton(onClick = { onSaveAs(session, editedText) }, modifier = Modifier.weight(1f)) { Text("Save As") }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onChooseFile, modifier = Modifier.fillMaxWidth()) { Text("Open another file") }
        Spacer(Modifier.height(8.dp))
    }
}

private data class PdfPage(val bitmap: Bitmap, val index: Int, val count: Int)

@Composable
private fun PdfViewer(uri: Uri) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var requestedPage by remember(uri) { mutableIntStateOf(0) }
    val rendered by produceState<Result<PdfPage>?>(initialValue = null, uri, requestedPage) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: error("The PDF cannot be read.")
                PdfRenderer(descriptor).use { renderer ->
                    val pageIndex = requestedPage.coerceIn(0, max(0, renderer.pageCount - 1))
                    renderer.openPage(pageIndex).use { page ->
                        val scale = max(1.0, minOf(2.0, 1440.0 / page.width)).toFloat()
                        val bitmap = Bitmap.createBitmap((page.width * scale).roundToInt(), (page.height * scale).roundToInt(), Bitmap.Config.ARGB_8888)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        PdfPage(bitmap, pageIndex, renderer.pageCount)
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        val result = rendered
        when {
            result == null -> Loading()
            result.isFailure -> Text("Could not render PDF. ${result.exceptionOrNull()?.message ?: ""}")
            else -> {
                val page = result.getOrThrow()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    OutlinedButton(onClick = { requestedPage = max(0, page.index - 1) }, enabled = page.index > 0) { Text("Previous") }
                    Text("Page ${page.index + 1} of ${page.count}")
                    OutlinedButton(onClick = { requestedPage = minOf(page.count - 1, page.index + 1) }, enabled = page.index < page.count - 1) { Text("Next") }
                }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFFECEFF1)).verticalScroll(rememberScrollState())) {
                    Image(bitmap = page.bitmap.asImageBitmap(), contentDescription = "PDF page ${page.index + 1}", modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(8.dp))
                Text("PDF editing and annotations will be added in a later update.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
