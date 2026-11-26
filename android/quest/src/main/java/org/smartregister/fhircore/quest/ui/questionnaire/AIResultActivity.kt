package org.smartregister.fhircore.quest.ui.questionnaire

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bumptech.glide.Glide
import org.smartregister.fhircore.engine.ui.theme.LighterBlue
import org.smartregister.fhircore.engine.ui.theme.PrimaryColor
import org.smartregister.fhircore.engine.util.extension.applyWindowInsetListener
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.quest.ml.ModelCatalog
import org.smartregister.fhircore.quest.ml.ResultScreenStyle
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.ScreeningTimer
import org.smartregister.fhircore.quest.theme.Colors
import org.smartregister.fhircore.quest.theme.Colors.WHITE
import org.smartregister.fhircore.quest.theme.body18Medium
import org.smartregister.fhircore.quest.ui.register.customui.ZoomableImageView

class AIResultActivity : ComponentActivity() {

    private val previewCacheDir by lazy {
        File(cacheDir, "ai_result_preview").also { it.mkdirs() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The case's class picks the screen: 3-class models get Blue / Orange / Red; 2-class models
        // (and callers that pass no class) keep today's two screens.
        val legacySuspicious = intent.getBooleanExtra("isSuspicious", false)
        val aiClass =
            intent.getStringExtra(EXTRA_AI_MODEL_ID)
                ?.let(ModelCatalog::byId)
                ?.classById(intent.getStringExtra(EXTRA_AI_CLASS_ID).orEmpty())
        val isSuspicious = aiClass?.isRefer ?: legacySuspicious
        val screenStyle =
            aiClass?.screen
                ?: if (isSuspicious) ResultScreenStyle.LEGACY_SUSPICIOUS else ResultScreenStyle.LEGACY_NON_SUSPICIOUS
        val suspiciousImages = intent.getStringArrayListExtra("suspiciousImages") ?: emptyList<String>()
        val screeningId = intent.getStringExtra(PostHogAnalytics.Props.SCREENING_ID)

        ScreeningTimer.markStep(screeningId, "ai_result_viewed")
        PostHogAnalytics.capture(
            PostHogAnalytics.Events.AI_RESULT_VIEWED,
            mapOf(
                PostHogAnalytics.Props.IS_SUSPICIOUS to isSuspicious,
                PostHogAnalytics.Props.SCREENING_ID to screeningId,
                PostHogAnalytics.Props.AI_CLASS to aiClass?.id,
            ),
        )

        // Copy images to a private cache dir off the main thread. Sync worker only deletes after a
        // successful network upload + server verification, so this copy always wins the race.
        // Copies are cleaned up in onDestroy.
        var displayImages by mutableStateOf(if (isSuspicious) suspiciousImages else emptyList<String>())
        if (isSuspicious && suspiciousImages.isNotEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                val cached = suspiciousImages.mapNotNull { copyToPreviewCache(it) }
                withContext(Dispatchers.Main) { displayImages = cached }
            }
        }

        setContent {
            MaterialTheme {
                AIResultScreen(
                    isSuspicious = isSuspicious,
                    screenStyle = screenStyle,
                    suspiciousImages = displayImages,
                    onClose = {
                        intent.putExtra("refer_case", false)
                        setResult(RESULT_OK, intent)
                        finish()
                    },
                    onRefer = {
                        PostHogAnalytics.capture(
                            PostHogAnalytics.Events.AI_REFER_CASE,
                            mapOf(
                                PostHogAnalytics.Props.IS_SUSPICIOUS to isSuspicious,
                                PostHogAnalytics.Props.SCREENING_ID to screeningId,
                                PostHogAnalytics.Props.AI_CLASS to aiClass?.id,
                            ),
                        )
                        intent.putExtra("refer_case", true)
                        setResult(RESULT_OK, intent)
                        finish()
                    }
                )
            }
        }

        // Preserve the pre-edge-to-edge look now that Android 16 (targetSdk 36) enforces
        // edge-to-edge and no longer honors windowOptOutEdgeToEdgeEnforcement.
        applyWindowInsetListener()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewCacheDir.deleteRecursively()
    }

    private fun copyToPreviewCache(sourcePath: String): String? {
        val path = sourcePath.trim()
        if (path.isEmpty()) return null
        return try {
            val destFile = File(previewCacheDir, "${path.hashCode()}.img")
            if (destFile.exists() && destFile.length() > 0) return destFile.absolutePath

            val uri = Uri.parse(path)
            val inputStream = when (uri.scheme?.lowercase()) {
                "content" -> contentResolver.openInputStream(uri)
                "file" -> File(uri.path ?: return null).takeIf { it.isFile }?.inputStream()
                else -> File(path).takeIf { it.isFile }?.inputStream()
                    ?: File(filesDir, path).takeIf { it.isFile }?.inputStream()
                    ?: File(cacheDir, path).takeIf { it.isFile }?.inputStream()
            } ?: return null

            inputStream.use { input -> destFile.outputStream().use { input.copyTo(it) } }
            destFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** The case's class id, e.g. `low-risk-suspicious`. */
        const val EXTRA_AI_CLASS_ID = "aiClassId"

        /** The model the case ran, which defines what [EXTRA_AI_CLASS_ID] means. */
        const val EXTRA_AI_MODEL_ID = "aiModelId"
    }
}

/**
 * Background, texts, illustration and buttons of each result screen.
 *
 * @property showsLesions false when the screen has no "AI-detected lesions" section; the summary
 *   is then centred in the space above the buttons.
 */
private data class ResultScreenContent(
    val background: Color,
    @androidx.annotation.StringRes val heading: Int,
    @androidx.annotation.StringRes val description: Int,
    @androidx.annotation.DrawableRes val illustration: Int,
    val illustrationSize: Dp = 120.dp,
    val maxPadding: Dp = 48.dp,
    val showsLesions: Boolean = true,
    @androidx.annotation.StringRes val referLabel: Int = R.string.refer_case,
    @androidx.annotation.StringRes val doneLabel: Int = R.string.done_upper,
)

private fun ResultScreenStyle.content(): ResultScreenContent =
    when (this) {
        ResultScreenStyle.LEGACY_SUSPICIOUS ->
            ResultScreenContent(
                Colors.CORNSILK,
                R.string.suspicious_result,
                R.string.suspicious_result_desc,
                R.drawable.positive_sign,
            )
        ResultScreenStyle.LEGACY_NON_SUSPICIOUS ->
            ResultScreenContent(
                LighterBlue,
                R.string.nonsuspicious_result,
                R.string.nonsuspicious_result_desc,
                R.drawable.negative_sign,
            )
        // Figma "AI Result / 3 class / 2": no lesion section, REFER CASE + DONE.
        ResultScreenStyle.BLUE ->
            ResultScreenContent(
                LighterBlue,
                R.string.nonsuspicious_result,
                R.string.nonsuspicious_result_desc,
                R.drawable.negative_sign,
                illustrationSize = 100.dp,
                maxPadding = 64.dp,
                showsLesions = false,
                referLabel = R.string.ai_result_refer_case,
                doneLabel = R.string.ai_result_done,
            )
        // Figma "AI Result / 3 class / 3": the high-risk layout in the legacy suspicious colours.
        ResultScreenStyle.ORANGE ->
            ResultScreenContent(
                Colors.CORNSILK,
                R.string.suspicious_result,
                R.string.suspicious_result_desc,
                R.drawable.positive_sign,
                illustrationSize = 100.dp,
                maxPadding = 64.dp,
            )
        ResultScreenStyle.RED ->
            ResultScreenContent(
                Colors.RESULT_RED,
                R.string.ai_result_high_risk,
                R.string.ai_result_high_risk_desc,
                R.drawable.ic_ai_result_high_risk,
                illustrationSize = 100.dp,
                maxPadding = 64.dp,
            )
    }

/** Fixed gaps between the illustration and the lesion photos. */
private val SECTION_GAPS = 48.dp

/** How much of the lesion photos shows above the buttons on the 360 x 640 dp Figma frame. */
private val LESION_PHOTO_PEEK = 102.dp

/**
 * Without a lesion section Figma sets the summary 26 dp above the centre of the space above the
 * buttons (128 dp above, 154 dp below on the 360 x 640 dp frame).
 */
private val SUMMARY_ABOVE_CENTRE = 26.dp

/** Lesion photo frame, 264 x 237 dp in Figma. */
private const val LESION_PHOTO_ASPECT_RATIO = 264f / 237f

/** Widest a lone lesion photo grows on large screens. */
private val SINGLE_LESION_PHOTO_MAX_WIDTH = 480.dp

/** Test tag of each lesion photo. */
internal const val LESION_PHOTO_TAG = "ai_result_lesion_photo"

/** Full line height on every line, as Figma lays text out (Compose trims the first and last). */
private val FIGMA_LINE_HEIGHT =
    LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

@Composable
fun AIResultScreen(
    isSuspicious: Boolean,
    suspiciousImages: List<String>,
    screenStyle: ResultScreenStyle =
        if (isSuspicious) ResultScreenStyle.LEGACY_SUSPICIOUS else ResultScreenStyle.LEGACY_NON_SUSPICIOUS,
    onClose: () -> Unit,
    onRefer: () -> Unit
) {
    val context = LocalContext.current
    // The case is already saved when this screen opens, so system back must report a result
    // (RESULT_OK, refer_case=false) like the Done button instead of returning the user to the
    // already-submitted form, where submitting again would register a duplicate case.
    BackHandler(onBack = onClose)
    val content = screenStyle.content()
    val backgroundColor = content.background
    val title = if (isSuspicious) stringResource(R.string.add_patient) else stringResource(R.string.ai_result_title)
    var fullScreenImageUrl by remember { mutableStateOf<String?>(null) }
    val displayableSuspiciousImages = remember(context, suspiciousImages) {
        suspiciousImages
            .map { it.trim() }
            .filter { it.isNotEmpty() && resolveImageLoadModel(context, it) != null }
            .distinct()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        // Plain row instead of TopAppBar: the design's bar is 56 dp and applyWindowInsetListener()
        // already pads the activity for the system bars, which TopAppBar would add a second time.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(PrimaryColor)
                .heightIn(min = 56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
            Text(
                text = title,
                style = body18Medium().copy(color = WHITE, fontSize = 20.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
            )
        }

        // Only the content scrolls. The buttons below it keep their place, so they stay fully visible
        // on short screens, with large text or with a 3-button navigation bar.
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().weight(1f)) {
            // Screens shorter than the design, and larger text, get less empty space around the
            // summary so the top of the lesion photos still shows above the buttons.
            val textHeight = 102.dp * LocalDensity.current.fontScale
            val freeHeight =
                maxHeight - content.illustrationSize - textHeight - SECTION_GAPS - LESION_PHOTO_PEEK
            val summaryPadding = (freeHeight / 2).coerceIn(16.dp, content.maxPadding)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement =
                    if (content.showsLesions) Arrangement.SpaceBetween else Arrangement.Center
            ) {
                if (content.showsLesions) {
                    ResultSummary(content = content, top = summaryPadding, bottom = summaryPadding)
                    DetectedLesions(
                        isSuspicious = isSuspicious,
                        images = displayableSuspiciousImages,
                        onImageClick = { fullScreenImageUrl = it }
                    )
                } else {
                    ResultSummary(content = content, top = 16.dp, bottom = 16.dp + SUMMARY_ABOVE_CENTRE)
                }
            }
        }

        ResultActions(
            isSuspicious = isSuspicious,
            referLabel = stringResource(content.referLabel),
            doneLabel = stringResource(content.doneLabel),
            onClose = onClose,
            onRefer = onRefer
        )
    }

    // Full Screen Overlay
    if (fullScreenImageUrl != null) {
        FullscreenImageOverlay(
            path = fullScreenImageUrl!!,
            onClose = { fullScreenImageUrl = null }
        )
    }
}

/** Illustration, heading and description. */
@Composable
private fun ResultSummary(content: ResultScreenContent, top: Dp, bottom: Dp) {
    // Grows with the user's font size so the lines break the same way until the screen edge.
    val descriptionWidth = with(LocalDensity.current) { 264.sp.toDp() }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = top, bottom = bottom)
    ) {
        Image(
            painter = painterResource(id = content.illustration),
            contentDescription = "Result Illustration",
            modifier = Modifier.size(content.illustrationSize)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(content.heading),
            style = body18Medium().copy(
                color = Color(0xFF3D392E),
                fontSize = 20.sp,
                lineHeight = 28.sp,
                lineHeightStyle = FIGMA_LINE_HEIGHT,
                fontWeight = FontWeight.Medium
            ),
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = stringResource(content.description),
            style = body18Medium().copy(
                color = Color(0xAB3D392E),
                fontWeight = FontWeight.Normal,
                lineHeight = 25.sp,
                lineHeightStyle = FIGMA_LINE_HEIGHT,
                fontSize = 18.sp,
            ),
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = descriptionWidth)
        )
    }
}

@Composable
private fun DetectedLesions(
    isSuspicious: Boolean,
    images: List<String>,
    onImageClick: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp, bottom = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.ai_detected_lesions),
            style = body18Medium().copy(
                color = Color(0xAB2F363D),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                lineHeightStyle = FIGMA_LINE_HEIGHT,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp
            ),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
        )

        if (isSuspicious && images.size == 1) {
            // A lone photo spans the width (same frame shape, so it is cropped, never stretched)
            // instead of sitting at the start of an otherwise empty row.
            LesionPhoto(
                path = images.single(),
                onClick = onImageClick,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(horizontal = 16.dp)
                    .widthIn(max = SINGLE_LESION_PHOTO_MAX_WIDTH)
                    .fillMaxWidth()
                    .aspectRatio(LESION_PHOTO_ASPECT_RATIO)
            )
        } else if (isSuspicious && images.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(images, key = { it }) { imagePath ->
                    LesionPhoto(
                        path = imagePath,
                        onClick = onImageClick,
                        modifier = Modifier.size(width = 264.dp, height = 237.dp)
                    )
                }
            }
        } else if (!isSuspicious) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .heightIn(min = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White.copy(alpha = 0.64f)),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = stringResource(R.string.no_lesions_found),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = body18Medium().copy(
                        color = Color(0xFF3D392E),
                        fontSize = 18.sp
                    )
                )
            }
        } else {
            // Suspicious but no images found
            Text(
                text = "No images available",
                color = Color.Gray,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun LesionPhoto(path: String, onClick: (String) -> Unit, modifier: Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color.White)
            .clickable { onClick(path) }
            .testTag(LESION_PHOTO_TAG),
        contentAlignment = Alignment.Center
    ) {
        LocalGlideImage(path = path, modifier = Modifier.fillMaxSize())
    }
}

/**
 * The fixed buttons at the bottom. They grow, never clip, when a label needs more than 48 dp, and
 * stack when the two labels do not fit next to each other (narrow screen, large text).
 */
@Composable
private fun ResultActions(
    isSuspicious: Boolean,
    referLabel: String,
    doneLabel: String,
    onClose: () -> Unit,
    onRefer: () -> Unit
) {
    val labelStyle = body18Medium().copy(
        letterSpacing = if (isSuspicious) 2.25.sp else 1.25.sp,
        fontSize = 16.sp
    )
    val labelPadding = PaddingValues(8.dp)
    val complete: @Composable (Modifier) -> Unit = { modifier ->
        Button(
            onClick = onClose,
            modifier = modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.buttonColors(containerColor = PrimaryColor),
            shape = RoundedCornerShape(2.dp),
            contentPadding = labelPadding
        ) {
            Text(
                text = doneLabel,
                style = labelStyle.copy(color = WHITE),
                textAlign = TextAlign.Center
            )
        }
    }
    if (isSuspicious) {
        complete(Modifier.fillMaxWidth().padding(16.dp))
        return
    }

    val refer: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            onClick = onRefer,
            modifier = modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(2.dp),
            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White),
            border = BorderStroke(1.dp, PrimaryColor),
            contentPadding = labelPadding
        ) {
            Text(
                text = referLabel,
                style = labelStyle.copy(color = PrimaryColor),
                textAlign = TextAlign.Center
            )
        }
    }
    val measurer = rememberTextMeasurer()
    val widestLabel =
        maxOf(
            measurer.measure(referLabel, labelStyle).size.width,
            measurer.measure(doneLabel, labelStyle).size.width,
        )
    val buttonWidth = with(LocalDensity.current) { widestLabel.toDp() } + 16.dp
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        if (buttonWidth * 2 + 16.dp <= maxWidth) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                refer(Modifier.weight(1f))
                complete(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                refer(Modifier.fillMaxWidth())
                complete(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
fun LocalGlideImage(
    path: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val imageModel = remember(context, path) { resolveImageLoadModel(context, path) }
    AndroidView(
        factory = { ctx ->
            androidx.appcompat.widget.AppCompatImageView(ctx).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            }
        },
        modifier = modifier,
        update = { view ->
            if (imageModel == null) {
                Glide.with(view.context).clear(view)
                view.setImageResource(android.R.drawable.ic_menu_gallery)
            } else {
                Glide.with(view.context)
                    .load(imageModel)
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .error(android.R.drawable.ic_menu_gallery)
                    .into(view)
            }
        }
    )
}

@Composable
fun FullscreenImageOverlay(
    path: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val imageModel = remember(context, path) { resolveImageLoadModel(context, path) }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        BackHandler(onBack = onClose)
        
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            // Main Zoomable Image
            AndroidView(
                factory = { ctx ->
                    ZoomableImageView(ctx)
                },
                modifier = Modifier.fillMaxSize(),
                update = { view ->
                    Glide.with(view.context)
                        .load(imageModel)
                        .error(android.R.drawable.ic_menu_delete)
                        .into(view)
                }
            )

            // Close Button as per Figma
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 40.dp, end = 16.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.2f))
                    .clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_cancel),
                    contentDescription = "Close",
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
        }
    }
}

private fun resolveImageLoadModel(context: Context, rawPath: String): Any? {
    val path = rawPath.trim()
    if (path.isEmpty()) return null

    val uri = Uri.parse(path)
    when (uri.scheme?.lowercase()) {
        "content" -> return uri.takeIf { context.canOpenUri(it) }
        "file" -> return uri.path
            ?.let(::File)
            ?.takeIf { it.isFile }
            ?.let { Uri.fromFile(it) }
        "http", "https" -> return path
    }

    val directFile = File(path)
    if (directFile.isAbsolute) return directFile.takeIf { it.isFile }

    return listOf(
        File(context.filesDir, path),
        File(context.cacheDir, path),
    ).firstOrNull { it.isFile }
}

private fun Context.canOpenUri(uri: Uri): Boolean =
    runCatching {
        contentResolver.openInputStream(uri)?.use { true } == true
    }.getOrDefault(false)
