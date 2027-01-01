package com.dromav.app.data.system

import com.dromav.app.data.api.DromavApiClient
import com.dromav.app.domain.system.BackendSystemInfo
import com.dromav.app.domain.system.BackendSystemInfoRepository

class HttpBackendSystemInfoRepository(
    private val apiClient: DromavApiClient,
) : BackendSystemInfoRepository {
    override suspend fun load(): BackendSystemInfo {
        val info = apiClient.getBackendSystemInfo()
        return BackendSystemInfo(
            service = info.service,
            version = info.version,
            status = info.status,
        )
    }
}
