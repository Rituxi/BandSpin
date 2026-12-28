# 每日健康数据包 v1

BandSpin 先把小米运动健康记录写入本机数据库，再按本地自然日整理数据。用户可在本机复制日包，也可以选择连接 State 或自定义 HTTPS 接收端。

## 数据来源

同步、去重、修订和原始记录存储沿用上游实现。常规同步完整成功或完成后没有新数据时，BandSpin 检查当前账号的日包和待发送日期。上游同步部分失败时暂缓发送，避免残缺日包覆盖完整数据。整理时只读取已启用的指标，排除已撤销和待撤销的记录。Health Connect 与日包各自记账，未授权 Health Connect 不影响本机同步。

- 未配置上传或使用 `sync_` 预览口令时，日包留在本机。长按同步状态只复制当前范围内最新的日包，不触发上传。
- 日包默认回看最近 14 天，设置更长的同步范围时最多回看 30 天，每次分段读取 7 天。窗口限制仅影响整理范围，不清理原始记录。
- 同一进程内，账号、连接配置、本机记录、日期范围、时区和指标开关均未变化，且没有待传、补传或重试任务时，跳过重复整理。重启后从本机记录重建日包。
- 用户主动更换接收地址后，下次同步从当前窗口重新开始。同一小米账号重新登录可继续使用自己的配置。旧版未绑定账号的地址须重新配置。

## 内容

[数据模型](../composeApp/src/commonMain/kotlin/com/bandspin/relay/model/WearableSyncPacket.kt) 定义字段、单位和默认值。[聚合器](../composeApp/src/commonMain/kotlin/com/bandspin/relay/aggregator/DailyPacketAggregator.kt) 负责日期归属和取样。

每个日包包含 `date`（YYYY-MM-DD）、`tzOffsetMin`（UTC 偏移分钟）、`updatedAt`（底层记录的最大观测时间，Unix 秒）以及按需出现的 `summary` 和 `series`。优先使用记录携带的时区，缺失时采用设备偏移。缺测指标不参与平均值计算。空数组、空值和部分默认字段会省略。

| 内容 | 每日摘要 | 日内序列与口径 |
| --- | --- | --- |
| 心率 | 静息心率、均值、实测极值、有效分钟数、夜间 HRV | `hr5m` 为 288 格。先计算每分钟均值，再按分钟等权汇总。运动与日常心率重叠时优先运动数据。0 表示缺测。 |
| 压力 | 原生均值、极值、四档时长，或有效压力点的统计 | `stressPts` 按分钟排序，每分钟保留最后一次有效采样，有原生等级时保留。 |
| 睡眠 | 主睡眠、卧床时长、分期时长、小睡时长和次数 | `sleepStages` 归到醒来日，起止为 Unix 秒。0 未知，1 清醒，2 REM，3 浅睡，4 深睡。12:00 至 21:59 醒来且不足 3 小时的记录按小睡估算，标记 `nap`。 |
| 血氧 | 当日均值、极值、样本数和主睡眠最低值 | `spo2Pts` 按本地分钟保存，同一分钟取最低值。主睡眠可跨午夜，睡眠最低值排除清醒、小睡和未知阶段。 |
| 活动 | 步数、米、活动千卡、最大摄氧量、活动次数及当日目标 | `steps1h` 与 `kcal1h` 各 24 格，跨小时和跨日区间按时长分配。运动汇总补回上游已剔除的运动时段。 |
| 运动 | 每次运动的项目、时间、距离、心率区间及其他可用摘要 | 运动简报归开始日。关闭心率、步数、距离、热量或最大摄氧量后，简报也省略相应字段。日包不包含经纬度、GPS 路线或逐秒轨迹。 |
| 其他 | 体温与皮温、体重和体成分、穿戴设备血压 | 体成分和血压保留各次测量。血压明确带 `domain = wearable`，与其他血压来源分开。 |

同一次睡眠可能在后续同步中修正入睡时间。分期记录的重叠达到较短一段的一半时，优先采用分期更完整的记录，分期数相同时优先采用较新记录，并补齐可用的 HRV。其余轻微重叠的时段只计算一次。处理发生在确定醒来日期之前，原始记录原样保留。

摘要适合趋势查询，序列适合按日期加载详情。只读摘要的客户端应允许缺失字段，不能把未测量解释为数值零。导出不能替代完整原始记录备份。

### 可选的原生日报

BandSpin 沿用小米会话读取[日报和采样](https://github.com/Jenwein/mifit/blob/main/notes/domain-catalog.md#L71-L116)。日报的 `time` 用 UTC 零点标记本地日期，无需再换算时区。字段以直连响应为准，单位参照[小米开放平台](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2329)。这些记录按账号保存在本机，不写入 Health Connect。

连续心率、血氧、活动消耗和压力采样向前多查一天，避免[漏掉起始时段](https://github.com/Jenwein/mifit/blob/65c984f55eaba804824bc3720cdc80e85db7e891/notes/domain-catalog.md#L330-L335)。秒和毫秒时间戳统一按秒比较，只保留原范围内的记录，倒序翻页越过起点即停止。

分页中断或缺少 `data_list`、`has_more` 时保留旧记录。只有完整响应才能确认记录已撤回。同一来源的日报按天去重，遇到冲突只跳过该日。

| 详情与概览 | 来源和缺测规则 |
| --- | --- |
| `summary.sleep.score` → `sleepScore` | 优先取 `daily_report/sleep.sleep_score`（0 至 100），按主睡眠醒来日计一次。日报带分段时核对醒来日。缺分时仅采用去重后醒来日唯一、分数无冲突的主睡眠记录。 |
| `summary.activity.stepsGoal` → `stepsGoal` | `goal_items` 中 `field=1` 的目标，随实际步数提供。 |
| `summary.activity.activeKcalGoal` → `activeKcalGoal` | `field=2` 的目标，随活动千卡提供。要求 `achieved_value` 与同日 `daily_report/calories.calories` 相等且大于 0。 |
| `summary.activity.standCount` → `standCount` | [活动次数](https://github.com/Jenwein/mifit/blob/65c984f55eaba804824bc3720cdc80e85db7e891/src/mifit/domains/activity_daily.py#L1-L18) 取 `daily_report/valid_stand.count`（0 至 24 次），按有起身活动的小时数统计。不能用目标的 `achieved_value` 代替。 |
| `summary.activity.standGoal` → `standGoal` | [活动次数目标](https://github.com/Aaron-gx/mihealth-api/blob/05edd1308025795e124f8958b20f8408c41b1c82/API.md#L172-L184) 取 `field=3`（1 至 24 次），优先读 `stand_goal`，其次读 `goal_items`。仅随次数提供。 |
| `summary.stress.avgScore` → `stressAvg` | 优先取 `daily_report/stress.avg_stress`。没有有效日报时，对各分钟的有效压力值求平均并四舍五入，不从心率推算。 |

三项目标取同日 `daily_fitness/goal` 的正整数 `target_value`，要求 `date_time` 与 `time` 相同。不用当前个人设置补历史目标。

活动次数随步数开关同步，当天没有步数也可上传次数。目标读取中断时可更新次数并保留原目标。次数无效时保留原读数。

- `series.stressPts` 每项为 `{min, score, grade?}`。本地分钟为 0 至 1439，分数取 `stress` 或 `stress_value`（1 至 100）。仅保留原生等级，1 放松、2 轻度、3 中度、4 重度。
- `summary.stress` 可带 `minScore`、`maxScore` 和有效采样分钟数 `sampleCount`。四档时长 `relaxMin`、`mildMin`、`moderateMin`、`severeMin` 只取自 `stress_scale`，保留 0 分钟。
- 压力日报和采样按来源、日期分别确认。均值或采样值无效时，保留当天该来源未确认的旧记录，不影响其他日期的更正和撤回。

本机 CSV 按自然日导出日报，按 UTC 时刻导出压力点，保留可用的时区偏移、原生等级、分档时长和活动次数目标。睡眠分、步数目标和活动消耗目标单独存在时不触发历史补传提示。

## State 连接与回执

- 手机仅向 `https://state.luro.928889.xyz/v1/pairing/exchange` 提交 `stp_` 一次性口令，只接受指向同域 `/v1/relay` 的写入凭据。凭据按小米账号和连接代次隔离，由 Android Keystore 保护，不写入日包、普通配置、日志或网址。手机不接收 One 登录凭据。请求不跟随重定向。
- 授权范围与本机开关取交集后再读取原始记录。默认五组为睡眠、心率、血氧、活动、运动。体温、体成分、穿戴血压需单独授权。运动内心率与区间也受心率授权限制。长按复制仍按本机开关整理。
- 仅当 State 的 `policy.metrics` 包含 `stress` 时才上传上述扩展字段。压力还要求授权范围恰好为默认五组，且本机已开启连续心率。自定义 HTTPS 接收端沿用原格式。
- 升级无需重新配对。若旧回执未声明扩展能力，手机用原凭据查询 `GET /v1/relay`，成功后至少间隔 24 小时再主动检查。服务回退时先核对连接，再按原格式重建待传批次。
- 自动和手动同步各自遵守回执中的间隔。刚结束的主睡眠或运动可优先上传，仍受额度限制。
- 历史补传由用户发起，按日期从近到远分批处理，重启后可继续。清空云端后，常规同步和补传都跳过 `minDate` 之前的日期。
- `POST /v1/relay` 另带 `X-BandSpin-Sequence` 和 `X-BandSpin-Trigger`（`manual` 或 `auto`）。每批最多 30 个日期、3 个自然月，批内按日期升序排列。压缩前后各不超过 1.5 MiB，单日最多 128 KiB。
- 若关闭指标导致某天没有可上传的数据，保留该待传日期，继续处理其他日期。只有此前尝试过上传，且重新读取原有指标后确认当天已无记录，才通过 `withdrawnDates` 撤回。清除本机数据不会撤回云端记录。
- 发送前保存序号、日期与内容指纹。仅当 HTTP 200、`ok=true`、连接代次、授权范围、序号和结果均符合预期时，才确认该批（`stored`、`unchanged` 或 `replayed`）。回执丢失后从本机重建批次。日期和内容指纹均未变时沿用原序号，否则分配新序号。
- 遇到顺序冲突时通过 `GET /v1/relay` 核对进度，再读取本机最新记录。限流或临时故障时优先遵守 `Retry-After`，否则逐步延长重试间隔。明确撤销后停止请求并提示重连。账号暂时停用时保留连接，稍后重试。
- 云端返回 HTTP 413 或 422 时，手机记住需要拆分检查的日期。即使进入冷却期或应用重启，已确认的日期有新变化也不会反复混入待检查的批次。单日仍无效时隔离该日，等内容修正后再上传。

## 自定义接收端与通用包格式

接收地址须为 HTTPS。连接口令可为直接地址，也可由 `bs1_` 加 Base64URL 编码的 JSON 组成，其中 `u` 表示地址，`k` 表示可选的 Bearer 凭据。编码不提供保密性。地址片段中的 `#k=`、`#key=` 或 `#token=` 会转入请求头，不随地址发送。应用不跟随重定向。

每次 POST 最多包含 30 个有变化的日期。请求体是 UTF-8 JSON，超过压缩阈值且压缩有效时使用 Gzip。请求头包含 `X-BandSpin-Schema`，压缩时另带 `Content-Encoding: gzip`。下例使用构造数据。

```json
{
  "schemaVersion": 1,
  "sentAt": 1778385600,
  "source": "bandspin-android",
  "days": [
    {
      "date": "2026-05-10",
      "tzOffsetMin": 480,
      "updatedAt": 1778385500,
      "summary": { "heart": { "restingBpm": 62 } }
    }
  ]
}
```

接收端须独立验证凭据并确定数据归属。请求体不包含小米账号、登录凭据或设备标识。相同接收用户、来源和日期按完整日包替换，重复提交应得到相同结果。未出现的日期不代表删除。

自定义接收端以 HTTP 2xx 确认整批数据。手机用 SHA-256 摘要判断变化，忽略 `updatedAt`，摘要不用于鉴权。临时故障时保留待传日期，下次同步从原始记录重建。口令失效或地址拒收时需重新连接。窗口外的待传日期每轮处理最早一周。切换账号或更换口令后，旧请求的结果不会写入新配置。

## 容量参考

[合成日包测试](../composeApp/src/commonTest/kotlin/com/bandspin/relay/WearableRelayArchitectureTest.kt) 覆盖 1,440 个心率采样、96 个血氧点、48 段睡眠、运动和其他指标。[本机数据库测试](../composeApp/src/androidHostTest/kotlin/com/bandspin/relay/RelayIntegrationTest.kt) 单独测量连续 14 天的心率、血氧、步数和睡眠。两者用途不同。

| 测试对象 | 样本结果 |
| --- | --- |
| 单日摘要 JSON | 约 1.2 KiB |
| 完整日包 JSON | 约 6.8 KiB |
| 单日 Gzip | 约 1.45 KiB |
| 单独测试全天 1,440 个带等级压力点 | 日包去除更新时间后 47,877 字节。相同输入重复同步只查询日报和采样两个窗口，不重复上传 |
| 原始记录与索引 | 22,862 条记录，SQLite 已用页增加约 9.16 MiB |

这些数字随采样频率、运动数量、轨迹和数据库页布局变化。应用只保留一份上游原始库。投递账本保存配置、日期与近期内容摘要，不缓存整批健康数据。
