package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.repository.DownloadRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class DownloadViewModel @Inject constructor(
    private val downloads: DownloadRepository,
) : ViewModel() {

    val tasks: StateFlow<List<DownloadTask>> = downloads.tasks

    val dirLabel: StateFlow<String?> = downloads.targetDirLabel

    fun hasTargetDir(): Boolean = downloads.hasTargetDir

    fun setTargetDir(treeUri: String?, label: String?) = downloads.setTargetDir(treeUri, label)

    fun pause(id: String) = downloads.pause(id)

    fun resume(id: String) = downloads.resume(id)

    fun remove(id: String) = downloads.remove(id)

    fun clearFinished() = downloads.clearFinished()
}
