# 上游同步概要（Upstream Sync Guide）

> 本文件用于指导 agent / 维护者把上游 `jasonwu1994/Gboard-patches` 的更新同步并合并到本仓库，
> 同时**完整保留本仓库额外添加的 WebDAV 剪贴板同步功能**。
> 每次开始同步前请先通读本文件，不要直接以远程版本覆盖本地文件。

## 1. 仓库关系与当前基线

| 项目 | 值 |
| --- | --- |
| 本仓库 | `niylin/Gboard-patches`（fork） |
| 上游 | `jasonwu1994/Gboard-patches` |
| 分叉点 | 上游 `v5.0.1`（`4eedbb7`） |
| 上游最新稳定版 | `v5.3.0`（`e8dccd3`，以 `git ls-remote --tags upstream` 实际结果为准，忽略 `-dev.*`） |
| 本仓库当前版本号 | `5.3.0.5`（已按第 2 节规则发布，见 tag `v5.3.0.5`） |
| 本地额外功能 | WebDAV 剪贴板同步，见第 3 节 |

**当前基线：上游 `v5.3.0` 已合入，本地已发布 `v5.3.0.5`。**
上游 v5.1.0～v5.3.0 的改动（第二排工具列自动收起 / Pin、Frosted Glass 新页面、
备份还原剪贴板建议修复、Show All Emoji、简易计算机扩充与剪贴板上限/复制修复等）均已合入；
后续同步仍按本文件流程处理新的上游版本。

本仓库在分叉点之后的提交：`e0ff1b3`（初始 WebDAV 同步）→ `f6b8efa`（刷新保护 pin）
→ `d066b15`（自动下载）→ `68eea73`（图片 JSON 状态同步）→ `5276c15`（JSONException 声明）
→ `0883ed4`（同步策略重构）。旧的本地 tag `v5.1.0`～`v5.1.3` 只是本地功能版本记录，
**不代表已合入上游 `v5.1.0`**，详见第 5 节的 tag 冲突提醒。

## 2. 版本号规则（必须遵守）

发布版本号 = **`<上游版本号>.<本地功能版本号>`**：上游版本号去掉 `v` 后，末尾追加一位本地功能版本号。

- 本地功能版本号是整数，从 `1` 开始；每发布一个本仓库独有的功能 / 修复版本 `+1`。当前值为 `5`
  （旧的 `v5.1.1`、`v5.1.2`、`v5.1.3` 三次 WebDAV 功能发布，加上 `v5.1.0.4` 重复图片修复、
  `v5.3.0.5` 后台上传修复；合并上游更新本身不递增该数字）。
- **合并上游更新本身不增加该数字**；只有在本仓库再次发布额外本地功能时才 `+1`。
- 已依次发布 `v5.1.0.3`（同步上游 v5.1.0）、`v5.1.0.4`（上传后记录 key 的重复图片修复）、`v5.2.0.4`（同步上游 v5.1.1/v5.2.0）、`v5.3.0.5`（后台上传 + 同步上游 v5.3.0）。
  若下次上游升到 `v5.4.0` 且无新本地功能，则发布 `v5.4.0.5`；若再新增本地功能，则发布 `v5.4.0.6`。

需要同步修改 / 校验的位置：

- `gradle.properties`：`version = 5.3.0.5`
- `patches-list.json`：由 `./gradlew generatePatchesList` 读取 `gradle.properties` 后重新生成
- `patches-bundle.json`：**手动**更新 `version` 与 `download_url`
  （`https://github.com/niylin/Gboard-patches/releases/download/v5.3.0.5/patches-5.3.0.5.mpp`）；
  `signature_download_url` 保持空字符串；`description` 写本次发布说明（中英双语）
- 发布 tag：`v5.3.0.5`。`.github/workflows/release.yml` 会校验 tag、`gradle.properties`、
  `patches-bundle.json` 三者版本一致，且 `download_url` 与仓库 slug 匹配，否则 CI 失败。

## 3. 必须保留的本地功能：WebDAV 剪贴板同步

### 3.1 行为契约（验收时逐条确认）

- 在 “Patches → Clipboard → WebDAV 同步” 提供：启用开关、状态文件地址、Basic Auth 用户名、
  密码、立即上传、立即下载。凭据保存在 `gboard_web_clipboard` SharedPreferences。
- 文本与图片通过 WebDAV 状态文件（JSON）+ 同级图片文件双向同步。
- 键盘弹出 `onWindowShown` 拉取一次、收起 `onWindowHidden` 取消重试；不再定时轮询。
- 上传合并：上传期间有新复制只传最新；拉取期间有新复制则丢弃拉取结果。
- 仅对超时、连接失败、5xx 重试最多 2 次（间隔 1s、3s），连接 4s / 读取 5s 超时。
- 复制文本 / 图片即上传，键盘不在前景（截图、跨应用复制等后台场景）依然上传：
  在 `ClipboardContentProvider.onCreate()`（进程启动时）及 provider insert 时安装主剪贴板监听。
- 不自动删除云端旧图；按类型 + 内容哈希去重（忽略 `updatedAt`）；上传成功后记录内容 key，
  键盘弹出时只比状态 JSON 的 key，相同即结束；仅真正下载图片时校验 SHA-256；合并图片监听路径避免重复处理。

### 3.2 关键文件（合并后必须仍然存在且包含上述逻辑）

```text
extensions/extension/src/main/java/dev/jason/gboardpatches/extension/webclipboard/
  WebDavClipboardSync.java
  WebDavClipboardState.java
  WebDavImageClipboardApplier.java
  GboardWebClipboardCaptureBootstrap.java      # 含 provider onCreate / onWindowShown / onWindowHidden 钩子
extensions/extension/src/main/java/dev/jason/gboardpatches/extension/clipboard/settings/
  GboardClipboardSyncSettingsSection.java      # WebDAV 同步设置分区
patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/webclipboard/
  GboardWebClipboardCapturePatch.kt            # onWindowShown / onWindowHidden 字节码挂载
patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/
  RuntimeAbi.kt                                # WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_ON_WINDOW_{SHOWN,HIDDEN}
patches/src/main/resources/gboard/gboard-port-product-catalog.json / .sha256
                                               # runtime_calls 中的两条新增 ABI 与校验和
extensions/extension/src/main/settings-text/values*/gboard_settings_strings.xml
                                               # WebDAV 文案（所有语言目录）
```

测试资产：`WebDavClipboardStateTest.java`、`WebDavClipboardSyncTest.java`、
`GboardClipboardSettingsFeatureTest.java`、`GboardWebClipboardCaptureBootstrapFailureBoundaryTest.java`
（均在 `extensions/extension/src/test/.../webclipboard` 或 `clipboard` 下）。

### 3.3 保护性测试（合并后必须全部通过）

- `patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/features/webclipboard/GboardWebClipboardRuntimePreservationTest.kt`
  对 webclipboard runtime Java 目录、portal 资源、`web-clipboard-res`、非 capture patch、
  settings runtime 做 SHA-256 固定。任何对受保护目录（含 `GboardWebClipboardCaptureBootstrap.java`）
  的本地或上游改动都会使该测试失败，需要有意识地复算并刷新 pin 常量。
- `patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardWebClipboardPatchRegistrySourceTest.kt`
  固定 Web Clipboard patch 的名称、描述、依赖、目标版本与 binding。
- `patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/features/clipboard/GboardClipboardTargetSourceContractTest.kt`
  固定剪贴板目标源码契约；上游 `v5.1.0` 修改了该文件，需保留双方断言。

**刷新 pin 的前提**：先逐文件确认上游改动没有删除 / 弱化 WebDAV 逻辑，再更新 SHA 常量，
并在提交说明中写明原因。禁止为了让测试通过而删除本地 WebDAV 代码或放宽断言。

## 4. 同步操作步骤

1. 确认工作区干净：`git status --short` 应无输出；从当前 `main` 建分支，例如
   `git switch -c sync/upstream-v5.1.0`。
2. 添加 / 更新上游 remote：
   ```bash
   git remote add upstream https://github.com/jasonwu1994/Gboard-patches.git  # 已存在则跳过
   ```
3. 获取上游版本。**不要直接 `git fetch upstream --tags`**：本地已有 `v5.1.0` tag 且指向不同提交，
   会触发 tag clobber 错误。用显式 refspec 映射到远程跟踪分支：
   ```bash
   git fetch upstream --no-tags
   git fetch upstream refs/tags/v5.1.0:refs/remotes/upstream/v5.1.0
   git log --oneline 4eedbb7..refs/remotes/upstream/v5.1.0   # 审阅将要引入的提交
   ```
   （可选：先 `git tag local-v5.1.0 v5.1.0 && git tag -d v5.1.0` 重命名旧本地 tag，再正常 fetch。）
4. 合并：`git merge --no-ff refs/remotes/upstream/v5.1.0 -m "Merge upstream v5.1.0"`。
5. 逐个解决冲突，原则见第 5 节。重点冲突面：
   `GboardWebClipboardCaptureBootstrap.java`、`GboardClipboardRuntimeSupport.java`、
   `GboardClipboardLoaderHookAdapter.java`、`GboardClipboardUiHookAdapter.java`、
   `GboardClipboardSyncSettingsSection.java`、`GboardWebClipboardCapturePatch.kt`、
   `RuntimeAbi.kt`、product catalog、`settings-text/values*`、`ClipboardTargetStubs.java`、
   `GboardClipboardRuntimeBehaviorTest.java`、上述三个保护测试。
6. 按第 3.1 节清单人工验证 WebDAV 行为仍完整；刷新必要的 SHA pin。
7. 按第 2 节更新版本号到 `5.3.0.5`（四个位置 + 计划中的 tag）。
8. 更新 `CHANGELOG.md`：合并上游 v5.1.0 的 release notes 与本地 WebDAV 变更说明，保持中英双语；
   同步更新 `patches-bundle.json` 的 `description`。
9. 构建与测试（需要 Morphe GitHub Packages 凭据 `gpr.user`/`gpr.key` 或 `GITHUB_ACTOR`/`GITHUB_TOKEN`）：
   ```bash
   ./gradlew test
   ./gradlew :patches:buildAndroid generatePatchesList
   ```
   确认 `patches-list.json` 与 `gradle.properties` 版本一致，`patches-bundle.json` 未被覆盖。
10. 提交、打 tag `v5.3.0.5`、推送 `origin`；由 `.github/workflows/release.yml` 自动发布。

## 5. 冲突处理原则

- 同一文件被双方修改时，**做三方合并，保留双方意图**：上游的新功能 / 修复 + 本地的 WebDAV 钩子、
  设置项、文案、测试。严禁 `git checkout --theirs` 或整文件采用上游版本。
- 上游 `v5.1.0` 改动了 `GboardWebClipboardCaptureBootstrap.java`、`ClipboardTargetStubs.java`、
  `GboardClipboardRuntimeBehaviorTest.java`、`GboardClipboardTargetSourceContractTest.kt` 等
  与本地 WebDAV 重叠的文件：必须保留本地新增的 `onWindowShown` / `onWindowHidden` 生命周期入口
  及对应 `RuntimeCallId`、product catalog 中的 `runtime_calls` 条目和 `.sha256` 校验和。
- 若上游新增支持新的 Gboard 目标版本 / binding，按上游方式更新目标清单，但不要移除 WebDAV 挂载点。
- 打 tag 前再次核对：版本号遵循第 2 节规则（四段式），且旧的本地 tag `v5.1.0`～`v5.1.3`
  不再作为发布 tag 使用，避免与上游同名 tag 混淆。

## 6. 完成检查清单

- [ ] 上游 `v5.1.0` 的所有非冲突改动都已合入（第二排工具列自动收起、Frosted Glass 新页面等）
- [ ] WebDAV 设置分区、状态文件 / 图片同步、onWindowShown/onWindowHidden 策略均保留
- [ ] 三个保护性测试通过；若刷新 pin，已记录原因
- [ ] `gradle.properties`、`patches-list.json`、`patches-bundle.json`、tag 均为 `5.3.0.5`
- [ ] `CHANGELOG.md` 与 bundle 描述包含上游 + 本地两部分变化（中英双语）
- [ ] `./gradlew test` 与 `./gradlew :patches:buildAndroid generatePatchesList` 成功
- [ ] 推送 origin 并确认 release workflow 通过
