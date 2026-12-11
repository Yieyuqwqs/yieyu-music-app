package com.yieyu.core.network.download

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.yieyu.core.domain.util.HttpDefaults
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通过 SAF（用户选定的目录）读写文件。
 *
 * 为什么不走 MediaStore：项目的红线就是不碰 MediaStore。SAF 还有个附带好处——
 * 不需要任何存储权限，用户授权哪个目录就只能写哪个目录。
 *
 * 用 DocumentsContract 而不是 DocumentFile：后者要多引一个依赖，
 * 而且它对"追加写"这件事没有任何帮助，一样要自己开文件描述符。
 */
@Singleton
class SafStorage @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 打开后可写的位置；[startOffset] 是文件里已有的字节数（追加模式） */
    data class Sink(
        val uri: Uri,
        val output: OutputStream,
        val startOffset: Long,
    )

    /** 目录里已有同名文件就返回其大小，没有返回 null */
    fun existingSize(treeUri: Uri, name: String): Long? {
        val uri = findChild(treeUri, name) ?: return null
        return runCatching {
            val projection = arrayOf(DocumentsContract.Document.COLUMN_SIZE)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                // COLUMN_SIZE 可能为 null，getLong 对 null 返回 0，会把已有文件误判成空文件
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).coerceAtLeast(0L) else null
            }
        }.getOrNull()
    }

    /**
     * 打开写入口。
     *
     * [append] = true 时尝试以追加模式打开（断点续传）；提供方不支持的话返回 null，
     * 由调用方改用 append = false 从头写。**不在这里悄悄降级**：
     * 静默从头下会让用户以为续传生效了，其实流量翻倍。
     */
    fun open(treeUri: Uri, name: String, mime: String, append: Boolean): Sink? {
        if (append) {
            val existing = findChild(treeUri, name)
            if (existing != null) {
                val size = existingSize(treeUri, name) ?: 0L
                // "wa" = write + append，ContentResolver 原生支持。
                // 之前用 FileOutputStream(pfd.fileDescriptor, true) 在编译期解析不到构造器，
                // 而且就算能过，也要自己管 FileDescriptor 的生命周期——用系统 API 更省事。
                val output = runCatching {
                    context.contentResolver.openOutputStream(existing, "wa")
                }.getOrNull()
                if (output != null) return Sink(existing, output, size)
            }
            return null
        }

        // 先删同名文件：createDocument 遇到重名会自动改名成 "xxx (1).mp3"，那就再也对不上了
        findChild(treeUri, name)?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }

        val parent = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val created = runCatching {
            DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
        }.getOrNull() ?: return null
        val output = runCatching { context.contentResolver.openOutputStream(created) }.getOrNull()
            ?: return null
        return Sink(created, output, 0L)
    }

    /** 追加一行文本（不存在就创建）。用于把诊断日志写到用户选的目录里。 */
    fun appendText(treeUri: Uri, name: String, text: String): Boolean = runCatching {
        // 诊断日志封顶：无限追加会把用户目录里塞出一个越来越大的文件
        val size = existingSize(treeUri, name) ?: 0L
        if (size > MAX_LOG_BYTES) delete(treeUri, name)
        val existing = findChild(treeUri, name)
        val output = if (existing != null) {
            context.contentResolver.openOutputStream(existing, "wa")
        } else {
            val parent = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            val created = DocumentsContract.createDocument(
                context.contentResolver,
                parent,
                HttpDefaults.MIME_TEXT_PLAIN,
                name,
            ) ?: return false
            context.contentResolver.openOutputStream(created)
        } ?: return false
        output.use { stream ->
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.flush()
        }
        true
    }.getOrDefault(false)

    /**
     * 目录根下一层的文件清单：文件名 → 字节数（一次查询，不逐个 findChild）。
     * 查不到返回空 map，调用方按「未知」处理，不把 0 当真实占用。
     * 只看根下一层：下载文件都写在根下，子目录是用户自己的东西，不统计也不碰。
     */
    fun listChildren(treeUri: Uri): Map<String, Long> = runCatching {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = mutableMapOf<String, Long>()
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val size = if (cursor.isNull(1)) 0L else cursor.getLong(1).coerceAtLeast(0L)
                // 重名时保留较大的一份（提供方自动改名后理论上不该重名）
                result[name] = maxOf(result[name] ?: 0L, size)
            }
        }
        result
    }.getOrDefault(emptyMap())

    fun delete(treeUri: Uri, name: String) {
        findChild(treeUri, name)?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
    }

    private companion object {
        const val MAX_LOG_BYTES = 1024L * 1024
    }

    private fun findChild(treeUri: Uri, name: String): Uri? = runCatching {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val documentId = cursor.getString(0) ?: continue
                val displayName = cursor.getString(1) ?: continue
                if (displayName == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                }
            }
            null
        }
    }.getOrNull()
}
