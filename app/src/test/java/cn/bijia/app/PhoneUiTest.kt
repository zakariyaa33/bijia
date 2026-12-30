package cn.bijia.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import cn.bijia.app.device.DeviceConfig
import cn.bijia.app.device.LocalHttpStub
import cn.bijia.app.device.LocalModel
import cn.bijia.app.offline.ModelStore
import cn.bijia.app.offline.modelPacks
import cn.bijia.app.shop.ShopBridge
import java.io.File
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Launch the real activity with synthetic data. HTTPS requests stay on loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w390dp-h844dp-port-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneUiTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val credentials = AndroidKeyStoreRule()
    // Isolate persisted credentials before the launcher reads them, through activity teardown.
    @get:Rule val rules: RuleChain = RuleChain.outerRule(credentials).around(ui)

    private fun text(label: String) = ui.onNodeWithText(label)
    private fun button(label: String) = ui.onNodeWithContentDescription(label)
    private fun SemanticsNodeInteraction.visible(): SemanticsNodeInteraction {
        if (!isDisplayed()) performScrollTo()
        return assertIsDisplayed()
    }

    private fun awaitMessage(message: String) {
        try {
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (_: ComposeTimeoutException) {
            // Avoid dumping the settings dialog and its password field into logs.
            throw AssertionError("未等到界面显示「$message」")
        }
    }

    private fun send(message: String) {
        ui.onNode(hasSetTextAction()).performTextReplacement(message)
        button("发送").performClick()
    }

    private fun waitForDismissal(label: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty() }
    }

    private fun applySettings() {
        text("应用设置").assertIsDisplayed().assertIsEnabled().performClick()
        ui.waitUntil(10_000) {
            check(ui.onAllNodesWithText("未能加密保存",substring=true).fetchSemanticsNodes().isEmpty()) { "Credential write failed" }
            ui.onAllNodesWithText("连接与设置").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun assertDialogAllowsCapture() {
        ui.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            check(dialog.isShowing)
            val flags = checkNotNull(dialog.window).attributes.flags
            check(flags and WindowManager.LayoutParams.FLAG_SECURE == 0) { "当前弹窗禁止截屏。" }
        }
    }

    /** Construct another view model with no shared in-memory Access instance. */
    private fun restoredAccess(): Access {
        val (previousControl, fresh) = ui.runOnIdle { ShopBridge.onControl to Agent(ui.activity.application) }
        try {
            ui.waitUntil(10_000) { ui.runOnIdle { !fresh.credentialsBusy } }
            check(fresh.credentialError.isEmpty()) { "无法读取已保存的连接。" }
            return fresh.access
        } finally {
            ui.runOnIdle {
                fresh.viewModelScope.cancel()
                ShopBridge.onControl = previousControl
            }
        }
    }

    private fun connect(fixture: LoopbackResponses) {
        button("设置").performClick()
        text("个人后端").visible().performClick()
        field(0, fixture.endpoint)
        field(1, fixture.token)
    }

    private fun models(count: Int) = "可选模型 · $count 个"

    private fun checkHome() {
        text("今天想买").assertIsDisplayed()
        text("点什么？").assertIsDisplayed()
        text("PS5 光驱版").assertIsDisplayed()
        text("整箱纯牛奶").assertIsDisplayed()
        val example = text("降噪耳机").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val send = button("发送").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        check(example.top >= send.bottom) { "最后一个示例应在发送按钮下方，两者不能重叠。" }
    }

    private fun snapshot(name: String, dialog: Boolean = false) {
        ui.waitForIdle()
        val screen = ui.runOnIdle {
            val root = if (dialog) checkNotNull(ShadowDialog.getLatestDialog().window).decorView
                       else ui.activity.window.decorView
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).apply {
                root.draw(Canvas(this))
            }
        }
        try {
            val dir = File("build/phone-check").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screen.recycle() }
    }
    private fun field(index: Int, value: String) {
        ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))[index]
            .visible().performTextReplacement(value)
    }

    @Test fun launchChooseDepthAndUseTheLocalModelBeforeAdvancedSettings() {
        checkHome()
        snapshot("home")
        button("发送").assertIsNotEnabled()
        text("智能比价").performClick()
        text("深度比价").performClick()
        text("深度比价").assertIsDisplayed()
        text("PS5 光驱版").performClick()
        button("发送").assertIsEnabled().performClick()
        text("选择本机模型").assertIsDisplayed()
        text("高级设置").visible().performClick()
        text("连接与设置").assertIsDisplayed()
        assertDialogAllowsCapture()
        text("应用并发送").assertIsNotEnabled()
        text("OpenAI 直连").performClick()
        snapshot("direct", dialog=true)
        text("获取密钥 ↗").assertIsDisplayed()
        ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        text("个人后端").performClick()
        field(0, "http://example.org/v1/responses")
        field(1, "test-only-credential")
        text("应用并发送").assertIsNotEnabled()
        button("关闭").performClick()
        button("新对话").performClick()
        text("清除并新建").performClick()
        button("发送").assertIsNotEnabled()
    }

    @Test fun bundledFirstLaunchSkipsDownloadsAndCloudSetup() {
        val app=ui.activity.application
        val store=ModelStore(File(app.cacheDir,"bundled-test"),open={ error("unexpected network") },
            asset={ error("permission must precede extraction") })
        val agent=ui.runOnIdle { Agent(app,store) }
        try {
            ui.runOnIdle {
                check(agent.localMode && agent.selectedPack==modelPacks.first())
                check(agent.availablePacks==setOf(modelPacks.first().id))
                agent.draft="PS5 光驱版"
                agent.send()
                check(agent.panel==Panel.LocalPermission && agent.draft=="PS5 光驱版")
                check(agent.mode==Mode.Idle && agent.access.token.isBlank())
            }
        } finally { ui.runOnIdle { agent.viewModelScope.cancel() } }
        button("切换本机模型").performClick()
        text("选择本机模型").assertIsDisplayed()
        ui.onNode(hasText("MiniCPM-V 4.7 1B") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        text("Qwen3-VL 4B Instruct").assertIsDisplayed()
        text("MiniCPM-V 4.7 35B-A3B").assertIsDisplayed()
    }

    @Test fun enterTwoRealFormRowsComparePerLitreAndFilter() {
        text("手动记价").performClick()
        text("加入比价报告").assertIsNotEnabled()
        assertDialogAllowsCapture()
        field(0, "全脂牛奶")
        field(1, "同款")
        field(2, "测试甲店")
        field(3, "0")
        text("加入比价报告").assertIsNotEnabled()
        field(3, "26")
        field(4, "4")
        field(5, "L")
        text("加入比价报告").performScrollTo().performClick()
        text("记一笔").performScrollTo().performClick()
        ui.onNode(hasText("京东") and hasAnyAncestor(isDialog())).performClick()
        field(2, "测试乙店")
        field(3, "30")
        field(4, "6")
        field(5, "L")
        text("加入比价报告").performScrollTo().performClick()
        ui.waitForIdle()
        snapshot("summary")
        text("查看完整报告 · 2 条").performScrollTo().performClick()
        text("比价报告").assertIsDisplayed()
        snapshot("report")
        ui.onAllNodesWithText("¥5/L").assertCountEquals(2)
        text("仅核实结算").performClick()
        text("没有符合条件的报价").assertIsDisplayed()
        text("重置筛选").performClick()
        text("样本最低价").performClick()
        text("报价详情").assertIsDisplayed()
        assertDialogAllowsCapture()
        ui.onNode(hasText("测试乙店") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        button("关闭").performClick()
        button("返回对话").performClick()
        text("查看完整报告 · 2 条").assertExists()
    }

    @Test fun deviceSpecSelectionCarriesBetweenSummaryAndReport() {
        ui.runOnIdle {
            val agent=androidx.lifecycle.ViewModelProvider(ui.activity)[Agent::class.java]
            val phone=Offer("京东","测试手机","甲店",1800.0,"128 GB",source="副屏采集")
            agent.plan=Plan("测试手机","分型号比价")
            agent.offers=listOf(phone,phone.copy(platform="淘宝",shop="乙店",price=1700.0),
                phone.copy(spec="256 GB",price=2300.0))
            agent.lines.add(Line("查看各规格报价"))
            agent.reportAfter=agent.lines.lastIndex
        }
        text("128 GB · 2 条").visible()
        text("¥1700").assertExists()
        text("¥2300").assertDoesNotExist()
        text("切换").performClick()
        text("256 GB · 1 条").performClick()
        text("¥2300").assertExists()
        text("¥1700").assertDoesNotExist()
        text("查看完整报告 · 3 条").performScrollTo().performClick()
        text("256 GB · 1 条").assertIsDisplayed()
        text("切换").performClick()
        text("128 GB · 2 条").performClick()
        text("¥2300").assertDoesNotExist()
        button("返回对话").performClick()
        text("128 GB · 2 条").visible()
        text("¥1700").assertExists()
    }

    @Test fun couponCalculationIncludesExtraGoodsAndShipping() {
        text("手动记价").performClick()
        field(0, "试算商品")
        field(3, "280")
        field(7, "https://item.jd.com/123456.html")
        text("加入比价报告").assertIsNotEnabled()
        field(7, "")
        field(6, "满300减40")
        text("加入比价报告").assertIsEnabled().performScrollTo().performClick()
        text("¥280").performScrollTo().performClick()
        text("发现 1 条满减 · 凑单试算").performScrollTo().performClick()
        field(0, "280")
        field(4, "3.50")
        text("加购 ¥20，整单预计 ¥263.50").performScrollTo().assertIsDisplayed()
        text("计入凑单品和额外运费后，预计少付 ¥16.50。").performScrollTo().assertIsDisplayed()
        snapshot("savings", dialog=true)
        field(3, "45")
        ui.onNodeWithText("凑单会多付 ¥8.50", substring=true).assertExists()
        field(3, "19.99")
        text("请检查金额及满减门槛是否满足。").assertExists()
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun chatClarifiesThenSearchesAllMarketsUsingOnlyLoopback() {
        LoopbackResponses().use { fixture ->
            connect(fixture)
            awaitMessage(models(3))
            check(fixture.catalogReads.toList() == listOf(1))
            check(fixture.requests.isEmpty())
            text(defaultModel).assertExists()
            text("应用设置").assertIsEnabled()
            snapshot("settings", dialog=true)
            button("选择模型").visible().performClick()
            text("搜索模型").assertIsDisplayed()
            fixture.catalog.forEach { text(it).assertIsDisplayed() }
            snapshot("models", dialog=true)

            val choice = "gpt-4.1-mini"
            ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("4.1")
            text("gpt-5.4-mini").assertDoesNotExist()
            text("gpt-5.4").assertDoesNotExist()
            text(choice).assertIsDisplayed().performClick()
            text("搜索模型").assertDoesNotExist()
            text(choice).assertExists()
            applySettings()
            send("帮我比较 PS5")
            awaitMessage("请确认主机版本。")
            check(fixture.calls.toList() == listOf("需求"))
            send("只比国行光驱版")
            awaitMessage("查看完整报告 · 3 条")
            check(fixture.calls.drop(2).sorted() == listOf("京东", "拼多多", "淘宝").sorted())
            text("查看完整报告 · 3 条").performScrollTo().performClick()
            text("可信渠道最低价").assertIsDisplayed()
            text("仅核实结算").performClick()
            text("没有符合条件的报价").assertIsDisplayed()
            button("返回对话").performClick()
            send("价格依据是什么")
            awaitMessage("测试回复，三家均为未核实的网页报价。")
            check(fixture.calls.last()=="答疑")
            // Check the model actually sent for planning, all three searches and the answer.
            check(fixture.requests.size == fixture.calls.size)
            check(fixture.requests.all { it == (1 to choice) })
            button("设置").performClick()
            awaitMessage(models(3))
            text(choice).assertExists()
            text("应用设置").assertIsEnabled()
            button("关闭").performClick()
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun refreshAndReplacingTheTokenDiscardThePreviousCatalog() {
        LoopbackResponses().use { fixture ->
            connect(fixture)
            awaitMessage(models(3))
            fixture.catalog = listOf("gpt-5.4-mini", "gpt-4.1")
            val reads = fixture.catalogReads.size
            button("刷新模型").visible().performClick()
            awaitMessage(models(2))
            check(fixture.catalogReads.size > reads && fixture.catalogReads.last() == 1)
            button("选择模型").visible().performClick()
            text("gpt-4.1-mini").assertDoesNotExist()
            text("gpt-4.1").assertIsDisplayed().performClick()

            // A rejected credential must not keep the earlier user's list available.
            field(1, "expired-fixture-token")
            awaitMessage("密钥或令牌无效，请检查后重试。（HTTP 401）")
            text("应用设置").assertIsNotEnabled()
            check(fixture.catalogReads.last() == 0)
            text(models(2)).assertDoesNotExist()
            field(1, fixture.secondToken)
            awaitMessage(models(1))
            check(fixture.catalogReads.last() == 2)
            text("手动填写模型 ID").assertDoesNotExist()
            button("选择模型").visible().performClick()
            fixture.catalog.forEach { text(it).assertDoesNotExist() }
            val next = fixture.secondCatalog.single()
            text(next).assertIsDisplayed().performClick()
            applySettings()
            send("帮我比较 PS5")
            awaitMessage("请确认主机版本。")
            check(fixture.requests.toList() == listOf(2 to next))
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun unsupportedCatalogAllowsManualModelAndRetryCanRecover() {
        LoopbackResponses().use { fixture ->
            fixture.catalogStatus = 503
            connect(fixture)
            awaitMessage("手动填写模型 ID")
            check(fixture.catalogReads.last() == 1)
            fixture.catalogStatus = 200
            text("重试").visible().performClick()
            awaitMessage(models(3))
            text("手动填写模型 ID").assertDoesNotExist()

            // This backend can serve Responses, but does not provide model discovery.
            fixture.catalogStatus = 404
            field(1, fixture.secondToken)
            awaitMessage("手动填写模型 ID")
            check(fixture.catalogReads.last() == 2)
            text(models(3)).assertDoesNotExist()
            field(2, "")
            text("应用设置").assertIsNotEnabled()
            val manual = "manual-price-model"
            field(2, manual)
            applySettings()
            send("帮我比较 PS5")
            awaitMessage("请确认主机版本。")
            check(fixture.requests.toList() == listOf(2 to manual))
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun savedConnectionRestoresInANewAgentAndCanBeCleared() {
        LoopbackResponses().use { fixture ->
            connect(fixture)
            awaitMessage(models(3))
            val model = "gpt-4.1-mini"
            button("选择模型").visible().performClick()
            text(model).assertIsDisplayed().performClick()
            applySettings()

            val active=ui.runOnIdle { androidx.lifecycle.ViewModelProvider(ui.activity)[Agent::class.java] }
            ui.waitUntil(10_000) { ui.runOnIdle { !active.credentialsBusy } }
            check(active.savedConnection && active.access.token==fixture.token) { "Failed to save active connection" }
            check(active.getApplication<android.app.Application>() === ui.activity.application) { "Stale application instance" }
            val location=File(ui.activity.application.noBackupFilesDir,"shijia-connection.bin")
            check(location.isFile) { "Missing encrypted record in application data" }
            check(credentials.connectionFile == location) { "Test context mismatch" }
            check(credentials.keyCount == 1) { "Invalid test key count: ${credentials.keyCount}" }
            val restored = restoredAccess()
            check(restored.endpoint == fixture.endpoint && restored.token == fixture.token && restored.model == model)
            val bytes = credentials.connectionFile.readBytes().toString(Charsets.ISO_8859_1)
            check(listOf(fixture.endpoint, fixture.token, model).none { bytes.contains(it) })

            button("设置").performClick()
            text("连接与设置").assertIsDisplayed()
            assertDialogAllowsCapture()
            awaitMessage(models(3))
            ui.onNode(hasText("已在本机加密保存") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            ui.onNode(hasText(model) and hasAnyAncestor(isDialog())).assertExists()
            val fields = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
            val tokenField = fields[1].fetchSemanticsNode()
            check(tokenField.config[SemanticsProperties.EditableText].text.isEmpty()) {
                "已保存的令牌不能回填至编辑框。"
            }
            snapshot("saved", dialog=true)
            val clear = "清除已保存的凭据"
            text(clear).visible().assertIsEnabled().performClick()
            waitForDismissal(clear)
            text("连接与设置").assertIsDisplayed()
            check(!credentials.connectionFile.exists() && credentials.keyCount == 0)
            val empty = restoredAccess()
            check(empty.token.isEmpty() && empty.endpoint == defaultEndpoint && empty.model == defaultModel)
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun screenKeysStayBoundToTheirPortsAndAreRemovedWhenDisabled() {
        LoopbackResponses().use { fixture ->
            connect(fixture)
            awaitMessage(models(3))
            val device=DeviceConfig(8080,"local-only-test-key",18765,"avs_test_0123456789abcdef")
            button("启用副屏核价").visible().assertIsOff().performClick()
            button("启用前台核价").assertIsNotEnabled()
            text("应用设置").assertIsNotEnabled()
            field(3,device.cpmToken)
            field(5,device.screenToken)
            text("旗舰 35B").assertIsSelected()
            text("测试本机视觉模型").assertIsEnabled()
            applySettings()
            check(restoredAccess().device==device)

            button("设置").performClick()
            awaitMessage(models(3))
            button("启用副屏核价").assertIsOn()
            val fields=ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
            for(index in listOf(1,3,5)) {
                check(fields[index].fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty())
            }
            text("应用设置").assertIsEnabled()
            val mismatch="本机模型与所选的MiniCPM-V 4.7 Q3不一致，请检查加载的模型。"
            LocalHttpStub { request ->
                check(request.method=="GET" && request.path=="/v1/status" && request.body.isEmpty())
                check(request.headers["authorization"]=="Bearer replacement")
                LocalHttpStub.Reply("""{"ready":true,"model_id":"another-model"}""".toByteArray())
            }.use { local ->
                field(2,local.port.toString())
                text("应用设置").assertIsNotEnabled()
                text("测试本机视觉模型").assertIsNotEnabled()
                field(3,"replacement")
                text("测试本机视觉模型").visible().performClick()
                awaitMessage(mismatch)
            }
            field(2,"8080")
            text(mismatch).assertDoesNotExist()
            text("应用设置").assertIsNotEnabled()
            field(3,device.cpmToken)
            text("应用设置").assertIsEnabled()
            field(4,"18766")
            text("应用设置").assertIsNotEnabled()
            button("启用副屏核价").visible().performClick()
            button("启用前台核价").assertIsNotEnabled()
            applySettings()
            val cloud=restoredAccess()
            check(cloud.device==null && cloud.token==fixture.token)
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun localModelSwitchKeepsCloudSelectionAndClearsKeysBetweenServices() {
        LoopbackResponses().use { fixture ->
            connect(fixture)
            awaitMessage(models(3))
            button("选择模型").visible().performClick()
            text("gpt-4.1-mini").performClick()
            button("启用副屏核价").visible().performClick()
            field(3,"fixture-mobi-key")
            field(5,"avs_test_0123456789abcdef")
            text("轻量 4B").visible().performClick().assertIsSelected()
            applySettings()
            val light=restoredAccess()
            check(light.model=="gpt-4.1-mini" && light.device?.model==LocalModel.LIGHT)
            check(light.device?.cpmToken=="fixture-mobi-key")

            button("设置").performClick()
            awaitMessage(models(3))
            text("轻量 4B").visible().assertIsSelected()
            text("旗舰 35B").visible().performClick()
            text("测试本机视觉模型").assertIsEnabled()
            text("迷你 1B").visible().performClick().assertIsSelected()
            ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))[3].performScrollTo()
            text("本机视觉模型").assertIsDisplayed()
            snapshot("local-models",dialog=true)
            text("测试本机视觉模型").assertIsNotEnabled()
            field(3,"fixture-mini-key")
            text("应用设置").assertIsEnabled()
            text("自定义").visible().performClick().assertIsSelected()
            field(2,"local/vision-4b")
            text("测试本机视觉模型").assertIsNotEnabled()
            field(4,"fixture-custom-key")
            field(2,fixture.token)
            text("测试本机视觉模型").assertIsNotEnabled()
            field(2,"local/vision-4b")
            applySettings()
            val custom=restoredAccess()
            check(custom.model==light.model && custom.token==fixture.token)
            check(custom.device==light.device?.copy(model=LocalModel.CUSTOM,
                customId="local/vision-4b",cpmToken="fixture-custom-key"))

            button("设置").performClick()
            awaitMessage(models(3))
            text("自定义").visible().assertIsSelected()
            text("local/vision-4b").assertExists()
            text("应用设置").assertIsEnabled()
            text("轻量 4B").visible().performClick()
            text("应用设置").assertIsNotEnabled()
            text("测试本机视觉模型").assertIsNotEnabled()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h640dp-port-night-xhdpi")
    fun smallScreenDarkThemeAndPrivacyControls() {
        checkHome()
        button("发送").assertIsNotEnabled()
        snapshot("small-dark")
        button("设置").performClick()
        text("连接与设置").assertIsDisplayed()
        text("前台核价").performScrollTo().assertIsDisplayed()
        button("启用前台核价").visible().assertIsOff().performClick()
        text("允许前台核价").assertIsDisplayed()
        text("不启用").performScrollTo().performClick()
        button("启用前台核价").assertIsOff()
        button("关闭").performClick()
        checkHome()
    }
}
