# enhanced calendar

**English** · [简体中文](README.zh-CN.md)

An Android calendar that puts the month and the selected day's agenda side by side on your home screen. Use it offline or sync directly with multiple CalDAV accounts. The app appears as **日程日历** in the launcher.

<p align="center">
  <img src="docs/images/widget-light.png" width="48%" alt="Light widget with a December calendar and two meetings">
  <img src="docs/images/widget-dark.png" width="48%" alt="The same calendar and agenda in dark mode">
</p>

Add the **4×2** or **4×3** widget and tap a date to see its events. Each widget returns to today about 10 minutes after you last picked a date or changed months. Tap the month heading to return immediately. The app supports light, dark and system themes.

## Install and update

[Download the latest Android APK](https://github.com/moyiming1/enhanced-calendar/releases/latest/download/EnhancedCalendar.apk) · [Release notes and versioned files](https://github.com/moyiming1/enhanced-calendar/releases/latest)

Tap the gear in the top right, then **Download latest** at the bottom of Settings (设置 → 下载最新版). On v26, open Settings from **More** (更多). The app checks GitHub only when you tap. If a newer version is available, it downloads the APK and checks its size, SHA-256, package name, version and signing certificate before opening the Android installer. Allow installation from 日程日历 if prompted, then confirm the update. Install over your existing signed release to keep your data. Builds signed with other keys cannot use these updates.

## Sync your calendars

1. Open **Settings → Appearance → Add CalDAV account** (设置 → 外观 → 添加CalDAV账户). Enter your server's HTTPS CalDAV endpoint and credentials.
2. Choose which calendars to sync in both directions. **Sync all** includes new writable calendars automatically. To add another account, open **设置 → 外观 → 管理账户与立即同步**.
3. Choose a default calendar under **Settings → Events and tasks** (设置 → 日程与任务). In **Appearance** (外观), set a sync interval from 15 minutes to one day, or choose manual sync. Tap the sync icon at the top of the main screen to sync all enabled calendars immediately.

With automatic sync enabled, edits queue for upload immediately. If the server is unreachable, changes stay on the device and the next automatic attempt waits for the selected interval. You can still sync manually. Open **管理账户与立即同步 → 同步诊断** to see the next scheduled check. Android may defer background work.

A successful sync shows **已完成同步**. Open **Settings → Reminders → Sync history** (设置 → 提醒 → 同步记录) and tap a result to see what triggered it, how long it took, upload and download counts, and any issues. The app keeps the last 30 results on the device.

If one event has an invalid format, other events still sync in both directions. Tap **查看** in the sync message or open **设置 → 提醒 → 同步记录 → 待处理日程** to see what needs attention. Edit a local event directly, or fix the original in your server calendar and tap **重新同步该日历**. The app keeps the last readable copy and leaves missing dates unresolved. The on-device list shows up to 100 items per calendar and clears resolved items after a successful recheck.

On compatible servers, the app uses WebDAV sync tokens to request only changed resources. It falls back to a calendar index if the token expires or the server lacks support.

No separate sync app is required. On compatible ColorOS devices, open **设置 → 小布与系统日历** to let the app copy new Xiaobu events from the system calendar to your default calendar. If you select **全部新增**, this includes events created by other apps in the same source calendar.

## Calendar controls

Use the bottom bar to return to today, switch views or add an event. In the month grid, the lunar date has its own line. A count such as **+3** means three more events are available. Tap that date to see them. The top bar contains sync, search and settings. Holiday management and holiday updates are at the bottom of **Settings → Reminders** (设置 → 提醒).

In **Settings → Appearance → App and notification icons** (设置 → 外观 → 应用与通知图标), choose the two icons independently and tap **完成**. Android may tint the notification icon or display the app icon.

## Week view

Pinch vertically to see more hours, or spread two fingers to zoom in. The scale stays the same when you swipe between weeks and resets when you reopen the view.

| Pinch in | Default | Spread out |
| :---: | :---: | :---: |
| ![Compressed week](docs/images/week-compressed.png) | ![Default week](docs/images/week-default.png) | ![Expanded week](docs/images/week-expanded.png) |

The screenshots use sample events and the Chinese interface. Lunar dates are optional. You can refresh Chinese public holidays and adjusted workdays in Settings.

## Build

Tested with JDK 21 and Android SDK Platform 36. Requires Android 8.0 or later.

```sh
./gradlew :app:assembleFossDebug
```

Find the debug APK in `app/build/outputs/apk/foss/debug/`.

## License

[GNU GPL v3](LICENSE). This fork is based on [Fossify Calendar at 4d72a8b](https://github.com/FossifyOrg/Calendar/tree/4d72a8bffcc8c4e7a82de1e285dfaa03cfa395c7). Holiday updates use [holiday-cn](https://github.com/NateScarlet/holiday-cn).
