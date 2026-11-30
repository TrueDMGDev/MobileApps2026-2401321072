package com.truedmgdev.deckline.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.data.repository.ActionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class ActionViewModel @Inject constructor(val repository: ActionRepository) : ViewModel() {
    fun refresh() = viewModelScope.launch { repository.refresh() }
    fun activate(id: String) = viewModelScope.launch { repository.activate(id) }
    fun confirm() = viewModelScope.launch { repository.confirm() }
}
