package org.fossify.calendar.mo

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fossify.calendar.BuildConfig
import org.fossify.calendar.R
import org.fossify.calendar.activities.SettingsActivity
import org.fossify.calendar.databinding.ActivitySettingsHomeBinding
import java.io.File
import java.io.IOException

internal data class UpdateStatus(
    val info: String = "从GitHub获取更新", val action: String = "下载最新版",
    val apk: File? = null, val prompt: Boolean = false, val error: Boolean = false
)

internal class UpdateModel(app: Application) : AndroidViewModel(app) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val status = MutableStateFlow(UpdateStatus())
    private var running: AppUpdate? = null

    fun startOrCancel() {
        running?.let {
            running = null
            it.cancel()
            status.value = UpdateStatus("已取消下载")
            return
        }
        val task = AppUpdate(getApplication())
        running = task
        scope.launch {
            fun progress(text: String) {
                if (running === task) status.value = UpdateStatus(text, "取消")
            }
            progress("正在检查版本")
            val result = try {
                val file = withContext(Dispatchers.IO) {
                    task.fetch { scope.launch { progress(it) } }
                }
                if (file == null) UpdateStatus("已是最新版本", "再次检查")
                else UpdateStatus("下载完成", "继续安装", apk = file, prompt = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                UpdateStatus("无法从GitHub下载", "重试", error = true)
            } catch (_: Exception) {
                UpdateStatus("更新验证失败，已停止安装", "重试", error = true)
            }
            if (running === task) {
                running = null
                status.value = result
            }
        }
    }

    override fun onCleared() {
        scope.cancel()
        running?.cancel()
        super.onCleared()
    }
}

internal fun SettingsActivity.setupAppUpdate(binding: ActivitySettingsHomeBinding) {
    val model = ViewModelProvider(this)[UpdateModel::class.java]
    val version = "v" + BuildConfig.VERSION_NAME.substringAfterLast("-mo")
    binding.moUpdateVersion.text = "日程日历 $version"

    fun browser() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$RELEASES/latest"))) }
            .onFailure { Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show() }
    }
    fun installer() {
        val file = model.status.value.apk ?: return
        if (!file.isFile) {
            model.status.value = UpdateStatus("安装包已清理，请重新下载")
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { model.status.value = UpdateStatus("无法打开安装界面", "重试", error = true) }
    }
    val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (packageManager.canRequestPackageInstalls()) installer()
        else model.status.value = model.status.value.copy(info = "需允许日程日历安装应用")
    }
    fun requestInstall() {
        if (packageManager.canRequestPackageInstalls()) installer()
        else runCatching {
            permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }.onFailure { installer() }
    }
    binding.moUpdateRow.setOnClickListener {
        val state = model.status.value
        when {
            state.apk != null -> requestInstall()
            state.error -> AlertDialog.Builder(this).setTitle(state.info)
                .setMessage("可以重新尝试，或在GitHub查看最新发布版本。")
                .setPositiveButton("重试") { _, _ -> model.startOrCancel() }
                .setNeutralButton("打开GitHub") { _, _ -> browser() }
                .setNegativeButton("取消", null).show()
            else -> model.startOrCancel()
        }
    }
    fun promptIfReady() {
        val state = model.status.value
        if (state.prompt && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            model.status.value = state.copy(prompt = false)
            requestInstall()
        }
    }
    lifecycle.addObserver(LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) promptIfReady()
    })
    lifecycleScope.launch {
        model.status.collect { state ->
            binding.moUpdateInfo.text = state.info
            binding.moUpdateInfo.setTextColor(getColor(R.color.mo_hint))
            binding.moUpdateAction.text = state.action
            binding.moUpdateAction.setTextColor(getColor(R.color.mo_red))
            promptIfReady()
        }
    }
}
