package com.hulicode.init

import com.hulicode.AIEditorApp

/** 启动时恢复已启用的原生 QQ / 微信桥接账号。 */
class ImBridgeInitStep : AppInitStep {
    override fun execute(app: AIEditorApp) {
        app.imBridgeManager.startOnAppStart()
    }
}
