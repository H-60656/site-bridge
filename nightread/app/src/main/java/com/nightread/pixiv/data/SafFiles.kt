package com.nightread.pixiv.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

object SafFiles {

    data class Check(val ok: Boolean, val detail: String)

    fun probe(context: Context, treeUri: String): Check {
        if (treeUri.isBlank()) return Check(false, "未选择目录，当前使用应用私有目录")
        val tree = runCatching { Uri.parse(treeUri) }.getOrNull()
            ?: return Check(false, "目录地址无法解析，请重新选择")
        val resolver = context.contentResolver
        if (!hasPersisted(resolver, tree)) return Check(false, "授权已失效，请重新选择目录")
        val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?: return Check(false, "目录标识无法解析，请重新选择")
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        val name = queryName(resolver, parent) ?: return Check(false, "无法读取目录，授权可能已被回收")
        val probeName = "夜读检测-${System.currentTimeMillis()}.txt"
        val payload = "nightread probe".toByteArray()
        val created = runCatching {
            DocumentsContract.createDocument(resolver, parent, "text/plain", probeName)
        }.getOrNull() ?: return Check(false, "目录不可写：创建文件被拒绝")
        val written = runCatching {
            resolver.openOutputStream(created, "wt")?.use { it.write(payload) } != null
        }.getOrDefault(false)
        if (!written) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            return Check(false, "目录不可写：文件打开失败")
        }
        val readBack = runCatching {
            resolver.openInputStream(created)?.use { it.readBytes() }
        }.getOrNull()
        val verified = readBack != null && readBack.size == payload.size
        runCatching { DocumentsContract.deleteDocument(resolver, created) }
        if (!verified) return Check(false, "目录可写但读回校验失败")
        return Check(true, "可用，已在「$name」完成写入、读回与删除测试")
    }

    fun save(
        context: Context,
        treeUri: String,
        fileName: String,
        bytes: ByteArray,
        mime: String = "application/octet-stream",
    ): Boolean {
        if (treeUri.isBlank()) return false
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!hasPersisted(resolver, tree)) return@runCatching false
            val docId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val target = findDocument(resolver, tree, docId, fileName)
                ?: DocumentsContract.createDocument(resolver, parent, mime, fileName)
                ?: return@runCatching false
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: return@runCatching false
            true
        }.getOrDefault(false)
    }

    fun display(context: Context, treeUri: String): String {
        if (treeUri.isBlank()) return "应用私有目录"
        val tree = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return "已选择的目录"
        val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return "已选择的目录"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        return queryName(context.contentResolver, docUri)?.takeIf { it.isNotBlank() } ?: "已选择的目录"
    }

    private fun hasPersisted(resolver: ContentResolver, tree: Uri): Boolean =
        runCatching {
            resolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
        }.getOrDefault(false)

    private fun queryName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()

    private fun findDocument(resolver: ContentResolver, tree: Uri, docId: String, fileName: String): Uri? =
        runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == fileName) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                    }
                }
                null
            }
        }.getOrNull()
}
