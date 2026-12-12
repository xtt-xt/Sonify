package yos.music.player.download

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import yos.music.player.code.qualityLabelResOf
import yos.music.player.code.utils.lrc.resolveSyncedLyrics
import yos.music.player.data.libraries.YosMediaItem
import yos.music.player.data.objects.MediaViewModelObject
import yos.music.player.data.repositories.KugouRepository
import yos.music.player.ui.pages.settings.*
import yos.music.player.ui.widgets.basic.RoundColumn
import yos.music.player.ui.widgets.basic.SonifyDialog
import yos.music.player.ui.widgets.basic.kugouHash
import yos.music.player.ui.widgets.lyricshare.shareText
import yos.music.player.ui.widgets.lyricshare.shareTranslation
import java.util.Locale

private val Context.options get() = getSharedPreferences("song_downloads", Context.MODE_PRIVATE)
private fun folderName(tree: String?) = tree?.let { DocumentsContract.getTreeDocumentId(Uri.parse(it)) } ?: "Music/Sonify"
internal fun Context.notifyDownload(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

@Composable
internal fun DownloadSettings() {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val prefs = context.options
    var tree by remember { mutableStateOf(prefs.getString("tree", null)) }
    var translate by remember { mutableStateOf(prefs.getBoolean("translate", true)) }
    val flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    fun changeTree(next: String?) {
        val old = tree
        if (old == next) return
        prefs.edit().putString("tree", next).apply()
        tree = next
        if (old != null) runCatching { resolver.releasePersistableUriPermission(Uri.parse(old), flags) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) try {
            resolver.takePersistableUriPermission(uri, flags)
            changeTree(uri.toString())
        } catch (_: SecurityException) {
            context.notifyDownload("无法保留写入权限，请选择其他文件夹")
        }
    }
    ListHeader("歌曲下载")
    RoundColumn {
        LabelItem(title = "下载位置", desc = folderName(tree), onClick = { picker.launch(tree?.let(Uri::parse)) })
        if (tree != null) {
            Divider()
            LabelItem(title = "恢复默认目录", desc = "Music/Sonify", onClick = { changeTree(null) })
        }
        Divider()
        SwitchItem(title = "内嵌歌词翻译", desc = "始终嵌入已加载的原文，开启后同时写入可用译文", onClick = {
            translate = !translate
            prefs.edit().putBoolean("translate", translate).apply()
        }, checkedLambda = { translate })
    }
    GroupSpacer()
}

internal data class SongRequest(val hash: String, val title: String, val artist: String?, val album: String?,
    val duration: Long, val tier: String, val tree: String?, val lyrics: String, val bilingual: Boolean)

private fun snapshot(context: Context, song: YosMediaItem): SongRequest? {
    val hash = song.kugouHash() ?: return null
    val tier = KugouRepository.actualQualityOf(hash) ?: return null
    val translate = context.options.getBoolean("translate", true)
    val vm = MediaViewModelObject
    var bilingual = false
    val lyrics = buildString {
        if (vm.lyricMediaId.value != song.mediaId) return@buildString
        val synced = resolveSyncedLyrics(vm.lrcEntries.value, vm.otherSideForLines, vm.syncedLyrics.value, showPhonetic = true)
        for (line in synced.lines) {
            val text = line.shareText().trim()
            if (text.isEmpty()) continue
            val ms = line.start.coerceAtLeast(0)
            val stamp = String.format(Locale.ROOT, "[%02d:%02d.%02d]", ms / 60000, ms / 1000 % 60, ms / 10 % 100)
            appendLine(stamp + text)
            val tr = line.shareTranslation()?.trim().orEmpty()
            if (translate && tr.isNotBlank() && tr != text) {
                appendLine(stamp + tr)
                bilingual = true
            }
        }
    }
    return SongRequest(hash, song.title ?: hash, song.artists, song.album, song.duration, tier,
        context.options.getString("tree", null), lyrics, bilingual)
}

@Composable
internal fun rememberSongDownload(): (YosMediaItem) -> Unit {
    val context = LocalContext.current
    var dialog by remember { mutableStateOf<SongRequest?>(null) }
    var awaiting by remember { mutableStateOf<SongRequest?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = awaiting
        awaiting = null
        if (granted && pending != null) SongDownloads.start(context, pending)
        else context.notifyDownload("未能保存，请重试或在数据与储存中选择授权目录")
    }
    dialog?.let { request ->
        val quality = context.getString(qualityLabelResOf(request.tier))
        val words = when {
            request.lyrics.isBlank() -> "暂无歌词，将仅保存音频"
            request.bilingual -> "内嵌原文与译文"
            else -> "仅内嵌原文"
        }
        SonifyDialog(title = "是否下载“${request.title}”？", message = "$quality · $words\n${folderName(request.tree)}",
            dismissOnBackPress = true, onDismissRequest = { dialog = null }, negativeContent = "取消", positiveContent = "下载",
            onPositive = {
                dialog = null
                val write = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                if (request.tree == null && Build.VERSION.SDK_INT < 29 &&
                    context.checkSelfPermission(write) != PackageManager.PERMISSION_GRANTED) {
                    awaiting = request
                    permission.launch(write)
                } else SongDownloads.start(context, request)
            })
    }
    return { song ->
        dialog = snapshot(context, song)
        if (dialog == null) context.notifyDownload("当前播放音质还未确定，请稍后重试")
    }
}
