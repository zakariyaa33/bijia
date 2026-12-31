package cn.bijia.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import cn.bijia.app.device.DeviceConfig
import cn.bijia.app.device.LocalHttpStub
import cn.bijia.app.display.PairingReply
import cn.bijia.app.offline.ModelPack
import cn.bijia.app.offline.ModelStore
import cn.bijia.app.offline.modelPacks
import cn.bijia.app.shop.ShopBridge
import cn.bijia.app.shop.ShopService
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Duration
import org.junit.Rule
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock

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

    private fun openSettings() {
        button("设置").performClick()
        text("比价设置").assertIsDisplayed()
    }

    private fun openGptSettings() {
        openSettings()
        text("GPT 连接").visible().performClick()
        text("连接 GPT").assertIsDisplayed()
    }

    private fun applySettings() {
        text("应用设置").assertIsDisplayed().assertIsEnabled().performClick()
        ui.waitUntil(10_000) {
            check(ui.onAllNodesWithText("未能加密保存",substring=true).fetchSemanticsNodes().isEmpty()) { "Credential write failed" }
            ui.onAllNodesWithText("连接 GPT").fetchSemanticsNodes().isEmpty()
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

    private fun awaitCredentials(agent: Agent) {
        ui.waitUntil(10_000) { ui.runOnIdle { !agent.credentialsBusy } }
        check(agent.credentialError.isEmpty()) { "无法读取或保存连接。" }
    }

    /** Construct another view model with no shared in-memory Access instance. */
    private fun <T> withFreshAgent(store: ModelStore? = null,
                                  probe: (android.app.Application) -> DisplayStatus = ::displayAccess,
                                  block: (Agent) -> T): T {
        val owner=ViewModelStore()
        val fresh = ui.runOnIdle {
            val app = ui.activity.application
            ViewModelProvider(owner,object:ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T:ViewModel> create(modelClass:Class<T>)=Agent(app,store ?: ModelStore(app),probe) as T
            })[Agent::class.java]
        }
        try {
            awaitCredentials(fresh)
            return block(fresh)
        } finally {
            ui.runOnIdle { owner.clear() }
        }
    }

    private fun restoredAccess(): Access = withFreshAgent { it.access }

    private fun connect(fixture: LoopbackResponses) {
        openGptSettings()
        text("个人后端").visible().performClick()
        field(0, fixture.endpoint)
        field(1, fixture.token)
    }

    private fun models(count: Int) = "可选模型 · $count 个"

    private fun checkHome() {
        button("切换本机模型").assertIsDisplayed()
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

    @Test fun launchChoosesDepthAndPromptsForMissingGptOnlyOnce() {
        checkHome()
        snapshot("home")
        button("发送").assertIsNotEnabled()
        text("智能比价").performClick()
        text("深度比价").performClick()
        text("深度比价").assertIsDisplayed()
        text("PS5 光驱版").performClick()
        button("发送").assertIsEnabled().performClick()
        text("连接 GPT").assertIsDisplayed()
        text("选择本机模型").assertDoesNotExist()
        text("云端模式").assertDoesNotExist()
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
        openGptSettings()
        text("应用设置").assertIsNotEnabled()
        text("应用并发送").assertDoesNotExist()
        button("关闭").performClick()
        button("新对话").performClick()
        text("清除并新建").performClick()
        button("发送").assertIsNotEnabled()
    }

    @Test fun simpleSettingsHasNoConnectionFormAndOpensModelManagement() {
        checkHome()
        openSettings()
        assertDialogAllowsCapture()
        text("GPT 连接").assertIsDisplayed()
        text("副屏权限").assertIsDisplayed()
        text("本机比价").assertDoesNotExist()
        text("云端模式").assertDoesNotExist()
        text("更换本机模型").assertIsDisplayed()
        ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog())).assertCountEquals(0)
        text("连接 GPT").assertDoesNotExist()
        text("OpenAI 直连").assertDoesNotExist()
        text("个人后端").assertDoesNotExist()
        text("外部副屏服务").assertDoesNotExist()
        button("启用副屏核价").assertDoesNotExist()
        snapshot("simple-settings", dialog=true)
        text("更换本机模型").performClick()
        text("选择本机模型").assertIsDisplayed()
        ui.onNode(hasText("MiniCPM-V 4.7 1B") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        text("Qwen3-VL 4B Instruct").assertIsDisplayed()
        text("MiniCPM-V 4.7 35B-A3B").assertIsDisplayed()
        text("云端比价").assertDoesNotExist()
        snapshot("local-models", dialog=true)
    }

    private fun bundledStore() = ModelStore(
        File(ui.activity.application.cacheDir, "bundled-test"),
        open = { error("Unexpected model download") },
        asset = { error("Permission must precede extraction") }
    )

    private fun expectPermission(agent: Agent, expected: Access, pack: ModelPack = modelPacks.first()) {
        ui.runOnIdle {
            check(agent.selectedPack == pack && pack.id in agent.availablePacks)
            check(agent.access == expected && agent.access.device == null)
            agent.draft = "PS5 光驱版"
            agent.send()
            check(agent.panel == Panel.LocalPermission && agent.draft == "PS5 光驱版")
            check(agent.mode == Mode.Idle && agent.lines.isEmpty())
            agent.dismissPermissions()
            check(agent.panel == Panel.None)
            agent.showPermissions()
            agent.resumeAfterPermission()
            check(agent.draft == "PS5 光驱版" && agent.mode == Mode.Idle)
            agent.dismissPermissions()
        }
    }

    @Test fun bundledFirstLaunchNeedsGptWithoutModelDownloads() {
        withFreshAgent(bundledStore()) { agent ->
            check(!agent.savedConnection)
            check(agent.availablePacks == setOf(modelPacks.first().id))
            ui.runOnIdle {
                agent.draft="PS5 光驱版"
                agent.send()
                check(agent.panel==Panel.Cloud && agent.draft=="PS5 光驱版")
                check(agent.mode==Mode.Idle && agent.lines.isEmpty())
            }
        }
    }

    @Test fun restrictedPhoneStopsBeforeGptSetupAndStillAllowsManualQuotes() {
        withFreshAgent(bundledStore(), { DisplayStatus.Restricted }) { agent ->
            ui.runOnIdle { ui.activity.display(agent) }
            send("帮我比较 PS5")
            text("系统不支持独立副屏，本次不会打开商城或调用 GPT。").assertIsDisplayed()
            text("连接 GPT").assertDoesNotExist()
            text("刷新状态").performClick()
            snapshot("restricted",dialog=true)
            ui.onNode(hasText("手动记价") and hasAnyAncestor(isDialog())).performClick()
            text("记录同款报价").assertIsDisplayed()
            button("关闭").performClick()
            ui.runOnIdle {
                check(!agent.sendAfterSave && agent.draft=="帮我比较 PS5")
                check(agent.lines.isEmpty() && agent.mode==Mode.Idle)
            }
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun permissionCompletionOnlyResumesAnExplicitSendAndUsesTheSelectedGpt() {
        withFreshAgent(bundledStore(), { DisplayStatus.BuiltIn }) { agent ->
            val service=ui.runOnIdle { ShopService() }
            LoopbackResponses().use { fixture ->
                val selected="gpt-4.1-mini"
                ui.runOnIdle {
                    ui.activity.display(agent)
                    agent.configure(Access(fixture.token,selected,fixture.endpoint),sendAfterSave=false)
                }
                awaitCredentials(agent)
                try {
                    ui.runOnIdle { agent.draft="帮我比较 PS5" }
                    openSettings()
                    text("副屏权限").visible().performClick()
                    text("本机副屏已连接").visible()
                    text("去开启无障碍").visible()
                    snapshot("connected",dialog=true)
                    ui.runOnIdle { ShopBridge.attach(service) }
                    text("完成").visible().performClick()
                    ui.runOnIdle {
                        check(agent.draft=="帮我比较 PS5" && agent.mode==Mode.Idle && agent.lines.isEmpty())
                        ShopBridge.detach(service)
                    }
                    check(fixture.requests.isEmpty())
                    button("发送").performClick()
                    text("去开启无障碍").visible()
                    check(fixture.requests.isEmpty())
                    ui.runOnIdle { ShopBridge.attach(service) }
                    awaitMessage("请确认主机版本。")
                    check(fixture.calls.toList()==listOf("需求"))
                    check(fixture.requests.toList()==listOf(1 to selected))
                } finally {
                    ui.runOnIdle { ShopBridge.detach(service) }
                }
            }
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun bundledActivityConnectsThenWaitsForScreenPermissionWithoutPostingDraft() {
        withFreshAgent(bundledStore()) { agent ->
            ui.runOnIdle {
                val app=ui.activity.application
                shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java))).setNotificationsEnabled(true)
                ui.activity.display(agent)
            }
            checkHome()
            openSettings()
            text(modelPacks.first().title).assertIsDisplayed()
            snapshot("bundled-settings",dialog=true)
            button("关闭").performClick()
            button("切换本机模型").performClick()
            text("已内置 · 无需下载").assertIsDisplayed()
            button("下载" + modelPacks[1].title).assertIsEnabled()
            button("下载" + modelPacks.last().title).assertIsEnabled()
            ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog())).assertCountEquals(0)
            snapshot("bundled-models", dialog=true)
            button("关闭").performClick()
            LoopbackResponses().use { fixture ->
                text("PS5 光驱版").performClick()
                button("发送").performClick()
                text("连接 GPT").assertIsDisplayed()
                text("个人后端").visible().performClick()
                field(0,fixture.endpoint)
                field(1,fixture.token)
                awaitMessage(models(3))
                text("应用并发送").assertIsEnabled().performClick()
                awaitMessage("副屏权限")
                text("打开无线调试").visible().assertIsEnabled()
                ui.onNodeWithText("Shizuku",substring=true).assertDoesNotExist()
                ui.onNodeWithText("用配对码配对设备",substring=true).visible()
                ui.onNodeWithText("请勿从最近任务切回拾价",substring=true).visible()
                ui.onNodeWithText("商城截图只在本机处理",substring=true).visible()
                text("选择本机模型").assertDoesNotExist()
                text("连接 GPT").assertDoesNotExist()
                snapshot("permission", dialog=true)
                text("暂不开启").visible().performClick()
                ui.runOnIdle { check(agent.draft=="PS5 光驱版" && agent.mode==Mode.Idle) }
                check(fixture.requests.isEmpty() && agent.access.token==fixture.token)
                button("发送").performClick()
                text("副屏权限").assertIsDisplayed()
                button("关闭").performClick()
                check(fixture.requests.isEmpty())
            }
        }
    }

    @Test fun refusingNotificationsKeepsPairingOnScreenAndRechecksOnResume() {
        withFreshAgent(bundledStore(), { DisplayStatus.Missing }) { agent ->
            val app=ui.activity.application
            val manager=shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
            val permission=Manifest.permission.POST_NOTIFICATIONS
            ui.runOnIdle {
                shadowOf(app).denyPermissions(permission)
                manager.setNotificationsEnabled(true)
                ui.activity.display(agent)
                agent.showPermissions()
            }
            text("打开无线调试").assertDoesNotExist()
            text("开启配对通知").visible().performClick()
            ui.runOnIdle {
                val request=checkNotNull(shadowOf(ui.activity).lastRequestedPermission)
                check(request.requestedPermissions.single()==permission)
                // Robolectric can record the permission controller itself as a started activity.
                // Separate the initial system prompt from any navigation after the response.
                val prompt=shadowOf(app).nextStartedActivity
                if(prompt!=null) {
                    println("Notification request action = ${prompt.action}")
                    check(prompt.action?.endsWith("REQUEST_PERMISSIONS")==true)
                }
                check(shadowOf(app).nextStartedActivity==null)
                check(ui.activity.activityResultRegistry.dispatchResult(request.requestCode,false))
            }
            text("开启配对通知").visible()
            text("分屏打开设置").visible()
            text("打开无线调试").assertDoesNotExist()
            ui.runOnIdle {
                check(agent.panel==Panel.LocalPermission && agent.displayMessage.isEmpty())
                check(shadowOf(app).nextStartedActivity==null)
                check(manager.getNotification(PairingReply.NUMBER)==null)
            }
            snapshot("notification-off",dialog=true)
            // Visiting Settings can grant the runtime permission while the app switch remains off.
            ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            shadowOf(app).grantPermissions(permission)
            manager.setNotificationsEnabled(false)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            text("开启配对通知").visible()
            text("打开无线调试").assertDoesNotExist()
            ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            manager.setNotificationsEnabled(true)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            text("打开无线调试").visible()
            text("开启配对通知").assertDoesNotExist()
            ui.runOnIdle { check(manager.getNotification(PairingReply.NUMBER)==null) }
            button("关闭").performClick()
        }
    }

    @Test fun blockedPairingChannelDoesNotSendUserToWirelessSettings() {
        val app=ui.activity.application
        val manager=checkNotNull(app.getSystemService(NotificationManager::class.java))
        ui.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(manager).setNotificationsEnabled(true)
            manager.createNotificationChannel(NotificationChannel("pair_display","本机副屏配对",
                NotificationManager.IMPORTANCE_NONE))
            check(!PairingReply.enabled(app))
            val agent=ViewModelProvider(ui.activity)[Agent::class.java]
            agent.showPermissions()
            agent.openWirelessSettings(ui.activity)
            check(agent.panel==Panel.LocalPermission && agent.displayMessage.contains("配对通知"))
            check(shadowOf(app).nextStartedActivity==null)
            check(shadowOf(manager).getNotification(PairingReply.NUMBER)==null)
        }
        text("开启配对通知").visible()
        text("打开无线调试").assertDoesNotExist()
        text("分屏打开设置").visible()
    }

    @Test fun optionalSplitScreenCodeIsRestrictedToThePermissionDialog() {
        withFreshAgent(bundledStore(), { DisplayStatus.Stopped }) { agent ->
            ui.runOnIdle {
                shadowOf(ui.activity).setInMultiWindowMode(false)
                ui.activity.display(agent)
                agent.draft="帮我比较 PS5"
            }
            openSettings()
            text("副屏权限").visible().performClick()
            ui.onNodeWithText("Shizuku",substring=true).assertDoesNotExist()
            text("6 位配对码").assertDoesNotExist()
            text("分屏打开设置").visible().performClick()
            ui.onNodeWithText("请勿从最近任务全屏切回",substring=true).visible()
            val codeField=ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and hasAnyAncestor(isDialog()))
            codeField.assertIsNotEnabled()
            text("我能同时看到配对窗口和拾价").visible().performClick()
            text("确认配对").visible().assertIsNotEnabled()
            snapshot("split-pairing",dialog=true)
            field(0,"012345")
            text("确认配对").visible().assertIsEnabled()
            ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            text("确认配对").visible().assertIsNotEnabled()
            codeField.assertIsNotEnabled()
            button("关闭").performClick()
            ui.runOnIdle { check(agent.draft=="帮我比较 PS5" && agent.lines.isEmpty()) }
            ui.runOnIdle { shadowOf(ui.activity).setInMultiWindowMode(true) }
            openSettings()
            text("副屏权限").visible().performClick()
            text("分屏打开设置").visible().performClick()
            text("我能同时看到配对窗口和拾价").assertDoesNotExist()
            ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).assertIsEnabled()
            text("确认配对").visible().assertIsNotEnabled()
            text("返回通知配对").visible().performClick()
            text("6 位配对码").assertDoesNotExist()
            text("暂不开启").visible().performClick()
        }
    }

    @Test fun pairingCodeRequiresSixAsciiDigitsAndClearsAfterSubmission() {
        val entries=mutableListOf<String>()
        ui.runOnIdle {
            ui.activity.setContent {
                MaterialTheme { Column { PairingCode { entries.add(it) } } }
            }
        }
        val input=ui.onNode(hasSetTextAction())
        for(value in listOf("a12345","1234567","12345")) {
            input.performTextReplacement(value)
            text("确认配对").assertIsNotEnabled()
        }
        input.performTextReplacement("012345")
        text("确认配对").assertIsEnabled().performClick()
        text("确认配对").assertIsNotEnabled()
        check(entries==listOf("012345"))
        check(input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty())
    }

    @Test fun pairingNotificationAcceptsOnlyOneCurrentReplyAndIgnoresCancelledOrExpiredOnes() {
        ui.runOnIdle {
            val app=ui.activity.application
            val manager=shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
            val receiver=PairingReply()
            val received=mutableListOf<String>()
            val permission=Manifest.permission.POST_NOTIFICATIONS
            fun newReply():Intent {
                check(PairingReply.show(app) { received.add(it) })
                val note=checkNotNull(manager.getNotification(PairingReply.NUMBER))
                check(note.visibility==Notification.VISIBILITY_SECRET && note.timeoutAfter==180_000L)
                check(note.contentIntent==null)
                val action=note.actions.single()
                check(action.title.toString()=="输入配对码")
                val intent=Intent(shadowOf(action.actionIntent).savedIntent)
                val input=checkNotNull(action.remoteInputs)
                val bundle=Bundle().apply { putCharSequence(input.single().resultKey,"012345") }
                RemoteInput.addResultsToIntent(input,intent,bundle)
                return intent
            }
            shadowOf(app).grantPermissions(permission)
            manager.setNotificationsEnabled(true)
            try {
                val active=ViewModelProvider(ui.activity)[Agent::class.java]
                active.showPermissions()
                val cancelled=newReply()
                active.dismissPermissions()
                check(manager.getNotification(PairingReply.NUMBER)==null)
                receiver.onReceive(app,cancelled)
                val expired=newReply()
                ShadowSystemClock.advanceBy(Duration.ofMillis(180_001L))
                receiver.onReceive(app,expired)
                val replaced=newReply()
                val current=newReply()
                receiver.onReceive(app,replaced)
                check(received.isEmpty())
                receiver.onReceive(app,current)
                receiver.onReceive(app,current)
                check(received==listOf("012345"))
                check(manager.getNotification(PairingReply.NUMBER)==null)
                PairingReply.feedback(app,"配对中","请保持弹窗打开",finished=false)
                val working=checkNotNull(manager.getNotification(PairingReply.NUMBER))
                check(working.contentIntent==null && working.actions.isNullOrEmpty())
                check(working.visibility==Notification.VISIBILITY_SECRET)
                PairingReply.feedback(app,"已配对","返回拾价")
                val done=checkNotNull(manager.getNotification(PairingReply.NUMBER))
                check(done.contentIntent!=null && done.actions.isNullOrEmpty())
                check(done.extras.getCharSequence(Notification.EXTRA_TITLE)=="已配对")
            } finally {
                PairingReply.cancel(app)
                shadowOf(app).denyPermissions(permission)
            }
        }
    }

    @Test fun savedPairingOffersDisconnectAndAsksBeforeForgetting() {
        val prefs=ui.activity.application.getSharedPreferences("preferences",0)
        check(prefs.edit().putBoolean("paired_display_v1",true).commit())
        try {
            withFreshAgent(bundledStore(), { DisplayStatus.Missing }) { agent ->
                ui.runOnIdle { ui.activity.display(agent); agent.showPermissions() }
                text("重新连接").visible()
                text("断开并忘记配对").visible().performClick()
                text("忘记副屏配对？").assertIsDisplayed()
                text("取消").performClick()
                text("断开并忘记配对").visible()
                check(agent.hasPairing && prefs.getBoolean("paired_display_v1",false))
                button("关闭").performClick()
            }
        } finally {
            prefs.edit().remove("paired_display_v1").commit()
        }
    }

    @Test fun restoredPairingAndExistingServiceCanContinueWithoutRetypingACode() {
        var state=DisplayStatus.Denied
        withFreshAgent(bundledStore(), { state }) { agent ->
            ui.runOnIdle { ui.activity.display(agent); agent.showPermissions() }
            text("分屏打开设置").visible()
            text("授权已在运行的 Shizuku").visible()
            ui.runOnIdle { state=DisplayStatus.Ready; agent.refreshDisplayStatus() }
            text("副屏已授权").visible()
            text("去开启无障碍").visible()
            text("打开无线调试").assertDoesNotExist()
            ui.runOnIdle { state=DisplayStatus.Paired; agent.refreshDisplayStatus() }
            text("重新连接").visible()
            text("6 位配对码").assertDoesNotExist()
            ui.runOnIdle { state=DisplayStatus.Connecting; agent.refreshDisplayStatus() }
            text("正在连接副屏…").visible()
            text("重新连接").assertDoesNotExist()
            ui.runOnIdle { state=DisplayStatus.BuiltIn; agent.refreshDisplayStatus() }
            text("本机副屏已连接").visible()
            text("去开启无障碍").visible()
            button("关闭").performClick()
        }
    }

    private fun withLegacyConnection(block: (Access) -> Unit) {
        val app = ui.activity.application
        val prefs = app.getSharedPreferences("preferences", 0)
        LoopbackResponses().use { cloud ->
            LocalHttpStub { error("Unexpected external model request") }.use { vision ->
                LocalHttpStub { error("Unexpected screen request") }.use { screen ->
                    val device = DeviceConfig(vision.port, "test-vision-key", screen.port, "avs_test_0123456789abcdef")
                    val previous = Access(cloud.token, "gpt-4.1-mini", cloud.endpoint, device)
                    // Old releases saved connection details and the chosen pack independently.
                    CredentialStore(app).save(previous)
                    check(prefs.edit().putString("local_pack", modelPacks[1].id).commit())
                    block(previous.copy(device = null))
                    check(cloud.catalogReads.isEmpty() && cloud.requests.isEmpty() && cloud.calls.isEmpty())
                }
            }
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun savingFromRecheckKeepsUnrelatedDraftAndRestoresPermissionRequest() {
        withFreshAgent(bundledStore()) { agent ->
            ui.runOnIdle {
                ui.activity.display(agent)
                agent.record(Offer("京东","牛奶","测试店",27.0,"250 ml"))
                agent.draft="另一个商品"
            }
            LoopbackResponses().use { fixture ->
                text("重新核价").visible().performClick()
                text("只核对京东").visible().performClick()
                text("连接 GPT").assertIsDisplayed()
                text("个人后端").visible().performClick()
                field(0,fixture.endpoint)
                field(1,fixture.token)
                awaitMessage(models(3))
                text("应用并发送").assertIsEnabled().performClick()
                awaitMessage("副屏权限")
                text("暂不开启").visible().performClick()
                ui.runOnIdle {
                    check(agent.draft=="另一个商品" && agent.mode==Mode.Idle)
                    check(agent.lines.size==1 && agent.offers.single().title=="牛奶")
                    check(!agent.sendAfterSave)
                }
                check(fixture.requests.isEmpty())
            }
        }
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun upgradeKeepsOnlyGptActiveAndNeverContactsLegacyServices() {
        val store = bundledStore()
        withLegacyConnection { cloudOnly ->
            withFreshAgent(store) { agent ->
                check(agent.savedConnection && agent.savedAccess.copy(device = null) == cloudOnly)
                expectPermission(agent,cloudOnly)
                ui.runOnIdle { agent.configure(cloudOnly,sendAfterSave=false) }
                awaitCredentials(agent)
                check(agent.savedAccess==cloudOnly)
            }
            withFreshAgent(store) { agent ->
                check(agent.savedConnection && agent.savedAccess==cloudOnly)
                expectPermission(agent,cloudOnly)
            }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h510dp-port-xhdpi", fontScale = 1.3f)
    fun narrowManualDialogStacksQuantityAndScrollsTheWholeActionAboveTheBottom() {
        text("手动记价").visible().performClick()
        field(0,"猪肉脯")
        field(3,"19.9")
        field(4,"250")
        field(5,"克")
        val inputs=ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        val unit=inputs[5].performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val count=inputs[4].assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        check(count.bottom<=unit.top && count.width==unit.width)
        val action=text("加入比价报告").performScrollTo().assertIsDisplayed().assertIsEnabled()
        val bounds=action.fetchSemanticsNode().boundsInRoot
        val height=ui.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog().window).decorView.height }
        check(bounds.bottom<=height-with(ui.density) { 20.dp.toPx() })
        text("记录同款报价").assertIsDisplayed()
        snapshot("manual-narrow",dialog=true)
        action.performClick()
        text("记录同款报价").assertDoesNotExist()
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

    @Test fun liveSearchTimesOnlyTheCurrentStepAndCancelClearsTheTimer() {
        val stage="京东 · 等待搜索结果"
        val agent=ui.runOnIdle {
            ViewModelProvider(ui.activity)[Agent::class.java].apply {
                lines.add(Line("查一下 PS5 光驱版",true))
                mode=Mode.Device
                current=stage
                steps.add(Step(stage,time=System.currentTimeMillis()-65_000))
            }
        }
        fun timer()=ui.onNodeWithText("本步已用",substring=true).assertIsDisplayed()
            .fetchSemanticsNode().config[SemanticsProperties.Text].single { it.text.startsWith("本步已用") }.text
        text(stage).assertIsDisplayed()
        val before=timer()
        check(before.startsWith("本步已用 1 分"))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        ui.mainClock.advanceTimeBy(1_100)
        check(timer()!=before)

        // No start time is known for a transient status until its own step arrives.
        val next="京东 · 读取商品规格"
        ui.runOnIdle { agent.current=next }
        text(next).assertIsDisplayed()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
        ui.runOnIdle { agent.steps.add(Step(next)) }
        check(!timer().contains("分"))
        button("暂停").performClick()
        text(next).assertIsDisplayed()
        text("已暂停").assertIsDisplayed()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
        button("继续").performClick()
        timer()
        button("停止任务").performClick()
        text("任务已停止").assertIsDisplayed()
        button("停止任务").assertDoesNotExist()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
        ui.runOnIdle { check(agent.mode==Mode.Idle && !agent.paused) }
    }

    @Test fun progressHeaderStaysVisibleWhileReadingHistoryAndShowsStopUntilClosed() {
        val agent=ui.runOnIdle {
            ViewModelProvider(ui.activity)[Agent::class.java].apply {
                lines.add(Line("比较 PS5",true))
                mode=Mode.Device
                repeat(20) { steps.add(Step("前序记录 $it")) }
                current="京东 · 等待搜索结果"
                steps.add(Step(current,time=System.currentTimeMillis()-14_000))
            }
        }
        fun inDialog(label:String)=ui.onNode(hasText(label) and hasAnyAncestor(isDialog()))
        button("执行记录").performClick()
        ui.onNode(hasText("本步已用",substring=true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inDialog("前序记录 0").performScrollTo().assertIsDisplayed()
        val stage="京东 · 读取商品列表"
        ui.runOnIdle { agent.current=stage; agent.steps.add(Step(stage)) }
        inDialog(stage).assertIsDisplayed()
        inDialog("暂停").assertIsDisplayed().performClick()
        inDialog("已暂停").assertIsDisplayed()
        inDialog("继续").assertIsDisplayed()
        inDialog("停止任务").assertIsDisplayed().performClick()
        inDialog("任务已停止").assertIsDisplayed()
        inDialog("停止任务").assertDoesNotExist()
        inDialog("继续").assertDoesNotExist()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
        button("关闭").performClick()
        text("任务已停止").assertIsDisplayed()
        ui.runOnIdle { check(agent.mode==Mode.Idle && !agent.paused && agent.panel==Panel.None) }
    }

    @Test fun timeoutAndFinishedSearchNeverShowLiveControlsOrAnOldTimer() {
        val reason="京东 · 等待搜索结果超时"
        val agent=ui.runOnIdle {
            ViewModelProvider(ui.activity)[Agent::class.java].apply {
                lines.add(Line(reason))
                steps.add(Step("京东 · 等待搜索结果",time=System.currentTimeMillis()-80_000))
                current=reason
                steps.add(Step(reason))
                lastFailed=true
            }
        }
        text("本轮未完成 · $reason").assertIsDisplayed().performClick()
        ui.onNode(hasText("本轮未完成 · $reason") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
        button("停止任务").assertDoesNotExist()
        text("停止任务").assertDoesNotExist()
        button("关闭").performClick()
        val finished="本轮结束 · 2 条报价"
        ui.runOnIdle { agent.lastFailed=false; agent.current=finished; agent.steps.add(Step(finished)) }
        text(finished).assertIsDisplayed()
        text("本轮未完成 · $reason").assertDoesNotExist()
        button("暂停").assertDoesNotExist()
        ui.onNodeWithText("本步已用",substring=true).assertDoesNotExist()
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
    fun selectedGptDoesNotFallBackToWebSearchWithoutLocalModel() {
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
            text("选择本机模型").assertIsDisplayed()
            check(fixture.calls.isEmpty() && fixture.requests.isEmpty())
            button("关闭").performClick()
            check(restoredAccess().model==choice)
            button("新对话").performClick()
            text("清除并新建").performClick()
            openGptSettings()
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
            val saved=restoredAccess()
            check(saved.model==next && saved.token==fixture.secondToken)
            check(fixture.requests.isEmpty())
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
            val saved=restoredAccess()
            check(saved.model==manual && saved.token==fixture.secondToken)
            check(fixture.requests.isEmpty())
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

            openGptSettings()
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
            text("连接 GPT").assertIsDisplayed()
            check(!credentials.connectionFile.exists() && credentials.keyCount == 0)
            val empty = restoredAccess()
            check(empty.token.isEmpty() && empty.endpoint == defaultEndpoint && empty.model == defaultModel)
        }
    }

    @Test
    fun gptSettingsHaveNoExternalDeviceForm() {
        openGptSettings()
        fun checkForm(fields: Int) {
            ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog())).assertCountEquals(fields)
            button("启用副屏核价").assertDoesNotExist()
            for (label in listOf("端口", "外部密钥", "本机密钥", "本机视觉模型", "Agent-VScreen", "MobiInfer")) {
                ui.onAllNodes(hasText(label, substring = true) and hasAnyAncestor(isDialog())).assertCountEquals(0)
            }
            text("前台核价").assertDoesNotExist()
            button("启用前台核价").assertDoesNotExist()
        }
        text("OpenAI 直连").visible().performClick()
        checkForm(1)
        text("个人后端").visible().performClick()
        checkForm(2)
    }

    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun installedPackCanBeSelectedWithoutReactivatingOldServices() {
        val store = bundledStore()
        val pack = modelPacks[1]
        // Exercise installed-file detection without downloading or loading gigabytes of weights.
        try {
            for (file in listOf(pack.weights, pack.vision)) {
                val path = store.fileFor(file).toPath()
                Files.createDirectories(path.parent)
                Files.newByteChannel(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    StandardOpenOption.SPARSE).use { channel ->
                    channel.position(file.size - 1)
                    channel.write(ByteBuffer.wrap(byteArrayOf(0)))
                }
            }
            check(store.installed(pack))
            withLegacyConnection { cloudOnly ->
                withFreshAgent(store) { agent ->
                    check(agent.savedAccess.copy(device = null) == cloudOnly)
                    check(agent.availablePacks == setOf(modelPacks.first().id, pack.id))
                    ui.runOnIdle {
                        agent.panel = Panel.Models
                        agent.usePack(pack)
                        check(agent.panel == Panel.None && agent.mode == Mode.Idle)
                    }
                    expectPermission(agent,cloudOnly,pack)
                }
                withFreshAgent(store) { agent ->
                    check(agent.savedConnection)
                    expectPermission(agent,cloudOnly,pack)
                    ui.runOnIdle { agent.configure(cloudOnly,sendAfterSave=false) }
                    awaitCredentials(agent)
                    expectPermission(agent,cloudOnly,pack)
                }
                withFreshAgent(store) { agent ->
                    check(agent.savedAccess==cloudOnly)
                    expectPermission(agent,cloudOnly,pack)
                    ui.runOnIdle { agent.usePack(modelPacks.first()) }
                    expectPermission(agent,cloudOnly)
                }
                withFreshAgent(store) { expectPermission(it,cloudOnly) }
            }
        } finally {
            store.remove(pack)
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w288dp-h720dp-port-xhdpi", fontScale = 1.6f)
    fun narrowWindowAndLargeTextKeepTrailingButtonsUsableAfterTyping() {
        ui.onNode(hasSetTextAction()).performTextReplacement("猪肉脯")
        button("切换本机模型").assertIsDisplayed()
        val fresh=button("新对话").assertIsDisplayed().assertWidthIsAtLeast(40.dp).fetchSemanticsNode().boundsInRoot
        val settings=button("设置").assertIsDisplayed().assertWidthIsAtLeast(40.dp).fetchSemanticsNode().boundsInRoot
        check(fresh.right<=settings.left)
        val depth=text("智能比价").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val send=button("发送").assertIsDisplayed().assertIsEnabled().assertWidthIsAtLeast(44.dp)
            .fetchSemanticsNode().boundsInRoot
        check(depth.right<=send.left)
        snapshot("narrow-large-text")
        openSettings()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w840dp-h220dp-land-xhdpi")
    fun shortWideWindowCentersContentAndLetsChatComposerScrollToSend() {
        val root=ui.onRoot().fetchSemanticsNode().boundsInRoot
        val settings=button("设置").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        check(root.right-settings.right>=with(ui.density) { 80.dp.toPx() })
        ui.runOnIdle {
            ViewModelProvider(ui.activity)[Agent::class.java].apply {
                lines.add(Line("猪肉脯",true))
                draft="第一行\n第二行\n第三行\n第四行"
            }
        }
        button("发送").performScrollTo().assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(44.dp)
        snapshot("landscape-composer")
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h640dp-port-night-xhdpi")
    fun smallScreenDarkThemeAndPrivacyControls() {
        checkHome()
        button("发送").assertIsNotEnabled()
        snapshot("small-dark")
        openSettings()
        text("副屏权限").visible().performClick()
        ui.onNodeWithText("不加购、不下单",substring=true).visible()
        ui.onNodeWithText("商城截图只在本机处理",substring=true).visible()
        text("刷新状态").visible().performClick()
        button("启用前台核价").assertDoesNotExist()
        text("暂不开启").visible().performClick()
        checkHome()
    }
}
