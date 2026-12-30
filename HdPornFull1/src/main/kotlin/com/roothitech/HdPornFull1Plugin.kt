package com.roothitech

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class HdPornFull1Plugin : BasePlugin() {
    override fun load() {
        registerMainAPI(HdPornFull1())
    }
}
