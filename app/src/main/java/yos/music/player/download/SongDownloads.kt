package yos.music.player.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.kyant.taglib.AudioPropertiesReadStyle
import com.kyant.taglib.TagLib
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import yos.music.player.data.repositories.KugouQuality
import yos.music.player.data.repositories.KugouRepository

internal object SongDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val active = mutableSetOf<String>() // Main only
    private val slots = Semaphore(2)
    private val client by lazy { OkHttpClient.Builder().readTimeout(35, TimeUnit.SECONDS).build() }
    private class Failure(val reason: String) : Exception()

    fun start(context: Context, request: SongRequest) {
        val app = context.applicationContext
        if (!active.add(request.hash)) return app.notifyDownload("这首歌正在下载")
        app.notifyDownload("开始下载：${request.title}")
        scope.launch {
            try {
                slots.withPermit { withContext(Dispatchers.IO) { download(app, request) } }
                app.notifyDownload("已下载：${request.title}")
            } catch (e: Failure) {
                app.notifyDownload(e.reason)
            } catch (_: SecurityException) {
                app.notifyDownload("没有写入权限，请在数据与储存中重新选择下载位置")
            } catch (e: CancellationException) {
                if (isActive) app.notifyDownload("下载已取消，请重试") else throw e
            } catch (_: Exception) {
                app.notifyDownload("下载失败，请检查网络、可用空间和下载目录")
            } finally {
                active.remove(request.hash)
            }
        }
    }

    private suspend fun download(context: Context, song: SongRequest) {
        val source = KugouRepository.resolvePlayUrl(song.hash, song.tier).getOrElse {
            throw Failure("当前音质的音源不可用")
        }
        if (source.quality != null && KugouQuality.parse(source.quality) != song.tier)
            throw Failure("音源与播放音质不一致，未下载")
        val temp = File.createTempFile("song-", ".part", context.cacheDir)
        try {
            client.newCall(Request.Builder().url(source.url).build()).execute().use { response ->
                val body = response.body ?: throw Failure("未获取到音频")
                if (response.code != 200) throw Failure("音源暂时不可用")
                val size = body.contentLength()
                val copied = temp.outputStream().use { body.byteStream().copyTo(it, 65536) }
                if (copied == 0L || (size >= 0 && copied != size)) throw Failure("音频下载不完整")
            }
            val head = ByteArray(12)
            temp.inputStream().use { java.io.DataInputStream(it).readFully(head) }
            val (ext, mime) = when {
                String(head, 0, 4, Charsets.US_ASCII) == "fLaC" -> "flac" to "audio/flac"
                String(head, 4, 4, Charsets.US_ASCII) == "ftyp" -> "m4a" to "audio/mp4"
                String(head, 0, 3, Charsets.US_ASCII) == "ID3" ||
                    (head[0].toInt() == -1 && head[1].toInt() and 0xe0 == 0xe0) -> "mp3" to "audio/mpeg"
                else -> throw Failure("不支持的音频格式")
            }
            ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
                fun descriptor(): Int {
                    android.system.Os.lseek(fd.fileDescriptor, 0L, android.system.OsConstants.SEEK_SET)
                    return fd.dup().detachFd()
                }
                val audio = TagLib.getAudioProperties(descriptor(), AudioPropertiesReadStyle.Average)
                    ?: throw Failure("无法识别音频")
                if (audio.length <= 0 || audio.length * 1000L + 3000 < song.duration)
                    throw Failure("音源可能是试听片段，未保存")
                if (source.quality == null && KugouQuality.tierFromSpec(audio.bitrate, audio.sampleRate) != song.tier)
                    throw Failure("无法确认当前音质，未保存")
                val tags = TagLib.getMetadata(descriptor(), false)?.propertyMap ?: hashMapOf()
                tags["TITLE"] = arrayOf(song.title)
                song.artist?.let { tags["ARTIST"] = arrayOf(it) }
                song.album?.let { tags["ALBUM"] = arrayOf(it) }
                if (song.lyrics.isNotBlank()) tags["LYRICS"] = arrayOf(song.lyrics)
                if (!TagLib.savePropertyMap(descriptor(), tags)) throw Failure("写入歌曲标签失败")
            }
            val base = listOfNotNull(song.artist?.takeIf { it.isNotBlank() }, song.title)
                .joinToString(" - ").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
                .take(72).trim(' ', '.').ifBlank { "Sonify" }
            publish(context, temp, base, ext, mime, song.tree)
        } finally {
            temp.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun publish(context: Context, temp: File, base: String, ext: String, mime: String, tree: String?) {
        val resolver = context.contentResolver
        val name = "$base.$ext"
        val created: Uri? = if (tree != null) {
            val root = Uri.parse(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(root, DocumentsContract.getTreeDocumentId(root))
            DocumentsContract.createDocument(resolver, parent, mime, name)
        } else if (Build.VERSION.SDK_INT >= 29) {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/Sonify/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Sonify")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
            var target = File(dir, name)
            var i = 1
            while (!target.createNewFile()) target = File(dir, "$base (${i++}).$ext")
            try {
                target.outputStream().use { output -> temp.inputStream().use { it.copyTo(output) } }
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime), null)
            return
        }
        val uri = created ?: throw Failure("无法创建文件，请重新选择下载目录")
        try {
            val stream = resolver.openOutputStream(uri, "w") ?: throw IOException()
            stream.use { output -> temp.inputStream().use { it.copyTo(output) } }
            if (tree == null && Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (resolver.update(uri, done, null, null) != 1) throw IOException()
            }
        } catch (e: Exception) {
            runCatching {
                if (tree != null) DocumentsContract.deleteDocument(resolver, uri)
                else resolver.delete(uri, null, null)
            }
            throw e
        }
    }
}
