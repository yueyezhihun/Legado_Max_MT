package io.legado.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.data.entities.HttpTTS
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.InputStreamDataSource
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.tts.ReadAloudHighlight
import io.legado.app.model.tts.TtsCharProgress
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.jsonPath
import io.legado.app.utils.postEvent
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Response
import org.htmlunit.corejs.javascript.WrappedException
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * 在线朗读
 */
@SuppressLint("UnsafeOptInUsageError")
class HttpReadAloudService : BaseReadAloudService(),
    Player.Listener {
    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this).build()
    }
    private val ttsFolderPath: String by lazy {
        cacheDir.absolutePath + File.separator + "httpTTS" + File.separator
    }
    private val cache by lazy {
        SimpleCache(
            File(cacheDir, "httpTTS_cache"),
            LeastRecentlyUsedCacheEvictor(128 * 1024 * 1024),
            StandaloneDatabaseProvider(appCtx)
        )
    }
    private val cacheDataSinkFactory by lazy {
        CacheDataSink.Factory()
            .setCache(cache)
    }
    private val loadErrorHandlingPolicy by lazy {
        CustomLoadErrorHandlingPolicy()
    }
    private var speechRate: Int = AppConfig.speechRatePlay + 5
    private var downloadTask: Coroutine<*>? = null
    private var playIndexJob: Job? = null
    private var downloadErrorNo: Int = 0
    private var playErrorNo = 0
    private val downloadTaskActiveLock = Mutex()

    override fun onCreate() {
        super.onCreate()
        exoPlayer.addListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        downloadTask?.cancel()
        exoPlayer.release()
        cache.release()
        Coroutine.async {
            removeCacheFile()
        }
    }

    override fun play() {
        pageChanged = false
        exoPlayer.stop()
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.readAloud()
        } else {
            super.play()
            if (AppConfig.streamReadAloudAudio) {
                downloadAndPlayAudiosStream()
            } else {
                downloadAndPlayAudios()
            }
        }
    }

    override fun playStop() {
        exoPlayer.stop()
        playIndexJob?.cancel()
    }

    private fun updateNextPos() {
        // 段切换先清旧高亮：新段落开始前不残留上一段的「已读」底色（随后 upPlayPos 会重发新区间）
        ReadAloudHighlight.clear()
        readAloudNumber += contentList[nowSpeak].length + 1 - paragraphStartPos
        paragraphStartPos = 0
        if (nowSpeak < contentList.lastIndex) {
            nowSpeak++
        } else {
            nextChapter()
        }
    }

    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()
                val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
                contentList.forEachIndexed { index, content ->
                    ensureActive()
                    if (index < nowSpeak) return@forEachIndexed
                    var text = content
                    if (paragraphStartPos > 0 && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
                    val fileName = md5SpeakFileName(text)
                    val speakText = text.replace(AppPattern.notReadAloudRegex, "")
                    if (speakText.isEmpty()) {
                        AppLog.put("阅读段落内容为空，使用无声音频代替。\n朗读文本：$text")
                        createSilentSound(fileName)
                    } else if (!hasSpeakFile(fileName)) {
                        runCatching {
                            val inputStream = getSpeakStream(httpTts, speakText)
                            if (inputStream != null) {
                                createSpeakFile(fileName, inputStream)
                            } else {
                                createSilentSound(fileName)
                            }
                        }.onFailure {
                            when (it) {
                                is CancellationException -> Unit
                                else -> pauseReadAloud()
                            }
                            return@execute
                        }
                    }
                    val file = getSpeakFileAsMd5(fileName)
                    val mediaItem = MediaItem.fromUri(Uri.fromFile(file))
                    launch(Main) {
                        exoPlayer.addMediaItem(mediaItem)
                    }
                }
                preDownloadAudios(httpTts)
            }
        }.onError {
            AppLog.put("朗读下载出错\n${it.localizedMessage}", it, true)
        }
    }

    private suspend fun preDownloadAudios(httpTts: HttpTTS) {
        val textChapter = getPreparedNextTextChapter() ?: return
        val contentList = textChapter.getNeedReadAloud(0, readAloudByPage, 0, 1)
            .splitToSequence("\n")
            .filter { it.isNotEmpty() }
            .take(10)
            .toList()
        contentList.forEach { content ->
            currentCoroutineContext().ensureActive()
            val fileName = md5SpeakFileName(content, textChapter)
            val speakText = content.replace(AppPattern.notReadAloudRegex, "")
            if (speakText.isEmpty()) {
                createSilentSound(fileName)
            } else if (!hasSpeakFile(fileName)) {
                runCatching {
                    val inputStream = getSpeakStream(httpTts, speakText)
                    if (inputStream != null) {
                        createSpeakFile(fileName, inputStream)
                    } else {
                        createSilentSound(fileName)
                    }
                }
            }
        }
    }

    private fun downloadAndPlayAudiosStream() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()
                val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
                val downloaderChannel = Channel<Downloader>()
                launch {
                    for (downloader in downloaderChannel) {
                        downloader.download(null)
                    }
                }
                contentList.forEachIndexed { index, content ->
                    ensureActive()
                    if (index < nowSpeak) return@forEachIndexed
                    var text = content
                    if (paragraphStartPos > 0 && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
                    val speakText = text.replace(AppPattern.notReadAloudRegex, "")
                    if (speakText.isEmpty()) {
                        AppLog.put("阅读段落内容为空，使用无声音频代替。\n朗读文本：$speakText")
                    }
                    val fileName = md5SpeakFileName(text)
                    val dataSourceFactory = createDataSourceFactory(httpTts, speakText)
                    val downloader = createDownloader(dataSourceFactory, fileName)
                    downloaderChannel.send(downloader)
                    val mediaSource = createMediaSource(dataSourceFactory, fileName)
                    launch(Main) {
                        exoPlayer.addMediaSource(mediaSource)
                    }
                }
                preDownloadAudiosStream(httpTts, downloaderChannel)
            }
        }.onError {
            AppLog.put("朗读下载出错\n${it.localizedMessage}", it, true)
        }
    }

    private suspend fun preDownloadAudiosStream(
        httpTts: HttpTTS,
        downloaderChannel: Channel<Downloader>
    ) {
        val textChapter = getPreparedNextTextChapter() ?: return
        val contentList = textChapter.getNeedReadAloud(0, readAloudByPage, 0, 1)
            .splitToSequence("\n")
            .filter { it.isNotEmpty() }
            .take(10)
            .toList()
        contentList.forEach { content ->
            currentCoroutineContext().ensureActive()
            val fileName = md5SpeakFileName(content, textChapter)
            val speakText = content.replace(AppPattern.notReadAloudRegex, "")
            val dataSourceFactory = createDataSourceFactory(httpTts, speakText)
            val downloader = createDownloader(dataSourceFactory, fileName)
            downloaderChannel.send(downloader)
        }
    }

    private fun createDataSourceFactory(
        httpTts: HttpTTS,
        speakText: String
    ): CacheDataSource.Factory {
        val upstreamFactory = DataSource.Factory {
            InputStreamDataSource {
                if (speakText.isEmpty()) {
                    null
                } else {
                    kotlin.runCatching {
                        runBlocking(lifecycleScope.coroutineContext[Job]!!) {
                            getSpeakStream(httpTts, speakText)
                        }
                    }.onFailure {
                        when (it) {
                            is InterruptedException,
                            is CancellationException -> Unit

                            else -> pauseReadAloud()
                        }
                    }.getOrThrow()
                } ?: resources.openRawResource(R.raw.silent_sound)
            }
        }
        val factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheDataSinkFactory)
        return factory
    }

    private fun createDownloader(factory: CacheDataSource.Factory, fileName: String): Downloader {
        val uri = fileName.toUri()
        val request = DownloadRequest.Builder(fileName, uri).build()
        return DefaultDownloaderFactory(factory, okHttpClient.dispatcher.executorService)
            .createDownloader(request)
    }

    private fun createMediaSource(factory: DataSource.Factory, fileName: String): MediaSource {
        return DefaultMediaSourceFactory(this)
            .setDataSourceFactory(factory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            .createMediaSource(MediaItem.fromUri(fileName))
    }

    private suspend fun getSpeakStream(
        httpTts: HttpTTS,
        speakText: String
    ): InputStream? {
        while (true) {
            try {
                val analyzeUrl = AnalyzeUrl(
                    httpTts.url,
                    speakText = speakText,
                    speakSpeed = speechRate,
                    source = httpTts,
                    readTimeout = 300 * 1000L,
                    coroutineContext = currentCoroutineContext()
                )
                val checkJs = httpTts.loginCheckJs
                val response = kotlin.runCatching {
                    analyzeUrl.getResponseAwait().let {
                        currentCoroutineContext().ensureActive()
                        if (!checkJs.isNullOrBlank()) {
                            analyzeUrl.evalJS(checkJs, it) as Response
                        } else {
                            it
                        }
                    }
                }.getOrElse { throwable ->
                    currentCoroutineContext().ensureActive()
                    if (!checkJs.isNullOrBlank()) {
                        val errResponse = analyzeUrl.getErrResponse(throwable)
                        try {
                            (analyzeUrl.evalJS(checkJs, errResponse) as Response).also {
                                if (it.code == 500) {
                                    throw throwable
                                }
                            }
                        } catch (_: Throwable) {
                            throw throwable
                        }
                    } else {
                        throw throwable
                    }
                }
                val responseContentType = response.headers["Content-Type"]?.substringBefore(";")
                val ct = httpTts.contentType
                val audioPath = httpTts.audioJsonPath
                if (responseContentType == "application/json" ||
                    responseContentType?.startsWith("text/") == true
                ) {
                    // 豆包/MiniMax/MiMo/讯飞这类服务商把音频放在 JSON 字段里（base64 或 hex），
                    // 配了 audioJsonPath 就按路径取出并解码；没配说明用户没声明，只能按原来的报错处理
                    if (audioPath.isNullOrBlank()) {
                        throw NoStackTraceException(ttsBodyForError(response.body.string()))
                    }
                    val audioBytes = parseAudioFromJson(
                        json = response.body.string(),
                        path = audioPath,
                        decode = httpTts.audioDecode
                    )
                    currentCoroutineContext().ensureActive()
                    downloadErrorNo = 0
                    return ByteArrayInputStream(audioBytes)
                }
                if (!audioPath.isNullOrBlank()) {
                    // 有的服务商把 JSON 挂在 application/octet-stream（或干脆不写 Content-Type）下，
                    // 只看开头一小段判断是不是 JSON，避免把整段 mp3 读进内存
                    val stream = sniffJsonAudio(response.body.byteStream(), audioPath, httpTts.audioDecode)
                    currentCoroutineContext().ensureActive()
                    downloadErrorNo = 0
                    return stream
                }
                if (responseContentType != null && ct?.isNotBlank() == true) {
                    if (!responseContentType.matches(ct.toRegex())) {
                        throw NoStackTraceException(
                            "TTS服务器返回错误：" + response.body.string()
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                response.body.byteStream().let { stream ->
                    downloadErrorNo = 0
                    return stream
                }
            } catch (e: Exception) {
                when (e) {
                    is CancellationException -> throw e
                    is ScriptException, is WrappedException -> {
                        AppLog.put("js错误\n${e.localizedMessage}", e, true)
                        e.printOnDebug()
                        throw e
                    }

                    is SocketTimeoutException, is ConnectException -> {
                        downloadErrorNo++
                        if (downloadErrorNo > 5) {
                            val msg = "tts超时或连接错误超过5次\n${e.localizedMessage}"
                            AppLog.put(msg, e, true)
                            throw e
                        }
                    }

                    else -> {
                        downloadErrorNo++
                        val msg = "tts下载错误\n${e.localizedMessage}"
                        AppLog.put(msg, e)
                        e.printOnDebug()
                        if (downloadErrorNo > 5) {
                            val msg1 = "TTS服务器连续5次错误，已暂停阅读。"
                            AppLog.put(msg1, e, true)
                            throw e
                        } else {
                            AppLog.put("TTS下载音频出错，使用无声音频代替。\n朗读文本：$speakText")
                            break
                        }
                    }
                }
            }
        }
        return null
    }

    private fun md5SpeakFileName(content: String, textChapter: TextChapter? = this.textChapter): String {
        return MD5Utils.md5Encode16(textChapter?.title ?: "") + "_" +
                MD5Utils.md5Encode16("${ReadAloud.httpTTS?.url}-|-$speechRate-|-$content")
    }

    private fun createSilentSound(fileName: String) {
        val file = createSpeakFile(fileName)
        file.writeBytes(resources.openRawResource(R.raw.silent_sound).readBytes())
    }

    private fun hasSpeakFile(name: String): Boolean {
        return FileUtils.exist("${ttsFolderPath}$name.mp3")
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath}$name.mp3")
    }

    private fun createSpeakFile(name: String): File {
        return FileUtils.createFileIfNotExist("${ttsFolderPath}$name.mp3")
    }

    private fun createSpeakFile(name: String, inputStream: InputStream) {
        FileUtils.createFileIfNotExist("${ttsFolderPath}$name.mp3").outputStream().use { out ->
            inputStream.use {
                it.copyTo(out)
            }
        }
    }

    /**
     * 移除缓存文件
     */
    private fun removeCacheFile() {
        val titleMd5 = MD5Utils.md5Encode16(textChapter?.title ?: "")
        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach {
            val isSilentSound = it.length() == 2160L
            if ((!it.name.startsWith(titleMd5)
                        && System.currentTimeMillis() - it.lastModified() > 600000)
                || isSilentSound
            ) {
                FileUtils.delete(it.absolutePath)
            }
        }
    }


    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            playIndexJob?.cancel()
            exoPlayer.pause()
        }
    }

    override fun resumeReadAloud() {
        super.resumeReadAloud()
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else {
                exoPlayer.play()
                upPlayPos()
            }
        }
    }

    /**
     * 跟随真实播放位置刷新朗读进度与逐字高亮（T11）。
     *
     * 旧实现用 `duration / 段长` 估出「每字延时」，再在协程里逐字 `delay` 开环推进：
     * 缓冲、变速、音频里的实际停顿都会让它和播放位置脱节，而且每个字都要算一次进度。
     * 现在改为每 [CHAR_HIGHLIGHT_REFRESH_MS] 读一次 ExoPlayer 的 `currentPosition`，
     * 用 [TtsCharProgress] 反算段内字符偏移：
     *
     * - 刷新按 ≤200ms 节流，不会每帧发事件；
     * - 位置回退（重播同一段）时按当前 position 重算，高亮跟着回退，不残留之前的尾端；
     * - `duration <= 0`（流式拿不到总时长）、段文本为空时**不进入逐字模式**，
     *   继续用 [BaseReadAloudService.publishReadAloudHighlight] 的段级高亮。
     */
    private fun upPlayPos() {
        playIndexJob?.cancel()
        val textChapter = textChapter ?: return
        playIndexJob = lifecycleScope.launch {
            upTtsProgress(readAloudNumber + 1)
            while (isActive) {
                delay(CHAR_HIGHLIGHT_REFRESH_MS)
                if (pause) continue
                val duration = exoPlayer.duration
                if (duration <= 0) continue
                val paragraph = contentList.getOrNull(nowSpeak) ?: continue
                val speakOffset = paragraphStartPos.coerceIn(0, paragraph.length)
                // 音频是按「段内起点之后的文本」合成的，进度要按同一份文本折算才对得上
                val speakText = paragraph.substring(speakOffset)
                if (speakText.isEmpty()) continue
                val charOffset = TtsCharProgress.offsetFor(
                    exoPlayer.currentPosition,
                    duration,
                    speakText,
                )
                val progress = readAloudNumber + charOffset
                // 翻页跟随保持旧口径：只有越过下一页起点时才推进 pageIndex
                if (pageIndex + 1 < textChapter.pageSize
                    && progress > textChapter.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    ReadBook.moveToNextPage()
                    upTtsProgress(progress)
                }
                // 先收窄成「段首..当前字」，再发高亮事件；顺序不能反，
                // 否则段级区间会把字级区间盖回去
                publishReadAloudCharHighlight(charOffset)
                postEvent(EventBus.TTS_HIGHLIGHT, progress)
            }
        }
    }

    /**
     * 更新朗读速度
     */
    override fun upSpeechRate(reset: Boolean) {
        downloadTask?.cancel()
        exoPlayer.stop()
        speechRate = AppConfig.speechRatePlay + 5
        if (AppConfig.streamReadAloudAudio) {
            downloadAndPlayAudiosStream()
        } else {
            downloadAndPlayAudios()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        when (playbackState) {
            Player.STATE_IDLE -> {
                // 空闲
            }

            Player.STATE_BUFFERING -> {
                // 缓冲中
            }

            Player.STATE_READY -> {
                // 准备好
                if (pause) return
                exoPlayer.play()
                upPlayPos()
            }

            Player.STATE_ENDED -> {
                // 结束
                playErrorNo = 0
                updateNextPos()
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> {
                if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
            }

            else -> {}
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
        }
        updateNextPos()
        upPlayPos()
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        AppLog.put("朗读错误\n${contentList[nowSpeak]}", error)
        deleteCurrentSpeakFile()
        playErrorNo++
        if (playErrorNo >= 5) {
            toastOnUi("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})")
            AppLog.put("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})", error)
            pauseReadAloud()
        } else {
            if (exoPlayer.hasNextMediaItem()) {
                exoPlayer.seekToNextMediaItem()
                exoPlayer.prepare()
            } else {
                exoPlayer.clearMediaItems()
                updateNextPos()
            }
        }
    }

    private fun deleteCurrentSpeakFile() {
        if (AppConfig.streamReadAloudAudio) {
            return
        }
        val mediaItem = exoPlayer.currentMediaItem ?: return
        val filePath = mediaItem.localConfiguration!!.uri.path!!
        File(filePath).delete()
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<HttpReadAloudService>(actionStr)
    }

    class CustomLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(0) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            return C.TIME_UNSET
        }
    }

}

private const val TTS_ERROR_BODY_MAX_LENGTH = 200

/** 逐字高亮刷新间隔（毫秒）：≤200ms 节流，既不每帧刷新，也不至于肉眼可见地落后 */
private const val CHAR_HIGHLIGHT_REFRESH_MS = 150L

/** 判断"响应开头像不像 JSON"时最多读多少字节：够跳过 BOM 与空白，又不会把音频读进内存 */
private const val JSON_PEEK_LENGTH = 64

/**
 * 服务商返回的原文可能很长（整段 JSON 含 base64 音频），报错时只截取片段，
 * 既能让用户在日志里自查原因，又不至于把日志和异常信息撑爆。
 */
internal fun ttsBodyForError(body: String, maxLength: Int = TTS_ERROR_BODY_MAX_LENGTH): String {
    val singleLine = body.replace(Regex("\\s+"), " ").trim()
    return if (singleLine.length <= maxLength) singleLine else singleLine.take(maxLength) + "…"
}

/**
 * 从 JSON 响应体中按 JSONPath 取出音频字段并解码。
 * 抽成顶层函数便于在 androidTest 里直接验证（不依赖服务与网络）。
 *
 * @param path 音频字段的 JSONPath，如 `$.data`、`$.choices[0].message.audio.data`
 * @param decode 音频字段的编码，none|base64|hex，null 视为 none
 * @throws NoStackTraceException 响应不是合法 JSON、路径取不到值、解码失败或解码结果为空
 */
internal fun parseAudioFromJson(json: String, path: String, decode: String?): ByteArray {
    val document = try {
        jsonPath.parse(json)
    } catch (_: Exception) {
        throw NoStackTraceException("TTS 返回的不是合法 JSON\n服务商返回：${ttsBodyForError(json)}")
    }
    val audioText = try {
        document.read(path, String::class.java)
    } catch (_: Exception) {
        null
    }
    if (audioText.isNullOrBlank()) {
        throw NoStackTraceException(
            "JSON 里没取到音频字段（audioJsonPath=$path）\n服务商返回：${ttsBodyForError(json)}"
        )
    }
    val audioBytes = decodeAudioText(audioText, decode)
    if (audioBytes.isEmpty()) {
        throw NoStackTraceException("音频字段解码后为空（audioJsonPath=$path，audioDecode=$decode）")
    }
    return audioBytes
}

/**
 * 按 audioDecode 把音频字段解码成字节；none 时原样按文本转字节。
 */
internal fun decodeAudioText(text: String, decode: String?): ByteArray {
    val value = text.trim()
    return when (val mode = decode?.trim()?.lowercase()) {
        null, "", "none" -> value.toByteArray()

        "base64" -> decodeBase64(value)

        "hex" -> hexToBytes(value)

        else -> throw NoStackTraceException("audioDecode 只支持 none/base64/hex，当前值：$mode")
    }
}

/**
 * base64 解码：先按标准变体解，失败再按 URL-safe 变体解（少数服务商用 `-`/`_` 代替 `+`/`/`）。
 * 两种都失败才抛错——不能静默返回空字节，否则用户只会得到一段坏音频。
 */
internal fun decodeBase64(text: String): ByteArray {
    try {
        return Base64.decode(text, Base64.DEFAULT)
    } catch (_: IllegalArgumentException) {
        // 不是标准变体，落到下面的 URL-safe 再试一次
    }
    return try {
        Base64.decode(text, Base64.URL_SAFE)
    } catch (e: IllegalArgumentException) {
        throw NoStackTraceException("base64 音频解码失败：${e.message}")
    }
}

/**
 * 响应 Content-Type 不是 JSON、但 body 开头像 JSON 对象时（常见于 `application/octet-stream`），
 * 按 audioJsonPath 解出音频并返回；开头不像 JSON 则把已读到的头部拼回流首，原样返回。
 *
 * 只读前缀判断，不会把整段音频读进内存。
 */
internal fun sniffJsonAudio(stream: InputStream, path: String, decode: String?): InputStream {
    val prefix = ByteArray(JSON_PEEK_LENGTH)
    val length = stream.readAtMost(prefix)
    if (!looksLikeJsonObject(prefix, length)) {
        return SequenceInputStream(ByteArrayInputStream(prefix, 0, length), stream)
    }
    // JSON 体一般不大（音频以 base64/hex 文本形式在内），拼完整再一次性解码，避免多字节字符被截断
    val json = (prefix.copyOf(length) + stream.readBytes()).toString(Charsets.UTF_8)
    return ByteArrayInputStream(parseAudioFromJson(json, path, decode))
}

/**
 * 跳过 UTF-8 BOM 与空白后，判断首个有效字节是否为 `{`。
 * 允许长度不足的前缀（响应体比前缀短时）。
 */
internal fun looksLikeJsonObject(prefix: ByteArray, length: Int = prefix.size): Boolean {
    val limit = length.coerceIn(0, prefix.size)
    var start = 0
    if (limit >= 3 &&
        prefix[0] == 0xEF.toByte() && prefix[1] == 0xBB.toByte() && prefix[2] == 0xBF.toByte()
    ) {
        start = 3
    }
    for (i in start until limit) {
        val byte = prefix[i]
        if (byte == ' '.code.toByte() || byte == '\n'.code.toByte() ||
            byte == '\r'.code.toByte() || byte == '\t'.code.toByte()
        ) {
            continue
        }
        return byte == '{'.code.toByte()
    }
    return false
}

/** 尽量读满 buffer，读不满说明流已结束；返回实际读到的字节数 */
private fun InputStream.readAtMost(buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read <= 0) break
        total += read
    }
    return total
}

/**
 * hex 字符串转字节，跳过空白（部分服务商会按行折行返回）。
 */
private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.filterNot { it.isWhitespace() }
    if (clean.length % 2 != 0) {
        throw NoStackTraceException("hex 音频长度为奇数（${clean.length}），无法解码")
    }
    val result = ByteArray(clean.length / 2)
    for (i in result.indices) {
        val high = Character.digit(clean[i * 2], 16)
        val low = Character.digit(clean[i * 2 + 1], 16)
        if (high < 0 || low < 0) {
            throw NoStackTraceException("hex 音频含非 0-9a-f 字符：${ttsBodyForError(clean)}")
        }
        result[i] = ((high shl 4) or low).toByte()
    }
    return result
}
