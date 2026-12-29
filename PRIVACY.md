# 存储策略迁移插件隐私说明

- 插件名称：存储策略迁移（`storage-migrator`）
- 维护者：Litx（<https://litx.cn>）
- 生效日期：2026-12-29

## 1. 概述

存储策略迁移插件用于在 Halo 站点内将所选存储策略下的附件转存到另一个存储策略，并按管理员的选择原位改写站点扩展记录中的旧附件链接。插件不提供云端服务，不收集遥测、统计、崩溃上报或广告数据，不向第三方传输数据，也不进行跨站追踪。

## 2. 处理的数据

| 数据类型 | 读取或写入的内容 | 用途 | 持久化情况 |
| --- | --- | --- | --- |
| 存储策略与配置 | 存储策略（`Policy`）的名称、显示名、模板名、ConfigMap 名称，以及用于推断文件大小/类型限制的配置字段 | 兼容性预检、转存开始前复检 | 不保存原始配置与密钥，仅保存解析后的限制快照（`TargetPolicySnapshot`） |
| 附件记录与文件 | 附件元数据（名称、显示名、媒体类型、大小、分组、标签、URL、摘要等）与源文件字节流；向目标策略上传并创建新附件记录；按管理员明确选择删除旧附件 | 执行附件转存与旧附件处置 | 附件与新对象保存在 Halo 数据库和目标存储策略中；插件自有记录保存新旧附件名称、URL、大小、摘要与清理状态 |
| 站点扩展记录 | 只读扫描并（管理员选择改写时）改写公开 API 可读的非排除扩展记录，例如文章、页面、历史/草稿 Snapshot、评论、菜单、分类与标签、用户、ConfigMap/主题与插件设置、第三方插件模型；排除 `Attachment`、`Secret` 与本插件自有数据 | 影响面预检、旧链接改写与回滚 | 改写项只保存记录定位（group/version/kind/name）、字段路径、替换次数与字段哈希摘要，不保存字段内容 |
| 操作者信息 | 执行操作的管理员用户名、操作时间、暂停/确认/回滚/强制终止等操作的原因 | 审计与任务状态展示 | 保存在插件任务记录中 |
| 主机网络速率 | Halo 主机各网卡的累计发送/接收字节数（通过 OSHI 读取系统计数器） | 仅在附件转存阶段展示主机实时上行/下行速度 | 仅在内存中按需采样，不持久化，不上传 |
| 临时文件 | 单个在途附件的源文件字节流 | 兼容部分存储处理器对文件流的多次订阅 | 写入 JVM 临时目录（`storage-migrator-upload-*.tmp`），上传结束、失败或取消后立即删除 |

## 3. 数据存储位置与保存期限

- 插件自有扩展记录存储在 Halo 数据库中：`MigrationJob`、`MigrationItem`、`RewriteItem`、`AttachmentMigrationState`、`MigrationLock`（API 组 `storage-migrator.litx.cn/v1alpha1`）。
- 插件设置存储在 Halo 的 ConfigMap `storage-migrator-config` 中。
- 任务历史不会自动过期，保存在 Halo 数据库中直到管理员删除或插件后续版本清理；禁用或卸载插件不会自动删除这些记录（见第 5 节）。
- 插件日志只记录任务名称、阶段、错误类别等必要运行信息，不记录附件内容、记录字段内容、存储策略原始配置或密钥。

## 4. 外部网络请求与第三方服务

- 插件**不连接任何第三方服务**，不包含遥测、统计、崩溃上报、广告、推荐、AI 分析、远程配置或跨站追踪，也不会动态下发业务代码。
- 服务端出站请求仅用于验证源附件链接可达性、校验新旧链接与读取源附件字节，目标为站点自身外部地址（scheme、host、port 精确匹配，或附件记录中的 http/https URL）。
- 出站请求拒绝回环、私网、链路本地、云元数据、未指定与组播地址；仅站点自身外部地址对应的 origin 作为受信例外（用于本地/内网部署下的本地存储附件）。重定向最多 3 次且逐跳重新校验，并设置连接/响应头/总超时、最大字节数与读空闲超时。

## 5. 关闭、删除、导出与撤销

- 所有数据变更（转存、链接改写、删除旧附件、回滚）均由具备权限的管理员在控制台中显式发起；关键处置步骤没有默认值，必须由管理员明确选择。
- 禁用插件会停止全部后台任务与巡检，不修改站点内容，插件自有记录与设置保留。
- 卸载插件时，Halo 会删除插件的 `Setting` 与插件 JAR；插件自有扩展记录（`MigrationJob`、`MigrationItem`、`RewriteItem`、`AttachmentMigrationState`、`MigrationLock`）与 ConfigMap `storage-migrator-config` **保留在 Halo 数据库中，不会自动删除**。重新安装插件后可再次访问这些记录。
- 已完成的转存、链接改写与旧附件删除不会因禁用或卸载而自动回滚；如需恢复，请在卸载前使用插件提供的回滚功能。
- 如需彻底删除插件记录，可由管理员在卸载前通过 Halo 扩展 API 删除对应扩展记录，例如：
  - `DELETE /apis/storage-migrator.litx.cn/v1alpha1/migrationjobs/{name}`
  - `DELETE /apis/storage-migrator.litx.cn/v1alpha1/migrationitems/{name}`
  - `DELETE /apis/storage-migrator.litx.cn/v1alpha1/rewriteitems/{name}`
  - `DELETE /apis/storage-migrator.litx.cn/v1alpha1/attachmentmigrationstates/{name}`
  - `DELETE /apis/storage-migrator.litx.cn/v1alpha1/migrationlocks/{name}`
- 数据导出：插件不提供额外导出接口；任务与改写记录可通过 Halo 扩展 API 读取。
- 本插件不使用 Cookie、不生成追踪标识、不建立用户画像。

## 6. 联系方式

- 问题反馈：<https://github.com/litxiaoxi/halo-plugin-storage-migrator/issues>
- 维护者：Litx（<https://litx.cn>）

## 7. 变更记录

- 2026-12-29：首次发布。
