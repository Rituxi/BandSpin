# BandSpin

面向 Android 的小米运动健康同步工具。登录小米账号后，可将手环、手表和体脂秤的记录同步到本机，支持手动同步、后台同步和快捷设置磁贴。

**[下载 BandSpin.apk](https://github.com/Rituxi/BandSpin/releases/latest/download/BandSpin.apk)** · [版本记录](https://github.com/Rituxi/BandSpin/releases) · Android 12 及以上，ARM64 / ARMv7

## 数据与隐私

- 数据来自小米运动健康云端。手环需要先与小米运动健康完成同步。
- 选择“稍后配置”即可使用本机同步。无需连接口令或 Health Connect 权限。
- 已授权 Health Connect 时，应用可将支持的记录同步到系统健康库。
- 应用没有内置的 BandSpin 云服务。只有主动配置接收地址后，才会向该地址发送每日健康数据。清空连接口令并保存可停止后续发送。
- 长按同步状态可复制最近一天的数据包。剪贴板内容包含个人健康信息，请谨慎分享。

[每日数据包规范](docs/daily-packet.md) 说明指标、时间归属、传输和存储边界。

## 版本与签名

Android 应用 ID 为 `com.bandspin.sync`，可与上游客户端独立安装。从 `1.3.2+5` 起，使用当前证书签名的版本支持覆盖升级。

更早的测试版使用已公开并停用的密钥，不支持直接升级。卸载会清除本机登录状态和本地数据，请先确认需要保留的记录已在小米运动健康中保存。

当前发布证书的 SHA-256 指纹

```text
eb42967d6f68e7d833eaa6427a40a1226578d1e09430518daf590ddb33f6e3a1
```

## 开发与许可

BandSpin 基于 [Better Mi Fitness Sync](https://github.com/ilyasaftr/better-mi-fitness-sync) 独立维护，沿用 [MIT 许可](LICENSE)。小米协议、账号和本地记录库复用上游实现。BandSpin 的 [Android 界面与集成](composeApp/src/androidMain/kotlin/com/bandspin) 和 [日包处理](composeApp/src/commonMain/kotlin/com/bandspin/relay) 独立组织。本仓库当前仅发布 Android APK。

构建使用 JDK 21、Android SDK 37.2 和仓库内的 Gradle Wrapper。[Android 工作流](.github/workflows/bandspin-apk.yml) 在发布前执行静态检查、单元测试和安装包校验。签名在独立环境完成，仓库只保存公开的证书轮换证明。
