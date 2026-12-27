# BandSpin

面向 Android 的小米运动健康同步工具。登录小米账号后，可将手环、手表和体脂秤的记录同步到本机，支持手动同步、后台同步和快捷设置磁贴。

**[下载稳定版](https://bandspin.luro.928889.xyz/BandSpin.apk)** · [GitHub 最新构建](https://github.com/Rituxi/BandSpin/releases/latest/download/BandSpin.apk) · [版本记录](https://github.com/Rituxi/BandSpin/releases) · Android 12 及以上，ARM64 / ARMv7

## 数据与隐私

- 数据来自小米运动健康云端。手环需要先与小米运动健康完成同步。
- 选择「稍后配置」即可同步到本机，无需连接口令或 Health Connect 权限。
- 已授权 Health Connect 时，应用可将支持的记录同步到系统健康库。
- 只有连接 State 或配置自定义 HTTPS 地址后，才会上传每日健康数据包。使用 `sync_` 预览口令时，数据包留在本机。
- 长按首页同步状态可复制最新的数据包，其中包含个人健康信息，请谨慎分享。

[每日数据包规范](docs/daily-packet.md) 说明指标、时间归属、传输和存储边界。

## 连接 State

在提供同步服务的应用中选择授权项目，生成以 `stp_` 开头的一次性口令。口令 10 分钟内有效，请勿转发。

- **首次设置时**，登录小米账号，输入口令后点「连接并同步」。若显示「粘贴并连接」，可直接点击。
- **从首页连接或换绑时**，点「连接口令」，输入或粘贴口令后点右上角的勾。换绑后，原手机无法再向该档案上传。

只上传已授权且本机已开启的项目。默认包括睡眠、心率、血氧、活动和运动简报。体温、体成分和穿戴血压需另行授权。运动轨迹不上传。

默认检查本机最近 14 天的记录，按同步范围最多检查 30 天。如有更早的记录，可在「连接口令」中核对日期，点「补传本机历史」。

「断开本机连接」会删除本机的写入凭据并停止上传，云端历史保留。使用自定义地址时，清空地址并保存即可断开。

如需撤销其他手机的权限或清空云端记录，请在生成口令的应用中操作。清空不影响本机和小米运动健康的记录。重新连接后，从清空日的次日（北京时间）开始同步。

## 版本与签名

打开 BandSpin 时每天最多自动检查一次稳定版，也可在登录页右上角或同步首页右上角「…」中选择「检查更新」。检查时只读取公开版本信息，不发送小米账号、口令或健康记录。确认更新后才下载安装包。首次安装时，按系统提示允许 BandSpin 安装应用，返回后确认安装。

应用内更新与 GitHub 的最新构建独立。维护者可在 [发布稳定版](https://github.com/Rituxi/BandSpin/actions/workflows/bandspin-stable.yml) 选择 `main`，填写已签名的 Release 标签和更新说明，运行一次即可。工作流校验签名和版本，将 APK 上传至坚果云并核对下载内容，最后更新 `latest.json`。

[Cloudflare Worker `bandspin-updates`](updates/worker.mjs) 只向手机提供稳定版信息和对应的安装包，版本信息缓存两分钟。坚果云的 WebDAV 凭据留在发布工作流和 Worker 中。日常发布无需重新部署 Worker。

2026-12-27 已在 `928889.xyz` 站点启用 `bandspin_updates_routes_v1`，仅保护 `bandspin.luro.928889.xyz`。WAF 为更新保留 `/latest.json`、`/BandSpin.apk` 和 `/BandSpin-*.apk` 的 GET、HEAD，Worker 仍只接受 GET 并核对已发布版本。更改文件名或路径时同步检查该规则，回退时只暂停这一条。

Android 应用 ID 为 `com.bandspin.sync`，可与上游客户端独立安装。从 `1.3.2+5` 起，使用当前证书签名的版本支持覆盖升级。

更早的测试版使用已公开并停用的密钥，不支持直接升级。卸载会清除本机登录状态和本地数据，请先确认需要保留的记录已在小米运动健康中保存。

当前发布证书的 SHA-256 指纹

```text
eb42967d6f68e7d833eaa6427a40a1226578d1e09430518daf590ddb33f6e3a1
```

## 开发与许可

BandSpin 基于 [Better Mi Fitness Sync](https://github.com/ilyasaftr/better-mi-fitness-sync) 独立维护，沿用 [MIT 许可](LICENSE)。小米协议、账号和本地记录库复用上游实现。BandSpin 的 [Android 界面与集成](composeApp/src/androidMain/kotlin/com/bandspin) 和 [日包处理](composeApp/src/commonMain/kotlin/com/bandspin/relay) 独立组织。本仓库当前仅发布 Android APK。

构建使用 JDK 21、Android SDK 37 和仓库内的 Gradle Wrapper。[Android 工作流](.github/workflows/bandspin-apk.yml) 在发布前执行静态检查、单元测试和安装包校验。签名在独立环境完成，仓库只保存公开的证书轮换证明。
