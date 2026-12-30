package org.fossify.calendar.mo

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.fossify.calendar.R
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.databinding.MoNavigationBinding
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.config
import org.fossify.calendar.extensions.refreshCalDAVCalendars
import org.fossify.calendar.extensions.updateWidgets

/** The toolbar and pull-to-refresh share the same tap, progress and completion state. */
internal class SyncButton(
    private val activity: MainActivity,
    private val views: MoNavigationBinding,
    private val refreshed: () -> Unit
) {
    private val ctx = activity.applicationContext
    private var busy = false
    private var reset: Job? = null
    private val spinner = ObjectAnimator.ofFloat(views.syncAll, View.ROTATION, 0f, 360f).apply {
        duration = 900
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
    }

    init {
        views.syncAll.tooltipText = views.syncAll.contentDescription
        views.syncAll.setOnClickListener { start() }
    }

    private fun show(label: String = "同步", done: Boolean = false) {
        views.syncAll.setImageResource(if (done) R.drawable.sync_done else R.drawable.sync_arrows)
        views.syncAll.contentDescription = when {
            busy -> "正在同步所有日历"
            label == "同步" -> "立即同步所有日历"
            else -> "$label，轻点再次同步"
        }
    }

    fun start() {
        if (busy) return
        busy = true
        reset?.cancel()
        show("同步中")
        spinner.start()
        activity.lifecycleScope.launch {
            val since = SystemClock.elapsedRealtime()
            val result = try {
                val outcome = withContext(Dispatchers.IO) { sync() }
                delay(450 - (SystemClock.elapsedRealtime() - since))
                outcome
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Outcome("未完成", "同步未完成，请稍后重试")
            } finally {
                spinner.cancel()
                views.syncAll.rotation = 0f
                busy = false
            }
            refreshed()
            show(result.label, result.done)
            if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) notifyResult(result)
            reset = activity.lifecycleScope.launch { delay(2300); show() }
        }
    }

    private data class Outcome(val label: String, val message: String, val done: Boolean = false, val pending: Boolean = false)

    private fun notifyResult(result: Outcome) {
        val filter = activity.findViewById<View>(R.id.quick_calendar_filter)
        val anchor = if (filter.isShown && filter.height > 0) filter else activity.findViewById<View>(R.id.mo_footer)
        val bar = Snackbar.make(views.root, result.message, if (result.done) Snackbar.LENGTH_SHORT else Snackbar.LENGTH_LONG)
            .setAnchorView(anchor).setTextColor(Color.WHITE)
        if (result.pending) {
            bar.setAction("查看") { activity.showSyncIssues() }.setActionTextColor(Color.WHITE)
        }
        val params = bar.view.layoutParams as? CoordinatorLayout.LayoutParams
        params?.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params?.width = ViewGroup.LayoutParams.WRAP_CONTENT
        bar.view.background = GradientDrawable().apply {
            cornerRadius = 18f * activity.resources.displayMetrics.density
            setColor(Color.WHITE)
        }
        // Material applies its theme tint after assigning a custom shape.
        bar.setBackgroundTint(activity.getColor(R.color.sync_notice)).show()
    }

    private fun connected(): Boolean {
        val manager = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private suspend fun sync(): Outcome {
        val started = SystemClock.elapsedRealtime()
        val cloud = ctx.account.hasCloudAccounts
        val ids = ctx.config.caldavSyncedCalendarIds
        val phone = ctx.config.caldavSync && ids.isNotBlank()
        val voice = VoiceUpload.source(ctx) >= 0
        // Start cloud work even if a system account is slow or the phone permission was revoked.
        val id = if (cloud) SyncWorker.syncNow(ctx) else null
        val phoneFailed = (phone || voice) && (!PhoneCalendars.allowed(ctx) || runCatching {
            if (phone) {
                ctx.refreshCalDAVCalendars(ids, true)
                ctx.calDAVHelper.refreshCalendars(false, true, notifyCloud = false) {}
            }
            // The cloud worker already checks assistant events before it uploads.
            if (voice && (!cloud || !connected())) VoiceUpload.scan(ctx, requestUpload = false)
        }.isFailure)
        ctx.updateWidgets()
        if (id == null || phoneFailed) {
            val state = when {
                phoneFailed -> SyncOutcome.FAILED
                phone -> SyncOutcome.REQUESTED
                else -> SyncOutcome.SUCCESS
            }
            val detail = when {
                phoneFailed -> "无法读取系统日历，请检查日历权限"
                phone -> "已刷新本机日程。系统日历的同步结果由系统提供。"
                else -> "已刷新本机日历"
            }
            SyncHistory.record(ctx, SyncRecord(System.currentTimeMillis(), SystemClock.elapsedRealtime() - started,
                if (phone || voice) "系统日历" else "本机刷新", state, detail))
            if (id == null) return Outcome(state.label, if (phoneFailed) detail else state.message, state == SyncOutcome.SUCCESS)
        }
        // Observe only this manual request. An automatic sync may finish while it waits.
        val info = withTimeoutOrNull(20_000) {
            WorkManager.getInstance(ctx).getWorkInfoByIdFlow(id).filterNotNull().first {
                it.state.isFinished || it.state == WorkInfo.State.ENQUEUED &&
                    (it.runAttemptCount > 0 || !connected())
            }
        } ?: return Outcome("同步", "同步仍在后台进行，可在设置中查看进度")
        if (info.state == WorkInfo.State.ENQUEUED) return if (!connected())
            Outcome("待联网", "已排队，联网后自动同步")
        else Outcome("待重试", "等待系统调度，连接失败后按同步间隔重试")
        val message = info.outputData.getString("summary") ?: "同步已停止，请检查日历账户"
        if (info.outputData.getBoolean("pending", false) && !phoneFailed)
            return Outcome("有待处理日程", message, pending = true)
        if (!info.outputData.getBoolean("ok", false)) return Outcome("未完成", message)
        if (phoneFailed) return Outcome("未完成", "云日历已同步，请检查系统日历权限")
        return Outcome("已同步", SyncOutcome.SUCCESS.message, true)
    }
}
