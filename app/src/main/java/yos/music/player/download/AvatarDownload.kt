package yos.music.player.download

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.*
import yos.music.player.ui.widgets.basic.SonifyDialog
import java.io.File

internal const val AVATAR_TREE = "avatar_tree"
internal val AVATAR_PATH = "${Environment.DIRECTORY_DOWNLOADS}/Sonify"

internal fun avatarGesture(name: String, url: String?, save: (String, String) -> Unit,
                          tap: (() -> Unit)? = null): Modifier {
    if (url.isNullOrBlank()) return Modifier
    val action = { save(name, url) }
    if (tap != null) return Modifier.combinedClickable(
        onClick = tap, onLongClickLabel = "下载歌手头像", onLongClick = action
    )
    return Modifier.semantics {
        onLongClick("下载歌手头像") { action(); true }
    }.pointerInput(name, url) {
        detectTapGestures(onLongPress = { action() })
    }
}

@Composable
internal fun rememberAvatarDownload(): (String, String) -> Unit {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val feedback = rememberDownloadFeedback()
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf<String?>(null) }
    var tree by rememberSaveable { mutableStateOf<String?>(null) }
    var waiting by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val source = url
        url = null
        waiting = false
        if (ok && source != null) saveAvatar(app, name, source, null, feedback)
        else feedback.error("请在数据与储存中选择授权目录")
    }
    val source = url
    if (source != null && !waiting) {
        SonifyDialog(
            title = "是否下载“$name”的头像？",
            negativeContent = "取消", positiveContent = "下载",
            dismissOnBackPress = true, onDismissRequest = { url = null },
            onPositive = {
                val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
                if (tree == null && Build.VERSION.SDK_INT < 29 &&
                    app.checkSelfPermission(write) != PackageManager.PERMISSION_GRANTED) {
                    waiting = true
                    permission.launch(write)
                } else {
                    url = null
                    saveAvatar(app, name, source, tree, feedback)
                }
            }
        )
    }
    return { artist, image ->
        if (url == null) {
            name = artist.trim().ifBlank { "歌手" }
            tree = app.options.getString(AVATAR_TREE, null)
            url = image
        }
    }
}

private fun saveAvatar(app: Context, name: String, url: String, tree: String?, feedback: DownloadFeedback) {
    val label = "$name 的头像"
    feedback.start(label)
    SongDownloads.scope.launch {
        try {
            val saved = withContext(Dispatchers.IO) {
                val jpeg = SongDownloads.artwork(app, Uri.parse(url)) ?: return@withContext false
                val base = name.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
                    .take(60).trim(' ', '.').ifBlank { "歌手" }
                val temp = File.createTempFile("avatar-", ".jpg", app.cacheDir)
                try {
                    temp.writeBytes(jpeg)
                    SongDownloads.publish(app, temp, "$base - 头像", "jpg", "image/jpeg", tree)
                    true
                } finally {
                    temp.delete()
                }
            }
            if (saved) feedback.done(label) else feedback.error("头像加载失败，请稍后重试")
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            feedback.error("请重新选择头像下载位置")
        } catch (_: Exception) {
            feedback.error("请检查下载目录和剩余空间")
        }
    }
}
