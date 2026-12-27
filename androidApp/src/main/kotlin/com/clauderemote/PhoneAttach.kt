package com.clauderemote

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.clauderemote.session.AttachKind
import com.clauderemote.session.AttachRequest
import com.clauderemote.session.AttachRequests
import com.clauderemote.session.Pick
import com.clauderemote.session.TabManager
import com.clauderemote.ui.AttachActivity
import com.clauderemote.ui.AttachFlow
import com.clauderemote.ui.PromptDrafts
import com.clauderemote.util.FileLogger
import com.clauderemote.util.PNG_MAX_BYTES
import com.clauderemote.util.PictureFormat
import com.clauderemote.util.PicturePlan
import com.clauderemote.util.exifTurn
import com.clauderemote.util.pictureName
import com.clauderemote.util.planPicture
import com.clauderemote.util.sampleSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Camera, gallery and files for the input bar, through the phone's own apps: no permission of ours, and none in the
 * manifest (ACTION_IMAGE_CAPTURE would ask for CAMERA once it were declared). Every request has a launcher of its own, so an
 * answer cannot end in another session, and an Activity created again after the app was killed gets the answer too.
 */
class PhoneAttach(private val activity: ComponentActivity, tabManager: TabManager) : DefaultLifecycleObserver {
    private val part = AttachActivity(flow(activity.applicationContext), ::launcher)

    init { tabs = tabManager }

    /** After the tabs are restored: an answer that waited is delivered at once. */
    fun onCreated(restored: Boolean) {
        activity.lifecycle.addObserver(this)
        part.created(restored)
    }

    override fun onResume(owner: LifecycleOwner) = part.resumed()

    override fun onDestroy(owner: LifecycleOwner) = part.destroyed(activity.isFinishing)

    fun launch(sessionId: String, kind: AttachKind) { tabs?.getTab(sessionId)?.let { part.launch(kind, it) } }

    private fun launcher(request: AttachRequest): () -> Boolean {
        val open = when (request.kind) {
            AttachKind.PHOTO -> register(request, TakePhoto()) { taken -> part.photo(request.id, taken) }.let { launcher ->
                { launcher.launch(FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", flow(activity.applicationContext).photoFile(request))) }
            }
            AttachKind.GALLERY -> register(request, ActivityResultContracts.PickMultipleVisualMedia(PICTURES_AT_ONCE)) { picked(request, it) }.let { launcher ->
                { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            }
            AttachKind.FILE -> register(request, ActivityResultContracts.OpenMultipleDocuments()) { picked(request, it) }.let { launcher ->
                { launcher.launch(arrayOf("*/*")) }
            }
        }
        return {
            try {
                open()
                true
            } catch (e: ActivityNotFoundException) {
                FileLogger.error("PhoneAttach", "no app for ${request.kind}", e)
                false
            }
        }
    }

    private fun picked(request: AttachRequest, uris: List<Uri>) {
        val app = activity.applicationContext
        val resolver = app.contentResolver
        part.picked(request.id, uris.size) { r ->
            withContext(Dispatchers.IO) { requests(app).fetch(r.id, r.kind, uris.map { uri -> Pick(resolver.attachmentName(uri)) { resolver.openInputStream(uri) } }) }
        }
    }

    private fun <I, O> register(request: AttachRequest, contract: ActivityResultContract<I, O>, onAnswer: (O) -> Unit): ActivityResultLauncher<I> {
        var launcher: ActivityResultLauncher<I>? = null
        launcher = activity.activityResultRegistry.register("attach-${request.id}", contract) { answer ->
            // not in here: the registry still holds the key while it calls back
            Handler(Looper.getMainLooper()).post { launcher?.unregister() }
            onAnswer(answer)
        }
        return launcher
    }

    /** [ActivityResultContracts.TakePicture] gives the uri alone; not every camera may write there without the flags. */
    private class TakePhoto : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri(null, input)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private companion object {
        const val PICTURES_AT_ONCE = 10

        /** The tab list of the current Activity, like [OrchestratorHolder]. */
        @Volatile var tabs: TabManager? = null

        private var ownRequests: AttachRequests? = null
        private var ownFlow: AttachFlow? = null

        /** One per process: an upload outlives the Activity it was started in. Created on the UI thread, in onCreate. */
        fun requests(context: Context): AttachRequests =
            ownRequests ?: AttachRequests(File(context.cacheDir, "capture")).also { ownRequests = it }

        fun flow(context: Context): AttachFlow = ownFlow ?: AttachFlow(
            requests(context), PromptDrafts.shared, CoroutineScope(SupervisorJob() + Dispatchers.Main),
            tabs = { tabs?.tabs?.value.orEmpty() },
            prepare = { kind, file, name -> withContext(Dispatchers.IO) { if (kind == AttachKind.FILE) file.readBytes() to name else encodePicture(file, name) } },
            upload = { sessionId, bytes, name ->
                val orchestrator = OrchestratorHolder.orchestrator ?: throw IOException("no orchestrator")
                withContext(Dispatchers.IO) { orchestrator.uploadFile(sessionId, bytes, name) }
            },
            say = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() },
        ).also { ownFlow = it }
    }
}

/** [file] as Claude reads it ([planPicture]), the right way up and without EXIF. */
private fun encodePicture(file: File, name: String): Pair<ByteArray, String> = try {
    val (picture, plan) = if (Build.VERSION.SDK_INT >= 28) decodePicture(file) else decodePictureOld(file)
    val png = if (plan.format == PictureFormat.PNG) picture.encoded(PictureFormat.PNG).takeIf { it.size <= PNG_MAX_BYTES } else null
    if (png != null) png to pictureName(name, PictureFormat.PNG)
    else picture.encoded(PictureFormat.JPEG) to pictureName(name, PictureFormat.JPEG)
} catch (e: OutOfMemoryError) {
    throw IOException("no memory for the picture", e)
}

private fun Bitmap.encoded(format: PictureFormat): ByteArray {
    // JPEG has no transparency and would show it black
    val source = if (format == PictureFormat.JPEG && hasAlpha()) {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(this@encoded, 0f, 0f, null) } }
    } else this
    if (Build.VERSION.SDK_INT >= 34) source.gainmap = null
    val out = ByteArrayOutputStream()
    val done = source.compress(if (format == PictureFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, out)
    if (!done) throw IOException("the picture was not encoded")
    return out.toByteArray()
}

/** Turned by its EXIF already; a picture that is cut off fails. */
@androidx.annotation.RequiresApi(28)
private fun decodePicture(file: File): Pair<Bitmap, PicturePlan> {
    lateinit var plan: PicturePlan
    val picture = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        plan = planPicture(info.mimeType, info.size.width, info.size.height)
        decoder.setTargetSize(plan.width, plan.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    return picture to plan
}

private fun decodePictureOld(file: File): Pair<Bitmap, PicturePlan> {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("not a picture")
    val plan = planPicture(bounds.outMimeType, bounds.outWidth, bounds.outHeight)
    val read = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = plan.sampleSize(bounds.outWidth, bounds.outHeight) })
        ?: throw IOException("not a picture")
    val turn = exifTurn(ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1))
    val matrix = Matrix().apply {
        postScale(plan.width / read.width.toFloat() * if (turn.mirrored) -1 else 1, plan.height / read.height.toFloat())
        postRotate(turn.degrees.toFloat())
    }
    return Bitmap.createBitmap(read, 0, 0, read.width, read.height, matrix, true) to plan
}

/**
 * Human-readable filename for a picked document.
 *
 * The URI's last path segment is a provider-internal row id
 * ("content://…/document/286496"), so using it produced uploads named
 * "286496.vnd.openxmlformats-officedocument.wordprocessingml.document" —
 * an id with the raw MIME subtype glued on. SAF exposes the real name in
 * OpenableColumns.DISPLAY_NAME; the segment is only a last resort, and
 * then the extension comes from MimeTypeMap ("docx", not the subtype).
 */
internal fun android.content.ContentResolver.attachmentName(uri: Uri): String {
    val displayName = try {
        query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
    } catch (e: Exception) {
        FileLogger.error("PhoneAttach", "DISPLAY_NAME query failed for $uri", e)
        null
    }
    val raw = displayName?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
        ?: "file_${System.currentTimeMillis()}"
    // Slashes (and a bare "..") would let a document name escape the
    // remote upload dir.
    val cleaned = raw.replace('/', '_').replace('\\', '_').trim()
    val name = if (cleaned.isEmpty() || cleaned.all { it == '.' }) {
        "file_${System.currentTimeMillis()}"
    } else cleaned
    if (name.substringAfterLast('.', "").isNotEmpty()) return name
    val ext = getType(uri)
        ?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        ?: return name
    return "$name.$ext"
}
