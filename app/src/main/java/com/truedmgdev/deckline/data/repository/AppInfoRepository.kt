package com.truedmgdev.deckline.data.repository

import com.truedmgdev.deckline.domain.model.AppInfo

interface AppInfoRepository {
    fun getAppInfo(): AppInfo
}
