package com.victor.stream.di

import android.content.Context
import com.victor.stream.data.CatalogRepository
import com.victor.stream.data.PrefsStore
import com.victor.stream.data.SessionStore
import com.victor.stream.domain.ResolveStreamUseCase
import com.victor.stream.domain.ResolvedStream
import com.victor.stream.domain.ResolverEvent
import com.victor.stream.domain.ServerFailoverUseCase
import com.victor.stream.domain.StreamResolver
import com.victor.stream.download.DownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.victor.stream.providers.CandidatePlanner
import com.victor.stream.providers.IdBridge
import com.victor.stream.providers.ProviderRegistry
import com.victor.stream.providers.StreamCache
import com.victor.stream.resolver.WebViewStreamResolver

object ServiceLocator {
    @Volatile
    private var initialized = false

    lateinit var prefsStore: PrefsStore
        private set

    lateinit var sessionStore: SessionStore
        private set

    lateinit var providerRegistry: ProviderRegistry
        private set

    lateinit var streamCache: StreamCache
        private set

    lateinit var idBridge: IdBridge
        private set

    lateinit var catalogRepository: CatalogRepository
        private set

    lateinit var candidatePlanner: CandidatePlanner
        private set

    lateinit var streamResolver: StreamResolver
        private set

    lateinit var resolveStreamUseCase: ResolveStreamUseCase
        private set

    lateinit var serverFailoverUseCase: ServerFailoverUseCase
        private set

    lateinit var downloadManager: DownloadManager
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appContext = context.applicationContext

            prefsStore = PrefsStore(appContext)
            sessionStore = SessionStore()
            providerRegistry = ProviderRegistry()
            streamCache = StreamCache()

            var tempCatalogRepo: CatalogRepository? = null
            idBridge = IdBridge(
                remoteResolver = { media ->
                    tempCatalogRepo?.resolveRemoteAnimeIds(media)
                }
            )

            catalogRepository = CatalogRepository(prefsStore, idBridge).also {
                tempCatalogRepo = it
            }

            candidatePlanner = CandidatePlanner(providerRegistry, idBridge)

            streamResolver = WebViewStreamResolver(
                context = appContext,
                providerRegistry = providerRegistry,
                streamCache = streamCache,
                catalogRepository = catalogRepository
            )

            resolveStreamUseCase = ResolveStreamUseCase(
                planner = candidatePlanner,
                resolver = streamResolver,
                streamCache = streamCache
            )

            serverFailoverUseCase = ServerFailoverUseCase(
                streamCache = streamCache,
                providerRegistry = providerRegistry
            )

            downloadManager = DownloadManager(appContext).apply {
                episodeStreamResolver = { targetMedia, targetEpisode, preferredProviderId ->
                    val cached = resolveStreamUseCase.getCachedStream(
                        targetMedia.id,
                        targetEpisode,
                        preferredProviderId
                    )
                    if (cached != null) {
                        cached
                    } else {
                        withContext(Dispatchers.Main) {
                            val plan = resolveStreamUseCase.buildPlan(media = targetMedia, episode = targetEpisode)
                            val ordered = plan.candidates.sortedByDescending { it.providerId == preferredProviderId }
                            val prioritizedPlan = plan.copy(
                                candidates = ordered,
                                preferredProviderId = preferredProviderId
                            )
                            var captured: ResolvedStream? = null
                            runCatching {
                                resolveStreamUseCase.resolve(prioritizedPlan, harvestAll = false).collect { ev ->
                                    if (ev is ResolverEvent.Captured && captured == null) {
                                        captured = ev.stream
                                    }
                                }
                            }
                            captured
                        }
                    }
                }
            }

            initialized = true
        }
    }
}