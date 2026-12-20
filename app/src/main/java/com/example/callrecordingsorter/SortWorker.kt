package com.example.callrecordingsorter

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

class SortWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        SorterEngine.sortNow(applicationContext)
        return Result.success()
    }
}
