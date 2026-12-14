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
import io.legado.app.model.tts.TtsAudioPrefetch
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import org.htmlunit.corejs.javascript.WrappedException
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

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
    private var playErrorNo = 0
    private val downloadTaskActiveLock = Mutex()

    /**
     * 顺序下载器的连续错误计数。
     *
     * 预取用的是另一份（[prefetchErrorCounter]）：预取是「提前优化」，它撞上超时风暴
     * 不该把正片的错误预算提前用光——否则一次预取失败会让下一次正常报错就触发「连续5次错误，暂停朗读」。
     */
    private val speakErrorCounter = SpeakErrorCounter()
    private val prefetchErrorCounter = SpeakErrorCounter()

    /** 80% 预取下一段音频的触发判定（T12 边下边播） */
    private val audioPrefetch = TtsAudioPrefetch()
    private var prefetchJob: Coroutine<*>? = null

    /**
     * 正在请求中的段：`fileName` → 完成信号。
     *
     * 顺序下载器与 80% 预取是两条独立协程，同一段可能被同时盯上；
     * 谁先占住这一格谁发请求，另一条等信号而不是再发一遍——
     * 对按次计费的服务商，重复请求就是重复扣费。
     */
    private val inFlightSegments = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** 无声音频占位的写盘串行化：两条路径同时判到「文本为空」时不能同写一个 tmp */
    private val silentSoundLock = Mutex()

    override fun onCreate() {
        super.onCreate()
        exoPlayer.addListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        downloadTask?.cancel()
        prefetchJob?.cancel()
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
        prefetchJob?.cancel()
        audioPrefetch.reset()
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
        prefetchJob?.cancel()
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
                    val loadError = loadSegment(httpTts, fileName, text)
                    if (loadError != null) {
                        AppLog.put("朗读音频加载失败，暂停朗读\n${loadError.localizedMessage}", loadError)
                        pauseReadAloud()
                        return@execute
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
            // 下一章属于「预读」，失败不影响当前章播放（正文加载时还会再走一遍）
            runCatching {
                ensureSpeakFile(httpTts, fileName, content)
            }
        }
    }

    /**
     * 确保某段文本的音频已落盘（T12 抽出的公共入口）。
     *
     * 网络请求不持任何锁：顺序下载器与 80% 预取是两条独立协程，各自合成不同的段才能真正并行。
     * 同一段用 [inFlightSegments] 去重：先占位的那条发请求，后到的那条等结果，
     * 既不会重复扣费，也不会出现「没写文件却算成功」把播放器指向空文件。
     *
     * 已在缓存里、或文本过滤后为空（用无声音频占位）都直接返回。
     *
     * @param counter 连续错误计数（顺序下载与预取各传各的）
     * @throws Exception 合成或写盘失败时原样抛出：顺序下载据此暂停朗读，预取据此标记失败
     *                   并回退到顺序加载
     */
    private suspend fun ensureSpeakFile(
        httpTts: HttpTTS,
        fileName: String,
        text: String,
        counter: SpeakErrorCounter = speakErrorCounter,
    ) {
        if (hasSpeakFile(fileName)) return
        val speakText = text.replace(AppPattern.notReadAloudRegex, "")
        if (speakText.isEmpty()) {
            AppLog.put("阅读段落内容为空，使用无声音频代替。\n朗读文本：${text.take(30)}")
            silentSoundLock.withLock {
                if (!hasSpeakFile(fileName)) createSilentSound(fileName)
            }
            return
        }
        // 等过别人一次还是没落盘，就自己再试一轮；两轮都不成说明真失败了
        var waitedForOther = false
        while (true) {
            val mine = CompletableDeferred<Boolean>()
            val other = inFlightSegments.putIfAbsent(fileName, mine)
            if (other != null) {
                // 另一条路径正在请求同一段：等它的结果，不重复请求
                other.await()
                if (hasSpeakFile(fileName)) return
                if (waitedForOther) {
                    throw NoStackTraceException("朗读音频合成失败，另一条请求也没能落盘")
                }
                waitedForOther = true
                continue
            }
            try {
                // 抢到占位后再查一次：上一轮可能刚好在「入口查缓存」和「占位」之间写完
                if (hasSpeakFile(fileName)) return
                val inputStream = getSpeakStream(httpTts, speakText, counter)
                if (inputStream != null) {
                    writeSpeakFile(fileName, inputStream)
                } else {
                    createSilentSound(fileName)
                }
                return
            } finally {
                // 成功、失败、被取消都要放掉这一格，并叫醒等待者；
                // 这里的 IO 用 runCatching 兜住——叫不醒等待者就等于把另一条协程挂死
                inFlightSegments.remove(fileName, mine)
                mine.complete(runCatching { hasSpeakFile(fileName) }.getOrDefault(false))
            }
        }
    }

    /**
     * 顺序下载器按段加载音频，单次请求封顶 [SEGMENT_LOAD_TIMEOUT_MS]。
     *
     * 服务商的连接会「假死」：TCP 没断、数据不来，`AnalyzeUrl` 那边是 300s 读超时，
     * 意味着播放器要干等五分钟。这里把单段「等响应」封顶（拿到响应头之后的阻塞读盘打断不了），
     * 超时就换一条新连接重试；
     * 重试前 [ensureSpeakFile] 会先查缓存——80% 预取可能已经用另一条连接把这一段写好了，
     * 那样第二次进来就直接命中，不再请求。
     *
     * @return 失败原因；null 表示这一段已经就绪
     */
    private suspend fun loadSegment(
        httpTts: HttpTTS,
        fileName: String,
        text: String
    ): Throwable? {
        var attempt = 0
        while (true) {
            attempt++
            try {
                val done = withTimeoutOrNull(SEGMENT_LOAD_TIMEOUT_MS) {
                    ensureSpeakFile(httpTts, fileName, text)
                    true
                }
                if (done == true) return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return e
            }
            if (attempt >= SEGMENT_LOAD_MAX_ATTEMPTS) {
                return NoStackTraceException(
                    "朗读音频 ${SEGMENT_LOAD_TIMEOUT_MS / 1000} 秒未返回，已重试 ${attempt - 1} 次"
                )
            }
            AppLog.put(
                "朗读音频 ${SEGMENT_LOAD_TIMEOUT_MS / 1000} 秒未返回，换新连接重试（第 $attempt 次）"
            )
        }
    }

    /**
     * 当前段播到八成时，提前为下一段请求一次音频（T12 边下边播）。
     *
     * 注意分工：顺序下载器一旦跑在播放前面就没活可干，所以这里主要覆盖两种情况——
     * 下载器落后还没轮到下一段；或者它的请求已经假死，[loadSegment] 超时重试时正好命中这里
     * 用另一条连接写好的文件。下载器同时在合成下一段也不会重复扣费：
     * 两条路径在 [ensureSpeakFile] 里靠 [inFlightSegments] 串行成一次请求。
     *
     * - 只对「落盘播放」模式生效：流式模式本身就是按播放顺序边下边播，再预取是重复请求；
     * - 预取失败只记日志并标记该段，不打断朗读——顺序下载器随后仍会加载它（回退顺序加载）；
     * - 触发判定与去重都交给 [TtsAudioPrefetch]，本方法只负责发请求。
     */
    private fun maybePrefetchNextAudio() {
        if (AppConfig.streamReadAloudAudio) return
        if (contentList.isEmpty()) return
        val lastIndex = contentList.lastIndex
        if (!audioPrefetch.shouldPrefetch(
                nowSpeak,
                exoPlayer.currentPosition,
                exoPlayer.duration,
                lastIndex
            )
        ) {
            return
        }
        val targetIndex = nowSpeak + 1
        val httpTts = ReadAloud.httpTTS ?: return
        val text = contentList[targetIndex]
        val fileName = md5SpeakFileName(text)
        // 到这一步才消费「本段已预取」的标记：前面的提前返回都不该锁死这一段
        audioPrefetch.markTriggered(nowSpeak)
        prefetchJob?.cancel()
        prefetchJob = execute {
            runCatching {
                // 预取是提前优化，不等满 300s 的读超时：拿不到就让顺序下载按原路走
                withTimeout(PREFETCH_TIMEOUT_MS) {
                    ensureSpeakFile(
                        httpTts,
                        fileName,
                        text,
                        counter = prefetchErrorCounter
                    )
                }
            }.onFailure { throwable ->
                if (throwable is TimeoutCancellationException) {
                    if (isActive) {
                        AppLog.put("朗读预取超过 ${PREFETCH_TIMEOUT_MS / 1000}s 没返回，改由顺序下载补上")
                    }
                    return@onFailure
                }
                if (throwable is CancellationException) return@onFailure
                // 已被新一轮朗读取消的预取不写回状态，避免把新章同下标误标成失败
                if (!isActive) return@onFailure
                audioPrefetch.markFailed(targetIndex)
                AppLog.put("朗读预取失败，改由顺序下载补上\n${throwable.localizedMessage}")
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
                            getSpeakStream(httpTts, speakText, speakErrorCounter)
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

    /**
     * 请求一段文本对应的音频流。
     *
     * @param counter 连续错误计数。顺序下载与 80% 预取各传各的计数器，互不消耗对方的错误预算
     * @return 音频流；服务商不返回音频且未到失败上限时返回 null（调用方用无声音频占位）
     */
    private suspend fun getSpeakStream(
        httpTts: HttpTTS,
        speakText: String,
        counter: SpeakErrorCounter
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
                    counter.value = 0
                    return ByteArrayInputStream(audioBytes)
                }
                if (!audioPath.isNullOrBlank()) {
                    // 有的服务商把 JSON 挂在 application/octet-stream（或干脆不写 Content-Type）下，
                    // 只看开头一小段判断是不是 JSON，避免把整段 mp3 读进内存
                    val stream = sniffJsonAudio(response.body.byteStream(), audioPath, httpTts.audioDecode)
                    currentCoroutineContext().ensureActive()
                    counter.value = 0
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
                    counter.value = 0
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
                        counter.value++
                        if (counter.value > 5) {
                            val msg = "tts超时或连接错误超过5次\n${e.localizedMessage}"
                            AppLog.put(msg, e, true)
                            throw e
                        }
                    }

                    else -> {
                        counter.value++
                        val msg = "tts下载错误\n${e.localizedMessage}"
                        AppLog.put(msg, e)
                        e.printOnDebug()
                        if (counter.value > 5) {
                            val msg1 = "TTS服务器连续5次错误，已暂停阅读。"
                            AppLog.put(msg1, e, true)
                            throw e
                        } else {
                            AppLog.put("TTS下载音频出错，使用无声音频代替。\n朗读文本：${speakText.take(30)}")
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
        // 和真音频走同一条写盘路径（tmp + 原子改名），避免半截占位文件被当成已合成
        writeSpeakFile(fileName, resources.openRawResource(R.raw.silent_sound))
    }

    private fun hasSpeakFile(name: String): Boolean {
        val file = File("${ttsFolderPath}$name.mp3")
        // 0 字节是旧版本写盘被打断留下的残渣，不能当成「已合成」，否则永远补不回来
        return file.exists() && file.length() > 0L
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath}$name.mp3")
    }

    /**
     * 把音频流写成段落文件。
     *
     * 先写 `*.tmp` 再改名：请求被取消、断流或写盘出错时只会留下临时文件，不会留下
     * 0 字节/半截的 `*.mp3`。后者会被 [hasSpeakFile] 当成「已就绪」，顺序下载不再补，
     * 播放器直接拿到坏音频——「预取失败回退顺序加载」就变成了假承诺。
     */
    private fun writeSpeakFile(name: String, inputStream: InputStream) {
        val target = File("${ttsFolderPath}$name.mp3")
        val temp = FileUtils.createFileIfNotExist("${ttsFolderPath}$name.mp3.tmp")
        try {
            temp.outputStream().use { out ->
                inputStream.use {
                    it.copyTo(out)
                }
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                throw NoStackTraceException("朗读音频写盘失败：${target.name}")
            }
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
    }

    /**
     * 移除缓存文件
     */
    private fun removeCacheFile() {
        val titleMd5 = MD5Utils.md5Encode16(textChapter?.title ?: "")
        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach {
            val isSilentSound = it.length() == 2160L
            // 上次进程被杀留下的半成品（写盘用 tmp 再改名）没必要留到下次
            val isTempFile = it.name.endsWith(".tmp")
            if (isTempFile
                || isSilentSound
                || (!it.name.startsWith(titleMd5)
                        && System.currentTimeMillis() - it.lastModified() > 600000)
            ) {
                FileUtils.delete(it.absolutePath)
            }
        }
    }


    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            playIndexJob?.cancel()
            // 暂停后不再需要提前合成：既省服务商计费，也避免回来时文件已被删
            prefetchJob?.cancel()
            audioPrefetch.reset()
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
                // 边下边播：播到八成就把下一段的合成请求发出去
                maybePrefetchNextAudio()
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
        prefetchJob?.cancel()
        exoPlayer.stop()
        speechRate = AppConfig.speechRatePlay + 5
        // 变速后音频文件名里的 speed 变了，全部要重新合成
        audioPrefetch.reset()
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

/**
 * TTS 请求的连续错误计数。
 *
 * 单独成类是为了让顺序下载与 80% 预取各用一份：预取撞上超时风暴不应该把正片的错误预算用光。
 */
private class SpeakErrorCounter {
    @Volatile
    var value: Int = 0
}

private const val TTS_ERROR_BODY_MAX_LENGTH = 200

/**
 * 单段音频请求的封顶时间（毫秒）。
 *
 * 取 60s 是折中：慢服务的语音克隆合成 30~50s 是正常的，卡太短会把「能听但慢」打成「暂停朗读」；
 * 而原来 `AnalyzeUrl` 的 300s 读超时意味着一条假死连接能让播放器干等五分钟。
 */
private const val SEGMENT_LOAD_TIMEOUT_MS = 60_000L

/** 预取与单段同一量级：给得比单段短就会让慢服务商的预取「必然超时、白花一次请求」 */
private const val PREFETCH_TIMEOUT_MS = SEGMENT_LOAD_TIMEOUT_MS

/** 单段最多试几次：两次封顶后交给上层暂停朗读（预取一次 + 下载两次，单段最多三次请求） */
private const val SEGMENT_LOAD_MAX_ATTEMPTS = 2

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
