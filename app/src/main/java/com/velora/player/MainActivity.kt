package com.velora.player

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.webkit.WebViewAssetLoader
import com.google.common.util.concurrent.ListenableFuture
import com.velora.player.audio.AudioRepository
import com.velora.player.audio.AudioTrack
import com.velora.player.audio.VeloraDatabase
import com.velora.player.playback.VeloraPlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var repository: AudioRepository
    private lateinit var database: VeloraDatabase
    private lateinit var webView: WebView
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var activeTracks: List<AudioTrack> = emptyList()
    private var trashTracks: List<AudioTrack> = emptyList()
    private var activeQueue: List<AudioTrack> = emptyList()
    private var loadedQueueUris: List<String> = emptyList()
    private var pendingPlayUri: String? = null
    private var pageReady = false
    private var artworkDirty = true
    private var restoredLastTrack = false
    private var pendingOperation: PendingMediaOperation? = null
    private var speed = 1f
    private var pitch = 1f
    private var repeatOne = false
    private var muted = false
    private var savedVolume = 1f
    private var artworkData: String? = null
    private var scanJob: Job? = null
    private val uiHandler = Handler(Looper.getMainLooper())

    private sealed interface PendingMediaOperation {
        data class Delete(val uri: String) : PendingMediaOperation
        data class DeleteMany(val uris: List<String>) : PendingMediaOperation
        data class Rename(val uri: String, val title: String) : PendingMediaOperation
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = hasAudioPermission()
        if (granted) scanLibrary() else notifyWeb("لم يُمنح إذن الصوتيات. افتح إعدادات التطبيق واسمح بالوصول إلى الموسيقى والصوت.")
        refreshNativeState()
    }

    private val mediaWriteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val operation = pendingOperation
        pendingOperation = null
        if (result.resultCode != Activity.RESULT_OK || operation == null) {
            notifyWeb("لم تتم الموافقة على تعديل الملف.")
            return@registerForActivityResult
        }
        when (operation) {
            is PendingMediaOperation.Delete -> lifecycleScope.launch(Dispatchers.IO) {
                repository.removeDatabaseRecord(operation.uri)
                withContext(Dispatchers.Main) {
                    notifyWeb("تم حذف الملف من الجهاز.")
                    refreshNativeState()
                }
            }
            is PendingMediaOperation.DeleteMany -> lifecycleScope.launch(Dispatchers.IO) {
                operation.uris.forEach { repository.removeDatabaseRecord(it) }
                withContext(Dispatchers.Main) {
                    notifyWeb("تم حذف ${operation.uris.size} ملفاً بعد موافقة Android.")
                    refreshNativeState()
                }
            }
            is PendingMediaOperation.Rename -> performRename(operation.uri, operation.title)
        }
    }

    private val artworkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val encoded = encodeArtwork(uri)
                val saved = encoded?.let { value ->
                    runCatching {
                        val bytes = Base64.decode(value.substringAfter(','), Base64.NO_WRAP)
                        File(filesDir, "velora-cover.jpg").writeBytes(bytes)
                        true
                    }.getOrDefault(false)
                } ?: false

                withContext(Dispatchers.Main) {
                    if (saved && encoded != null) {
                        artworkData = encoded
                        artworkDirty = true
                        pushPlayerState()
                        notifyWeb("تم حفظ صورة الغلاف بنجاح.")
                    } else {
                        notifyWeb("تعذر قراءة الصورة أو حفظها. جرّب صورة أخرى.")
                    }
                }
            }
        }
    }

    private val preferences by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private val playerTicker = object : Runnable {
        override fun run() {
            if (pageReady) pushPlayerState()
            uiHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(3, 4, 7)
        window.navigationBarColor = android.graphics.Color.rgb(3, 4, 7)

        database = VeloraDatabase.get(this)
        repository = AudioRepository(this, database.audioDao())
        speed = preferences.getFloat(KEY_SPEED, 1f).coerceIn(0.65f, 2f)
        pitch = preferences.getFloat(KEY_PITCH, 1f).coerceIn(0.75f, 1.25f)
        repeatOne = preferences.getBoolean(KEY_REPEAT, false)
        artworkData = null

        setupWebView()
        lifecycleScope.launch(Dispatchers.IO) {
            val coverFile = File(filesDir, "velora-cover.jpg")
            val savedCover = runCatching {
                if (coverFile.isFile && coverFile.length() in 1..2_000_000L) {
                    "data:image/jpeg;base64," + Base64.encodeToString(coverFile.readBytes(), Base64.NO_WRAP)
                } else null
            }.getOrNull()
            withContext(Dispatchers.Main) {
                artworkData = savedCover
                artworkDirty = true
                pushPlayerState()
            }
        }
        connectPlaybackController()
        observeLibrary()
        uiHandler.post(playerTicker)
        requestInitialPermissionOnce()
    }

    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.blockNetworkLoads = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            addJavascriptInterface(VeloraBridge(), "Velora")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    android.util.Log.e(
                        "VeloraWeb",
                        "${message.message()} | line ${message.lineNumber()} | ${message.sourceId()}"
                    )
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    android.util.Log.e(
                        "VeloraWeb",
                        "LOAD ERROR: ${request.url} | ${error.description}"
                    )
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return request.url.scheme != "https" || request.url.host != "appassets.androidplatform.net"
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    artworkDirty = true
                    pushLibrary()
                    pushTrash()
                    pushPlayerState()
                    pushPermissionState()
                }
            }
            setBackgroundColor(android.graphics.Color.rgb(3, 4, 7))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
        }
        setContentView(webView)
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun connectPlaybackController() {
        val token = SessionToken(this, ComponentName(this, VeloraPlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync().also { future ->
            future.addListener({
                runCatching { future.get() }.onSuccess { mediaController ->
                    controller = mediaController
                    mediaController.repeatMode = if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                    applyPlaybackParameters()
                    mediaController.addListener(object : Player.Listener {
                        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                            val uri = mediaItem?.mediaId ?: return
                            preferences.edit().putString(KEY_LAST_TRACK, uri).apply()
                            pushPlayerState()
                        }

                        override fun onIsPlayingChanged(isPlaying: Boolean) = pushPlayerState()
                        override fun onPlaybackStateChanged(playbackState: Int) = pushPlayerState()
                    })
                    pendingPlayUri?.let { uri ->
                        pendingPlayUri = null
                        playTrack(uri, "[]")
                    }
                    prepareLastTrackIfNeeded()
                    pushPlayerState()
                }.onFailure { notifyWeb("تعذر تهيئة محرك الصوت: ${it.localizedMessage ?: "خطأ غير معروف"}") }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun observeLibrary() {
        lifecycleScope.launch {
            repository.active.collectLatest { items ->
                activeTracks = items
                if (activeQueue.isEmpty()) activeQueue = items
                prepareLastTrackIfNeeded()
                pushLibrary()
                pushPlayerState()
            }
        }
        lifecycleScope.launch {
            repository.trash.collectLatest { items ->
                trashTracks = items
                pushTrash()
            }
        }
    }

    private fun requestInitialPermissionOnce() {
        if (hasAudioPermission()) {
            scanLibrary()
            return
        }
        val alreadyAsked = getSharedPreferences(PERMISSIONS_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_ASKED_AUDIO_ONCE, false)
        if (!alreadyAsked) {
            getSharedPreferences(PERMISSIONS_PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_ASKED_AUDIO_ONCE, true).apply()
            val requested = buildList {
                add(audioPermissionName())
                if (Build.VERSION.SDK_INT <= 28) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            permissionLauncher.launch(requested.toTypedArray())
        } else {
            pushPermissionState()
        }
    }

    private fun audioPermissionName(): String = if (Build.VERSION.SDK_INT >= 33) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, audioPermissionName()) == PackageManager.PERMISSION_GRANTED

    private fun scanLibrary() {
        if (!hasAudioPermission()) {
            pushPermissionState()
            return
        }
        if (scanJob?.isActive == true) return
        scanJob = lifecycleScope.launch(Dispatchers.IO) {
            runCatching { repository.scanDevice() }
                .onSuccess { count -> withContext(Dispatchers.Main) { notifyWeb("تم فحص الصوتيات على الهاتف: $count ملف."); pushPermissionState() } }
                .onFailure { error -> withContext(Dispatchers.Main) { notifyWeb("تعذر فحص مكتبة الصوت: ${error.localizedMessage ?: "خطأ غير معروف"}") } }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::repository.isInitialized && hasAudioPermission()) scanLibrary()
        pushPermissionState()
        pushPlayerState()
    }

    private fun prepareLastTrackIfNeeded() {
        val player = controller ?: return
        if (restoredLastTrack || player.currentMediaItem != null || pendingPlayUri != null) return
        val lastUri = preferences.getString(KEY_LAST_TRACK, null) ?: return
        val queue = queueTracksForCurrentSort()
        val index = queue.indexOfFirst { it.uri == lastUri }
        if (index < 0) return
        val mediaItems = queue.map { track ->
            val metadata = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist("Velora Player")
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .build()
            MediaItem.Builder().setMediaId(track.uri).setUri(Uri.parse(track.uri))
                .setMediaMetadata(metadata).build()
        }
        val saved = queue[index].lastPositionMs.coerceAtLeast(0L)
        activeQueue = queue
        loadedQueueUris = queue.map { it.uri }
        player.setMediaItems(mediaItems, index, saved)
        player.prepare()
        player.pause()
        restoredLastTrack = true
    }

    private fun queueTracksForCurrentSort(): List<AudioTrack> {
        val tracks = activeTracks
        return when (preferences.getString(KEY_SORT, "newest")) {
            "oldest" -> tracks.sortedBy { it.dateAddedSec }
            "modifiedNew" -> tracks.sortedByDescending { it.dateModifiedSec }
            "modifiedOld" -> tracks.sortedBy { it.dateModifiedSec }
            "metadataNew" -> tracks.sortedByDescending { it.metadataDateMs ?: it.dateAddedSec * 1_000L }
            "metadataOld" -> tracks.sortedBy { it.metadataDateMs ?: it.dateAddedSec * 1_000L }
            "downloads" -> tracks.sortedWith(compareByDescending<AudioTrack> { it.relativePath.contains("download", true) }.thenByDescending { it.dateAddedSec })
            "nameAsc" -> tracks.sortedWith(compareBy<AudioTrack, String>(String.CASE_INSENSITIVE_ORDER) { it.title })
            "nameDesc" -> tracks.sortedWith(compareByDescending<AudioTrack, String>(String.CASE_INSENSITIVE_ORDER) { it.title })
            "longest" -> tracks.sortedByDescending { it.durationMs }
            "shortest" -> tracks.sortedBy { it.durationMs }
            "biggest" -> tracks.sortedByDescending { it.sizeBytes }
            else -> tracks.sortedByDescending { it.dateAddedSec }
        }
    }

    private fun refreshMetadataDates() = lifecycleScope.launch(Dispatchers.IO) {
        runCatching { repository.fillMissingMetadataDates() }
            .onSuccess { withContext(Dispatchers.Main) { pushLibrary(); notifyWeb("اكتمل فحص تواريخ الملفات الداخلية.") } }
            .onFailure { withContext(Dispatchers.Main) { notifyWeb("تعذر قراءة بعض بيانات التاريخ.") } }
    }

    private fun playTrack(uri: String, orderedQueueJson: String) {
        val player = controller
        if (player == null) {
            pendingPlayUri = uri
            return
        }
        val requestedOrder = runCatching {
            val array = JSONArray(orderedQueueJson)
            (0 until array.length()).map { array.getString(it) }
        }.getOrDefault(emptyList())
        val byUri = activeTracks.associateBy { it.uri }
        val ordered = requestedOrder.mapNotNull { byUri[it] }.distinctBy { it.uri }
            .ifEmpty { activeTracks }
        val queue = if (ordered.any { it.uri == uri }) ordered else listOfNotNull(byUri[uri]) + ordered
        if (queue.isEmpty()) return
        val index = queue.indexOfFirst { it.uri == uri }.coerceAtLeast(0)
        activeQueue = queue
        val selected = queue[index]
        val savedPosition = selected.lastPositionMs.coerceAtLeast(0L)
        val requestedUris = queue.map { it.uri }

        if (loadedQueueUris == requestedUris &&
            player.mediaItemCount == requestedUris.size
        ) {
            // القائمة جاهزة: انتقل مباشرة دون إعادة إنشاء MediaItems أو prepare.
            player.seekTo(index, savedPosition)
        } else {
            val mediaItems = queue.map { track ->
                val metadata = MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist("Velora Player")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build()
                MediaItem.Builder()
                    .setMediaId(track.uri)
                    .setUri(Uri.parse(track.uri))
                    .setMediaMetadata(metadata)
                    .build()
            }
            player.setMediaItems(mediaItems, index, savedPosition)
            loadedQueueUris = requestedUris
            player.prepare()
        }

        player.repeatMode = if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.play()
        preferences.edit().putString(KEY_LAST_TRACK, selected.uri).apply()
        pushPlayerState()
    }

    private fun applyPlaybackParameters() {
        controller?.playbackParameters = PlaybackParameters(speed, pitch)
    }

    private fun setSpeed(value: Float) {
        speed = value.coerceIn(0.65f, 2f)
        preferences.edit().putFloat(KEY_SPEED, speed).apply()
        applyPlaybackParameters()
        pushPlayerState()
    }

    private fun setPitch(value: Float) {
        pitch = value.coerceIn(0.75f, 1.25f)
        preferences.edit().putFloat(KEY_PITCH, pitch).apply()
        applyPlaybackParameters()
        pushPlayerState()
    }

    private fun setRepeat(enabled: Boolean) {
        repeatOne = enabled
        preferences.edit().putBoolean(KEY_REPEAT, enabled).apply()
        controller?.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        pushPlayerState()
    }

    private fun toggleMute() {
        val player = controller ?: return
        val nextVolume = if (muted) savedVolume.coerceIn(0f, 1f) else 0f
        if (!muted) savedVolume = player.volume.coerceIn(0f, 1f).takeIf { it > 0f } ?: 1f
        player.volume = nextVolume
        muted = !muted
        runCatching {
            startService(Intent(this, VeloraPlaybackService::class.java)
                .setAction(VeloraPlaybackService.ACTION_SET_VOLUME)
                .putExtra(VeloraPlaybackService.EXTRA_VOLUME, nextVolume))
        }
        pushPlayerState()
    }

    private fun setSkipSeconds(value: Int) {
        preferences.edit().putInt(KEY_SKIP_SECONDS, value.coerceIn(1, 86_400)).apply()
        pushPlayerState()
    }

    private fun setSleepTimer(minutes: Int) {
        val safe = minutes.coerceIn(0, 24 * 60)
        val intent = Intent(this, VeloraPlaybackService::class.java).apply {
            action = if (safe == 0) VeloraPlaybackService.ACTION_CANCEL_SLEEP else VeloraPlaybackService.ACTION_SET_SLEEP
            putExtra(VeloraPlaybackService.EXTRA_MINUTES, safe)
        }
        runCatching { startService(intent) }.onFailure { notifyWeb("تعذر تشغيل مؤقت النوم.") }
        pushPlayerState()
    }

    private fun toggleFavorite(uri: String) = lifecycleScope.launch(Dispatchers.IO) {
        val state = repository.toggleFavorite(uri)
        withContext(Dispatchers.Main) {
            notifyWeb(if (state) "أُضيف إلى المفضلة." else "أُزيل من المفضلة.")
            pushLibrary()
        }
    }

    private fun moveToTrash(uri: String) = lifecycleScope.launch {
        // Detach the item from the active Media3 queue on the main thread before moving it.
        withContext(Dispatchers.Main) {
            val player = controller
            if (player != null) {
                val index = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == uri }
                if (index != null) {
                    if (player.currentMediaItem?.mediaId == uri) player.pause()
                    player.removeMediaItem(index)
                    if (player.mediaItemCount == 0) player.stop()
                }
            }
        }
        withContext(Dispatchers.IO) { repository.trash(uri) }
        if (preferences.getString(KEY_LAST_TRACK, null) == uri) preferences.edit().remove(KEY_LAST_TRACK).apply()
        notifyWeb("نُقل الملف إلى سلة التطبيق وأُزيل من قائمة التشغيل.")
        pushLibrary()
        pushTrash()
        pushPlayerState()
    }

    private fun restoreTrack(uri: String) = lifecycleScope.launch(Dispatchers.IO) {
        repository.restore(uri)
        withContext(Dispatchers.Main) { notifyWeb("تمت استعادة الملف إلى المكتبة."); pushLibrary(); pushTrash() }
    }

    private fun shareTrack(uri: String) {
        val item = activeTracks.firstOrNull { it.uri == uri } ?: trashTracks.firstOrNull { it.uri == uri } ?: return
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = item.mimeType.ifBlank { "audio/*" }
                putExtra(Intent.EXTRA_STREAM, Uri.parse(item.uri))
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "مشاركة المقطع الصوتي"))
        }.onFailure { notifyWeb("تعذرت مشاركة الملف.") }
    }

    private fun renameTrack(uri: String, rawTitle: String) {
        val title = rawTitle.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").take(140)
        if (title.isBlank()) { notifyWeb("اكتب اسماً صالحاً للملف."); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val request = MediaStore.createWriteRequest(contentResolver, listOf(Uri.parse(uri)))
                pendingOperation = PendingMediaOperation.Rename(uri, title)
                mediaWriteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            }.onFailure { notifyWeb("تعذر طلب إذن تعديل اسم الملف: ${it.localizedMessage ?: "خطأ"}") }
        } else performRename(uri, title)
    }

    private fun performRename(uri: String, title: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val mediaUri = Uri.parse(uri)
            val oldName = contentResolver.query(mediaUri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }.orEmpty()
            val extension = oldName.substringAfterLast('.', "").takeIf { it.isNotBlank() }
            val normalized = if (extension != null && !title.endsWith(".$extension", true)) "$title.$extension" else title
            val result = try {
                val values = ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, normalized) }
                contentResolver.update(mediaUri, values, null, null)
            } catch (recoverable: RecoverableSecurityException) {
                withContext(Dispatchers.Main) {
                    pendingOperation = PendingMediaOperation.Rename(uri, title)
                    mediaWriteLauncher.launch(
                        IntentSenderRequest.Builder(recoverable.userAction.actionIntent.intentSender).build()
                    )
                }
                return@launch
            } catch (_: Exception) {
                -1
            }
            if (result > 0) repository.updateTitle(uri, title)
            withContext(Dispatchers.Main) {
                notifyWeb(if (result > 0) "تم تعديل اسم الملف." else "لم يسمح Android بتعديل الاسم؛ قد يحتاج هذا الملف موافقة النظام.")
                scanLibrary()
            }
        }
    }

    private fun requestPermanentDelete(uri: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val request = MediaStore.createDeleteRequest(contentResolver, listOf(Uri.parse(uri)))
                pendingOperation = PendingMediaOperation.Delete(uri)
                mediaWriteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            }.onFailure { notifyWeb("تعذر طلب حذف الملف من Android: ${it.localizedMessage ?: "خطأ"}") }
        } else lifecycleScope.launch(Dispatchers.IO) {
            val deleted = try {
                contentResolver.delete(Uri.parse(uri), null, null) > 0
            } catch (recoverable: RecoverableSecurityException) {
                withContext(Dispatchers.Main) {
                    pendingOperation = PendingMediaOperation.Delete(uri)
                    mediaWriteLauncher.launch(
                        IntentSenderRequest.Builder(recoverable.userAction.actionIntent.intentSender).build()
                    )
                }
                return@launch
            } catch (_: Exception) { false }
            if (deleted) repository.removeDatabaseRecord(uri)
            withContext(Dispatchers.Main) { notifyWeb(if (deleted) "تم حذف الملف نهائياً." else "لم يسمح مزود الملفات بالحذف."); pushTrash() }
        }
    }

    private fun requestDeleteAllTrash() {
        val uris = trashTracks.map { it.uri }.distinct()
        if (uris.isEmpty()) { notifyWeb("سلة المهملات فارغة."); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val batch = uris.take(2_000)
            runCatching {
                val request = MediaStore.createDeleteRequest(contentResolver, batch.map { Uri.parse(it) })
                pendingOperation = PendingMediaOperation.DeleteMany(batch)
                mediaWriteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                if (uris.size > batch.size) notifyWeb("سيتم حذف أول 2000 ملف بعد الموافقة؛ أعد إفراغ السلة للدفعة المتبقية.")
            }.onFailure { notifyWeb("تعذر طلب حذف المجموعة من Android: ${it.localizedMessage ?: "خطأ"}") }
        } else lifecycleScope.launch(Dispatchers.IO) {
            var deleted = 0
            uris.forEach { uri ->
                val success = runCatching { contentResolver.delete(Uri.parse(uri), null, null) > 0 }.getOrDefault(false)
                if (success) { repository.removeDatabaseRecord(uri); deleted++ }
            }
            withContext(Dispatchers.Main) { notifyWeb("حُذف نهائياً $deleted ملفاً."); pushTrash() }
        }
    }

    private fun removeDuplicates() = lifecycleScope.launch(Dispatchers.IO) {
        withContext(Dispatchers.Main) { notifyWeb("بدأ فحص البصمات. لن يُصنّف الملف مكرراً إلا إذا تطابقت بايتاته بالكامل.") }
        val count = runCatching { repository.removeExactDuplicates { done, total ->
            if (done % 12 == 0 || done == total) runOnUiThread { callJs("window.onDuplicateProgress", JSONObject().put("done", done).put("total", total).toString()) }
        } }.getOrElse {
            withContext(Dispatchers.Main) { notifyWeb("تعذر إكمال فحص المكررات: ${it.localizedMessage ?: "خطأ"}") }
            return@launch
        }
        withContext(Dispatchers.Main) {
            notifyWeb("انتهى الفحص: نُقلت $count نسخة مطابقة تماماً إلى السلة. لم يُحذف أي ملف أصلي نهائياً.")
            pushLibrary(); pushTrash()
        }
    }

    private fun encodeArtwork(uri: Uri): String? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 900 || bounds.outHeight / sample > 900) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
        val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
        bitmap.recycle()
        "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    private fun refreshNativeState() {
        pushPermissionState()
        pushLibrary()
        pushTrash()
        pushPlayerState()
    }

    private fun pushLibrary() {
        if (!pageReady) return
        val data = JSONArray()
        activeTracks.forEach { track -> data.put(track.toJson()) }
        callJs("window.onNativeLibrary", data.toString())
    }

    private fun pushTrash() {
        if (!pageReady) return
        val data = JSONArray()
        trashTracks.forEach { track -> data.put(track.toJson()) }
        callJs("window.onNativeTrash", data.toString())
    }

    private fun pushPermissionState() {
        if (!pageReady) return
        val state = JSONObject()
            .put("audioGranted", hasAudioPermission())
            .put("askedOnce", getSharedPreferences(PERMISSIONS_PREFS, MODE_PRIVATE).getBoolean(KEY_ASKED_AUDIO_ONCE, false))
            .put("api", Build.VERSION.SDK_INT)
        callJs("window.onNativePermission", state.toString())
    }

    private fun pushPlayerState() {
        if (!pageReady) return
        val player = controller
        val uri = player?.currentMediaItem?.mediaId
        val state = JSONObject()
            .put("currentUri", uri ?: JSONObject.NULL)
            .put("positionMs", player?.currentPosition?.coerceAtLeast(0L) ?: 0L)
            .put("durationMs", player?.duration?.takeIf { it > 0L } ?: activeTracks.firstOrNull { it.uri == uri }?.durationMs ?: 0L)
            .put("playing", player?.isPlaying ?: false)
            .put("ready", player != null)
            .put("speed", speed.toDouble())
            .put("pitch", pitch.toDouble())
            .put("repeatOne", repeatOne)
            .put("muted", muted)
            .put("skipSeconds", preferences.getInt(KEY_SKIP_SECONDS, 20))
            .put("sleepEndAt", getSharedPreferences(VeloraPlaybackService.PREFS, MODE_PRIVATE).getLong(VeloraPlaybackService.KEY_SLEEP_END, 0L))
            .put("lastTrackUri", preferences.getString(KEY_LAST_TRACK, null) ?: JSONObject.NULL)
            .put("sort", preferences.getString(KEY_SORT, "newest"))
        if (artworkDirty) {
            state.put("artwork", artworkData ?: JSONObject.NULL)
            artworkDirty = false
        }
        callJs("window.onNativePlayerState", state.toString())
    }

    private fun callJs(functionName: String, json: String) {
        if (!pageReady || !::webView.isInitialized) return
        webView.post {
            webView.evaluateJavascript("$functionName($json)", null)
        }
    }

    private fun notifyWeb(message: String) {
        if (!pageReady) return
        callJs("window.onNativeMessage", JSONObject.quote(message))
    }

    private fun AudioTrack.toJson() = JSONObject()
        .put("uri", uri)
        .put("title", title)
        .put("durationMs", durationMs)
        .put("sizeBytes", sizeBytes)
        .put("dateAddedSec", dateAddedSec)
        .put("dateModifiedSec", dateModifiedSec)
        .put("relativePath", relativePath)
        .put("mimeType", mimeType)
        .put("lastPositionMs", lastPositionMs)
        .put("favorite", isFavorite)
        .put("trashReason", trashReason)
        .put("metadataDateMs", metadataDateMs ?: JSONObject.NULL)

    private fun openAppPermissionSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.fromParts("package", packageName, null)))
    }

    private inner class VeloraBridge {
        @JavascriptInterface fun play(uri: String, orderedQueueJson: String) = runOnUiThread { playTrack(uri, orderedQueueJson) }
        @JavascriptInterface fun playSummary(uri: String, orderedQueueJson: String) = runOnUiThread { playTrack(uri, orderedQueueJson) }
        @JavascriptInterface fun togglePlayPause() = runOnUiThread { controller?.let { if (it.isPlaying) it.pause() else it.play(); pushPlayerState() } }
        @JavascriptInterface fun next() = runOnUiThread { controller?.seekToNextMediaItem() }
        @JavascriptInterface fun previous() = runOnUiThread { controller?.seekToPreviousMediaItem() }
        @JavascriptInterface fun seekTo(positionMs: String) = runOnUiThread { controller?.seekTo(positionMs.toLongOrNull()?.coerceAtLeast(0L) ?: 0L); pushPlayerState() }
        @JavascriptInterface fun seekBy(seconds: String) = runOnUiThread {
            val player = controller ?: return@runOnUiThread
            val delta = (seconds.toLongOrNull() ?: 0L).coerceIn(-86_400L, 86_400L) * 1_000L
            val max = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (player.currentPosition + delta).coerceIn(0L, max)
            player.seekTo(target)
            pushPlayerState()
        }
        @JavascriptInterface fun setSpeed(value: String) = runOnUiThread { this@MainActivity.setSpeed(value.toFloatOrNull() ?: 1f) }
        @JavascriptInterface fun setPitch(value: String) = runOnUiThread { this@MainActivity.setPitch(value.toFloatOrNull() ?: 1f) }
        @JavascriptInterface fun setRepeat(enabled: Boolean) = runOnUiThread { this@MainActivity.setRepeat(enabled) }
        @JavascriptInterface fun toggleMute() = runOnUiThread { this@MainActivity.toggleMute() }
        @JavascriptInterface fun setSkipSeconds(value: String) = runOnUiThread { this@MainActivity.setSkipSeconds(value.toIntOrNull() ?: 20) }
        @JavascriptInterface fun setSort(value: String) = runOnUiThread {
            val allowed = setOf("newest", "oldest", "modifiedNew", "modifiedOld", "metadataNew", "metadataOld", "downloads", "nameAsc", "nameDesc", "longest", "shortest", "biggest")
            if (value in allowed) preferences.edit().putString(KEY_SORT, value).apply()
            if (value == "metadataNew" || value == "metadataOld") this@MainActivity.refreshMetadataDates()
        }
        @JavascriptInterface fun refreshMetadataDates() { this@MainActivity.refreshMetadataDates() }
        @JavascriptInterface fun setSleepTimer(minutes: String) = runOnUiThread { this@MainActivity.setSleepTimer(minutes.toIntOrNull() ?: 0) }
        @JavascriptInterface fun cancelSleepTimer() = runOnUiThread { this@MainActivity.setSleepTimer(0) }
        @JavascriptInterface fun toggleFavorite(uri: String) { this@MainActivity.toggleFavorite(uri) }
        @JavascriptInterface fun moveToTrash(uri: String) { this@MainActivity.moveToTrash(uri) }
        @JavascriptInterface fun restore(uri: String) { this@MainActivity.restoreTrack(uri) }
        @JavascriptInterface fun share(uri: String) = runOnUiThread { shareTrack(uri) }
        @JavascriptInterface fun rename(uri: String, title: String) = runOnUiThread { renameTrack(uri, title) }
        @JavascriptInterface fun deletePermanently(uri: String) = runOnUiThread { requestPermanentDelete(uri) }
        @JavascriptInterface fun deleteAllTrash() = runOnUiThread { requestDeleteAllTrash() }
        @JavascriptInterface fun removeDuplicates() { this@MainActivity.removeDuplicates() }
        @JavascriptInterface fun refreshLibrary() = runOnUiThread { scanLibrary() }
        @JavascriptInterface fun requestAudioPermission() = runOnUiThread {
            if (hasAudioPermission()) scanLibrary() else {
                val asked = getSharedPreferences(PERMISSIONS_PREFS, MODE_PRIVATE).getBoolean(KEY_ASKED_AUDIO_ONCE, false)
                if (!asked) requestInitialPermissionOnce() else openAppPermissionSettings()
            }
        }
        @JavascriptInterface fun openPermissionSettings() = runOnUiThread { openAppPermissionSettings() }
        @JavascriptInterface fun selectArtwork() = runOnUiThread {
            runCatching {
                artworkLauncher.launch(arrayOf("image/*"))
            }.onFailure {
                notifyWeb("تعذر فتح معرض الصور: ${it.localizedMessage ?: "خطأ غير معروف"}")
            }
        }
        @JavascriptInterface fun clearArtwork() = runOnUiThread {
            artworkData = null
            artworkDirty = true
            lifecycleScope.launch(Dispatchers.IO) { runCatching { File(filesDir, "velora-cover.jpg").delete() } }
            pushPlayerState()
        }
        @JavascriptInterface fun setFullScreen(enabled: Boolean) = runOnUiThread {
            val decor = window.decorView
            decor.systemUiVisibility = if (enabled) {
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else 0
        }
    }


    override fun onBackPressed() {
        if (pageReady) {
            webView.evaluateJavascript("window.veloraBack ? window.veloraBack() : false") { handled ->
                if (handled != "true") super.onBackPressed()
            }
        } else super.onBackPressed()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "velora_preferences"
        private const val PERMISSIONS_PREFS = "velora_permissions"
        private const val KEY_ASKED_AUDIO_ONCE = "asked_audio_once"
        private const val KEY_SPEED = "playback_speed"
        private const val KEY_PITCH = "playback_pitch"
        private const val KEY_REPEAT = "repeat_one"
        private const val KEY_SKIP_SECONDS = "skip_seconds"
        private const val KEY_LAST_TRACK = "last_track_uri"
        private const val KEY_SORT = "library_sort"
    }
}
