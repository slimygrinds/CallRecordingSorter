package com.example.callrecordingsorter

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var tvSelectedFolder: TextView
    private lateinit var tvSortStatus: TextView
    private lateinit var btnSortNow: MaterialButton
    private lateinit var switchAutoSort: MaterialSwitch

    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
            SorterEngine.saveTreeUri(this, uri)
            updateFolderLabel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSelectedFolder = findViewById(R.id.tvSelectedFolder)
        tvSortStatus = findViewById(R.id.tvSortStatus)
        btnSortNow = findViewById(R.id.btnSortNow)
        switchAutoSort = findViewById(R.id.switchAutoSort)

        updateFolderLabel()
        tvSortStatus.text = SorterEngine.getLastStatus(this)
        switchAutoSort.isChecked = SorterEngine.isAutoSortEnabled(this)

        findViewById<MaterialButton>(R.id.btnSelectFolder).setOnClickListener {
            val initialUri = SorterEngine.getSavedTreeUri(this) ?: SorterEngine.getSuggestedInitialUri()
            pickFolder.launch(initialUri)
        }

        btnSortNow.setOnClickListener {
            if (SorterEngine.getSavedTreeUri(this) == null) {
                Toast.makeText(this, "Select your recordings folder first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnSortNow.isEnabled = false
            tvSortStatus.text = "Sorting recordings..."

            Thread {
                val result = SorterEngine.sortNow(applicationContext)
                runOnUiThread {
                    btnSortNow.isEnabled = true
                    tvSortStatus.text = result.summary
                }
            }.start()
        }

        switchAutoSort.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && SorterEngine.getSavedTreeUri(this) == null) {
                switchAutoSort.isChecked = false
                Toast.makeText(this, "Select a folder before enabling auto-sort", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            SorterEngine.setAutoSortEnabled(this, isChecked)
            if (isChecked) {
                val work = PeriodicWorkRequestBuilder<SortWorker>(15, TimeUnit.MINUTES).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    work
                )
                Toast.makeText(this, "Auto-sort enabled (every 15 min)", Toast.LENGTH_SHORT).show()
            } else {
                WorkManager.getInstance(this).cancelUniqueWork(WORK_NAME)
                Toast.makeText(this, "Auto-sort disabled", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        tvSortStatus.text = SorterEngine.getLastStatus(this)
    }

    private fun updateFolderLabel() {
        val uri = SorterEngine.getSavedTreeUri(this)
        if (uri == null) {
            tvSelectedFolder.text = "No folder selected yet"
            return
        }
        val name = DocumentFile.fromTreeUri(this, uri)?.name
        tvSelectedFolder.text = if (!name.isNullOrBlank()) {
            "Selected: $name"
        } else {
            uri.lastPathSegment ?: uri.toString()
        }
    }

    companion object {
        private const val WORK_NAME = "call_recording_auto_sort"
    }
}
