# enhanced calendar · 日程日历

[English](README.md) · **简体中文**

一款安卓日历，桌面组件左侧显示整月日期，右侧列出所选日期的日程。支持直接同步多个CalDAV账户，也可以只在本机使用。安装后在手机上查找「日程日历」即可打开。

<p align="center">
  <img src="docs/images/widget-light.png" width="48%" alt="浅色桌面组件，左侧为月历，右侧为当天两场会议">
  <img src="docs/images/widget-dark.png" width="48%" alt="深色模式下的月历与日程">
</p>

桌面组件提供**4×2**和**4×3**两种尺寸。点按左侧日期，即可在右侧查看当天的日程。每个组件都会在最后一次选日期或切换月份约10分钟后自动回到今天，也可以点按月份标题立即返回。外观可选浅色、深色或跟随系统。

## 安装与更新

[下载最新版APK](https://github.com/moyiming1/enhanced-calendar/releases/latest/download/EnhancedCalendar.apk) · [查看版本记录和带版本号的安装包](https://github.com/moyiming1/enhanced-calendar/releases/latest)

点右上角齿轮，再点「下载最新版」即可检查更新。使用v26时，仍从「更多」进入设置。只有点按时才会访问GitHub。有新版时，日历会下载APK，核对大小、SHA-256、包名、版本和签名证书，再打开系统安装界面。首次更新时，如系统提示，请允许「日程日历」安装应用，再确认更新。直接覆盖安装即可保留数据。使用其他签名的版本无法直接更新。

## 设置同步

1. 打开「设置→添加CalDAV账户」，填写服务器的HTTPS日历地址、用户名和密码。
2. 勾选需要双向同步的日历，或开启「同步全部日历」，以后新增的可写日历也会自动加入。要添加其他账户，请在设置中打开「管理账户与立即同步」。
3. 选择新建日程的默认日历。同步频率可设为每15分钟至每天一次，也可选「仅手动」。点首页的「同步」即可立即同步所有已启用的日历。

启用自动同步后，编辑日程会立即请求上传。连接失败时，改动先保留在手机里，等待所选间隔后再自动尝试，也可手动同步。在「管理账户与立即同步→同步诊断」中可以查看最近的结果和下次定时检查时间。系统省电策略可能推迟实际执行。

服务器支持时，应用会用WebDAV同步令牌获取变化的记录。令牌失效或服务器不支持时，自动恢复为日历清单比对。

无需额外安装同步工具。在支持的ColorOS手机上，可以开启「小布写入默认日历」，把小布在系统日历中新建的日程转存到默认日历。如果选择「全部新增」，其他应用写入同一来源日历的新日程也会转存。

## 主界面

底部依次是「今天」「切换视图」「新建日程」。月视图为农历单独留出一行。日期下方的「+3」表示还有3条日程，点该日期即可查看。右上方依次是同步、搜索和设置，节假日管理在设置里。

## 周视图

双指上下捏合可在一屏看到更多时间段，向外拉伸可放大查看。左右换周会保留当前比例，重新进入周视图时恢复默认间距。

| 双指捏合 | 默认间距 | 上下拉伸 |
| :---: | :---: | :---: |
| ![压缩后的周视图](docs/images/week-compressed.png) | ![默认周视图](docs/images/week-default.png) | ![拉伸后的周视图](docs/images/week-expanded.png) |

截图使用示例日程。设置中可开关农历显示，也可手动更新中国法定节假日和调休补班安排。

## 编译

已使用JDK 21和Android SDK Platform 36验证构建。支持Android 8.0及以上版本。

```sh
./gradlew :app:assembleFossDebug
```

调试版APK生成在`app/build/outputs/apk/foss/debug/`目录。

## 许可与来源

采用[GNU GPL v3](LICENSE)许可。项目基于[Fossify Calendar的4d72a8b版本](https://github.com/FossifyOrg/Calendar/tree/4d72a8bffcc8c4e7a82de1e285dfaa03cfa395c7)，节假日更新数据来自[holiday-cn](https://github.com/NateScarlet/holiday-cn)。
