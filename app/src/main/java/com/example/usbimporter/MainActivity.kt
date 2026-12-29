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
    val targetSubDir: String,
    val extensions: Set<String>
)

class MainActivity : AppCompatActivity() {

    private val presets = listOf(
        ImportPreset(
            title = "JPG 直出快速传图 (DCIM)",
            relativePath = "DCIM",
            targetSubDir = "JPG_Upload",
            extensions = setOf("jpg", "jpeg")
        ),
        ImportPreset(
            title = "纯照片全量导入 (JPG/PNG/HEIC)",
            relativePath = "DCIM",
            targetSubDir = "All_Photos",
            extensions = setOf("jpg", "jpeg", "png", "heic", "webp")
        ),
        ImportPreset(
            title = "RAW 原片备份 (RW2/ARW/CR3/NEF/DNG)",
            relativePath = "DCIM",
            targetSubDir = "RAW_Backup",
            extensions = setOf("rw2", "arw", "cr2", "cr3", "nef", "raf", "dng")
        )
    )

    private lateinit var tvStatus: TextView
    private lateinit var btnSelectUsb: Button
    private lateinit var containerFolders: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgress: TextView

    private var savedTreeUri: Uri? = null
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnSelectUsb = findViewById(R.id.btnSelectUsb)
        containerFolders = findViewById(R.id.containerFolders)
        progressBar = findViewById(R.id.progressBar)
        tvProgress = findViewById(R.id.tvProgress)

        prefs.getString("usb_tree_uri", null)?.let {
            savedTreeUri = Uri.parse(it)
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

        buildPresetButtons()
        updateStatus()
    }

    private fun updateStatus() {
        tvStatus.text = if (savedTreeUri != null) {
            "状态：已绑定存储卡，点击下方预设即可增量导图"
        } else {
            "状态：尚未绑定存储卡，请先点击上方按钮授权"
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
            Toast.makeText(this, "请先绑定存储卡根目录！", Toast.LENGTH_SHORT).show()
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

            val destDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Camera_Import/${preset.targetSubDir}"
            )
            if (!destDir.exists()) destDir.mkdirs()

            runOnUiThread {
                progressBar.isIndeterminate = false
                progressBar.max = matchedFiles.size
                progressBar.progress = 0
            }

            var copiedCount = 0
            var skippedCount = 0
            val newPathsForScan = mutableListOf<String>()

            matchedFiles.forEachIndexed { index, docFile ->
                val name = docFile.name ?: return@forEachIndexed
                val outFile = File(destDir, name)

                if (outFile.exists() && outFile.length() > 0) {
                    skippedCount++
                } else {
                    try {
                        contentResolver.openInputStream(docFile.uri)?.use { input ->
                            FileOutputStream(outFile).use { output -> input.copyTo(output) }
                        }
                        copiedCount++
                        newPathsForScan.add(outFile.absolutePath)
                    } catch (e: Exception) {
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
                tvProgress.text = "完成！新增 $copiedCount 张，跳过已存在 $skippedCount 张\n已刷新至相册：Pictures/Camera_Import/${preset.targetSubDir}"
                Toast.makeText(this, "导入完成：新增 $copiedCount 张", Toast.LENGTH_LONG).show()
            }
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
