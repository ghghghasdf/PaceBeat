package com.pacebeat.app

import android.content.Context
import com.pacebeat.app.audio.PlaybackManager
import com.pacebeat.app.data.db.PaceBeatDatabase
import com.pacebeat.app.data.local.LocalAudioImporter
import com.pacebeat.app.data.prefs.SettingsRepository
import com.pacebeat.app.data.repository.LibraryRepository
import com.pacebeat.app.data.update.GitHubAppUpdater
import com.pacebeat.app.data.youtube.YouTubeExtractorService
import com.pacebeat.app.domain.bpm.BpmMatcher
import com.pacebeat.app.domain.contract.AppUpdater
import com.pacebeat.app.domain.contract.AudioFileAnalyzer
import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.contract.PlaybackController
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.dsp.AndroidAudioDecoder
import com.pacebeat.app.dsp.BeatAnalyzer
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val database: PaceBeatDatabase by lazy {
        PaceBeatDatabase.getInstance(appContext)
    }

    val bpmCalculator: BpmMatchCalculator by lazy { BpmMatcher() }

    val audioFileAnalyzer: AudioFileAnalyzer by lazy {
        AndroidAudioDecoder(BeatAnalyzer())
    }

    val settingsStore: SettingsStore by lazy {
        SettingsRepository(appContext)
    }

    private val youTubeExtractorService: YouTubeExtractorService by lazy {
        YouTubeExtractorService(okHttpClient)
    }

    private val localAudioImporter: LocalAudioImporter by lazy {
        LocalAudioImporter(appContext)
    }

    val libraryStore: LibraryStore by lazy {
        LibraryRepository(
            context = appContext,
            dao = database.dao(),
            youtubeService = youTubeExtractorService,
            localImporter = localAudioImporter,
            analyzer = audioFileAnalyzer,
            appScope = appScope
        )
    }

    val playbackController: PlaybackController by lazy {
        PlaybackManager(
            context = appContext,
            settingsStore = settingsStore,
            libraryStore = libraryStore,
            bpmCalculator = bpmCalculator,
            scope = appScope
        )
    }

    val appUpdater: AppUpdater by lazy {
        GitHubAppUpdater(
            context = appContext,
            client = okHttpClient,
            appScope = appScope,
            currentVersionName = BuildConfig.VERSION_NAME
        )
    }

    val viewModelFactory: PaceBeatViewModel.Factory by lazy {
        PaceBeatViewModel.Factory(
            settingsStore = settingsStore,
            libraryStore = libraryStore,
            playbackController = playbackController,
            bpmCalculator = bpmCalculator,
            appUpdater = appUpdater,
            diagnosticContext = appContext
        )
    }
}
