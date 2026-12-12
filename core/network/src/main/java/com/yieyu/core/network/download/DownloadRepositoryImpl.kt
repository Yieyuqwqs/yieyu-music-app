package com.yieyu.core.network.download

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadFilesUsage
import com.yieyu.core.domain.repository.DownloadedFileInfo
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.DownloadRulesSettings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.StateFlow

/** 端口实现：全部委托给 [DownloadManager]，这里不加任何业务逻辑 */
@Singleton
class DownloadRepositoryImpl @Inject constructor(
    private val manager: DownloadManager,
) : DownloadRepository {

    override val tasks: StateFlow<List<DownloadTask>> = manager.tasks

    override val targetDirLabel: StateFlow<String?> = manager.dirLabel

    override val hasTargetDir: Boolean get() = manager.hasTargetDir

    override val downloadQuality: StateFlow<AudioQuality> = manager.downloadQuality

    override fun setDownloadQuality(quality: AudioQuality) = manager.setDownloadQuality(quality)

    override val downloadRules: StateFlow<DownloadRulesSettings> = manager.downloadRules

    override fun setDownloadRules(rules: DownloadRulesSettings) = manager.setDownloadRules(rules)

    override fun setTargetDir(treeUri: String?, label: String?) = manager.setTargetDir(treeUri, label)

    override fun enqueue(songs: List<Song>, quality: AudioQuality?): Int =
        manager.enqueue(songs, quality)

    override fun pause(id: String) = manager.pause(id)

    override fun resume(id: String) = manager.resume(id)

    override fun retry(id: String) = manager.retry(id)

    override fun remove(id: String) = manager.remove(id)

    override fun clearFinished() = manager.clearFinished()

    override fun downloadFilesUsage(): DownloadFilesUsage = manager.downloadFilesUsage()

    override fun deleteFinishedFiles(): Int = manager.deleteFinishedFiles()

    override fun downloadedFiles(): List<DownloadedFileInfo> = manager.downloadedFiles()

    override fun deleteDownloadFiles(ids: Collection<String>): Int =
        manager.deleteDownloadFiles(ids)

}
