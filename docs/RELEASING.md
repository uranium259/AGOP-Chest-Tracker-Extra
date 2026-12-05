# 发布流程（GitHub Release）

本仓库使用 `tools/gh_release.py`（Python，仅标准库）和 `tools/release.ps1`（PowerShell
包装）发布 GitHub Release。发布对象：`uranium259/fk-chest-checker`。

发布采用「轻量 tag + 草稿 release + 校验后发布」流程：

1. 本地预检：版本号三处一致、jar 存在并记录 SHA-256、提取 CHANGELOG 段落。
2. git 预检：工作树干净、本地 HEAD 与远端 `main` 一致、token 有推送权限。
3. 创建轻量 tag `vX.Y.Z`（不创建 annotated tag 对象）。
4. 创建 **draft** release，说明文字取自 `CHANGELOG.md` 对应版本段落。
5. 上传 `jar` 和源码 zip（`git archive`）。
6. 以名称/大小校验 assets。
7. 把 draft 改为 published，再通过 API 复核 tag 与 assets。

> 0.3.x 试点规则：每个 tag 都建 release；tag 名称固定为 `vX.Y.Z`（例如 `v0.3.1`）。
> 发布工具本身**不会** git commit / push，也不会修改 `build.ps1`。

## 前置条件

- Python 3.9+（本机 Python 3.14 已验证）、Git、PowerShell。
- 已构建出对应版本的 jar：`build/agop-chest-tracker-extra-<version>.jar`。
- 版本号三处一致：
  - `build.ps1` 中的 `$ModVersion = 'X.Y.Z'`；
  - jar 内 `fabric.mod.json` 的 `version`（由 build.ps1 校验）；
  - `CHANGELOG.md` 中存在 `## X.Y.Z`（也接受 `## vX.Y.Z` / `## [X.Y.Z]`）。
- 发布提交已推送到 `origin/main`：tag 必须指向**已推送**的 HEAD，否则预检会报
  `local HEAD ... does not match origin/main`。
- 工作树干净（`git status --porcelain` 为空）。仅 `--dry-run` 可在脏工作树时加
  `--allow-dirty` 预览。

## Token 权限

脚本按以下顺序读取 token：

1. 环境变量 `GITHUB_TOKEN`（优先，适合 CI / 临时覆盖）；
2. 默认文件 `C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\.secrets\github_token.txt`
   （可用 `--token-file` 或 `-TokenFile` 指定其他路径）。

所需权限（二选一）：

- **Fine-grained PAT**：仓库 `uranium259/fk-chest-checker` 的
  **Contents: Read and write**（创建 ref、release 和上传 asset 都走此权限）。
- **Classic PAT**：`repo` scope。

Token 只用于请求头，不会写入仓库或日志；预检会调用
`GET /repos/uranium259/fk-chest-checker` 检查 `permissions.push`，并提示权限不足。
不要将 token 写入本仓库、脚本或文档。

## 命令

在仓库根目录 `fk-chest-checker/` 执行。

预检预览（只发 GET，不写远端；脏工作树时允许，但必须带 `-AllowDirty`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -DryRun -AllowDirty
```

正式发布（要求工作树干净且 HEAD == origin/main）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1
```

等价地直接调用 Python：

```powershell
python .\tools\gh_release.py --dry-run
python .\tools\gh_release.py
python .\tools\gh_release.py --verify
```

常用参数：

| 参数（ps1 / py） | 含义 |
| --- | --- |
| `-Version X.Y.Z` / `--version` | 显式指定版本；缺省时读取 `build.ps1` 的 `$ModVersion` |
| `-DryRun` / `--dry-run` | 打印完整请求计划，远程写操作一律拦截；GET 仍真实执行 |
| `-Verify` / `--verify` | 只读校验已有 release：tag、draft=false、assets 名称/大小、sha256 |
| `-Retag` / `--retag` | 允许删除并重建已存在的同名 tag（危险，慎用） |
| `-SkipSourceZip` / `--skip-source-zip` | 不生成/上传源码 zip，只发布 jar |
| `-AllowDirty` / `--allow-dirty` | 仅与 `--dry-run` 同时使用 |
| `-VerifyDownload` / `--verify-download` | 发布后额外下载 asset 并核对 sha256（匿名下载公开仓库） |
| `-Name` / `--name` | 自定义 release 标题（默认 `AGOP-Chest-Tracker-Extra vX.Y.Z`） |
| `-TokenFile` / `--token-file` | 指定 token 文件 |
| `--api-base` / `--upload-base` | 仅供本地 mock 测试，覆盖 API 地址，默认 GitHub |

## 产物命名

- jar：`agop-chest-tracker-extra-<version>.jar`（`application/java-archive`）
- 源码 zip：`agop-chest-tracker-extra-<version>-sources.zip`（`application/zip`），
  由 `git archive HEAD` 生成，内容与 tag 指向的提交一致。

release 正文 = `CHANGELOG.md` 对应的版本段落 + 一段 `Assets SHA-256` 记录，例如：

```
### Assets SHA-256
- `agop-chest-tracker-extra-0.3.1.jar`: ed9de3...
- `agop-chest-tracker-extra-0.3.1-sources.zip`: 1da621...
```

## 失败与回滚

脚本在每次写操作后维护事务状态，异常时自动回滚**本次运行**创建的内容：

- 新建的 tag：删除；
- `--retag` 移动的 tag：删除新 tag，并在旧 SHA 上重建原 tag；
- 新建的 release：删除（含已上传 assets）；
- 复用的 draft release：改回 draft，并删除本次上传的 assets（同名被覆盖的旧
  asset 无法恢复，脚本会打印警告）。

退出码：

| 退出码 | 含义 |
| --- | --- |
| `0` | 成功（`--dry-run` / `--verify` 同样为 0） |
| `1` | 发布失败，回滚成功 |
| `2` | 预检失败，未发生本次运行的远端写入 |
| `3` | 发布失败且回滚不完整，需要人工检查 |
| `130` | 被 Ctrl+C 中断，已尝试回滚 |

脚本对 408/429/5xx 和网络错误自动重试（`--retries`，默认 3），并打印 GitHub 返回的
错误体（已脱敏 token）。

## 发布后校验

```powershell
python .\tools\gh_release.py --verify
python .\tools\gh_release.py --verify --verify-download
```

校验内容：`GET /git/ref/tags/vX.Y.Z` 指向 HEAD、release 不是 draft、
assets 名称与大小符合预期；`--verify-download` 额外下载并核对 sha256。
若本地 HEAD 已前进，`--verify` 会提示但不会把 tag 改到新提交。

## 常见错误

- `401`：token 无效/过期；`403`：token 缺少 Contents 读写权限。
- `404`：仓库/ref/release 不存在，或 token 看不到私有内容。
- `422`：参数校验失败（tag 已存在、asset 名称冲突、release 已存在等）。
- `429`：触发速率限制，脚本会按 `Retry-After` 等待后重试。
- 版本不一致：按提示修正 `build.ps1`、`fabric.mod.json`、`CHANGELOG.md`。
- 工作树不干净 / HEAD 与 origin/main 不一致：先完成 commit + push 再发布；
  不要用 `--allow-dirty` 正式发布（该参数只允许配合 `--dry-run`）。

## 0.3.1 发布清单

1. 确认 task-1/task-2 的修改已提交并推送，工作树干净，HEAD == origin/main。
2. 确认 `build.ps1` 的 `$ModVersion`、`fabric.mod.json`、`CHANGELOG.md` 均为 `0.3.1`，
   重新执行 `build.ps1` 得到 0.3.1 jar。
3. 运行 `-DryRun` 预览：确认 tag 目标、CHANGELOG 正文、asset 名称/大小/SHA-256。
4. 去掉 `-DryRun` 正式发布；保存输出的 SHA-256。
5. 运行 `--verify`（可加 `--verify-download`）；打开 release 页面确认正文和附件。
6. 若失败：按回滚输出处理；需要重试时先确认远端没有遗留 tag/release（脚本会自动
   删除本次创建的，但回滚不完整时退出码为 3，需人工处理）。

> 当前状态：工具与文档已完成，0.3.1 的 `--dry-run` 自检通过；由于其他任务仍在修改
> 源码、工作树未提交且 HEAD 尚未推送，**尚未创建任何真实 tag/release**。
