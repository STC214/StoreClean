# StoreClean

StoreClean 是一个面向 Android 应用商店的 LSPosed 模块，用于管理商店设置项和更新顺序。

[下载 2.1.1](https://github.com/STC214/StoreClean/releases/tag/2.1.1) · [模块说明](module/README.md) · [功能清单](FUNCTIONAL_CHECKLIST.md) · [项目需求](CORE_REQUIREMENTS.md)

## 当前版本：2.1.1

- **设置管理**：保留现有设置锁定和隐藏项显示规则。
- **新增开关**：商店新手帮助，以及可按 LSPosed 作用域启用的跨应用推荐开关（包括下载管理小游戏推荐）。天气实时锁定不包含在本次发行 APK 中。
- **更新排序**：当应用商店本身在更新队列中时，将它排到最后安装。
- **商店自更新**：按当前商店的队列和提示点位适配，不以版本号作为启用门槛。仅自动继续已到队尾的商店任务自己的下载后提示，保留 Android 系统确认。

安装、适配范围及设备验收步骤见[模块说明](module/README.md)。

## 构建

### 环境要求

- Python 3.12 或更新版本
- JDK（`javac`、`java`、`jar`）
- Android SDK；构建脚本当前指向 `F:/Android/Sdk`，使用 Android 35 平台和 Build Tools 36.1.0
- 构建正式升级包需存在项目现有签名材料 `module/signing/storeclean-dev.jks`。密钥不纳入版本库。

### 构建命令

在项目根目录先检查输入及本机构建条件，再构建发行包：

```powershell
python -X utf8 tools/build_module.py --check-inputs
python -X utf8 tools/build_module.py
```

| 场景 | 操作 |
| --- | --- |
| 仅验证候选 | 使用 `--stage-only`；产物留在构建目录，不替换发行文件。 |
| 发行新包 | 先提高版本；正式构建不会覆盖同版本 APK。 |
| 只刷新现有版本的源码归档 | 使用 `--refresh-sources`。 |

构建脚本会运行 JVM/fixture 测试并验证产物。发行 APK 位于 `release/`，源码 ZIP、补丁、`.idsig` 和验证 JSON 位于 `analysis/release_artifacts/`，中间产物位于 `module/build/`。

### 构建事务异常

发行提交、源码归档刷新及清理共用同一把锁。替换失败时，脚本会回滚已替换的文件。遇到进程被强制结束、还原失败或锁清理告警时，先检查 `module/build/.release-transaction.lock`、本次构建的 `delivery-backup-*` 和 `destinations.json`，确认事务已停止并核对提交状态后，再清理锁。

## 回退

常规回退是在 LSPosed 中停用模块并重启目标应用进程。设备回退脚本默认仅预览：

```powershell
python -X utf8 tools/rollback_module.py
```

确认目标设备后，按[模块说明](module/README.md)传入设备序列号和 `--apply`。脚本会卸载本模块并结束目标应用进程，不会卸载目标应用或清除其数据。

## 分析与验证

```powershell
python -X utf8 tools/verify_analysis.py
```

该命令复核分析脚本、APK 副本哈希、签名和各已登记版本的必要证据，并更新 `analysis/verification_commands.json`。旧缓存缺少采集哈希、证据发生变动或项目搬家导致命令路径变化时，先运行 `python -X utf8 tools/collect_evidence.py` 重新绑定，再复验。详细命令与结果保存在 `analysis/` 下的 JSON 记录中。

单独运行 `compare_apks.py` 只写预览，正式报告由 `verify_analysis.py` 生成。分析复验的事务锁位于 `analysis/.analysis-reports.lock`，遇到异常时同样应先核对事务状态。

- [APK 静态分析报告](analysis/REPORT.md)
- [运行验证记录](analysis/RUNTIME_VALIDATION.md)
- [1.1.0 兼容记录](analysis/COMPATIBILITY_1.1.0.md) · [历史审查范围](analysis/REVIEW_2026-10-15.md)

旧版商店 `4.126.10`、`4.126.s.1`、`4.126.s.2`、`4.127.11` 使用原有策略：屏蔽左侧水果活动入口、固定 15 个功能设置开关，保留原有安全检测逻辑。2026-10-15，模块 `1.1.0` 已在商店 `4.127.11` 上确认入口消失、开关正常。

## 项目结构

| 路径 | 用途 |
| --- | --- |
| `module/` | 模块源码、Android 清单、资源、fixture 与 JVM 测试。 |
| `tools/` | APK 分析、证据校验、构建和回退脚本。 |
| `analysis/` | 版本比较、分析报告及验证记录。 |
| `store_apk/` | 本地 APK 分析样本。 |
| `release/` | 当前发行 APK。 |
| `analysis/release_artifacts/` | 本地源码归档、补丁、签名旁文件和构建验证记录。 |

## 本地文件与临时产物

原始 APK、发行产物、提取分析目录、构建目录、依赖缓存和签名材料按 `.gitignore` 规则留在本地或排除于版本控制。临时分析下载文件及 Python 缓存不属于项目文档或源码。

`release/` 只保留当前版本 APK。优先使用 `tools/organize_release.ps1` 预览，将旧 APK 和发行旁文件归档到 `analysis/release_artifacts/`，不删除资料；确认目标后再加 `-Apply`。只有明确要删除而非归档时才使用 `tools/clean_release.ps1`，同样先预览再确认。操作不涉及 `store_apk/` 样本。原始 `icon.png` 留在本地，裁剪后的图标资源可纳入版本库。
