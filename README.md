# 拾价 · Android 端云联动比价

拾价在手机已登录的京东、淘宝和拼多多中查价。GPT 理解需求，决定搜索顺序、查看哪件商品和补查哪些规格。端侧 MiniCPM 在临时虚拟副屏中辨认操作目标并提取页面信息，拾价核对窗口和控件后执行操作。

**直接查商品名**　自动比价需要 GPT 连接、本机 MiniCPM 和副屏权限。未保存 GPT 连接时，发送会打开连接页并保留草稿。完成本机配对后，只要无线调试可用，下一轮会尝试自动重连。无需额外安装 Shizuku。

**当前验证进度**　京东已有切换规格并核实价格的真机记录。淘宝和拼多多尚未在同一轮完成规格核价，目前没有三平台最低价结论。公开网页 GET 和授权商品接口仍处于评估阶段。

[需求与代码改动](需求与本地改动.md) · [真机及构建验收记录](CHECKS.md) · [HTTP 取价方案与样本](HTTP-PRICING.md)

## 自动比价如何核实价格

**列表标价只用于挑选待核实的商品。** 例如，标题写着「猪肉脯 500 克」，列表显示 ¥12.90，这个价格可能只对应 100 克装。拾价不会把它记作 500 克的报价，也不会据此折算每 100 克价格。

1. MiniCPM 在副屏中选择搜索入口。拾价输入并回读搜索词，提交后把当前页面的商品摘要交给 GPT。GPT 可以选择一件商品查看详情，或结束本页核对、继续查找。
2. 核对同一商城时，副屏保持打开。GPT 根据已选规格、页面价格和可见选项决定下一步，优先核对指定的重量或型号。每件商品最多尝试切换三次。如果要求切换后核价却未成功，在能安全返回原列表且操作次数和时间允许时，GPT 可另选商品，每个平台最多核对三款。
3. MiniCPM 读取选中项和对应价格。拾价再次读取页面，确认规格和价格稳定后才记录。该商城核对结束后释放副屏。执行记录可查看模型响应及各平台进度。
4. GPT 只对核实过的详情页报价进行终审，按同款同规格分组。证据充分时，报告分别列出本轮样本最低价和每 100 克最低价。重量不明确时不折算，边角料、试用装等不同形态单列参考。没有核实到价格时，报告会说明无法比价。

## 开始使用 0.4.4（versionCode 11）

1. 在 ARM64 手机上安装 `dist/Shijia-0.4.4.apk`。建议预留 5 GB 存储空间。可直接覆盖此前同签名的正式版。自动比价需要 Android 14 或更高版本，且系统和目标商城允许独立副屏。请先在日常使用的 Android 用户下登录三家商城。
2. 输入「帮我比一比 PS5 国行光驱版」。如尚未保存 GPT 连接，按提示添加 OpenAI API Key，或使用自己的[个人后端](relay/README.md)。输入后会自动获取可选模型。升级会读取已加密保存的 GPT 连接，旧版本的外部视觉服务和副屏令牌不再使用。
3. 在「副屏权限」点「开启配对通知」并允许通知。若系统已禁用通知，请在拾价的应用通知设置中允许通知及「本机副屏配对」。返回后，若还在拾价页面，点「打开无线调试」。手机连接可信 Wi-Fi 后，在开发者选项的「无线调试」页选择用配对码配对设备。**保持系统弹窗打开**，下拉并展开拾价通知，点「输入配对码」直接回复最新的 6 位数字。收到结果后再回拾价，在系统无障碍设置中开启「拾价 · 副屏比价」。只需安装拾价，已授权的外部 Shizuku 也可以继续使用。

   - **没有通知时**，先点「分屏打开设置」。若系统未自动分屏，请手动分屏或使用小窗，让设置和拾价同时可见，随后生成新码。只有小窗未被系统识别时才需要确认两个窗口都可见。
   - **未找到本机配对窗口时**，请先检查系统配对弹窗是否还在。通过最近任务全屏切换应用会让部分系统关闭弹窗并停用本次配对。请重新生成配对码，留在弹窗中完成通知回复。若始终未能发现窗口，请确认 Wi-Fi 和无线调试仍开启。参见 [Android 设置的配对窗口处理](https://android.googlesource.com/platform/packages/apps/Settings/+/refs/heads/main/src/com/android/settings/development/WirelessDebuggingFragment.java#240)。
   - **0.4.2 提示无法建立加密连接时**，请直接覆盖升级，关闭原配对弹窗，再从拾价申请一次新配对。新配对自动使用独立的新签名凭据。已成功配对的手机继续使用原凭据。若仍有提示，反馈文字和末尾的错误编号即可，不要发送含有配对码的截图。
   - **已经配对时**，请先点「重新连接」，无需重复输码。仅在系统要求重新授权或移除了已配对设备时，再忘记并重新配对。

   拾价会自动发现本机服务、检查连接、创建并释放空白副屏。配对成功后会在下次查价时尝试重连，仍需保持无线调试可用。手机重启、Wi-Fi 变化或系统移除配对记录后，可能需要重新开启或配对。详见 [Android 无线调试](https://developer.android.com/tools/adb#wireless) 和 [Android 17 无线连接变化](https://developer.android.com/blog/posts/introducing-fast-and-reliable-wireless-debugging-with-android-debug-bridge-adb-wi-fi-2-0)。
4. 首次查价会自动解包并校验内置 1B 模型及视觉投影，约 1.78 GB。任务期间可在主屏使用其他应用，请保持手机解锁，避免同时打开正在查价的商城。可在执行记录中查看进度、暂停或结束，也可允许通知后通过通知栏停止。
5. 点击「查看完整报告」查看报价、规格、店铺及可用的本地证据。点「副屏补查」可指定平台重新核对。也可用「手动记价」离线记录和排序，无需 GPT 或副屏授权。

**授权和停止条件**　拾价通过同一 Android 用户的独立显示屏沿用商城登录状态，不复制账号或登录文件。系统对[跨屏启动](https://source.android.com/docs/core/display/multi_display/activity-launch)有权限和应用兼容性限制。缺少副屏或无障碍授权、商城拒绝启动、窗口无法确认时，拾价停止相关操作并提示原因，不会退回主屏采集。商城自身的弹窗、重定向和单实例行为仍可能影响主屏。锁屏、退出任务、遇到登录、验证或交易页面时会中止对应操作。请自行在商城中完成验证后重试。

## 两个模型分别设置

- 「GPT 连接」设置负责规划、比较和回答追问的模型。输入凭据约 0.6 秒后获取[账号可见模型](https://developers.openai.com/api/reference/resources/models/methods/list)，请选支持 Responses 和结构化输出的型号。主动附图需要支持图片输入。个人后端应使用 HTTPS 和独立令牌。
- 「更换本机模型」只改变副屏执行模型。点「下载」后由拾价自动校验、切换并记住选择。下载可以暂停再继续，切换不会清除或停用 GPT 连接。

| 本机执行模型 | 安装方式 |
| --- | --- |
| MiniCPM-V 4.7 1B | 正式版内置，默认选用 |
| Qwen3-VL 4B Instruct | 下载约 3.33 GB |
| MiniCPM-V 4.7 35B-A3B | 下载约 22.29 GB，部分手机内存不足 |

## 权限、数据和费用

- 内置连接使用 [LibADB Android](https://github.com/MuntashirAkon/libadb-android) 及系统无线调试，自动发现仅匹配当前手机的地址，无需手填端口、后台地址或本地服务密钥。配对码只用于本次授权，不进入聊天记录。设备身份由 Android Keystore 单独保存。系统调试权限较大，用完可关闭无线调试。在「副屏权限」可断开并忘记配对。在系统无线调试的已配对设备中移除 Shijia 可撤销系统授权。
- 内置连接与已有的 [Shizuku UserService](https://github.com/RikkaApps/Shizuku-API#user-service) 共用副屏操作代码。临时进程只接受创建测试屏、启动三家商城之一、定向返回或关闭显示屏。不为模型提供任意命令或网络地址入口。无障碍服务只对目标商城的指定副屏窗口进行本轮搜索、打开商品、滚动及查看规格，不领券、加购、下单或支付。
- GPT 会收到最近对话、用户主动附加的图片、商品要求及必要的标题、店铺、规格、价格与优惠摘要。副屏原图、完整节点树、登录数据和可操作的控件编号不会发送给 GPT。GPT 只能从当前允许的搜索、查看详情、补查可见规格、结束本页核对或比较等操作中选择。购物页可能含个人信息，文本过滤无法保证识别所有敏感信息。请勿在聊天或图片中附带密钥、验证码、地址或支付信息。
- 对话、报价和截图暂存于进程内存，截图缓存最多 32 张、约 20 MB。新对话会清除会话。向 GPT 发出的请求使用 `store=false`，上游处理见[数据说明](https://developers.openai.com/api/docs/guides/your-data)。配置个人后端时还需考虑该后端的数据处理方式。
- GPT 凭据、服务地址和型号使用 AES-256-GCM 加密，写入不备份的应用私有目录，密钥由 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 管理。清除凭据不影响本机模型，也不会撤销服务端密钥。拾价允许截屏，输入密钥时仅显示圆点。设备直连存在风险，长期使用建议选个人后端。
- [OpenAI API 计费](https://developers.openai.com/api/docs/quickstart)与 ChatGPT 订阅分开。一次查询最多搜索三家商城。需求分析、选择商品、补查规格和终审会多次调用 GPT，具体次数随页面和选项变化。附图、链接解析和追问可能产生额外请求，已发出的调用可能计费。普通比价不通过公开网页搜索代替商城查价。
- 所有商品价格都是本轮采集的页面参考价。只有同款同规格才能可靠比较。筛选结果、个人优惠、库存、运费、可信店铺标识和最终结算金额仍需自行确认。商品无法验证时不会补造价格。
- 报价数字使用 [Plus Jakarta Sans](https://github.com/google/fonts/tree/main/ofl/plusjakartasans)，[字体授权](app/src/main/assets/licenses/plus_jakarta_sans/OFL.txt)随包提供。后续公开发布需重新评估[无障碍服务使用要求](https://support.google.com/googleplay/android-developer/answer/10964491?hl=zh-Hans)、各平台授权与数据处理方案。

## 构建和复测

开发栈为 Kotlin 2.0.21、Jetpack Compose、AGP 8.7.3、Gradle 8.9 和 JDK 17。Android minSdk 30，compileSdk 和 targetSdk 均为 35。Windows 当前工作区内有独立工具链，源码压缩包不含工具链、缓存或签名密钥。

### 生成内置模型正式版

使用 PowerShell 7、JDK 17、Android SDK 35、Build Tools 35.0.0、NDK 26.2.11394342 和 CMake 3.22.1。本机已有依赖缓存和正式签名时，在项目根目录运行以下命令。

```powershell
.\package-local.ps1
```

仓库用 Git LFS 管理 [默认模型](models/default/)，两份文件共 1,782,121,664 字节。克隆后可运行 `git lfs pull`。如果下载的是源码压缩包，或目录里只有 LFS 指针，可运行 `pwsh -File .\prepare-models.ps1` 从 [OpenBMB 固定版本](https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/tree/e81247fa2eac0d99e43aeac55da199221959af15) 补齐。正式打包脚本也会自动执行此检查，已校验的文件可离线复用。模型许可和校验值见[第三方说明](app/src/main/assets/licenses/offline/NOTICE.txt)。

本地打包会自动执行 [TLS 客户端证书自检](tools/tests/tls-client/README.md)，复用 Robolectric 的 Conscrypt 桌面测试依赖。签名后会[检查 APK 中的配对和副屏入口](tools/tests/check-display-dex.ps1)。检查详情和未覆盖的手机场景见[验收记录](CHECKS.md)。

`assembleRelease` 会将两个模型文件以未压缩形式放入 `assets/bundled/`。签名脚本会复验 APK 内部模型的大小、SHA-256、原生库、签名和对齐，再输出 `dist/Shijia-0.4.4.apk` 和校验文件。项目路径包含中文时，请使用 `build-local.ps1` 或 `package-local.ps1`，构建期间脚本临时分配盘符以兼容原生编译器。

### 在同一 Wi-Fi 下传文件

在 Windows 项目根目录运行 `pwsh -File .\dist\tools\LanDrop\build.ps1`，打开生成的 `dist\轻传.exe`，选择要传的文件并开始分享，用手机扫码下载。工具使用局域网 HTTP，请只在可信网络使用，传完停止分享。仅传本版 APK 时，也可在已安装 Node.js 和 npm 的电脑上运行 `dist\扫码传拾价.cmd`。仓库保留传输工具源码，APK、EXE 和签名密钥保留在本机。

### 独立的调试预览版

设置 `JAVA_HOME` 和 `ANDROID_HOME`，确保预览打包时使用与构建时相同的 `ANDROID_USER_HOME`。

```powershell
.\prepare-models.ps1
.\gradlew.bat -PbuiltinPreview :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
.\bundle-preview.ps1 -Output dist/Shijia-Rebuilt.apk
```

调试构建默认保持轻量。预览版打包脚本写入两个未压缩的资源，完成对齐、调试签名和包内文件复验。脚本不会覆盖已有文件，重复打包时可用 `-Output` 指定新文件名。

### 常规构建与原版签名

```powershell
.\self-check.ps1
.\build-local.ps1 --offline assembleDebug
.\build-local.ps1 --offline :app:lintVitalRelease
.\package-local.ps1
```

在新电脑配置上述工具后，运行 `.\prepare-models.ps1` 和 `.\build-local.ps1 assembleDebug testDebugUnitTest assembleRelease`。首次构建需要网络获取依赖。个人签名脚本需要 Windows、PowerShell 7 及原签名文件。

## 覆盖升级

0.1.0、0.1.1、0.2.0、0.2.1、0.3.0、0.3.1、0.4.0、0.4.1、0.4.2、0.4.3 和 0.4.4 的包名均为 `cn.bijia.app`，版本代码依次为 1、2、3、4、5、6、7、8、9、10、11。调试预览版 `cn.bijia.app.preview` 可以与正式版并存。

正式版签名证书 SHA-256 为 `d8e7d406a6d8b3c22125ab6ecafb66ede09efc55649fa21592dcae3ef00f05af`。后续版本请递增 `versionCode` 并更新 `versionName`，使用 `.\package-local.ps1` 出包。脚本会验证包名、版本和证书，缺少原密钥时停止。运行 `.\package-local.ps1 -CheckOnly` 可试签，保留已发布的 APK。调试包使用不同证书，无法覆盖个人签名版。

**不要删除或公开 `.local/signing`。** 其中 `shijia.p12` 保存签名密钥，`password.dpapi` 保存受[当前 Windows 用户保护的口令](https://learn.microsoft.com/en-us/dotnet/api/system.security.cryptography.dataprotectionscope)。源码压缩包不含它们。重装系统或迁移电脑前，在原用户环境中先完成可独立恢复的加密备份并验证。单独复制这两个文件不能保证在新环境恢复。参见 [Android 更新条件](https://developer.android.com/google/play/app-updates)。

`self-check.ps1` 每次重新运行界面及单元测试，截图保存在 `app/build/phone-check/`，报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。如已配置 Node.js，还会运行可选后端测试。新电脑首次拉取依赖可运行 `.\self-check.ps1 -OnlineDependencies`。运行时不需要手机或安卓模拟器。对话测试只向测试进程的本机回环服务发送虚构数据，使用临时测试证书，未打入正式包。
