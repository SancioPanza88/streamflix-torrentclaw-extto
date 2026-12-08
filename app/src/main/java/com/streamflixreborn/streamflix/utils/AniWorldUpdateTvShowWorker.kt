package com.streamflixreborn.streamflix.utils

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.streamflixreborn.streamflix.models.TvShow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import retrofit2.HttpException
import java.io.File
import androidx.core.content.edit
import com.streamflixreborn.streamflix.database.AniWorldDatabase
import com.streamflixreborn.streamflix.providers.AniWorldProvider

class AniWorldUpdateTvShowWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {
    companion object {
        private const val PREFS_NAME = "AniWorldUpdateTvShowsPrefs"
        private const val KEY_PROCESSED_FILE = "processed_aniworld_tvshows_json_v2"
        private const val AFTER_BOOTUP_ANIWORLD ="after_bootup_aniworld"
    }

    private val dao = AniWorldDatabase.getInstance(context).tvShowDao()
    private val provider = AniWorldProvider
    private val gson = Gson()

    override suspend fun doWork(): Result = coroutineScope {
        try {
            val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val hasProcessedFile = prefs.getBoolean(KEY_PROCESSED_FILE, false)
            val isAfterBootUp = prefs.getBoolean(AFTER_BOOTUP_ANIWORLD, false)
            val assetManager = applicationContext.assets
            val inputStream = assetManager.open("aniworld_tvshows.json")

            val jsonString = inputStream.bufferedReader().use { it.readText() }
            val semaphore = Semaphore(30)
            if (isAfterBootUp) {
                if (!hasProcessedFile) {
                    try {
                        val listType = object : TypeToken<List<TvShow>>() {}.type
                        val tvShowsFromJson: List<TvShow> =
                            gson.fromJson(jsonString, listType) ?: emptyList()
                        val updateJobs = tvShowsFromJson.map { show ->
                            async {
                                semaphore.withPermit {
                                    val existing = dao.getById(show.id)
                                    val needsPosterUpdate = existing != null && (
                                        existing.poster.isNullOrBlank() ||
                                        existing.poster!!.contains("/public/img/cover/")
                                    )
                                    if (needsPosterUpdate && !show.poster.isNullOrBlank()) {
                                        val updated = existing.copy(
                                            poster = show.poster,
                                            overview = show.overview ?: existing.overview
                                        )
                                        dao.update(updated)
                                        Log.d("AniWorldWorker", "Updated from JSON: ${existing.title}")
                                    }
                                }
                            }
                        }
                        updateJobs.awaitAll()
                        prefs.edit() { putBoolean(KEY_PROCESSED_FILE, true) }
                        AniWorldProvider.invalidateCache()
                    } catch (e: Exception) {
                        Log.e("AniWorldWorker", "Failed to process JSON", e)
                    }
                }

                val showsToUpdate = dao.getAllWithNullPoster()
                var hasTransientErrors = false
                val jobs = showsToUpdate.map { show ->
                    async {
                        semaphore.withPermit {
                            try {
                                val detailed = provider.getTvShow(show.id)
                                val updated = show.copy(
                                    poster = detailed.poster,
                                    overview = detailed.overview
                                )
                                dao.update(updated)
                                Log.d("AniWorldWorker", "Updated from provider: ${show.title}")
                            } catch (e: HttpException) {
                                if (e.code() == 404) {
                                    Log.w("AniWorldWorker", "404 for ${show.id}")
                                } else {
                                    hasTransientErrors = true
                                    Log.w("AniWorldWorker", "HTTP ${e.code()} updating ${show.id}")
                                }
                            } catch (e: Exception) {
                                hasTransientErrors = true
                                Log.e("AniWorldWorker", "Error updating ${show.id}", e)
                            }
                        }
                    }
                }
                jobs.awaitAll()
                if (hasTransientErrors) {
                    AniWorldProvider.invalidateCache()
                    return@coroutineScope Result.retry()
                }
            }
            prefs.edit() { putBoolean(AFTER_BOOTUP_ANIWORLD, true) }
            AniWorldProvider.invalidateCache()
            Log.d("AniWorldWorker", "All updates completed")
            Result.success()

        } catch (e: Exception) {
            Log.e("AniWorldWorker", "Worker failed", e)
            Result.retry()
        }

    }

}
