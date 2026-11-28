package com.truedmgdev.deckline.di

import com.truedmgdev.deckline.data.repository.AppInfoRepository
import com.truedmgdev.deckline.data.repository.BuildAppInfoRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds
    abstract fun bindAppInfoRepository(repository: BuildAppInfoRepository): AppInfoRepository
}
