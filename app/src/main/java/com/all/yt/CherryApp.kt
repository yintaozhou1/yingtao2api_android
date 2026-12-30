package com.all.yt

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.all.yt.data.AppRepository
import com.all.yt.net.TraeV5

class CherryApp : Application() {
    enum class Startup { Loading, Ready, Failed }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _startup = MutableStateFlow(Startup.Loading)
    val startup = _startup.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                val repo = AppRepository.instance
                repo.init(this@CherryApp)
                TraeV5.init(this@CherryApp)
                _startup.value = Startup.Ready
                repo.scheduleStartupQuotaRefresh()
                repo.startTokenMaintenance()
            } catch (e: Exception) {
                Log.e("CherryApp", "本地数据初始化失败", e)
                _startup.value = Startup.Failed
            }
        }
    }
}
