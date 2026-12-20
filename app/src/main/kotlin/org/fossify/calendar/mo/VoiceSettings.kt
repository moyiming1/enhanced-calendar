package org.fossify.calendar.mo

import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.fossify.calendar.R
import org.fossify.calendar.activities.SettingsActivity
import org.fossify.calendar.databinding.ActivitySettingsBinding
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.config
import org.fossify.calendar.models.CalDAVCalendar
import org.fossify.commons.helpers.ensureBackgroundThread

internal fun SettingsActivity.setUpVoiceUpload(binding: ActivitySettingsBinding) {
    val targetId = VoiceUpload.destination(this)
    val request = Any()
    binding.moVoiceRow.tag = request
    binding.moVoiceRow.isEnabled = false
    ensureBackgroundThread {
        val valid = runCatching { VoiceUpload.canRoute(applicationContext, targetId) }.getOrDefault(false)
        runOnUiThread {
            if (isFinishing || isDestroyed || binding.moVoiceRow.tag !== request) return@runOnUiThread
            if (VoiceUpload.destination(this) != targetId) {
                setUpVoiceUpload(binding)
                return@runOnUiThread
            }
            binding.moVoiceRow.isEnabled = true
            bindVoiceUpload(binding, targetId, valid)
        }
    }
}

private fun SettingsActivity.bindVoiceUpload(binding: ActivitySettingsBinding, targetId: Long, valid: Boolean) {
    val enabled = VoiceUpload.source(this) >= 0
    val name = account.getString("voice_name", "").orEmpty()
    val accounts = account.cloudAccounts()
    val owner = accounts.find { a -> a.books.any { it.id == targetId } }
    val target = owner?.let { it.bookLabel(it.books.first { book -> book.id == targetId }, accounts) }
    val localDefault = valid && target == null
    val destinationName = target ?: "本机默认日历"
    val mode = if (VoiceUpload.wholeCalendar(this)) "全部新增" else "仅小布标记"
    binding.moVoiceSwitch.isChecked = enabled
    binding.moVoiceSwitch.styleToggle()
    binding.moVoiceStatus.text = when {
        !enabled -> "已关闭"
        !PhoneCalendars.allowed(this) -> "已暂停，请恢复日历授权"
        !valid -> "请重新选择默认日历"
        else -> "$name → $destinationName · $mode"
    }
    binding.moPhoneNote.text = when {
        !enabled -> "小布日程会保存到默认日历，无需开启下方的系统日历显示。"
        !valid -> "已暂停转存。请选择日程日历内的本机日历或已连接的CalDAV日历，系统日历只能用作接收入口。"
        localDefault -> "当前未选云日历。若要上传，请选择CalDAV日历作为默认日历。"
        SyncFrequency.minutes(this) == 0 -> "已选仅手动同步。新增日程先保存在本机，点按“立即同步”才会上传。"
        name == VoiceInbox.label -> "请在系统日历或小布中选择“${VoiceInbox.label}”。若无法选择，轻点上方改用兼容模式。"
        VoiceUpload.wholeCalendar(this) -> "将转存来源日历的全部新增日程，包括手动添加的日程。轻点上方可更改。"
        else -> "仅接收带小布标记的新增日程。若系统未保留标记，可轻点上方更改接收范围。"
    }

    fun dialog() = AlertDialog.Builder(this, R.style.MoPhoneDialog).setNegativeButton("取消", null)
    fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    fun connect(source: CalDAVCalendar?, all: Boolean) {
        binding.moVoiceRow.isEnabled = false
        ensureBackgroundThread {
            val result = runCatching {
                val input = source ?: VoiceInbox.create(applicationContext)
                VoiceUpload.enable(applicationContext, input, all)
                input.displayName
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.moVoiceRow.isEnabled = true
                refreshCalendarConnections()
                if (result.isFailure) message("无法启用此入口，请检查日历权限或使用兼容模式")
                else if (source == null) message("请在小布或系统日历中选择“" + result.getOrThrow() + "”")
            }
        }
    }

    fun confirm(calendar: CalDAVCalendar?, all: Boolean) {
        val scope = when {
            calendar == null -> "创建一个名为“${VoiceInbox.label}”的系统入口。请把它选为小布写入的日历。该入口的全部新增日程会转入默认日历，云端已有日程不会复制到系统。"
            all -> "将转存“" + calendar.displayName + "”的全部新增日程，包括手动和其他应用添加的内容。请确认你愿意上传这些日程。"
            else -> "只接收“" + calendar.displayName + "”里带有小布来源标记的新增日程。其他日程不会导入。"
        }
        val note = if (calendar != null && calendar.id in config.getSyncedCalendarIdsAsList())
            "\n\n同时停止在应用内显示整本系统日历，保留手机原件。" else ""
        dialog().setMessage(scope + "\n\n跟随应用的默认日历，当前为“" + destinationName +
            "”。包含标题、时间、地点、备注和提醒。不会补传历史记录，不会删除手机原件。" + note)
            .setPositiveButton(if (all && calendar != null) "接收全部新增" else "开启") { _, _ -> connect(calendar, all) }
            .showPhoneDialog(if (calendar == null) "使用专用日历入口" else "确认接收范围")
    }
    fun compatible() {
        ensureBackgroundThread {
            val calendars = calDAVHelper.getCalDAVCalendars("", false).filter { it.canWrite() && !VoiceInbox.owns(this, it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (calendars.isEmpty()) {
                    message("未找到其他可写系统日历")
                } else dialog().setItems(calendars.map { it.getFullTitle() }.toTypedArray()) { _, i ->
                    val calendar = calendars[i]
                    dialog().setItems(arrayOf("仅带小布标记的新增日程", "全部新增（包括无标记日程）")) { _, mode ->
                        confirm(calendar, mode == 1)
                    }.showPhoneDialog("从“" + calendar.displayName + "”接收")
                }.showPhoneDialog("小布固定写入哪本系统日历？")
            }
        }
    }
    fun choose() {
        dialog().setItems(arrayOf("可选择日历 · 使用专用日历入口", "固定写入手机日历 · 兼容模式")) { _, index ->
            requestVoicePermission {
                if (index == 0) confirm(null, true) else compatible()
            }
        }.showPhoneDialog("小布如何保存日程？")
    }
    fun setup() {
        if (!valid) dialog().setMessage("请先为新日程指定一个默认日历。需要上传时，请选择CalDAV日历。")
            .setPositiveButton("管理账户") { _, _ -> startActivity(Intent(this, AccountActivity::class.java)) }
            .showPhoneDialog("选择默认日历")
        else choose()
    }
    binding.moVoiceRow.contentDescription = "小布写入默认日历，" + binding.moVoiceStatus.text
    binding.moVoiceRow.setOnClickListener {
        if (!enabled) setup()
        else dialog().setItems(arrayOf("更改接收方式", "关闭小布写入")) { _, index ->
            if (index == 0) setup()
            else {
                VoiceUpload.disable(this)
                setUpVoiceUpload(binding)
            }
        }.showPhoneDialog("小布写入默认日历")
    }
}
