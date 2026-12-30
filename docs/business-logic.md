# Halo 存储策略迁移插件业务逻辑文档

- 插件名称：存储策略迁移（`storage-migrator`）
- 作者：Litx（https://litx.cn）
- 适配：Halo 2.28 及以上版本
- 文档定位：按**业务操作**逐个说明前置条件、输入校验、处理步骤、状态与数据变化、异常分支和最终结果，帮助评审、测试与运维人员理解插件“实际怎么处理业务”。
- 文档范围：本文档覆盖面向使用者的业务逻辑；接口字段、扩展模型与源码结构以插件代码为准。

---

## 1. 业务对象与全局约束

### 1.1 业务对象

| 对象 | 说明 | 关键状态 |
|---|---|---|
| 存储策略 `Policy` / `ConfigMap` | Halo 的附件存储策略及其配置。本插件只读取策略摘要与可识别限制，不保存、不返回原始配置与密钥 | `PolicySummary`（模板、校验来源、约束） |
| 附件 `Attachment` | 源策略中的“旧附件”与目标策略中的“新附件”。旧附件在用户确认删除前始终保留 | 终态记录以 `deletionTimestamp` 判定是否删除中 |
| 迁移任务 `MigrationJob` | 一次迁移的聚合根，持有阶段、处置选择、审计字段、策略快照、URL 映射与健康校验结果 | `JobPhase`（见 1.2） |
| 附件项 `MigrationItem` | 每个旧附件一条，记录源快照、上传状态、新附件信息、新旧附件清理状态 | `UploadState`、`TargetCleanupState`、`OldAttachmentCleanupState` |
| 改写项 `RewriteItem` | 每条命中的扩展记录（按 group/version/kind/name 定位）一条，记录字段路径、摘要、替换次数与冲突 | `RewriteItemState` |
| URL 历史台账 `AttachmentMigrationState` | 以附件血统（lineage）为主键的只追加世代链，记录每次转存的旧/新 URL 与存储位置注解 | 世代 `revoked` 标记 |
| 全局任务锁 `MigrationLock` | 固定名称 `migration-lock` 的单例锁，保证同一时刻仅一个未收尾任务或终态清理在运行 | `LockPurpose`：`MIGRATION` / `CLEANUP_RETRY` |

### 1.2 任务阶段与门禁

任务阶段（`JobPhase`）：

| 分组 | 阶段 | 含义 | 终态 |
|---|---|---|---|
| 转存阶段 | `RUNNING` | 策略复检与附件转存中（含 `pauseRequested=true` 的暂停收尾） | 否 |
| 转存阶段 | `PAUSED` | 已暂停，不再调度新项，锁保持 | 否 |
| 转存阶段 | `PARTIALLY_FAILED` | 存在失败附件项，等待逐项重试或放弃 | 否 |
| 转存阶段 | `CANCELLING` / `CANCEL_CLEANING` | 取消收敛中 / 按选择删除已转存新附件中 | 否 |
| 决策与改写 | `AWAITING_REWRITE_DECISION` | 附件全部闭环且有成功项，等待选择是否改写旧链接 | 否 |
| 决策与改写 | `REWRITING` | 链接改写中 | 否 |
| 审查 | `AWAITING_CONFIRM` | 待审查、健康校验与确认 | 否 |
| 确认清理 | `CLEANING` | 确认后选择删除旧附件，后台清理中 | 否 |
| 回滚 | `ROLLING_BACK` | 整任务回滚中（收敛、逆映射恢复） | 否 |
| 回滚 | `ROLLBACK_AWAITING_CONFLICT` | 回滚发现部分字段被外部修改，等待逐记录处置 | 否 |
| 回滚 | `ROLLBACK_AWAITING_CHOICE` | 回滚完成，等待选择已转存新附件去留 | 否 |
| 回滚 | `ROLLBACK_CLEANING` | 按选择删除已转存新附件中 | 否 |
| 终态 | `COMPLETED` / `ROLLED_BACK` / `CANCELLED` / `ABORTED` | 完成 / 已回滚 / 已取消 / 管理员强制终止 | 是 |

全局不变量（所有操作共同遵守）：

1. **单活动任务**：任一时刻只允许一个未收尾任务或终态遗留清理持有全局锁。新建任务与终态清理重试都先原子获取 `migration-lock`；终态任务（`COMPLETED` / `ROLLED_BACK` / `CANCELLED` / `ABORTED`）正常收尾时释放锁。
2. **转存门禁**：所有附件项必须为 `TRANSFERRED` 或 `ABANDONED` 才允许进入改写/确认；存在 `FAILED` 时进入 `PARTIALLY_FAILED`，不改写任何记录、不删除旧附件。
3. **零成功自动取消**：全部附件项均为 `ABANDONED` 且零 `TRANSFERRED` 时，任务自动进入 `CANCELLED`（无内容变更，旧附件保留）。
4. **旧附件保护**：用户明确选择“删除旧的附件”并完成确认流程之前，以及回滚全过程中，旧附件记录与源存储对象不被修改或删除。
5. **唯一新附件**：每个旧附件最多对应一个有效新附件；重试、中断恢复与收敛通过任务注解识别并处理残留。
6. **记录原子更新**：每条扩展记录的改写/回滚用一次乐观锁更新提交全部受影响字段，失败不产生半改写。
7. **处置无默认值**：改写决策、旧附件去留、新附件去留、冲突处置均须用户明确提交，未提交则任务停留在等待阶段且锁不释放。
8. **回滚不覆盖外部修改**：回滚以迁移后字段摘要（`afterHash`）为基线；字段被外部修改时进入 `ROLLBACK_CONFLICT` 交用户选择“覆盖/跳过”。
9. **取消不改内容**：取消仅限转存阶段（此时扩展记录尚未被改写），不修改任何非本插件自有的扩展记录、不删除旧附件。
10. **应急可终止**：管理员可对任意非终态任务强制终止为 `ABORTED`，但须二次确认与填写原因；强制终止不自动恢复记录或删除附件，遗留清理交由终态清理重试处理。

### 1.3 操作与阶段权限总表

| 操作 | 允许阶段 / 条件 |
|---|---|
| 查询策略、附件、附件分组、网速、预检、影响面、活动任务、任务只读查询 | 任意阶段（只读） |
| 回滚警告 | `RUNNING` / `PAUSED` / `PARTIALLY_FAILED` / `REWRITING` / `AWAITING_CONFIRM`，其他阶段 409 |
| 创建任务 | 无活动任务锁 |
| 暂停 | `RUNNING`；已 `pauseRequested=true` 时幂等返回 |
| 继续 | `PAUSED` |
| 重试 | 附件项：`RUNNING` / `PARTIALLY_FAILED`；改写项：`REWRITING` |
| 放弃 | `RUNNING` / `PAUSED` / `PARTIALLY_FAILED` |
| 取消 | `RUNNING` / `PAUSED` / `PARTIALLY_FAILED`，且提交新附件去留选择 |
| 改写决策 | `AWAITING_REWRITE_DECISION` |
| 排除改写项 | `REWRITING`，且改写项为 `FAILED` |
| 单记录回滚 | `AWAITING_CONFIRM`，且改写项为 `REWRITTEN` / `ROLLBACK_CONFLICT` |
| 冲突处置 | `ROLLBACK_AWAITING_CONFLICT`，或 `AWAITING_CONFIRM` 下单记录冲突 |
| 健康校验 / 确认 | `AWAITING_CONFIRM` |
| 整任务回滚 | `RUNNING` / `PAUSED` / `PARTIALLY_FAILED` / `REWRITING` / `AWAITING_CONFIRM` |
| 回滚后新附件处置 | `ROLLBACK_AWAITING_CHOICE` |
| 终态清理重试 | 终态且存在可重试清理项，且未持有活动任务锁 |
| 强制兜底清理 | 终态，指定清理项处于对应失败状态（或记录卡在删除中） |
| 强制终止 | 任意非终态 |

### 1.4 通用处理约定

- **乐观锁**：扩展记录更新均基于读取到的 `metadata.version`，冲突时重新读取并按需重试。通用扩展更新（任务/附件项状态与计数、锁心跳等，`ExtensionOps.update`）与台账追加最多 5 次尝试（首次 + 4 次重试）；删除类操作（清理删除附件、强制兜底删除记录、锁释放）最多 3 次尝试；改写记录与回滚记录最多 3 次尝试（首次 + 2 次冲突重算）。状态更新回调内先校验前置状态，竞争失败时返回当前状态或 409。
- **幂等**：后台驱动（转存、改写、取消收敛、回滚、清理、清理重试）每次只处理当前阶段的待办项；同一驱动在进程内以任务名去重：转存、改写、取消收敛、回滚驱动重复启动仅置“重跑”标记，清理（`CleaningRunner`）与终态清理重试（`CleanupRetryRunner`）驱动重复启动直接返回；崩溃恢复可安全重跑。
- **只读接口不写入、不触发恢复**：查询类接口与 启动/巡检 恢复完全分离；查询只读取扩展存储与内存态。
- **操作者与审计**：写操作从请求主体取操作者（缺省 `system`），持久化到任务/项字段：`createdBy`、`pausedBy/pausedAt`、`rewriteDecidedBy/At`、`confirmedBy/At`、`cancelledBy/At/cancelledFromPhase`、`rollbackStartedBy/At`、`rollbackDispositionBy/At`、`abortedBy/At/abortReason/abortedFromPhase`、`abandonedBy/At`、`forceFinalizedBy/At`、`forceFinalizeReason/forceFinalizeTarget`。
- **错误约定**：业务错误统一为 `code` + 中文 `message` + 结构化 `details`；未知错误返回 500 与 traceId。错误码见各操作说明中的 `code` 定义。

---

## 2. 跨操作公共业务规则

### 2.1 选择解析（预检、影响面、创建任务共用）

`MigrationSelectionService` 对 `sourcePolicyName`、`targetPolicyName`、`attachmentNames` 统一校验：

1. 源/目标策略名非空、不相等；`attachmentNames` 非空、不含空串、去重保序。
2. 解析源/目标策略及其 ConfigMap；任一策略不存在返回 404 `migration.policy.notFound`。
3. 逐个读取附件；不存在返回 404 `migration.attachment.notFound`；必须属于源策略且不在删除中（`deletionTimestamp != null`），否则返回 422 `migration.request.attachmentNotInSourcePolicy`（`reason` 为 `not_in_source_policy` / `terminating` / 两者兼有时的 `not_in_source_policy_and_terminating`）。
4. 读取站点外网 origin、全部附件、血统台账，为所选旧附件构建 URL 目录：
   - 自有 URL = 永久链接（优先 `storage.halo.run/uri` 注解中的编码路径，其次 `status.permalink`，缺失时只读调用 handler 计算）+ 全部缩略图 URL。
   - **历史别名**：沿台账世代链向上遍历，祖先世代对应的旧附件记录已缺失或处于删除中时，把该世代的源永久链接与源缩略图并入有效 URL；同血统仍存活但未被选中的附件**不参与**映射与改写。
5. 映射冲突检测：把每条有效旧 URL 规范化为“小写 scheme/host、去默认端口、相对路径按站点 origin 补全、保留 path/query/fragment”，若同一规范 URL 属于多个不同血统的所选附件，返回 409 `migration.mapping.conflict`（`oldUrl` + `attachmentNames`）；同血统附件共享历史别名不算冲突。

### 2.2 目标策略兼容性判定

- **配置解析**（`PolicyConfigParser`）：`configMapName` 为空、ConfigMap 不存在、`data["default"]` 为空或不是合法 JSON 对象 → 配置无效。有效时解析：
  - 大小上限：`maxFileSize`（整数/小数/带单位字符串 B、KB/MB/GB/TB，1024 进制）或 `maxFileSizeMb`（数值或数字字符串 × 1048576）；
  - 类型白名单：`allowedFileTypes`（数组或逗号分隔字符串，识别 `ALL/IMAGE/SVG/AUDIO/VIDEO/ARCHIVE/DOCUMENT`，按 Halo `FileCategoryMatcher` 匹配）；
  - 扩展名白名单：`extensions` / `allowedExtensions` / `allowedFileExtensions` 首个非空项，统一小写并补前导点。
  - 未识别字段忽略；字段格式错误记为无限制。
- **策略摘要**（`PolicyService`）：`validatorSource`：配置无效 → `NONE`；模板为 `local` → `LOCAL_VALIDATOR`；其他有可识别限制 → `INFERRED`；否则 `NONE`。`hasRestrictions`：配置有效且（本地模板恒为 `true`，因本地 handler 固定有 255 字节上传文件名校验；或其他策略有可识别限制）。
- **逐附件判定**（`PolicyCompatibilityService`）：配置无效 → 所有附件返回 `POLICY_CONFIG_INVALID`；本地模板走 `LocalPolicyValidator`（通用约束 + 清洗后上传文件名 UTF-8 字节数 >255 → `FILENAME_TOO_LONG`）；其他策略走首个支持该策略的 `StoragePolicyValidator`，否则按通用约束（`ConstraintChecks`）：
  - 大小 > 上限 → `FILE_TOO_LARGE`；
  - 媒体类型（缺失时按文件名推断，再缺省 `application/octet-stream`）不匹配任一类别 → `TYPE_NOT_ALLOWED`；
  - 扩展名不在白名单（按清洗后上传文件名取扩展名，回退显示名）→ `TYPE_NOT_ALLOWED`。
- 判定仅基于附件元数据近似推断，不做试探上传；运行时实际失败由转存失败流程兜底。

### 2.3 URL 映射、匹配与改写规则

- **模式构造**（`UrlPatternBuilder`）：旧 URL 为纯字面量，不生成动态正则、不做跨协议归一化。每个旧 URL 生成多种“表面形式”：规范绝对 URL、原始字符串、同站点 origin 的相对路径（path + query）、单层 RFC 3986 百分号编码、HTML 转义、HTML 斜杠实体（`&#x2F;` / `&#47;`）、JSON 转义斜杠（`\/`）。
- **匹配**（`UrlMatcher` / `UrlReplacer`）：字典树单遍扫描，同一位置取最长匹配；匹配前后不得紧邻边界字符（字母、数字、`._~%/-`）；匹配后从匹配末尾继续扫描，已写入的新 URL 不会被再次匹配（无链式替换）。命中时按原编码形式回写新 URL；新 URL 自带查询串/片段时与紧随其后的 `?`/`#` 后缀结构化合并，避免出现重复分隔符。
- **映射构建**（`RewriteMappingBuilder`，改写阶段冻结到任务 `status.rewriteMapping`）：
  - 只纳入 `TRANSFERRED` 且记录了新永久链接的附件项；
  - 旧永久链接 → 新永久链接；旧缩略图 → 同名尺寸的新缩略图，缺失则退回新永久链接；
  - 历史别名（已删除祖先的源 URL）→ 当前新 URL；历史别名的缩略图同样按“同名尺寸新缩略图，缺失退回新永久链接”映射；
  - 旧、新 URL 相同（含规范化后相同）的条目不写入；
  - 同一规范化旧 URL 映射到多个不同新 URL 且涉及不同血统 → 映射冲突（不写任何记录）；同血统重复时按附件名、新 URL 规范值字典序确定性取舍；
  - 同时导出“旧附件名 → 新附件名”重命名表，供按附件名引用附件的位置（如 `User` 的两个头像附件名注解）使用。
- **字段改写**（`RecordContentScanner` / `RecordContentRewriter`）：
  - 遍历全部可改写字符串值；跳过根键 `apiVersion`/`kind` 与 `metadata` 下的 `name`/`generateName`/`creationTimestamp`/`deletionTimestamp`/`version`/`finalizers`/`ownerReferences`；不改写对象键名；
  - 看起来是 JSON 对象/数组的字符串递归解析并按结构改写（最大嵌套深度 8），重新序列化为合法 JSON；
  - `Snapshot`（`content.halo.run/v1alpha1`）的 `spec.rawPatch`/`spec.contentPatch`：无 `content.halo.run/keep-raw=true` 注解且内容是对象数组、且每个元素的 `source`/`target` 缺失或为 `null` 或为不含 `lines` 的对象（或 `lines` 为字符串数组）时，视为行级 diff 数组，仅遍历每项的 `source.lines` 与 `target.lines` 逐行替换并保持结构/位置字段不变（数组内其他字段中的 URL 不在改写范围）；否则按纯文本替换；
  - `User` 记录的 `metadata.annotations` 中头像附件名注解（见 `AvatarReferences`）按重命名表替换为对应新附件名；
  - 改写字段记录 JSON Pointer 路径、替换次数、涉及的旧附件名、替换前后 SHA-256 摘要；字段原文不落盘、不写日志。

### 2.4 记录扫描范围与字段范围

- 遍历 `SchemeManager` 中**全部已注册模型**，不分发布状态、回收站、草稿、历史快照、评论、菜单、主题/插件设置或第三方插件模型；按 group/version/kind 排序、模型内按 `metadata.name` 排序，并发 8 读取。
- 排除整类模型：`Attachment`（`storage.halo.run/v1alpha1`）、`Secret`（group 为空、`v1alpha1`）、本插件自有组 `storage-migrator.litx.cn` 下全部扩展；排除具体记录：插件设置 ConfigMap `storage-migrator-config`。
- 通过公开 API 读不到的数据（未注册孤儿扩展、磁盘主题模板、外站嵌入、外部搜索索引）不在扫描与改写范围。
- 读取单条失败记为错误结果并继续；影响面预检中若全部记录均读取失败且无命中则返回 500，提示重试。

### 2.5 新附件创建与验收规则

- **上传文件名**（`UploadFileNames.sanitize`）：取 basename（兼容 `/` 与 `\`）、去控制字符与 NUL、把 `..` 替换为 `_`、把 `\ / : * ? " < > | # %` 替换为 `_`、去首尾空白；清洗后为空或仅由 `.`/`_` 组成时回退 `attachment-<清洗后的旧附件名>`（旧附件名清洗后为空时用 `attachment-file`），并按媒体类型补扩展名。
- **上传调用**：通过 Halo `AttachmentService.upload(username, targetPolicy, group, filePart, beforeCreate)`；`username` 取旧附件 `ownerName`，缺省取任务 `createdBy`；`group` 取旧附件 `groupName`，目标分组不存在时回退空分组；源字节流先按进度计数与限速流式写入临时文件，再以可重复读取的 `FilePart` 上传（兼容 Halo handler 多次订阅），结束后删除临时文件。
- **新附件属性**：显示名默认继承旧附件（仅当目标 handler 按命名规则实际改名——其 `displayName` 非空且不等于上传文件名——才保留 handler 生成值）；继承标签；写入注解 `storage-migrator.litx.cn/migrated-from`（旧附件名）、`storage-migrator.litx.cn/lineage`（血统，默认旧附件名）、`storage-migrator.litx.cn/migration-job`（任务名）。
- **新链接校验**（`VerifyClassifier`）：对新永久链接做 HEAD（405/501 回退 Range GET；HEAD 返回 2xx 但缺少 `Content-Type` 或 `Content-Length` 时也回退 Range GET 补取头部；总超时 30 秒）：
  - `REACHABLE` 时：期望大小已知且响应 `Content-Length` 不同 → 明确失败 `length_mismatch`；响应内容类型与源媒体类型不兼容（去参数小写；`image/jpeg↔image/jpg`、`audio/mpeg↔audio/mp3`、`image/png↔image/x-png` 视为别名；响应侧为通用二进制类型 `application/octet-stream` 或 `binary/octet-stream` 视为兼容；任一侧缺失视为兼容）→ 明确失败 `content_type_mismatch`；否则 `VERIFIED`；
  - `UNREACHABLE`（含 404/410、DNS 解析失败、地址被安全策略拒绝、非法 URL）→ 明确失败；
  - 其余（401/403/429/5xx、超时、TLS 等）→ `UNVERIFIABLE`（允许成功，校验状态记 `UNVERIFIABLE` 与原因）。
- **永久链接解析**：优先 `storage.halo.run/uri` 注解中的网页路径（规范化百分号编码），其次 `status.permalink`；新附件上传后轮询其 `status.permalink` 最长 30 秒（每 500ms），仍未生成则调用 handler 的 `getPermalink/getThumbnailLinks` 并再等 2 秒由协调器落盘，取计算值兜底。
- **URL 历史台账**（`UrlLedgerService`）：以血统名为台账名，追加世代节点（任务、旧附件名、旧永久链接/缩略图、新附件名、新策略、源策略、目标存储位置注解、新永久链接/缩略图、创建时间）；同一任务 + 同一旧附件的槽位幂等：新附件名相同则保持，不同则替换为最新世代（重试只保留一个节点）。`revokeJobGenerations` 将该任务所有世代标记 `revoked=true` + `revokedAt`，节点不删除。

### 2.6 附件删除、共享对象与清理结果

- **删除新附件**（`cleanupNewAttachment` / `cleanupNewAttachmentChecked`，两者行为一致，均先执行共享对象检查）：附件名空 → `NONE`；记录不存在 → `CLEANED`；共享对象 → `RETAINED_SHARED_OBJECT`；共享索引加载/列举失败、无法确认是否共享 → 保留附件，返回 `FAILED` + `shared_object_check_failed`（常量 `SHARED_OBJECT_CHECK_FAILED` 的实际取值；失败结果不降级为空索引，本轮缓存失败后同样保留）。随后 `cleanupExisting`：
  1. 目标策略可用性（Policy 存在、`configMapName` 与 `templateName` 非空、ConfigMap 存在、至少存在一个 `AttachmentHandler`）不满足 → 不发起删除，返回 `FAILED` + `TARGET_POLICY_MISSING`（避免 Halo 协调器吞掉错误后只删记录留存储对象）；
  2. 等待 `attachment-manager` finalizer 最长 30 秒；等待期间记录消失 → `CLEANED`；超时仍无 finalizer → 先尽力调用 `AttachmentService.delete`（handler 删除对象），再删记录；有 finalizer → 直接删记录；
  3. 等待记录消失最长 30 秒（每 500ms）；失败/超时 → `FAILED`（`delete_failed: ...` / `delete_timeout`），记录缺席始终归一为 `CLEANED`。
- **删除旧附件**（`cleanupOldAttachmentChecked`，用于确认清理与重试）：旧附件名空或记录不存在 → `DELETED`；共享对象 → `RETAINED_SHARED_OBJECT`；源策略不可用 → `CLEANUP_FAILED` + `OLD_POLICY_MISSING`（不发起删除）；否则同上执行删除，成功 → `DELETED`，失败 → `CLEANUP_FAILED` + 错误。是否被引用由调用方在删除前扫描判断，被引用则 `RETAINED_REFERENCED`。
- **共享存储对象判定**（`SharedStorageObjectMatcher`）：仅比较同一策略、同一模板下的显式存储位置注解：
  - 复合键 `bucket+key`、`container+blob`：两侧键齐全且全部相等 → 共享；
  - 单键 `storage.halo.run/local-relative-path`、`storage.halo.run/uri`、`storage.halo.run/external-link`、`file-id`、`object-name`、`key`、`path`：两侧均非空且相等 → 共享；`key` 在任一侧存在非空 `bucket` 配对时不单独比较；
  - 无可用位置信息 → 不同对象。业务注解、插件注解不参与。
- **删除中的附件**：新建任务/预检选择排除处于删除中的附件；任务详情与恢复逻辑对 `Terminating` 记录按缺失处理。

### 2.7 安全出站请求规则

所有服务端出站请求（读取源文件、可达性探测、新链接校验）统一经 `SafeAttachmentHttpClient`：

- 仅允许 `http/https`，拒绝带 userinfo 的 URL、非法或空 URL；
- 每一跳先做 DNS 解析并对解析结果逐个校验，实际连接使用校验过的地址（防 DNS rebinding）：拒绝回环、私网、链路本地（含云元数据）、未指定、组播、广播、IPv4 映射/兼容 IPv6、CGNAT、This-network；站点自身外网 origin（scheme+host+port 完全一致）作为受信例外允许访问本地/私网地址，重定向离开该 origin 后恢复严格校验；
- 最多 3 次重定向且逐跳重新校验，拒绝带 userinfo 的重定向目标；
- 连接超时 5 秒、响应头超时 10 秒；校验（`checkLink`）总超时 30 秒，探测（`probe`）默认总超时 10 秒，兼容性预检显式使用 8 秒（405/501 回退 GET 时重新计算超时，整次探测最长约两倍）；流式下载额外限制最大字节数（`max(目标策略大小上限, 旧附件大小) + max(1MB, 基准/100)`，均未知时 10GB）、15 秒读空闲超时与最长 24 小时总时长；响应体超限或取消时立即释放连接；
- 探测/校验仅读响应头（HEAD，405/501 时用 `Range: bytes=0-1023` GET；校验在 HEAD 返回 2xx 但缺少 `Content-Type` 或 `Content-Length` 时也会回退 Range GET），不读取正文内容。

### 2.8 管理员应急操作前置校验

以下操作除管理员权限外，在需要时请求体必须 `confirm=true` 且提供非空 `reason`，否则 422（`migration.job.confirmRequired` / `migration.job.reasonRequired`）；其中 `cleanup-retry`、`force-abort` 请求体缺失时先返回 400 `migration.request.invalid`：

- `cleanup-retry` 且 `includeRetainedReferenced=true`（重新扫描并清理“因被引用保留”项）：需 `confirm`/`reason`；仅记录应用日志与临时锁 `createdBy`，不持久化到任务/附件项审计字段。`includeRetainedReferenced` 为 `false` 或缺省时只做常规清理重试，不要求 `confirm`/`reason`；
- `force-finalize`（强制兜底删除单个清理项对应附件记录）：另需请求体 `target` 为 `OLD_ATTACHMENT`/`NEW_ATTACHMENT`（否则 400），附件项须属于该任务、附件记录存在，且对应清理状态处于失败态或记录处于删除中（否则 409）；
- `force-abort`（强制终止任意非终态任务）。

---

## 3. 查询类操作

> 所有查询均只读，不写扩展、不占锁、不触发恢复；分页参数为 `page`（默认 1）、`size`（默认 10，上限 100，`GET /attachments` 上限 200），除 `GET /attachments` 外 `page=0` 返回全部（忽略 `size`）；`GET /attachments` 必须从 1 开始分页（`page=0` 返回 400 `migration.request.invalid`）；负数、非整数或越界参数返回 400 `migration.request.invalid`。

### 3.1 查询存储策略列表 `GET /policies`

1. 列出全部 `Policy`，逐个解析其 `configMapName` 指向的 `ConfigMap`（不存在按无配置处理）。
2. 按 2.2 解析限制约束并生成脱敏摘要：名称、显示名、模板名、ConfigMap 名、校验来源 `validatorSource`、是否有约束 `hasRestrictions`、约束副本（`maxFileSize`、`allowedFileTypes`、`extensions`）。
3. 按策略名升序返回，不返回原始配置 JSON 与密钥。

### 3.2 查询附件列表 `GET /attachments`

1. 参数校验：`policy` 必填（缺失 400）；`status` 仅接受 `all`/`unfinished`/`migrated`/`not_migrated`/`in_progress`/`failed`，空或 `all` 表示不过滤，其他 400。
2. 解析策略（不存在 404）；列出该策略全部附件，排除处于删除中的记录。
3. 内存过滤：关键字匹配 `metadata.name` 或 `displayName`（忽略大小写）；媒体类型支持 `image`/`video`/`audio`（含 `image/*` 等前缀匹配）、`file`（非图片/视频/音频）与精确类型（其他 `type/*` 通配不生效）；分组支持分组名匹配或 `__ungrouped__`（无分组）。
4. 迁移状态计算（`AttachmentMigrationStatusService`）：
   - 先取该附件最新一条附件项（按创建时间、名称排序）及其任务阶段；
   - 最新项处于 `PENDING`/`UPLOADING`/`UPLOADED`/`VERIFYING` 且所属任务未终态 → `IN_PROGRESS`；
   - 血统台账中存在未 `revoked` 的世代，其源附件名或新附件名等于该附件 → `MIGRATED`；
   - 最新项为 `FAILED`/`ABANDONED` → `FAILED`；否则 `NOT_MIGRATED`。
   - 附件项/任务阶段快照按源策略缓存 2 秒；经 Console API 的写接口完成后立即失效该缓存（后台驱动写入不主动失效，等待 2 秒 TTL 过期）。
5. 未指定状态过滤时：先分页，再仅对当前页计算状态与血统概览；指定状态过滤时：先对全部过滤结果计算状态并按状态筛选，再分页，计算当前页血统概览。
6. 引用统计（`ReferenceStatsService`）：不随附件列表同步计算；由 `POST /attachments/-/reference-stats`（见 3.12）按需计算，按附件有效 URL（自有 + 历史别名）扫描全部非排除记录，统计引用该附件的不同记录数与按模型分布；结果按 URL 映射签名缓存 10 分钟（`ReferenceStatsService.CACHE_TTL`）；请求可传 `refresh=true` 跳过缓存重新计算。
7. 血统概览：血统标识、同血统仍存活附件名、最新任务名（来自台账）；每个附件返回 `AttachmentSummary`（含永久链接、缩略图、标签、创建时间、`migrationState`、`migrationStatus`；`referenceStats` 缺省为空，由前端按需调用引用统计接口补充）。

### 3.3 查询附件分组 `GET /attachment-groups`

列出全部 `Group`，过滤掉带隐藏标签的分组，显示名缺省用 `metadata.name`，按显示名忽略大小写排序。

### 3.4 查询主机网络速度 `GET /network-speed`

1. 通过 OSHI 读取非回环、已启用网卡的累计收发字节；所有平台均按 MAC 去重以合并同一物理适配器的多个过滤层接口（MAC 为空或全零时按接口索引+名称去重）。
2. 首次调用只建立基线，返回上下行 0；距上次采样不足 250ms 直接返回上次快照；否则按各接口非负增量之和除以经过时间（纳秒）计算上行（发送）/下行（接收）字节每秒。
3. 采样异常时返回 `available=false`、速率 0，并重置基线；该方法独立于具体任务，仅由前端在 `RUNNING`/`PAUSED` 阶段每秒轮询（`PARTIALLY_FAILED`、`CANCELLING`/`CANCEL_CLEANING` 等不轮询）。

### 3.5 查询任务列表 `GET /jobs`

1. 列出全部任务，按创建时间倒序、名称升序排序后分页。
2. 每个任务统计附件项数量、成功/失败/放弃计数、总字节/已转存字节：带派生字段标记（`derivedSchemaVersion`）且非 `ABORTED` 的任务直接读取任务持久化状态中的计数字段（这些字段在转存批次收尾、控制操作与清理结束时刷新），仅旧数据缺少派生字段或 `ABORTED` 任务才列举附件项实时重算；改写计数取任务持久化状态。
3. 计算 `hasPendingCleanup`（终态可重试清理标记）与 `hasRetainedReferenced`；对 `ABORTED` 任务额外扫描目标策略中带本任务注解且不属于已转存新附件的残留（`abortedAnnotatedResidue`）计入待清理标记。
4. 汇总字段含源/目标策略、改写决策、暂停请求、处置选择、创建人、各时间点。

### 3.6 查询任务详情 `GET /jobs/{name}`

1. `includeLists=true`（默认）为完整详情：读取任务、全部附件项、全部改写项、当前全局锁。仅当 `includeLists` 的值为 `false`（忽略大小写与首尾空白）时才启用轻量详情，其他任意值均按默认完整详情处理。
2. 组装汇总（同上），并按当前数据重算：改写项总数、已改写数、失败数、回滚冲突数、已排除数、进行中附件项数、旧附件清理状态分布、新附件清理状态分布（已转存项全部计数，另计入失败/放弃项中仍可重试或保留引用的新附件清理状态）。
3. 补充：改写决策人与时间、策略复检结果、目标策略快照、暂停/确认/回滚/取消/终止审计字段、错误信息、`lastHealthCheck`、`options.rewriteReferences`（由决策派生）。
4. 完整详情计算“同血统仍存活但未选中”的附件列表（读取全部附件，失败时返回空列表，不阻塞详情）。
5. 若当前全局锁由本任务持有，返回 `activeLock`。
6. `includeLists=false`（查询参数）为轻量详情：不列附件项/改写项、不读取全部附件，以任务持久化状态中的派生计数与清理分布为基础；`RUNNING`/`PAUSED` 且本进程存在内存进度采集器时，转存项计数（成功/失败/放弃/进行中）与总字节/已转字节取实时快照；旧数据缺少派生字段或 `ABORTED` 任务时仅重新读取附件项/改写项重算计数，仍返回轻量结构；`items`、`rewriteItems` 与 `sameLineageLiveAttachments` 返回空数组，同血统附件可通过 `GET /jobs/{name}/same-lineage-attachments`（见 3.13）读取（当前前端未调用）；前端改用分页子资源读取列表。
7. 重试、放弃、确认、终止、回滚冲突处置、强制兜底清理、终态清理重试等状态变更在返回轻量详情前会先刷新持久化派生计数，保证响应与后续轮询一致；暂停、取消、整任务回滚启动与回滚处置 `KEEP_NEW` 分支返回前不额外刷新，计数由后续驱动或下一次详情读取刷新。

### 3.7 查询附件项列表 `GET /jobs/{name}/items`

可选 `state` 过滤 `UploadState`（非法 400，先于任务存在性校验）；任务不存在 404；按任务 `spec.attachmentNames` 选择顺序、再按项名称排序后分页，返回项详情（源快照、上传状态与字节、新旧附件信息、校验结果、源检查、清理状态与错误、放弃/强制清理审计字段）。

### 3.8 查询改写项列表 `GET /jobs/{name}/rewrite-items`

可选 `state` 过滤 `RewriteItemState`（非法 400，先于任务存在性校验）；任务不存在 404；按扩展名排序后分页，返回记录定位（group/version/kind/name）、显示标签、页面地址、受影响旧附件、状态、替换次数、记录版本、错误、字段视图（路径/次数/附件名/前后摘要）与冲突详情。

### 3.9 查询转存实时进度 `GET /jobs/{name}/progress`

1. 任务不存在 404。
2. 仅当阶段为 `RUNNING`/`PAUSED` 且本进程存在该任务的内存进度采集器时，返回实时快照（`available=true`）：
   - 项计数（总/完成/成功/失败/放弃/进行中）、字节总量与已读字节、按字节或按项计算的百分比；
   - 进行中项列表（状态、字节、速度、百分比）；
   - 速度：每项按 500ms×4 桶（约 2 秒窗口）滑动计算，聚合速度为各进行中项速度之和；`PAUSED` 时速度、单/聚合速度均归零，`pauseRequested=true` 时携带该标记；
   - 已知总字节且未暂停且速度>0 时给出 ETA。
3. 否则由持久化附件项构建降级快照（`available=false`）：只统计成功/失败/放弃与已持久化字节，进行中项不计数，速度 0；总字节未知时按项数计算百分比。

### 3.10 查询活动任务 `GET /active-job`

1. 读取全局锁；不存在锁返回 `active=false`。
2. 存在锁时返回锁信息（任务名、用途、创建人、时间、心跳）；若锁关联的任务存在，则附带该任务摘要（含标注残留计算）；任务缺失时摘要为 `null`。

### 3.11 查询回滚警告 `GET /jobs/{name}/rollback-warnings`

1. 仅允许 `RUNNING`/`PAUSED`/`PARTIALLY_FAILED`/`REWRITING`/`AWAITING_CONFIRM`，其他阶段 409。
2. 对每个 `TRANSFERRED` 附件项，读取旧附件并与任务创建时固化的关键字段快照比较（`policyName`、`displayName`、`permalink`、`thumbnails`、`mediaType`、`size`；标签/所有者/分组不参与变更判定）：
   - 快照缺失或旧附件记录不存在/删除中 → `MISSING`；
   - 存在字段差异 → `CHANGED` + 变更字段列表；
   - 否则 `OK`。
3. 返回检查时间、所有项的检查结果与非 `OK` 警告列表；纯只读，不写任务状态。

### 3.12 查询附件引用统计 `POST /attachments/-/reference-stats`

1. 请求体必填（缺失返回 400 `migration.request.invalid`）；`attachmentNames` 为附件名列表；去空去重后超过 `ReferenceStatsService.MAX_ATTACHMENT_NAMES`（10000）个返回 400 `migration.request.invalid`（不截断），空列表或 `attachmentNames=null` 返回空映射；`refresh=true` 时跳过缓存重新计算。
2. 读取对应附件并按有效 URL（自有 + 历史别名）扫描全部公开 API 可读的非排除记录，返回 `附件名 -> { referencedRecordCount, byModel[] }`；不存在的附件不返回。
3. 结果按 URL 映射签名缓存 10 分钟（`ReferenceStatsService.CACHE_TTL`），`refresh=true` 时强制重算并更新缓存。

### 3.13 查询任务同血统存活附件 `GET /jobs/{name}/same-lineage-attachments`

1. 任务不存在 404。
2. 读取任务全部附件项，基于所选附件与全部附件计算血统目录，返回“同血统仍存活但未被选中”的附件列表（附件名、血统标识、策略名、永久链接、原因）；读取全部附件失败时返回空列表。

### 3.14 分批预检与影响面分析 `selections` / `analyses`（控制台新建向导使用）

控制台向导按批次提交附件名并异步执行兼容性预检与影响面扫描，数据以文件形式保存在 Halo 工作目录 `${halo.work-dir}/storage-migrator/analyses`（不写入 Halo 数据库，见 PRIVACY.md）；单个选择快照与结果不驻留内存，可分页读取。

**选择快照**

- `POST /selections`：请求体必填，`sourcePolicyName`/`targetPolicyName` 非空且不相等（否则 400 `migration.request.invalid`）；创建空选择快照（名称 `selection-<随机>`），记录创建者与时间，返回 `id`、`sourcePolicyName`、`targetPolicyName`、`total`、`partCount`、`finalized`、`createdAt`。
- `POST /selections/{name}/names`：请求体 `names` 必填且非空；单次最多 500 个（超出 400 `must_contain_at_most_500_items`），不允许空串（400 `contains_blank`）；已 `finalized` 返回 400 `already_finalized`；名称不存在 404 `migration.selection.notFound`，非法名称 400；重复名称忽略（按请求幂等追加），返回更新后的快照视图。
- `POST /selections/{name}/finalize`：冻结选择快照；空选择（`total=0`）返回 400 `must_not_be_empty`；不存在 404；冻结后不可再追加名称。
- `GET /selections/{name}`：读取选择快照进度与总数。

**分析任务**

- `POST /analyses`：请求体必填，`type` 必须为 `PRECHECK` 或 `PREVIEW`（不区分大小写，否则 400）；`selectionId` 必填且对应选择快照已 `finalized`（否则 400；不存在 404 `migration.selection.notFound`）；`PREVIEW` 要求选择非空（400）；创建 `PENDING` 任务（名称 `analysis-<随机>`），记录创建者与时间并立即返回，由后台 worker 异步执行；`PRECHECK` 额外创建一个空选择快照（`compatibleSelectionId`），用于收集兼容附件名，完成后冻结。
- `GET /analyses/{name}`：读取任务状态（`PENDING`/`RUNNING`/`FINALIZING`/`COMPLETED`/`FAILED`/`CANCELLED`）、类型、进度 `processed`/`total`、`attempts`、`error` 与各结果分页信息（`precheck`、`records`、`impacts`、`errors` 各自的 `pageCount`/`total`）。
- `POST /analyses/{name}/cancel`：任务已完成返回 400 `already_completed`；置 `CANCELLED`（worker 在每次提交批次结果前检查取消标记，不再提交后续结果）。
- `POST /analyses/{name}/retry`：仅 `FAILED` 任务可重试（否则 400 `not_failed`）；置回 `PENDING` 并清空错误，重试失败批次（`PREVIEW` 重新执行时清空旧结果）。
- 后台 worker 每 250ms 取一个活动任务处理：`PRECHECK` 每批 20 个附件名（单批超时 45 秒），每批生成一页结果（逐项 `PrecheckItem`、源链接警告、目标策略摘要）；`PREVIEW` 对完整选择执行一次整站扫描（总预算 10 分钟，记录扫描超时 120 秒），合并命中记录；任务失败时置 `FAILED`、`attempts+1` 并记录错误消息。

**结果分页**（`page` 默认 1，必须 ≥1，否则 400 `must_be_positive`；超界取最后一页；类型不匹配返回 400 `has_different_type`）

- `GET /analyses/{name}/precheck`（每页 20）：`items`、`warnings`、`targetPolicy`、`complete`，完成后附带 `summaryCompatible`/`summaryIncompatible`。
- `GET /analyses/{name}/records`（每页 50）：影响面命中记录（分页合并结果，字段路径、涉及附件名与替换次数）。
- `GET /analyses/{name}/impacts`（每页 50）：每个所选附件的引用记录数、按模型分布 `byModel` 与 `unreferenced`。
- `GET /analyses/{name}/errors`（每页 50）：引用扫描读取失败列表（按记录定位去重）。
- `GET /analyses/{name}/summary`：仅 `PREVIEW` 且 `COMPLETED` 时返回（否则 400 `is_not_complete`），含 `summary`（命中记录数、按模型分布、总替换次数）、`sameLineage`（同血统存活未选附件）与 `errorCount`。

**保留期限**：worker 每 10 分钟清理一次，终态（`COMPLETED`/`CANCELLED`/`FAILED`）分析任务在最后更新 24 小时后删除整个任务目录，未被任何分析任务引用的选择快照在 24 小时后删除；未终态任务与其引用的选择不受清理影响。

---

## 4. 预检操作

### 4.1 兼容性预检 `POST /precheck`

1. 请求体必填；`attachmentNames` 数量（去重前）超过 `PrecheckService.MAX_BATCH_SIZE`（25）返回 400 `migration.request.invalid`；按 2.1 解析并校验选择（源/目标策略不同、附件存在且属源策略、非删除中、无映射冲突）。控制台向导使用分批分析接口（见 3.14）。
2. 对每个所选附件执行 2.2 兼容性判定，生成 `COMPATIBLE`/`INCOMPATIBLE` 及逐项原因列表；汇总兼容/不兼容数量。
3. 并发（6）做旧附件源链接可达性探测：
   - 解析旧附件绝对 URL（永久链接 + 站点外网 origin），无法解析或不存外网地址 → `SOURCE_UNRESOLVED` 警告；
   - `SafeAttachmentHttpClient.probe`（8 秒总超时；405/501 回退 GET 时重新计时）结果不是可达（含 404/410、被安全策略拒绝、DNS 失败、超时、401/403/5xx 等不可验证情形）→ `SOURCE_UNREACHABLE` 警告；2xx 可达不产生警告。
   - 警告不阻止创建，仅提示“转存可能失败”。
4. 返回检查时间、目标策略摘要、逐项结果、警告与汇总；全程只读，不创建任何记录。

### 4.2 影响面预检 `POST /preview`

1. 请求体必填；`attachmentNames` 数量（去重前）超过 `PreviewService.MAX_BATCH_SIZE`（25）返回 400 `migration.request.invalid`；`options.rewriteReferences` 缺省按 `true` 处理（影响面主要展示改写范围）。控制台向导使用分批分析接口（见 3.14）。
2. 按 2.1 解析选择（含映射冲突校验）。
3. 由所选附件有效 URL（含历史别名）构建匹配模式；无模式时不扫描记录，仍返回响应壳（零值汇总、空记录/错误列表，`attachments` 为每个所选附件生成零引用影响项，并返回同血统附件列表）。
4. 按 2.4 扫描全部非排除扩展记录（总超时 120 秒），得到命中记录及其字段命中（路径、涉及附件、替换次数）、读取失败记录、缺失记录。若存在读取尝试且全部失败、零命中 → 500 让客户端重试，避免误报“无影响”。
5. 汇总：
   - 命中记录数、按模型（group/version/kind）的记录数分布；开启改写时给出总替换次数，关闭时不返回替换次数且不返回字段明细；
   - 命中记录列表（按 group/version/kind/name 排序），开启改写时附带字段视图；
   - 每个所选旧附件的影响：被引用记录数、引用模型分布（`byModel`：各模型 group/version/kind 与记录数）、是否未被引用；未被引用附件在向导中可提示；
   - 同血统仍存活但未选中的附件列表（其 URL 不参与本次映射）；
   - 读取失败错误列表。
6. 全程只读，不占锁、不写入、不生成新 URL。

---

## 5. 任务创建与附件转存

### 5.1 创建任务 `POST /jobs`

1. **请求校验**：请求体必填；不允许在创建时提交 `oldAttachmentDisposition`、`newAttachmentDisposition`（顶层或 `options` 内）以及 `options.rewriteReferences`，出现即 400（`not_allowed_at_creation`）；这些选择分别在确认与转存完成后提交。
2. **选择解析**：按 2.1 校验源/目标策略与所选附件（含映射冲突）。
3. **兼容性校验**：对每个附件按 2.2 检查；存在任一不兼容原因则汇总所有失败项返回 422 `migration.precheck.incompatible`（逐项 `attachmentName/reasonCode/reason`），不占锁、不创建。
4. **获取全局锁**：以原子 `create` 创建固定名 `migration-lock`，`activeJobName=jobName`、`purpose=MIGRATION`、`createdBy=操作者`、创建/心跳时间。若已存在锁：读取持有者任务与阶段，返回 409 `migration.task.alreadyActive`（`details` 含 `purpose`，存在持有者任务时含 `activeJobName` 与 `phase`；锁无任务名时省略这两个键，任务缺失或阶段为空时省略 `phase`，值为 `null` 的字段不会出现在响应中）。
5. **读取目标 ConfigMap 版本**：`configMapName` 空或 ConfigMap 缺失返回 500；否则取 `metadata.version`（缺省 0）。
6. **创建任务记录**：
   - `spec`：源/目标策略名、`attachmentNames`（按提交顺序去重）、`options.rewriteReferences=null`、目标策略快照（ConfigMap 名、ConfigMap 版本、Policy 版本、约束副本）、`createdBy`；
   - `status`：`RUNNING`、附件数、总字节（各附件已知大小之和）、成功/失败/放弃数 0、改写计数 0、`policyRecheck=PENDING`、`pauseRequested=false`、开始时间与最近进度时间。
7. **创建附件项**：按选择顺序为每个旧附件创建一条：源策略、源快照（关键字段）、目标策略、`PENDING`、`targetCleanupState=NONE`、`oldAttachmentCleanupState=KEPT`、已传字节 0、已知大小；随后打开内存进度采集器并灌入这些项。
8. **启动后台转存**：调用转存调度器并立即返回任务详情（`includeLists=false`）。
9. **补偿**：获取锁之后任一步失败，删除已创建的附件项与任务、尽力释放锁，再把原错误返回。

### 5.2 转存调度（后台 `TransferRunner`）

1. **启动去重**：同一任务已有本地运行实例时仅置“重跑”标记，结束当前轮后再跑一轮。
2. **单轮处理**：
   - 读取任务；非 `RUNNING` 时（若不是 `PAUSED`）关闭进度采集并清理暂停协调状态，结束；
   - 列出附件项并打开进度采集器（已存在则复用并补齐缺失项）；执行目标策略复检（5.3）；读取插件设置（并发度、限速）；
   - 创建任务级聚合限速器（`JobRateLimiter`：各并发项共享一个令牌时间轴，每块按 `字节数/限速` 预留发送时隙）；
   - 循环调度待转项：每次重新读取任务确认仍为 `RUNNING` 且未请求暂停（持久化标记或进程内标记）；列出 `PENDING` 项；若本次待转项名称集合与上一轮相同则停止（防止无法离开 `PENDING` 的项导致死循环）；按并发度并行拉起：
     - 经停顿门禁原子检查暂停/停止标记并登记为“在途上传”（已在途或已请求暂停/停止则跳过），并在进度采集器标记项开始；
     - 调用单项转存流水线（5.4），结束后注销在途登记；
     - 整批并发项全部完成后刷新任务计数（从最新附件项重算成功/失败/放弃/字节，最多 5 次尝试）；单项异常仅记录日志不中断其它项。
   - 一轮排空后再次刷新计数并执行**收尾流转**（5.5）。
3. 转存期间每个并发批次结束后刷新计数（批次收尾时再次刷新）；进度采集器在离开转存阶段、进入终态或取消受理时关闭。

### 5.3 目标策略复检（`PolicyRecheckService`，转存前自动执行）

1. 仅对 `RUNNING` 任务执行。
2. 若任务 `status.policyRecheck` 已为非 `PENDING`（此前已完成复检，例如重启后重入）：不重复复检，仅按已记录的失败项标记 `PENDING` 项为 `FAILED`。
3. 否则比较当前目标策略与 ConfigMap 的 `metadata.version` 与任务创建时快照中的 `policyVersion`/`configMapVersion`：
   - 均存在且一致 → 持久化 `PASSED`（含当前版本与检查时间）。
   - 任一变化或对象缺失 → 重新解析最新策略并对每个附件重新做兼容性判定，汇总失败项（附件名 + `原因码: 原因`）：无失败 → `PASSED`，有失败 → `FAILED`。
4. 复检结果持久化为幂等标记（崩溃恢复可安全重跑），且把失败项对应的 `PENDING` 附件项标记 `FAILED`（带错误码与原因）；未变化时也会按已持久化的 `FAILED` 结果补齐标记。

### 5.4 单项转存流水线（`TransferItemProcessor`）

**阶段 A：认领**

- 乐观更新附件项：仅当仍为 `PENDING` 时置为 `UPLOADING`，冲突重试；非 `PENDING` 直接忽略。保证同一项最多被一个流水线上传。

**阶段 B：源附件快照与 URL 校验**

1. 重新读取旧附件，与任务固化快照比较关键字段：
   - 记录不存在或删除中 → 失败 `SOURCE_ATTACHMENT_MISSING`（“旧附件不存在或正在删除，请重新创建任务”），不做清理；
   - 关键字段变化（`policyName/displayName/permalink/thumbnails/mediaType/size`）→ 失败 `SOURCE_CHANGED`（“旧附件关键字段已变化，请重新创建任务”），不做清理。
2. 确定期望大小（源快照大小优先，否则当前附件大小）、期望媒体类型（快照 → 当前附件 → 按显示名推断）、血统标识（`lineage` 注解优先，否则旧附件名）。
3. 解析源永久链接并以站点外网地址补全为绝对 URL；无法解析（含未配置外网地址）→ 失败 `SOURCE_URL_UNRESOLVED`，不做清理。

**阶段 C：流式读取源文件**

1. 最大允许字节数 = `max(目标策略大小上限, 旧附件大小) + 容差 max(1MB, 基准/100)`；二者皆未知时上限 10GB。
2. 使用安全 HTTP 客户端 `openStream`（GET，最大字节保护、15 秒读空闲超时、24 小时总超时）打开源流，并挂接取消信号（任务取消/回滚/强制终止时中止上传）。
3. 读取失败按原因归类：取消中止、超出最大字节、读超时、地址被安全策略拒绝/URL 非法、通用读取失败；HTTP 非 2xx → `UPLOAD_FAILED`（“源文件读取失败（HTTP 状态）”）。此类失败不产生目标附件，不需要清理。
4. 成功后记录总字节（优先响应 `Content-Length`，否则快照大小），持久化源检查结果、`UPLOADING`、`totalBytes`、`bytesTransferred=0`，更新进度采集器。

**阶段 D：上传到目标策略**

1. 确定媒体类型（期望值优先，否则按文件名推断，无法解析用 `application/octet-stream`）、清洗上传文件名、操作者用户名（旧附件 `ownerName`，缺省任务 `createdBy`）。
2. 创建临时文件；源字节流在写入时同时计入实时进度、应用任务级限速与取消信号，一次性流式写入临时文件（非内存缓冲）；上传使用可重复读取的 `RepeatableFilePart`，临时文件在 finally 中删除。
3. 解析目标分组（目标不存在则回退空分组）；调用 `AttachmentService.upload`，并在创建前钩子中设置新附件属性（见 2.5：显示名/标签/来源、血统、任务注解）。
4. 上传失败（含取消中止、读取超时、handler 抛错）→ 失败 `UPLOAD_FAILED`，不清理（尚未记录新附件名；若 handler 产生带任务注解的残留，后续由孤儿恢复或清理重试识别处理）。
5. 上传成功但未返回附件名 → `UPLOAD_FAILED`；否则记录新附件名，置 `UPLOADED`，写入已传字节并更新进度。

**阶段 E：新链接就绪与校验**

1. 置 `VERIFYING`；轮询新附件 `status.permalink` 最长 30 秒（500ms 间隔），缺失时向 handler 计算链接并再等 2 秒。仍无有效永久链接 → 失败 `VERIFY_FAILED`（“新附件未生成有效链接”）并执行失败清理。
2. 对绝对化的新永久链接执行 2.5 的链接校验（HEAD/Range，比较长度与内容类型）：
   - `EXPLICIT_FAILURE` → 失败 `VERIFY_FAILED`（“新附件长度与源文件不一致”/“新附件内容类型与源文件不兼容”；其余原因中 `http_*` 前缀用“新附件链接不可访问（原因）”，`dns_failed`/`blocked_address`/`invalid_url` 等用“新附件链接校验失败（原因）”）并执行失败清理；
   - `VERIFIED` 或 `UNVERIFIABLE` 均继续成功流程（后者记录 `verifyStatus=UNVERIFIABLE` 与 `verifyError`）。

**阶段 F：写入 URL 历史台账并置成功**

1. 由本次转存构建台账世代节点（含目标存储位置注解，只收集显式的存储位置注解，不收集业务/插件注解），调用台账追加（按血统，同任务同旧附件槽位幂等）。台账写入失败 → 失败 `LEDGER_WRITE_FAILED`（“写入 URL 历史台账失败”）并执行失败清理。
2. 持久化附件项为 `TRANSFERRED`：新附件名、新永久链接、新缩略图、校验状态与错误、最终已传字节（优先实时计数，其次总字节）、清空错误；更新进度采集器为完成。
3. 后续由调度器刷新任务计数并触发门禁。

**失败清理分支**

- `failAndCleanup`：置 `FAILED` + 错误码/消息，清空校验状态；若已知新附件名，记录 `targetCleanupState=PENDING`，随即调用 `cleanupNewAttachmentChecked(targetPolicy, 新附件名)`（先做共享对象检查）删除该新附件记录/对象并回写清理结果 `CLEANED`/`FAILED`/`RETAINED_SHARED_OBJECT` 与错误（该分支仅在新附件名非空时执行，不会返回 `NONE`）；共享或无法确认共享时保留附件。
- 未预期异常：若项已终态则忽略；否则已知新附件名走 `failAndCleanup`，未知走 `failWithoutCleanup`。上传返回附件名后持久化 `UPLOADED` 失败时同样按已知新附件名走 `failAndCleanup`：记录错误码 `UPLOAD_FAILED`（消息“保存新附件记录失败（原因）”）、持久化新附件名并把 `targetCleanupState` 置 `PENDING`，随即清理该新附件并回写清理结果；`UPLOADED` 进度状态仅在持久化成功后写入进度采集器。
- 所有失败项均保留 `sourceCheck` 与已读字节供排查，等待用户重试或放弃。

### 5.5 转存完成门禁与自动流转

`JobStatusCalculator.nextPhase` 按以下优先级判定，各控制的 `evaluateGate` 使用同一判定并额外要求全部附件项均为结论态（`TRANSFERRED`/`FAILED`/`ABANDONED`，不存在 `PENDING`/`UPLOADING`/`UPLOADED`/`VERIFYING`）：

1. 只要存在任一 `FAILED` 项 → `PARTIALLY_FAILED`（失败优先；`nextPhase` 在存在未结论项时同样返回该结果，由调用方的前置门禁保证运行期仅在全部项结论态时触发）。
2. 否则全部项均为 `TRANSFERRED` 或 `ABANDONED`：
   - `TRANSFERRED` 数为 0 → `CANCELLED`（写 `finishedAt`、清暂停标记，释放锁；零成功自动取消，无内容变更）；
   - 已做改写决策且为 `true` → `REWRITING`；
   - 已做改写决策且为 `false` → `AWAITING_CONFIRM`；
   - 尚未决策 → `AWAITING_REWRITE_DECISION`（改写决策无默认值，始终先进入等待）。
3. 无 `FAILED` 项且存在未结论项 → 不流转，保持 `RUNNING` 继续调度。
4. 暂停收尾：`RUNNING` 且 `pauseRequested=true` 且无在途项 → `PAUSED`（清请求标记，记录暂停时间与操作者）。**实际收尾顺序中暂停收尾优先于上述 1–3**：调度器与控制的收尾逻辑在 `RUNNING` 下先判断 `pauseRequested` 且无在途项，成立即转 `PAUSED`（即使已有 `FAILED` 项或全部项已结论且零成功也不流转），只有未请求暂停且全部项均为结论态时才调用 `nextPhase` 按 1–3 判定；任务处于 `PAUSED` 时继续/放弃等控制操作才会触发门禁流转。
5. 阶段变化后的统一收尾：`PAUSED` 清暂停标记；进入非 `RUNNING`/`PAUSED` 关闭进度采集并清理暂停协调状态；进入 `REWRITING` 启动改写驱动；进入终态释放 `MIGRATION` 锁。

---

## 6. 转存阶段控制

### 6.1 暂停 `POST /jobs/{name}/pause`

1. 任务不存在 404；阶段非 `RUNNING` → 409。
2. 已 `pauseRequested=true` → 幂等返回当前详情。
3. 乐观更新任务：仍为 `RUNNING` 时置 `pauseRequested=true` 并刷新进度时间；竞争失败返回最新详情。
4. 在进程内门禁登记暂停请求与操作者（调度器不再启动新项）。
5. 若当前无在途上传（与调度器启动项的检查在同一门禁内原子判断）→ 立即置 `PAUSED`：清 `pauseRequested`，写 `pausedAt`/`pausedBy`，清进程内暂停请求；若仍有在途上传，则由调度器在最后一个在途项结束后持久化 `PAUSED`。
6. 始终返回任务详情；锁保持。

### 6.2 继续 `POST /jobs/{name}/resume`

1. 阶段非 `PAUSED` → 409。
2. 乐观更新：仍为 `PAUSED` 时置 `RUNNING`，清 `pauseRequested`、`pausedAt`、`pausedBy`，刷新进度时间；竞争失败 409。
3. 清进程内暂停请求与标记；重置进度采集器的速率窗口（暂停时长不计入速度）；重新启动转存调度器（仅调度剩余 `PENDING` 项）。
4. 返回详情。

### 6.3 重试失败附件项 `POST /jobs/{name}/retry`

1. 请求可带 `itemName` 或 `rewriteItemName`（互斥，同时提供 400）。带 `rewriteItemName` 时转交改写项重试（7.4）；不带 `itemName` 且阶段为 `REWRITING` 时视为重试全部失败改写项。
2. 附件项重试仅允许 `RUNNING`/`PARTIALLY_FAILED`（`PAUSED` 需先继续），否则 409。
3. 目标选择：指定 `itemName` 必须存在且为 `FAILED`；未指定时取全部 `FAILED` 项；无目标 → 409。
4. 逐项处理：
   - 若该项记录了新附件名，先调用 `cleanupNewAttachmentChecked` 清理残留（先做共享对象检查）：记录不存在视为已清理；共享对象/无法确认共享时保留附件；目标策略/配置/handler 不可用或删除失败 → 清理未完成；
   - 乐观更新项（仍须 `FAILED`）：清理未完成时仅回写 `targetCleanupState/targetCleanupError` 并返回 409 `migration.cleanup.pending`；清理完成时重置为 `PENDING`，清空新附件名/链接/缩略图/校验结果/错误/源检查/已传字节，清理状态归 `NONE`，进度采集器同步重置该项。
5. `PARTIALLY_FAILED` 提升为 `RUNNING`，刷新进度时间；启动转存调度器重新处理 `PENDING` 项；返回详情。

### 6.4 放弃失败附件项 `POST /jobs/{name}/abandon`

1. 仅允许 `RUNNING`/`PAUSED`/`PARTIALLY_FAILED`。
2. 目标选择：请求 `itemNames`（去重、去空）：每个必须存在且为 `FAILED`；未提供时取全部 `FAILED` 项，且必须有失败项，否则 409。
3. 逐项处理：若记录了新附件名，尽力清理残留（先做共享对象检查：共享对象时保留附件且不记录清理错误，`targetCleanupError` 置空；无法确认共享时保留附件并记录 `shared_object_check_failed` 错误；失败也继续）；乐观更新项（仍须 `FAILED`）：若清理结果非 `NONE` 则记录清理状态与错误，置 `ABANDONED`，记录 `abandonedBy`/`abandonedAt`；同步更新进度采集器为已放弃。
4. 重新评估门禁（与 5.5 同规则）：全部项均闭环且零成功 → 自动转入 `CANCELLED` 并释放锁；`PAUSED` 下若仍有 `PENDING` 项则保持 `PAUSED`（需继续或取消）；存在其它失败项 → `PARTIALLY_FAILED`；全部闭环且有成功项 → 进入改写决策等待或按既有决策流转。
5. 返回详情。

### 6.5 取消任务 `POST /jobs/{name}/cancel`

**受理**（`JobCancellationService`）：

1. 任务不存在 404；阶段必须为 `RUNNING`（含暂停收尾）/`PAUSED`/`PARTIALLY_FAILED`，否则 409。
2. 必须提交 `newAttachmentDisposition`（`KEEP_NEW`/`DELETE_NEW`），缺失或非法 → 422 `migration.job.dispositionRequired`（无默认值）。
3. 若任务已存在任何改写项（数据异常，取消只应在改写前发生）→ 409 并返回改写项名列表。
4. 乐观更新任务：仍可取消时置 `CANCELLING`，记录处置选择、`cancelledBy/At`、`cancelledFromPhase`，清暂停标记与暂停时间/操作者，刷新进度时间；竞争失败 409。
5. 在进程内标记停止（停止调度新项、向全部在途上传发出中止信号、清暂停状态），关闭进度采集；启动取消收敛驱动并返回详情。

**收敛与收尾**（`CancellationRunner` 后台，循环重试直至离开取消阶段，间隔 500ms，异常 1s）：

1. 若已进入 `CANCEL_CLEANING`：执行取消清理（步骤 5）。
2. `CANCELLING` 阶段：
   - 停在途上传收敛（`InFlightConvergenceService`，见 10.5）；未收敛则本轮返回、稍后重试。
   - 收敛完成后清理失败/放弃项残留：扫描目标策略，把带 `migration-job=本任务` 且 `migrated-from=该旧附件`、且不属于任何已转存新附件的附件（并合并项上已记录的 `newAttachmentName`）按 `cleanupNewAttachmentChecked` 清理（旧/已转存新附件受保护；若仅有一个已记录新附件且清理状态已是 `CLEANED`/`RETAINED_SHARED_OBJECT` 则跳过），回写清理状态与新附件名；异常尽力而为。
   - 吊销本次任务的全部台账世代（`revoked=true`，节点保留）。
   - 重新读取任务：若期间已被强制终止等改变阶段则停止；否则统计已转存项：
     - 无已转存新附件，或处置为 `KEEP_NEW` → 任务置 `CANCELLED`（清暂停、写完成时间与计数），释放 `MIGRATION` 锁、关闭进度与暂停状态，结束（保留的新附件成为目标策略普通附件）。
     - 有已转存新附件且处置为 `DELETE_NEW` → 进入 `CANCEL_CLEANING`：全部 `TRANSFERRED` 项置 `targetCleanupState=PENDING`，随后执行取消清理。
3. 取消清理：对每个 `TRANSFERRED` 项，按 `cleanupNewAttachmentChecked`（含共享对象保护、不做引用保留检查）删除已转存新附件，回写 `CLEANED`/`FAILED`/`RETAINED_SHARED_OBJECT` 与错误（空名视为 `CLEANED`）；清理完成后置 `CANCELLED` 并释放锁。

取消全程不修改任何非本插件自有的扩展记录，不删除旧附件与源对象；失败项的清理失败记录通过终态清理重试兜底。

---

## 7. 链接改写

### 7.1 改写决策 `POST /jobs/{name}/rewrite-decision`

1. 请求必须提供 `rewriteReferences`（`true`/`false`）：缺失或为 `null` → 422 `migration.job.dispositionRequired`；非布尔值或非法 JSON → 400 `migration.request.invalid`。
2. 任务不存在 404；阶段必须为 `AWAITING_REWRITE_DECISION`，否则 409。
3. 乐观更新任务（仍须处于等待决策）：写入 `rewriteReferences`、`rewriteDecidedBy/At`，清暂停标记，刷新进度时间；`true` → `REWRITING`，`false` → `AWAITING_CONFIRM`；竞争失败 409。
4. 选择 `true` 时启动改写驱动；返回详情。

### 7.2 改写任务准备（`RewriteRunner` 进入 `REWRITING` 时执行一次）

1. `status.rewriteMapping` 已存在则跳过准备（崩溃恢复幂等）。
2. 列举全部附件项，由 `TRANSFERRED` 项构建冻结映射（见 2.3，含新永久链接/缩略图/历史别名，导出附件名重命名表）。
3. **映射冲突**：同一规范化旧 URL 映射到多个不同新 URL 且不属于同一血统 → 不写任何记录，任务记录错误码 `MAPPING_CONFLICT`（“存在同一旧链接映射到多个新链接的冲突，未改写任何记录”），阶段直接置 `ROLLING_BACK` 并触发回滚驱动（回滚无实际改写记录，仅做收敛/台账吊销/告警并最终回到 `ROLLED_BACK` 或等待新附件处置）。
4. 无冲突时：用冻结映射构建匹配器与替换器，按 2.4 扫描全部非排除记录，流式仅保留命中与读取失败结果；单条记录读取失败仅重试该记录（最多 3 次尝试，停止标记置位时不再重试），不整体重扫。为每条命中记录创建一条 `PENDING` 改写项（去重已存在的 group/version/kind/name，重复创建忽略；停止标记置位时不再创建）：spec 记录定位、显示标签、页面地址、受影响旧附件名集合；status `PENDING`、替换次数 0。扫描错误的处理：
   - 整个模型列举失败（`RecordScanner` 以记录名 `*` 表示）：不创建任何改写项、不固化映射，任务记录错误码 `SCAN_FAILED`（“改写前扫描失败: <模型与原因摘要>”），本次准备以异常结束；任务保持 `REWRITING` 且 `rewriteMapping` 为空，等待后台巡检或重启重新准备（映射固化时会清错误）。
   - 单条记录读取失败：为该记录创建一条 `FAILED` 改写项（spec 仅含记录定位、受影响附件名为空，错误码 `SCAN_READ_FAILED`，消息“扫描记录失败: <原因>”），映射照常固化；用户可重试该项（重新读取并改写记录）或排除该项；与其他失败改写项一致，存在该失败项时任务不会进入待确认。
5. 乐观更新任务固化 `rewriteMapping`（仅首次）并清错误，刷新改写计数。

### 7.3 单项改写处理（`RewriteItemProcessor`）

后台驱动以并发度 3 排空 `PENDING` 项并收敛 `WRITING` 项（`FAILED` 等待用户重试/排除）；驱动受停止标记控制（回滚/强制终止时置位后不再启动新项）。任务改写计数的持久化刷新被节流为最多每 2 秒一次，整批结束后再全量刷新一次。

**PENDING → 执行**

1. 读取改写项；停止标记已置位则跳过。
2. 定位目标记录（group/version/kind/name）：
   - 记录不存在、处于删除中或属于排除模型 → `SKIPPED_DELETED`；
   - 计算改写后的记录副本（2.3）：无命中 → `NO_REFERENCE`（清空字段与计数）；
   - 有命中 → 进入写前意图流程。
3. **写前意图**：乐观更新改写项为 `WRITING`，持久化字段摘要列表（路径、替换次数、附件名、`beforeHash`、`afterHash`）与总替换次数；若期间状态被并发改变则中止本次。
4. 停止标记在写记录前被置位 → 意图保留为 `WRITING`，不修改记录，交由恢复收敛判断。
5. 以一次乐观锁 `update` 提交整条记录：
   - 成功 → 改写项置 `REWRITTEN` 并记录更新后的记录版本（若确认落盘失败，保持 `WRITING` 由恢复收敛）；
   - 记录不存在 → `SKIPPED_DELETED`；
   - 乐观冲突 → 重读记录并重新计算，记录更新总尝试最多 3 次（首次 + 2 次冲突重算）；重算无命中 → `NO_REFERENCE`；耗尽 → `FAILED`（`UPDATE_CONFLICT`）；
   - 其他错误 → 保持 `WRITING`（不置 `FAILED`），保留字段摘要由后续收敛判断记录是否已写入。
   - 读取目标记录时发生非 NotFound 异常或其他未预期处理异常：驱动对该项最多重试 2 次（指数退避，起始 100ms；停止标记置位时不重试），仍失败则调用 `failAfterError`：若改写项处于 `WRITING` 且已持久化字段摘要，保持 `WRITING` 由后台巡检收敛或回滚判定；否则置 `FAILED`（错误码 `REWRITE_FAILED`，消息“改写过程异常: <原因>”）并刷新计数，使该项可被重试或排除；停止标记已置位时不置 `FAILED`，交由回滚/强制终止处理；若标记失败本身也失败，改写项保持原状态，等待后台巡检重新驱动处理。

**WRITING → 收敛（崩溃/中断恢复）**

1. 缺少记录定位或缺少字段摘要 → `FAILED`（`REWRITE_STATE_INCONSISTENT`）。
2. 读取目标记录；不存在/删除中 → `SKIPPED_DELETED`。
3. 比对每个字段当前摘要：任一字段缺失/非字符串，或既不全等于 `afterHash` 也不全等于 `beforeHash` → `FAILED`（字段摘要与改写意图不一致）。
4. 全部等于 `afterHash` → 确认记录已写入，置 `REWRITTEN`。
5. 全部等于 `beforeHash` → 记录未写入：停止标记置位则暂不处理；否则按冻结映射重新计算，结果必须与已持久化意图（字段集合、前后摘要、次数）完全一致，否则 `FAILED`；一致则再次更新记录，成功 `REWRITTEN`，NotFound → `SKIPPED_DELETED`，乐观冲突 → `FAILED`（`UPDATE_CONFLICT`），其他错误 → 保持 `WRITING` 由后续收敛判断。

### 7.4 重试失败改写项 `POST /jobs/{name}/retry`（`rewriteItemName`）

1. 阶段必须为 `REWRITING`，否则 409。
2. 指定 `rewriteItemName` 必须属于本任务且状态为 `FAILED`；未指定时取全部 `FAILED` 项，无失败项 409。
3. 逐项乐观重置为 `PENDING`，清空字段摘要/替换次数/冲突/记录版本/错误（仍须为 `FAILED`）。
4. 启动改写驱动重新排空；返回详情。

### 7.5 排除失败改写项 `POST /jobs/{name}/rewrite-items/{rewriteItemName}/exclude`

1. 阶段必须为 `REWRITING`；改写项必须属于本任务，否则 404；状态必须为 `FAILED`，否则 409。
2. 乐观更新为 `EXCLUDED`，清空冲突与错误。
3. 调用改写驱动刷新计数并评估门禁（全部改写项均为结论态时进入 `AWAITING_CONFIRM`）；返回详情。

### 7.6 改写完成门禁

- 改写项结论态（`isRewriteConcluded`）为 `REWRITTEN`、`NO_REFERENCE`、`SKIPPED_DELETED`、`EXCLUDED`；`PENDING`、`WRITING`、`FAILED` 不是结论。
- 驱动每次排空后检查：全部改写项均为结论态 → 乐观更新任务为 `AWAITING_CONFIRM`（清暂停标记与错误，刷新改写计数与进度时间，重置进程内改写协调状态）；进度采集器与暂停协调状态在进入 `REWRITING` 时已由转存门禁关闭；否则保持 `REWRITING` 等待剩余项（`FAILED` 需用户重试或排除）。

---

## 8. 审查、健康校验与确认

### 8.1 健康校验 `POST /jobs/{name}/health-check`

1. 任务不存在 404；阶段必须为 `AWAITING_CONFIRM`，否则 409。
2. 对全部 `TRANSFERRED` 附件项执行新附件与链接检查（`HealthCheckService.checkNewAttachment`）：
   - 未记录新附件名、新附件记录不存在或不属于目标策略 → 硬失败 `NEW_ATTACHMENT_MISSING`；
   - 新永久链接为空 → 不可验证 `NEW_URL_UNVERIFIABLE`（“新附件缺少永久链接”）；无法解析为绝对地址 → 不可验证；
   - 对新链接执行 HEAD/Range 校验：`REACHABLE` 时比较期望大小（任务快照优先，否则读旧附件）与内容类型，不一致 → 硬失败 `NEW_URL_CONTENT_MISMATCH`；`UNREACHABLE` 且状态码为 404/410 → 硬失败 `NEW_URL_UNREACHABLE`；其余不可验证 → `NEW_URL_UNVERIFIABLE`。
3. 二次扫描残留引用：以全部已转存项旧附件的源永久链接与缩略图为目标，扫描全部非排除记录，命中记录作为 `residualReferences` 并各生成 `RESIDUAL_REFERENCE` 警告。扫描存在读取失败（整模型或单条记录读取失败）时视为引用状态未知：每条失败产生硬失败 `REFERENCE_SCAN_FAILED`（阻止确认），开启改写时清理预览将全部旧附件按 `RETAIN_REFERENCED` 处理。
4. 旧附件变化检查：对全部已转存项按 3.11 规则检查旧附件，非 `OK` 记入 `oldAttachmentChanges` 与 `OLD_ATTACHMENT_CHANGED` 警告。
5. 追加 `SCAN_SCOPE` 警告（开启改写与未开启改写两种说明文本，提醒扫描边界）。
6. 生成清理预览：对每个已转存项分类其旧附件（仅在开启改写时应用引用保留）：
   - 开启改写且二次扫描命中该项 → `RETAIN_REFERENCED`（仍被引用，删除时保留）；
   - 旧附件记录已缺失 → `DELETE`（删除为空操作）；
   - 与同策略同模板的其他附件共享存储对象，或共享索引加载失败无法确认是否共享 → `RETAIN_SHARED`（保留，不删除）；
   - 源策略不可用（策略/配置/handler 缺失）→ `POLICY_MISSING`；
   - 其余 → `DELETE`（将被删除）。
   同时附带扫描范围说明。`CleanupPreview` 字段：`estimatedDelete`、`estimatedRetainReferenced`、`estimatedRetainSharedObject`、`estimatedPolicyMissing`、`scanScopeNote`。
7. 持久化结果：`status.lastHealthCheck`（仅阶段仍为 `AWAITING_CONFIRM` 时写入），并将每项的源检查结果写入对应 `TRANSFERRED` 项（写入失败仅告警）。校验本身不改阶段、不改处置、不删除任何附件。
8. 返回结果（`passed`（`failures` 为空时为 true）、`failures`、`unverifiable`、`warnings`、`residualReferences`、`oldAttachmentChanges`、`cleanupPreview`、`checkedAt`），即使存在失败也正常返回（由确认接口负责阻止）。

**进度查询** `GET /jobs/{name}/health-check/progress`：只读返回当前任务最近一次健康校验的内存进度，不写入任何数据；任务不存在 404，无记录时 `available=false`。字段包括 `running`、`stage`、`stageLabel`、`processed`、`total`、`percent`、`error` 与起止时间。阶段依次为 `PREPARING`（准备校验）、`CHECKING_NEW_ATTACHMENTS`（校验新附件记录与链接）、`SCANNING_REFERENCES`（扫描残留旧链接引用）、`CHECKING_OLD_ATTACHMENTS`（检查旧附件状态）、`BUILDING_CLEANUP_PREVIEW`（估算旧附件清理范围）、`SAVING_RESULTS`（保存校验结果），结束后为 `COMPLETED` 或 `FAILED`。8.2 确认流程中重新执行的健康校验同样更新该进度；进度不持久化，最终结果仍以 `lastHealthCheck` 为准。控制台在「确认无误」弹窗中轮询该接口展示阶段、已处理 / 总数与进度条。

### 8.2 确认无误 `POST /jobs/{name}/confirm`

严格按以下顺序校验与处理：

1. 任务不存在 404；阶段必须为 `AWAITING_CONFIRM`，否则 409。
2. 若存在 `ROLLBACK_CONFLICT` 状态的改写项（单记录回滚产生）→ 409，`details.rewriteItemNames` 列出全部冲突项（必须先处置冲突）。
3. 解析并校验 `oldAttachmentDisposition`：必须为 `KEEP_OLD` 或 `DELETE_OLD`，缺失/非法 → 422 `migration.job.dispositionRequired`（无默认值）。
4. 重新执行 8.1 的完整健康校验并持久化（`lastHealthCheck` 与项源检查）。
5. 硬失败（`failures` 非空）→ 412 `migration.confirm.healthCheckFailed`（返回 failures、unverifiable、warnings），任务保持 `AWAITING_CONFIRM`。
6. 存在不可验证项（`unverifiable` 非空）且请求未携带 `acknowledgeUnverifiableHealth=true` → 422 `migration.job.unverifiableAckRequired`。
7. 选择 `DELETE_OLD`、任务未开启改写，且未携带 `acknowledgeOldLinksWillBreak=true` → 422 `migration.job.ackRequired`（明确知悉旧链接将失效）。
8. 执行处置：
   - 全部 `TRANSFERRED` 项设置旧附件清理状态：`KEEP_OLD` → `KEPT`；`DELETE_OLD` → `PENDING_CLEANUP`（清空清理错误）。
   - 乐观更新任务（仍须 `AWAITING_CONFIRM`）：写入 `oldAttachmentDisposition`、`confirmedBy/At`，清暂停标记，刷新进度时间并重算计数；`KEEP_OLD` → `COMPLETED` + `finishedAt`；`DELETE_OLD` → `CLEANING`。竞争失败 409。
9. 分支收尾：
   - `KEEP_OLD`：立即释放 `MIGRATION` 锁，关闭进度、清理暂停与改写协调状态，直接返回详情。
   - `DELETE_OLD`：返回详情，并启动后台旧附件清理驱动（8.3）。

### 8.3 旧附件清理（后台 `CleaningRunner`，`CLEANING` 阶段）

1. 仅处理 `CLEANING` 阶段；列出附件项，筛选 `TRANSFERRED` 且 `oldAttachmentCleanupState=PENDING_CLEANUP` 的项；每项处理前再次确认任务仍处于 `CLEANING`。
2. 逐项清理：
   - 开启改写：先对该项旧附件的源永久链接与缩略图做零引用扫描（全部非排除记录）；仍有引用 → 置 `RETAINED_REFERENCED`（保留，不删除）；扫描存在读取失败 → 引用状态未知，整轮抛出异常中止（不修改任何项、不删除附件，稍后重试）。
   - 无引用或未开启改写：调用 `cleanupOldAttachmentChecked`（2.6）→ 结果 `DELETED` / `RETAINED_SHARED_OBJECT` / `CLEANUP_FAILED`（`OLD_POLICY_MISSING` 或删除失败原因）。
   - 清理过程异常 → 置 `CLEANUP_FAILED`（`cleanup_failed: 原因`）。
   - 回写状态/错误时仅当仍为 `TRANSFERRED` 且 `PENDING_CLEANUP`，避免覆盖并发结果。
3. 每轮结束后检查是否仍有 `PENDING_CLEANUP` 项：
   - 仍有：稍后（500ms；整轮处理抛异常时为 1 秒）再跑一轮（失败项也已变更为 `CLEANUP_FAILED`，不会无限重试，交由终态清理重试）。
   - 全部有结论：乐观更新任务为 `COMPLETED`（`finishedAt`、重算计数、清暂停标记、刷新进度时间），释放 `MIGRATION` 锁，关闭进度与协调状态，结束。

### 8.4 终态清理重试 `POST /jobs/{name}/cleanup-retry`

**受理**（`CleanupRetryService`）：

1. 任务不存在 404；之后校验参数：`includeRetainedReferenced=true` 时须 `confirm=true` 且 `reason` 非空（2.8），否则 422；再校验阶段必须为终态，否则 409。
3. 可重试判定（不满足 409 并返回允许阶段）：
   - `hasPendingCleanup`：终态可重试清理项——`COMPLETED`：旧清理状态或新清理状态为可重试（旧：`PENDING_CLEANUP`/`CLEANUP_FAILED`/`RETAINED_SHARED_OBJECT`；新：`PENDING`/`FAILED`/`RETAINED_SHARED_OBJECT`）；`ABORTED`：处置为 `DELETE_OLD` 且旧清理可重试，或新清理可重试；`ROLLED_BACK`/`CANCELLED`：新清理可重试；
   - 管理员重扫：`includeRetainedReferenced=true` 且存在旧或新清理状态为 `RETAINED_REFERENCED` 的项；
   - `ABORTED` 任务：目标策略中存在带本任务注解且不属于已转存新附件的残留附件。
4. 原子获取固定锁 `migration-lock`，`purpose=CLEANUP_RETRY`；已存在锁 → 409 `migration.cleanup.anotherTaskRunning`（含持有者任务、阶段、用途）。
5. 在进程内登记该任务清理重试活跃（供锁自愈判断），返回当前任务详情，并启动后台清理驱动（`CleanupRetryRunner`）。

**后台清理**（`CleanupRetryRunner`）：

1. 运行期间每 30 秒刷新锁心跳 `lastHeartbeatAt`；结束后无条件尽力释放 `CLEANUP_RETRY` 锁并注销活跃登记；单项失败只记录不阻塞锁释放。
2. 仅处理终态任务。按需扫描目标策略：`ABORTED` 任务，或存在“新清理可重试且未记录新附件名”的项时扫描，用于按 `migration-job` + `migrated-from` 找回注解残留。
3. **新附件清理**：处理新清理状态可重试（或管理员重扫且 `RETAINED_REFERENCED`）的项：
   - 目标名集合 = 记录的 `newAttachmentName`（为空时用注解扫描到的候选）；
   - 原状态为 `RETAINED_REFERENCED`：重新扫描新永久链接/缩略图引用，仍被引用则保持，否则删除；
   - 其余直接逐个 `cleanupNewAttachmentChecked`（共享对象保护），聚合结果优先级 `FAILED` > `RETAINED_SHARED_OBJECT` > `CLEANED`；
   - 回写新附件名（原为空时）与清理状态/错误（若项已被并发改动为不再可重试的状态则跳过；否则即使状态值未变也回写状态与错误）。
4. **旧附件清理**：仅 `TRANSFERRED` 项；候选为旧清理状态可重试（`COMPLETED` 任意可重试；`ABORTED` 且 `DELETE_OLD`）或管理员重扫且 `RETAINED_REFERENCED`：
   - 若任务开启改写，或该项原状态为 `RETAINED_REFERENCED`：先对源永久链接/缩略图重新做零引用扫描，被引用 → 保持 `RETAINED_REFERENCED`；否则调用 `cleanupOldAttachmentChecked`；
   - 否则直接调用 `cleanupOldAttachmentChecked`；
   - 仅当项仍 `TRANSFERRED` 且旧清理状态与本次读取前一致时回写结果。
   - 引用扫描存在读取失败（整模型或单条记录读取失败）→ 引用状态未知，整轮中止，不删除任何附件、不修改任何清理状态（保留待下次重试）。
5. **`ABORTED` 注解残留清理**：目标策略中带 `migration-job=本任务`、不属于已转存新附件且未被上面步骤处理的附件，按 `migrated-from` 分组逐个 `cleanupNewAttachmentChecked` 删除；能找到对应非 `TRANSFERRED` 项且旧附件名匹配时，把结果归属回写该项（补记新附件名与清理状态）。
6. 每轮结束后重算任务派生计数并刷新 `lastProgressAt`；清理完成后释放临时锁；任务阶段保持原终态不变。

### 8.5 管理员强制兜底清理 `POST /jobs/{name}/cleanup-items/{itemName}/force-finalize`

1. 任务不存在 404；附件项不存在或不属于该任务 404；`target` 必须为 `OLD_ATTACHMENT`/`NEW_ATTACHMENT`，缺失/非法 400；`confirm=true` 且 `reason` 非空（2.8），否则 422。
2. 任务必须为终态，否则 409。
3. 目标附件与状态校验：
   - `OLD_ATTACHMENT`：项 `oldAttachmentCleanupState=CLEANUP_FAILED`；附件名取 `spec.attachmentName`；
   - `NEW_ATTACHMENT`：项 `targetCleanupState=FAILED`；附件名取 `status.newAttachmentName`；
   - 附件名非空、附件记录存在；且满足“对应失败状态”或“记录已处于删除中（`Terminating`，卡死）”之一，否则 409。
4. 强制删除记录：移除该附件的全部 finalizer 并更新；随后若记录未处于删除中则调用删除；总尝试最多 3 次（首次 + 2 次重试，覆盖乐观冲突/NotFound）；最终失败被捕获仅告警；等待记录消失最长 30 秒（200ms 轮询，超时仅告警）。
5. 乐观更新附件项：对应清理状态置 `FORCE_REMOVED`、清空清理错误；记录 `forceFinalizedBy/At`、`forceFinalizeReason`、`forceFinalizeTarget`；记录管理员操作日志（提示底层存储对象可能残留）。
6. 返回任务详情；阶段不变，但会重算任务派生清理计数分布并刷新进度时间（旧附件项变为 `FORCE_REMOVED` 并计入旧清理分布；新附件项仅在已转存项中计入新清理分布，非 `TRANSFERRED` 项执行 `NEW_ATTACHMENT` 强制兜底后不再出现在 `targetCleanupSummary` 分布中）；即使记录未被删除仍会标记 `FORCE_REMOVED`；底层存储对象不由强制兜底清理保证删除。

---

## 9. 回滚

### 9.1 整任务回滚 `POST /jobs/{name}/rollback`

**受理**（`RollbackControlService`）：

1. 任务不存在 404；阶段必须为 `RUNNING`/`PAUSED`/`PARTIALLY_FAILED`/`REWRITING`/`AWAITING_CONFIRM`（共用 `allowsRollback`），否则 409。
2. 乐观更新任务：置 `ROLLING_BACK`，记录 `rollbackStartedBy/At`，清暂停标记，刷新进度时间；竞争失败 409。
3. 停止调度并中止在途上传（进程内停止标记）、对改写协调器置停止标记、关闭进度采集；同步执行一轮回滚，若未完成则转入后台循环（500ms 间隔，异常 1s）；返回详情。

**回滚处理**（`RollbackRunner`，`ROLLING_BACK` 阶段每轮幂等）：

1. 置停止标记并关闭进度；收敛在途上传（10.5）；等待在途记录改写全部结束（最长 60 秒轮询 50ms，未空闲则本轮稍后重试）。
2. 由任务冻结映射构建逆映射：`newUrl → oldUrl`（同一规范化新 URL 只取首条映射）与“新附件名 → 旧附件名”逆重命名表。
3. 逐项处理可操作改写项（`REWRITTEN`、`WRITING`、`PENDING`、`FAILED`），每项处理前确认任务仍处于 `ROLLING_BACK`：
   - `REWRITTEN` → `rollbackRewritten`：读取目标记录，与 8 字段摘要检测（见下）；恢复成功记 `ROLLED_BACK` 并写记录版本。
   - `WRITING` → `rollbackWriting`：同样检测；全 `beforeHash` 时记 `ROLLBACK_SKIPPED_UNWRITTEN`；全 `afterHash` 时执行逆映射恢复并记 `ROLLED_BACK`。
   - `PENDING`/`FAILED` → `ROLLBACK_SKIPPED_UNWRITTEN`（未写入目标记录）。
   - 检测规则（`RollbackItemProcessor.evaluateAndRestore`）：
     - 目标记录不存在或删除中 → `ROLLBACK_SKIPPED_DELETED`；
     - 对每个字段按路径读取当前值：缺失 → 冲突 `MISSING`、非字符串 → `NOT_STRING`；摘要全部等于 `afterHash` → 用逆映射重写这些路径并一次乐观更新记录（记录更新总尝试最多 3 次，即首次 + 2 次冲突重读重算）；全部等于 `beforeHash` → 幂等置为 `ROLLED_BACK`（或未写入项置 `ROLLBACK_SKIPPED_UNWRITTEN`）；否则 → `ROLLBACK_CONFLICT`，保存逐字段冲突（路径、原因、当前摘要、期望摘要），**不覆盖记录**。
     - 逆映射后记录若无变化（例如新 URL 已不在这些字段）→ 直接置 `ROLLED_BACK`，不改记录。
4. 任一项处理报错则本轮返回稍后重试；一轮无错后若又发现仍有可操作改写项，再补跑一次。
5. 全部可操作项处理完：
   - 尽力清理失败/放弃项的注解残留（同 10.6，不阻塞回滚）；
   - 吊销本次任务的全部台账世代（节点保留）；
   - 对全部 `TRANSFERRED` 项执行旧附件检查（3.11）并回写项 `sourceCheck`，把非 `OK` 警告持久化到任务 `status.rollbackWarnings`；
   - 汇总流转（三种流转均会重算计数与改写计数、清 `pauseRequested`、刷新进度时间，并关闭进度采集与重置改写协调状态）：
     - 存在 `ROLLBACK_CONFLICT` 项 → `ROLLBACK_AWAITING_CONFLICT`（锁保持）；
     - 无冲突且存在已转存附件 → `ROLLBACK_AWAITING_CHOICE`（等待用户选择新附件去留，锁保持）；
     - 无冲突且无已转存附件 → `ROLLED_BACK`：写 `finishedAt`，释放 `MIGRATION` 锁。

### 9.2 回滚冲突处置 `POST /jobs/{name}/rollback-resolve`

1. `rewriteItemName` 必填（缺失 400）；`action` 必须为 `OVERWRITE` 或 `SKIP`，缺失/非法 422 `migration.job.dispositionRequired`。
2. 任务不存在 404；阶段必须为 `ROLLBACK_AWAITING_CONFLICT` 或 `AWAITING_CONFIRM`，否则 409；改写项必须属于本任务且状态为 `ROLLBACK_CONFLICT`，否则 404/409。
3. 应用动作（`applyConflictAction`）：
   - `SKIP` → 置 `ROLLBACK_SKIPPED_USER`，清空冲突与错误；
   - `OVERWRITE` → 读取当前任务（取最新冻结映射）与目标记录：记录不存在/删除中 → `ROLLBACK_SKIPPED_DELETED`；对每个已记录字段，路径缺失或非字符串直接跳过（保持原样），当前存在且为字符串且摘要等于 `beforeHash`（已恢复）则跳过，其余（字符串但摘要不等于 `beforeHash`）加入待恢复路径；无待恢复路径或重写无变化 → `ROLLED_BACK`；否则用逆映射重写并乐观更新记录（记录更新总尝试最多 3 次，即首次 + 2 次冲突重试；NotFound → `ROLLBACK_SKIPPED_DELETED`；成功后 `ROLLED_BACK` 并写记录版本）。
4. 后续流转：
   - 处于 `ROLLBACK_AWAITING_CONFLICT`：若仍有其它冲突项 → 仅刷新任务改写计数；全部冲突处置完 → 有已转存附件则 `ROLLBACK_AWAITING_CHOICE`，否则 `ROLLED_BACK`（`finishedAt`、释放锁、关闭协调状态），并刷新计数。
   - 处于 `AWAITING_CONFIRM`（单记录冲突处置）：仅刷新任务改写计数，阶段不变。
5. 返回任务详情。

### 9.3 单记录回滚 `POST /jobs/{name}/rewrite-items/{rewriteItemName}/rollback`

1. `rewriteItemName` 必填；可选 `conflictAction`（`OVERWRITE`/`SKIP`），提供但非法 → 422 `migration.job.dispositionRequired`。
2. 任务不存在 404；阶段必须为 `AWAITING_CONFIRM`，否则 409；改写项必须属于本任务，状态必须为 `REWRITTEN` 或 `ROLLBACK_CONFLICT`，否则 404/409。
3. 处理：
   - `REWRITTEN`：先执行逆映射检测恢复（同 9.1 的 `rollbackRewritten`）；若结果成为 `ROLLBACK_CONFLICT`：未提供 `conflictAction` → 409 `migration.rollback.conflict`（返回记录定位与逐字段冲突）；提供则立即应用该动作；
   - `ROLLBACK_CONFLICT`：必须提供 `conflictAction`，否则 409 `migration.rollback.conflict`；提供则应用动作。
4. 刷新任务改写计数（阶段不变），返回该改写项详情。

### 9.4 回滚后新附件处置 `POST /jobs/{name}/rollback-disposition`

1. 任务不存在 404；阶段必须为 `ROLLBACK_AWAITING_CHOICE`，否则 409。
2. `newAttachmentDisposition` 必须为 `KEEP_NEW` 或 `DELETE_NEW`：请求体缺失返回 400 `migration.request.invalid`，字段缺失/非法 → 422 `migration.job.dispositionRequired`。
3. 乐观更新任务：写入处置选择、`rollbackDispositionBy/At`，刷新进度时间；`KEEP_NEW` → `ROLLED_BACK` + `finishedAt`；`DELETE_NEW` → `ROLLBACK_CLEANING`；竞争失败 409。
4. 分支：
   - `KEEP_NEW`：释放 `MIGRATION` 锁、关闭进度与协调状态，返回详情（新附件作为目标策略普通附件保留）。
   - `DELETE_NEW`：将当前 `targetCleanupState` 为 `null`/`NONE`/`PENDING` 的 `TRANSFERRED` 项置为 `PENDING`（清错误；已有 `CLEANED`/`FAILED`/`RETAINED_*` 等状态的项保持不变），返回详情并启动回滚驱动执行 9.5。

### 9.5 回滚新附件清理（`ROLLBACK_CLEANING` 阶段，`RollbackRunner` 处理）

1. 对每个 `TRANSFERRED` 项，若 `targetCleanupState` 为 `null`/`NONE`/`PENDING` 则执行清理（每项前确认任务仍处于 `ROLLBACK_CLEANING`）：
   - 新附件名为空 → `CLEANED`；
   - 以新永久链接 + 新缩略图为目标做零引用扫描；仍被引用 → `RETAINED_REFERENCED`；扫描存在读取失败（整模型或单条记录读取失败）→ 引用状态未知，整轮中止（不清理任何附件、阶段保持 `ROLLBACK_CLEANING`，稍后重试）；
   - 否则调用 `cleanupNewAttachmentChecked`（共享对象保护）→ `CLEANED`/`FAILED`/`RETAINED_SHARED_OBJECT` 与错误；
   - 仅在清理状态仍为待清理时回写，异常仅记录不中断其它项。
2. 全部项处理后重新列举项，乐观更新任务为 `ROLLED_BACK`（`finishedAt`、重算计数、清暂停），释放 `MIGRATION` 锁，关闭进度并重置协调状态。清理失败/保留项可通过终态 `cleanup-retry` 重试。

---

## 10. 应急、恢复与设置

### 10.1 管理员强制终止 `POST /jobs/{name}/force-abort`

1. 任务不存在 404；阶段为终态 → 409；`confirm=true` 与非空 `reason`（2.8）→ 否则 422。
2. 在进程内标记停止：转存调度停止并中止在途上传、改写协调器置停止标记、关闭进度采集。
3. **有界等待收敛（最长约 30 秒，100ms 轮询）**：直到在途上传为空、取消驱动/转存驱动/回滚驱动/清理驱动不在运行、且改写无在途项且改写驱动不在运行，或超时。
4. 重新读取任务；期间已进入终态 → 409。
5. 若终止前阶段为 `CLEANING`/`ROLLBACK_CLEANING`/`CANCEL_CLEANING`：对 `TRANSFERRED` 项归一化清理状态（`CLEANING` 时旧清理为 null/`KEPT`/`PENDING_CLEANUP` → `PENDING_CLEANUP`；其余新清理为 null/`NONE`/`PENDING` → `PENDING`；已失败/保留等既有状态保留），使终态清理重试可覆盖。
6. 乐观更新任务（仍为非终态）：置 `ABORTED`，记录 `abortedBy/At`、`abortReason`、`abortedFromPhase`（原阶段，缺失时取当前阶段）、`finishedAt`，清暂停标记与时间，刷新进度时间，重算计数；竞争失败 409。
7. 释放 `MIGRATION` 锁，关闭进度；若已无在途上传则清理暂停状态；重置改写协调状态；返回详情。
8. 强制终止不自动恢复扩展记录、不删除附件；未收敛的上传/清理残留由终态 `cleanup-retry` 扫描清理。

### 10.2 启动恢复与定时巡检（`RecoveryScheduler` / `JobRecoveryService`）

1. 插件启动时执行一次：无条件释放 `CLEANUP_RETRY` 临时锁 → 巡检自愈一次 → 恢复当前持有 `MIGRATION` 锁的活动任务（无 `MIGRATION` 锁或锁无 `activeJobName` 时不恢复任何任务）；之后每 60 秒执行一次“锁自愈 + 任务恢复”。插件停止时停止巡检循环。
2. 任务恢复只看当前持有 `MIGRATION` 锁且锁内 `activeJobName` 等于该任务的非终态任务（不持锁的任务跳过，避免越权并发）：
   - `RUNNING`：转存驱动已在运行则跳过；`pauseRequested=true` 时，若仍有在途上传则等待（由驱动收尾），否则归一化为 `PAUSED`（清标记、补暂停时间/操作者、关闭进度）；否则依次执行策略复检（5.3，幂等）、崩溃孤儿恢复（10.4）、重新读取确认仍为 `RUNNING` 且未请求暂停后启动转存驱动。
   - `PAUSED`：仅当 `pauseRequested=true` 时归一化：清理残留 `pauseRequested`，补全缺失的暂停时间/操作者；`pauseRequested=false` 时不做处理。
   - `CANCELLING`/`CANCEL_CLEANING`：取消驱动未运行则启动（6.5）。
   - `REWRITING`：改写驱动未运行则启动（7.2/7.3）。
   - `ROLLING_BACK`/`ROLLBACK_CLEANING`：回滚驱动未运行则启动（9.1/9.5）。
   - `CLEANING`：旧附件清理驱动未运行则启动（8.3）。
   - 等待用户输入的阶段（`PARTIALLY_FAILED`、`AWAITING_REWRITE_DECISION`、`AWAITING_CONFIRM`、`ROLLBACK_AWAITING_CONFLICT`、`ROLLBACK_AWAITING_CHOICE`）不做处理。
3. 单个任务恢复异常只记日志，不影响其它任务。

### 10.3 全局锁自愈（`LockSelfHealService`）

仅在插件启动与每 60 秒巡检时运行，只读查询接口不触发：

1. 启动时：若持锁用途为 `CLEANUP_RETRY`，无条件删除（清理幂等，可由用户重新发起）。
2. 巡检时：
   - `CLEANUP_RETRY` 锁：本进程仍有该任务的清理重试在运行则保留；否则以 `lastHeartbeatAt`（缺失回退 `createdAt`）判断，超过 5 分钟视为陈旧并删除；未超时保留；两者都为空时直接保留，不判陈旧。
   - `MIGRATION` 锁：`activeJobName` 为空 → 作为孤儿删除；目标任务不存在、已终态，或任务 `status`/`phase` 为空 → 删除；否则保留，若锁创建已超过 5 分钟仅记录告警（提示可能需要管理员回滚或强制终止）。
3. 删除均基于读取到的 `metadata.version`；出现版本冲突或记录已不存在时放弃本次自愈，等下次巡检。

### 10.4 崩溃孤儿附件恢复（`OrphanRecoveryService`，仅 `RUNNING` 任务）

1. 扫描目标策略中带 `migration-job=本任务` + `migrated-from=旧附件名` 注解的附件，按旧附件名分组。仅当存在非 `TRANSFERRED` 项需要时才扫描。
2. 逐项恢复（跳过 `TRANSFERRED` 项及本进程内正在上传的项）：
   - `FAILED`/`ABANDONED` 项：其已记录新附件名与注解匹配到的附件均视为残留，按 `cleanupNewAttachmentChecked` 清理并回写清理状态/新附件名。
   - 其它项（`PENDING`/`UPLOADING`/`UPLOADED`/`VERIFYING`）：
     - 收集已记录新附件名与注解候选；无候选时 `PENDING` 保持不动，其余重置为 `PENDING`；
     - 按候选顺序用 `evaluateCandidate` 校验（等待链接状态 + HEAD/Range 校验新链接，明确失败判无效，不可验证视为有效），取第一个有效候选认领：
       - 其它多余候选按 `cleanupNewAttachmentChecked` 清理并记录汇总；
       - 调用 `adoptAndVerify` 认领（置 `UPLOADED` + 新附件名，进入同一链接校验 → 台账追加 → `TRANSFERRED` 流程）；若认领后失败且失败附件已清理 → 重置为 `PENDING` 供后续重跑。
     - 全部候选无效：清理全部候选；清理成功或无残留 → 重置为 `PENDING`；清理失败 → 标记该项 `FAILED`（“残留新附件清理失败，请稍后重试”）并记录清理失败状态。
3. 全部步骤幂等，单项异常仅记录。

### 10.5 在途上传与改写收敛（`InFlightConvergenceService` / `RewriteCoordinator`）

- **在途上传收敛**（取消与回滚共用）：识别 `UPLOADING`/`UPLOADED`/`VERIFYING` 或进程内仍有登记在途上传的项。
  - 若本进程仍有该任务的上传在跑：等待其结束，最长 60 秒（250ms 轮询）；超时返回“未收敛”，由调用方稍后重试，绝不在上传之下认领或删除。
  - 无进程内在途后，按任务注解扫描目标策略并逐项判定：
    - 优先认领有效候选（已记录新附件名优先，按名称排序，跳过删除中）：清理多余候选后调用 `adoptAndVerify`，成功则变为 `TRANSFERRED`；
    - 无可用候选：把候选与已记录新附件名全部清理（共享对象保护），回写清理状态，并把未终态项标记 `FAILED`（`UPLOAD_FAILED`，消息“任务取消，上传已中止”）。
  - 所有不确定项消除后返回“已收敛”。
- **改写协调**（`RewriteCoordinator`）：停止标记与“检查停止并登记在途改写”在同一任务门禁内原子执行；回滚/强制终止设置停止标记后不再启动新改写；回滚等待在途改写结束最长 60 秒、50ms 轮询，强制终止按 10.1 的有界等待（总超时 30 秒、100ms 轮询）；未提交的记录更新由恢复按 `WRITING` 摘要收敛或丢弃。任务进入确认/回滚收尾/终态时可重置协调状态。

### 10.6 失败/放弃项残留清理（`ResidualCleanupService`，回滚时执行）

1. 若无 `FAILED`/`ABANDONED` 项则跳过；任务不存在时不跳过，仍列举附件项并逐项清理（扫描目标策略附件固定使用任务目标策略；逐项清理时优先使用附件项 `spec.targetPolicyName`，为空时才回退任务目标策略）。
2. 扫描目标策略中带本任务注解的附件，排除任何已转存项记录的新附件名（保护）；按 `migrated-from` 建立索引。
3. 逐项：合并注解扫描候选与已记录新附件名，全部按 `cleanupNewAttachmentChecked` 清理（失败/共享/成功聚合为 `FAILED`/`RETAINED_SHARED_OBJECT`/`CLEANED`），回写项的新附件名（原空时取首个候选）与清理状态/错误；若只有一个已记录新附件且状态已是 `CLEANED`/`RETAINED_SHARED_OBJECT` 则跳过。
4. 全程尽力而为，不阻塞回滚收尾。

### 10.7 插件设置读取与限速（`MigrationSettingsService` / `JobRateLimiter`）

1. 读取插件配置 ConfigMap `storage-migrator-config`：
   - 优先解析 `data.transfer` 的 JSON 对象（`concurrency`、`rateLimitPerSecond`）；
   - 无该分组时兼容扁平键 `transfer.concurrency` / `transfer.rateLimitPerSecond`；
   - 均缺失或读取失败 → 默认值；非法值逐字段回退默认并记录告警（不输出配置内容/密钥）。
2. 归一化：并发度整数 1–10，默认 3；下载速率上限 MB/s（0 表示不限，非零 1–1024，1 MB = 1048576 字节），默认 0。
3. 转存调度每轮开始时读取一次设置：并发度决定同时转存的附件数；限速按任务级聚合（所有并发项共用同一限速时间轴，按读取字节块依次预留发送时隙），同时读取字节计入实时进度与速度统计。

---

## 11. 操作与数据变化速查

| 操作 | 主要写入对象 | 锁 |
|---|---|---|
| 创建任务 | 锁、任务、附件项 | 获取 `MIGRATION` |
| 暂停 / 继续 | 任务状态与暂停审计 | 保持/查看 |
| 重试 / 放弃附件项 | 附件项（及清理残留新附件） | 保持 |
| 取消 | 任务、附件项、台账世代 `revoked`、新附件记录（按选择） | 终态时释放 |
| 改写决策 | 任务决策与阶段 | 保持 |
| 改写执行 | 改写项、命中的扩展记录、任务映射与计数 | 保持 |
| 重试 / 排除改写项 | 改写项 | 保持 |
| 健康校验 | 任务 `lastHealthCheck`、附件项 `sourceCheck` | 保持 |
| 确认（保留） | 附件项旧清理状态、任务处置审计与终态 | 释放 `MIGRATION` |
| 确认（删除） | 同上 + 后台删除旧附件记录与源对象、附件项旧清理状态 | 完成后释放 |
| 整任务回滚 | 改写项、命中的扩展记录（逆映射）、台账世代 `revoked`、附件项源检查、任务告警/阶段 | 等待用户时保持，终态释放 |
| 冲突处置 / 单记录回滚 | 改写项、目标扩展记录、任务改写计数 | 保持 |
| 回滚后处置 | 任务处置审计与阶段、附件项新清理状态、新附件记录（按选择） | 终态时释放 |
| 终态清理重试 | 附件项清理状态、旧/新附件记录与存储对象 | 获取并释放 `CLEANUP_RETRY` |
| 强制兜底清理 | 附件项（`FORCE_REMOVED` 与审计）、附件记录（移除 finalizer 后删除） | 无（仅终态任务） |
| 强制终止 | 任务（`ABORTED` 与审计）、附件项待清理状态归一化 | 释放 `MIGRATION` |
| 启动/巡检恢复 | 按阶段驱动后续处理（可更新任务/附件项/改写项/锁） | 仅在持有 `MIGRATION` 时处理任务；锁自愈可删除陈旧锁 |
