package com.example.usbimporter

import android.app.Activity
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

data class ImportPreset(
    val title: String,
    val relativePath: String,
    val extensions: Set<String>
)

class MainActivity : AppCompatActivity() {

    private val presets = listOf(
        ImportPreset(
            title = "JPG 直出快速传图 (DCIM)",
            relativePath = "DCIM",
            extensions = setOf("jpg", "jpeg")
        ),
        ImportPreset(
            title = "纯照片全量导入 (JPG/PNG/HEIC)",
            relativePath = "DCIM",
            extensions = setOf("jpg", "jpeg", "png", "heic", "webp")
        ),
        ImportPreset(
            title = "RAW 原片备份 (RW2/ARW/CR3/NEF/DNG)",
            relativePath = "DCIM",
            extensions = setOf("rw2", "arw", "cr2", "cr3", "nef", "raf", "dng")
        )
    )

    private lateinit var tvStatus: TextView
    private lateinit var tvDestStatus: TextView
    private lateinit var btnSelectUsb: Button
    private lateinit var btnSelectDest: Button
    private lateinit var containerFolders: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgress: TextView

    private var savedTreeUri: Uri? = null
    private var savedDestUri: Uri? = null
    private val prefs by lazy { getSharedPreferences("usb_photo_importer_prefs", MODE_PRIVATE) }

    private val openTreeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                prefs.edit().putString("usb_tree_uri", uri.toString()).apply()
                savedTreeUri = uri
                updateStatus()
            }
        }
    }

    private val openDestLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                prefs.edit().putString("dest_tree_uri", uri.toString()).apply()
                savedDestUri = uri
                updateStatus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDestStatus = findViewById(R.id.tvDestStatus)
        btnSelectUsb = findViewById(R.id.btnSelectUsb)
        btnSelectDest = findViewById(R.id.btnSelectDest)
        containerFolders = findViewById(R.id.containerFolders)
        progressBar = findViewById(R.id.progressBar)
        tvProgress = findViewById(R.id.tvProgress)

        prefs.getString("usb_tree_uri", null)?.let {
            savedTreeUri = Uri.parse(it)
        }
        prefs.getString("dest_tree_uri", null)?.let {
            savedDestUri = Uri.parse(it)
        }

        btnSelectUsb.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            openTreeLauncher.launch(intent)
        }

        btnSelectDest.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            openDestLauncher.launch(intent)
        }

        buildPresetButtons()
        updateStatus()
    }

    private fun updateStatus() {
        tvStatus.text = if (savedTreeUri != null) {
            "来源卡：已绑定 ✅"
        } else {
            "来源卡：尚未绑定，请先点击上方按钮授权"
        }

        tvDestStatus.text = if (savedDestUri != null) {
            val destDoc = DocumentFile.fromTreeUri(this, savedDestUri!!)
            val name = destDoc?.name ?: "自定义目录"
            "目标位置：已选自定义目录（$name）✅"
        } else {
            "目标位置：默认手机根目录 /Camera_Import"
        }
    }

    private fun buildPresetButtons() {
        containerFolders.removeAllViews()
        for (preset in presets) {
            val btn = Button(this).apply {
                text = preset.title
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 20 }
                setOnClickListener { startIncrementalImport(preset) }
            }
            containerFolders.addView(btn)
        }
    }

    private fun startIncrementalImport(preset: ImportPreset) {
        val treeUri = savedTreeUri ?: run {
            Toast.makeText(this, "请先绑定来源存储卡根目录！", Toast.LENGTH_SHORT).show()
            return
        }

        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        tvProgress.text = "正在递归扫描 ${preset.relativePath} ..."

        thread {
            val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
            val startFolder = findSubFolder(rootDoc, preset.relativePath)

            if (startFolder == null || !startFolder.isDirectory) {
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    tvProgress.text = "未找到文件夹：${preset.relativePath}"
                }
                return@thread
            }

            val matchedFiles = mutableListOf<DocumentFile>()
            collectPhotosRecursively(startFolder, preset.extensions, matchedFiles)

            if (matchedFiles.isEmpty()) {
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    tvProgress.text = "未找到符合条件的照片"
                }
                return@thread
            }

            runOnUiThread {
                progressBar.isIndeterminate = false
                progressBar.max = matchedFiles.size
                progressBar.progress = 0
            }

            val destUri = savedDestUri
            if (destUri != null) {
                importToSafDestination(destUri, matchedFiles)
            } else {
                importToDefaultRoot(matchedFiles)
            }
        }
    }

    private fun importToSafDestination(
        destTreeUri: Uri,
        matchedFiles: List<DocumentFile>
    ) {
        val targetDir = DocumentFile.fromTreeUri(this, destTreeUri) ?: run {
            runOnUiThread {
                progressBar.visibility = View.GONE
                tvProgress.text = "无法访问目标目录，请重新选择目标位置"
            }
            return
        }

        // 一次性读取目标目录的「文件名 -> 大小」到内存，零额外 IO 开销
        val existingMap = HashMap<String, DocumentFile>()
        val existingSizeMap = HashMap<String, Long>()
        for (item in targetDir.listFiles()) {
            val itemName = item.name ?: continue
            if (item.isFile) {
                existingMap[itemName] = item
                existingSizeMap[itemName] = item.length()
            }
        }

        var copiedCount = 0
        var skippedCount = 0

        matchedFiles.forEachIndexed { index, docFile ->
            val name = docFile.name ?: return@forEachIndexed
            val sourceSize = docFile.length()

            // 文件名 + 文件大小双重判重
            val existingSize = existingSizeMap[name]
            if (existingSize != null && existingSize == sourceSize && sourceSize > 0L) {
                skippedCount++
            } else {
                val tmpName = "$name.tmp"
                try {
                    // 清理可能残留的旧 .tmp 文件
                    existingMap[tmpName]?.delete()

                    // 如果目标处已有同名但大小不对的残缺文件，先删除
                    existingMap[name]?.delete()

                    // 1. 先写入 .tmp 临时文件
                    val tmpDoc = targetDir.createFile("application/octet-stream", tmpName)
                    if (tmpDoc != null) {
                        var copyOk = false
                        contentResolver.openInputStream(docFile.uri)?.use { input ->
                            contentResolver.openOutputStream(tmpDoc.uri)?.use { output ->
                                input.copyTo(output)
                                output.flush()
                                copyOk = true
                            }
                        }

                        // 2. 写完且大小一致后，原子重命名为正式文件名
                        if (copyOk && tmpDoc.length() == sourceSize) {
                            val renamed = tmpDoc.renameTo(name)
                            if (renamed) {
                                existingSizeMap[name] = sourceSize
                                existingMap[name] = tmpDoc
                                copiedCount++
                            }
                        } else {
                            // 写入不完整则删掉临时文件
                            tmpDoc.delete()
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            runOnUiThread {
                progressBar.progress = index + 1
                tvProgress.text = "进度 (${index + 1}/${matchedFiles.size}) | 新增: $copiedCount | 跳过: $skippedCount"
            }
        }

        runOnUiThread {
            tvProgress.text = "完成！新增 $copiedCount 张，跳过已存在 $skippedCount 张\n已直接存入你选定的目标目录"
            Toast.makeText(this, "导入完成：新增 $copiedCount 张", Toast.LENGTH_LONG).show()
        }
    }

    private fun importToDefaultRoot(matchedFiles: List<DocumentFile>) {
        val destDir = File(
            Environment.getExternalStorageDirectory(),
            "Camera_Import"
        )
        if (!destDir.exists()) destDir.mkdirs()

        // 一次性读取目标目录的「文件名 -> 大小」到内存
        val existingSizeMap = HashMap<String, Long>()
        destDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                existingSizeMap[file.name] = file.length()
            }
        }

        var copiedCount = 0
        var skippedCount = 0
        val newPathsForScan = mutableListOf<String>()

        matchedFiles.forEachIndexed { index, docFile ->
            val name = docFile.name ?: return@forEachIndexed
            val sourceSize = docFile.length()

            // 文件名 + 文件大小双重判重
            val existingSize = existingSizeMap[name]
            if (existingSize != null && existingSize == sourceSize && sourceSize > 0L) {
                skippedCount++
            } else {
                val outFile = File(destDir, name)
                val tmpFile = File(destDir, "$name.tmp")
                try {
                    if (tmpFile.exists()) tmpFile.delete()

                    var copyOk = false
                    contentResolver.openInputStream(docFile.uri)?.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            input.copyTo(output)
                            output.flush()
                            // 强制将缓冲区数据刷入闪存，防止断电丢数据
                            output.fd.sync()
                            copyOk = true
                        }
                    }

                    if (copyOk && tmpFile.length() == sourceSize) {
                        if (outFile.exists()) outFile.delete()
                        if (tmpFile.renameTo(outFile)) {
                            existingSizeMap[name] = sourceSize
                            copiedCount++
                            newPathsForScan.add(outFile.absolutePath)
                        }
                    } else {
                        if (tmpFile.exists()) tmpFile.delete()
                    }
                } catch (e: Exception) {
                    if (tmpFile.exists()) tmpFile.delete()
                    e.printStackTrace()
                }
            }

            runOnUiThread {
                progressBar.progress = index + 1
                tvProgress.text = "进度 (${index + 1}/${matchedFiles.size}) | 新增: $copiedCount | 跳过: $skippedCount"
            }
        }

        if (newPathsForScan.isNotEmpty()) {
            MediaScannerConnection.scanFile(
                this,
                newPathsForScan.toTypedArray(),
                null,
                null
            )
        }

        runOnUiThread {
            tvProgress.text = "完成！新增 $copiedCount 张，跳过已存在 $skippedCount 张\n已存入手机根目录：/Camera_Import"
            Toast.makeText(this, "导入完成：新增 $copiedCount 张", Toast.LENGTH_LONG).show()
        }
    }

    private fun collectPhotosRecursively(
        dir: DocumentFile,
        allowedExts: Set<String>,
        result: MutableList<DocumentFile>
    ) {
        for (item in dir.listFiles()) {
            if (item.isDirectory) {
                collectPhotosRecursively(item, allowedExts, result)
            } else if (item.isFile) {
                val ext = item.name?.substringAfterLast('.', "")?.lowercase() ?: ""
                if (ext in allowedExts) {
                    result.add(item)
                }
            }
        }
    }

    private fun findSubFolder(root: DocumentFile?, path: String): DocumentFile? {
        var current = root
        for (part in path.split("/").filter { it.isNotBlank() }) {
            current = current?.findFile(part) ?: return null
        }
        return current
    }
}
