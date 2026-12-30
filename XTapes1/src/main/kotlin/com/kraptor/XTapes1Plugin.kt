package com.kraptor

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class XTapes1Plugin: Plugin() {
    override fun load() {
        registerMainAPI(XTapes1())
    }
}
