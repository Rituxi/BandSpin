# BandSpin

面向 Android 的小米运动健康同步工具。登录小米账号后，可将手环、手表和体脂秤的记录同步到本机，支持手动同步、后台同步和快捷设置磁贴。

**[下载 BandSpin.apk](https://github.com/Rituxi/BandSpin/releases/latest/download/BandSpin.apk)** · [版本记录](https://github.com/Rituxi/BandSpin/releases) · Android 12 及以上，ARM64 / ARMv7

## 数据与隐私

- 数据来自小米运动健康云端。手环需要先与小米运动健康完成同步。
- 选择“稍后配置”即可使用本机同步。无需连接口令或 Health Connect 权限。
- 已授权 Health Connect 时，应用可将支持的记录同步到系统健康库。
- 只有主动连接 State 或配置自定义 HTTPS 接收地址后，才会发送每日健康数据。使用 `sync_` 预览口令时，数据留在本机。
- 长按同步状态可复制最近一天的数据包。剪贴板内容包含个人健康信息，请谨慎分享。

[每日数据包规范](docs/daily-packet.md) 说明指标、时间归属、传输和存储边界。

## 连接 State

BandSpin 使用以 `stp_` 开头的一次性连接码配对。暂时没有连接码时，可选择“稍后配置”继续使用本机同步。

1. 在小程序「状态」选择允许上传的项目，生成一次性连接码。连接码 10 分钟内有效，只在本人手机上使用。
2. 在 BandSpin 登录对应的小米账号，打开「连接口令」，粘贴连接码并确认。换绑成功后，原手机不能再写入该档案。
3. 首页会分别提示本机更新和云端进度。首次默认检查本机最近 14 天，按同步范围最多检查 30 天。需要更早的记录时，在「连接口令」里核对日期，点「补传本机历史」。只能补传本机已有且获准上传的记录。

State 默认授权范围为睡眠、心率、血氧、活动和运动简报。体温、体成分和穿戴血压需要另行授权。只会上传本机也已开启的项目，运动轨迹不上传。

「断开本机连接」会删除本机的 State 写入凭据并停止上传。撤销其他手机的权限或清空云端记录需在小程序操作。清空后重新连接，从清空日的次日（北京时间）开始同步。本机和小米运动健康中的记录仍会保留。自定义地址可通过清空口令并保存来断开。

## 版本与签名

Android 应用 ID 为 `com.bandspin.sync`，可与上游客户端独立安装。从 `1.3.2+5` 起，使用当前证书签名的版本支持覆盖升级。

更早的测试版使用已公开并停用的密钥，不支持直接升级。卸载会清除本机登录状态和本地数据，请先确认需要保留的记录已在小米运动健康中保存。

当前发布证书的 SHA-256 指纹

```text
eb42967d6f68e7d833eaa6427a40a1226578d1e09430518daf590ddb33f6e3a1
```

## 开发与许可

BandSpin 基于 [Better Mi Fitness Sync](https://github.com/ilyasaftr/better-mi-fitness-sync) 独立维护，沿用 [MIT 许可](LICENSE)。小米协议、账号和本地记录库复用上游实现。BandSpin 的 [Android 界面与集成](composeApp/src/androidMain/kotlin/com/bandspin) 和 [日包处理](composeApp/src/commonMain/kotlin/com/bandspin/relay) 独立组织。本仓库当前仅发布 Android APK。

构建使用 JDK 21、Android SDK 37 和仓库内的 Gradle Wrapper。[Android 工作流](.github/workflows/bandspin-apk.yml) 在发布前执行静态检查、单元测试和安装包校验。签名在独立环境完成，仓库只保存公开的证书轮换证明。
