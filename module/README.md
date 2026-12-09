# StoreClean 1.1.10

LSP / LSPosed 模块，包名 `io.github.storeclean`，作用域仅为小米应用商店 `com.xiaomi.market`。

## 支持版本

| versionName | versionCode |
| --- | --- |
| 4.126.10 | 40007640 |
| 4.126.s.1 | 40007621 |
| 4.126.s.2 | 40007622 |
| 4.127.11 | 40007661 |
| 4.131.10 | 40008800 |

登记版本的版本名与版本号必须同时匹配，并保留该版本原点位。其他格式正常的 4.x 版本进入自适配：

- 读取当前 APK 的 `function_settings` 与 `recommend_settings`，只匹配已有关闭规则、唯一出现且类型受支持的设置键。忽略菜单项数量、分组和顺序，隐藏但仍在资源中声明的项仍可匹配；未知、重复或类型不符的项跳过锁定。
- 校验共享 `PrefUtils` 读写点位和 AndroidX 布尔偏好接口。锁定在控件挂载时生效，不依赖具体页面类名；独立的业务 getter 可按已有映射绑定，改名或签名变化时跳过，仍能覆盖使用共享读写的路径。自适配不猜测未知的果园启动方法。
- 查无可匹配键时不启用；共享点位验证失败时不只灰显 UI 来冒充锁定。日志 `profile=adaptive schema=per-key` 会列出确认和跳过的键，找不到的业务 getter 单独记日志。两个资源同时改名、设置键改名或读写机制更换仍需补证适配。登记版本名称配上错误版本号不走此兜底。

## 当前实现

1.1.10 新增更新顺序：只对已入队的商店自身更新生效，其他已受理更新未结束时让商店等待，普通更新保持原有顺序。4.131.10 在商店通过队尾复查后，自动继续它自己的下载后安装提示；保留 Android 安装确认，不主动从「发现新版」发起下载，也不开启全局自动升级。4.131.11–4.131.99（versionCode 40008801–40009799）仅在结构校验通过时尝试排序，不启用自动确认。[功能审查清单](../FUNCTIONAL_CHECKLIST.md)。

4.131.10 使用独立的 17-key 功能设置点位校验。原来可见的 15 项中锁定已关闭的 10 项，另将用户指定的果园和详情页视频显示并锁为关闭。应用安全检测、手机清理、应用锁、权限管理、互联升级保持原逻辑。果园专用入口判断和启动方法受控，通用活动入口不受影响。「隐私 → 个性化服务」的开关独立校验并锁为关闭，不影响隐私入口及其他隐私选项。1.1.9 在已登记版本补上重新启用与变更监听保护，4.131.10 预期初始化日志为 `hooks=39 ... profile=snapshot-off-only schema=17 locked=13 revealHooks=7`。

显示规则和锁定规则分开：只跟踪从两个已知设置资源加载的布尔开关实例，跳过重复键，不显示隐藏分类、链接或其他页面的控件。应用原本隐藏的开关显示为只读，不修改其原值；离开或替换页面时恢复其原生显示状态。显示钩子若注册失败，仅回滚显示钩子；锁定无法验证时不报告“锁定成功”，仍可独立验证显示钩子。未创建的控件或整个隐藏分组内的控件不会凭空重建。

此前的 16-key 版本继续使用下列原有策略：

- 隐藏搜索栏左侧活动 `EntranceView`，跳过活动配置/动画绑定并去除该 View 的点击入口；不隐藏搜索框、设置按钮或整个导航容器。
- 阻断果树 SDK 中全部已发现的 `launchOrchard` 重载及 `launchOrchardH5...` 非默认包装入口，并关闭独立果园入口状态；旧样本 5 个重载，新样本 7 个重载及 1 个 H5 入口。
- 导航栏管理、游戏服务管理、其他功能管理共 11 个开关保持关闭。
- 我的页功能管理的手机清理、应用锁、权限管理、互联升级四个开关保持开启。
- “开启应用安全检测”与其他无关设置按原逻辑处理；未额外强制关闭安全检测。
- 受控开关在功能设置页呈禁用状态，防止反向切换。
- 对受控偏好采用运行时读取覆盖和写入拦截，未直接编辑应用商店 APK、偏好文件或数据库。

旧三个样本此前实测或静态核对的基础计数为 34，4.127.11 为 37；1.1.9 在已登记版本新增两项锁定保护，实际计数还取决于显示点位是否完成验证。初始化先检查菜单和解析目标；若某组注册中途失败，则尝试撤销该组已注册的 Hook，并输出错误。

## 安装与真机验收

1. 安装 `release/storeclean-1.1.10.apk`；已安装同签名的旧模块时可直接覆盖更新。
2. 在 LSPosed 管理器启用 **StoreClean 应用商店精简**，作用域仅勾选 **应用商店**。
3. 结束应用商店进程后重新打开，使新版本 Hook 生效；必要时重启设备。
4. 检查 LSPosed 日志中 `[StoreClean] active version=... hooks=...`。旧版确认 `schema=16`，4.131.10 确认 `schema=17 locked=13`；出现 `unsupported version` 或 `initialization aborted` 时，保留日志供定位。
5. 按应用版本分别验收。4.131.10 检查 10 个关闭项灰显、其余原本可见项不受限制；果园和详情页视频应可见、关闭并灰显。进入「隐私 → 个性化服务」确认开关关闭并灰显。旧版另检查活动图标和跳转。
6. 检查搜索、下载、安装、更新正常，安全检测保持原行为。

1.1.10 的 versionCode 为 13，显式设置 `debuggable=false`。应用图标显示于 LSPosed 模块列表与系统应用信息；仍无桌面启动入口和配置界面。为支持直接覆盖更新，沿用现有项目签名；签名材料不随 APK 发布。

2026-10-01，0.1.0 在应用商店 4.126.10 上已获用户确认：活动图标视觉正常屏蔽，受控开关开闭正确且不可操作；主进程日志确认 34 个 Hook 注册成功，所检查日志未见模块初始化错误，崩溃缓冲区为空。详见 `analysis/RUNTIME_VALIDATION.md`。

2026-10-15，1.1.0 已覆盖安装到当前手机，在应用商店 4.127.11 上确认主进程 `hooks=37 profile=registered schema=16`；亮屏首页截图与用户反馈确认水果入口消失，用户另确认设置开关正常。详情见 `analysis/COMPATIBILITY_1.1.0.md`。s.1/s.2、未登记版本、深链阻断、核心业务与设备回退仍需专项实测；初始化日志并非逐项业务验收。

## 回退

普通回退：在 LSPosed 禁用本模块，结束应用商店进程后重新打开；当前进程中的 hook 不会仅因为开关被关闭而立即消失。

脚本回退预览（不执行设备操作）：

```text
python -X utf8 tools/rollback_module.py
```

确认要卸载模块并结束应用商店进程后，指定设备执行：

```text
python -X utf8 tools/rollback_module.py --serial SERIAL --apply
```

将 `SERIAL` 换为实际设备序列号。脚本只卸载 `io.github.storeclean` 并结束 `com.xiaomi.market` 进程，不卸载应用商店、不清除其数据，也不主动打开商店。每次回退（含中途失败）记录在 `analysis/device_checks/rollback-*/rollback-device-verification.json`。

回退脚本目前仅验证了预览路径；运行时回退效果仍待真机验证。

## 构建与证据

使用本机 JDK 与 Android SDK，不依赖 Gradle。构建脚本使用固定 SHA-256 校验的 Xposed API 82，仅作编译依赖，不打入 APK。

```text
python -X utf8 tools/build_module.py --check-inputs
python -X utf8 tools/build_module.py
```

当前构建脚本中的 SDK 路径为 `F:/Android/Sdk`。编译依赖下载地址为 `https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar`，保存到 `module/deps/xposed-api-82.jar`；预期哈希已固定在脚本中。签名文件保留在 `module/signing/`，不进入源代码 ZIP。构建要求已有密钥存在，缺失时停止，不自动生成新证书破坏覆盖更新兼容性。

输出：APK、新增源码 patch、源码 ZIP、逐命令验证 JSON。策略 fixture 验证了基线值、启用覆盖、排除项、存储不变与恢复基线；生产代码回调还通过了明确使用 host fake 的调用测试，覆盖受控读取/写入、排除项放行及入口隐藏/点击清除。它们不运行 Android 页面或真正的 Xposed 引擎，fake 类不进入 APK。

`release/` 存放当前发行 APK；带版本号的源码 ZIP、补丁、验证 JSON 与 `.idsig` 保存在 `analysis/release_artifacts/`。保留历史验证记录，签名证书指纹始终独立校验，不依赖旧 APK 存在。

构建使用独立空目录，验证全部暂存产物后才可提交新版本；当前或已归档的同版本 APK 不会被正式构建覆盖。`--refresh-sources` 仅在编译输入哈希与原构建一致时刷新源码/文档；不会把旧版设备结果写成新版实测。设备检查默认使用清单当前版本，每次输出到 `analysis/device_checks/` 的独立会话目录，不覆盖旧证据。

当前验证 JSON 的产物字段已按新布局更新；历史版本 JSON 和命令输出保留当时的路径，不表示历史 APK 仍存在。目录整理与源码刷新不重建、也不改变当前 APK。

离线复审：先 `python -X utf8 tools/build_module.py --stage-only`，再 `python -X utf8 tools/review_project.py --verification <候选验证JSON>`。复审在运行前后均核对原始构建记录、当前源码（含测试、夹具与脚本）、源码归档和 JVM 编译产物的路径与哈希。缺少这些记录或源码已变更时，先重新构建候选。复审只读取正式分析报告，并将当前证据单独写到 `analysis/reviews/`，不会修改历史记录。需要整理时先运行 `powershell.exe -NoProfile -File tools/organize_release.ps1` 预览，确认目标后再传 `-Apply`，归档旧 APK 和旁文件而不删除。仅在明确要删除旧 APK 时才使用 `clean_release.ps1`。

设备截图记录中的 `completed` 只表示采集流程走完；`ui.verified` 单独表示目标窗口和开关控件已见证。底部验收传入可重复的 `--expect-text` 作可见文本标记，或者用 `--expect-switch "果园入口=off,disabled"` 断言同行开关状态。这两个参数只允许设置采集阶段。截图必须有完整有效的 PNG 块、像素数据和尺寸，只有文件头不会计为成功。覆盖升级前，工具先按验证记录检查 APK 哈希、包名、版本和固定签名，再将经核验的副本交给 ADB。

### 1.1.1 图标更新

使用本机 System.Drawing 裁剪与缩放，不调用图像生成服务。根目录 `icon.png` 原件保持不变，从上半部取 `(112, 0, 608, 608)` 的正方形头肩区域；主图位于 `module/res/drawable-nodpi/icon_portrait.png`，五档图标位于 `module/res/mipmap-*/ic_launcher.png`（48/72/96/144/192 像素）。清单通过 `android:icon` 和 `android:roundIcon` 引用图标。

本地重制（需要原始 `icon.png` 与 Windows PowerShell）：

```text
powershell.exe -NoProfile -File tools/build_icon.ps1
```

源码归档包含裁剪后的图标与脚本，不包含原始 `icon.png`；普通构建直接使用已有图标资源，不需要重新裁剪。1.1.1 尚未安装到手机，管理器和系统应用信息中的实际图标显示仍待设备检查。

新增 APK 时使用 `tools/analyze_update.py --apk APK_PATH --directory analysis/apk_N` 追加证据，不重排旧样本；随后运行版本比较和构建检查。`tools/check_device.py` 记录明确指定设备的基线/升级/观察命令；`--stage before` 要求设备已安装独立模块 APK，并校验备份哈希以及采集前后安装路径和内容一致。只有 `--stage upgrade` 安装模块并结束后重开应用商店；升级在每个操作前后写入检查点，遇到 `in_progress` 或 `unconfirmed` 应先核对设备上的安装状态，不把超时当作未安装。其他设置观察阶段会导航页面。不要把这些命令当作无交互的日志读取。

源码 ZIP 导出模块代码、测试、全部工具脚本及项目说明；复构建仍需本项目的 `analysis/` 证据、`store_apk/` 原件及本机 SDK/编译依赖与签名密钥。`.gitignore` 排除 APK 原件、发行包、提取证据、构建目录、依赖、密钥和缓存，保留源码与分析汇总。

hook 跳过原方法的 API 语义参考：[XposedBridge 官方文档](https://api.xposed.info/reference/de/robv/android/xposed/XposedBridge.html)。本项目 APK 证据见 `analysis/REPORT.md`。
