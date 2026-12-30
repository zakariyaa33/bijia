# 拾价 · Android 内置模型版

拾价用中文对话发起一次性比价，比较淘宝（含天猫）、京东和拼多多的同款商品。采用普通手机单栏布局，支持浅色和深色模式。没有定时监控、后台常驻比价、自动下单或付款功能。

## 直接开始

1. 在 Android 11 及以上的 ARM64 手机上安装 `dist/Shijia-Builtin.apk`（约 1.85 GB）。包内已有 MiniCPM-V 4.7 1B、视觉投影和推理引擎。首次比价会自动解包并校验约 1.78 GB 的模型文件，安装前建议至少留出 4 GB 可用空间。
2. 打开拾价，输入商品和型号，例如「PS5 光驱版」，点发送。首次按提示在系统无障碍设置中开启「拾价 · 内置版 · 前台核价」，返回后继续。默认模式无需下载模型、填写密钥或安装 Shizuku。
3. 拾价依次在前台打开已安装的淘宝、京东、拼多多，自动输入搜索词并核对页面报价。商城需要联网，登录和验证由你完成。核价期间请勿操作商城，遇到页面无法识别时可查看执行记录。真机成功率和速度仍待验证，详见[本机验收清单](CHECKS.md)。

要换模型，点首页顶部「本机 1B」，选择下载 Qwen3-VL 4B（约 3.33 GB）或 MiniCPM-V 4.7 35B-A3B（约 22.29 GB）。校验通过后自动切换，可随时换回内置版。下载大小不代表运行内存，较大模型可能无法在部分手机上加载。

内置版使用调试签名和独立包名 `cn.bijia.app.preview`，可与旧版 `cn.bijia.app` 并存。覆盖同签名的副屏测试版会保留原有配置。若已配置 GPT，选择本机模型后，GPT 仍参与规划、规格补查与汇总。全新安装默认在本机处理。

## 副屏核价与本机模型切换

以下是可选的高级用法。仅在需要隐藏商城界面时才需要副屏服务。下文的端口、令牌和模型服务说明适用于旧版外部服务模式。

从首页发起一次比价。GPT 解析需求，拾价在手机副屏依次打开淘宝、京东和拼多多，定位搜索框、输入并回读关键词、提交搜索。明确的控件直接操作，入口或商品不明确时由本机视觉模型识别。详情页由本机模型指出标题、店铺、已选规格、价格和可选项的位置，拾价从页面文字提取金额，记录本地截图依据。GPT 根据各平台的记录决定要补查的规格，拾价回到原商品，确认选中项和价格稳定再记价。每轮最多 3 次补查决策，最多补查 6 项，每件商品最多 3 项。

### 第一次连接

1. 先在手机上登录三家商城。按 [Shizuku 使用手册](https://shizuku.rikka.app/zh-hans/guide/setup/) 启动服务，Android 11 及以上可用无线调试，重启手机后需要重新启动。将 Shizuku 权限授予 [Agent-VScreen](https://github.com/kilolonion/agent-vscreen/blob/main/README.zh-CN.md)。
2. 在 Agent-VScreen 打开本机 HTTP 服务，开启 **Agent-VScreen 自己的只读无障碍服务**，确保能读取输入框和焦点。按[接入说明](https://github.com/kilolonion/agent-vscreen/blob/main/API.md)创建允许查看和操作商城的独立 `avs_` 令牌。拾价不接受一次性接入码。记录实际端口，默认 18765。无需授予系统设置操作权限。
3. 按下表在手机加载一款视觉模型，启动只监听 `127.0.0.1` 的本机服务，设置单独的 Bearer 密钥。模型、运行环境和副屏服务需要另外安装。只使用信任且不会转发截图的本机服务。
4. 打开拾价「设置」，保留或选择云端 GPT。关闭「前台核价」，打开「副屏核价」，选择「本机视觉模型」，填写两个端口和各自的密钥。点「测试本机视觉模型」读取随机数字图片并检验 JSON 输出，成功后点「应用设置」。该测试不打开商城。初次执行或换模型后会自动做同样的检查。
5. 发送「帮我查三家商城 iPhone 16 国行 256GB 和 512GB 的全新机价格，按容量分开比较」。任务期间可切回其他应用，系统会显示任务通知，Agent-VScreen 也可能显示进度浮窗。可在拾价内暂停或停止，允许通知后也可从通知栏停止。系统省电限制或回收进程可能中断任务。

### 更换外部服务中的模型

先停止当前任务，在外部推理服务中加载新权重并启动接口，再在拾价高级设置中选择对应一项。外部服务的权重由该服务管理。切换服务或改端口需要重新输入对应密钥。关闭副屏并应用后会清除两套本机连接配置。

| 选项 | 本机运行方式 | 注意事项 |
| --- | --- | --- |
| 旗舰 35B（默认） | [MobiInfer](https://github.com/IPADS-SAI/Mobiinfer-Android/blob/main/Android-App/README.md) 的 MiniCPM-V 4.7 35B-A3B Q3 完整视觉包，开启 Local API | 需兼容的 Hexagon NPU，建议先核对官方设备要求并留足存储空间。单个主模型文件不够。 |
| 轻量 4B | MobiInfer 的 Qwen3-VL-4B-Instruct Q4_K_M 和视觉投影，合计约 3.3 GB | [Dense 模型服务](https://github.com/IPADS-SAI/Mobiinfer-Android/blob/main/Android-App/MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/LocalApiSettingsController.kt#L567-L574) 受版本及实验性 Dense Server-First 支持限制。无法开启时，可用其他本机兼容服务和「自定义」。 |
| 迷你 1B | [MiniCPM-V 4.7 1B](https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/tree/main) 的 Q4_K_M 和配套 F16 视觉投影，合计约 1.8 GB | 旗舰负载过高时可先试这一档。使用本机 llama-server，设置别名 `minicpm-v-4.7-1b`。文件大小不等于运行内存。 |
| 自定义 | 填本机服务 `GET /v1/models` 返回的精确模型 ID | 需支持 Bearer、`POST /v1/chat/completions`、JPEG 数据 URI、非流式 JSON 指令输出，响应的 model 要与所选 ID 一致。 |

若手机上已有支持 MiniCPM-V 4.7 的 [llama-server](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)，在模型文件目录下可这样启动 1B 版。先在私有目录 `$HOME/bijia.key` 保存专用随机密钥，单独一行，勿使用云端凭据。端口 8080 被占用时，修改命令和拾价中的端口。

```sh
llama-server --host 127.0.0.1 --port 8080 --api-key-file "$HOME/bijia.key" \
  --alias minicpm-v-4.7-1b -m MiniCPM-V-4_7-1B-Q4_K_M.gguf \
  --mmproj mmproj-model-f16.gguf -c 4096 --jinja \
  --chat-template-kwargs '{"enable_thinking":false}'
```

### 结果与隐私

- 副屏模式跳过公开比价和旧版前台自动操作。GPT 收到对话、你主动选择的图片，以及副屏整理出的商品、店铺、选项、报价、优惠和价格原文。拾价只将副屏截图发往指定的本机视觉服务。Agent-VScreen 与推理服务各自的记录策略由对应应用管理。
- 详情页显示金额作为参考价，不能保证优惠资格或最终结算价。此模式不执行领券、加购、提交订单和付款。报告中可切换规格查看，遇到验证、登录、无法确认商品或缺少可读节点时，查看「执行记录」了解停止原因。请勿在主屏同时使用正在核价的商城。
- 本机模型和副屏服务不可用时会显示失败原因。不会无提示换模型、把副屏截图转发至云端或接管主屏。若要切回原有公开比价流程，关闭「副屏核价」并应用设置。

## 旧版 0.2.1 的安装和云端比价

1. 将 `dist/Shijia-0.2.1.apk` 复制到手机并安装。已安装本项目 0.1.0、0.1.1 或 0.2.0 签名版时直接覆盖，保留应用设置。支持 Android 11 及以上，未要求 Root。系统或厂商可能对侧载应用及其无障碍服务施加额外限制。若系统不允许启用，可只用网页和截图方式。
2. 首次打开时可以先点「手动记价」，输入一条真实报价，点「记一笔」再加一条同款报价，查看无需联网的排序、单位价格和试算。点右上角新对话可清空记录。
3. 点右上角设置或首页「连接 AI 模型」。选择 OpenAI 直连，填入自己的项目 API Key，等待模型列表出现。点模型名称可按 ID 搜索选择，再点「应用设置」。若已经填好比价问题，按钮会显示「应用并发送」。应用设置后会加密保存本次连接，以后打开自动恢复。旧版本只在内存里使用密钥，升级后需再填一次。不要将任何密钥、密码、验证码或支付资料发进聊天。设备直连有凭据暴露风险，长期使用建议选「个人后端」，参见 [代理说明](relay/README.md) 和 [OpenAI 密钥安全建议](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety)。
4. 输入「帮我比较 PS5 的价格」。根据追问逐项确认型号、地区、成色、套装和数量。也可以发商品截图，或粘贴三家商城的商品链接。仅有口令、短链依赖脚本、购物页面要求登录，或链接不含所选规格时，需补充文字或截图。
5. 点击「智能比价」可以手选快速、标准或深度。任务中可补充要求，原任务会停止并重新查价。暂停会阻止继续采集或执行后续步骤，已经发出的请求可能仍产生费用。
6. 点「查看完整报告」筛选平台和可信渠道。如果存在已核实价格，报告默认只显示这一组，取消「仅核实结算」可查看全部。点「详情与依据」查看价格原文、优惠条件及关键截图。来源链接有商品 ID 时直达商品，缺少链接时改为搜索商品名称。
7. 要增加同款证据，先选一张截图，再点「补充到当前报告」。继续发送文字可询问差价原因、调整筛选或重新比较。价格变化、组合装、地区补贴、付费会员条件和售后都需核对。

### 本机保存与截屏

- 只保留最后一次应用的连接。API Key 或个人后端令牌、服务地址和所选模型一起用 AES-256-GCM 加密，写入应用私有的不备份目录。加密密钥由 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 管理，算法选用参考 [Android 密码学指南](https://developer.android.com/privacy-and-security/cryptography)。未设置额外解锁步骤，能使用已解锁手机的人也可以在拾价里调用该连接。
- 下次打开即可使用。设置页显示「已在本机加密保存」，不会把已保存的密钥填回编辑框。输入新凭据并应用即可替换。选择「清除已保存的凭据」可删除本地记录和对应加密密钥，不会撤销服务端 API Key。清除应用数据、卸载重装或设备密钥失效后需要重新填写。
- 加密失败时不会改为明文保存。若无法读取，请重新填写并应用，必要时先清除已保存的凭据。更换服务需要重新输入对应凭据，原始密钥不会自动转发给其他地址。
- 拾价允许对设置、报价详情、弹窗和核价截图预览截屏。输入密钥时仅显示圆点。商城或系统独立设置的截屏限制仍然生效。截图、录屏、投屏或分享前，请确认个人信息、优惠及地址等内容已遮挡。

### 模型选择

- 输入凭据停顿约 0.6 秒后，拾价自动请求当前服务的 [模型列表](https://developers.openai.com/api/reference/resources/models/methods/list)。切换账号会清空旧列表，切换服务会清空令牌。可点击刷新图标重新加载。
- 优先保留列表中仍可用的上次选择。首次默认值为 `gpt-5.4-mini`，如不在返回结果中，需要自行选择。列表包含账号可见的模型，部分模型可能不支持 Responses、图片、网页搜索或结构化输出。实际使用失败时请换模型。
- 个人后端地址应以 `/responses` 结尾，例如 `https://你的域名/v1/responses`，模型列表来自同一服务的 `/v1/models`。仅使用个人后端专用令牌。接口未开放、临时不可用或列表为空时，可以重试或手填模型 ID。密钥被拒绝时请先重新填写凭据。读取列表不会上传商品图片，也不会发起比价。
- 报价数字使用 [Plus Jakarta Sans](https://github.com/google/fonts/tree/main/ofl/plusjakartasans)，[字体授权](app/src/main/assets/licenses/plus_jakarta_sans/OFL.txt)随包提供。

### 连接费用

[OpenAI API 与 ChatGPT 订阅分开计费](https://developers.openai.com/api/docs/quickstart)，符合条件的订阅可以查看[可领取的 API 额度](https://developers.openai.com/api/docs/guides/chatgpt-api-credits)。本应用不会读取手机上的 ChatGPT 登录状态。未代为创建密钥、开通付费服务、绑定组织或部署到外部服务器。

每轮通常会发出一次需求分析和三家商城各一次公开检索请求。链接解析、识图、每帧前台核价及追问可能增加调用。快速、标准、深度每平台请求的搜索工具调用上限分别为 1、2、5 次，候选报价上限分别为 2、4、7 条。真实计费、可用地区、额度和模型权限以项目为准。

## 前台核价和隐私

前台核价默认关闭。先在商城完成登录。设置中阅读并同意说明，在系统无障碍服务中启用「拾价 · 前台核价」。关闭 App 内开关会停止自动切换，撤销系统权限需到系统设置中操作。公开网页无法确认账号到手价，开启后可能依次切到三家商城。也可在报告中只选择一家核价。

- 悬浮条支持「暂停」「继续」「接管」「回助手」「跳过」和「结束」。点击状态文字可切换悬浮条的位置。手动接管时，打开目标购物页面，等待页面稳定，点击「读取」。读完可点「完成」前往下一家。手动等待有倒计时，暂停过久将结束任务。
- 本次对话如需免费领券、选规格、加购和进入单件确认订单页，另行开启「允许免费领券和加购」。仅尝试明确标注免费的券和能够核对商品、规格的控件。授权在新对话后失效。不会清空购物车或自动撤销领券、加购。脚本不会自动添加凑单商品、使用积分、开通会员、提交订单或付款。
- 遇到验证或识别不清时请手动接管。操作依赖商城实际开放的可访问节点。若页面阻止读屏、商品规格无法识别，或系统限制后台拉起商城，可改发不含敏感信息的商品截图。没有尝试绕过登录、验证码、支付确认或受保护窗口。
- 仅在核价任务内尝试读取目标商城的购物页。Android 14 及以上尝试截取目标窗口，旧系统仅解析可用文字。页面有登录、密码或安全校验特征时会拒绝采集。识别并非万无一失。原始购物截图可能包含姓名、电话、地址和账号信息，会交给配置的服务处理。若不希望上传，保持前台核价关闭，仅发送已自行处理的图片。
- 对话、报价和截图只保存在会话内存中。截图缓存上限为 32 张和约 20 MB，旧证据可能被逐出。新对话将清除此会话，系统回收应用进程也可能使任务和记录丢失。加密连接记录和前台功能开关会保留在本机。链接解析会访问对应商城的公开网页，未读取其他应用的登录凭据。AI 请求设置 `store=false`，请查看[上游数据说明](https://developers.openai.com/api/docs/guides/your-data)。

## 如何解读价格

| 类型 | 判断依据 | 局限 |
| --- | --- | --- |
| 网页检索 | 限定商城域名，返回的来源中必须包含对应商品 ID | 不能核实个人优惠，网页可能过期，无法确认的条目可能被排除 |
| 购物页面、用户截图、手动录入 | 商品、规格和所见价格 | 只作参考，未核验结算 |
| 已核对结算 | 正在核价的商城确认页、目标商品和规格、单一明确的应付金额，页面节点和提取结果相符 | 不代表已经购买，也不代表平台全量最低价 |

只在本轮样本中分别计算最低价、可信渠道最低价和综合性价比。可信渠道使用自营或官方标识，不能证明正品。系统只在全部候选均有同一计量单位时按单位成本比较，否则用总价并提示核对装量。评分规则在报告中可查看。最低单位价或总价除以候选价格后乘 70，官方渠道加 18 分，结算已核实加 12 分，有风险提示减 10 分。

满减试算单独列出，必须输入尚未扣减该券的商品金额。试算计入凑单支出和额外运费，避免只看券面金额。多券叠加、赠品估值、以旧换新、会员或支付优惠仅能依据页面可见条件给出分析，无法保证找齐隐藏优惠。

## 接入依据和限制

公开检索使用 [OpenAI 联网搜索](https://developers.openai.com/api/docs/guides/tools-web-search)，没有写入任何平台合作密钥。可核对[淘宝客物料搜索](https://jaq-doc.alibaba.com/docs/api.htm?apiId=35896)、[京东联盟](https://jos.jd.com/jdunion)和[多多进宝公开资料](https://commoncdn.yangkeduo.com/pdd_oms/2021-01-12/2e22638bda0b0f77479f89dab1de2988.pdf)。这些产品查询渠道无法单凭手机里的购物 App 已登录这一点，就证明账号的确认页金额。多多进宝资料较早，仅用于了解接口形式。

后台阶段不操作其他 App。系统对[后台启动活动](https://developer.android.com/guide/components/activities/background-starts)有限制，读屏能力参见 [AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService)。[Android 17 的运行时行为](https://developer.android.com/about/versions/17/behavior-changes-all)仍需用真机验证。个人试用版没有经过应用商店审核。将来公开发布前需重新审查[无障碍服务使用要求](https://support.google.com/googleplay/android-developer/answer/10964491?hl=zh-Hans)、各平台授权及数据处理方案。

## 构建和复测

开发栈为 Kotlin 2.0.21、Jetpack Compose、AGP 8.7.3、Gradle 8.9 和 JDK 17。Android minSdk 30，compileSdk 和 targetSdk 均为 35。Windows 当前工作区内有独立工具链，源码压缩包不含工具链、缓存或签名密钥。

### 生成内置版

使用 PowerShell 7，配置好 `JAVA_HOME` 和 `ANDROID_HOME`，安装 Build Tools 35.0.0、NDK 26.2.11394342 和 CMake 3.22.1。安装包和模型文件使用 Git LFS 管理。若拉取后本地仍缺少模型，将[固定版本的 1B 模型文件](https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/tree/e81247fa2eac0d99e43aeac55da199221959af15)中的 `MiniCPM-V-4_7-1B-Q4_K_M.gguf` 和 `mmproj-model-f16.gguf` 放在 `models/default/`。模型来源、校验值和许可见[第三方说明](app/src/main/assets/licenses/offline/NOTICE.txt)。

```powershell
git lfs pull --include="models/default/*"
.\gradlew.bat -PbuiltinPreview :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
.\bundle-preview.ps1 -Output dist/Shijia-Rebuilt.apk
```

Gradle 产生不带权重的中间包。打包脚本核对模型清单，写入两个未压缩的资源，完成对齐、调试签名和包内文件复验。脚本不会覆盖已有文件，重复打包时可用 `-Output` 指定新文件名。

### 常规构建与原版签名

```powershell
.\self-check.ps1
.\build-local.ps1 --offline assembleDebug
.\build-local.ps1 --offline :app:lintVitalRelease
.\package-local.ps1
```

在新电脑使用 Android Studio 打开工程，安装 Android SDK 35 和 Build Tools 35.0.0，设置 JDK 17 后执行 `gradlew.bat assembleDebug testDebugUnitTest assembleRelease`，首次构建需要网络下载依赖。个人签名脚本需要 Windows 和 PowerShell，首次需先构建缓存依赖。

## 覆盖升级

0.1.0、0.1.1、0.2.0 和 0.2.1 的包名均为 `cn.bijia.app`，版本代码依次为 1、2、3、4。签名证书 SHA-256 为 `d8e7d406a6d8b3c22125ab6ecafb66ede09efc55649fa21592dcae3ef00f05af`。后续版本请递增 `versionCode` 并更新 `versionName`，使用 `.\package-local.ps1` 出包。脚本会验证包名、版本和证书，缺少原密钥时停止。运行 `.\package-local.ps1 -CheckOnly` 可试签，保留已发布的 APK。调试包使用不同证书，无法覆盖个人签名版。

**不要删除或公开 `.local/signing`。** 其中 `shijia.p12` 保存签名密钥，`password.dpapi` 保存受[当前 Windows 用户保护的口令](https://learn.microsoft.com/en-us/dotnet/api/system.security.cryptography.dataprotectionscope)。源码压缩包不含它们。重装系统或迁移电脑前，在原用户环境中先完成可独立恢复的加密备份并验证。单独复制这两个文件不能保证在新环境恢复。参见 [Android 更新条件](https://developer.android.com/google/play/app-updates)。

`self-check.ps1` 每次重新运行界面及单元测试，截图保存在 `app/build/phone-check/`，报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。如已配置 Node.js，还会运行可选后端测试。新电脑首次拉取依赖可运行 `.\self-check.ps1 -OnlineDependencies`。运行时不需要手机或安卓模拟器。对话测试只向测试进程的本机回环服务发送虚构数据，使用临时测试证书，未打入正式包。
