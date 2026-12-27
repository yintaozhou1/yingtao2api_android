package com.all.yt

import android.app.Application
import com.all.yt.data.AppRepository
import com.all.yt.net.TraeV5

class CherryApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRepository.instance.init(this)
        TraeV5.init(this)
        AppRepository.instance.scheduleStartupQuotaRefresh()
    }
}
