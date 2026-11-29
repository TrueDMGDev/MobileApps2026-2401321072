package com.truedmgdev.deckline.data.repository

import com.truedmgdev.deckline.BuildConfig
import com.truedmgdev.deckline.domain.model.AppInfo
import javax.inject.Inject

class BuildAppInfoRepository @Inject constructor() : AppInfoRepository {
    override fun getAppInfo() = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
}
